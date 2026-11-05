package com.streamflixreborn.streamflix.providers

import com.streamflixreborn.streamflix.adapters.AppAdapter
import com.streamflixreborn.streamflix.models.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrl

// HDFILME_TODAY_NEXT_V1: keep the legacy DLE provider as the alternative path.
internal class HDFilmeTodayAdapter(
    private val root: String,
    private val page: suspend (String) -> Document,
    private val raw: suspend (String) -> String,
    private val post: suspend (String, JSONObject) -> String,
) {
    private fun absolute(value: String): String = if (value.isBlank()) "" else root.toHttpUrl().resolve(value)?.toString().orEmpty()
    private fun paged(value: String, number: Int): String = absolute(value).toHttpUrl()
        .newBuilder().setQueryParameter("page", number.coerceAtLeast(1).toString()).build().toString()
    private fun isSeries(url: String) = Regex("""/(?:serie|serien)/""").containsMatchIn(url)
    private fun title(doc: Document) = doc.selectFirst("h1.dh1, h1")?.text()?.trim().orEmpty()
    private fun poster(doc: Document) = doc.selectFirst(".scheda .poster img, .poster img")?.attr("src")?.let(::absolute).orEmpty()
    private fun banner(doc: Document) = doc.selectFirst(".pcover img")?.attr("src")?.let(::absolute)
    private fun overview(doc: Document) = doc.selectFirst(".trama-dx .dsyn, .dsyn, .trama-dx")?.text()
    private fun genres(doc: Document) = doc.select("main a[href*='/genre/']").map {
        Genre(id = absolute(it.attr("href")), name = it.text())
    }.distinctBy { it.id }

    private fun card(element: Element): AppAdapter.Item? {
        val url = absolute(element.attr("href"))
        if (!Regex("""/(?:filme1|serie|serien)/[^/?#]+""").containsMatchIn(url)) return null
        val name = element.selectFirst(".cv-t, .cw-t")?.text()?.trim()
            ?.takeIf { it.isNotBlank() } ?: element.attr("title").trim().takeIf { it.isNotBlank() } ?: return null
        val image = element.selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } }.orEmpty()
        return if (isSeries(url)) TvShow(id = url, title = name, poster = absolute(image))
            else Movie(id = url, title = name, poster = absolute(image))
    }
    private fun cards(doc: Element): List<AppAdapter.Item> = doc.select("a.cv[href], a.cw[href]")
        .mapNotNull(::card).distinctBy { when (it) { is Movie -> it.id; is TvShow -> it.id; else -> it.toString() } }

    suspend fun home(doc: Document): List<Category> {
        val result = doc.select("main section.rail").mapNotNull { rail ->
            val name = rail.selectFirst(".rail-title")?.text()?.trim().orEmpty()
            val items = cards(rail)
            if (name.isBlank() || items.isEmpty()) null else Category(name = name, list = items)
        }.toMutableList()
        val featured = doc.select(".buehne-slide").mapNotNull { slide ->
            val link = slide.selectFirst("a.cta, a.btn-acc[href], .cta-row a[href]") ?: return@mapNotNull null
            val name = slide.selectFirst(".hero-h2, h2")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: slide.selectFirst(".hero-logo")?.attr("alt")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val url = absolute(link.attr("href"))
            if (isSeries(url)) TvShow(id = url, title = name, banner = slide.selectFirst(".hero-art img")?.attr("src")?.let(::absolute))
            else Movie(id = url, title = name, banner = slide.selectFirst(".hero-art img")?.attr("src")?.let(::absolute))
        }
        if (featured.isNotEmpty()) result.add(0, Category(name = Category.FEATURED, list = featured))
        return result
    }
    suspend fun movies(number: Int): List<Movie> = cards(page(paged("/filme1", number))).filterIsInstance<Movie>()
    suspend fun shows(number: Int): List<TvShow> = cards(page(paged("/serien", number))).filterIsInstance<TvShow>()

    suspend fun search(query: String, number: Int): List<AppAdapter.Item> {
        if (query.isBlank()) {
            if (number > 1) return emptyList()
            return page(root).select("header a[href^='/genre/'], .hdr a[href^='/genre/']").map {
                Genre(id = absolute(it.attr("href")), name = it.text())
            }.distinctBy { it.id }
        }
        val url = absolute("/api/suche").toHttpUrl().newBuilder().addQueryParameter("q", query)
            .addQueryParameter("g", "1").build().toString()
        val rows = JSONObject(raw(url)).optJSONArray("righe") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val href = absolute(row.optString("url"))
            val name = row.optString("titolo").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val image = row.optString("poster").takeIf { it.isNotBlank() }?.let(::absolute).orEmpty()
            if (isSeries(href)) TvShow(id = href, title = name, poster = image)
            else if (href.contains("/filme1/")) Movie(id = href, title = name, poster = image)
            else null
        }.drop((number - 1).coerceAtLeast(0) * 20).take(20)
    }

    // Decode React Flight strings as JSON before reading metadata; do not use a
    // regex over escaped JSON for tokens, titles or episode boundaries.
    private fun objects(doc: Document): List<JSONObject> {
        val output = mutableListOf<JSONObject>()
        fun visit(value: Any?, depth: Int = 0) {
            if (depth > 100) return
            when (value) {
                is JSONObject -> { output.add(value); value.keys().forEach { visit(value.opt(it), depth + 1) } }
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
            }
        }
        for (script in doc.select("script")) {
            val match = Regex("""self\.__next_f\.push\((\[.*])\)""", RegexOption.DOT_MATCHES_ALL)
                .find(script.data()) ?: continue
            val flight = runCatching { JSONArray(match.groupValues[1]).optString(1) }.getOrNull() ?: continue
            flight.lineSequence().forEach { line ->
                val value = line.substringAfter(':', "").trim()
                runCatching {
                    if (value.startsWith("[")) visit(JSONArray(value))
                    else if (value.startsWith("{")) visit(JSONObject(value))
                }
            }
        }
        return output
    }
    private fun imdb(doc: Document): String? = objects(doc).asSequence().map { it.optString("imdb") }
        .firstOrNull { it.matches(Regex("tt\\d+")) }
    private fun initial(doc: Document): JSONObject? = objects(doc).firstOrNull {
        it.has("stagioni") && it.has("mediaId")
    }

    suspend fun movie(id: String): Movie {
        val url = absolute(id.substringBefore('#')); val doc = page(url)
        return Movie(id = id, title = title(doc), poster = poster(doc), banner = banner(doc),
            overview = overview(doc), genres = genres(doc), imdbId = imdb(doc))
    }
    suspend fun show(id: String): TvShow {
        val url = absolute(id.substringBefore('#')); val doc = page(url)
        val seasons = initial(doc)?.optJSONArray("stagioni") ?: JSONArray()
        return TvShow(id = id, title = title(doc), poster = poster(doc), banner = banner(doc),
            overview = overview(doc), genres = genres(doc), imdbId = imdb(doc),
            seasons = (0 until seasons.length()).mapNotNull { i ->
                val row = seasons.optJSONObject(i) ?: return@mapNotNull null
                val n = row.optInt("season_number"); if (n < 1) return@mapNotNull null
                Season(id = "$url#season-$n", number = n, title = row.optString("name", "Staffel $n"))
            })
    }
    suspend fun episodes(id: String): List<Episode> {
        val url = absolute(id.substringBefore('#'))
        val season = id.substringAfter("#season-", "").toIntOrNull() ?: return emptyList()
        val doc = page(url); val initial = initial(doc) ?: return emptyList()
        val media = initial.optLong("mediaId"); if (media < 1) return emptyList()
        val endpoint = absolute("/api/folgen").toHttpUrl().newBuilder()
            .addQueryParameter("m", media.toString()).addQueryParameter("s", season.toString()).build().toString()
        val data = JSONObject(raw(endpoint))
        if (!data.optBoolean("ok")) throw IllegalStateException("HDFilme episode API failed")
        val rows = data.optJSONArray("episodi") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val n = row.optInt("episode_number")
            if (n < 1 || (!row.optBoolean("stream_available") && row.optInt("stream_available") != 1)) return@mapNotNull null
            val picture = row.optString("foto").takeIf { it.isNotBlank() && it != "null" }?.let(::absolute)
            Episode(id = "$url#s${season}e$n", number = n, title = row.optString("name", "Episode $n"),
                poster = picture, overview = row.optString("overview").takeIf { it != "null" })
        }.distinctBy { it.number }.sortedBy { it.number }
    }
    suspend fun genre(id: String, number: Int): Genre {
        val doc = page(paged(id, number))
        return Genre(id = id, name = doc.selectFirst("h1")?.text().orEmpty(), shows = cards(doc).filterIsInstance<Show>())
    }
    suspend fun servers(id: String, episodic: Boolean): List<Video.Server> {
        val doc = page(absolute(id.substringBefore('#')))
        val imdb = imdb(doc) ?: throw IllegalStateException("HDFilme IMDb metadata missing")
        val match = Regex("""#s(\d+)e(\d+)$""").find(id)
        if (episodic && match == null) throw IllegalArgumentException("HDFilme episode identity missing")
        val embed = if (episodic) "https://devideosrc.co/custom/serial/$imdb/${match!!.groupValues[1]}/${match.groupValues[2]}"
            else objects(doc).asSequence().map { it.optString("src") }
                .firstOrNull { it.startsWith("https://devideosrc.co/custom/movie/") }
                ?: "https://devideosrc.co/custom/movie/$imdb"
        val player = page(embed)
        val main = player.selectFirst("main[data-resolve-token][data-id]")
            ?: throw IllegalStateException("HDFilme player metadata missing")
        val payload = JSONObject()
        for (name in listOf("type", "id", "season", "episode", "mode")) {
            val value = main.attr("data-$name")
            if (value.isBlank()) throw IllegalStateException("HDFilme player field missing")
            payload.put(name, value)
        }
        payload.put("token", main.attr("data-resolve-token"))
        val result = JSONObject(post("https://devideosrc.co/api/resolve", payload))
        if (!result.optBoolean("ok")) throw IllegalStateException("HDFilme source API failed")
        val sources = result.optJSONArray("sources") ?: return emptyList()
        val seen = mutableSetOf<String>()
        return (0 until sources.length()).mapNotNull { i ->
            val row = sources.optJSONObject(i) ?: return@mapNotNull null
            val url = row.optString("url")
            if (!url.startsWith("https://") && !url.startsWith("http://")) return@mapNotNull null
            if (!seen.add(url)) return@mapNotNull null
            val host = runCatching { url.toHttpUrl().host }.getOrDefault("Server")
            Video.Server(id = url, name = "Server ${i + 1} ($host)", src = url)
        }
    }
}
