package com.streamflixreborn.streamflix.providers

import com.streamflixreborn.streamflix.models.TvShow
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class AniWorldParserTest {
    private val base = "https://aniworld.to/"

    @Test fun oldAndNewLinksKeepTheSameContentIds() {
        assertEquals("one-piece", AniWorldParser.contentId("/anime/stream/one-piece"))
        assertEquals("one-piece", AniWorldParser.contentId("https://aniworld.to/anime/one-piece?x=1"))
        assertEquals("one-piece/staffel-1/episode-2", AniWorldParser.contentId("one-piece/staffel-1/episode-2"))
        assertEquals("one-piece/staffel-0/episode-2", AniWorldParser.contentId("/anime/stream/one-piece/filme/film-2"))
    }

    @Test fun lazyArtworkSkipsDataPlaceholdersAndUsesTheConfiguredDomain() {
        val element = Jsoup.parse("""<picture><source type="image/avif" data-srcset="/cover.avif 1x">
            <img src="data:image/gif;base64,abc" data-src="/cover.jpg?format=jpg"></picture>""").selectFirst("picture")
        assertEquals("https://aniworld.cc/cover.jpg?format=jpg", AniWorldParser.image(element, "https://aniworld.cc/"))
        assertEquals("https://cdn.example/cover.jpg", AniWorldParser.absoluteUrl(base, "//cdn.example/cover.jpg"))
        assertNull(AniWorldParser.absoluteUrl(base, "javascript:alert(1)"))
    }

    @Test fun v2HomeUsesOnlyTheActiveRankingTab() {
        val document = Jsoup.parse("""
            <div class="home-hero-slide"><a href="/anime/one-piece"><h2 class="home-hero-title">One Piece</h2></a>
              <picture class="home-hero-bg"><img src="/hero.jpg"></picture></div>
            <section class="v2-section"><h2 class="v2-head__title">Angesagt</h2>
              <div class="tab-pane active"><a class="v2-poster" href="/anime/naruto"><span class="v2-poster__title">Naruto</span><img src="/naruto.jpg"></a></div>
              <div class="tab-pane"><a class="v2-poster" href="/anime/old"><span class="v2-poster__title">Other ranking</span></a></div>
            </section>
            <div class="v2-listcard"><h3 class="v2-listcard__title">Geheimtipps</h3>
              <a class="v2-row" href="/anime/bleach"><span class="v2-row__title">Bleach</span></a></div>
        """)
        val categories = AniWorldParser.home(document, base)
        assertEquals(3, categories.size)
        assertEquals("https://aniworld.to/hero.jpg", (categories[0].list[0] as TvShow).banner)
        assertEquals(listOf("naruto"), categories[1].list.map { (it as TvShow).id })
        assertEquals("Geheimtipps", categories[2].name)
    }

    @Test fun liveSearchAndGenreCardsParseWithoutDuplicateTitleLinks() {
        val document = Jsoup.parse("""
            <div class="cover-card"><a class="show-cover" href="/anime/one-piece"><img src="/one.jpg" alt="One Piece"></a><h6 class="show-title">One Piece</h6></div>
            <a class="show-card" href="/anime/naruto"><img src="/n.jpg" alt="Naruto"></a><a href="/anime/naruto">Naruto</a>
            <a class="show-card" href="/anime/naruto"><img alt="Naruto"></a>
        """)
        assertEquals(listOf("one-piece", "naruto"), AniWorldParser.listing(document, base).map { it.id })
    }

    @Test fun alphabetIncludesNewTitlesAndRejectsEpisodeLinks() {
        val document = Jsoup.parse("""<a href="/anime/new-show">New Show</a>
          <a href="/anime/new-show">New Show</a><a href="/anime/new-show/staffel-1/episode-1">Episode</a>""")
        assertEquals(listOf("new-show"), AniWorldParser.alphabet(document).map { it.id })
    }

    @Test fun genreIdsUseTheActualUrlSlug() {
        val document = Jsoup.parse("""<a href="/genre/komodie">Komödie</a><a href="/genre/komodie">Komödie</a>""")
        val genres = AniWorldParser.genres(document)
        assertEquals(1, genres.size)
        assertEquals("komodie", genres.single().id)
        assertEquals("Komödie", genres.single().name)
    }

    @Test fun detailsPreserveFilmSeasonZeroAndDistinctPeopleRoutes() {
        val document = Jsoup.parse("""
            <h1>One Piece</h1><p class="series-hero__meta"><a href="/jahr/1999">1999</a></p>
            <p class="series-desc"><span data-desc-body>Local description</span><button>mehr</button></p>
            <div class="series-hero__poster"><img data-src="/poster.jpg" src="data:image/gif;base64,x"></div>
            <div class="backdrop-picture"><img data-src="/banner.jpg"></div>
            <nav id="season-nav"><a href="/anime/one-piece/staffel-0">Filme</a><a href="/anime/one-piece/staffel-1">1</a></nav>
            <li class="series-group">Regisseur: <a href="/regisseur/person">Person</a></li>
        """)
        val show = AniWorldParser.details(document, "one-piece", base)
        assertEquals("Local description", show.overview)
        assertEquals(listOf(0, 1), show.seasons.map { it.number })
        assertEquals("one-piece/staffel-0", show.seasons.first().id)
        assertEquals("regisseur/person", show.directors.single().id)
        assertEquals("https://aniworld.to/poster.jpg", show.poster)
    }

    @Test fun upcomingAndUnplayableEpisodesAreExcluded() {
        val document = Jsoup.parse("""<table><tbody>
          <tr class="episode-row" onclick="window.location='/anime/one-piece/staffel-0/episode-1'">
            <th class="episode-number-cell">1</th><td><strong class="episode-title-ger">Der Film</strong></td><td class="episode-watch-cell"><img src="/voe.svg"></td></tr>
          <tr class="episode-row upcoming" onclick="window.location='/anime/one-piece/staffel-0/episode-2'">
            <th class="episode-number-cell">2</th><td class="episode-watch-cell"><img></td></tr>
          <tr class="episode-row" onclick="window.location='/anime/one-piece/staffel-0/episode-3'">
            <th class="episode-number-cell">3</th><td class="episode-watch-cell">TBA</td></tr>
        </tbody></table>""")
        val episodes = AniWorldParser.episodes(document)
        assertEquals(1, episodes.size)
        assertEquals("one-piece/staffel-0/episode-1", episodes.single().id)
        assertEquals("Der Film", episodes.single().title)
    }

    @Test fun serverLanguagesAndSignedRedirectQueryArePreserved() {
        val document = Jsoup.parse("""
          <button data-provider-name="VOE" data-link-id="1" data-language-label="Deutsch · Synchron" data-play-url="/r?t=abc%3D%3D&amp;x=1"></button>
          <button data-provider-name="VOE" data-link-id="2" data-language-label="Deutsch · Untertitel" data-play-url="/r?t=sub"></button>
          <button data-provider-name="Doodstream" data-link-id="3" data-language-id="2" data-play-url="/r?t=en"></button>
          <button data-provider-name="VOE" data-link-id="1" data-language-label="Deutsch · Synchron" data-play-url="/r?t=abc%3D%3D&amp;x=1"></button>
        """)
        val servers = AniWorldParser.servers(document, "one-piece/staffel-1/episode-1", base)
        assertEquals(3, servers.size)
        assertEquals("https://aniworld.to/r?t=abc%3D%3D&x=1", servers[0].src)
        assertEquals("VOE (Deutsch · Synchron)", servers[0].name)
        assertEquals("VOE (Deutsch · Untertitel)", servers[1].name)
        assertEquals("Doodstream (SUB English)", servers[2].name)
        assertNotEquals(servers[0].id, servers[1].id)
    }

    @Test fun incompleteVerificationCannotBeSubmitted() {
        assertNull(AniWorldParser.gateFields("""<form id="player-prepare-form"><input name="_token" value="csrf"></form>"""))
        assertNull(AniWorldParser.gateFields("""<form id="player-prepare-form" data-streamflix-csrf="csrf" data-streamflix-t="t" data-streamflix-response="ok" data-streamflix-parameter="unknown"></form>"""))
    }

    @Test fun completedVerificationKeepsItsRequiredParameters() {
        for (parameter in listOf("cf-turnstile-response", "altcha")) {
            val fields = AniWorldParser.gateFields("""<form id="player-prepare-form" data-streamflix-csrf="csrf" data-streamflix-t="token" data-streamflix-response="response" data-streamflix-parameter="$parameter"></form>""")
            assertEquals(mapOf("_token" to "csrf", "t" to "token", parameter to "response"), fields)
        }
    }
}
