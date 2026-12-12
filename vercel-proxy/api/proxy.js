/**
 * Vercel reverse proxy for HDRezka mirrors.
 *
 * Назначение: обход гео-ограничений Rezka (лицензионные блоки по IP).
 * Rezka проверяет страну посетителя по IP на страницах сайта и в AJAX-эндпоинте
 * /ajax/get_cdn_series/ (возвращает {"success":true,"url":false} для заблокированного региона).
 * Так как запросы идут с IP Vercel (US/EU), зеркало считает, что зритель находится
 * в разрешённом регионе, и отдаёт ссылки на видео.
 *
 * Формат запроса:
 *   {METHOD} https://<ваш-прокси>.vercel.app/r/{зеркало}/{путь}?{query}
 *   Например: GET https://my-proxy.vercel.app/r/rezka-tv.org/films/12345.html
 *             POST https://my-proxy.vercel.app/r/rezka-tv.org/ajax/get_cdn_series/
 *
 * Проксируется ТОЛЬКО основной домен зеркала. Видео-стримы (CDN, static.hdrezka.ac и т.п.)
 * НЕ идут через прокси — скоро напрямую с CDN, что критично для Vercel (лимиты на размер ответа).
 *
 * Защита от открытого прокси: whitelist доменов (по умолчанию любые rezka/hdrezka,
 * kinopub, rezkery; расширяется переменной окружения ALLOWED_HOSTS).
 */

const REQ_TIMEOUT_MS = 25000; // поведение Vercel: 30s, оставляем запас

const HOST_PATTERNS = [
  /rezka/i,
  /hdrezka/i,
  /kinopub/i,
  /rezkery/i
];

const HOP_BY_HOP = new Set([
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade'
]);

function getEnvList(name) {
  const raw = process.env[name];
  if (!raw) return [];
  return raw.split(',').map((s) => s.trim().toLowerCase()).filter(Boolean);
}

function isAllowedHost(host) {
  const h = String(host || '').toLowerCase();
  if (!h) return false;
  if (getEnvList('ALLOWED_HOSTS').includes(h)) return true;
  return HOST_PATTERNS.some((re) => re.test(h));
}

/** Убирает атрибут Domain=... из Set-Cookie, чтобы Android CookieJar принял куку для хоста прокси. */
function stripCookieDomain(cookie) {
  return String(cookie).replace(/;\s*Domain=[^;]*/gi, '');
}

async function readBody(req) {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  return Buffer.concat(chunks);
}

module.exports = async function handler(req, res) {
  try {
    const reqUrl = new URL(req.url, 'http://localhost');

    // /r/{host}/{path} — host без слэшей, path сохраняет завершающий слэш
    const match = /^\/r\/([A-Za-z0-9.-]+)(\/[\s\S]*)?$/.exec(reqUrl.pathname);
    if (!match) {
      res.statusCode = 404;
      res.setHeader('content-type', 'text/plain; charset=utf-8');
      return res.end('Not found');
    }

    const mirrorHost = match[1].toLowerCase();
    if (!isAllowedHost(mirrorHost)) {
      res.statusCode = 403;
      res.setHeader('content-type', 'text/plain; charset=utf-8');
      return res.end('Forbidden');
    }

    const restPath = match[2] || '';
    const upstreamPath = restPath + reqUrl.search;
    const upstreamUrl = `https://${mirrorHost}${upstreamPath}`;

    const method = (req.method || 'GET').toUpperCase();
    const body = ['POST', 'PUT', 'PATCH', 'DELETE'].includes(method) ? await readBody(req) : undefined;

    const proto = req.headers['x-forwarded-proto'] || 'https';
    const proxyOrigin = `${proto}://${req.headers.host}`;

    // Формируем заголовки для апстрима.
    const headers = {};
    for (const [key, value] of Object.entries(req.headers)) {
      const lc = key.toLowerCase();
      if (
        lc === 'host' ||
        lc === 'content-length' ||
        lc === 'connection' ||
        HOP_BY_HOP.has(lc) ||
        lc.startsWith('x-forwarded-') ||
        lc.startsWith('x-vercel-') ||
        lc.startsWith('cf-') ||
        lc === 'x-real-ip'
      ) {
        continue;
      }
      if (value === undefined || value === null) continue;
      // Referer/Origin, указывающие на наш прокси, переписываем на домен зеркала
      // (сайт проверяет same-origin). Если приложение уже прислало Referer с доменом
      // зеркала — оставляем как есть.
      if (lc === 'referer' || lc === 'origin') {
        const s = String(value);
        headers[key] = s.startsWith(proxyOrigin) ? s.replace(proxyOrigin, `https://${mirrorHost}`) : s;
      } else {
        headers[key] = value;
      }
    }

    if (!headers['user-agent'] && !headers['User-Agent']) {
      headers['User-Agent'] =
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36';
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), REQ_TIMEOUT_MS);
    let upstreamResp;
    try {
      upstreamResp = await fetch(upstreamUrl, {
        method,
        headers,
        body,
        redirect: 'manual',
        signal: controller.signal
      });
    } finally {
      clearTimeout(timer);
    }

    const status = upstreamResp.status;
    const outHeaders = {};

    upstreamResp.headers.forEach((value, key) => {
      const lc = key.toLowerCase();
      if (HOP_BY_HOP.has(lc)) return;
      if (lc === 'content-length' || lc === 'set-cookie') return; // обрабатываются отдельно
      outHeaders[key] = value;
    });

    // Set-Cookie: убираем Domain, чтобы куки сохранялись для хоста прокси.
    const rawCookies =
      typeof upstreamResp.headers.getSetCookie === 'function'
        ? upstreamResp.headers.getSetCookie()
        : upstreamResp.headers.get('set-cookie')
          ? [upstreamResp.headers.get('set-cookie')]
          : [];
    if (rawCookies.length) {
      outHeaders['set-cookie'] = rawCookies.map(stripCookieDomain);
    }

    // Редиректы остаются внутри прокси (Location -> /r/{host}/...).
    const loc = upstreamResp.headers.get('location');
    if (loc) {
      try {
        const abs = new URL(loc, upstreamUrl);
        if (isAllowedHost(abs.hostname)) {
          outHeaders.location = `${proxyOrigin}/r/${abs.hostname}${abs.pathname}${abs.search}`;
        }
      } catch (_) {
        /* ignore */
      }
    }

    res.writeHead(status, outHeaders);

    const upstreamBody = upstreamResp.body;
    if (upstreamBody && typeof upstreamBody.getReader === 'function') {
      // Явное чтение Web ReadableStream: работает на всех Node >= 16.5,
      // включая рантайм Vercel (pipeline + Readable.fromWeb там ненадёжен).
      const reader = upstreamBody.getReader();
      try {
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          if (value && value.byteLength > 0) {
            res.write(Buffer.from(value));
          }
        }
      } finally {
        reader.releaseLock();
      }
    }

    await new Promise((resolve) => res.end(resolve));
  } catch (err) {
    console.error('proxy error:', err);
    if (!res.headersSent) {
      res.writeHead(502, { 'content-type': 'text/plain; charset=utf-8' });
      res.end(`Proxy error: ${err && err.message ? err.message : 'upstream failure'}`);
    } else {
      res.end();
    }
  }
};
