package com.streamflixreborn.streamflix.extractors

import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.media3.common.MimeTypes
import com.streamflixreborn.streamflix.StreamFlixApp
import com.streamflixreborn.streamflix.models.Video
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream

class VidloveExtractor : Extractor() {
    override val name = "VidMario"
    override val mainUrl = "https://m.vidgold.vip"

    companion object {
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

        val supportsHevc: Boolean by lazy {
            try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                    !info.isEncoder && info.supportedTypes.any { type ->
                        type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                    }
                }
            } catch (e: Exception) {
                false
            }
        }
    }

    data class ServerConfig(
        val name: String,
        val sourceKey: String
    )

    private val serversConfig = listOf(
        ServerConfig("Pythagoras", "s1"),
        ServerConfig("Darkmatter", "s9"),
        ServerConfig("Blackhole",  "s8"),
        ServerConfig("Fermat",     "s2"),
        ServerConfig("Euler",      "s3"),
        ServerConfig("Gauss",      "s4"),
        ServerConfig("Riemann",    "s5"),
        ServerConfig("Hilbert",    "s7"),
        ServerConfig("Fibonacci",  "s6")
    )

    fun servers(videoType: Video.Type): List<Video.Server> {
        return serversConfig.map { config ->
            val extraParams = when (config.sourceKey) {
                "s1" -> if (supportsHevc) "&hevc=1" else ""
                "s2", "s3" -> if (supportsHevc) "&hevc=1&vh=1" else "&vh=1"
                "s4" -> "&sw=1"
                else -> ""
            }
            val url = when (videoType) {
                is Video.Type.Movie -> "$mainUrl/movie?id=${videoType.id}&mode=json&sources=${config.sourceKey}$extraParams"
                is Video.Type.Episode -> "$mainUrl/tv?id=${videoType.tvShow.id}&season=${videoType.season.number}&episode=${videoType.number}&mode=json&sources=${config.sourceKey}$extraParams"
            }

            Video.Server(
                id = "${config.name} (VidMario)",
                name = "${config.name} (VidMario)",
                src = url
            )
        }
    }

    override suspend fun extract(link: String): Video {
        val uri = Uri.parse(link)
        if (uri.getQueryParameter("sources") == "s9") {
            return extractDarkmatter(uri)
        }
        val jsonString = VidmarioWebClient.fetch(link)
        android.util.Log.d("VidMario", "Chromium API Response: $jsonString")
        if (jsonString.startsWith("ERROR:")) {
            throw Exception("VidMario Chromium fetch error: $jsonString")
        }
        val json = JSONObject(jsonString)
        return parseVideo(json)
    }

    private suspend fun extractDarkmatter(uri: Uri): Video = withContext(Dispatchers.IO) {
        val id = uri.getQueryParameter("id") ?: throw Exception("Darkmatter: missing id")
        val jsonUrl = if (uri.path == "/tv") {
            val season = uri.getQueryParameter("season") ?: throw Exception("Darkmatter: missing season")
            val episode = uri.getQueryParameter("episode") ?: throw Exception("Darkmatter: missing episode")
            "https://punkflix.net/tv/$id/$season/$episode.json"
        } else {
            "https://punkflix.net/movie/$id.json"
        }

        val request = Request.Builder()
            .url(jsonUrl)
            .header("User-Agent", USER_AGENT)
            .header("Origin", "https://player.vidmario.net")
            .header("Referer", "https://player.vidmario.net/")
            .build()

        val body = OkHttpClient().newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("Darkmatter HTTP ${resp.code}")
            resp.body?.string() ?: throw Exception("Darkmatter empty response")
        }

        val json = JSONObject(body)
        val stream = json.optJSONObject("stream") ?: throw Exception("Darkmatter: no stream found")
        val streamUrl = stream.optString("hls").ifEmpty { stream.optString("original") }
        if (streamUrl.isEmpty()) throw Exception("Darkmatter: no HLS url found")

        val subtitlesList = mutableListOf<Video.Subtitle>()
        val subtitlesArray = json.optJSONArray("subtitles")
        if (subtitlesArray != null) {
            for (i in 0 until subtitlesArray.length()) {
                val sub = subtitlesArray.optJSONObject(i) ?: continue
                val file = sub.optString("url")
                if (file.isEmpty()) continue
                val lang = sub.optString("language").ifEmpty { sub.optString("lang", "Subtitle") }
                val title = sub.optString("title").trim()
                val label = if (title.isNotEmpty() && !title.equals(lang, ignoreCase = true)) {
                    "$lang ($title)"
                } else {
                    lang
                }
                subtitlesList.add(Video.Subtitle(label, file))
            }
        }

        Video(
            source = streamUrl,
            type = MimeTypes.APPLICATION_M3U8,
            subtitles = subtitlesList,
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to "https://player.vidmario.net/",
                "Origin" to "https://player.vidmario.net"
            )
        )
    }

    private fun parseVideo(json: JSONObject): Video {
        val sourceObj = json.optJSONObject("source") ?: throw Exception("No video source found: $json")
        val url = sourceObj.optString("url")
        if (url.isNullOrEmpty()) {
            throw Exception("No video source found")
        }

        val subtitlesList = mutableListOf<Video.Subtitle>()
        val subtitlesArray = json.optJSONArray("subtitles")
        if (subtitlesArray != null) {
            for (i in 0 until subtitlesArray.length()) {
                val sub = subtitlesArray.optJSONObject(i) ?: continue
                val label = sub.optString("label", "Unknown")
                val file = sub.optString("file")
                if (file.isNotEmpty()) {
                    subtitlesList.add(Video.Subtitle(label, file))
                }
            }
        }

        return Video(
            source = url,
            type = MimeTypes.APPLICATION_M3U8,
            subtitles = subtitlesList,
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to "https://player.vidmario.net/",
                "Origin" to "https://player.vidmario.net"
            )
        )
    }

    private object VidmarioWebClient {
        private var webView: WebView? = null
        private var isLoaded = false
        private val mutex = Mutex()
        private var pageLoadedDeferred: CompletableDeferred<Boolean>? = null

        @Volatile
        private var activeCallback: ((String) -> Unit)? = null

        class WebBridge {
            @JavascriptInterface
            fun postResult(data: String) {
                activeCallback?.invoke(data)
            }
        }

        suspend fun fetch(apiUrl: String): String = mutex.withLock {
            withContext(Dispatchers.Main) {
                val context = StreamFlixApp.instance
                if (webView == null) {
                    isLoaded = false
                    val deferred = CompletableDeferred<Boolean>()
                    pageLoadedDeferred = deferred

                    val wv = WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.userAgentString = USER_AGENT
                        addJavascriptInterface(WebBridge(), "VidmarioBridge")
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val url = request?.url?.toString().orEmpty()
                                if (url.endsWith(".png") || url.endsWith(".jpg") || url.endsWith(".jpeg") ||
                                    url.endsWith(".webp") || url.endsWith(".svg") || url.endsWith(".css") ||
                                    url.endsWith(".woff2") || url.contains("googletagmanager") || url.contains("google-analytics")
                                ) {
                                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                return null
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                isLoaded = true
                                if (deferred.isActive) {
                                    deferred.complete(true)
                                }
                            }
                        }
                    }
                    webView = wv
                    wv.loadUrl("https://player.vidmario.net/")
                }

                if (!isLoaded) {
                    try {
                        withTimeout(6000L) {
                            pageLoadedDeferred?.await()
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("VidMario", "Initial load of player.vidmario.net timed out (${e.message}), proceeding with fetch")
                    }
                }

                val fetchDeferred = CompletableDeferred<String>()
                activeCallback = { result ->
                    fetchDeferred.complete(result)
                }

                val script = """
                    (function() {
                        function tryFetch(retries) {
                            fetch('$apiUrl')
                                .then(function(r) { return r.text(); })
                                .then(function(t) {
                                    if (t.indexOf('"source":null') !== -1 && retries > 0) {
                                        setTimeout(function() { tryFetch(retries - 1); }, 600);
                                    } else {
                                        VidmarioBridge.postResult(t);
                                    }
                                })
                                .catch(function(e) {
                                    if (retries > 0) {
                                        setTimeout(function() { tryFetch(retries - 1); }, 600);
                                    } else {
                                        VidmarioBridge.postResult('ERROR: ' + e);
                                    }
                                });
                        }
                        tryFetch(3);
                    })();
                """.trimIndent()

                webView?.evaluateJavascript(script, null)

                try {
                    withTimeout(12000L) {
                        fetchDeferred.await()
                    }
                } catch (e: Exception) {
                    android.util.Log.e("VidMario", "Fetch API response timed out: ${e.message}")
                    webView?.destroy()
                    webView = null
                    isLoaded = false
                    throw e
                }
            }
        }
    }
}
