package com.streamflixreborn.streamflix.extractors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VidzySourceParserTest {
    @Test
    fun readsLiteralHlsSourceWithQueryUnchanged() {
        val url = "https://media.example.test/master.m3u8?sig=abc%2Bdef&expires=123"
        val html = """player = videojs('vjsplayer', {
            autoplay: false,
            sources: [{src: "$url", type: "application/x-mpegURL"}]
        });"""
        assertEquals(url, VidzySourceParser.findDirectSource(html))
    }

    @Test
    fun ignoresSubtitleFunctionsAndPosterBeforeVideo() {
        val html = """
            player.loadTracks([{src: (function(u){return u;})('https://subs.example.test/a.vtt')}]);
            var poster = {src: 'https://images.example.test/poster.jpg'};
            sources: [{src: 'https://media.example.test/master.m3u8', type: 'application/x-mpegURL'}]
        """
        assertEquals("https://media.example.test/master.m3u8", VidzySourceParser.findDirectSource(html))
    }

    @Test
    fun acceptsEscapedSlashesAndTypeBeforeSource() {
        val html = """sources: [{type: 'application/x-mpegURL', src: 'https:\/\/media.example.test\/index.m3u8'}]"""
        assertEquals("https://media.example.test/index.m3u8", VidzySourceParser.findDirectSource(html))
    }

    @Test
    fun leavesLegacyEncodedSourceToExistingDecoder() {
        assertNull(VidzySourceParser.findDirectSource(
            """sources: [{src: (function(s){return s;})('encoded'), type: 'application/x-mpegURL'}]"""
        ))
    }

    @Test
    fun rejectsMissingInvalidAndNonHttpSources() {
        for (source in listOf("", "/relative.m3u8", "javascript:alert(1)", "file:///tmp/a", "https://", "https://user:pass@media.example.test/a")) {
            assertNull(source, VidzySourceParser.findDirectSource("sources: [{src: '$source'}]"))
        }
        assertNull(VidzySourceParser.findDirectSource("<html>Unavailable</html>"))
    }
}
