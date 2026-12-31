package com.github.damontecres.wholphin.util

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.github.damontecres.wholphin.data.model.AudioItem
import com.github.damontecres.wholphin.services.audio
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.onMain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.jellyfin.sdk.model.extensions.inWholeTicks
import timber.log.Timber
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Listens to playback and periodically save activity to the server
 */
@OptIn(UnstableApi::class)
class TrackMusicPlaybackListener(
    private val api: ApiClient,
    private val player: Player,
) : Player.Listener {
    private val coroutineScope = CoroutineScope(SupervisorJob() + WholphinDispatchers.Main)
    private val task: TimerTask =
        object : TimerTask() {
            override fun run() {
                try {
                    saveActivity()
                } catch (ex: Exception) {
                    Timber.w(ex, "Exception during track activity timer")
                }
            }
        }

    @Volatile
    private var currentItem: AudioItem? = null

    init {
        launch("init") {
            val delay = 5.seconds.inWholeMilliseconds
            // Every x seconds, check if playing
            TIMER.schedule(task, delay, delay)
        }
    }

    fun release() {
        task.cancel()
        TIMER.purge()
        launch("release") {
            currentItem?.let { reportPlaybackStopped(it.id) }
            currentItem = null
            coroutineScope.cancel()
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying) {
            saveActivity()
        }
    }

    override fun onMediaItemTransition(
        mediaItem: MediaItem?,
        reason: Int,
    ) {
        val audio = mediaItem?.audio
        val previousItem = currentItem
        Timber.v("onMediaItemTransition: itemId=%s, reason=%s", audio?.id, reason)

        // Mark as null temporarily to prevent saveActivity
        currentItem = null

        launch("reportedStopStart") {
            previousItem?.id?.let { stopItemId ->
                reportPlaybackStopped(stopItemId)
            }

            audio?.let { audio ->
                val itemId = audio.id
                Timber.d("reportPlaybackStart for $itemId")
                val info = getCurrentPlayerInfo()
                api.sessionApi.reportPlaybackStart(
                    PlaybackStartInfo(
                        canSeek = true,
                        itemId = itemId,
                        isPaused = info.isPaused,
                        playMethod = audio.playMethod,
                        repeatMode = info.repeatMode,
                        playbackOrder = info.playbackOrder,
                        isMuted = false,
                        audioStreamIndex = null,
                        subtitleStreamIndex = null,
                        playSessionId = null,
                        liveStreamId = null,
                    ),
                )
            }
            currentItem = audio
        }
    }

    private suspend fun reportPlaybackStopped(stopItemId: UUID) {
        Timber.d("reportPlaybackStopped for $stopItemId")
        api.sessionApi.reportPlaybackStopped(
            PlaybackStopInfo(
                itemId = stopItemId,
                positionTicks = null,
                failed = false,
                playSessionId = null,
                liveStreamId = null,
            ),
        )
    }

    private fun saveActivity() {
        launch("saveActivity") {
            currentItem?.let { audio ->
                val info = getCurrentPlayerInfo()
                Timber.v("saveActivity: itemId=%s, pos=%s", audio.id, info.position.milliseconds)
                api.sessionApi.reportPlaybackProgress(
                    PlaybackProgressInfo(
                        itemId = audio.id,
                        positionTicks = info.position.milliseconds.inWholeTicks,
                        canSeek = true,
                        isPaused = info.isPaused,
                        isMuted = false,
                        playMethod = audio.playMethod,
                        repeatMode = info.repeatMode,
                        playbackOrder = info.playbackOrder,
                        audioStreamIndex = null,
                        subtitleStreamIndex = null,
                        playSessionId = null,
                        liveStreamId = null,
                    ),
                )
            }
        }
    }

    private fun launch(
        name: String,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        coroutineScope.launchIO {
            try {
                block.invoke(this)
            } catch (ex: Exception) {
                Timber.w(ex, "Exception during %s", name)
            }
        }
    }

    companion object {
        private const val TAG = "TrackMusicPlaybackListener"

        private val TIMER by lazy { Timer("$TAG-timer", true) }
    }

    private suspend fun getCurrentPlayerInfo(): CurrentPlayerInfo =
        onMain {
            CurrentPlayerInfo(
                position = player.currentPosition,
                isPaused = !player.isPlaying,
                playbackOrder = if (player.shuffleModeEnabled) PlaybackOrder.SHUFFLE else PlaybackOrder.DEFAULT,
                repeatMode =
                    when (player.repeatMode) {
                        Player.REPEAT_MODE_ONE -> RepeatMode.REPEAT_ONE
                        Player.REPEAT_MODE_ALL -> RepeatMode.REPEAT_ALL
                        else -> RepeatMode.REPEAT_NONE
                    },
            )
        }

    private data class CurrentPlayerInfo(
        val position: Long,
        val isPaused: Boolean,
        val playbackOrder: PlaybackOrder,
        val repeatMode: RepeatMode,
    )
}
