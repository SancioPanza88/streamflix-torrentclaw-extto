package com.streamflixreborn.streamflix.providers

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
import com.streamflixreborn.streamflix.extractors.VixcloudExtractor
import com.streamflixreborn.streamflix.utils.DnsResolver
import com.streamflixreborn.streamflix.utils.InertiaUtils
import com.streamflixreborn.streamflix.utils.NetworkClient
import com.streamflixreborn.streamflix.utils.UserPreferences
import android.os.Looper
import android.util.Log
import com.tanasi.retrofit_jsoup.converter.JsoupConverterFactory
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object AnimeUnityProvider : Provider {
    private const val DEFAULT_BASE_URL = "https://animeunity.cx"

    override val name = "AnimeUnity"
    override val baseUrl: String
        get() = UserPreferences.resolveProviderBaseUrl(name, DEFAULT_BASE_URL)
    override val logo: String get() = "$baseUrl/img/logo_centered.png"
    override val language = "it"
    
    private const val USER_AGENT = "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val anilistIdCache = ConcurrentHashMap<String, Int>()

    private fun getImageUrl(imageurl: String): String {
        return AnimeUnityService.getImageUrl(imageurl, baseUrl)
    }
    
    private interface KitsuService {
        @POST("graphql")
        suspend fun getEpisodes(@Body body: RequestBody): ResponseBody
    }
    
    private val kitsuService by lazy {
        val client = OkHttpClient.Builder()
            .readTimeout(30, TimeUnit.SECONDS)
            .connectTimeout(30, TimeUnit.SECONDS)
            .build()
            
        Retrofit.Builder()
            .baseUrl("https://kitsu.io/api/")
            .client(client)
            .build()
            .create(KitsuService::class.java)
    }
    
    private suspend fun fetchEpisodeThumbnails(anilistId: Int): Map<Int, String> {
        return try {
            val query = """
                query {
                  lookupMapping(externalId: $anilistId, externalSite: ANILIST_ANIME) {
                    __typename
                    ... on Anime {
                      id
                      episodes(first: 2000) {
                        nodes {
                          number
                          thumbnail {
                            original {
                              url
                            }
                          }
                        }
                      }
                    }
                  }
                }
            """.trimIndent()
            
            val requestBody = JSONObject().apply {
                put("query", query)
            }.toString().toRequestBody("application/json".toMediaType())
            
            val response = kitsuService.getEpisodes(requestBody)
            val responseString = response.string()
            val jsonResponse = JSONObject(responseString)
            
            val episodes = jsonResponse
                .optJSONObject("data")
                ?.optJSONObject("lookupMapping")
                ?.optJSONObject("episodes")
                ?.optJSONArray("nodes")
                ?: return emptyMap()
            
            val thumbnails = mutableMapOf<Int, String>()
            for (i in 0 until episodes.length()) {
                try {
                    val episode = episodes.optJSONObject(i) ?: continue
                    val number = episode.optInt("number", 0)
                    val thumbnail = episode
                        .optJSONObject("thumbnail")
                        ?.optJSONObject("original")
                        ?.optString("url", "")
                        ?: ""
                    
                    if (number > 0 && thumbnail.isNotEmpty()) {
                        thumbnails[number] = thumbnail
                    }
                } catch (e: Exception) {
                    // Skip invalid episodes
                    continue
                }
            }
            thumbnails
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private interface AnimeUnityService {
        @Headers(USER_AGENT)
        @GET(".")
        suspend fun getHome(): Document

        @Headers(USER_AGENT)
        @GET("archive")
        suspend fun getArchivePage(): Document

        @Headers(USER_AGENT)
        @GET("anime/{id}")
        suspend fun getAnime(@Path("id") id: String): Document

        @Headers(USER_AGENT)
        @GET("anime/{id}/{videoId}")
        suspend fun getAnimeVideo(
            @Path("id") id: String,
            @Path("videoId") videoId: String
        ): Document

        @Headers(USER_AGENT)
        @GET("api/archive")
        suspend fun getArchive(
            @Query("query") query: String? = null,
            @Query("type") type: String? = null,
            @Query("genres[]") genreId: Int? = null,
            @Query("page") page: Int = 1
        ): ResponseBody

        @Headers(USER_AGENT)
        @GET("api/anime/{animeId}/episodes")
        suspend fun getEpisodes(
            @Path("animeId") animeId: String,
            @Query("start") start: Int = 1
        ): ResponseBody

        companion object {
            fun getImageUrl(imageurl: String, baseUrl: String): String {
                if (imageurl.isEmpty()) return ""
                if (imageurl.startsWith("http://") || imageurl.startsWith("https://")) return imageurl
                
                val parts = imageurl.split(Regex("[\\\\/]"))
                val filename = parts.lastOrNull() ?: ""
                
                val domain = baseUrl.replace("https://", "").replace("http://", "").replace("www.", "").trimEnd('/')
                
                return "https://img.$domain/anime/$filename"
            }
            
            fun build(baseUrl: String): AnimeUnityService {
                val client = OkHttpClient.Builder()
                    .readTimeout(30, TimeUnit.SECONDS)
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .dns(DnsResolver.doh)
                    .build()

                val retrofit = Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .client(client)
                    .build()

                return retrofit.create(AnimeUnityService::class.java)
            }
        }
    }

    @Volatile
    private var cachedService: AnimeUnityService? = null

    @Volatile
    private var cachedServiceBaseUrl: String? = null

    @Volatile
    private var cachedGenres: List<Genre>? = null

    private fun resolveFinalBaseUrl(startBaseUrl: String): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return startBaseUrl

        return try {
            val client = NetworkClient.default.newBuilder()
                .followRedirects(true)
                .followSslRedirects(true)
                .build()

            val req = Request.Builder()
                .url(startBaseUrl)
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                val finalUri = resp.request.url
                val finalBase = finalUri.scheme + "://" + finalUri.host
                if (finalBase != startBaseUrl.trimEnd('/')) {
                    UserPreferences.setProviderCustomDomain(name, finalUri.host)
                }
                finalBase
            }
        } catch (e: Exception) {
            Log.e("AnimeUnityProvider", "Error resolving final URL: ${e.message}")
            startBaseUrl
        }
    }

    private val service: AnimeUnityService
        get() {
            val current = resolveFinalBaseUrl(baseUrl)

            val cached = cachedService
            if (
                cached != null &&
                cachedServiceBaseUrl == current
            ) {
                return cached
            }

            return synchronized(this) {
                val existing = cachedService
                if (existing != null && cachedServiceBaseUrl == current) {
                    existing
                } else {
                    AnimeUnityService.build(current).also {
                        cachedService = it
                        cachedServiceBaseUrl = current
                    }
                }
            }
        }

    private fun getDataPage(document: Document): JSONObject? {
        val json = InertiaUtils.parseInertiaData(document)
        return if (json.length() == 0) null else json
    }

    private fun JSONObject.optCleanString(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val value = optString(key, "").trim()
        return if (value.equals("null", ignoreCase = true)) "" else value
    }

    private fun extractTitle(data: JSONObject): String {
        val title = data.optCleanString("title")
        if (title.isNotEmpty()) return title
        val titleIt = data.optCleanString("title_it")
        if (titleIt.isNotEmpty()) return titleIt
        val titleEng = data.optCleanString("title_eng")
        if (titleEng.isNotEmpty()) return titleEng
        val titleJa = data.optCleanString("title_ja")
        if (titleJa.isNotEmpty()) return titleJa
        val name = data.optCleanString("name")
        if (name.isNotEmpty()) return name
        return ""
    }

    private fun parseAnimeItem(animeData: JSONObject): AppAdapter.Item? {
        return try {
            val id = animeData.optInt("id", 0)
            val slug = animeData.optCleanString("slug")
            if (id <= 0 || slug.isEmpty()) return null

            val fullId = "$id-$slug"
            val title = extractTitle(animeData)
            if (title.isEmpty()) return null

            val images = animeData.optJSONObject("images")
            val poster = images?.optCleanString("poster")?.ifEmpty { images.optCleanString("cover") } ?: ""
            val banner = images?.optCleanString("banner") ?: ""

            val plot = animeData.optCleanString("plot")
            val score = animeData.optCleanString("score").toDoubleOrNull()
            val year = animeData.optInt("year", 0).let { if (it > 0) it.toString() else "" }
            val type = animeData.optCleanString("type")
            val isMovie = type.contains("movie", ignoreCase = true)

            if (isMovie) {
                Movie(
                    id = fullId,
                    title = title,
                    poster = getImageUrl(poster),
                    banner = getImageUrl(banner),
                    overview = plot,
                    rating = score,
                    released = year
                )
            } else {
                TvShow(
                    id = fullId,
                    title = title,
                    poster = getImageUrl(poster),
                    banner = getImageUrl(banner),
                    overview = plot,
                    rating = score,
                    released = year
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun parseAnimeArray(array: JSONArray?): List<AppAdapter.Item> {
        if (array == null) return emptyList()
        val list = mutableListOf<AppAdapter.Item>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            parseAnimeItem(obj)?.let { list.add(it) }
        }
        return list
    }

    private fun parseLatestEpisodes(dataArray: JSONArray?): List<TvShow> {
        if (dataArray == null) return emptyList()
        val tvShows = mutableListOf<TvShow>()
        val seenAnimeIds = mutableSetOf<Int>()

        for (i in 0 until dataArray.length()) {
            try {
                val item = dataArray.optJSONObject(i) ?: continue
                val epObj = item.optJSONObject("episode") ?: continue
                val animeData = epObj.optJSONObject("anime") ?: continue

                val animeId = animeData.optInt("id", 0)
                if (animeId <= 0 || seenAnimeIds.contains(animeId)) continue
                seenAnimeIds.add(animeId)

                val slug = animeData.optCleanString("slug")
                val title = extractTitle(animeData)
                if (title.isEmpty()) continue

                val images = animeData.optJSONObject("images")
                val poster = images?.optCleanString("poster")?.ifEmpty { images.optCleanString("cover") } ?: ""

                tvShows.add(
                    TvShow(
                        id = "$animeId-$slug",
                        title = title,
                        poster = getImageUrl(poster)
                    )
                )
            } catch (e: Exception) {
                continue
            }
        }
        return tvShows
    }

    override suspend fun getHome(): List<Category> {
        return try {
            val document = service.getHome()
            val dataPage = getDataPage(document) ?: return emptyList()
            val props = dataPage.optJSONObject("props") ?: return emptyList()

            val categories = mutableListOf<Category>()

            val carouselAnimes = props.optJSONArray("carouselAnimes")
            val featured = parseAnimeArray(carouselAnimes)
            if (featured.isNotEmpty()) {
                categories.add(Category(name = Category.FEATURED, list = featured))
            }

            val latestEpisodesData = props.optJSONObject("latestEpisodes")?.optJSONArray("data")
            val latestEpisodes = parseLatestEpisodes(latestEpisodesData)
            if (latestEpisodes.isNotEmpty()) {
                categories.add(Category(name = "Ultimi Episodi", list = latestEpisodes))
            }

            val latestAnimes = props.optJSONArray("latestAnimes")
            val latestAdditions = parseAnimeArray(latestAnimes)
            if (latestAdditions.isNotEmpty()) {
                categories.add(Category(name = "Ultime Aggiunte", list = latestAdditions))
            }

            val topAnimesDay = props.optJSONObject("topAnimes")?.optJSONArray("day")
                ?: props.optJSONObject("topAnimes")?.optJSONArray("week")
            val topAnime = parseAnimeArray(topAnimesDay)
            if (topAnime.isNotEmpty()) {
                categories.add(Category(name = "Top Anime", list = topAnime))
            }

            categories
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun getGenresList(): List<Genre> {
        cachedGenres?.let { return it }
        return try {
            val doc = service.getArchivePage()
            val dataPage = getDataPage(doc)
            val genresArray = dataPage?.optJSONObject("props")?.optJSONArray("animeGenres")
            val list = mutableListOf<Genre>()
            if (genresArray != null) {
                for (i in 0 until genresArray.length()) {
                    val g = genresArray.optJSONObject(i) ?: continue
                    val id = g.optInt("id", 0)
                    val name = g.optCleanString("name")
                    if (id > 0 && name.isNotEmpty()) {
                        list.add(Genre(id = id.toString(), name = name))
                    }
                }
            }
            if (list.isNotEmpty()) {
                cachedGenres = list
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        return try {
            if (query.isBlank()) {
                if (page > 1) return emptyList()
                return getGenresList()
            }

            val response = service.getArchive(query = query, page = page)
            val json = JSONObject(response.string())
            val dataArray = json.optJSONArray("data") ?: return emptyList()
            parseAnimeArray(dataArray)
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        return try {
            val response = service.getArchive(type = "movie", page = page)
            val json = JSONObject(response.string())
            val dataArray = json.optJSONArray("data") ?: return emptyList()
            parseAnimeArray(dataArray).filterIsInstance<Movie>()
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        return try {
            val response = service.getArchive(type = "tv", page = page)
            val json = JSONObject(response.string())
            val dataArray = json.optJSONArray("data") ?: return emptyList()
            parseAnimeArray(dataArray).filterIsInstance<TvShow>()
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun getMovie(id: String): Movie {
        return try {
            val document = service.getAnime(id)
            val dataPage = getDataPage(document)
            val animeObj = dataPage?.optJSONObject("props")?.optJSONObject("anime")
                ?: return Movie(id = id, title = "", poster = "")

            val anilistId = animeObj.optInt("anilist_id", 0)
            if (anilistId > 0) {
                anilistIdCache[id] = anilistId
            }

            val title = extractTitle(animeObj)

            val images = animeObj.optJSONObject("images")
            val poster = images?.optCleanString("poster")?.ifEmpty { images.optCleanString("cover") } ?: ""
            val banner = images?.optCleanString("banner") ?: ""

            val overview = animeObj.optCleanString("plot")
            val rating = animeObj.optCleanString("score").toDoubleOrNull()
            val year = animeObj.optInt("year", 0).let { if (it > 0) it.toString() else "" }
            val runtime = animeObj.optInt("episode_runtime", 0).takeIf { it > 0 }

            val genres = mutableListOf<Genre>()
            val genresArray = animeObj.optJSONArray("genres")
            if (genresArray != null) {
                for (i in 0 until genresArray.length()) {
                    val g = genresArray.optJSONObject(i) ?: continue
                    val gName = g.optCleanString("name")
                    if (gName.isNotEmpty()) {
                        genres.add(Genre(id = "", name = gName))
                    }
                }
            }

            val props = dataPage.optJSONObject("props")
            val recommendations = parseAnimeArray(props?.optJSONArray("relatedAnimes")).filterIsInstance<Show>()

            Movie(
                id = id,
                title = title,
                poster = getImageUrl(poster),
                banner = getImageUrl(banner),
                overview = overview,
                rating = rating,
                released = year,
                runtime = runtime,
                genres = genres,
                recommendations = recommendations
            )
        } catch (e: Exception) {
            Movie(id = id, title = "", poster = "")
        }
    }

    override suspend fun getTvShow(id: String): TvShow {
        return try {
            val document = service.getAnime(id)
            val dataPage = getDataPage(document)
            val animeObj = dataPage?.optJSONObject("props")?.optJSONObject("anime")
                ?: return TvShow(id = id, title = "", poster = "")

            val anilistId = animeObj.optInt("anilist_id", 0)
            if (anilistId > 0) {
                anilistIdCache[id] = anilistId
            }

            val title = extractTitle(animeObj)

            val images = animeObj.optJSONObject("images")
            val poster = images?.optCleanString("poster")?.ifEmpty { images.optCleanString("cover") } ?: ""
            val banner = images?.optCleanString("banner") ?: ""

            val overview = animeObj.optCleanString("plot")
            val rating = animeObj.optCleanString("score").toDoubleOrNull()
            val year = animeObj.optInt("year", 0).let { if (it > 0) it.toString() else "" }
            val runtime = animeObj.optInt("episode_runtime", 0).takeIf { it > 0 }

            val genres = mutableListOf<Genre>()
            val genresArray = animeObj.optJSONArray("genres")
            if (genresArray != null) {
                for (i in 0 until genresArray.length()) {
                    val g = genresArray.optJSONObject(i) ?: continue
                    val gName = g.optCleanString("name")
                    if (gName.isNotEmpty()) {
                        genres.add(Genre(id = "", name = gName))
                    }
                }
            }

            val props = dataPage.optJSONObject("props")
            val recommendations = parseAnimeArray(props?.optJSONArray("relatedAnimes")).filterIsInstance<Show>()

            val loadedEpisodes = props?.optJSONObject("loadedEpisodes")
            var episodesCount = loadedEpisodes?.optInt("total", 0) ?: 0
            if (episodesCount == 0) {
                episodesCount = animeObj.optInt("total_episodes", 0)
            }
            if (episodesCount == 0) {
                val variants = animeObj.optJSONArray("variants")
                if (variants != null) {
                    for (i in 0 until variants.length()) {
                        val vCount = variants.optJSONObject(i)?.optInt("episodes_count", 0) ?: 0
                        if (vCount > episodesCount) episodesCount = vCount
                    }
                }
            }

            val seasons = if (episodesCount > 120) {
                val ranges = calculateEpisodeRanges(episodesCount)
                ranges.mapIndexed { index, (startRange, endRange) ->
                    Season(
                        id = "$id-$startRange-$endRange",
                        number = index + 1,
                        title = "$startRange-$endRange"
                    )
                }
            } else {
                listOf(
                    Season(
                        id = id,
                        number = 1,
                        title = "Episodi"
                    )
                )
            }

            TvShow(
                id = id,
                title = title,
                poster = getImageUrl(poster),
                banner = getImageUrl(banner),
                overview = overview,
                rating = rating,
                released = year,
                runtime = runtime,
                genres = genres,
                recommendations = recommendations,
                seasons = seasons
            )
        } catch (e: Exception) {
            TvShow(id = id, title = "", poster = "")
        }
    }

    private fun calculateEpisodeRanges(episodesCount: Int): List<Pair<Int, Int>> {
        if (episodesCount <= 120) {
            return listOf(Pair(1, episodesCount))
        }

        val ranges = mutableListOf<Pair<Int, Int>>()
        ranges.add(Pair(1, 120))

        val remainingEpisodes = episodesCount - 120
        val additionalRanges = remainingEpisodes / 120
        val finalRange = if (remainingEpisodes % 120 > 0) 1 else 0

        for (i in 0 until additionalRanges + finalRange) {
            val start = 121 + (i * 120)
            val end = minOf(start + 119, episodesCount)
            ranges.add(Pair(start, end))
        }

        return ranges
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        return try {
            val parts = seasonId.split("-")
            val hasRange = parts.size >= 4 && parts[parts.size - 2].toIntOrNull() != null && parts[parts.size - 1].toIntOrNull() != null

            val (animeFullId, startRange) = if (hasRange) {
                val fullId = parts.dropLast(2).joinToString("-")
                val start = parts[parts.size - 2].toInt()
                Pair(fullId, start)
            } else {
                Pair(seasonId, 1)
            }

            val animeIdClean = animeFullId.split("-")[0]

            val anilistId = anilistIdCache[animeFullId] ?: anilistIdCache[seasonId] ?: try {
                val document = service.getAnime(animeFullId)
                val dataPage = getDataPage(document)
                val idFromDoc = dataPage?.optJSONObject("props")?.optJSONObject("anime")?.optInt("anilist_id", 0)?.takeIf { it > 0 }
                if (idFromDoc != null) {
                    anilistIdCache[animeFullId] = idFromDoc
                }
                idFromDoc
            } catch (e: Exception) {
                null
            }

            val thumbnails = if (anilistId != null) {
                fetchEpisodeThumbnails(anilistId)
            } else {
                emptyMap()
            }

            val response = service.getEpisodes(animeIdClean, start = startRange)
            val responseBody = response.string()
            val json = JSONObject(responseBody)
            val episodesArray = json.optJSONArray("episodes") ?: return emptyList()

            val episodesList = mutableListOf<Episode>()
            for (i in 0 until episodesArray.length()) {
                val epData = episodesArray.optJSONObject(i) ?: continue
                val epNumberStr = epData.optCleanString("number")
                val epNumber = epNumberStr.substringBefore("-").substringBefore(".").trim().toIntOrNull() ?: (i + startRange)
                val videos = epData.optJSONArray("videos")

                val videoTokens = mutableListOf<String>()
                if (videos != null) {
                    for (v in 0 until videos.length()) {
                        val vid = videos.optJSONObject(v) ?: continue
                        val vId = vid.optInt("id", 0)
                        val lang = vid.optCleanString("language").ifEmpty { "und" }
                        if (vId > 0) {
                            videoTokens.add("$vId:$lang")
                        }
                    }
                }
                val videoSpec = videoTokens.joinToString(",")
                val epId = if (videoSpec.isNotEmpty()) {
                    "$animeFullId/$epNumber/$videoSpec"
                } else {
                    val singleId = epData.optCleanString("id")
                    "$animeFullId/$epNumber/$singleId"
                }

                val epTitle = "Episodio $epNumberStr"
                val thumbnail = thumbnails[epNumber]

                episodesList.add(
                    Episode(
                        id = epId,
                        number = epNumber,
                        title = epTitle,
                        poster = thumbnail
                    )
                )
            }

            episodesList
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        return try {
            val genreId = id.toIntOrNull() ?: 0
            val genres = getGenresList()
            val genreName = genres.firstOrNull { it.id == id }?.name ?: ""

            val response = service.getArchive(genreId = genreId, page = page)
            val json = JSONObject(response.string())
            val dataArray = json.optJSONArray("data") ?: JSONArray()
            val animeList = parseAnimeArray(dataArray)

            Genre(
                id = id,
                name = genreName,
                shows = animeList.filterIsInstance<Show>()
            )
        } catch (e: Exception) {
            Genre(id = id, name = "", shows = emptyList())
        }
    }

    override suspend fun getPeople(id: String, page: Int): People {
        throw Exception("AnimeUnity doesn't support people search")
    }

    override suspend fun getVideo(server: Video.Server): Video {
        return VixcloudExtractor().extract(server.src)
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        return try {
            if (videoType is Video.Type.Movie) {
                val animeFullId = if (id.contains("/")) id.split("/")[0] else id
                val doc = service.getAnime(animeFullId)
                val dataPage = getDataPage(doc) ?: return emptyList()
                val props = dataPage.optJSONObject("props") ?: return emptyList()

                val epObj = props.optJSONObject("episode")
                val videos = epObj?.optJSONArray("videos")

                if (videos != null && videos.length() > 1) {
                    val activeVideoId = props.optJSONObject("video")?.optInt("id", 0) ?: 0
                    val defaultEmbedUrl = props.optCleanString("embedUrl")

                    val servers = coroutineScope {
                        (0 until videos.length()).map { i ->
                            val vObj = videos.optJSONObject(i) ?: return@map null
                            val vId = vObj.optInt("id", 0)
                            val lang = vObj.optCleanString("language")
                            if (vId <= 0) return@map null

                            async {
                                try {
                                    val embed = if (vId == activeVideoId && defaultEmbedUrl.isNotEmpty()) {
                                        defaultEmbedUrl
                                    } else {
                                        val vDoc = service.getAnimeVideo(animeFullId, vId.toString())
                                        val vDataPage = getDataPage(vDoc)
                                        vDataPage?.optJSONObject("props")?.optCleanString("embedUrl") ?: ""
                                    }

                                    if (embed.isNotEmpty()) {
                                        val serverName = when (lang.lowercase()) {
                                            "ita" -> "Vixcloud (ITA)"
                                            "jpn" -> "Vixcloud (SUB ITA)"
                                            else -> "Vixcloud (${lang.uppercase()})"
                                        }
                                        Video.Server(
                                            id = "$id-$vId",
                                            name = serverName,
                                            src = embed
                                        )
                                    } else null
                                } catch (e: Exception) {
                                    null
                                }
                            }
                        }.filterNotNull().awaitAll().filterNotNull()
                    }
                    if (servers.isNotEmpty()) return servers
                }

                val embedUrl = props.optCleanString("embedUrl")
                return if (embedUrl.isNotEmpty()) {
                    listOf(
                        Video.Server(
                            id = id,
                            name = "Vixcloud",
                            src = embedUrl
                        )
                    )
                } else {
                    emptyList()
                }
            }

            val parts = id.split("/")
            val animeFullId = parts[0]

            if (parts.size >= 3) {
                val videoSpec = parts[2]
                val tokens = videoSpec.split(",")

                val servers = coroutineScope {
                    tokens.map { token ->
                        async {
                            try {
                                val (vId, lang) = if (token.contains(":")) {
                                    val pair = token.split(":")
                                    pair[0] to pair[1]
                                } else {
                                    token to "und"
                                }

                                val doc = service.getAnimeVideo(animeFullId, vId)
                                val dataPage = getDataPage(doc)
                                val embedUrl = dataPage?.optJSONObject("props")?.optCleanString("embedUrl") ?: ""

                                if (embedUrl.isNotEmpty()) {
                                    val serverName = when (lang.lowercase()) {
                                        "ita" -> "Vixcloud (ITA)"
                                        "jpn" -> "Vixcloud (SUB ITA)"
                                        else -> "Vixcloud (${lang.uppercase()})"
                                    }
                                    Video.Server(
                                        id = "$id-$vId",
                                        name = serverName,
                                        src = embedUrl
                                    )
                                } else {
                                    null
                                }
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }.awaitAll().filterNotNull()
                }

                if (servers.isNotEmpty()) return servers
            }

            val doc = if (parts.size >= 2) {
                service.getAnimeVideo(animeFullId, parts[1])
            } else {
                service.getAnime(animeFullId)
            }
            val dataPage = getDataPage(doc)
            val embedUrl = dataPage?.optJSONObject("props")?.optCleanString("embedUrl") ?: ""

            if (embedUrl.isNotEmpty()) {
                listOf(
                    Video.Server(
                        id = id,
                        name = "Vixcloud",
                        src = embedUrl
                    )
                )
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
