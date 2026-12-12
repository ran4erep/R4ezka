package com.example.data

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Маршрутизирует запросы к активному зеркалу через пользовательский прокси (Vercel),
 * чтобы обойти гео-ограничения Rezka (лицензионные блоки по IP).
 *
 * Правила:
 *  - Проксируется ТОЛЬКО текущее зеркало (host совпадает с RezkaService.currentMirrorHost()).
 *  - Статические CDN (изображения, видео-стримы) НЕ проксируются — они не гео-заблокированы,
 *    и медиа нужно скачивать напрямую (serverless-лимиты Vercel не для видео).
 *  - Referer/Origin не трогаем: они уже указывают на домен зеркала, а хост-прокси
 *    пересылает их без изменений (сайт видит same-origin).
 *  - Итоговый URL имеет вид: {proxyBaseUrl}/r/{mirrorHost}{path}?{query}
 */
class ProxyRoutingInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()

        val base = RezkaService.proxyBaseUrl.value.trim()
        if (base.isEmpty() || !RezkaService.proxyEnabled.value) {
            return chain.proceed(original)
        }

        val mirrorHost = RezkaService.currentMirrorHost()
        if (mirrorHost.isEmpty() || original.url.host.lowercase() != mirrorHost) {
            return chain.proceed(original)
        }

        val proxyUrl = base.toHttpUrlOrNull() ?: return chain.proceed(original)
        val path = original.url.encodedPath
        val query = original.url.encodedQuery

        val sb = StringBuilder(proxyUrl.toString().trimEnd('/'))
            .append("/r/").append(mirrorHost)
            .append(path)
        if (!query.isNullOrEmpty()) {
            sb.append('?').append(query)
        }

        val proxied = sb.toString().toHttpUrlOrNull() ?: return chain.proceed(original)
        val newRequest = original.newBuilder().url(proxied).build()
        return chain.proceed(newRequest)
    }
}
