package com.github.damontecres.wholphin.ui.playback

import androidx.compose.ui.text.intl.Locale
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.Playlist
import com.github.damontecres.wholphin.data.model.PlaylistItem
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.ui.formatBitrate
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import io.github.peerless2012.ass.media.AssHandler
import org.jellyfin.sdk.model.api.MediaSegmentDto

data class PlaybackState(
    val playbackError: LoadingState = LoadingState.Loading,
    val currentMediaInfo: CurrentMediaInfo = CurrentMediaInfo.EMPTY,
    val currentPlayback: CurrentPlayback? = null,
    val currentItemPlayback: ItemPlayback? = null,
    val subtitleCues: List<Cue> = emptyList(),
    val playlistIndex: Int = 0,
    val playlist: Playlist = Playlist(emptyList()),
    val maxBitrate: Long = -1L,
    val playerBackend: PlayerBackend = PlayerBackend.EXO_PLAYER,
    val forceTranscoding: Boolean = false,
) {
    val hasNext: Boolean get() = (playlistIndex + 1) < playlist.items.size
    val hasPrevious: Boolean get() = playlistIndex > 0
    val upcomingItems: List<PlaylistItem>
        get() =
            playlist.items.subList(
                (playlistIndex + 1).coerceAtMost(playlist.items.size),
                playlist.items.size,
            )
    val currentItem: PlaylistItem? get() = playlist.items.getOrNull(playlistIndex)

    fun nextItem(): PlaylistItem? = playlist.items.getOrNull(playlistIndex + 1)
}

data class PlayerInstance(
    val player: Player,
    val backend: PlayerBackend,
    val assHandler: AssHandler?,
)

data class MediaSegmentState(
    val segment: MediaSegmentDto,
    val interacted: Boolean,
)

data class AnalyticsState(
    val bitrate: String = formatBitrate(0),
    val bitrateEstimate: String = formatBitrate(0),
    val droppedFrames: Int = 0,
    val videoDecoder: String? = null,
    val audioDecoder: String? = null,
)

data class SubtitleSearchState(
    val status: SubtitleSearchStatus = SubtitleSearchStatus.Inactive,
    val language: String = Locale.current.language,
)

data class PlaybackPageState(
    val playbackState: PlaybackState,
    val loading: DataLoadingState<PlayerInstance> = DataLoadingState.Loading,
    val analyticsState: AnalyticsState = AnalyticsState(),
    val nextUp: BaseItem? = null,
    val currentSegment: MediaSegmentState? = null,
)

class WholphinPlaybackException(
    message: String,
) : Exception(message)
