package com.streamflixreborn.streamflix.providers

import android.util.Log
import com.streamflixreborn.streamflix.BuildConfig
import com.streamflixreborn.streamflix.adapters.AppAdapter
import com.streamflixreborn.streamflix.models.Category
import com.streamflixreborn.streamflix.models.Episode
import com.streamflixreborn.streamflix.models.Genre
import com.streamflixreborn.streamflix.models.Movie
import com.streamflixreborn.streamflix.models.People
import com.streamflixreborn.streamflix.models.Season
import com.streamflixreborn.streamflix.models.Show
import com.streamflixreborn.streamflix.models.TvShow
import com.streamflixreborn.streamflix.models.Video
import com.streamflixreborn.streamflix.utils.TorrentStreamResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Provider TorrentClaw (https://torrentclaw.com/it).
 *
 * Usa l'API pubblica documentata dal client ufficiale @torrentclaw/mcp:
 *   GET /api/v1/search?q=&type=&genre=&season=&episode=&sort=&page=&limit=
 *   GET /api/v1/popular?limit=&page=&locale=
 *   GET /api/v1/recent?limit=&page=
 * Header richiesti dall'API: User-Agent dedicato + "X-Search-Source: mcp|streamflix".
 *
 * Senza chiave API gratuita (TORRENTCLaw_API_KEY, https://torrentclaw.com/register)
 * l'API omette magnetUrl/infoHash: in quel caso i server vengono recuperati
 * facendo scrape della pagina web del contenuto (contentUrl), che in SSR
 * contiene i link magnet anche per i visitatori anonimi.
 *
 * La riproduzione dei magnet avviene SENZA chiavi tramite streaming torrent
 * in-app (TorrentStreamResolver: motore libtorrent + server HTTP locale per
 * ExoPlayer). Le chiavi debrid restano solo un fallback opzionale.
 */
object TorrentClawProvider : Provider {

    override val name: String = "TorrentClaw"
    override val baseUrl: String = "https://torrentclaw.com"
    override val logo: String = "https://torrentclaw.com/icon-512.png"
    override val language: String = "it"

    private const val TAG = "TorrentClawProvider"

    private val apiKey: String
        get() = BuildConfig.TORRENTCLAW_API_KEY.trim().takeIf { it.isNotEmpty() && it != "null" } ?: ""

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // ----------------------------------------------------------------- modelli

    private data class TcTorrent(
        val rawTitle: String,
        val quality: String?,
        val sizeBytes: Long,
        val seeders: Int,
        val magnet: String?,
        val infoHash: String?,
        val torrentUrl: String?,
        val source: String,
        val season: Int?,
        val episode: Int?,
    )

    private data class TcResult(
        val id: Int,
        val tmdbId: String?,
        val imdbId: String?,
        val type: String, // "movie" | "show"
        val title: String,
        val year: Int?,
        val overview: String?,
        val poster: String?,
        val backdrop: String?,
        val rating: Double?,
        val genres: List<String>,
        val contentUrl: String?,
        val torrents: List<TcTorrent>,
    )

    private data class ParsedId(
        val type: String,
        val resultId: Int?,
        val tmdbId: String?,
        val contentUrl: String?,
        val title: String,
    )

    // ---------------------------------------------------------------- parsing

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.optAnyString(key: String): String? {
        if (isNull(key)) return null
        return when (val v = opt(key)) {
            is Number -> v.toString()
            is String -> v.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun JSONObject.optLongOrNull(key: String): Long? {
        if (isNull(key)) return null
        return when (val v = opt(key)) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }

    private fun JSONObject.optIntOrNull(key: String): Int? =
        optLongOrNull(key)?.toInt()

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (isNull(key)) return null
        return when (val v = opt(key)) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull()
            else -> null
        }
    }

    private fun parseTorrent(obj: JSONObject): TcTorrent = TcTorrent(
        rawTitle = obj.optString("rawTitle").ifBlank { "Torrent" },
        quality = obj.optStringOrNull("quality"),
        sizeBytes = obj.optLongOrNull("sizeBytes") ?: 0L,
        seeders = obj.optIntOrNull("seeders") ?: 0,
        magnet = obj.optStringOrNull("magnetUrl"),
        infoHash = obj.optStringOrNull("infoHash"),
        torrentUrl = obj.optStringOrNull("torrentUrl"),
        source = obj.optString("source").ifBlank { "torrentclaw" },
        season = obj.optIntOrNull("season"),
        episode = obj.optIntOrNull("episode"),
    )

    private fun parseSearchResult(obj: JSONObject): TcResult {
        val torrents = mutableListOf<TcTorrent>()
        obj.optJSONArray("torrents")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { torrents.add(parseTorrent(it)) }
            }
        }
        val genres = mutableListOf<String>()
        obj.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { genres.add(it) }
        }
        return TcResult(
            id = obj.optInt("id"),
            tmdbId = obj.optAnyString("tmdbId"),
            imdbId = obj.optAnyString("imdbId"),
            type = obj.optString("contentType").ifBlank { "movie" },
            title = obj.optString("title"),
            year = obj.optIntOrNull("year"),
            overview = obj.optStringOrNull("overview"),
            poster = obj.optStringOrNull("posterUrl"),
            backdrop = obj.optStringOrNull("backdropUrl"),
            rating = obj.optDoubleOrNull("ratingTmdb")
                ?: obj.optDoubleOrNull("rating")
                ?: obj.optDoubleOrNull("ratingImdb"),
            genres = genres,
            contentUrl = obj.optStringOrNull("contentUrl"),
            torrents = torrents,
        )
    }

    /** Popular/recent hanno un payload più leggero (niente torrents/genres/contentUrl). */
    private fun parseLightResult(obj: JSONObject): TcResult = TcResult(
        id = obj.optInt("id"),
        tmdbId = obj.optAnyString("tmdbId"),
        imdbId = null,
        type = obj.optString("contentType").ifBlank { "movie" },
        title = obj.optString("title"),
        year = obj.optIntOrNull("year"),
        overview = obj.optStringOrNull("overview"),
        poster = obj.optStringOrNull("posterUrl"),
        backdrop = obj.optStringOrNull("backdropUrl"),
        rating = obj.optDoubleOrNull("ratingTmdb")
            ?: obj.optDoubleOrNull("rating")
            ?: obj.optDoubleOrNull("ratingImdb"),
        genres = emptyList(),
        contentUrl = obj.optStringOrNull("contentUrl"),
        torrents = emptyList(),
    )

    // ------------------------------------------------------------------- HTTP

    private suspend fun httpGetString(url: String, browserUa: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(url)
                .header("Accept", if (browserUa) "text/html" else "application/json")
                .header(
                    "User-Agent",
                    if (browserUa) "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36"
                    else "StreamFlix-TorrentClawProvider/1.7.259"
                )
            if (!browserUa) {
                builder.header("X-Search-Source", "streamflix")
                if (apiKey.isNotEmpty()) builder.header("Authorization", "Bearer $apiKey")
            }
            val request = builder.get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw Exception("TorrentClaw HTTP ${response.code} (${url.take(80)})")
                body
            }
        }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private suspend fun searchApi(
        query: String,
        type: String? = null,
        page: Int = 1,
        limit: Int = 20,
        genre: String? = null,
        season: Int? = null,
        episode: Int? = null,
    ): List<TcResult> {
        val params = mutableListOf("q=${enc(query)}", "page=$page", "limit=$limit", "sort=seeders")
        type?.let { params.add("type=${enc(it)}") }
        genre?.let { params.add("genre=${enc(it)}") }
        season?.let { params.add("season=$it") }
        episode?.let { params.add("episode=$it") }
        val body = httpGetString("$baseUrl/api/v1/search?${params.joinToString("&")}")
        val results = JSONObject(body).optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { i ->
            results.optJSONObject(i)?.let { parseSearchResult(it) }
        }
    }

    private suspend fun lightApi(path: String, page: Int, limit: Int): List<TcResult> {
        val body = httpGetString("$baseUrl$path?limit=$limit&page=$page&locale=it")
        val items = JSONObject(body).optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            items.optJSONObject(i)?.let { parseLightResult(it) }
        }
    }

    // ------------------------------------------------------------- id encoding
    // Formato: tc:{type}:{resultId}:{tmdbId}:{contentUrl}:{titolo URL-encoded}
    private fun encodeId(r: TcResult): String = listOf(
        "tc", r.type, r.id.toString(), r.tmdbId.orEmpty(),
        r.contentUrl.orEmpty(), enc(r.title),
    ).joinToString(":")

    private fun decodeId(id: String): ParsedId {
        val parts = id.split(":", limit = 6)
        fun String?.dec(): String = runCatching { URLDecoder.decode(this ?: "", "UTF-8") }.getOrDefault(this ?: "")
        return ParsedId(
            type = parts.getOrNull(1)?.ifBlank { "movie" } ?: "movie",
            resultId = parts.getOrNull(2)?.toIntOrNull(),
            tmdbId = parts.getOrNull(3)?.takeIf { it.isNotBlank() },
            contentUrl = parts.getOrNull(4)?.takeIf { it.isNotBlank() },
            title = parts.getOrNull(5).dec(),
        )
    }

    private fun normalizeTitle(value: String): String =
        value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    private fun toShow(r: TcResult): Show = if (r.type == "show") {
        TvShow(
            id = encodeId(r),
            title = r.title,
            overview = r.overview,
            released = r.year?.let { "$it-01-01" },
            rating = r.rating,
            poster = r.poster,
            banner = r.backdrop,
        )
    } else {
        Movie(
            id = encodeId(r),
            title = r.title,
            overview = r.overview,
            released = r.year?.let { "$it-01-01" },
            rating = r.rating,
            poster = r.poster,
            banner = r.backdrop,
        )
    }

    private suspend fun resolveResult(id: String): TcResult {
        val parsed = decodeId(id)
        val candidates = searchApi(parsed.title, type = parsed.type, page = 1, limit = 10)
        return candidates.firstOrNull { it.id == parsed.resultId }
            ?: candidates.firstOrNull { parsed.tmdbId != null && it.tmdbId == parsed.tmdbId }
            ?: candidates.firstOrNull { normalizeTitle(it.title) == normalizeTitle(parsed.title) }
            ?: candidates.firstOrNull()
            ?: throw Exception("TorrentClaw: contenuto non trovato per '${parsed.title}'")
    }

    /** Coppie (stagione, episodio) esplicite da campi API o dal nome release (S01E02 / 1x02). */
    private fun torrentSeasonEpisode(t: TcTorrent): Pair<Int?, Int?> {
        if (t.season != null || t.episode != null) return t.season to t.episode
        val raw = t.rawTitle
        Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""").find(raw)?.let {
            return it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
        }
        Regex("""\b(\d{1,2})x(\d{1,3})\b""").find(raw)?.let {
            return it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
        }
        return null to null
    }

    private fun buildSeasons(result: TcResult, showId: String): List<Season> {
        val bySeason = mutableMapOf<Int, MutableSet<Int>>()
        result.torrents.forEach { t ->
            val (s, e) = torrentSeasonEpisode(t)
            if (s != null && e != null && e > 0) {
                bySeason.getOrPut(s) { mutableSetOf() }.add(e)
            }
        }
        if (bySeason.isEmpty()) {
            return listOf(
                Season(
                    id = "$showId#season-1",
                    number = 1,
                    title = "Stagione 1",
                    episodes = listOf(
                        Episode(id = "$showId#s1e1", number = 1, title = "Episodio 1")
                    ),
                )
            )
        }
        return bySeason.toSortedMap().map { (seasonNumber, episodes) ->
            Season(
                id = "$showId#season-$seasonNumber",
                number = seasonNumber,
                title = "Stagione $seasonNumber",
                episodes = episodes.sorted().map { ep ->
                    Episode(
                        id = "$showId#s${seasonNumber}e$ep",
                        number = ep,
                        title = "Episodio $ep",
                    )
                },
            )
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "?"
        val gb = bytes / 1_000_000_000.0
        return if (gb >= 1.0) String.format(Locale.US, "%.1f GB", gb)
        else String.format(Locale.US, "%.0f MB", bytes / 1_000_000.0)
    }

    private fun serverName(t: TcTorrent): String {
        val parts = listOfNotNull(
            t.quality?.takeIf { it.isNotBlank() },
            formatSize(t.sizeBytes),
            "${t.seeders} seeders",
            t.source.takeIf { it.isNotBlank() },
        )
        return "TorrentClaw • ${parts.joinToString(" • ")} • ${t.rawTitle.take(60)}"
    }

    // ------------------------------------------------------------ Provider API

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()

        runCatching { lightApi("/api/v1/popular", page = 1, limit = 20) }
            .onSuccess { items ->
                if (items.isNotEmpty()) {
                    categories.add(Category(name = "Popolari su TorrentClaw", list = items.map { toShow(it) }))
                }
            }
            .onFailure { Log.w(TAG, "popular failed: ${it.message}") }

        runCatching { lightApi("/api/v1/recent", page = 1, limit = 20) }
            .onSuccess { items ->
                if (items.isNotEmpty()) {
                    categories.add(Category(name = "Aggiunti di recente", list = items.map { toShow(it) }))
                }
            }
            .onFailure { Log.w(TAG, "recent failed: ${it.message}") }

        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) {
            if (page > 1) return emptyList()
            return listOf(
                "Action", "Comedy", "Drama", "Horror", "Sci-Fi", "Animation",
                "Crime", "Thriller", "Romance", "Adventure", "Fantasy", "Mystery",
            ).map { Genre(id = "tcgenre:$it", name = it) }
        }
        return searchApi(query, page = page, limit = 20).map { toShow(it) }
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        searchApi("", type = "movie", page = page, limit = 20)
            .filter { it.type != "show" }
            .map { toShow(it) as Movie }

    override suspend fun getTvShows(page: Int): List<TvShow> =
        searchApi("", type = "show", page = page, limit = 20)
            .filter { it.type == "show" }
            .map { toShow(it) as TvShow }

    override suspend fun getMovie(id: String): Movie {
        val r = resolveResult(id)
        return Movie(
            id = id,
            title = r.title,
            overview = r.overview,
            released = r.year?.let { "$it-01-01" },
            rating = r.rating,
            poster = r.poster,
            banner = r.backdrop,
            imdbId = r.imdbId,
            quality = r.torrents.maxByOrNull { it.seeders }?.quality,
            genres = r.genres.map { Genre(id = "tcgenre:$it", name = it) },
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val r = resolveResult(id)
        return TvShow(
            id = id,
            title = r.title,
            overview = r.overview,
            released = r.year?.let { "$it-01-01" },
            rating = r.rating,
            poster = r.poster,
            banner = r.backdrop,
            imdbId = r.imdbId,
            seasons = buildSeasons(r, id),
            genres = r.genres.map { Genre(id = "tcgenre:$it", name = it) },
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.substringBefore("#")
        val seasonNumber = seasonId.substringAfter("#season-", "1").toIntOrNull() ?: 1
        val r = resolveResult(showId)
        val season = buildSeasons(r, showId).firstOrNull { it.number == seasonNumber }
        return season?.episodes ?: listOf(
            Episode(id = "$showId#s${seasonNumber}e1", number = 1, title = "Episodio 1")
        )
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val genreName = id.removePrefix("tcgenre:")
        val results = searchApi("", page = page, limit = 20, genre = genreName)
        return Genre(id = id, name = genreName, shows = results.map { toShow(it) })
    }

    override suspend fun getPeople(id: String, page: Int): People =
        People(id = id, name = "", filmography = emptyList())

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val (title, apiType, season, episode, hint) = when (videoType) {
            is Video.Type.Movie -> TitleQuery(videoType.title, "movie", null, null, null)
            is Video.Type.Episode -> TitleQuery(
                title = videoType.tvShow.title,
                type = "show",
                season = videoType.season.number,
                episode = videoType.number,
                hint = String.format(Locale.US, "S%02dE%02d", videoType.season.number, videoType.number),
            )
        }

        val results = runCatching {
            searchApi(title, type = apiType, page = 1, limit = 5, season = season, episode = episode)
        }.getOrDefault(emptyList())

        val result = results.firstOrNull { normalizeTitle(it.title) == normalizeTitle(title) }
            ?: results.firstOrNull()

        // 1) Via API: magnetUrl/infoHash presenti solo con chiave API gratuita.
        if (result != null) {
            val filtered = result.torrents.filter { t ->
                if (episode == null) true else {
                    val (_, ep) = torrentSeasonEpisode(t)
                    ep == null || ep == episode
                }
            }
            val sorted = filtered.sortedWith(
                compareByDescending<TcTorrent> { torrentSeasonEpisode(it).second == episode }
                    .thenByDescending { it.seeders }
            )
            val servers = sorted.mapNotNull { t ->
                val magnet = t.magnet
                    ?: t.infoHash?.let { "magnet:?xt=urn:btih:$it&dn=${enc(t.rawTitle)}" }
                val src = magnet ?: t.torrentUrl ?: return@mapNotNull null
                Video.Server(
                    id = "tchint:${hint.orEmpty()}:$src",
                    name = serverName(t),
                    src = src,
                )
            }
            if (servers.isNotEmpty()) return servers.distinctBy { it.src }.take(25)
        }

        // 2) Fallback anonimo: scrape della pagina web del contenuto (SSR con magnet).
        val contentUrl = result?.contentUrl
        if (!contentUrl.isNullOrBlank()) {
            return scrapeServersFromWebPage(contentUrl, hint, season, episode)
        }

        if (apiKey.isEmpty()) {
            Log.w(TAG, "Nessun magnet disponibile: registrarsi gratis su torrentclaw.com/register e impostare TORRENTCLAW_API_KEY")
        }
        return emptyList()
    }

    private data class TitleQuery(
        val title: String,
        val type: String,
        val season: Int?,
        val episode: Int?,
        val hint: String?,
    )

    private suspend fun scrapeServersFromWebPage(
        contentUrl: String,
        hint: String?,
        season: Int?,
        episode: Int?,
    ): List<Video.Server> {
        val pageUrl = if (contentUrl.startsWith("http")) contentUrl else "$baseUrl$contentUrl"
        val html = runCatching { httpGetString(pageUrl, browserUa = true) }
            .getOrElse { Log.w(TAG, "scrape page failed: ${it.message}"); return emptyList() }
        val doc = Jsoup.parse(html, baseUrl)

        val servers = mutableListOf<Video.Server>()
        val seen = mutableSetOf<String>()
        for (anchor in doc.select("a[href^='magnet:']")) {
            val magnet = anchor.attr("href").replace("&amp;", "&").trim()
            if (magnet.isBlank() || !seen.add(magnet)) continue

            // Testo della riga/card più vicina, per nome leggibile e filtro episodio SxxExx
            var text = anchor.text().trim()
            var node = anchor.parent()
            var depth = 0
            while (node != null && depth < 5) {
                val candidate = node.text().trim()
                if (candidate.length > text.length) text = candidate
                if (candidate.length >= 30) break
                node = node.parent()
                depth++
            }
            val rowText = text.replace(Regex("\\s+"), " ")

            if (episode != null) {
                val m = Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""").find(rowText)
                    ?: Regex("""\b(\d{1,2})x(\d{1,3})\b""").find(rowText)
                if (m != null) {
                    val epSeason = m.groupValues[1].toIntOrNull()
                    val epNumber = m.groupValues[2].toIntOrNull()
                    if (epNumber != episode || (season != null && epSeason != season)) continue
                }
            }

            val label = rowText.take(100).ifBlank { "Magnet" }
            servers.add(
                Video.Server(
                    id = "tchint:${hint.orEmpty()}:$magnet",
                    name = "TorrentClaw • $label",
                    src = magnet,
                )
            )
        }

        // Fallback: magnet presenti solo nel payload HTML (JSON RSC di Next.js)
        if (servers.isEmpty()) {
            val allMagnets = Regex("""magnet:\?[^"'<>\s]+""").findAll(html)
                .map { it.value.replace("&amp;", "&") }
                .distinct()
            for (magnet in allMagnets) {
                if (episode != null) {
                    val dn = runCatching {
                        java.net.URLDecoder.decode(
                            magnet.substringAfter("dn=", "").substringBefore("&"), "UTF-8"
                        )
                    }.getOrDefault("")
                    val m = Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""").find(dn)
                    if (m != null) {
                        val epSeason = m.groupValues[1].toIntOrNull()
                        val epNumber = m.groupValues[2].toIntOrNull()
                        if (epNumber != episode || (season != null && epSeason != season)) continue
                    }
                }
                val dnLabel = runCatching {
                    java.net.URLDecoder.decode(magnet.substringAfter("dn=", "").substringBefore("&"), "UTF-8")
                }.getOrDefault("").take(90)
                servers.add(
                    Video.Server(
                        id = "tchint:${hint.orEmpty()}:$magnet",
                        name = "TorrentClaw • ${dnLabel.ifBlank { "Magnet" }}",
                        src = magnet,
                    )
                )
                if (servers.size >= 25) break
            }
        }
        return servers.take(25)
    }

    override suspend fun getVideo(server: Video.Server): Video =
        TorrentStreamResolver.resolveServer(server)
}
