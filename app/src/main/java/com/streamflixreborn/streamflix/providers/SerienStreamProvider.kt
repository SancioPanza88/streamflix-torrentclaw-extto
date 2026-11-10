package com.streamflixreborn.streamflix.providers

import android.annotation.SuppressLint
import android.net.Uri
import android.content.Context
import android.content.pm.PackageManager
import android.webkit.CookieManager
import android.util.Base64
import android.util.Log
import com.tanasi.retrofit_jsoup.converter.JsoupConverterFactory
import com.streamflixreborn.streamflix.BuildConfig
import com.streamflixreborn.streamflix.adapters.AppAdapter
import com.streamflixreborn.streamflix.database.SerienStreamDatabase
import com.streamflixreborn.streamflix.database.dao.TvShowDao
import com.streamflixreborn.streamflix.extractors.Extractor
import com.streamflixreborn.streamflix.models.Category
import com.streamflixreborn.streamflix.models.Episode
import com.streamflixreborn.streamflix.models.Genre
import com.streamflixreborn.streamflix.models.Movie
import com.streamflixreborn.streamflix.models.People
import com.streamflixreborn.streamflix.models.Season
import com.streamflixreborn.streamflix.models.TvShow
import com.streamflixreborn.streamflix.models.Video
import com.streamflixreborn.streamflix.utils.DnsResolver
import com.streamflixreborn.streamflix.utils.NetworkClient
import com.streamflixreborn.streamflix.utils.TmdbUtils
import com.streamflixreborn.streamflix.utils.UserPreferences
import com.streamflixreborn.streamflix.utils.WebViewResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.security.MessageDigest
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Field
import retrofit2.http.FieldMap
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Url
import java.io.File
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager


object SerienStreamProvider : Provider {

    private const val DEFAULT_DOMAIN = "serienstream.to"

    override val baseUrl: String
        get() = currentBaseUrl()
    @SuppressLint("StaticFieldLeak")
    override val name = Base64.decode(
        "U2VyaWVuU3RyZWFt", Base64.NO_WRAP
    ).toString(Charsets.UTF_8)
    override val logo
        get() = "${currentBaseUrl()}assets/logos/logo.svg"
    override val language = "de"
    @Volatile
    private var service: SerienStreamService? = null
    @Volatile
    private var serviceBaseUrl: String? = null
    @Volatile
    private var webViewResolver: WebViewResolver? = null
    private val redirectResolverMutex = Mutex()


    private var tvShowDao: TvShowDao? = null
    private lateinit var appContext: Context

    fun initialize(context: Context) {
        appContext = context.applicationContext
        if (tvShowDao == null) {
            tvShowDao = SerienStreamDatabase.getInstance(context).tvShowDao()
        }
    }

    private fun getWebViewResolver(): WebViewResolver {
        return webViewResolver ?: WebViewResolver(appContext, requireTvConfirmation = true)
            .also { webViewResolver = it }
    }


    private fun getDao(): TvShowDao {
        return tvShowDao ?: throw IllegalStateException("SerienStreamProvider not initialized")
    }

    fun reloadService() {
        service = null
        serviceBaseUrl = null
    }

    private fun currentDomain(): String {
        return UserPreferences.serienstreamDomain.trim().ifBlank { DEFAULT_DOMAIN }
    }

    private fun currentBaseUrl(): String {
        val domain = currentDomain()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        return "https://$domain/"
    }

    private fun getService(): SerienStreamService {
        val currentBase = currentBaseUrl()
        val cached = service
        if (cached != null && serviceBaseUrl == currentBase) {
            return cached
        }

        synchronized(this) {
            val synced = service
            if (synced != null && serviceBaseUrl == currentBase) {
                return synced
            }
            return SerienStreamService.build(currentBase).also {
                service = it
                serviceBaseUrl = currentBase
            }
        }
    }


    private fun getTvShowIdFromLink(link: String): String {
        return link.pathSegments().firstOrNull().orEmpty()
    }

    private fun getSeasonIdFromLink(link: String): String {
        val segments = link.pathSegments()
        val justTvShowId = segments.getOrNull(0).orEmpty()
        val justTvShowSeason = segments.getOrNull(1).orEmpty()
        return listOf(justTvShowId, justTvShowSeason).filter { it.isNotBlank() }.joinToString("/")
    }

    private fun getEpisodeIdFromLink(link: String): String {
        return link.pathSegments().take(3).joinToString("/")
    }

    override suspend fun getHome(): List<Category> {
        val document = getService().getHome()
        val categories = mutableListOf<Category>()
        categories.add(
            Category(name = Category.FEATURED,
                list = document.select(".home-hero-slide").map {
                    TvShow(
                        id = getTvShowIdFromLink(
                            it.selectFirst("a.home-hero-overlay, a.home-hero-cta")?.attr("href") ?: ""
                        ),
                        title = it.selectFirst("h2.home-hero-title")?.text() ?: "",
                        banner = normalizeImageUrl(
                            it.select("picture.home-hero-bg img")
                                .flatMap { img -> img.attr("srcset").split(",") }
                                .find { url -> url.contains("hero-2x-desktop") }
                                ?.trim()?.split(" ")?.firstOrNull()

                                ?: it.select("picture.home-hero-bg source[type='image/webp']")
                                    .flatMap { s -> s.attr("srcset").split(",") }
                                    .find { url -> url.contains("hero-2x-desktop") }
                                    ?.trim()?.split(" ")?.firstOrNull()

                                ?: it.select("picture.home-hero-bg source[type='image/avif']")
                                    .flatMap { s -> s.attr("srcset").split(",") }
                                    .find { url -> url.contains("hero-2x-desktop") }
                                    ?.trim()?.split(" ")?.firstOrNull()
                        )

                    )
                })
        )
        categories.add(
            Category(name = "Angesagt",
                list = document.select(".trending-widget .swiper-slide").map {
                    TvShow(
                        id = getTvShowIdFromLink(it.selectFirst("h3.trend-title a")?.attr("href") ?: ""),
                        title = it.selectFirst("h3.trend-title a")?.text()?.trim() ?: "",
                        poster = normalizeImageUrl(it.extractPoster()))
                })
        )
        categories.add(
            Category(name = "Neu auf S.to",
                list = document.select("section.continue-widget.new-shows-slider .swiper-slide").map {
                    TvShow(
                        id = getTvShowIdFromLink(
                            it.selectFirst("a.continue-cover, h3.continue-title a")?.attr("href") ?: ""
                        ),
                        title = it.selectFirst("h3.continue-title a")?.text()?.trim() ?: "",
                        poster = normalizeImageUrl(it.extractPoster()))
                })
        )
        document.select("#discover-blocks .col").forEach { column ->
            val categoryName = column.selectFirst("h4")?.text()?.trim() ?: ""
            if (categoryName.isNotEmpty()) {
                categories.add(
                    Category(name = categoryName,
                        list = column.select("li").map {
                            TvShow(
                                id = getTvShowIdFromLink(it.selectFirst("a")?.attr("href") ?: ""),
                                title = it.selectFirst("span.h6")?.text()?.trim() ?: "",
                                poster = normalizeImageUrl(it.extractPoster()))
                        })
                )
            }
        }
        categories.add(
            Category(name = "Derzeit beliebte Serien",
                list = document.select("div.carousel:contains(Derzeit beliebt) div.coverListItem").map {
                    TvShow(
                        id = getTvShowIdFromLink(it.selectFirst("a")?.attr("href") ?: ""),
                        title = it.selectFirst("a h3")?.text() ?: "",
                        poster = normalizeImageUrl(it.extractPoster())
                    )
                })
        )
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isEmpty()) {
            val document = getService().getSeriesListWithCategories()
            return document
                .select("div[data-group='genres'] .list-inline-item a")
                .map {
                    Genre(
                        id = it.attr("href").substringAfterLast("/"),
                        name = it.text().trim()
                    )
                }
        }
        val document = getService().search(query, page)
        return document
            .select("div.search-results-list div.card.cover-card")
            .mapNotNull { card ->
                val link = card.selectFirst("a[href^=/serie/]")?.attr("href")
                    ?: return@mapNotNull null

                TvShow(
                    id = getTvShowIdFromLink(link),
                    title = card.selectFirst("h6.show-title")?.text().orEmpty(),
                    poster = normalizeImageUrl(card.extractPoster())
                )
            }
            .distinctBy { it.id }
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        throw Exception("Keine Filme verfügbar")
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        val document = getService().getAllTvShows(page)
        return document
            .select("div.search-results-list div.card.cover-card")
            .mapNotNull { card ->
                val link = card.selectFirst("a[href^=/serie/]")?.attr("href")
                    ?: return@mapNotNull null
                TvShow(
                    id = getTvShowIdFromLink(link),
                    title = card.selectFirst("h6.show-title")?.text().orEmpty(),
                    poster = normalizeImageUrl(card.extractPoster())
                )
            }
            .distinctBy { it.id }
    }

    override suspend fun getMovie(id: String): Movie {
        throw Exception("Keine Filme verfügbar")
    }

    override suspend fun getTvShow(id: String): TvShow {
        val document = getService().getTvShow(id)
        val title = document.selectFirst("h1")?.text()?.trim() ?: ""
        
        val tmdbTvShow = TmdbUtils.getTvShow(title, language = language)
        
        val localRating = if (tmdbTvShow?.rating == null) {
            val imdbTitleUrl = document.selectFirst("a[href*='imdb.com']")?.attr("href") ?: ""
            val imdbDocument = if (imdbTitleUrl.isNotEmpty()) try { getService().getCustomUrl(imdbTitleUrl) } catch (e: Exception) { null } else null
            imdbDocument?.selectFirst("div[data-testid='hero-rating-bar__aggregate-rating__score'] span")
                ?.text()?.toDoubleOrNull() ?: document.selectFirst(".text-white-50:contains(Bewertungen)")?.text()?.split(" ")?.firstOrNull()?.toDoubleOrNull() ?: 0.0
        } else {
            0.0
        }
        
        val localCast = document.select(".series-group:contains(Besetzung) a").map {
            val actorName = it.text()
            val tmdbPerson = tmdbTvShow?.cast?.find { person -> person.name.equals(actorName, ignoreCase = true) }
            People(
                id = getTvShowIdFromLink(it.attr("href")),
                name = actorName,
                image = tmdbPerson?.image
            )
        }
        
        return TvShow(id = id,
            title = title,
            overview = tmdbTvShow?.overview ?: document.selectFirst("span.description-text")?.text() ?: document.selectFirst("div.series-description p")?.text(),
            released = tmdbTvShow?.released?.let { "${it.get(java.util.Calendar.YEAR)}" } 
                ?: document.selectFirst("a.small.text-muted")?.text() ?: "",
            rating = tmdbTvShow?.rating ?: localRating,
            runtime = tmdbTvShow?.runtime,
            directors = document.select(".series-group:contains(Regisseur) a").map {
                People(
                    id = getTvShowIdFromLink(it.attr("href")),
                    name = it.text()
                )
            },
            cast = localCast,
            genres = tmdbTvShow?.genres ?: document.select(".series-group:contains(Genre) a").map {
                Genre(
                    id = it.text().lowercase(Locale.getDefault()),
                    name = it.text()
                )
            },
            trailer = tmdbTvShow?.trailer ?: document.selectFirst("div[itemprop='trailer'] a")?.attr("href") ?: "",
            poster = tmdbTvShow?.poster
                ?: normalizeImageUrl(document.extractShowPoster()),
            banner = tmdbTvShow?.banner
                ?: normalizeImageUrl(document.extractShowBanner()),
            seasons = document.select("#season-nav ul li a").map {
                val seasonText = it.text().trim()
                val seasonNumber = seasonText.toIntOrNull() ?: 0
                Season(
                    id = getSeasonIdFromLink(it.attr("href")),
                    number = seasonNumber,
                    title = if (seasonText == "Filme") "Filme" else "Staffel $seasonNumber",
                    poster = tmdbTvShow?.seasons?.find { s -> s.number == seasonNumber }?.poster
                )
            },
            imdbId = tmdbTvShow?.imdbId
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val linkWithSplitData = seasonId.split("/")
        val showName = linkWithSplitData[0]
        val seasonNumberStr = linkWithSplitData[1]
        val seasonNumber = Regex("""\d+""").find(seasonNumberStr)!!.value.toInt()

        val document = getService().getTvShowEpisodes(showName, seasonNumberStr)
        
        // Get show title for TMDB lookup
        val title = (document.selectFirst("h1")?.text()?.trim() ?: "").split(" Staffel").firstOrNull()?.trim() ?: ""
        
        val tmdbTvShow = TmdbUtils.getTvShow(title, language = language)
        val tmdbEpisodes = tmdbTvShow?.let { 
            TmdbUtils.getEpisodesBySeason(it.id, seasonNumber, language = language) 
        } ?: emptyList()
        
        return document.select("tr.episode-row")
            .filterNot { row ->
                row.hasClass("upcoming") ||
                        row.selectFirst(".badge-upcoming") != null ||
                        row.selectFirst("td.episode-watch-cell img, td.episode-watch-cell .watch-link") == null ||
                        row.selectFirst("td.episode-watch-cell")?.text()?.contains("TBA", ignoreCase = true) == true
            }
            .map {
                val episodeNumber = it.selectFirst(".episode-number-cell")?.text()?.trim()?.toIntOrNull() ?: 0
            val tmdbEp = tmdbEpisodes.find { ep -> ep.number == episodeNumber }
            
            val episodeLink = it.attr("onclick")
                .substringAfter("window.location='")
                .substringBefore("'")

            Episode(
                id = getEpisodeIdFromLink(episodeLink),
                number = episodeNumber,
                title = tmdbEp?.title ?: it.selectFirst(".episode-title-ger")?.text() 
                    ?: it.selectFirst(".episode-title-eng")?.text() 
                    ?: "Episode $episodeNumber",
                poster = tmdbEp?.poster,
                overview = tmdbEp?.overview
            )
        }
    }

    override suspend fun getGenre(id: String, page: Int): Genre {

        try {
            val shows = mutableListOf<TvShow>()
            val document = getService().getGenre(id, page)
            document.select("div.row.g-3 > div").map {
                shows.add(
                    TvShow(
                        id = it.selectFirst("a")?.attr("href")
                            ?.let { it1 -> getTvShowIdFromLink(it1) } ?: "",
                        title = it.selectFirst("h6")?.text()?.trim() ?: "",
                        poster =normalizeImageUrl(it.extractPoster()))
                    )
            }
            return Genre(id = id, name = id.replaceFirstChar { it.uppercase() }, shows = shows)
        } catch (e: Exception) {
            Log.e("SerienStreamProvider", "Error fetching genre $id page $page", e)
            return Genre(id = id, name = id, shows = emptyList())
        }
    }

    override suspend fun getPeople(id: String, page: Int): People {
        if (page > 1) return People(id, "")
        val document = getService().getPeople(id)
        return People(id = id,
            name = document.selectFirst("h1 strong")?.text() ?: "",
            filmography = document.select("div.row.g-3 > div").map {
                TvShow(
                    id = it.selectFirst("a")?.attr("href")?.let { it1 -> getTvShowIdFromLink(it1) } ?: "",
                    title = it.selectFirst("h6 a")?.text() ?: "",
                    poster = it.selectFirst("img")?.let { img -> img.attr("data-src").takeIf { it.isNotEmpty() } ?: img.attr("src") }
                )
            })
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val servers = mutableListOf<Video.Server>()
        val linkWithSplitData = id.split("/")
        val showName = linkWithSplitData[0]
        val seasonNumber = linkWithSplitData[1]
        val episodeNumber = linkWithSplitData[2]
        val episodeUrl = currentBaseUrl() + "serie/$showName/$seasonNumber/$episodeNumber"
        val document = getService().getTvShowEpisodeServers(showName, seasonNumber, episodeNumber)

        val elements = document.select("button.link-box")
        val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
        for (element in elements) {
            val serverName = element.attr("data-provider-name")
            val language = element.attr("data-language-label")
            val href = element.attr("data-play-url")
            
            if (href.isEmpty()) continue

            try {
                val redirectUrl = currentBaseUrl() + href.removePrefix("/")

                val videoUrlString = runCatching {
                    val serverAfterRedirect = try {
                        getService().getRedirectLink(redirectUrl)
                    } catch (exception: Exception) {
                        val unsafeOkHttpClient = SerienStreamService.buildUnsafe(currentBaseUrl())
                        unsafeOkHttpClient.getRedirectLink(redirectUrl)
                    }
                    val videoUrl = (serverAfterRedirect.raw() as okhttp3.Response).request.url
                    resolveUnfinishedRedirect(videoUrl.toString(), episodeUrl, csrfToken)
                }.getOrElse {
                    resolveUnfinishedRedirect(redirectUrl, episodeUrl, csrfToken)
                }
                
                servers.add(
                    Video.Server(
                        id = videoUrlString,
                        name = "$serverName ($language)"
                    )
                )
            } catch (e: Exception) {
                Log.e("SerienStreamProvider", "Failed to process server '$serverName' with URL '$href'")
            }
        }
        return servers

    }

    /**
     * A normal /r redirect ends at the video host. When SerienStream is
     * challenged, OkHttp stops at SerienStream instead; let the WebView
     * execute the Turnstile flow and return the resulting player URL.
     */
    private suspend fun resolveUnfinishedRedirect(
        url: String,
        episodeUrl: String,
        csrfToken: String = ""
    ): String {
        if (!isSerienStreamUrl(url)) return url

        return redirectResolverMutex.withLock {
            val existingCookies = CookieManager.getInstance()
                .getCookie(currentBaseUrl())
                .orEmpty()
                .trim()
            if (existingCookies.isNotBlank()) {
                val existingSessionRedirect = runCatching {
                    getService().getRedirectLinkWithCookies(url, existingCookies)
                }.getOrNull()
                val existingUrl = existingSessionRedirect
                    ?.let { (it.raw() as okhttp3.Response).request.url.toString() }
                if (!existingUrl.isNullOrBlank() && !isSerienStreamUrl(existingUrl)) {
                    return@withLock existingUrl
                }
            }

            // Attempt background Altcha Proof-of-Work bypass
            val altchaUrl = runCatching {
                resolveAltchaInBackground(url, episodeUrl, csrfToken)
            }.onFailure {
                Log.e("SerienStreamProvider", "Altcha background bypass failed", it)
            }.getOrNull()

            if (!altchaUrl.isNullOrBlank() && !isSerienStreamUrl(altchaUrl)) {
                Log.d("SerienStreamProvider", "Successfully resolved gate via Altcha in background: $altchaUrl")
                return@withLock altchaUrl
            }

            // Mobile completes this bypass in PlayerMobileFragment's dedicated
            // BypassWebViewActivity. Keep the TV challenge in WebViewResolver.
            val isTv = BuildConfig.APP_LAYOUT == "tv" ||
                    (BuildConfig.APP_LAYOUT != "mobile" &&
                            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
            if (!isTv) {
                return@withLock url
            }

            val currentHost = currentDomain().lowercase()
            val episodeHost = runCatching { Uri.parse(episodeUrl).host.orEmpty().lowercase() }.getOrDefault("")
            val baseHost = runCatching { Uri.parse(currentBaseUrl()).host.orEmpty().lowercase() }.getOrDefault("")

            val allowedStaticDomains = setOf(
                "challenges.cloudflare.com",
                "cloudflare.com",
                "altcha.org",
                "cdn.jsdelivr.net",
                "fonts.googleapis.com",
                "fonts.gstatic.com"
            )

            fun isAllowedDomain(host: String): Boolean {
                if (host.isBlank()) return true
                if (currentHost.isNotBlank() && (host == currentHost || host.endsWith(".$currentHost"))) return true
                if (episodeHost.isNotBlank() && (host == episodeHost || host.endsWith(".$episodeHost"))) return true
                if (baseHost.isNotBlank() && (host == baseHost || host.endsWith(".$baseHost"))) return true
                return allowedStaticDomains.any { host == it || host.endsWith(".$it") }
            }

            val result = getWebViewResolver().getResult(
                url = episodeUrl,
                headers = mapOf(
                    "User-Agent" to NetworkClient.USER_AGENT,
                    "Referer" to currentBaseUrl(),
                ),
                shouldAllowResource = { resUrl ->
                    val uri = runCatching { Uri.parse(resUrl) }.getOrNull()
                    val host = uri?.host?.lowercase().orEmpty()
                    val allowed = isAllowedDomain(host)
                    if (!allowed) {
                        Log.d("SerienStreamProvider", "Blocked 3rd party ad resource: $resUrl")
                    }
                    allowed
                },
                shouldAllowNavigation = { navUrl, isMainFrame ->
                    val uri = runCatching { Uri.parse(navUrl) }.getOrNull()
                    val host = uri?.host?.lowercase().orEmpty()
                    val allowed = isAllowedDomain(host)
                    Log.d("SerienStreamProvider", "shouldAllowNavigation: $navUrl -> allowed=$allowed (mainFrame=$isMainFrame)")
                    allowed
                },
                completion = { currentUrl, html, _ ->
                    isTurnstileReady(html) ||
                            (!isCloudflareChallenge(html) &&
                                    (hasLoadedDocument(html) ||
                                            html.contains("link-box", ignoreCase = true) ||
                                            extractPlayableUrl(html, currentUrl) != null ||
                                            (!isSerienStreamUrl(currentUrl) && currentUrl != url)))
                },
                pageReadyScriptProvider = { _, _, _ ->
                    """
                    (function() {
                        if (!document.getElementById('streamflix-gate-style')) {
                            var style = document.createElement('style');
                            style.id = 'streamflix-gate-style';
                            style.innerHTML = `
                                .partner-ad-link, [class*="ad-"], [id*="ad-"] { display: none !important; }
                                #playerPrepareModal { z-index: 999999 !important; }
                                #playerPrepareModal .modal-content { box-shadow: 0 0 35px rgba(0,0,0,0.95) !important; border: 2px solid #4a90e2 !important; }
                            `;
                            (document.head || document.documentElement).appendChild(style);
                        }

                        var token = document.querySelector('#player-prepare-token');
                        var form = document.querySelector('#player-prepare-form');
                        var cfToken = form
                            ? form.querySelector('[name="cf-turnstile-response"]')
                            : null;
                        var altchaToken = form
                            ? form.querySelector('[name="altcha"]')
                            : null;
                        var responseVal = (cfToken && cfToken.value) ? cfToken.value : (altchaToken ? altchaToken.value : '');
                        var responseType = (cfToken && cfToken.value) ? 'turnstile' : (altchaToken && altchaToken.value ? 'altcha' : '');

                        if (token && token.value && responseVal && form &&
                            !form.dataset.streamflixTurnstileReady) {
                            var csrf = form.querySelector('[name="_token"]');
                            form.setAttribute('data-streamflix-csrf', csrf ? csrf.value : '');
                            form.setAttribute('data-streamflix-t', token.value);
                            form.setAttribute('data-streamflix-cf', responseVal);
                            form.setAttribute('data-streamflix-type', responseType);
                            form.dataset.streamflixTurnstileReady = '1';
                        }
                        return token ? (token.value || '') : '';
                    })();
                    """.trimIndent()
                },
            )

            val webViewRedirect = result.finalUrl
                ?.takeUnless(::isSerienStreamUrl)
                ?.takeUnless { it.contains("cloudflare", ignoreCase = true) }
            if (!webViewRedirect.isNullOrBlank()) return@withLock webViewRedirect

            if (isCloudflareChallenge(result.html) && !isTurnstileReady(result.html)) {
                return@withLock url
            }

            val gateFields = extractTurnstileFields(result.html)
            if (gateFields != null) {
                val postFields = mapOf(
                    "_token" to gateFields.csrfToken,
                    "t" to gateFields.turnstileToken,
                    gateFields.paramName to gateFields.responseToken,
                )
                Log.d(
                    "SerienStreamProvider",
                    "Submitting ${gateFields.paramName} gate; tokenLength=${gateFields.turnstileToken.length}, " +
                            "responseLength=${gateFields.responseToken.length}, cookieLength=${result.cookies.length}"
                )
                val gateResponse = runCatching {
                    getService().submitRedirectGate(
                        fields = postFields,
                        cookie = result.cookies,
                    )
                }.getOrElse {
                    SerienStreamService.buildUnsafe(currentBaseUrl()).submitRedirectGate(
                        fields = postFields,
                        cookie = result.cookies,
                    )
                }
                val gateUrl = (gateResponse.raw() as okhttp3.Response).request.url.toString()
                Log.d("SerienStreamProvider", "Gate final URL: $gateUrl")
                if (!isSerienStreamUrl(gateUrl)) return@withLock gateUrl
            }

            val cookieHeader = result.cookies.trim()
            Log.d(
                "SerienStreamProvider",
                "Retrying redirect after episode WebView; clearance=${cookieHeader.contains("cf_clearance")}, cookieLength=${cookieHeader.length}"
            )
            val retried = runCatching {
                if (cookieHeader.isNotBlank()) {
                    getService().getRedirectLinkWithCookies(url, cookieHeader)
                } else {
                    getService().getRedirectLink(url)
                }
            }.getOrElse {
                if (cookieHeader.isNotBlank()) {
                    SerienStreamService.buildUnsafe(currentBaseUrl())
                        .getRedirectLinkWithCookies(url, cookieHeader)
                } else {
                    SerienStreamService.buildUnsafe(currentBaseUrl()).getRedirectLink(url)
                }
            }
            val retriedUrl = (retried.raw() as okhttp3.Response).request.url.toString()
            retriedUrl.takeUnless(::isSerienStreamUrl) ?: url
        }
    }

    private suspend fun resolveAltchaInBackground(
        redirectUrl: String,
        episodeUrl: String,
        csrfToken: String
    ): String? = withContext(Dispatchers.Default) {
        val fullUrl = if (redirectUrl.startsWith("http://") || redirectUrl.startsWith("https://")) {
            redirectUrl
        } else {
            currentBaseUrl() + redirectUrl.removePrefix("/")
        }

        val uri = runCatching { Uri.parse(fullUrl) }.getOrNull()
        val tToken = uri?.getQueryParameter("t")
            ?: runCatching { Uri.decode(fullUrl.substringAfter("t=", "").substringBefore("&")) }.getOrNull()

        if (tToken.isNullOrBlank()) {
            Log.d("SerienStreamProvider", "Altcha: No 't' token found in URL: $redirectUrl")
            return@withContext null
        }

        var token = csrfToken
        if (token.isBlank()) {
            token = runCatching {
                val doc = getService().getCustomUrl(episodeUrl)
                doc.selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
            }.getOrDefault("")
        }
        if (token.isBlank()) {
            token = runCatching {
                val doc = getService().getCustomUrl(currentBaseUrl())
                doc.selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
            }.getOrDefault("")
        }

        if (token.isBlank()) {
            Log.d("SerienStreamProvider", "Altcha: CSRF token not found")
            return@withContext null
        }

        val initResponse = runCatching {
            getService().getAltchaChallenge(referer = episodeUrl)
        }.getOrElse {
            SerienStreamService.buildUnsafe(currentBaseUrl()).getAltchaChallenge(referer = episodeUrl)
        }

        if (!initResponse.isSuccessful) {
            Log.w("SerienStreamProvider", "Altcha init request failed: ${initResponse.code()}")
            return@withContext null
        }

        val bodyString = initResponse.body()?.string().orEmpty()
        if (bodyString.isBlank()) return@withContext null

        val jsonObj = JSONObject(bodyString)
        val algorithm = jsonObj.optString("algorithm", "SHA-256")
        val challenge = jsonObj.optString("challenge")
        val salt = jsonObj.optString("salt")
        val signature = jsonObj.optString("signature")
        val maxNumber = jsonObj.optLong("maxnumber", 100_000L)

        if (challenge.isBlank() || salt.isBlank()) {
            Log.w("SerienStreamProvider", "Altcha init response missing challenge/salt: $bodyString")
            return@withContext null
        }

        val startTime = System.currentTimeMillis()
        val solution = solveAltcha(salt, challenge, maxNumber)
        val duration = System.currentTimeMillis() - startTime

        if (solution == null) {
            Log.w("SerienStreamProvider", "Altcha PoW failed to find solution in ${duration}ms")
            return@withContext null
        }

        Log.d("SerienStreamProvider", "Altcha PoW solved: n=$solution in ${duration}ms")

        val payload = JSONObject().apply {
            put("algorithm", algorithm)
            put("challenge", challenge)
            put("number", solution)
            put("salt", salt)
            put("signature", signature)
        }.toString()

        val altchaBase64 = Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        val postFields = mapOf(
            "_token" to token,
            "t" to tToken,
            "altcha" to altchaBase64
        )

        val gateResponse = runCatching {
            getService().submitRedirectGate(
                fields = postFields,
                referer = episodeUrl
            )
        }.getOrElse {
            SerienStreamService.buildUnsafe(currentBaseUrl()).submitRedirectGate(
                fields = postFields,
                referer = episodeUrl
            )
        }

        val rawResponse = gateResponse.raw() as okhttp3.Response
        val priorLocation = rawResponse.priorResponse?.header("Location")
        val finalUrl = rawResponse.request.url.toString()
        val candidateUrl = if (!priorLocation.isNullOrBlank() && !isSerienStreamUrl(priorLocation)) {
            priorLocation
        } else {
            finalUrl
        }

        if (!candidateUrl.isNullOrBlank() && !isSerienStreamUrl(candidateUrl)) {
            Log.d("SerienStreamProvider", "Altcha gate resolved successfully to: $candidateUrl")
            return@withContext candidateUrl
        }

        Log.w("SerienStreamProvider", "Altcha gate response did not redirect to hoster: $candidateUrl")
        return@withContext null
    }

    private fun solveAltcha(salt: String, targetChallenge: String, maxNumber: Long): Long? {
        if (salt.isBlank() || targetChallenge.isBlank()) return null
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val saltBytes = salt.toByteArray(Charsets.UTF_8)
            val max = if (maxNumber > 0) maxNumber else 100_000L

            for (i in 0L..max) {
                md.reset()
                md.update(saltBytes)
                md.update(i.toString().toByteArray(Charsets.UTF_8))
                val digest = md.digest()
                if (bytesToHex(digest) == targetChallenge) {
                    return i
                }
            }
            null
        } catch (e: Exception) {
            Log.e("SerienStreamProvider", "Error solving Altcha", e)
            null
        }
    }

    private val HEX_ARRAY = "0123456789abcdef".toCharArray()

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = HEX_ARRAY[v ushr 4]
            hexChars[i * 2 + 1] = HEX_ARRAY[v and 0x0F]
        }
        return String(hexChars)
    }

    private data class TurnstileFields(
        val csrfToken: String,
        val turnstileToken: String,
        val responseToken: String,
        val paramName: String = "cf-turnstile-response"
    )

    private fun extractTurnstileFields(html: String): TurnstileFields? {
        val form = org.jsoup.Jsoup.parse(html).selectFirst("#player-prepare-form") ?: return null
        val csrfToken = form.attr("data-streamflix-csrf").trim()
        val turnstileToken = form.attr("data-streamflix-t").trim()
        val cloudflareResponse = form.attr("data-streamflix-cf").trim()
        val type = form.attr("data-streamflix-type").trim()
        val paramName = if (type == "altcha") "altcha" else "cf-turnstile-response"
        return TurnstileFields(csrfToken, turnstileToken, cloudflareResponse, paramName)
            .takeIf {
                it.csrfToken.isNotBlank() &&
                        it.turnstileToken.isNotBlank() &&
                        it.responseToken.isNotBlank()
            }
    }

    private fun extractPlayableUrl(html: String, pageUrl: String?): String? {
        val document = org.jsoup.Jsoup.parse(html, pageUrl.orEmpty())
        return document.select("iframe[src], video[src], video source[src]")
            .asSequence()
            .mapNotNull { it.absUrl("src").ifBlank { it.attr("src").trim() } }
            .firstOrNull { candidate ->
                candidate.startsWith("http", ignoreCase = true) && !isSerienStreamUrl(candidate)
            }
    }

    private fun isCloudflareChallenge(html: String): Boolean {
        return html.contains("challenge-platform", ignoreCase = true) ||
                html.contains("challenges.cloudflare.com", ignoreCase = true) ||
                html.contains("cf-turnstile", ignoreCase = true) ||
                html.contains("cf-browser-verification", ignoreCase = true) ||
                html.contains("challenge-running", ignoreCase = true) ||
                html.contains("cf-chl-", ignoreCase = true) ||
                html.contains("Just a moment", ignoreCase = true)
    }

    private fun isTurnstileReady(html: String): Boolean {
        return html.contains("data-streamflix-turnstile-ready", ignoreCase = true)
    }

    private fun hasLoadedDocument(html: String): Boolean {
        val body = org.jsoup.Jsoup.parse(html).body()
        return body.children().isNotEmpty() || body.text().isNotBlank()
    }

    private fun isSerienStreamUrl(url: String): Boolean {
        return runCatching {
            val host = Uri.parse(url).host.orEmpty().lowercase()
            val currHost = currentDomain().lowercase()
            host == currHost || host.endsWith(".$currHost")
        }.getOrDefault(false)
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val link = server.id
        return Extractor.extract(link)
    }

    interface SerienStreamService {

        companion object {
            private fun OkHttpClient.Builder.applyBrowserHeaders(): OkHttpClient.Builder {
                return addInterceptor { chain ->
                    val request = chain.request().newBuilder()
                        .header("User-Agent", NetworkClient.USER_AGENT)
                        .header(
                            "Accept",
                            "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8"
                        )
                        .header("Accept-Language", "de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7")
                        .build()
                    chain.proceed(request)
                }.cookieJar(NetworkClient.cookieJar)
            }

            private fun getOkHttpClient(): OkHttpClient {
                val appCache = Cache(File("cacheDir", "okhttpcache"), 10 * 1024 * 1024)
                val clientBuilder = OkHttpClient.Builder()
                    .cache(appCache)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .connectTimeout(30, TimeUnit.SECONDS)

                return clientBuilder
                    .applyBrowserHeaders()
                    .dns(DnsResolver.doh)
                    .build()
            }

            private fun getUnsafeOkHttpClient(): OkHttpClient {
                try {
                    val trustAllCerts = arrayOf<TrustManager>(
                        object : X509TrustManager {
                            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
                        }
                    )
                    val sslContext = SSLContext.getInstance("SSL")
                    sslContext.init(null, trustAllCerts, SecureRandom())
                    val sslSocketFactory = sslContext.socketFactory

                    val appCache = Cache(File("cacheDir", "okhttpcache"), 10 * 1024 * 1024)
                    val clientBuilder = OkHttpClient.Builder()
                        .cache(appCache)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .connectTimeout(30, TimeUnit.SECONDS)
                        .sslSocketFactory(sslSocketFactory, trustAllCerts[0] as X509TrustManager)
                        .hostnameVerifier { _, _ -> true }

                    return clientBuilder
                        .applyBrowserHeaders()
                        .dns(DnsResolver.doh)
                        .followRedirects(true)
                        .followSslRedirects(true)
                        .build()
                } catch (e: Exception) {
                    throw RuntimeException(e)
                }
            }

            fun build(baseUrl: String): SerienStreamService {
                val client = getOkHttpClient()
                val retrofit = Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .addConverterFactory(GsonConverterFactory.create())
                    .client(client)
                    .build()
                return retrofit.create(SerienStreamService::class.java)
            }

            fun buildUnsafe(baseUrl: String): SerienStreamService {
                val client = getUnsafeOkHttpClient()
                val retrofit = Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .addConverterFactory(GsonConverterFactory.create())
                    .client(client)
                    .build()
                return retrofit.create(SerienStreamService::class.java)
            }
        }


        @GET(".")
        suspend fun getHome(): Document

        @GET("suche?tab=genres")
        suspend fun getSeriesListWithCategories(): Document

        @GET("serien-alphabet")
        suspend fun getSeriesListAlphabet(): Document

        @GET("suche")
        suspend fun search(
            @Query("term") keyword: String,
            @Query("page") page: Int,
            @Query("tab") tab: String = "shows"
        ): Document
        @GET("suche")
        suspend fun getAllTvShows( @Query("page") page: Int,
                                   @Query("tab") tab: String = "shows"): Document

        @GET("genre/{genreName}")
        suspend fun getGenre(
            @Path("genreName") genreName: String, @Query("page") page: Int
        ): Document

        @GET("{peopleId}")
        suspend fun getPeople(@Path("peopleId", encoded = true) peopleId: String): Document

        @GET("serie/{tvShowName}")
        suspend fun getTvShow(@Path("tvShowName") tvShowName: String): Document

        @GET("serie/{tvShowName}/{seasonNumber}")
        suspend fun getTvShowEpisodes(
            @Path("tvShowName") showName: String, @Path("seasonNumber") seasonNumber: String
        ): Document

        @GET("serie/{tvShowName}/{seasonNumber}/{episodeNumber}")
        suspend fun getTvShowEpisodeServers(
            @Path("tvShowName") tvShowName: String,
            @Path("seasonNumber") seasonNumber: String,
            @Path("episodeNumber") episodeNumber: String
        ): Document

        @GET
        suspend fun getCustomUrl(@Url url: String): Document

        @GET
        @Headers(
            "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            "Accept-Language: de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7",
            "Connection: keep-alive"
        )
        suspend fun getRedirectLink(
            @Url url: String,
            @Header("User-Agent") userAgent: String = NetworkClient.USER_AGENT
        ): Response<ResponseBody>

        @GET
        @Headers(
            "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            "Accept-Language: de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7",
            "Connection: keep-alive"
        )
        suspend fun getRedirectLinkWithCookies(
            @Url url: String,
            @Header("Cookie") cookie: String,
            @Header("User-Agent") userAgent: String = NetworkClient.USER_AGENT
        ): Response<ResponseBody>

        @GET("api/inline/verify-init")
        @Headers(
            "Accept: application/json, text/plain, */*",
            "Accept-Language: de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7",
            "Connection: keep-alive"
        )
        suspend fun getAltchaChallenge(
            @Header("Referer") referer: String? = null,
            @Header("User-Agent") userAgent: String = NetworkClient.USER_AGENT
        ): Response<ResponseBody>

        @FormUrlEncoded
        @POST("r")
        @Headers(
            "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            "Accept-Language: de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7",
            "Connection: keep-alive"
        )
        suspend fun submitRedirectGate(
            @FieldMap fields: Map<String, String>,
            @Header("Cookie") cookie: String? = null,
            @Header("Referer") referer: String? = null,
            @Header("User-Agent") userAgent: String = NetworkClient.USER_AGENT
        ): Response<ResponseBody>
    }

    fun Element.extractPoster(): String {
        posterCandidate("img[data-src]", "data-src")?.let { return it }
        posterCandidate("img[data-srcset]", "data-srcset")?.let { return it }
        select("source[data-srcset]")
            .firstNotNullOfOrNull { source -> source.attr("data-srcset").firstJpegSrcsetEntry() }
            ?.takeIf(::isUsablePosterUrl)
            ?.let { return it }
        posterCandidate("img[srcset]", "srcset")?.let { return it }
        posterCandidate("img[src]", "src")?.let { return it }
        return ""
    }

    fun Element.extractBanner(): String {
        bannerCandidate("img[data-src]", "data-src")?.let { return it }
        bannerCandidate("img[data-srcset]", "data-srcset")?.let { return it }
        select("source[data-srcset]")
            .firstNotNullOfOrNull { source -> source.attr("data-srcset").firstBackdropJpegSrcsetEntry() }
            ?.takeIf(::isUsableBannerUrl)
            ?.let { return it }
        bannerCandidate("img[srcset]", "srcset")?.let { return it }
        bannerCandidate("img[src]", "src")?.let { return it }
        return ""
    }

    fun Document.extractShowPoster(): String {
        selectFirst(".show-cover-mobile picture")
            ?.extractPoster()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        select("div.col-3.col-md-3.col-lg-2 picture")
            .firstNotNullOfOrNull { it.extractPoster().takeIf(String::isNotBlank) }
            ?.let { return it }
        return extractPoster()
    }

    fun Document.extractShowBanner(): String {
        selectFirst(".backdrop-picture picture")
            ?.extractBanner()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return extractBanner()
    }

    private fun Element.posterCandidate(selector: String, attribute: String): String? {
        return selectFirst(selector)
            ?.attr(attribute)
            ?.firstSrcsetEntry()
            ?.takeIf(::isUsablePosterUrl)
    }

    private fun Element.bannerCandidate(selector: String, attribute: String): String? {
        return select(selector)
            .firstNotNullOfOrNull { it.attr(attribute).firstBackdropJpegSrcsetEntry() }
            ?.takeIf(::isUsableBannerUrl)
    }

    private fun String.firstSrcsetEntry(): String? {
        val entries = srcsetEntries()
        return entries.firstOrNull(::looksLikeJpegUrl)
            ?: entries.firstOrNull()
    }

    private fun String.firstJpegSrcsetEntry(): String? {
        val entries = srcsetEntries()
        return entries.firstOrNull(::looksLikeJpegUrl) ?: entries.firstOrNull()
    }

    private fun String.firstBackdropJpegSrcsetEntry(): String? {
        val entries = srcsetEntries().filter(::isUsableBannerUrl)
        return entries.firstOrNull(::looksLikeJpegUrl) ?: entries.firstOrNull()
    }

    private fun String.srcsetEntries(): List<String> {
        return split(",")
            .mapNotNull { entry ->
                entry.trim()
                    .substringBefore(" ")
                    .takeIf { it.isNotBlank() }
            }
    }

    private fun looksLikeJpegUrl(url: String): Boolean {
        val normalized = url.lowercase()
        return normalized.endsWith(".jpg") ||
            normalized.endsWith(".jpeg") ||
            normalized.contains("format=jpg") ||
            normalized.contains("format=jpeg")
    }

    private fun isUsablePosterUrl(url: String): Boolean {
        return url.isNotBlank() &&
            !url.startsWith("data:", ignoreCase = true) &&
            !url.startsWith("javascript:", ignoreCase = true) &&
            url != "#" &&
            !url.contains("/backdrop/", ignoreCase = true) &&
            !url.contains("/assets/", ignoreCase = true) &&
            !url.contains("/logos/", ignoreCase = true) &&
            !url.contains("placeholder", ignoreCase = true) &&
            !url.contains("default", ignoreCase = true) &&
            !url.substringBefore("?").endsWith(".svg", ignoreCase = true)
    }

    private fun isUsableBannerUrl(url: String): Boolean {
        return url.isNotBlank() &&
            !url.startsWith("data:", ignoreCase = true) &&
            !url.startsWith("javascript:", ignoreCase = true) &&
            url != "#" &&
            url.contains("/backdrop/", ignoreCase = true) &&
            !url.contains("/assets/", ignoreCase = true) &&
            !url.contains("/logos/", ignoreCase = true) &&
            !url.substringBefore("?").endsWith(".svg", ignoreCase = true)
    }

    fun normalizeImageUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return if (url.startsWith("http")) url
        else currentBaseUrl().trimEnd('/') + "/" + url.removePrefix("/")
    }

    private fun String.pathSegments(): List<String> {
        val uri = runCatching {
            when {
                startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true) -> Uri.parse(this)
                else -> Uri.parse("https://$this")
            }
        }.getOrNull() ?: return emptyList()
        return uri.pathSegments
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "serie" }
    }


}
