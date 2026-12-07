package com.streamflixreborn.streamflix.utils

/**
 * Subtitle choice remembered per profile and per audio language.
 *
 * - Subtitles "off" means forced subtitles only: forced tracks keep showing automatically, as
 *   Netflix documents for Forced Narrative subtitles and as Apple does with "forced only".
 * - Subtitles "on" in a language means the full track in that language, which already contains
 *   the forced lines, so it replaces the forced track (also Netflix's documented rule).
 * - Plain and CC (SDH) tracks of a language are different choices, as in Netflix's subtitle menu
 *   ("English" and "English [CC]"): the same variant is picked again, or the other one if it is
 *   the only one available.
 * - The choice is keyed to the audio language being played, because whether subtitles are wanted
 *   depends on the audio (the idea behind Apple "Automatic", Plex "Shown with foreign audio" and
 *   Jellyfin "Smart"): a choice made with Italian audio is not applied to English audio.
 *
 * When the audio language is unknown (common on streaming servers) the most recent choice is used.
 *
 * With no choice recorded for the current audio language nothing is changed, so the player
 * behaves exactly as before for that video.
 */
object SubtitlePreference {

    /** Stored choice meaning "no full subtitles": only forced tracks may be shown. */
    const val OFF = "off"

    /** Key used when the audio track has no recognisable language. */
    const val UNKNOWN_AUDIO = "und"

    /** Stored key holding the most recent choice, whatever the audio. */
    const val LAST_CHOICE = "last"

    /**
     * Choice to apply for [audioKey], read through [stored]. Many servers do not tag the audio
     * language: for unknown audio the most recent choice is used, so the preference still follows
     * the user everywhere.
     */
    fun lookup(audioKey: String, stored: (String) -> String?): String? =
        if (audioKey == UNKNOWN_AUDIO) stored(LAST_CHOICE) ?: stored(UNKNOWN_AUDIO)
        else stored(audioKey)

    /** Suffix of a stored language choice for the CC (SDH) variant, e.g. "en+cc". */
    const val CC_SUFFIX = "+cc"

    data class TextTrack(
        val language: String?,
        val label: String?,
        val isForced: Boolean,
        val isSelected: Boolean,
        val isCc: Boolean = false,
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

    /**
     * CC / SDH track: flagged as describing music and sound or as captions, or named so
     * ("English CC", "English [SDH]", "English (Hearing Impaired)").
     */
    fun isCc(hasCcFlag: Boolean, label: String?): Boolean {
        if (hasCcFlag) return true
        val text = label?.lowercase() ?: return false
        val words = text.split(Regex("[^\\p{L}]+"))
        return "cc" in words || "sdh" in words ||
            "hearing impaired" in text || "closed caption" in text
    }

    /**
     * Value to store when the user picks [track]: its language (with [CC_SUFFIX] for a CC
     * track), or [OFF] for a forced track.
     */
    fun choiceFor(track: TextTrack): String? = when {
        track.isForced -> OFF
        else -> track.languageCode()?.let { if (track.isCc) it + CC_SUFFIX else it }
    }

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

        val wantsCc = choice.endsWith(CC_SUFFIX)
        val language = choice.removeSuffix(CC_SUFFIX)
        val inLanguage = tracks.withIndex().filter { (_, track) -> track.languageCode() == language }
        // Among equal candidates the one already shown wins (provider default or legacy pick),
        // as some servers list the same language twice and only one copy loads.
        val ranked = inLanguage.sortedByDescending { it.value.isSelected }
        val best = ranked.firstOrNull { !it.value.isForced && it.value.isCc == wantsCc }
            ?: ranked.firstOrNull { !it.value.isForced }
            ?: ranked.firstOrNull()
        return best?.let { Decision.Select(it.index) } ?: Decision.Keep
    }

    /**
     * Index of another copy of [failed] (same language, plain or CC, forced or not) to show when
     * [failed] cannot be loaded, skipping the copies in [excluded]; null when there is none.
     */
    fun replacementFor(tracks: List<TextTrack>, failed: Int, excluded: Set<Int> = emptySet()): Int? {
        val broken = tracks.getOrNull(failed) ?: return null
        val language = broken.languageCode() ?: return null
        return tracks.indices.firstOrNull { index ->
            val track = tracks[index]
            index != failed && index !in excluded &&
                track.languageCode() == language &&
                track.isCc == broken.isCc &&
                track.isForced == broken.isForced
        }
    }

    private fun TextTrack.languageCode(): String? =
        TrackLanguage.codeOf(language) ?: TrackLanguage.codeOf(label)
}
