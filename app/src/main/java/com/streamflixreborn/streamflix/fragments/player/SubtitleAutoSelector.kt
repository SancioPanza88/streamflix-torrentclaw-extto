package com.streamflixreborn.streamflix.fragments.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException
import com.streamflixreborn.streamflix.utils.SubtitlePreference
import com.streamflixreborn.streamflix.utils.UserPreferences

/**
 * Applies the subtitle choice remembered for the audio language being played, once the tracks of
 * a video are known. Runs once per video and audio language, so it never overrides a track the
 * user picks by hand afterwards.
 *
 * When the subtitle track being shown fails to load (some servers list a language twice and one
 * copy is broken), another copy of the same language and variant is shown instead.
 *
 * @param isAllowed false when automatic subtitles are disabled for the current server.
 * @param isForcedAllowed whether forced subtitles may show (forced-subtitle settings).
 */
class SubtitleAutoSelector(
    private val player: Player,
    private val isAllowed: () -> Boolean,
    private val isForcedAllowed: () -> Boolean,
) : Player.Listener, AnalyticsListener {

    private var appliedKey: String? = null
    private val failedTracks = mutableSetOf<String>()

    /** Applies the remembered choice again on the next track change (a new video is loading). */
    fun reset() {
        appliedKey = null
        failedTracks.clear()
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) {
        val format = mediaLoadData.trackFormat ?: return
        val isText = mediaLoadData.trackType == C.TRACK_TYPE_TEXT ||
            MimeTypes.getTrackType(format.sampleMimeType) == C.TRACK_TYPE_TEXT
        if (!isText) return

        val candidates = textTracks(player.currentTracks)
        val failed = candidates.indexOfFirst { it.track.isSelected && it.format.sameTrackAs(format) }
        if (failed < 0 || !failedTracks.add(candidates[failed].format.trackKey())) return

        val excluded = candidates.indices.filter { candidates[it].format.trackKey() in failedTracks }.toSet()
        val replacement = SubtitlePreference.replacementFor(candidates.map { it.track }, failed, excluded)
            ?: return
        val target = candidates[replacement]
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(target.group.mediaTrackGroup, target.trackIndex))
            .build()
    }

    override fun onTracksChanged(tracks: Tracks) {
        val uri = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
        if (tracks.groups.isEmpty()) return

        val audioKey = SubtitlePreference.audioKey(selectedAudioLanguage(tracks))
        val key = "${uri.hashCode()}:${uri.length}:$audioKey"
        if (key == appliedKey) return
        appliedKey = key
        if (!isAllowed()) return

        val candidates = textTracks(tracks)
        val decision = SubtitlePreference.decide(
            choice = UserPreferences.subtitleChoice(audioKey),
            tracks = candidates.map { it.track },
            audioKey = audioKey,
            forcedAllowed = isForcedAllowed(),
        )
        player.trackSelectionParameters = when (decision) {
            SubtitlePreference.Decision.Keep -> return
            SubtitlePreference.Decision.Disable -> player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            is SubtitlePreference.Decision.Select -> {
                val target = candidates[decision.index]
                player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(
                        TrackSelectionOverride(target.group.mediaTrackGroup, target.trackIndex)
                    )
                    .build()
            }
        }
    }

    private class Candidate(
        val group: Tracks.Group,
        val trackIndex: Int,
        val track: SubtitlePreference.TextTrack,
    ) {
        val format: Format get() = group.getTrackFormat(trackIndex)
    }

    // Track ids in Tracks carry a period prefix ("0:subs:English") that load events do not.
    private fun Format.sameTrackAs(other: Format): Boolean =
        if (id != null && other.id != null) id == other.id || id!!.substringAfter(':') == other.id
        else label == other.label && language == other.language

    private fun Format.trackKey(): String = "${id}|${label}|${language}"

    private fun textTracks(tracks: Tracks): List<Candidate> =
        tracks.groups
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group ->
                (0 until group.length)
                    .filter { group.isTrackSupported(it) }
                    .map { index -> Candidate(group, index, textTrack(group, index)) }
            }

    companion object {

        /**
         * Remembers [choice] for the audio language currently playing. A null choice (a track
         * with no recognisable language) forgets the previous one, so it cannot override this pick.
         */
        fun remember(player: Player, choice: String?) {
            val audioKey = SubtitlePreference.audioKey(selectedAudioLanguage(player.currentTracks))
            UserPreferences.setSubtitleChoice(audioKey, choice)
        }

        /**
         * Called before a downloaded subtitle (OpenSubtitles, SubDL) is loaded with the default
         * flag: remembers its language and shows it.
         */
        fun onUserAddedSubtitle(player: Player, choice: String?) {
            remember(player, choice)
            showAddedSubtitle(player)
        }

        /**
         * Called before a subtitle added by the user is loaded with the default flag: drops text
         * overrides that would hide it. A local file alone does not change the remembered choice.
         */
        fun showAddedSubtitle(player: Player) {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
        }

        fun textTrack(group: Tracks.Group, index: Int): SubtitlePreference.TextTrack {
            val format = group.getTrackFormat(index)
            return SubtitlePreference.TextTrack(
                language = format.language,
                label = format.label,
                isForced = SubtitlePreference.isForced(
                    format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                    format.label,
                    format.language,
                ),
                isSelected = group.isTrackSelected(index),
                isCc = SubtitlePreference.isCc(
                    format.roleFlags and
                        (C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND or C.ROLE_FLAG_CAPTION) != 0,
                    format.label,
                ),
            )
        }

        private fun selectedAudioLanguage(tracks: Tracks): String? =
            tracks.groups
                .filter { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                .firstNotNullOfOrNull { group ->
                    (0 until group.length)
                        .firstOrNull { group.isTrackSelected(it) }
                        ?.let { group.getTrackFormat(it).language }
                }
    }
}
