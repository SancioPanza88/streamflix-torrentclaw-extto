package com.streamflixreborn.streamflix.providers

import com.streamflixreborn.streamflix.models.Category
import com.streamflixreborn.streamflix.models.Episode
import com.streamflixreborn.streamflix.models.Genre
import com.streamflixreborn.streamflix.models.People
import com.streamflixreborn.streamflix.models.Season
import com.streamflixreborn.streamflix.models.TvShow
import com.streamflixreborn.streamflix.models.Video
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI

/** AniWorld V2 markup. IDs stay relative so existing favorites and history still work. */
internal object AniWorldParser {
    fun contentId(value: String): String {
        val path = runCatching { URI(value.trim()).rawPath }.getOrNull()
            ?: value.substringBefore('?').substringBefore('#')
        return path.trim('/').removePrefix("anime/").removePrefix("stream/")
            .split('/').filter(String::isNotBlank).mapIndexed { index, segment ->
                when {
                    index == 1 && segment.lowercase() in setOf("filme", "specials", "movies") -> "staffel-0"
                    index == 2 && segment.startsWith("film-") -> segment.replaceFirst("film-", "episode-")
                    else -> segment
                }
            }.joinToString("/")
    }

    fun absoluteUrl(baseUrl: String, value: String): String? {
        if (value.isBlank()) return null
        return runCatching { URI(baseUrl.trimEnd('/') + "/").resolve(value.trim()) }
            .getOrNull()?.takeIf { it.scheme in listOf("http", "https") && !it.host.isNullOrBlank() }
            ?.toString()
    }

    fun image(element: Element?, baseUrl: String): String? {
        if (element == null) return null
        val images = if (element.tagName() == "img") listOf(element) else element.select("img")
        for (img in images) {
            for (attribute in listOf("data-src", "src", "data-srcset", "srcset")) {
                val value = img.attr(attribute).trim().substringBefore(',').trim().substringBefore(' ')
                absoluteUrl(baseUrl, value)?.let { return it }
            }
        }
        // Prefer JPEG/WebP to AVIF for older Android TV devices.
        val sources = element.select("source").sortedBy {
            when (it.attr("type")) { "image/jpeg" -> 0; "image/webp" -> 1; else -> 2 }
        }
        return sources.firstNotNullOfOrNull {
            val srcset = it.attr("data-srcset").ifBlank { it.attr("srcset") }
            absoluteUrl(baseUrl, srcset.trim().substringBefore(',').trim().substringBefore(' '))
        }
    }

    private fun show(element: Element, baseUrl: String): TvShow? {
        val link = element.takeIf { it.tagName() == "a" && it.hasAttr("href") }
            ?: element.selectFirst("a[href*=/anime/]") ?: return null
        val id = contentId(link.attr("href")).substringBefore('/')
        if (id.isBlank()) return null
        val title = element.selectFirst(
            ".home-hero-title, .v2-poster__title, .v2-row__title, .show-title, h3, h6"
        )?.text()?.trim()?.takeIf(String::isNotBlank)
            ?: element.selectFirst("img[alt]")?.attr("alt")?.takeIf(String::isNotBlank)
            ?: link.text().trim().takeIf(String::isNotBlank) ?: return null
        return TvShow(id = id, title = title, poster = image(element, baseUrl))
    }

    fun home(document: Document, baseUrl: String): List<Category> = buildList {
        val featured = document.select(".home-hero-slide").mapNotNull { slide ->
            show(slide, baseUrl)?.copy(
                poster = null, banner = image(slide.selectFirst(".home-hero-bg"), baseUrl)
            )
        }.distinctBy { it.id }
        if (featured.isNotEmpty()) add(Category(name = Category.FEATURED, list = featured))
        document.select("section.v2-section").forEach { section ->
            val title = section.selectFirst("h2.v2-head__title")?.text().orEmpty()
            val active = section.selectFirst(".tab-pane.active") ?: section
            val shows = active.select("a.v2-poster").mapNotNull { show(it, baseUrl) }.distinctBy { it.id }
            if (title.isNotBlank() && shows.isNotEmpty()) add(Category(name = title, list = shows))
        }
        document.select(".v2-listcard").forEach { card ->
            val title = card.selectFirst(".v2-listcard__title")?.text().orEmpty()
            val shows = card.select("a.v2-row").mapNotNull { show(it, baseUrl) }.distinctBy { it.id }
            if (title.isNotBlank() && shows.isNotEmpty()) add(Category(name = title, list = shows))
        }
    }

    fun listing(document: Document, baseUrl: String): List<TvShow> =
        document.select(".cover-card, a.show-card, .coverListItem")
            .mapNotNull { show(it, baseUrl) }.distinctBy { it.id }

    fun alphabet(document: Document): List<TvShow> = document.select("a[href*=/anime/]")
        .mapNotNull {
            val id = contentId(it.attr("href"))
            val title = it.text().trim()
            if (id.isBlank() || id.contains('/') || title.isBlank()) null
            else TvShow(id = id, title = title)
        }.distinctBy { it.id }

    fun genres(document: Document): List<Genre> = document.select("a[href^=/genre/]")
        .map { Genre(id = it.attr("href").substringAfterLast('/'), name = it.text().trim()) }
        .filter { it.id.isNotBlank() && it.name.isNotBlank() }.distinctBy { it.id }

    private fun people(element: Element): People = People(
        id = element.attr("href").trim('/'), name = element.text().trim()
    )

    fun details(document: Document, id: String, baseUrl: String): TvShow = TvShow(
        id = id,
        title = document.selectFirst("h1")?.text()?.trim().orEmpty(),
        overview = document.selectFirst("[data-desc-body], .description-text, .series-description p")?.text(),
        released = document.selectFirst(".series-hero__meta a[href^=/jahr/]")?.text(),
        poster = image(document.selectFirst(".series-hero__poster"), baseUrl),
        banner = image(document.selectFirst(".backdrop-picture"), baseUrl),
        trailer = document.selectFirst("[itemprop=trailer] a")?.attr("href"),
        seasons = document.select("#season-nav a[href]").mapNotNull {
            val seasonId = contentId(it.attr("href"))
            val number = Regex("staffel-(\\d+)").find(seasonId)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            Season(id = seasonId, number = number, title = if (number == 0) "Filme / Specials" else "Staffel $number")
        }.distinctBy { it.id },
        genres = document.select(".series-hero__meta-genres a[href^=/genre/], .series-group a[href^=/genre/]")
            .map { Genre(id = it.attr("href").substringAfterLast('/'), name = it.text()) }.distinctBy { it.id },
        directors = document.select(".series-group:contains(Regisseur) a").map(::people),
        cast = document.select(".series-group:contains(Besetzung) a").map(::people),
    )

    fun episodes(document: Document): List<Episode> = document.select("tr.episode-row")
        .filterNot {
            it.hasClass("upcoming") || it.selectFirst(".badge-upcoming") != null ||
                it.selectFirst(".episode-watch-cell img, .episode-watch-cell .watch-link") == null ||
                it.selectFirst(".episode-watch-cell")?.text()?.contains("TBA", ignoreCase = true) == true
        }.mapNotNull { row ->
            val link = row.selectFirst("a[href*=/anime/]")?.attr("href")
                ?: Regex("[\"']((?:https?://[^/]+)?/anime/[^\"']+)[\"']")
                    .find(row.attr("onclick"))?.groupValues?.get(1) ?: return@mapNotNull null
            val id = contentId(link)
            if (id.split('/').size != 3) return@mapNotNull null
            val number = row.selectFirst(".episode-number-cell")?.text()?.trim()?.toIntOrNull()
                ?: return@mapNotNull null
            Episode(id = id, number = number,
                title = row.selectFirst(".episode-title-ger")?.text()?.takeIf(String::isNotBlank)
                    ?: row.selectFirst(".episode-title-eng")?.text()?.takeIf(String::isNotBlank)
                    ?: "Episode $number")
        }.distinctBy { it.id }

    fun servers(document: Document, episodeId: String, baseUrl: String): List<Video.Server> =
        document.select("button[data-play-url]").mapNotNull { button ->
            val url = absoluteUrl(baseUrl, button.attr("data-play-url")) ?: return@mapNotNull null
            val host = button.attr("data-provider-name").ifBlank { button.text().trim() }
            if (host.isBlank()) return@mapNotNull null
            val language = button.attr("data-language-label").ifBlank {
                when (button.attr("data-language-id")) {
                    "1" -> "DUB"; "2" -> "SUB English"; "3" -> "SUB"; else -> ""
                }
            }
            val linkId = button.attr("data-link-id").ifBlank { url }
            Video.Server(id = "${contentId(episodeId)}#$linkId",
                name = if (language.isBlank()) host else "$host ($language)", src = url)
        }.distinctBy { it.id }

    fun gateFields(html: String): Map<String, String>? {
        val form = org.jsoup.Jsoup.parse(html).selectFirst("#player-prepare-form") ?: return null
        val csrf = form.attr("data-streamflix-csrf")
        val token = form.attr("data-streamflix-t")
        val response = form.attr("data-streamflix-response")
        val parameter = form.attr("data-streamflix-parameter")
        if (csrf.isBlank() || token.isBlank() || response.isBlank() ||
            parameter !in listOf("cf-turnstile-response", "altcha")) return null
        return mapOf("_token" to csrf, "t" to token, parameter to response)
    }
}
