package com.streamflixreborn.streamflix.providers

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.tanasi.retrofit_jsoup.converter.JsoupConverterFactory
import com.streamflixreborn.streamflix.StreamFlixApp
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
import com.streamflixreborn.streamflix.utils.DnsResolver
import com.streamflixreborn.streamflix.utils.NetworkClient
import com.streamflixreborn.streamflix.utils.TmdbUtils
import com.streamflixreborn.streamflix.utils.TorrentStreamResolver
import com.streamflixreborn.streamflix.utils.WebViewResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Url
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Provider EXT.to (https://ext.to) — struttura reale verificata via scraping
 * del sito (2026-12-09):
 *
 *  - Catalogo film:  /{slug}-m{id}/        (es. /the-odyssey-m167095/)
 *  - Catalogo serie: /{slug}-s{id}/        (es. /breaking-bad-s2743/, stagioni ?s=N&e=N)
 *  - Lista film:     /movies/?page=N       Lista serie: /tv-series/?page=N
 *  - Generi:         /movies/genre/{slug}/
 *  - Ricerca:        /browse/?q={query}    (form header del sito, risultati torrent)
 *  - Righe torrent:  a.torrent-title-link -> /{release-slug}-{torrentId}/
 *                    bottone .search-magnet-btn con data-id = torrentId
 *  - Magnet: NON è nell'HTML. Va richiesto via AJAX (main.min.js):
 *      POST /ajax/getSearchMagnet.php  (pagine catalogo/browse)
 *        form: torrent_id, hash, name, timestamp,
 *              hmac = SHA256("{id}|{ts}|{searchPageToken}"), sessid = csrfToken
 *      POST /ajax/getTorrentMagnet.php (pagina dettaglio torrent)
 *        form: torrent_id, action=get_magnet, timestamp,
 *              hmac = SHA256("{id}|{ts}|{pageToken}"), sessid = csrfToken
 *        -> JSON {success, magnet} oppure {success, url/hash}
 *    Token presenti negli script inline della pagina stessa
 *    (window.searchPageToken / window.pageToken / window.csrfToken).
 *
 * Cloudflare: ext.to è sempre dietro managed challenge. Come gli altri
 * provider (GuardaSerie): senza cookie cf_clearance si va dritti in
 * WebViewResolver; dopo lo sblocco OkHttp riusa la clearance via
 * NetworkClient.cookieJar (bridge CookieManager) con lo stesso UA mobile
 * (la clearance è legata a IP+UA).
 *
 * Riproduzione: magnet ottenuto via AJAX -> streaming torrent in-app
 * (TorrentStreamResolver), nessuna chiave richiesta.
 */
object ExtToProvider : Provider {

    override val name: String = "EXT.to"
    override val baseUrl: String = "https://ext.to"
    override val logo: String = "https://ext.to/favicon.ico"
    override val language: String = "it"

    // Stesso UA mobile di NetworkClient/WebView: la cf_clearance di Cloudflare
    // è legata a IP+UA, così il cookie ottenuto in WebView resta valido per OkHttp.
    private const val USER_AGENT =
        "User-Agent: Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Mobile Safari/537.36"
    private const val TAG = "ExtToProvider"

    private var webViewResolver: WebViewResolver? = null
    private val providerMutex = Mutex()

    fun init(context: Context) {
        webViewResolver = WebViewResolver(context)
    }

    private fun getResolver(): WebViewResolver =
        webViewResolver ?: WebViewResolver(StreamFlixApp.instance).also { webViewResolver = it }

    private interface ExtToService {
        companion object {
            fun build(baseUrl: String): ExtToService {
                val client = OkHttpClient.Builder()
                    .readTimeout(30, TimeUnit.SECONDS)
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .cookieJar(NetworkClient.cookieJar)
                    .dns(DnsResolver.doh)
                    .build()
                return Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .client(client)
                    .build()
                    .create(ExtToService::class.java)
            }
        }

        @Headers(USER_AGENT)
        @GET
        suspend fun getPage(@Url url: String): Document
    }

    private val service = ExtToService.build(baseUrl)

    private val ajaxClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .cookieJar(NetworkClient.cookieJar)
        .dns(DnsResolver.doh)
        .build()

    private class CloudflareChallengeException(url: String) : Exception("Cloudflare challenge: $url")

    private fun requiresClearance(html: String): Boolean =
        html.contains("Just a moment...", ignoreCase = true) ||
            html.contains("cf-browser-verification", ignoreCase = true) ||
            html.contains("Checking your browser", ignoreCase = true)

    private fun hasClearanceCookie(): Boolean =
        runCatching {
            CookieManager.getInstance().getCookie(baseUrl)?.contains("cf_clearance") == true
        }.getOrDefault(false)

    private suspend fun getDocument(url: String): Document {
        if (!hasClearanceCookie()) {
            return fetchViaWebView(url)
        }
        try {
            val doc = service.getPage(url)
            if (requiresClearance(doc.outerHtml())) throw CloudflareChallengeException(url)
            return doc
        } catch (e: Exception) {
            if (e is CloudflareChallengeException) {
                return fetchViaWebView(url)
            }
            val httpException = e as? retrofit2.HttpException
            val challengeOn403 = if (httpException?.code() == 403) {
                val errorBody = runCatching { httpException.response()?.errorBody()?.string().orEmpty() }
                    .getOrDefault("")
                requiresClearance(errorBody)
            } else false
            if (challengeOn403) return fetchViaWebView(url)
            throw e
        }
    }

    private suspend fun fetchViaWebView(url: String): Document {
        Log.d(TAG, "Uso WebView per bypass Cloudflare: $url")
        val result = providerMutex.withLock {
            getResolver().getResult(
                url = url,
                headers = mapOf("User-Agent" to NetworkClient.USER_AGENT),
                completion = { _, htmlText, cookies ->
                    !requiresClearance(htmlText) && htmlText.length > 500 &&
                        (cookies.contains("cf_clearance") ||
                            htmlText.contains("/torrent", ignoreCase = true) ||
                            htmlText.contains("magnet:", ignoreCase = true) ||
                            htmlText.contains("searchPageToken", ignoreCase = true))
                },
            )
        }
        CookieManager.getInstance().flush()
        val parsed = Jsoup.parse(result.html, url).apply { setBaseUri(baseUrl) }
        if (requiresClearance(parsed.outerHtml())) throw CloudflareChallengeException(url)
        return parsed
    }

    // ---------------------------------------------------------------- parsing

    private enum class Kind { MOVIE, SHOW, TORRENT }

    private fun classifyUrl(absUrl: String): Kind? {
        val path = absUrl.substringAfter(baseUrl)
            .substringBefore('?').substringBefore('#').trimEnd('/')
        return when {
            Regex("""-m\d+$""").containsMatchIn(path) -> Kind.MOVIE
            Regex("""-s\d+$""").containsMatchIn(path) -> Kind.SHOW
            Regex("""-\d{5,}$""").containsMatchIn(path) -> Kind.TORRENT
            else -> null
        }
    }

    private fun absHref(anchor: Element): String {
        val abs = anchor.absUrl("href")
        if (abs.isNotBlank()) return abs
        val raw = anchor.attr("href").trim()
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$baseUrl$raw"
            raw.startsWith("http") -> raw
            else -> ""
        }
    }

    private fun absUrl(raw: String): String = when {
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> "$baseUrl$raw"
        raw.startsWith("http") -> raw
        else -> raw
    }

    private fun cleanCardTitle(text: String): String =
        text.replace(Regex("""^\d{1,2}([.,]\d)?\s+(?=[A-ZÀ-Ö])"""), "").trim()

    private data class CatalogItem(val kind: Kind, val show: Show)

    private fun parseCatalogCards(doc: Document): List<CatalogItem> {
        val byHref = LinkedHashMap<String, CatalogItem>()
        for (anchor in doc.select("a[href]")) {
            val href = absHref(anchor)
            if (href.isBlank() || byHref.containsKey(href)) continue
            val kind = classifyUrl(href) ?: continue
            if (kind == Kind.TORRENT) continue
            val img = anchor.selectFirst("img")
            val title = cleanCardTitle(anchor.text().trim())
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
            if (title.isBlank()) continue
            val poster = img?.absUrl("src")?.takeIf { it.isNotBlank() }
            val show: Show = if (kind == Kind.SHOW) {
                TvShow(id = href, title = title, poster = poster)
            } else {
                Movie(id = href, title = title, poster = poster)
            }
            byHref[href] = CatalogItem(kind, show)
        }
        return byHref.values.toList()
    }

    private data class TorrentRow(
        val torrentId: String,
        val detailUrl: String,
        val title: String,
        val quality: String?,
        val size: String?,
        val seeders: Int?,
    )

    private fun statByIcon(row: Element, icon: String): String? =
        row.select("i.material-icons")
            .firstOrNull { it.text().trim() == icon }
            ?.parent()?.selectFirst("span")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }

    private fun parseTorrentRows(doc: Document): List<TorrentRow> {
        val rows = mutableListOf<TorrentRow>()
        val seen = mutableSetOf<String>()
        for (anchor in doc.select("a.torrent-title-link")) {
            val detailUrl = absHref(anchor)
            if (detailUrl.isBlank()) continue
            val title = anchor.text().trim().replace(Regex("\\s+"), " ")
            if (title.isBlank()) continue

            var row: Element? = anchor.parent()
            var depth = 0
            var magnetBtn: Element? = null
            while (row != null && depth < 10) {
                magnetBtn = row.selectFirst(".search-magnet-btn")
                if (magnetBtn != null) break
                row = row.parent()
                depth++
            }

            val torrentId = magnetBtn?.attr("data-id")?.trim().orEmpty()
                .ifBlank { detailUrl.trimEnd('/').substringAfterLast('-') }
            if (torrentId.isBlank() || !torrentId.all { it.isDigit() }) continue
            if (!seen.add(torrentId)) continue

            val seeders = statByIcon(row ?: anchor, "file_upload")
                ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
                ?: row?.selectFirst("span.text-success")?.text()?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
            val size = statByIcon(row ?: anchor, "storage")
                ?: Regex("""\d[\d.,]*\s*(?:TB|GB|MB|KB)""").find(row?.text() ?: "")?.value

            rows.add(
                TorrentRow(
                    torrentId = torrentId,
                    detailUrl = detailUrl,
                    title = title,
                    quality = extractQuality(title),
                    size = size,
                    seeders = seeders,
                )
            )
        }
        return rows
    }

    private fun isTvTitle(title: String): Boolean =
        Regex("""(?i)\bS\d{1,2}E\d{1,3}\b""").containsMatchIn(title) ||
            Regex("""\b\d{1,2}x\d{1,3}\b""").containsMatchIn(title) ||
            Regex("""(?i)\bseason\s*\d+\b""").containsMatchIn(title)

    private fun extractYear(text: String): Int? =
        Regex("""\b(19|20)\d{2}\b""").find(text)?.value?.toIntOrNull()

    private fun extractQuality(text: String): String? =
        Regex("""(?i)\b(2160p|1080p|720p|480p|4K|3780p|1440p)\b""").find(text)?.value

    private fun cleanReleaseTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""(?i)\s*[-|]\s*(EXT Torrents|EXT\.to|download torrent).*$"""), "")
        title = title.replace(Regex("""[\.\[_\(]\s*(19|20)\d{2}\b.*$"""), "")
        title = title.replace(Regex("""\s*\[.*\]\s*$"""), "")
        title = title.replace(".", " ").replace("_", " ").replace(Regex("\\s+"), " ").trim()
        return title.ifBlank { raw.trim() }
    }

    private fun calendarToReleased(cal: Calendar?): String? =
        cal?.let { "${it.get(Calendar.YEAR)}-${it.get(Calendar.MONTH) + 1}-${it.get(Calendar.DAY_OF_MONTH)}" }

    private fun sitePoster(doc: Document): String? {
        val img = doc.selectFirst("img[src*='torrents-imdb-posters'], img[src*='poster']")
            ?: doc.selectFirst("meta[property=og:image]")
        val src = img?.let { if (it.tagName() == "meta") it.attr("content") else it.absUrl("src") }
        return src?.takeIf { it.isNotBlank() }?.let { absUrl(it) }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun rowServerName(row: TorrentRow): String {
        val parts = listOfNotNull(
            row.quality,
            row.size,
            row.seeders?.let { "$it seed" },
        )
        val head = if (parts.isEmpty()) "EXT.to" else "EXT.to • ${parts.joinToString(" • ")}"
        return "$head • ${row.title.take(70)}"
    }

    private fun rowToServer(row: TorrentRow): Video.Server = Video.Server(
        id = "extto:${row.torrentId}:${row.detailUrl}",
        name = rowServerName(row),
        src = row.detailUrl,
    )

    private fun rowsToShows(rows: List<TorrentRow>): List<Show> = rows.map { row ->
        if (isTvTitle(row.title)) {
            TvShow(id = row.detailUrl, title = row.title)
        } else {
            Movie(id = row.detailUrl, title = row.title)
        }
    }

    private suspend fun firstCatalogPage(urls: List<String>): List<CatalogItem> {
        for (url in urls) {
            val items = runCatching { parseCatalogCards(getDocument(url)) }
                .getOrElse { Log.w(TAG, "catalog $url fallita: ${it.message}"); emptyList() }
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    // ------------------------------------------------------------ Provider API

    override suspend fun getHome(): List<Category> {
        val doc = getDocument("$baseUrl/")
        val cards = parseCatalogCards(doc)
        val categories = mutableListOf<Category>()
        val movies = cards.filter { it.kind == Kind.MOVIE }.map { it.show }
        val shows = cards.filter { it.kind == Kind.SHOW }.map { it.show }
        if (movies.isNotEmpty()) categories.add(Category(name = "Film su EXT.to", list = movies))
        if (shows.isNotEmpty()) categories.add(Category(name = "Serie TV su EXT.to", list = shows))
        if (categories.isEmpty()) {
            val rows = parseTorrentRows(doc)
            if (rows.isNotEmpty()) {
                categories.add(Category(name = "Ultimi torrent", list = rowsToShows(rows)))
            }
        }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) {
            if (page > 1) return emptyList()
            val doc = runCatching { getDocument("$baseUrl/") }.getOrNull()
            val genres = LinkedHashMap<String, Genre>()
            doc?.select("a[href*='/genre/']")?.forEach { anchor ->
                val href = absHref(anchor)
                val text = anchor.text().trim()
                if (href.isNotBlank() && text.isNotBlank()) {
                    genres.putIfAbsent(href, Genre(id = href, name = text))
                }
            }
            if (genres.isNotEmpty()) return genres.values.toList()
            return listOf("Action", "Adventure", "Comedy", "Drama", "Horror", "Sci-Fi", "Thriller", "Romance", "Fantasy", "Animation")
                .map { name -> Genre(id = "$baseUrl/movies/genre/${name.lowercase(Locale.ROOT)}/", name = name) }
        }

        // Form di ricerca del sito: GET /browse/?q=... (risultati torrent)
        val pageParam = if (page > 1) "&page=$page" else ""
        val doc = getDocument("$baseUrl/browse/?q=${enc(query)}$pageParam")
        return rowsToShows(parseTorrentRows(doc))
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        val suffix = if (page <= 1) "" else "?page=$page"
        val items = firstCatalogPage(listOf("$baseUrl/movies/$suffix", "$baseUrl/movies/", "$baseUrl/"))
        return items.filter { it.kind == Kind.MOVIE }.mapNotNull { it.show as? Movie }
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        val suffix = if (page <= 1) "" else "?page=$page"
        val items = firstCatalogPage(listOf("$baseUrl/tv-series/$suffix", "$baseUrl/"))
        return items.filter { it.kind == Kind.SHOW }.mapNotNull { it.show as? TvShow }
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = getDocument(id)
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.title().trim().replace(Regex("""(?i)\s*-.*EXT Torrents.*$"""), "")
        val cleanTitle = cleanReleaseTitle(rawTitle)
        val year = extractYear(doc.title())
            ?: Regex("""Release year:\s*((?:19|20)\d{2})""").find(doc.text())?.groupValues?.get(1)?.toIntOrNull()
            ?: extractYear(rawTitle)
        val tmdb = runCatching { TmdbUtils.getMovie(cleanTitle, year = year, language = language) }.getOrNull()

        val poster = tmdb?.poster ?: sitePoster(doc)
        val overview = tmdb?.overview
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val genres = tmdb?.genres ?: doc.select("a[href*='/movies/genre/']").map { anchor ->
            Genre(id = absHref(anchor), name = anchor.text().trim())
        }.distinctBy { it.id }
        val cast = tmdb?.cast ?: doc.select("a[href*='/movies/actors/']").map { anchor ->
            People(id = absHref(anchor), name = anchor.text().trim())
        }.distinctBy { it.id }.take(15)
        val imdbId = tmdb?.imdbId
            ?: Regex("""tt\d{7,8}""").find(absHref(doc.selectFirst("a[href*='imdb.com/title']") ?: Element("a")))?.value
            ?: Regex("""tt\d{7,8}""").find(doc.html())?.value

        return Movie(
            id = id,
            title = cleanTitle.ifBlank { rawTitle },
            overview = overview,
            released = calendarToReleased(tmdb?.released) ?: year?.let { "$it-01-01" },
            runtime = tmdb?.runtime,
            trailer = tmdb?.trailer,
            rating = tmdb?.rating,
            poster = poster,
            banner = tmdb?.banner,
            imdbId = imdbId,
            quality = extractQuality(rawTitle),
            genres = genres,
            cast = cast,
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = getDocument(id)
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.title().trim().replace(Regex("""(?i)\s*-.*EXT Torrents.*$"""), "")
        val cleanTitle = cleanReleaseTitle(rawTitle)
        val year = extractYear(doc.title()) ?: extractYear(rawTitle)
        val tmdb = runCatching { TmdbUtils.getTvShow(cleanTitle, year = year, language = language) }.getOrNull()

        val poster = tmdb?.poster ?: sitePoster(doc)
        val overview = tmdb?.overview
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val genres = tmdb?.genres ?: doc.select("a[href*='/genre/']").map { anchor ->
            Genre(id = absHref(anchor), name = anchor.text().trim())
        }.distinctBy { it.id }
        val cast = tmdb?.cast ?: doc.select("a[href*='/actors/']").map { anchor ->
            People(id = absHref(anchor), name = anchor.text().trim())
        }.distinctBy { it.id }.take(15)

        var seasons: List<Season> = emptyList()
        val tmdbSeasons = tmdb?.seasons.orEmpty().filter { it.number > 0 }.sortedBy { it.number }
        if (tmdbSeasons.isNotEmpty() && tmdb != null) {
            seasons = tmdbSeasons.map { s ->
                val episodes = runCatching { TmdbUtils.getEpisodesBySeason(tmdb.id, s.number) }
                    .getOrDefault(emptyList())
                Season(
                    id = "$id#season-${s.number}",
                    number = s.number,
                    title = s.title ?: "Stagione ${s.number}",
                    poster = s.poster,
                    episodes = episodes.map { ep ->
                        Episode(
                            id = "$id#s${s.number}e${ep.number}",
                            number = ep.number,
                            title = ep.title,
                            poster = ep.poster,
                            overview = ep.overview,
                        )
                    },
                )
            }
        }
        if (seasons.isEmpty()) {
            seasons = siteSeasons(doc, id)
        }
        if (seasons.isEmpty()) {
            seasons = fallbackSeasonsFromTitle(rawTitle, id)
        }

        return TvShow(
            id = id,
            title = cleanTitle.ifBlank { rawTitle },
            overview = overview,
            released = calendarToReleased(tmdb?.released) ?: year?.let { "$it-01-01" },
            runtime = tmdb?.runtime,
            trailer = tmdb?.trailer,
            rating = tmdb?.rating,
            poster = poster,
            banner = tmdb?.banner,
            imdbId = tmdb?.imdbId,
            seasons = seasons,
            genres = genres,
            cast = cast,
        )
    }

    /** Stagioni dalla pagina catalogo: link ?s={n} con testo "{count} episodes". */
    private fun siteSeasons(doc: Document, showUrl: String): List<Season> {
        val counts = linkedMapOf<Int, Int>()
        for (anchor in doc.select("a[href]")) {
            val href = absHref(anchor)
            val seasonNumber = Regex("""[?&]s=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            val count = Regex("""(\d+)\s*episodes?""").find(anchor.text(), 0)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            counts[seasonNumber] = count
        }
        return counts.toSortedMap().map { (number, count) ->
            Season(
                id = "$showUrl#season-$number",
                number = number,
                title = "Stagione $number",
                episodes = (1..count).map { ep ->
                    Episode(id = "$showUrl#s${number}e$ep", number = ep, title = "Episodio $ep")
                },
            )
        }
    }

    private fun fallbackSeasonsFromTitle(rawTitle: String, showUrl: String): List<Season> {
        val m = Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""").find(rawTitle)
            ?: Regex("""\b(\d{1,2})x(\d{1,3})\b""").find(rawTitle)
        val seasonNumber = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val episodeNumber = m?.groupValues?.get(2)?.toIntOrNull() ?: 1
        return listOf(
            Season(
                id = "$showUrl#season-$seasonNumber",
                number = seasonNumber,
                title = "Stagione $seasonNumber",
                episodes = listOf(
                    Episode(id = "$showUrl#s${seasonNumber}e$episodeNumber", number = episodeNumber, title = "Episodio $episodeNumber")
                ),
            )
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showUrl = seasonId.substringBefore("#")
        val seasonNumber = seasonId.substringAfter("#season-", "1").toIntOrNull() ?: 1
        val doc = runCatching { getDocument(showUrl) }.getOrNull()
            ?: return listOf(Episode(id = "$showUrl#s${seasonNumber}e1", number = 1, title = "Episodio 1"))
        val seasons = siteSeasons(doc, showUrl)
        return seasons.firstOrNull { it.number == seasonNumber }?.episodes
            ?: listOf(Episode(id = "$showUrl#s${seasonNumber}e1", number = 1, title = "Episodio 1"))
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val url = if (page <= 1) id else if (id.contains('?')) "$id&page=$page" else "$id?page=$page"
        val doc = getDocument(url)
        var shows: List<Show> = parseCatalogCards(doc).map { it.show }
        if (shows.isEmpty()) {
            shows = rowsToShows(parseTorrentRows(doc))
        }
        return Genre(id = id, name = "", shows = shows)
    }

    override suspend fun getPeople(id: String, page: Int): People {
        val doc = runCatching { getDocument(id) }.getOrNull()
        val filmography: List<Show> = doc?.let { parseCatalogCards(it).map { c -> c.show } } ?: emptyList()
        val name = doc?.selectFirst("h1")?.text()?.trim().orEmpty()
        return People(id = id, name = name, filmography = filmography)
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        return when (videoType) {
            is Video.Type.Movie -> {
                if (classifyUrl(id) == Kind.MOVIE) {
                    // Pagina catalogo film: le righe torrent SONO i server.
                    val doc = getDocument(id)
                    parseTorrentRows(doc).map { rowToServer(it) }
                } else {
                    // Singolo torrent (da ricerca/browse): un solo server.
                    val torrentId = id.trimEnd('/').substringAfterLast('-')
                        .takeIf { it.all { c -> c.isDigit() } }
                    if (torrentId.isNullOrBlank()) {
                        emptyList()
                    } else {
                        listOf(
                            Video.Server(
                                id = "extto:$torrentId:$id",
                                name = "EXT.to • ${videoType.title.take(70)}",
                                src = id,
                            )
                        )
                    }
                }
            }
            is Video.Type.Episode -> {
                val hint = String.format(Locale.US, "s%02de%02d", videoType.season.number, videoType.number)
                val query = "${videoType.tvShow.title} $hint"
                val doc = getDocument("$baseUrl/browse/?q=${enc(query)}")
                val rows = parseTorrentRows(doc)
                fun normalized(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
                val needle = normalized(hint)
                val compact = normalized(hint).replace(Regex("""s0+(\d)"""), "s$1").replace(Regex("""e0+(\d)"""), "e$1")
                val tier1 = rows.filter { row ->
                    val n = normalized(row.title)
                    n.contains(needle) || n.contains(compact)
                }
                val seasonStr = videoType.season.number.toString()
                val tier2 = rows.filter { row ->
                    row !in tier1 && (
                        row.title.contains("season $seasonStr", ignoreCase = true) ||
                            Regex("""(?i)\bS0*${videoType.season.number}\s*-\s*S\d+\b""").containsMatchIn(row.title) ||
                            Regex("""(?i)\bS\d+\s*-\s*S0*${videoType.season.number}\b""").containsMatchIn(row.title)
                        )
                }
                (tier1 + tier2).map { rowToServer(it) }
            }
        }
    }

    // ------------------------------------------------------------------ magnet

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private suspend fun postAjax(url: String, form: Map<String, String>, referer: String): JSONObject =
        withContext(Dispatchers.IO) {
            val builder = FormBody.Builder()
            form.forEach { (k, v) -> builder.add(k, v) }
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", referer)
                .post(builder.build())
                .build()
            ajaxClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw Exception("HTTP ${response.code}: ${body.take(160)}")
                }
                JSONObject(body)
            }
        }

    private fun magnetFromJson(json: JSONObject): String? {
        fun optStr(key: String): String? =
            if (json.isNull(key)) null else json.optString(key).takeIf { it.isNotBlank() }
        val magnet = optStr("magnet")
        if (magnet != null && magnet.startsWith("magnet:")) return magnet
        val url = optStr("url")
        if (url != null && url.startsWith("magnet:")) return url
        val hash = optStr("hash")
        if (hash != null) return "magnet:?xt=urn:btih:$hash"
        return null
    }

    /**
     * Ottiene il magnet via AJAX firmato, come fa main.min.js del sito:
     * prima /ajax/getSearchMagnet.php (searchPageToken, pagine catalogo/browse),
     * poi /ajax/getTorrentMagnet.php action=get_magnet (pageToken, dettaglio).
     */
    private suspend fun fetchMagnet(torrentId: String, detailUrl: String): String {
        val doc = getDocument(detailUrl)
        val html = doc.outerHtml()
        val searchToken = Regex("""searchPageToken\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
        val pageToken = Regex("""(?<![A-Za-z])pageToken\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
        val csrf = Regex("""csrfToken\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
            ?: doc.selectFirst("meta[name=csrf-token]")?.attr("content")
            ?: ""
        if (csrf.isBlank()) throw Exception("EXT.to: token di sessione (csrf) non trovato nella pagina.")

        val errors = mutableListOf<String>()

        if (!searchToken.isNullOrBlank()) {
            try {
                val ts = (System.currentTimeMillis() / 1000).toString()
                val json = postAjax(
                    url = "$baseUrl/ajax/getSearchMagnet.php",
                    form = mapOf(
                        "torrent_id" to torrentId,
                        "hash" to "",
                        "name" to "",
                        "timestamp" to ts,
                        "hmac" to sha256Hex("$torrentId|$ts|$searchToken"),
                        "sessid" to csrf,
                    ),
                    referer = detailUrl,
                )
                magnetFromJson(json)?.let { return it }
                errors.add("getSearchMagnet: ${json.optString("error").ifBlank { "nessun magnet nella risposta" }}")
            } catch (e: Exception) {
                errors.add("getSearchMagnet: ${e.message}")
            }
        }

        if (!pageToken.isNullOrBlank()) {
            try {
                val ts = (System.currentTimeMillis() / 1000).toString()
                val json = postAjax(
                    url = "$baseUrl/ajax/getTorrentMagnet.php",
                    form = mapOf(
                        "torrent_id" to torrentId,
                        "action" to "get_magnet",
                        "timestamp" to ts,
                        "hmac" to sha256Hex("$torrentId|$ts|$pageToken"),
                        "sessid" to csrf,
                    ),
                    referer = detailUrl,
                )
                magnetFromJson(json)?.let { return it }
                errors.add("getTorrentMagnet: ${json.optString("error").ifBlank { "nessun magnet nella risposta" }}")
            } catch (e: Exception) {
                errors.add("getTorrentMagnet: ${e.message}")
            }
        }

        throw Exception("EXT.to: magnet non ottenuto (${errors.joinToString("; ")})")
    }

    override suspend fun getVideo(server: Video.Server): Video {
        if (server.id.startsWith("extto:")) {
            val parts = server.id.split(":", limit = 3)
            val torrentId = parts.getOrNull(1).orEmpty()
            val detailUrl = parts.getOrNull(2).orEmpty().ifBlank { server.src }
            if (torrentId.isBlank() || detailUrl.isBlank()) {
                throw Exception("EXT.to: server torrent non valido.")
            }
            val magnet = fetchMagnet(torrentId, detailUrl)
            val fake = Video.Server(id = "tchint::$magnet", name = server.name, src = magnet)
            return TorrentStreamResolver.resolveServer(fake)
        }
        return TorrentStreamResolver.resolveServer(server)
    }
}
