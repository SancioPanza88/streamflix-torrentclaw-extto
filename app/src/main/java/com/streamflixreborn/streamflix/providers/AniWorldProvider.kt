package com.streamflixreborn.streamflix.providers

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.streamflixreborn.streamflix.adapters.AppAdapter
import com.streamflixreborn.streamflix.database.AniWorldDatabase
import com.streamflixreborn.streamflix.database.dao.TvShowDao
import com.streamflixreborn.streamflix.extractors.Extractor
import com.streamflixreborn.streamflix.models.Category
import com.streamflixreborn.streamflix.models.Episode
import com.streamflixreborn.streamflix.models.Genre
import com.streamflixreborn.streamflix.models.Movie
import com.streamflixreborn.streamflix.models.People
import com.streamflixreborn.streamflix.models.TvShow
import com.streamflixreborn.streamflix.models.Video
import com.streamflixreborn.streamflix.utils.AniWorldUpdateTvShowWorker
import com.streamflixreborn.streamflix.utils.DnsResolver
import com.streamflixreborn.streamflix.utils.NetworkClient
import com.streamflixreborn.streamflix.utils.TmdbUtils
import com.streamflixreborn.streamflix.utils.UserPreferences
import com.streamflixreborn.streamflix.utils.WebViewResolver
import com.tanasi.retrofit_jsoup.converter.JsoupConverterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.json.JSONObject
import org.jsoup.nodes.Document
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.FieldMap
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Url
import java.util.concurrent.TimeUnit

object AniWorldProvider : Provider {
    private const val DEFAULT_BASE_URL = "https://aniworld.to/"
    private const val chunkSize = 25
    override val name = "AniWorld"
    override val baseUrl: String
        get() = UserPreferences.resolveProviderBaseUrl(name, DEFAULT_BASE_URL)
    override val logo: String
        get() {
            val originalLogo = "${baseUrl.trimEnd('/')}/assets/logos/logo.svg"
            return "https://wsrv.nl/"
                .toHttpUrlOrNull()!!
                .newBuilder()
                .addQueryParameter("url", originalLogo)
                .addQueryParameter("bg", "637CF9")
                .build()
                .toString()
        }
    override val language = "de"

    @Volatile private var cachedService: Service? = null
    @Volatile private var cachedServiceBaseUrl: String? = null
    private val service: Service
        get() = synchronized(this) {
            val current = baseUrl.trimEnd('/') + "/"
            cachedService?.takeIf { cachedServiceBaseUrl == current }
                ?: Service.build(current).also { cachedService = it; cachedServiceBaseUrl = current }
        }

    private var tvShowDao: TvShowDao? = null
    private var isWorkerScheduled = false
    private lateinit var appContext: Context
    private var preloadJob: Job? = null
    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preloadMutex = Mutex()
    private val redirectMutex = Mutex()
    private val cacheLock = Any()
    private val seriesCache = mutableListOf<TvShow>()
    @Volatile private var isSeriesCacheLoaded = false
    @Volatile private var webViewResolver: WebViewResolver? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        if (tvShowDao == null) tvShowDao = AniWorldDatabase.getInstance(context).tvShowDao()
        if (!isWorkerScheduled) {
            scheduleUpdateWorker(context)
            isWorkerScheduled = true
        }
    }

    private fun scheduleUpdateWorker(context: Context) {
        val request = OneTimeWorkRequestBuilder<AniWorldUpdateTvShowWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "AniWorldUpdateTvShowWorker", ExistingWorkPolicy.KEEP, request
        )
    }

    private fun getDao(): TvShowDao = tvShowDao
        ?: throw IllegalStateException("AniWorldProvider not initialized")

    private fun siteUrl(path: String): String = AniWorldParser.absoluteUrl(baseUrl, path)
        ?: throw IllegalArgumentException("Ungültige AniWorld-Adresse")

    private fun animePath(id: String): String = "anime/${AniWorldParser.contentId(id)}"

    override suspend fun getHome(): List<Category> {
        preloadSeriesAlphabetAsync()
        return AniWorldParser.home(service.document("."), baseUrl)
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (page < 1) return emptyList()
        if (query.isBlank()) {
            if (page > 1) return emptyList()
            return AniWorldParser.genres(service.document("suche"))
        }
        // The website requires at least three characters. Keep short titles such as "86" searchable.
        if (query.trim().length < 3) {
            if (!isSeriesCacheLoaded) preloadSeriesAlphabet()
            return synchronized(cacheLock) {
                seriesCache.filter { it.title.contains(query.trim(), ignoreCase = true) }
                    .drop((page - 1) * chunkSize).take(chunkSize)
            }
        }
        // AniWorld V2 uses GET /suche?term=..., not the retired AJAX endpoint.
        return AniWorldParser.listing(service.search(query.trim(), page), baseUrl)
    }

    override suspend fun getMovies(page: Int): List<Movie> = throw Exception("Keine Filme verfügbar")
    override suspend fun getMovie(id: String): Movie = throw Exception("Keine Filme verfügbar")

    override suspend fun getTvShows(page: Int): List<TvShow> {
        if (page < 1) return emptyList()
        if (!isSeriesCacheLoaded) preloadSeriesAlphabet()
        return getSeriesChunk(page - 1)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val document = service.document(animePath(id))
        val local = AniWorldParser.details(document, id, baseUrl)
        val tmdb = TmdbUtils.getTvShow(local.title, language = language)
        val result = if (tmdb == null) local else local.copy(
            overview = tmdb.overview ?: local.overview,
            rating = tmdb.rating ?: local.rating,
            trailer = tmdb.trailer ?: local.trailer,
            banner = tmdb.banner ?: local.banner,
            imdbId = tmdb.imdbId,
            seasons = local.seasons.map { season ->
                season.copy(poster = tmdb.seasons.find { it.number == season.number }?.poster)
            },
            cast = local.cast.map { person ->
                person.copy(image = tmdb.cast.find { it.name.equals(person.name, true) }?.image)
            }
        )
        updateCachedTvShow(result)
        return result
    }

    private fun updateCachedTvShow(tvShow: TvShow) {
        val poster = tvShow.poster?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            val dao = tvShowDao ?: return@runCatching
            val existing = dao.getById(tvShow.id)
            if (existing != null && existing.poster != poster) {
                dao.update(
                    existing.copy(
                        poster = poster,
                        overview = tvShow.overview ?: existing.overview
                    )
                )
            }
        }
        synchronized(cacheLock) {
            val index = seriesCache.indexOfFirst { it.id == tvShow.id }
            if (index != -1) {
                seriesCache[index] = seriesCache[index].copy(
                    poster = poster,
                    overview = tvShow.overview ?: seriesCache[index].overview
                )
            }
        }
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val id = AniWorldParser.contentId(seasonId)
        val season = Regex("staffel-(\\d+)").find(id)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw IllegalArgumentException("Ungültige AniWorld-Staffel")
        val document = service.document(animePath(id))
        val episodes = AniWorldParser.episodes(document)
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val tmdb = TmdbUtils.getTvShow(title, language = language)
        val metadata = tmdb?.let { TmdbUtils.getEpisodesBySeason(it.id, season, language = language) }.orEmpty()
        return episodes.map { episode ->
            val detail = metadata.find { it.number == episode.number }
            episode.copy(title = detail?.title ?: episode.title, poster = detail?.poster,
                overview = detail?.overview)
        }
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val document = service.genre("genre/${id.trim('/')}", page)
        return Genre(id = id, name = document.selectFirst("h1")?.text()?.trim() ?: id,
            shows = AniWorldParser.listing(document, baseUrl))
    }

    override suspend fun getPeople(id: String, page: Int): People {
        val document = service.people(id.trim('/'), page)
        return People(id = id, name = document.selectFirst("h1")?.text()?.trim().orEmpty(),
            filmography = AniWorldParser.listing(document, baseUrl))
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val episode = AniWorldParser.contentId(id)
        return AniWorldParser.servers(service.document(animePath(episode)), episode, baseUrl)
    }

    private fun isExternalPlayer(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        val siteHosts = setOf(baseUrl.toHttpUrlOrNull()?.host, "aniworld.to", "aniworld.cc", "aniworld.io")
        return siteHosts.none { it != null && (host == it || host.endsWith(".$it")) } &&
            host != "cloudflare.com" && !host.endsWith(".cloudflare.com")
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val episodeId = server.id.substringBefore('#')
        val episodeUrl = siteUrl(animePath(episodeId))
        // Only resolve the selected host. Slow or challenged hosts never delay the server list.
        val direct = try {
            service.redirect(server.src, episodeUrl).raw().request.url.toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (direct != null && isExternalPlayer(direct)) return Extractor.extract(direct, server)

        val link = redirectMutex.withLock {
            val resolver = webViewResolver ?: WebViewResolver(appContext, requireTvConfirmation = true)
                .also { webViewResolver = it }
            val selectedId = JSONObject.quote(server.id.substringAfter('#'))
            val selectedUrl = JSONObject.quote(server.src)
            // Let the site's own UI handle verification. Reuse its session for the final POST.
            val result = resolver.getResult(
                url = episodeUrl,
                headers = mapOf("User-Agent" to NetworkClient.USER_AGENT, "Referer" to baseUrl),
                showImmediately = true,
                completion = { url, html, _ ->
                    isExternalPlayer(url) || AniWorldParser.gateFields(html) != null
                },
                pageReadyScriptProvider = { url, _, _ ->
                    if (isExternalPlayer(url)) null else """
                        (function() {
                          var form = document.getElementById('player-prepare-form');
                          if (!form) return;
                          // Keep the solved token for the native redirect request, even if
                          // the user presses the site's Continue button between polls.
                          if (!form.dataset.streamflixCapture) {
                            form.dataset.streamflixCapture = '1';
                            form.addEventListener('submit', function(event) {
                              event.preventDefault();
                            }, true);
                          }
                          var token = form.querySelector('[name="t"]');
                          if (!token || !token.value) {
                            var buttons = document.querySelectorAll('button[data-play-url]');
                            var selected = null;
                            for (var i = 0; i < buttons.length; i++) {
                              if (buttons[i].getAttribute('data-link-id') === $selectedId ||
                                  new URL(buttons[i].getAttribute('data-play-url'), location.href).href === $selectedUrl) {
                                selected = buttons[i]; break;
                              }
                            }
                            if (selected) {
                              selected.click();
                            }
                          }
                          var csrf = form.querySelector('[name="_token"]');
                          var cf = form.querySelector('[name="cf-turnstile-response"]');
                          var altcha = form.querySelector('[name="altcha"]');
                          var response = cf && cf.value ? cf : altcha;
                          if (token && token.value && csrf && csrf.value && response && response.value) {
                            form.setAttribute('data-streamflix-csrf', csrf.value);
                            form.setAttribute('data-streamflix-t', token.value);
                            form.setAttribute('data-streamflix-response', response.value);
                            form.setAttribute('data-streamflix-parameter', response.name);
                          }
                        })();
                    """.trimIndent()
                }
            )
            result.finalUrl?.takeIf(::isExternalPlayer)?.let { return@withLock it }
            val fields = AniWorldParser.gateFields(result.html)
                ?: throw Exception("AniWorld: Bitte die Video-Verifizierung abschließen und erneut versuchen.")
            val verificationPage = result.finalUrl ?: episodeUrl
            val gateUrl = AniWorldParser.absoluteUrl(verificationPage, "/r")
                ?: throw Exception("AniWorld: Ungültige Hoster-Weiterleitung.")
            val resolved = service.submitGate(gateUrl, fields, result.cookies, verificationPage)
                .raw().request.url.toString()
            if (!isExternalPlayer(resolved)) throw Exception("AniWorld: Die Hoster-Weiterleitung ist noch nicht freigegeben.")
            resolved
        }
        // Keep host metadata for rotating VOE aliases rather than rewriting the host or losing its query.
        return Extractor.extract(link, server)
    }

    private fun preloadSeriesAlphabetAsync() {
        if (preloadJob?.isActive == true || isSeriesCacheLoaded) return
        preloadJob = providerScope.launch {
            try {
                preloadSeriesAlphabet()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next catalog request can retry. Search uses the live site independently.
            }
        }
    }

    private suspend fun preloadSeriesAlphabet() = preloadMutex.withLock {
        if (isSeriesCacheLoaded) return@withLock
        val loaded = AniWorldParser.alphabet(service.document("animes?by=alpha"))
        if (loaded.isEmpty()) throw Exception("AniWorld: Der Anime-Katalog konnte nicht geladen werden.")
        val dao = getDao()
        val existing = dao.getAll().first().associateBy { it.id }
        // Insert new titles only: Room REPLACE would erase favorites and watch history.
        val newShows = loaded.filter { it.id !in existing }
        if (newShows.isNotEmpty()) dao.insertAll(newShows)
        synchronized(cacheLock) {
            seriesCache.clear()
            seriesCache.addAll(loaded.map { existing[it.id] ?: it })
            isSeriesCacheLoaded = true
        }
        scheduleUpdateWorker(appContext)
    }

    fun invalidateCache() = synchronized(cacheLock) {
        seriesCache.clear()
        isSeriesCacheLoaded = false
    }

    fun getSeriesChunk(pageIndex: Int): List<TvShow> = synchronized(cacheLock) {
        val from = pageIndex * chunkSize
        if (from < 0 || from >= seriesCache.size) emptyList()
        else seriesCache.subList(from, minOf(from + chunkSize, seriesCache.size)).toList()
    }

    fun getTotalPages(): Int = synchronized(cacheLock) { (seriesCache.size + chunkSize - 1) / chunkSize }

    private interface Service {
        companion object {
            fun build(baseUrl: String): Service {
                val client = OkHttpClient.Builder()
                    .dns(DnsResolver.doh)
                    .cookieJar(NetworkClient.cookieJar)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .addInterceptor { chain ->
                        chain.proceed(chain.request().newBuilder()
                            .header("User-Agent", NetworkClient.USER_AGENT)
                            .header("Accept-Language", "de-DE,de;q=0.9,en;q=0.7")
                            .build())
                    }.build()
                return Retrofit.Builder().baseUrl(baseUrl).client(client)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .build().create(Service::class.java)
            }
        }

        @GET suspend fun document(@Url path: String): Document
        @GET("suche?type=shows") suspend fun search(@Query("term") query: String, @Query("page") page: Int): Document
        @GET suspend fun genre(@Url path: String, @Query("page") page: Int): Document
        @GET suspend fun people(@Url path: String, @Query("page") page: Int): Document
        @GET suspend fun redirect(@Url url: String, @Header("Referer") referer: String): Response<ResponseBody>
        @POST @FormUrlEncoded
        suspend fun submitGate(@Url url: String, @FieldMap fields: Map<String, String>, @Header("Cookie") cookies: String,
            @Header("Referer") referer: String): Response<ResponseBody>
    }
}
