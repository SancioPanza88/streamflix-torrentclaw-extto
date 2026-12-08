package com.streamflixreborn.streamflix.extractors

import android.util.Base64
import android.util.Log
import com.streamflixreborn.streamflix.models.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VidLinkExtractor : Extractor() {

    override val name = "VidLink"
    override val mainUrl = "https://vidlink.pro"

    private val client = OkHttpClient()

    companion object {
        private const val TAG = "VidLinkExtractor"
        private const val SURGE_BASE = "https://surge.flooderrr.store"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

        // NaCl SecretBox key (from VidLink JS, module 5196 / fu.wasm)
        private val SECRET_KEY: ByteArray = byteArrayOf(
            0xc7.toByte(), 0x51.toByte(), 0x36.toByte(), 0xc5.toByte(),
            0x66.toByte(), 0x8b.toByte(), 0xbf.toByte(), 0xe6.toByte(),
            0x5a.toByte(), 0x7e.toByte(), 0xca.toByte(), 0xd4.toByte(),
            0x31.toByte(), 0xa7.toByte(), 0x45.toByte(), 0xdb.toByte(),
            0x68.toByte(), 0xb5.toByte(), 0xf3.toByte(), 0x81.toByte(),
            0x55.toByte(), 0x5b.toByte(), 0x38.toByte(), 0xd8.toByte(),
            0xf6.toByte(), 0xc6.toByte(), 0x99.toByte(), 0x44.toByte(),
            0x9c.toByte(), 0xf1.toByte(), 0x1f.toByte(), 0xcd.toByte()
        )

        // ─── XSalsa20-Poly1305 (NaCl SecretBox) pure Kotlin ──────────────────

        private fun secretBoxEncrypt(message: ByteArray, key: ByteArray): ByteArray {
            val nonce = ByteArray(24) // 24 zeros

            val subkey       = hSalsa20(key, nonce.copyOf(16))
            val salsa20Nonce = ByteArray(8)
            val keyStream    = salsa20KeyStream(subkey, salsa20Nonce, message.size + 32)

            val ciphertext = ByteArray(message.size)
            for (i in message.indices) {
                ciphertext[i] = (message[i].toInt() xor keyStream[i + 32].toInt()).toByte()
            }

            val mac = poly1305(keyStream.copyOf(32), ciphertext)
            return nonce + mac + ciphertext
        }

        private fun hSalsa20(key: ByteArray, nonce: ByteArray): ByteArray {
            val sigma = "expand 32-byte k".toByteArray(Charsets.US_ASCII)
            val x = IntArray(16)
            x[0]  = sigma.leInt(0);  x[1]  = key.leInt(0);   x[2]  = key.leInt(4)
            x[3]  = key.leInt(8);    x[4]  = key.leInt(12);  x[5]  = sigma.leInt(4)
            x[6]  = nonce.leInt(0);  x[7]  = nonce.leInt(4);  x[8]  = nonce.leInt(8)
            x[9]  = nonce.leInt(12); x[10] = sigma.leInt(8);  x[11] = key.leInt(16)
            x[12] = key.leInt(20);   x[13] = key.leInt(24);  x[14] = key.leInt(28)
            x[15] = sigma.leInt(12)
            repeat(10) { salsa20DoubleRound(x) }
            val out = ByteArray(32)
            out.putLeInt(0, x[0]);   out.putLeInt(4, x[5])
            out.putLeInt(8, x[10]);  out.putLeInt(12, x[15])
            out.putLeInt(16, x[6]);  out.putLeInt(20, x[7])
            out.putLeInt(24, x[8]);  out.putLeInt(28, x[9])
            return out
        }

        private fun salsa20KeyStream(key: ByteArray, nonce: ByteArray, length: Int): ByteArray {
            val sigma  = "expand 32-byte k".toByteArray(Charsets.US_ASCII)
            val result = ByteArray(length)
            var offset = 0
            var counter = 0L
            while (offset < length) {
                val x = IntArray(16)
                x[0]  = sigma.leInt(0); x[1]  = key.leInt(0);   x[2]  = key.leInt(4)
                x[3]  = key.leInt(8);   x[4]  = key.leInt(12);  x[5]  = sigma.leInt(4)
                x[6]  = nonce.leInt(0); x[7]  = nonce.leInt(4)
                x[8]  = (counter and 0xFFFFFFFFL).toInt()
                x[9]  = (counter ushr 32).toInt()
                x[10] = sigma.leInt(8); x[11] = key.leInt(16);  x[12] = key.leInt(20)
                x[13] = key.leInt(24);  x[14] = key.leInt(28);  x[15] = sigma.leInt(12)
                val z = x.copyOf()
                repeat(10) { salsa20DoubleRound(z) }
                val block = ByteArray(64)
                for (i in 0 until 16) block.putLeInt(i * 4, z[i] + x[i])
                val toCopy = minOf(64, length - offset)
                block.copyInto(result, offset, 0, toCopy)
                offset += toCopy
                counter++
            }
            return result
        }

        private fun salsa20DoubleRound(x: IntArray) {
            // Column round
            x[4]  = x[4]  xor rotl(x[0]  + x[12], 7)
            x[8]  = x[8]  xor rotl(x[4]  + x[0],  9)
            x[12] = x[12] xor rotl(x[8]  + x[4],  13)
            x[0]  = x[0]  xor rotl(x[12] + x[8],  18)
            x[9]  = x[9]  xor rotl(x[5]  + x[1],  7)
            x[13] = x[13] xor rotl(x[9]  + x[5],  9)
            x[1]  = x[1]  xor rotl(x[13] + x[9],  13)
            x[5]  = x[5]  xor rotl(x[1]  + x[13], 18)
            x[14] = x[14] xor rotl(x[10] + x[6],  7)
            x[2]  = x[2]  xor rotl(x[14] + x[10], 9)
            x[6]  = x[6]  xor rotl(x[2]  + x[14], 13)
            x[10] = x[10] xor rotl(x[6]  + x[2],  18)
            x[3]  = x[3]  xor rotl(x[15] + x[11], 7)
            x[7]  = x[7]  xor rotl(x[3]  + x[15], 9)
            x[11] = x[11] xor rotl(x[7]  + x[3],  13)
            x[15] = x[15] xor rotl(x[11] + x[7],  18)
            // Row round
            x[1]  = x[1]  xor rotl(x[0]  + x[3],  7)
            x[2]  = x[2]  xor rotl(x[1]  + x[0],  9)
            x[3]  = x[3]  xor rotl(x[2]  + x[1],  13)
            x[0]  = x[0]  xor rotl(x[3]  + x[2],  18)
            x[6]  = x[6]  xor rotl(x[5]  + x[4],  7)
            x[7]  = x[7]  xor rotl(x[6]  + x[5],  9)
            x[4]  = x[4]  xor rotl(x[7]  + x[6],  13)
            x[5]  = x[5]  xor rotl(x[4]  + x[7],  18)
            x[11] = x[11] xor rotl(x[10] + x[9],  7)
            x[8]  = x[8]  xor rotl(x[11] + x[10], 9)
            x[9]  = x[9]  xor rotl(x[8]  + x[11], 13)
            x[10] = x[10] xor rotl(x[9]  + x[8],  18)
            x[12] = x[12] xor rotl(x[15] + x[14], 7)
            x[13] = x[13] xor rotl(x[12] + x[15], 9)
            x[14] = x[14] xor rotl(x[13] + x[12], 13)
            x[15] = x[15] xor rotl(x[14] + x[13], 18)
        }

        private fun rotl(v: Int, n: Int): Int = (v shl n) or (v ushr (32 - n))

        private fun poly1305(key: ByteArray, msg: ByteArray): ByteArray {
            val p = java.math.BigInteger.valueOf(2).pow(130)
                .subtract(java.math.BigInteger.valueOf(5))
            var r = bytesLeBI(key, 0, 16)
            r = r.and(java.math.BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16))
            val s = bytesLeBI(key, 16, 16)
            var acc = java.math.BigInteger.ZERO
            var offset = 0
            while (offset < msg.size) {
                val chunkLen = minOf(16, msg.size - offset)
                val chunk = ByteArray(chunkLen + 1)
                msg.copyInto(chunk, 0, offset, offset + chunkLen)
                chunk[chunkLen] = 0x01
                acc = acc.add(bytesLeBI(chunk, 0, chunkLen + 1)).multiply(r).mod(p)
                offset += chunkLen
            }
            acc = acc.add(s)
            val out = ByteArray(16)
            val be = acc.toByteArray()
            val start = if (be[0] == 0.toByte()) 1 else 0
            val usable = be.size - start
            for (i in 0 until minOf(usable, 16)) {
                out[i] = be[be.size - 1 - i]
            }
            return out
        }

        private fun bytesLeBI(arr: ByteArray, offset: Int, len: Int): java.math.BigInteger {
            val be = ByteArray(len)
            for (i in 0 until len) be[len - 1 - i] = arr[offset + i]
            return java.math.BigInteger(1, be)
        }

        private fun ByteArray.leInt(offset: Int): Int =
            (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)

        private fun ByteArray.putLeInt(offset: Int, value: Int) {
            this[offset]     = (value         and 0xFF).toByte()
            this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            this[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            this[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        /**
         * Generates the VidLink API token for a given TMDB media ID.
         * Timestamp delta is exactly +120s as verified in VidLink's fu.wasm.
         */
        fun generateToken(mediaId: String): String {
            val timestamp = (System.currentTimeMillis() / 1000L) + 120L
            val tsBytes   = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(timestamp).array()
            val message   = mediaId.toByteArray(Charsets.UTF_8) + tsBytes
            val payload   = secretBoxEncrypt(message, SECRET_KEY)
            return Base64.encodeToString(
                payload,
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )
        }

        private fun base64UrlStr(s: String): String =
            Base64.encodeToString(
                s.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )

        /**
         * Builds the DASH proxy URL through surge.flooderrr.store with CloudFront cookies.
         * Format: https://surge.flooderrr.store/sacdn{path}?host={origin}&sc={base64url(cookie)}
         */
        fun buildDashProxyUrl(rawUrl: String, cookie: String): String {
            val parsed = URL(rawUrl)
            val origin = "${parsed.protocol}://${parsed.host}"
            val sc = base64UrlStr(cookie)
            return "$SURGE_BASE/sacdn${parsed.path}?host=$origin&sc=$sc"
        }
    }

    // ─── server() helper ─────────────────────────────────────────────────────

    fun server(videoType: Video.Type): Video.Server {
        return Video.Server(
            id   = name,
            name = name,
            src  = when (videoType) {
                is Video.Type.Movie   -> "$mainUrl/movie/${videoType.id}"
                is Video.Type.Episode -> "$mainUrl/tv/${videoType.tvShow.id}/${videoType.season.number}/${videoType.number}"
            },
        )
    }

    // ─── extract() ───────────────────────────────────────────────────────────

    override suspend fun extract(link: String): Video = withContext(Dispatchers.IO) {
        val path = URL(link).path.trimStart('/').split("/")
        val apiUrl = when (path[0]) {
            "movie" -> {
                val token = generateToken(path[1])
                "$mainUrl/api/b/movie/$token?multiLang=1"
            }
            "tv" -> {
                val token = generateToken(path[1])
                "$mainUrl/api/b/tv/$token/${path[2]}/${path[3]}?multiLang=1"
            }
            else -> throw IllegalArgumentException("Unknown VidLink URL format: $link")
        }

        Log.i(TAG, "[EXTRACTOR] -> Starting: VidLink (URL: $link)")
        Log.d(TAG, "[API] Requesting: $apiUrl")

        // CRITICAL: X-Playback-Environment must be "dash-hevc" to receive DASH stream with CloudFront cookies
        val request = Request.Builder()
            .url(apiUrl)
            .header("User-Agent",             USER_AGENT)
            .header("Origin",                 mainUrl)
            .header("Referer",                "$mainUrl/")
            .header("Accept",                 "application/json, text/plain, */*")
            .header("X-Playback-Environment", "dash-hevc")
            .build()

        val responseBody = client.newCall(request).execute().use { resp ->
            Log.d(TAG, "[API] Status: ${resp.code}")
            if (!resp.isSuccessful) throw Exception("VidLink API returned HTTP ${resp.code}")
            resp.body?.string() ?: throw Exception("VidLink API returned empty body")
        }

        val root   = JSONObject(responseBody)
        val stream = root.optJSONObject("stream") ?: root

        // Subtitles extraction
        val subtitles   = mutableListOf<Video.Subtitle>()
        val captionsArr = stream.optJSONArray("captions")
        if (captionsArr != null) {
            for (i in 0 until captionsArr.length()) {
                val cap  = captionsArr.getJSONObject(i)
                // "id" is a numeric caption id; the subtitle file is in "url".
                val file = cap.optString("url").ifEmpty { cap.optString("id") }
                if (!file.startsWith("http")) continue
                val lang = cap.optString("language")
                subtitles.add(Video.Subtitle(lang, file))
            }
        }

        val playlist     = stream.optString("playlist")
        val reqProxy     = stream.optBoolean("requiresProxy", false)
        val deliveryType = stream.optString("deliveryType", "")
        val playlistHdrs = stream.optJSONObject("playlistHeaders")
        val cookie       = playlistHdrs?.optString("Cookie") ?: playlistHdrs?.optString("cookie") ?: ""

        Log.i(TAG, "[VIDEO] deliveryType=$deliveryType | requiresProxy=$reqProxy | hasCookie=${cookie.isNotEmpty()}")

        val finalUrl = if (reqProxy && cookie.isNotEmpty() && (deliveryType == "dash" || playlist.contains(".mpd"))) {
            buildDashProxyUrl(playlist, cookie)
        } else if (playlist.isNotEmpty()) {
            playlist
        } else {
            throw Exception("VidLink: missing playlist in stream response")
        }

        Log.i(TAG, "[VIDEO] -> Extracted: $finalUrl")

        Video(
            source    = finalUrl,
            subtitles = subtitles,
            headers   = mapOf(
                "Referer"    to "$mainUrl/",
                "Origin"     to mainUrl,
                "User-Agent" to USER_AGENT,
            )
        )
    }
}
