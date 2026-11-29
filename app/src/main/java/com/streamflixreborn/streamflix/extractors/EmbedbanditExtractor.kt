package com.streamflixreborn.streamflix.extractors

import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * EMBEDBANDIT_TMDB_EN_V1
 *
 * TMDb-only extractor for https://embedbandit.com.
 * Server list is fixed (Chimera, Velvet Shell).
 *
 * Protocol:
 *  1. GET /_m  → AES-256-GCM decrypt state (key hard-coded, AAD = "lumen-state-v1")
 *  2. Download WASM from state.w at runtime (cached in app cacheDir by path)
 *  3. Run seal_request() via Android WebView (Chromium WASM) → {responseKey, keyId, ephPub, body}
 *  4. POST /gtag.event with the sealed body
 *  5. AES-256-GCM decrypt response (AAD = "lumen-gate-v2" + 0x00 0x02 keyId + ephPub)
 *  6. Pick the highest-resolution stream automatically (numeric parse of quality string)
 *  7. Return Video with the HLS stream URL and subtitles
 */
class EmbedbanditExtractor : Extractor() {

    override val name = "Embedbandit"
    override val mainUrl = "https://embedbandit.com"

    companion object {
        private const val TAG = "Embedbandit"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

        // AES-256-GCM key for the /_m state endpoint (base64url, no padding)
        private const val STATE_KEY_B64 = "7yHaxDR-TgnAF0S2oOEqCZITMvBFtZ5toWHH4Wv-u5I"

        // AAD strings
        private val STATE_AAD = "lumen-state-v1".toByteArray(Charsets.UTF_8)
        private val RESP_AAD_PREFIX = "lumen-gate-v2".toByteArray(Charsets.UTF_8)

        private val SERVER_NAMES = listOf("Chimera", "Velvet Shell")

        private val isWebAssemblySupported: Boolean by lazy {
            runCatching {
                val ua = WebSettings.getDefaultUserAgent(StreamFlixApp.instance)
                val chromeMajor = Regex("Chrome/(\\d+)").find(ua)?.groupValues?.get(1)?.toIntOrNull()
                if (chromeMajor != null) chromeMajor >= 75
                else Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            }.getOrElse {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            }
        }

        private val client = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        /** Parse a quality string to a numeric resolution value for comparison.
         *  "2160p" → 2160, "1080p" → 1080, "4K" → 2160, "720p" → 720, unknown → 0. */
        private fun qualityToInt(q: String): Int {
            val upper = q.uppercase()
            if (upper.contains("4K") || upper.contains("2160")) return 2160
            return Regex("\\d+").find(q)?.value?.toIntOrNull() ?: 0
        }

        /** Decode base64url (with or without padding) → ByteArray */
        private fun decodeB64Url(input: String): ByteArray {
            val padded = input + "=".repeat((4 - input.length % 4) % 4)
            return Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP)
        }

        /** AES-256-GCM decrypt: iv = first 12 bytes of [data], ciphertext = rest */
        private fun aesGcmDecrypt(key: ByteArray, data: ByteArray, aad: ByteArray): ByteArray {
            val iv = data.copyOfRange(0, 12)
            val ciphertext = data.copyOfRange(12, data.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv)
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext)
        }
    }

    // ─────────────────────────── servers() ───────────────────────────────────

    /**
     * Returns one Video.Server per configured embedbandit server without extra network calls.
     * Format: https://embedbandit.com/eb/<movie|tv>/<tmdbId>[/<season>/<episode>]?server=<name>
     */
    fun servers(videoType: Video.Type): List<Video.Server> {
        if (!isWebAssemblySupported) return emptyList()
        val basePath = when (videoType) {
            is Video.Type.Movie -> "eb/movie/${videoType.id}"
            is Video.Type.Episode -> "eb/tv/${videoType.tvShow.id}/${videoType.season.number}/${videoType.number}"
        }
        return SERVER_NAMES.map { serverName ->
            val encodedServer = URLEncoder.encode(serverName, "UTF-8")
            Video.Server(
                id = "$serverName (Embedbandit)",
                name = "$serverName (Embedbandit)",
                src = "$mainUrl/$basePath?server=$encodedServer"
            )
        }
    }

    // ─────────────────────────── extract() ───────────────────────────────────

    override suspend fun extract(link: String): Video = withContext(Dispatchers.IO) {
        // Parse internal URL: .../eb/<movie|tv>/<id>[/<s>/<e>]?server=<name>
        val uri = Uri.parse(link)
        val serverName = uri.getQueryParameter("server")?.takeIf { it.isNotBlank() }
            ?: throw Exception("Embedbandit: missing server parameter in $link")
        val parts = uri.path.orEmpty().removePrefix("/eb/").split("/")
        if (parts.size < 2) throw Exception("Embedbandit: invalid internal URL: $link")

        val mediaType = parts[0] // "movie" or "tv"
        val tmdbId = parts[1]
        val season = if (parts.size > 2) parts[2] else null
        val episode = if (parts.size > 3) parts[3] else null

        Log.d(TAG, "extract: server=$serverName type=$mediaType id=$tmdbId s=$season e=$episode")

        // 1. Fetch and decrypt /_m state
        val stateJson = fetchState()
        Log.d(TAG, "state: $stateJson")

        // 2. Get gateway path (state.s for TV, state.m for movie) and WASM URL
        val isTv = mediaType == "tv" && season != null && episode != null
        val gatewayPath = stateJson.getString(if (isTv) "s" else "m")
        val wasmPath = stateJson.getString("w")
        val wasmFullUrl = if (wasmPath.startsWith("http")) wasmPath else "$mainUrl$wasmPath"

        // 3. Build the payload JSON for seal_request:
        //    {"serverName": "...", "tmdb": 123, ["season": 1, "episode": 1]}
        val payloadObj = JSONObject().apply {
            put("serverName", serverName)
            put("tmdb", tmdbId.toInt())
            if (isTv) {
                put("season", season!!.toInt())
                put("episode", episode!!.toInt())
            }
        }

        val inputForWasm = JSONObject().apply {
            put("path", gatewayPath)
            put("payload", payloadObj)
        }.toString()

        Log.d(TAG, "WASM input: $inputForWasm")

        // 4. Download/cache WASM and run seal_request via WebView
        val wasmBytes = downloadWasm(wasmFullUrl, wasmPath)
        val sealResult = EmbedbanditWasmBridge.seal(inputForWasm, wasmBytes)
        Log.d(TAG, "sealResult keys: ${sealResult.keys().asSequence().toList()}")

        val responseKeyBytes = Base64.decode(sealResult.getString("responseKey"), Base64.NO_WRAP)
        val keyId = sealResult.getInt("keyId")
        val ephPubBytes = Base64.decode(sealResult.getString("ephPub"), Base64.NO_WRAP)
        val bodyBytes = Base64.decode(sealResult.getString("body"), Base64.NO_WRAP)

        // 5. POST /gtag.event
        val responseBody = postSealedBody(bodyBytes)
        Log.d(TAG, "POST /gtag.event HTTP response length=${responseBody.size}")

        // 6. Decrypt response
        val respAad = RESP_AAD_PREFIX +
            byteArrayOf(0x00, 0x02, keyId.toByte()) +
            ephPubBytes

        val plaintext = aesGcmDecrypt(responseKeyBytes, responseBody, respAad)
        val respJson = JSONObject(plaintext.toString(Charsets.UTF_8))
        Log.d(TAG, "decrypted response: $respJson")

        // 7. Parse streams
        parseVideo(respJson)
    }

    // ─────────────────────────── helpers ─────────────────────────────────────

    /** GET /_m → AES-GCM decrypt → JSONObject */
    private fun fetchState(): JSONObject {
        val request = Request.Builder()
            .url("$mainUrl/_m")
            .header("User-Agent", USER_AGENT)
            .header("Origin", mainUrl)
            .header("Referer", "$mainUrl/")
            .build()

        val encryptedToken = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("Embedbandit /_m HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw Exception("Embedbandit /_m empty body")
            JSONObject(body).getString("v")
        }

        val keyBytes = decodeB64Url(STATE_KEY_B64)
        val dataBytes = decodeB64Url(encryptedToken)
        val plaintext = aesGcmDecrypt(keyBytes, dataBytes, STATE_AAD)
        return JSONObject(plaintext.toString(Charsets.UTF_8))
    }

    /** Download lumen.wasm; cache in app's cacheDir keyed by wasmPath so rotated WASMs are re-fetched. */
    private fun downloadWasm(url: String, wasmPath: String): ByteArray {
        val safeName = "embedbandit_" + wasmPath.trim('/').replace("/", "_") + ".wasm"
        val cacheFile = File(StreamFlixApp.instance.cacheDir, safeName)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            Log.d(TAG, "WASM loaded from cache (${cacheFile.length()} bytes)")
            return cacheFile.readBytes()
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        val bytes = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("Embedbandit WASM download HTTP ${resp.code}")
            resp.body?.bytes() ?: throw Exception("Embedbandit WASM empty body")
        }
        cacheFile.writeBytes(bytes)
        Log.d(TAG, "WASM downloaded and cached (${bytes.size} bytes)")
        return bytes
    }

    /** POST /gtag.event with the sealed body bytes; returns raw response bytes for decryption. */
    private fun postSealedBody(body: ByteArray): ByteArray {
        val requestBody = body.toRequestBody("text/plain;charset=UTF-8".toMediaType())
        val request = Request.Builder()
            .url("$mainUrl/gtag.event")
            .post(requestBody)
            .header("User-Agent", USER_AGENT)
            .header("Origin", mainUrl)
            .header("Referer", "$mainUrl/")
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("Embedbandit /gtag.event HTTP ${resp.code}")
            resp.body?.bytes() ?: throw Exception("Embedbandit /gtag.event empty body")
        }
    }

    /** Parse the decrypted API response into a Video object. */
    private fun parseVideo(json: JSONObject): Video {
        val data = json.optJSONObject("data") ?: throw Exception("Embedbandit: no data field")
        val streams = data.optJSONArray("streams") ?: throw Exception("Embedbandit: no streams")
        if (streams.length() == 0) throw Exception("Embedbandit: streams array is empty")

        // Pick the stream with the highest numeric resolution automatically
        val streamList = (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }
        val best = streamList.maxByOrNull { qualityToInt(it.optString("quality")) }
            ?: throw Exception("Embedbandit: no valid stream entry")
        val streamUrl = best.optString("url").takeIf { it.isNotBlank() }
            ?: throw Exception("Embedbandit: stream url is blank")

        // Parse subtitles
        val subtitlesList = mutableListOf<Video.Subtitle>()
        val subtitlesArr = best.optJSONArray("subtitles")
        if (subtitlesArr != null) {
            for (i in 0 until subtitlesArr.length()) {
                val sub = subtitlesArr.optJSONObject(i) ?: continue
                val label = sub.optString("label").ifEmpty { sub.optString("lang", "Subtitle") }
                val url = sub.optString("url").takeIf { it.isNotBlank() } ?: continue
                subtitlesList.add(Video.Subtitle(label, url))
            }
        }

        Log.d(TAG, "stream selected: $streamUrl (${best.optString("quality")}), ${subtitlesList.size} subtitle(s)")

        return Video(
            source = streamUrl,
            type = MimeTypes.APPLICATION_M3U8,
            subtitles = subtitlesList,
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl
            )
        )
    }

    // ─────────────────────── WebView WASM bridge ──────────────────────────────

    /**
     * Runs the WASM module inside a temporary WebView using Chromium's native
     * WebAssembly runtime, then destroys the WebView once done.
     *
     * The JS instantiates the WASM module, calls seal_request(), and posts the
     * result back via the Android.onResult() JavascriptInterface.
     */
    private object EmbedbanditWasmBridge {
        private val mutex = Mutex()

        /** Run seal_request inside WebView; returns the result JSON object. */
        suspend fun seal(inputJson: String, wasmBytes: ByteArray): JSONObject {
            val wasmBase64 = Base64.encodeToString(wasmBytes, Base64.NO_WRAP)
            val escaped = inputJson.replace("\\", "\\\\").replace("'", "\\'")

            val deferred = CompletableDeferred<String>()

            return mutex.withLock {
                withContext(Dispatchers.Main) {
                    val ctx = StreamFlixApp.instance
                    val wv = WebView(ctx)
                    wv.settings.javaScriptEnabled = true
                    wv.settings.userAgentString = USER_AGENT

                    val bridge = object {
                        @JavascriptInterface
                        fun onResult(json: String) {
                            if (deferred.isActive) deferred.complete(json)
                        }

                        @JavascriptInterface
                        fun onError(msg: String) {
                            if (deferred.isActive) deferred.completeExceptionally(Exception("WASM error: $msg"))
                        }
                    }
                    wv.addJavascriptInterface(bridge, "Android")

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            // Page loaded; now inject and run our WASM script
                            val script = buildWasmScript(wasmBase64, escaped)
                            view?.evaluateJavascript(script, null)
                        }
                    }

                    // Load with https:// base URL so WebAssembly & crypto.getRandomValues work in a secure context
                    wv.loadDataWithBaseURL("https://embedbandit.com/", "<html><body></body></html>", "text/html", "UTF-8", null)

                    try {
                        val resultJson = withTimeout(20_000L) { deferred.await() }
                        JSONObject(resultJson)
                    } finally {
                        wv.destroy()
                    }
                }
            }
        }

        /**
         * Builds the JavaScript that:
         *  1. Decodes the base64-encoded WASM bytes
         *  2. Instantiates the WebAssembly module
         *  3. Calls seal_request with the JSON input + 44 random bytes
         *  4. Returns {responseKey, keyId, ephPub, body} as a JSON string via Android.onResult()
         */
        private fun buildWasmScript(wasmBase64: String, escapedInput: String): String = """
(function() {
    try {
        function b64ToU8(b64) {
            var bin = atob(b64), u8 = new Uint8Array(bin.length);
            for (var i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
            return u8;
        }
        function u8ToB64(u8) {
            var bin = '';
            for (var i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
            return btoa(bin);
        }

        var wasmBytes = b64ToU8('$wasmBase64');
        var inputStr  = '$escapedInput';

        WebAssembly.instantiate(wasmBytes, {}).then(function(result) {
            try {
                var exp    = result.instance.exports;
                var mem    = exp.memory;
                var input  = new TextEncoder().encode(inputStr);
                var rand   = new Uint8Array(44);
                crypto.getRandomValues(rand);

                var outMax  = input.length + 256;
                var inPtr   = exp.alloc(input.length);
                var randPtr = exp.alloc(44);
                var outPtr  = exp.alloc(outMax);

                new Uint8Array(mem.buffer).set(input, inPtr);
                new Uint8Array(mem.buffer).set(rand,  randPtr);

                var outLen = exp.seal_request(inPtr, input.length, randPtr, 44, outPtr, outMax);

                var raw = new Uint8Array(mem.buffer).slice(outPtr, outPtr + outLen);

                exp.dealloc(inPtr,   input.length);
                exp.dealloc(randPtr, 44);
                exp.dealloc(outPtr,  outMax);

                // Output layout: [32B responseKey][1B keyId][65B ephPub][body...]
                var responseKey = u8ToB64(raw.slice(0, 32));
                var keyId       = raw[32];
                var ephPub      = u8ToB64(raw.slice(33, 98));
                var body        = u8ToB64(raw.slice(98));

                Android.onResult(JSON.stringify({
                    responseKey: responseKey,
                    keyId:       keyId,
                    ephPub:      ephPub,
                    body:        body
                }));
            } catch(e) {
                Android.onError('instantiate callback: ' + e);
            }
        }).catch(function(e) {
            Android.onError('WebAssembly.instantiate: ' + e);
        });
    } catch(e) {
        Android.onError('outer: ' + e);
    }
})();
""".trimIndent()
    }
}
