package com.streamflixreborn.streamflix.utils

/**
 * Subtitle choice remembered per profile and per audio language.
 *
 * - Subtitles "off" means forced subtitles only: forced tracks keep showing automatically, as
 *   Netflix documents for Forced Narrative subtitles and as Apple does with "forced only".
 * - Subtitles "on" in a language means the full track in that language, which already contains
 *   the forced lines, so it replaces the forced track (also Netflix's documented rule).
 * - The choice is keyed to the audio language being played, because whether subtitles are wanted
 *   depends on the audio (the idea behind Apple "Automatic", Plex "Shown with foreign audio" and
 *   Jellyfin "Smart"): a choice made with Italian audio is not applied to English audio.
 *
 * With no choice recorded for the current audio language nothing is changed, so the player
 * behaves exactly as before for that video.
 */
object SubtitlePreference {

    /** Stored choice meaning "no full subtitles": only forced tracks may be shown. */
    const val OFF = "off"

    /** Key used when the audio track has no recognisable language. */
    const val UNKNOWN_AUDIO = "und"

    data class TextTrack(
        val language: String?,
        val label: String?,
        val isForced: Boolean,
        val isSelected: Boolean,
    )

    sealed interface Decision {
        /** Leave the selection made by the player and the provider untouched. */
        data object Keep : Decision

        /** Show no subtitles at all. */
        data object Disable : Decision

        /** Show this track (index in the list given to [decide]). */
        data class Select(val index: Int) : Decision
    }

    fun audioKey(audioLanguage: String?): String =
        TrackLanguage.codeOf(audioLanguage) ?: UNKNOWN_AUDIO

    /** Forced flag, or "forced" in the name or language, as some HLS sources only do the latter. */
    fun isForced(hasForcedFlag: Boolean, label: String?, language: String?): Boolean =
        hasForcedFlag ||
            label?.contains("forced", ignoreCase = true) == true ||
            language?.contains("forced", ignoreCase = true) == true

    /** Value to store when the user picks [track]: its language, or [OFF] for a forced track. */
    fun choiceFor(track: TextTrack): String? =
        if (track.isForced) OFF else track.languageCode()

    /**
     * Decides which subtitle track to show for the stored [choice].
     *
     * @param audioKey [audioKey] of the audio being played.
     * @param forcedAllowed whether forced subtitles may show (the existing forced-subtitle settings).
     */
    fun decide(
        choice: String?,
        tracks: List<TextTrack>,
        audioKey: String,
        forcedAllowed: Boolean,
    ): Decision {
        if (choice == null) return Decision.Keep

        if (choice == OFF) {
            // Only forced subtitles for the audio being played may show.
            fun TextTrack.isForcedForAudio() =
                isForced && (audioKey == UNKNOWN_AUDIO || languageCode() == audioKey)

            return when {
                !forcedAllowed -> Decision.Disable
                tracks.filter { it.isSelected }.all { it.isForcedForAudio() } -> Decision.Keep
                else -> {
                    val forced = tracks.indexOfFirst { it.isForcedForAudio() }
                    if (forced >= 0) Decision.Select(forced) else Decision.Disable
                }
            }
        }

        val inLanguage = tracks.withIndex().filter { (_, track) -> track.languageCode() == choice }
        val best = inLanguage.firstOrNull { !it.value.isForced } ?: inLanguage.firstOrNull()
        return best?.let { Decision.Select(it.index) } ?: Decision.Keep
    }

    private fun TextTrack.languageCode(): String? =
        TrackLanguage.codeOf(language) ?: TrackLanguage.codeOf(label)
}
