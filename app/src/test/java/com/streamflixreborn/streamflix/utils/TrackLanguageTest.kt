package com.streamflixreborn.streamflix.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackLanguageTest {

    @Test
    fun `recognises codes with or without region`() {
        assertEquals("en", TrackLanguage.codeOf("en"))
        assertEquals("en", TrackLanguage.codeOf("eng"))
        assertEquals("en", TrackLanguage.codeOf("EN-us"))
        assertEquals("pt", TrackLanguage.codeOf("pt_BR"))
        assertEquals("de", TrackLanguage.codeOf("ger"))
        assertEquals("fr", TrackLanguage.codeOf("fre"))
        assertEquals("he", TrackLanguage.codeOf("iw"))
    }

    @Test
    fun `recognises names in English, natively and in the app languages`() {
        assertEquals("en", TrackLanguage.codeOf("English"))
        assertEquals("en", TrackLanguage.codeOf("Inglese"))
        assertEquals("en", TrackLanguage.codeOf("Englisch"))
        assertEquals("it", TrackLanguage.codeOf("Italiano"))
        assertEquals("es", TrackLanguage.codeOf("Español"))
        assertEquals("fr", TrackLanguage.codeOf("Français"))
        assertEquals("ja", TrackLanguage.codeOf("Japanese"))
    }

    @Test
    fun `recognises the language inside decorated provider labels`() {
        assertEquals("en", TrackLanguage.codeOf("English - CC"))
        assertEquals("en", TrackLanguage.codeOf("English [SDH]"))
        assertEquals("en", TrackLanguage.codeOf("ENG - Forced"))
        assertEquals("es", TrackLanguage.codeOf("Spanish (Latin America)"))
        assertEquals("es", TrackLanguage.codeOf("Latino"))
        assertEquals("es", TrackLanguage.codeOf("Latin American Spanish"))
        assertEquals("pt", TrackLanguage.codeOf("Portuguese (Brazil)"))
        assertEquals("zh", TrackLanguage.codeOf("Chinese - Simplified"))
        assertEquals("it", TrackLanguage.codeOf("1. Italian"))
    }

    @Test
    fun `returns null when there is no language`() {
        assertNull(TrackLanguage.codeOf(null))
        assertNull(TrackLanguage.codeOf(""))
        assertNull(TrackLanguage.codeOf("und"))
        assertNull(TrackLanguage.codeOf("Unknown"))
        assertNull(TrackLanguage.codeOf("Track 1"))
        assertNull(TrackLanguage.codeOf("Subtitle"))
        assertNull(TrackLanguage.codeOf("The.Office.S01E01.720p"))
    }

    @Test
    fun `prefers the saved audio language and keeps the Spanish provider default`() {
        assertArrayEquals(arrayOf("it"), TrackLanguage.preferredAudioLanguages("it", "en"))
        assertArrayEquals(arrayOf("it", "spa"), TrackLanguage.preferredAudioLanguages("it", "es"))
        assertArrayEquals(arrayOf("spa"), TrackLanguage.preferredAudioLanguages(null, "es-MX"))
        assertArrayEquals(emptyArray<String>(), TrackLanguage.preferredAudioLanguages(null, "en"))
    }

    @Test
    fun `names languages in the app language and numbers repeated names`() {
        assertEquals("Inglese", TrackLanguage.displayName("en", java.util.Locale.ITALIAN))
        assertEquals("English", TrackLanguage.displayName("en", java.util.Locale.ENGLISH))
        assertEquals(
            listOf("Inglese", "Inglese 2", "Italiano", "Inglese 3"),
            TrackLanguage.numberDuplicates(listOf("Inglese", "Inglese", "Italiano", "Inglese")),
        )
    }
}
