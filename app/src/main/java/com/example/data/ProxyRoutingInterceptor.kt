package com.example.data

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Маршрутизирует запросы к зеркалам Rezka через пользовательский прокси (Vercel),
 * чтобы обойти гео-ограничения (лицензионные блоки по IP).
 *
 * Правила:
 *  - Когда прокси включён, через него идут запросы к ЛЮБОМУ распознанному зеркалу
 *    (предустановленному или кастомному, прошедшему isRecognizedMirrorHost). Это нужно,
 *    чтобы при включении прокси можно было найти рабочее зеркало (тихий аудит),
 *    а потом пользоваться им.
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

        // Проксируем только зеркала Rezka; CDN/посторонние хосты идут напрямую.
        if (!RezkaService.isRecognizedMirrorHost(original.url.host)) {
            return chain.proceed(original)
        }

        val mirrorHost = original.url.host.lowercase()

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
