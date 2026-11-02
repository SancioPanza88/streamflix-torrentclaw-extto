package com.streamflixreborn.streamflix.extractors

import android.util.Log
import com.tanasi.retrofit_jsoup.converter.JsoupConverterFactory
import com.streamflixreborn.streamflix.models.Video
import com.streamflixreborn.streamflix.utils.DnsResolver
import com.streamflixreborn.streamflix.utils.UprotResolver
import org.jsoup.nodes.Document
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Url
import java.util.regex.Pattern

class MaxstreamExpiredException(message: String) : Exception(message)

class MaxstreamExtractor : Extractor() {
    override val name = "Maxstream"
    override val mainUrl = "https://maxstream.video"

    override suspend fun extract(link: String): Video {
        val baseUri = try {
            val uri = java.net.URI(link)
            "${uri.scheme}://${uri.host}"
        } catch (_: Exception) {
            mainUrl
        }
        val service = Service.build(baseUri)
        val videoId = link.substringBefore("?").trimEnd('/').substringAfterLast('/')

        return try {
            extractInternal(service, baseUri, link)
        } catch (e: Exception) {
            val is404 = (e as? HttpException)?.code() == 404 || e.message?.contains("404") == true
            if (is404) {
                Log.w("MaxstreamExtractor", "Maxstream returned 404 with link '$link'. Attempting embed refresh...")
                val refreshedEmbedBase = UprotResolver.refreshMaxstreamEmbedBase()
                if (!refreshedEmbedBase.isNullOrBlank()) {
                    val newLink = "${refreshedEmbedBase.trimEnd('/')}/$videoId"
                    if (newLink != link) {
                        Log.i("MaxstreamExtractor", "Retrying Maxstream extraction with refreshed link: $newLink")
                        try {
                            return extractInternal(service, baseUri, newLink)
                        } catch (retryEx: Exception) {
                            Log.w("MaxstreamExtractor", "Refreshed link failed (${retryEx.message}), trying castv fallback...")
                        }
                    }
                }
                // If remote link is not updated yet or the refreshed one also fails, try castv fallback
                val castvVideo = extractFromCastv(service, baseUri, videoId)
                if (castvVideo != null) {
                    Log.i("MaxstreamExtractor", "Successfully extracted video from castv fallback for videoId: $videoId")
                    return castvVideo
                }
            } else if (e is MaxstreamExpiredException || e.message?.contains("File is not longer available", ignoreCase = true) == true) {
                Log.w("MaxstreamExtractor", "Maxstream returned 'expired or deleted' for link '$link'. Invalidation cache and attempting Uprot re-resolve...")
                UprotResolver.invalidateCacheByVideoId(videoId)
                val newLink = UprotResolver.reResolveOnExpired(videoId)
                if (!newLink.isNullOrBlank() && newLink != link) {
                    Log.i("MaxstreamExtractor", "Retrying Maxstream extraction with newly resolved link: $newLink")
                    return extractInternal(service, baseUri, newLink)
                }
            }
            throw e
        }
    }

    private suspend fun extractInternal(service: Service, baseUri: String, link: String): Video {
        val document = service.get(link)
        val html = document.toString()

        if (html.contains("File is not longer available as it expired or has been deleted", ignoreCase = true)) {
            throw MaxstreamExpiredException("File is not longer available as it expired or has been deleted.")
        }

        if (html.contains("404 Not Found", ignoreCase = true) ||
            html.contains("<title>404 Not Found</title>", ignoreCase = true) ||
            (html.contains("<h1>Not Found</h1>", ignoreCase = true) && html.contains("The requested URL was not found", ignoreCase = true))) {
            throw Exception("404 Not Found")
        }

        val srcRegex = Pattern.compile("sources\\s*:\\s*\\[\\s*\\{\\s*[sS]rc\\s*:\\s*[\"']([^\"']+)[\"']")
        val matcher = srcRegex.matcher(html)

        if (matcher.find()) {
            val src = matcher.group(1) ?: throw Exception("Could not extract src from Maxstream player")
            return Video(
                source = src
            )
        }

        // Try castv page if sources block was not found in embed
        val videoId = link.substringBefore("?").trimEnd('/').substringAfterLast('/')
        val castvVideo = extractFromCastv(service, baseUri, videoId)
        if (castvVideo != null) return castvVideo

        throw Exception("Maxstream source not found in page")
    }

    private suspend fun extractFromCastv(service: Service, baseUri: String, videoId: String): Video? {
        return try {
            val castvUrl = "$baseUri/castv/$videoId"
            val castvDoc = service.get(castvUrl)
            val script = castvDoc.selectFirst("script#m3u8")?.data()?.takeIf { it.isNotBlank() }
                ?: castvDoc.selectFirst("script#m3u8")?.html()?.takeIf { it.isNotBlank() }
                ?: return null

            if (!script.startsWith("http")) return null

            val masterUrl = script.substringBefore("#").trim()

            Video(
                source = masterUrl
            )
        } catch (_: Exception) {
            null
        }
    }

    private interface Service {
        @GET
        @Headers("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
        suspend fun get(@Url url: String): Document

        companion object {
            fun build(baseUrl: String): Service {
                val client = okhttp3.OkHttpClient.Builder()
                    .dns(DnsResolver.doh)
                    .followRedirects(true)
                    .build()

                return Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .client(client)
                    .build()
                    .create(Service::class.java)
            }
        }
    }
}
