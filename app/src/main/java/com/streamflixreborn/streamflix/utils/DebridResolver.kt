package com.streamflixreborn.streamflix.utils

import android.util.Log
import com.streamflixreborn.streamflix.BuildConfig
import com.streamflixreborn.streamflix.models.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Risolve un magnet link in un URL diretto riproducibile da ExoPlayer tramite un
 * servizio debrid (TorBox, poi Real-Debrid). Le chiavi arrivano da BuildConfig
 * (local.properties / secrets GitHub Actions) e sono entrambe opzionali: senza
 * nessuna chiave la riproduzione dei torrent non è possibile e viene lanciata
 * un'eccezione con messaggio chiaro, che il player mostra all'utente.
 *
 * I provider torrent possono codificare un hint episodio nel server id con il
 * formato "tchint:{S01E02|}:{magnet}", così la risoluzione sceglie il file
 * giusto dentro un pack di stagione.
 */
object DebridResolver {

    private const val TAG = "DebridResolver"

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val videoExtensions = setOf("mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "mpg", "mpeg", "wmv")

    val torBoxApiKey: String get() = cleanKey(BuildConfig.TORBOX_API_KEY)
    val realDebridApiKey: String get() = cleanKey(BuildConfig.REALDEBRID_API_KEY)

    fun hasAnyKey(): Boolean = torBoxApiKey.isNotEmpty() || realDebridApiKey.isNotEmpty()

    private fun cleanKey(value: String?): String =
        value?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: ""

    private data class TorrentFile(
        val id: String,
        val name: String,
        val size: Long,
        val link: String? = null,
    )

    /**
     * Punto di ingresso per i provider: prende un Video.Server (magnet in src o
     * in id, oppure id 40-hex, oppure formato "tchint:hint:target") e restituisce
     * il Video diretto ottenuto dal debrid.
     */
    suspend fun resolveServer(server: Video.Server): Video {
        val (hint, target) = parseServerTarget(server)
        val magnet = toMagnet(target)
            ?: throw Exception(
                "Server torrent senza magnet valido: per riprodurre i torrent serve " +
                    "una chiave API TorrentClaw gratuita (per i magnet da TorrentClaw) " +
                    "e una chiave debrid TorBox o Real-Debrid."
            )
        return resolveMagnet(magnet, hint)
    }

    private fun parseServerTarget(server: Video.Server): Pair<String?, String> {
        val id = server.id
        if (id.startsWith("tchint:")) {
            val parts = id.split(":", limit = 3)
            if (parts.size == 3) {
                return parts[1].ifBlank { null } to parts[2]
            }
        }
        val target = server.src.ifBlank { server.id }
        return null to target
    }

    private fun toMagnet(target: String): String? {
        val t = target.trim()
        return when {
            t.startsWith("magnet:") -> t
            t.matches(Regex("[a-fA-F0-9]{40}")) -> "magnet:?xt=urn:btih:$t"
            else -> null
        }
    }

    suspend fun resolveMagnet(magnet: String, episodeHint: String? = null): Video =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<String>()

            if (torBoxApiKey.isNotEmpty()) {
                try {
                    val url = resolveWithTorBox(magnet, episodeHint)
                    if (!url.isNullOrBlank()) return@withContext Video(source = url)
                    errors.add("TorBox: nessun link diretto")
                } catch (e: Exception) {
                    Log.w(TAG, "TorBox failed: ${e.message}", e)
                    errors.add("TorBox: ${e.message}")
                }
            }

            if (realDebridApiKey.isNotEmpty()) {
                try {
                    val url = resolveWithRealDebrid(magnet, episodeHint)
                    if (!url.isNullOrBlank()) return@withContext Video(source = url)
                    errors.add("Real-Debrid: nessun link diretto")
                } catch (e: Exception) {
                    Log.w(TAG, "Real-Debrid failed: ${e.message}", e)
                    errors.add("Real-Debrid: ${e.message}")
                }
            }

            throw Exception(
                "Impossibile riprodurre il torrent. " +
                    if (errors.isEmpty())
                        "Nessuna chiave debrid configurata: imposta TORBOX_API_KEY o " +
                            "REALDEBRID_API_KEY nei secrets del repo GitHub (fork) per abilitare la riproduzione."
                    else "Errori debrid: ${errors.joinToString("; ")}"
            )
        }

    // ---------------------------------------------------------------- TorBox

    private fun resolveWithTorBox(magnet: String, hint: String?): String? {
        val key = torBoxApiKey
        val magnetHash = extractInfoHash(magnet)

        // 1) Aggiungi il magnet (idempotente: se già presente restituisce il torrent esistente)
        val addUrl = "https://api.torbox.app/v1/api/torrents/createtorrent" +
            "?magnet=${urlEnc(magnet)}&seed=0"
        val addResp = httpPost(addUrl, key)
        val torrentId = parseTorBoxTorrentId(addResp)
        Log.d(TAG, "TorBox addMagnet -> torrent_id=$torrentId")

        // 2) Polling dello stato finché i file non sono scaricabili
        repeat(36) { attempt ->
            val listUrl = if (torrentId != null)
                "https://api.torbox.app/v1/api/torrents/mylist?id=$torrentId"
            else
                "https://api.torbox.app/v1/api/torrents/mylist?magnet=${urlEnc(magnet)}"
            val listResp = httpGet(listUrl, key)
            val torrent = findTorBoxTorrent(listResp, torrentId, magnetHash)
            if (torrent != null) {
                val files = parseTorBoxFiles(torrent)
                val state = torrent.optInt("download_state", -1)
                val progress = torrent.optDouble("progress", 0.0)
                Log.d(TAG, "TorBox attempt=$attempt state=$state progress=$progress files=${files.size}")
                if (files.isNotEmpty() && (state >= 2 || progress >= 1.0)) {
                    val file = pickFile(files, hint) ?: return null
                    return requestTorBoxDownload(key, torrent.optLong("id", torrentId ?: 0L), file.id)
                }
                if (files.isNotEmpty() && attempt >= 20) {
                    // Dopo ~50s accettiamo anche file già elencati (stato incompleto lato API)
                    val file = pickFile(files, hint) ?: return null
                    return requestTorBoxDownload(key, torrent.optLong("id", torrentId ?: 0L), file.id)
                }
            }
            delayBlocking(2500)
        }
        return null
    }

    private fun parseTorBoxTorrentId(body: String): Long? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.opt("data") ?: return null
        return when (data) {
            is JSONObject -> data.optJSONObject("torrent")?.optLong("id")?.takeIf { it > 0 }
                ?: data.optLong("id").takeIf { it > 0 }
            is JSONArray -> data.optJSONObject(0)?.optLong("id")?.takeIf { it > 0 }
            else -> null
        }
    }

    private fun findTorBoxTorrent(body: String, torrentId: Long?, magnetHash: String?): JSONObject? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.opt("data") ?: return null
        val array: JSONArray = when (data) {
            is JSONArray -> data
            is JSONObject -> return data
            else -> return null
        }
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (torrentId != null && obj.optLong("id") == torrentId) return obj
            val hash = obj.optString("hash")
            if (magnetHash != null && hash.equals(magnetHash, ignoreCase = true)) return obj
        }
        return if (array.length() > 0) array.optJSONObject(0) else null
    }

    private fun parseTorBoxFiles(torrent: JSONObject): List<TorrentFile> {
        val files = torrent.optJSONArray("files") ?: return emptyList()
        val result = mutableListOf<TorrentFile>()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            result.add(
                TorrentFile(
                    id = f.optLong("id").toString(),
                    name = f.optString("name"),
                    size = f.optLong("size"),
                )
            )
        }
        return result
    }

    private fun requestTorBoxDownload(key: String, torrentId: Long, fileId: String): String? {
        val url = "https://api.torbox.app/v1/api/torrents/requestdownload" +
            "?torrent_id=$torrentId&file_id=$fileId&zip_link=false"
        val body = httpPost(url, key)
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return when (val data = root.opt("data")) {
            is JSONArray -> data.optString(0).takeIf { it.startsWith("http") }
            is JSONObject -> data.optString("download_link").takeIf { it.startsWith("http") }
                ?: data.optString("url").takeIf { it.startsWith("http") }
            is String -> data.takeIf { it.startsWith("http") }
            else -> Regex("https?://[^\"\\s]+").find(body)?.value
        }
    }

    // ------------------------------------------------------------ Real-Debrid

    private fun resolveWithRealDebrid(magnet: String, hint: String?): String? {
        val key = realDebridApiKey

        // 1) Aggiungi magnet
        val addBody = httpPostForm(
            "https://api.real-debrid.com/rest/1.0/torrents/addMagnet",
            key,
            mapOf("magnet" to magnet),
        )
        val torrentId = JSONObject(addBody).optString("id").takeIf { it.isNotBlank() }
            ?: throw Exception("Real-Debrid: id torrent mancante")

        // 2) Polling stato
        repeat(30) { attempt ->
            val infoBody = httpGet("https://api.real-debrid.com/rest/1.0/torrents/info/$torrentId", key)
            val info = JSONObject(infoBody)
            val status = info.optString("status")
            Log.d(TAG, "Real-Debrid attempt=$attempt status=$status")
            when (status) {
                "waiting_files_selection" -> {
                    httpPostForm(
                        "https://api.real-debrid.com/rest/1.0/torrents/selectFiles/$torrentId",
                        key,
                        mapOf("files" to "all"),
                    )
                }
                "downloaded" -> {
                    val files = parseRealDebridFiles(info)
                    val file = pickFile(files, hint) ?: return null
                    val link = file.link?.takeIf { it.startsWith("http") } ?: return null
                    // Unrestrict per ottenere l'URL finale stabile
                    val unrestrict = runCatching {
                        val body = httpGet(
                            "https://api.real-debrid.com/rest/1.0/unrestrict/link?link=${urlEnc(link)}",
                            key,
                        )
                        JSONObject(body).optString("download").takeIf { it.startsWith("http") }
                    }.getOrNull()
                    return unrestrict ?: link
                }
                "magnet_error", "error", "virus", "dead" ->
                    throw Exception("Real-Debrid: torrent non valido ($status)")
                else -> Unit
            }
            delayBlocking(3000)
        }
        return null
    }

    private fun parseRealDebridFiles(info: JSONObject): List<TorrentFile> {
        val files = info.optJSONArray("files") ?: return emptyList()
        val result = mutableListOf<TorrentFile>()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            result.add(
                TorrentFile(
                    id = f.optString("id"),
                    name = f.optString("path"),
                    size = f.optLong("bytes"),
                    link = f.optString("link").takeIf { it.isNotBlank() },
                )
            )
        }
        return result
    }

    // ---------------------------------------------------------------- helpers

    private fun pickFile(files: List<TorrentFile>, hint: String?): TorrentFile? {
        val videos = files.filter { file ->
            file.name.substringAfterLast('.', "").lowercase() in videoExtensions
        }
        val pool = videos.ifEmpty { files }
        if (pool.isEmpty()) return null

        if (!hint.isNullOrBlank()) {
            val variants = hintVariants(hint)
            val match = pool.firstOrNull { file ->
                val normalized = normalize(file.name)
                variants.any { normalized.contains(it) }
            }
            if (match != null) return match
        }
        return pool.maxByOrNull { it.size }
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun hintVariants(hint: String): Set<String> {
        val normalized = normalize(hint)
        val variants = mutableSetOf(normalized)
        // "S01E02" -> anche "s1e2"
        val m = Regex("""s(\d{1,2})e(\d{1,3})""").find(normalized)
        if (m != null) {
            val s = m.groupValues[1].trimStart('0').ifEmpty { "0" }
            val e = m.groupValues[2].trimStart('0').ifEmpty { "0" }
            variants.add("s${s}e${e}")
            variants.add("${s}x${e}")
            variants.add("${normalize(m.groupValues[1])}x${normalize(m.groupValues[2])}")
        }
        return variants
    }

    private fun extractInfoHash(magnet: String): String? {
        val decoded = runCatching { URLDecoder.decode(magnet, "UTF-8") }.getOrDefault(magnet)
        return Regex("""btih:([a-fA-F0-9]{40}|[a-zA-Z2-7]{32})""").find(decoded)?.groupValues?.get(1)
    }

    private fun httpGet(url: String, apiKey: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("User-Agent", "StreamFlix/1.7.259")
            .get()
            .build()
        return execute(request)
    }

    private fun httpPost(url: String, apiKey: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("User-Agent", "StreamFlix/1.7.259")
            .post(FormBody.Builder().build())
            .build()
        return execute(request)
    }

    private fun httpPostForm(url: String, apiKey: String, params: Map<String, String>): String {
        val builder = FormBody.Builder()
        params.forEach { (k, v) -> builder.add(k, v) }
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("User-Agent", "StreamFlix/1.7.259")
            .post(builder.build())
            .build()
        return execute(request)
    }

    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw Exception("HTTP ${response.code}: ${body.take(200)}")
            }
            return body
        }
    }

    private fun urlEnc(value: String): String = URLEncoder.encode(value, "UTF-8")

    // Solo per i loop bloccanti dentro withContext(Dispatchers.IO)
    private fun delayBlocking(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
