package com.streamflixreborn.streamflix.extractors

import android.util.Log
import androidx.media3.common.MimeTypes
import com.streamflixreborn.streamflix.models.Video
import com.streamflixreborn.streamflix.utils.DnsResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class TurbovioExtractor : Extractor() {

    override val name = "Turbovio"
    override val mainUrl = "https://turboembed.com"

    companion object {
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        private val KEY_CHARS = listOf("𝕊", "𝔼", "𝕮", "𝚁", "𝔼", "𝚃", "𝓚", "𝓔", "𝓨", "𝟙", "𝟚", "𝟛")
        private val SALT_CHARS = listOf("🔐", "🗝️", "🔑", "🚪", "🛡️", "⚡")

        fun generateKey(): String {
            val sb = StringBuilder()
            for (c in KEY_CHARS) {
                sb.append(Integer.toHexString(c.codePointAt(0)))
            }
            val dayTs = System.currentTimeMillis() / 86400000L
            sb.append(java.lang.Long.toHexString(dayTs))
            val raw = sb.toString()
            return if (raw.length >= 32) raw.substring(0, 32) else raw.padEnd(32, '0')
        }

        fun generateIV(domainOrUrl: String = ""): String {
            val sb = StringBuilder()
            for (c in SALT_CHARS) {
                sb.append(Integer.toHexString(c.codePointAt(0)))
            }
            val host = domainOrUrl.substringAfter("://").substringBefore("/")
            if (host.isNotEmpty()) {
                val bytes = host.toByteArray(Charsets.UTF_8)
                for (b in bytes) {
                    sb.append(String.format("%02x", b))
                }
            }
            val raw = sb.toString()
            return if (raw.length > 32) raw.substring(0, 32) else raw.padEnd(32, '0')
        }

        fun encrypt(plaintext: String, domainOrUrl: String = ""): String {
            val key = hexStringToByteArray(generateKey())
            val iv = hexStringToByteArray(generateIV(domainOrUrl))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            return encrypted.joinToString("") { String.format("%02x", it) }
        }

        fun decrypt(ciphertextHex: String, domainOrUrl: String = ""): String {
            val key = hexStringToByteArray(generateKey())
            val iv = hexStringToByteArray(generateIV(domainOrUrl))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val decrypted = cipher.doFinal(hexStringToByteArray(ciphertextHex))
            return String(decrypted, Charsets.UTF_8)
        }

        private fun hexStringToByteArray(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "Invalid hex string length" }
            val len = hex.length
            val data = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                data[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
                i += 2
            }
            return data
        }
    }

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .dns(DnsResolver.doh)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    override suspend fun extract(link: String): Video = withContext(Dispatchers.IO) {
        val id = link.trimEnd('/').substringAfterLast('/')
        if (id.isBlank()) throw IllegalArgumentException("Turbovio: ID not found in link: $link")

        val referer = "$mainUrl/$id"

        // 1. Fetch subtitles if available
        val subtitlesList = mutableListOf<Video.Subtitle>()
        try {
            val metaReq = Request.Builder()
                .url("$mainUrl/api/stream?s=$id")
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Referer", referer)
                .header("Accept", "application/json, text/plain, */*")
                .build()

            httpClient.newCall(metaReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val subsArray = JSONObject(body).optJSONObject("data")?.optJSONArray("subtitles")
                    if (subsArray != null) {
                        for (i in 0 until subsArray.length()) {
                            val subObj = subsArray.optJSONObject(i) ?: continue
                            val subUrl = subObj.optString("url")
                            val subLang = subObj.optString("lang").ifBlank { "Subtitle ${i + 1}" }
                            if (subUrl.isNotBlank()) {
                                subtitlesList.add(Video.Subtitle(label = subLang, file = subUrl))
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("TurbovioExtractor", "Failed to fetch subtitles: ${e.message}")
        }

        // 2. Encrypt ID and call /api/stream/tracking?c={encrypted}
        val encryptedId = encrypt(id, mainUrl)
        val trackingReq = Request.Builder()
            .url("$mainUrl/api/stream/tracking?c=$encryptedId")
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .build()

        val xTracking = httpClient.newCall(trackingReq).execute().use { resp ->
            resp.header("x-tracking") ?: resp.header("X-Tracking")
        } ?: throw IllegalStateException("Turbovio: 'x-tracking' header not found in tracking response")

        val decryptedTracking = decrypt(xTracking, mainUrl)
        val trackingObj = JSONObject(decryptedTracking)
        val streamObj = trackingObj.optJSONObject("stream")
            ?: throw IllegalStateException("Turbovio: 'stream' object missing in tracking response")

        // Priority matching JS bundle: ["tiktok", "hls", "direct"]
        val videoUrl = streamObj.optString("tiktok").takeIf { it.isNotBlank() }
            ?: streamObj.optString("hls").takeIf { it.isNotBlank() }
            ?: streamObj.optString("direct").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Turbovio: No valid video source found")

        Video(
            source = videoUrl,
            type = MimeTypes.APPLICATION_M3U8,
            subtitles = subtitlesList,
            headers = mapOf(
                "User-Agent" to DEFAULT_USER_AGENT,
                "Referer" to "$mainUrl/"
            )
        )
    }
}

