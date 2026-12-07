package com.streamflixreborn.streamflix.utils

import com.streamflixreborn.streamflix.utils.SubtitlePreference.Decision
import com.streamflixreborn.streamflix.utils.SubtitlePreference.TextTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlePreferenceTest {

    // Track set of a VixSrc / VixCloud stream: the forced track is only named "forced".
    private fun vixTracks(selected: Int? = FORCED_IT) = listOf(
        TextTrack("ita", "Italian Forced", isForced = true, isSelected = selected == FORCED_IT),
        TextTrack("ita", "Italian", isForced = false, isSelected = selected == FULL_IT),
        TextTrack("eng", "English", isForced = false, isSelected = selected == FULL_EN),
    )

    private fun decide(choice: String?, tracks: List<TextTrack>, audio: String = "it", forced: Boolean = true) =
        SubtitlePreference.decide(choice, tracks, audio, forced)

    @Test
    fun `nothing remembered for this audio keeps the current behaviour`() {
        assertEquals(Decision.Keep, decide(null, vixTracks()))
        assertEquals(Decision.Keep, decide(null, vixTracks(selected = null)))
    }

    @Test
    fun `subtitles off keeps forced subtitles`() {
        assertEquals(Decision.Keep, decide(SubtitlePreference.OFF, vixTracks()))
    }

    @Test
    fun `subtitles off replaces a full track with the forced track for the audio`() {
        assertEquals(Decision.Select(FORCED_IT), decide(SubtitlePreference.OFF, vixTracks(selected = FULL_IT)))
    }

    @Test
    fun `subtitles off without a forced track for the audio shows nothing`() {
        val tracks = vixTracks(selected = FULL_EN)
        assertEquals(Decision.Disable, decide(SubtitlePreference.OFF, tracks, audio = "en"))
    }

    @Test
    fun `subtitles off hides forced subtitles in another language than the audio`() {
        assertEquals(Decision.Disable, decide(SubtitlePreference.OFF, vixTracks(), audio = "en"))
    }

    @Test
    fun `subtitles off respects the forced subtitle settings`() {
        assertEquals(Decision.Disable, decide(SubtitlePreference.OFF, vixTracks(), forced = false))
    }

    @Test
    fun `a language picks the full track, not the forced one`() {
        assertEquals(Decision.Select(FULL_IT), decide("it", vixTracks()))
        assertEquals(Decision.Select(FULL_EN), decide("en", vixTracks()))
    }

    @Test
    fun `a language with only a forced track picks the forced track`() {
        val tracks = listOf(TextTrack("ita", "Italian Forced", isForced = true, isSelected = false))
        assertEquals(Decision.Select(0), decide("it", tracks))
    }

    @Test
    fun `a language that is not available keeps the current behaviour`() {
        assertEquals(Decision.Keep, decide("fr", vixTracks()))
    }

    @Test
    fun `side-loaded tracks are matched by label`() {
        val tracks = listOf(
            TextTrack(null, "Spanish", isForced = false, isSelected = false),
            TextTrack(null, "English - CC", isForced = false, isSelected = false),
        )
        assertEquals(Decision.Select(1), decide("en", tracks, audio = SubtitlePreference.UNKNOWN_AUDIO))
    }

    @Test
    fun `picking a track remembers its language, picking a forced track means off`() {
        assertEquals("en", SubtitlePreference.choiceFor(TextTrack("eng", "English", false, true)))
        assertEquals("it", SubtitlePreference.choiceFor(TextTrack(null, "Italiano", false, true)))
        assertEquals(SubtitlePreference.OFF, SubtitlePreference.choiceFor(vixTracks()[FORCED_IT]))
        assertNull(SubtitlePreference.choiceFor(TextTrack(null, "Track 1", false, true)))
    }

    @Test
    fun `plain and CC tracks of a language are remembered apart`() {
        val tracks = listOf(
            TextTrack("eng", "English", isForced = false, isSelected = false),
            TextTrack("eng", "English [CC]", isForced = false, isSelected = false, isCc = true),
        )
        assertEquals("en", SubtitlePreference.choiceFor(tracks[0]))
        assertEquals("en+cc", SubtitlePreference.choiceFor(tracks[1]))
        assertEquals(Decision.Select(0), decide("en", tracks, audio = "en"))
        assertEquals(Decision.Select(1), decide("en+cc", tracks, audio = "en"))
    }

    @Test
    fun `the other variant is used when the remembered one is missing`() {
        val ccOnly = listOf(TextTrack("eng", "English SDH", isForced = false, isSelected = false, isCc = true))
        assertEquals(Decision.Select(0), decide("en", ccOnly, audio = "en"))
        assertEquals(Decision.Select(FULL_EN), decide("en+cc", vixTracks()))
    }

    @Test
    fun `a matching track already shown is kept over an equal one`() {
        val tracks = listOf(
            TextTrack("en", "English", isForced = false, isSelected = false),
            TextTrack(null, "eng", isForced = false, isSelected = true),
        )
        assertEquals(Decision.Select(1), decide("en", tracks, audio = "en"))
        val ccShown = tracks + TextTrack(null, "eng (SDH)", isForced = false, isSelected = false, isCc = true)
        assertEquals(Decision.Select(2), decide("en+cc", ccShown, audio = "en"))
    }

    @Test
    fun `a broken track is replaced by another copy of the same language and variant`() {
        val tracks = listOf(
            TextTrack("en", "English", isForced = false, isSelected = false),
            TextTrack("en", "English (SDH)", isForced = false, isSelected = true, isCc = true),
            TextTrack(null, "eng", isForced = false, isSelected = false),
            TextTrack(null, "eng (SDH)", isForced = false, isSelected = false, isCc = true),
        )
        assertEquals(3, SubtitlePreference.replacementFor(tracks, failed = 1))
        assertEquals(2, SubtitlePreference.replacementFor(tracks, failed = 0))
        assertNull(SubtitlePreference.replacementFor(tracks, failed = 1, excluded = setOf(3)))
        assertNull(SubtitlePreference.replacementFor(vixTracks(), failed = FULL_EN))
    }

    @Test
    fun `unknown audio uses the most recent choice`() {
        val stored = mapOf("en" to "en+cc", "it" to "off", "last" to "off")
        assertEquals("en+cc", SubtitlePreference.lookup("en") { stored[it] })
        assertEquals("off", SubtitlePreference.lookup(SubtitlePreference.UNKNOWN_AUDIO) { stored[it] })
        assertNull(SubtitlePreference.lookup("fr") { stored[it] })
        assertEquals("en", SubtitlePreference.lookup(SubtitlePreference.UNKNOWN_AUDIO) { mapOf("und" to "en")[it] })
    }

    @Test
    fun `CC detection`() {
        assertTrue(SubtitlePreference.isCc(true, "English"))
        assertTrue(SubtitlePreference.isCc(false, "English - CC"))
        assertTrue(SubtitlePreference.isCc(false, "English [SDH]"))
        assertTrue(SubtitlePreference.isCc(false, "English (Hearing Impaired)"))
        assertFalse(SubtitlePreference.isCc(false, "English"))
        assertFalse(SubtitlePreference.isCc(false, "Accented"))
        assertFalse(SubtitlePreference.isCc(false, null))
    }

    @Test
    fun `audio key and forced detection`() {
        assertEquals("it", SubtitlePreference.audioKey("ita"))
        assertEquals(SubtitlePreference.UNKNOWN_AUDIO, SubtitlePreference.audioKey(null))
        assertEquals(SubtitlePreference.UNKNOWN_AUDIO, SubtitlePreference.audioKey("und"))
        assertTrue(SubtitlePreference.isForced(true, "Italian", "ita"))
        assertTrue(SubtitlePreference.isForced(false, "Italian [Forced]", "ita"))
        assertTrue(SubtitlePreference.isForced(false, "Italian", "ita-forced"))
        assertFalse(SubtitlePreference.isForced(false, "Italian", "ita"))
    }

    private companion object {
        const val FORCED_IT = 0
        const val FULL_IT = 1
        const val FULL_EN = 2
    }
}
