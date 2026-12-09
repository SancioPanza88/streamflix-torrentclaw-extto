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
import com.streamflixreborn.streamflix.utils.TorrentStreamResolver
import com.streamflixreborn.streamflix.utils.DnsResolver
import com.streamflixreborn.streamflix.utils.NetworkClient
import com.streamflixreborn.streamflix.utils.TmdbUtils
import com.streamflixreborn.streamflix.utils.WebViewResolver
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Url
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.Calendar

/**
 * Provider EXT.to (https://ext.to), tracker torrent in stile ExtraTorrent.
 *
 * Il sito è dietro challenge Cloudflare: la prima richiesta avviene via OkHttp
 * (come gli altri provider) e, se viene rilevata la challenge, si ripiega sul
 * WebViewResolver già presente nell'app per ottenere l'HTML reale (stesso
 * pattern di GuardaSerieProvider). Il parsing è volutamente difensivo: niente
 * selettori CSS fragili legati a una sola versione del template, ma estrazione
 * generica degli anchor "dettaglio torrent" + regex per magnet/qualità/episodi.
 *
 * Come TorrentClaw, ext.to distribuisce magnet: la riproduzione avviene
 * senza chiavi tramite streaming torrent in-app (TorrentStreamResolver).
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
        // ext.to è sempre dietro managed challenge Cloudflare: senza clearance
        // andiamo dritti in WebView (come gli altri provider al primo accesso)
        // invece di bruciare una 403 con OkHttp. Con clearance presente, OkHttp
        // la riusa via NetworkClient.cookieJar (bridge verso CookieManager).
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
                    // Successo: challenge sparita E (clearance ottenuta oppure
                    // contenuti torrent/magnet già presenti nella pagina).
                    !requiresClearance(htmlText) && htmlText.length > 500 &&
                        (cookies.contains("cf_clearance") ||
                            htmlText.contains("/torrent", ignoreCase = true) ||
                            htmlText.contains("magnet:", ignoreCase = true))
                },
            )
        }
        CookieManager.getInstance().flush()
        val parsed = Jsoup.parse(result.html, url).apply { setBaseUri(baseUrl) }
        if (requiresClearance(parsed.outerHtml())) throw CloudflareChallengeException(url)
        return parsed
    }

    // ---------------------------------------------------------------- parsing

    private val detailHrefRegex = Regex("""(?i)/(torrents?|t)/""")
    private val excludedHrefParts = listOf(
        "/login", "/register", "/sign-up", "/signup", "/search", "/categor",
        "/genre", "/tag/", "/user", "/upload", "/rss", "/dmca", "/contact",
        "/faq", "/top", "/recent", "/browse", "#",
    )
    private val excludedTexts = setOf(
        "home", "login", "register", "sign up", "log in", "search", "browse",
        "top 100", "recent", "rss", "dmca", "contact", "faq", "upload", "more",
        "view all", "read more", "download", "magnet", "torrent",
    )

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

    private fun isTvTitle(title: String): Boolean =
        Regex("""(?i)\bS\d{1,2}E\d{1,3}\b""").containsMatchIn(title) ||
            Regex("""\b\d{1,2}x\d{1,3}\b""").containsMatchIn(title)

    private fun extractYear(text: String): Int? =
        Regex("""\b(19|20)\d{2}\b""").find(text)?.value?.toIntOrNull()

    private fun extractQuality(text: String): String? =
        Regex("""(?i)\b(2160p|1080p|720p|480p|4K|HD|CAM|TS)\b""").find(text)?.value

    private fun parseResults(doc: Document): List<AppAdapter.Item> {
        val byHref = LinkedHashMap<String, AppAdapter.Item>()
        for (anchor in doc.select("a[href]")) {
            val href = absHref(anchor)
            if (href.isBlank() || href.startsWith("magnet:")) continue
            if (!detailHrefRegex.containsMatchIn(href)) continue
            if (excludedHrefParts.any { href.contains(it, ignoreCase = true) }) continue

            val title = anchor.text().trim().replace(Regex("\\s+"), " ")
            if (title.length < 4) continue
            if (title.lowercase(Locale.ROOT) in excludedTexts) continue
            if (byHref.containsKey(href)) continue

            val year = extractYear(title)
            val released = year?.let { "$it-01-01" }
            byHref[href] = if (isTvTitle(title)) {
                TvShow(id = href, title = title, released = released)
            } else {
                Movie(id = href, title = title, released = released)
            }
        }
        return byHref.values.toList()
    }

    private fun cleanReleaseTitle(raw: String): String {
        var title = raw.trim()
        // Via suffissi tipici delle pagine dettaglio ("| EXT.to", "- download torrent", ...)
        title = title.replace(Regex("""(?i)\s*[-|]\s*(ext\.to|extratorrent|download torrent|torrent download).*$"""), "")
        // Via scena release: anno + tutto ciò che segue, oppure [...]/(...)
        title = title.replace(Regex("""[\.\[_\(]\s*(19|20)\d{2}\b.*$"""), "")
        title = title.replace(Regex("""\s*\[.*\]\s*$"""), "")
        title = title.replace(Regex("""\s*\(.*\)\s*$"""), "")
        title = title.replace(".", " ").replace("_", " ").replace(Regex("\\s+"), " ").trim()
        return title.ifBlank { raw.trim() }
    }

    private fun calendarToReleased(cal: Calendar?): String? =
        cal?.let { "${it.get(Calendar.YEAR)}-${it.get(Calendar.MONTH) + 1}-${it.get(Calendar.DAY_OF_MONTH)}" }

    private fun seasonsFromDoc(doc: Document, showUrl: String): List<Season> {
        val found = mutableMapOf<Int, MutableSet<Int>>()
        val text = doc.text()
        Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""").findAll(text).forEach { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@forEach
            val e = m.groupValues[2].toIntOrNull() ?: return@forEach
            if (e > 0) found.getOrPut(s) { mutableSetOf() }.add(e)
        }
        if (found.isEmpty()) {
            Regex("""\b(\d{1,2})x(\d{1,3})\b""").findAll(text).forEach { m ->
                val s = m.groupValues[1].toIntOrNull() ?: return@forEach
                val e = m.groupValues[2].toIntOrNull() ?: return@forEach
                if (e > 0) found.getOrPut(s) { mutableSetOf() }.add(e)
            }
        }
        return found.toSortedMap().map { (seasonNumber, episodes) ->
            Season(
                id = "$showUrl#season-$seasonNumber",
                number = seasonNumber,
                title = "Stagione $seasonNumber",
                episodes = episodes.sorted().map { ep ->
                    Episode(id = "$showUrl#s${seasonNumber}e$ep", number = ep, title = "Episodio $ep")
                },
            )
        }
    }

    private fun fallbackSeasons(showUrl: String): List<Season> = listOf(
        Season(
            id = "$showUrl#season-1",
            number = 1,
            title = "Stagione 1",
            episodes = listOf(Episode(id = "$showUrl#s1e1", number = 1, title = "Episodio 1")),
        )
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private suspend fun firstNonEmptyResults(urls: List<String>): List<AppAdapter.Item> {
        for (url in urls) {
            val results = runCatching {
                parseResults(getDocument(url))
            }.getOrElse {
                Log.w(TAG, "parse/results failed per $url: ${it.message}")
                emptyList()
            }
            if (results.isNotEmpty()) return results
        }
        return emptyList()
    }

    // ------------------------------------------------------------ Provider API

    override suspend fun getHome(): List<Category> {
        val items = parseResults(getDocument("$baseUrl/"))
        if (items.isEmpty()) return emptyList()
        val movies = items.filterIsInstance<Movie>()
        val shows = items.filterIsInstance<TvShow>()
        val categories = mutableListOf<Category>()
        if (movies.isNotEmpty() && shows.isNotEmpty()) {
            categories.add(Category(name = "Ultimi torrent", list = items))
            categories.add(Category(name = "Film", list = movies))
            categories.add(Category(name = "Serie TV", list = shows))
        } else {
            categories.add(Category(name = "Ultimi torrent", list = items))
        }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) {
            if (page > 1) return emptyList()
            val doc = getDocument("$baseUrl/")
            val seen = mutableMapOf<String, Genre>()
            for (anchor in doc.select("a[href]")) {
                val href = absHref(anchor)
                val text = anchor.text().trim()
                if (href.isBlank() || text.length < 3) continue
                val lowerHref = href.lowercase(Locale.ROOT)
                if (lowerHref.contains("categor") || lowerHref.contains("/genre")) {
                    seen.putIfAbsent(href, Genre(id = href, name = text))
                }
            }
            return seen.values.toList()
        }

        val q = enc(query)
        val urls = if (page <= 1) {
            listOf(
                "$baseUrl/search/?q=$q",
                "$baseUrl/search?q=$q",
                "$baseUrl/?q=$q",
            )
        } else {
            listOf(
                "$baseUrl/search/?q=$q&page=$page",
                "$baseUrl/search/?q=$q&p=$page",
                "$baseUrl/search?q=$q&page=$page",
            )
        }
        return firstNonEmptyResults(urls)
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        val suffix = if (page <= 1) "" else "?page=$page"
        val items = firstNonEmptyResults(
            listOf(
                "$baseUrl/movies/$suffix",
                "$baseUrl/$suffix",
            )
        )
        return items.filterIsInstance<Movie>()
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        val suffix = if (page <= 1) "" else "?page=$page"
        val items = firstNonEmptyResults(
            listOf(
                "$baseUrl/tv/$suffix",
                "$baseUrl/series/$suffix",
                "$baseUrl/$suffix",
            )
        )
        return items.filterIsInstance<TvShow>()
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = getDocument(id)
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: doc.title().trim()
        val cleanTitle = cleanReleaseTitle(rawTitle)
        val year = extractYear(rawTitle)
        val tmdb = runCatching { TmdbUtils.getMovie(cleanTitle, year = year, language = language) }.getOrNull()

        val poster = tmdb?.poster
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val overview = tmdb?.overview
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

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
            imdbId = tmdb?.imdbId,
            quality = extractQuality(rawTitle),
            genres = tmdb?.genres ?: emptyList(),
            cast = tmdb?.cast ?: emptyList(),
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = getDocument(id)
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: doc.title().trim()
        val cleanTitle = cleanReleaseTitle(rawTitle)
        val year = extractYear(rawTitle)
        val tmdb = runCatching { TmdbUtils.getTvShow(cleanTitle, year = year, language = language) }.getOrNull()

        val poster = tmdb?.poster
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val overview = tmdb?.overview
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        var seasons = seasonsFromDoc(doc, id)
        if (seasons.isEmpty()) {
            val tmdbSeasons = tmdb?.seasons.orEmpty()
                .filter { it.number > 0 }
                .map { s ->
                    Season(
                        id = "$id#season-${s.number}",
                        number = s.number,
                        title = s.title ?: "Stagione ${s.number}",
                        poster = s.poster,
                        episodes = s.episodes.map { ep ->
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
            seasons = tmdbSeasons.ifEmpty { fallbackSeasons(id) }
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
            genres = tmdb?.genres ?: emptyList(),
            cast = tmdb?.cast ?: emptyList(),
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showUrl = seasonId.substringBefore("#")
        val seasonNumber = seasonId.substringAfter("#season-", "1").toIntOrNull() ?: 1
        val doc = runCatching { getDocument(showUrl) }.getOrNull() ?: return emptyList()
        val seasons = seasonsFromDoc(doc, showUrl)
        return seasons.firstOrNull { it.number == seasonNumber }?.episodes
            ?: listOf(Episode(id = "$showUrl#s${seasonNumber}e1", number = 1, title = "Episodio 1"))
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val url = if (page <= 1) id else "${id.trimEnd('/')}/$page/"
        val doc = runCatching { getDocument(url) }.getOrNull()
        val shows: List<Show> = doc?.let { parseResults(it).filterIsInstance<Show>() } ?: emptyList()
        return Genre(id = id, name = "", shows = shows)
    }

    override suspend fun getPeople(id: String, page: Int): People =
        People(id = id, name = "", filmography = emptyList())

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val detailUrl = when (videoType) {
            is Video.Type.Movie -> id
            is Video.Type.Episode -> id.substringBefore("#")
        }
        val hint = (videoType as? Video.Type.Episode)?.let {
            String.format(Locale.US, "S%02dE%02d", it.season.number, it.number)
        }

        val doc = getDocument(detailUrl)
        val html = doc.outerHtml()
        val pageText = doc.text()

        val nameParts = mutableListOf("EXT.to")
        extractQuality(pageText)?.let { nameParts.add(it) }
        Regex("""(?i)seeders?\D{0,20}?(\d[\d,]*)""").find(pageText)?.groupValues?.get(1)
            ?.let { nameParts.add("$it seeders") }

        val magnet = Regex("""magnet:\?[^"'<>\s]+""").find(html)?.value?.replace("&amp;", "&")?.trim()
        if (!magnet.isNullOrBlank()) {
            return listOf(
                Video.Server(
                    id = "tchint:${hint.orEmpty()}:$magnet",
                    name = nameParts.joinToString(" • "),
                    src = magnet,
                )
            )
        }

        val torrentLink = doc.selectFirst("a[href*='.torrent']")?.let { absHref(it) }
        if (!torrentLink.isNullOrBlank()) {
            return listOf(
                Video.Server(
                    id = torrentLink,
                    name = "${nameParts.joinToString(" • ")} • solo download .torrent",
                    src = torrentLink,
                )
            )
        }
        return emptyList()
    }

    override suspend fun getVideo(server: Video.Server): Video =
        TorrentStreamResolver.resolveServer(server)
}
