package com.streamflixreborn.streamflix.utils

import android.util.Log
import com.github.se_bastiaan.torrentstream.StreamStatus
import com.github.se_bastiaan.torrentstream.Torrent
import com.github.se_bastiaan.torrentstream.TorrentOptions
import com.streamflixreborn.streamflix.StreamFlixApp
import com.streamflixreborn.streamflix.models.Video
import com.github.se_bastiaan.torrentstreamserver.TorrentServerListener
import com.github.se_bastiaan.torrentstreamserver.TorrentStreamServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URLEncoder

/**
 * Risolve un magnet in un URL HTTP locale riproducibile da ExoPlayer, senza
 * nessuna chiave API/debrid: usa il motore torrent in-app (TorrentStream +
 * TorrentStreamServer vendorizzati, vedi NOTICE.TORRENTSTREAM.txt) che
 * scarica i pezzi in streaming e li serve da 127.0.0.1 con supporto Range,
 * esattamente come un server di un provider "normale".
 *
 * Se sono configurate chiavi debrid (TorBox/Real-Debrid) vengono usate come
 * fallback quando lo streaming P2P fallisce; senza chiavi non serve nulla.
 *
 * I provider torrent possono codificare un hint episodio nel server id con il
 * formato "tchint:{S01E02|}:{magnet}".
 */
object TorrentStreamResolver {

    private const val TAG = "TorrentStreamResolver"
    private const val TIMEOUT_MS = 180_000L

    @Volatile
    private var initialized = false

    /**
     * Punto di ingresso per i provider: prende un Video.Server (magnet in src
     * o in id, id 40-hex, oppure "tchint:hint:target") e restituisce il Video
     * con source = URL locale del server torrent in-app.
     */
    suspend fun resolveServer(server: Video.Server): Video {
        return try {
            resolveWithTorrentStream(server)
        } catch (e: Exception) {
            if (DebridResolver.hasAnyKey()) {
                Log.w(TAG, "Streaming P2P fallito (${e.message}), fallback debrid")
                DebridResolver.resolveServer(server)
            } else {
                throw e
            }
        }
    }

    private fun parseServerTarget(server: Video.Server): Pair<String?, String> {
        val id = server.id
        if (id.startsWith("tchint:")) {
            val parts = id.split(":", limit = 3)
            if (parts.size == 3) {
                return parts[1].ifBlank { null } to parts[2]
            }
        }
        return null to server.src.ifBlank { server.id }
    }

    private fun toMagnet(target: String): String? {
        val t = target.trim()
        return when {
            t.startsWith("magnet:") -> t
            t.matches(Regex("[a-fA-F0-9]{40}")) -> "magnet:?xt=urn:btih:$t"
            else -> null
        }
    }

    /**
     * I magnet presi dalle pagine web (o da API anonima) spesso non hanno
     * tracker: aggiungiamo i tracker pubblici principali così i metadati
     * arrivano anche senza DHT attivo.
     */
    private fun withPublicTrackers(magnet: String): String {
        if (magnet.contains("tr=")) return magnet
        val trackers = listOf(
            "udp://tracker.openbittorrent.com:80/announce",
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.torrent.eu.org:451/announce",
        )
        val separator = if (magnet.contains("?")) "&" else "?"
        return magnet + separator + trackers.joinToString("&") { "tr=${URLEncoder.encode(it, "UTF-8")}" }
    }

    private fun ensureInitialized(streamServer: TorrentStreamServer, saveDir: File) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            streamServer.setTorrentOptions(
                TorrentOptions.Builder()
                    .saveLocation(saveDir)
                    .removeFilesAfterStop(true)
                    .prepareSize(20 * 1024 * 1024L)
                    .build()
            )
            streamServer.setServerHost("127.0.0.1")
            streamServer.setServerPort(18080)
            streamServer.startTorrentStream()
            initialized = true
        }
    }

    private suspend fun resolveWithTorrentStream(server: Video.Server): Video =
        withContext(Dispatchers.IO) {
            val (hint, target) = parseServerTarget(server)
            val magnet = toMagnet(target)
                ?: throw Exception("Server torrent senza magnet valido (serve un magnet link dal provider).")
            val magnetWithTrackers = withPublicTrackers(magnet)

            val saveDir = File(StreamFlixApp.instance.cacheDir, "torrentstream").apply { mkdirs() }
            val streamServer = TorrentStreamServer.getInstance()
            ensureInitialized(streamServer, saveDir)

            val deferred = CompletableDeferred<String>()
            val listener = object : TorrentServerListener {
                override fun onServerReady(url: String) {
                    Log.d(TAG, "onServerReady: $url")
                    if (!deferred.isCompleted) deferred.complete(url)
                }

                override fun onStreamError(torrent: Torrent?, e: Exception?) {
                    Log.w(TAG, "onStreamError: ${e?.message}", e)
                    if (!deferred.isCompleted) {
                        deferred.completeExceptionally(
                            Exception("Streaming torrent non riuscito: ${e?.message ?: "errore sconosciuto"}")
                        )
                    }
                }

                override fun onStreamPrepared(torrent: Torrent?) {}
                override fun onStreamStarted(torrent: Torrent?) {}
                override fun onStreamReady(torrent: Torrent?) {
                    // L'URL arriva via onServerReady subito dopo.
                }

                override fun onStreamProgress(torrent: Torrent?, status: StreamStatus?) {}
                override fun onStreamStopped() {}
            }

            streamServer.addListener(listener)
            try {
                // Ferma eventuale stream precedente e libera la porta.
                streamServer.stopStream()
                delay(400)

                var started = false
                var lastError: Exception? = null
                for (port in listOf(18080, 18081, 18082)) {
                    try {
                        streamServer.setServerPort(port)
                        streamServer.startStream(magnetWithTrackers, hint.orEmpty())
                        started = true
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "startStream porta $port fallito: ${e.message}")
                        lastError = e
                        streamServer.stopStream()
                        delay(300)
                    }
                }
                if (!started) {
                    throw Exception("Avvio streaming torrent fallito: ${lastError?.message ?: "errore sconosciuto"}")
                }

                val url = withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
                if (url.isNullOrBlank()) {
                    streamServer.stopStream()
                    throw Exception(
                        "Timeout: nessun peer/metadato per questo torrent entro 3 minuti. " +
                            "Prova un altro server (più seeders) o riprova."
                    )
                }
                Video(source = url)
            } finally {
                streamServer.removeListener(listener)
            }
        }

    /** Ferma lo stream torrent corrente (chiamabile alla chiusura del player). */
    fun stop() {
        runCatching { TorrentStreamServer.getInstance().stopStream() }
            .onFailure { Log.w(TAG, "stopStream: ${it.message}") }
    }

}
