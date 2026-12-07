package com.streamflixreborn.streamflix.utils

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleMimeTypeTest {

    @Test
    fun `format comes from the path, not the query`() {
        assertEquals(MimeTypes.TEXT_VTT, "https://host/subtitles_english/d29b17.vtt?k=9aee07".toSubtitleMimeType())
        assertEquals(MimeTypes.APPLICATION_SUBRIP, "https://host/subtitle/ed94.srt?Policy=x&Signature=y".toSubtitleMimeType())
        assertEquals(MimeTypes.TEXT_VTT, "https://host/en.vtt#t=10".toSubtitleMimeType())
        assertEquals(MimeTypes.TEXT_VTT, "English.vtt".toSubtitleMimeType())
        assertEquals(MimeTypes.APPLICATION_SUBRIP, "https://host/subtitle?id=1".toSubtitleMimeType())
    }
}
