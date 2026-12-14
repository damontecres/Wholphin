package com.github.damontecres.wholphin.ui.playback

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import com.github.damontecres.wholphin.preferences.DpadSeekMode
import com.github.damontecres.wholphin.ui.seekBack
import com.github.damontecres.wholphin.ui.seekForward
import kotlin.time.Duration

/**
 * Handles [KeyEvent]s during playback on [PlaybackPage]
 */
class PlaybackKeyHandler(
    private val player: Player,
    private val controlsEnabled: Boolean,
    private val skipWithLeftRight: Boolean,
    private val seekBack: Duration,
    private val seekForward: Duration,
    private val getDurationMs: () -> Long,
    private val controllerViewState: ControllerViewState,
    private val updateSkipIndicator: (Long) -> Unit,
    private val clearSkipIndicator: () -> Unit,
    private val skipBackOnResume: Duration?,
    private val oneClickPause: Boolean,
    private val onInteraction: () -> Unit,
    private val onStop: () -> Unit,
    private val onPlaybackDialogTypeClick: (PlaybackDialogType) -> Unit,
    private val isDpadSeekVisible: () -> Boolean = { false },
    private val onDpadSeek: (Long) -> Unit = { },
    private val dpadSeekMode: DpadSeekMode,
    private val onSeekToNext: () -> Unit,
    private val onPSeekToPrevious: () -> Unit,
    private val isLiveTv: () -> Boolean = { false },
    private val liveTvZapEnabled: () -> Boolean = { false },
    private val isChannelCarouselVisible: () -> Boolean = { false },
    private val onZap: (ZapDirection) -> Unit = {},
    private val onOpenChannelCarousel: () -> Unit = {},
) {
    private var leftHandledByRepeat = false
    private var rightHandledByRepeat = false

    fun onKeyEvent(it: KeyEvent): Boolean {
        if (it.type == KeyEventType.KeyUp) onInteraction.invoke()

        if (!controlsEnabled) {
            return false
        }

        if (isLiveTv()) {
            return onLiveTvKeyEvent(it)
        }

        if (handleHoldSkip(it)) {
            return true
        } else if (it.type != KeyEventType.KeyUp) {
            return false
        }

        var result = true
        if (isDirectionalDpad(it) || isEnterKey(it) || isControllerMedia(it)) {
            if (!controllerViewState.controlsVisible) {
                if (skipWithLeftRight && isSkipBack(it)) {
                    seekBy(-seekBack)
                } else if (skipWithLeftRight && isSkipForward(it)) {
                    seekBy(seekForward)
                } else if (isEnterKey(it) && isDpadSeekVisible()) {
                    // If d-pad seek bar is visible, hide it
                    clearSkipIndicator.invoke()
                } else if (oneClickPause && isEnterKey(it)) {
                    val wasPlaying = player.isPlaying
                    Util.handlePlayPauseButtonAction(player)
                    if (!wasPlaying) {
                        skipBackOnResume?.let {
                            player.seekBack(it)
                        }
                    }
                } else {
                    controllerViewState.showControls()
                }
            } else {
                // When controller is visible, its buttons will handle pulsing
            }
        } else if (isMedia(it)) {
            when (it.key) {
                Key.MediaPlay, Key.MediaPause, Key.MediaPlayPause -> {
                    // no-op, MediaSession will handle
                }

                Key.MediaFastForward, Key.MediaSkipForward -> {
                    player.seekForward(seekForward)
                    updateSkipIndicator(seekForward.inWholeMilliseconds)
                }

                Key.MediaRewind, Key.MediaSkipBackward -> {
                    player.seekBack(seekBack)
                    updateSkipIndicator(-seekBack.inWholeMilliseconds)
                }

                Key.MediaNext -> {
                    onSeekToNext.invoke()
                }

                Key.MediaPrevious -> {
                    onPSeekToPrevious.invoke()
                }

                Key.Captions -> {
                    onPlaybackDialogTypeClick.invoke(PlaybackDialogType.CAPTIONS)
                }

                Key.MediaAudioTrack -> {
                    onPlaybackDialogTypeClick.invoke(PlaybackDialogType.AUDIO)
                }

                Key.MediaStop -> {
                    onStop.invoke()
                }

                else -> {
                    result = false
                }
            }
        } else if (isEnterKey(it) && !controllerViewState.controlsVisible) {
            controllerViewState.showControls()
        } else if (isBackKey(it) && controllerViewState.controlsVisible) {
            // TODO change this to a BackHandler?
            controllerViewState.hideControls()
        } else {
            controllerViewState.pulseControls()
            result = false
        }
        return result
    }

    private fun onLiveTvKeyEvent(it: KeyEvent): Boolean {
        if (isChannelCarouselVisible()) {
            return false
        }

        // Physical / mapped CH+ and CH- work whether controls are hidden or visible
        if (isChannelUp(it) || isChannelDown(it)) {
            return handleLiveTvZapKey(
                event = it,
                direction = if (isChannelUp(it)) ZapDirection.DOWN_THE_LIST else ZapDirection.UP_THE_LIST,
                hideControlsFirst = true,
            )
        }

        // D-pad Up/Down zap fires immediately on KeyDown when controls are hidden
        if (!controllerViewState.controlsVisible && liveTvZapEnabled() && (isUp(it) || isDown(it))) {
            return handleLiveTvZapKey(
                event = it,
                direction = if (isUp(it)) ZapDirection.UP_THE_LIST else ZapDirection.DOWN_THE_LIST,
                hideControlsFirst = false,
            )
        }

        if (it.type != KeyEventType.KeyUp) {
            // These keys are acted on at KeyUp. The KeyDown must still be consumed while the controls are hidden,
            // otherwise Compose runs a focus search for unhandled D-pad keys which can move focus away from the
            // player surface so the KeyUp never reaches this handler (same reason VOD consumes it in handleHoldSkip)
            return !controllerViewState.controlsVisible &&
                (isDirectionalDpad(it) || isEnterKey(it) || isControllerMedia(it))
        }

        var result = true
        if (isDirectionalDpad(it) || isEnterKey(it) || isControllerMedia(it)) {
            if (!controllerViewState.controlsVisible) {
                if (isDpadLeft(it) || isDpadRight(it) || isControllerMedia(it)) {
                    onOpenChannelCarousel.invoke()
                } else {
                    controllerViewState.showControls()
                }
            } else {
                // When controller is visible, its buttons handle navigation and pulsing
            }
        } else if (isMedia(it)) {
            when (it.key) {
                Key.MediaPlay, Key.MediaPause, Key.MediaPlayPause,
                Key.MediaFastForward, Key.MediaSkipForward,
                Key.MediaRewind, Key.MediaSkipBackward,
                -> {
                    // Do not seek live broadcasts
                }

                Key.MediaNext -> {
                    onZap.invoke(ZapDirection.DOWN_THE_LIST)
                }

                Key.MediaPrevious -> {
                    onZap.invoke(ZapDirection.UP_THE_LIST)
                }

                Key.Captions -> {
                    onPlaybackDialogTypeClick.invoke(PlaybackDialogType.CAPTIONS)
                }

                Key.MediaAudioTrack -> {
                    onPlaybackDialogTypeClick.invoke(PlaybackDialogType.AUDIO)
                }

                Key.MediaStop -> {
                    onStop.invoke()
                }

                else -> {
                    result = false
                }
            }
        } else if (isBackKey(it) && controllerViewState.controlsVisible) {
            controllerViewState.hideControls()
        } else {
            controllerViewState.pulseControls()
            result = false
        }
        return result
    }

    private fun handleLiveTvZapKey(
        event: KeyEvent,
        direction: ZapDirection,
        hideControlsFirst: Boolean,
    ): Boolean =
        when (event.type) {
            KeyEventType.KeyDown -> {
                val repeatCount = event.nativeKeyEvent.repeatCount
                if (repeatCount == 0 || repeatCount % ZAP_HOLD_REPEAT_INTERVAL == 0) {
                    onInteraction.invoke()
                    if (hideControlsFirst && controllerViewState.controlsVisible) {
                        controllerViewState.hideControls()
                    }
                    onZap.invoke(direction)
                }
                true
            }

            KeyEventType.KeyUp -> {
                // Already handled on KeyDown; consume KeyUp so it doesn't double-zap or pulse controls
                true
            }

            else -> {
                false
            }
        }

    private fun handleHoldSkip(event: KeyEvent): Boolean {
        if (
            controllerViewState.controlsVisible ||
            !skipWithLeftRight ||
            (!isSkipBack(event) && !isSkipForward(event))
        ) {
            return false
        }

        val isBack = isSkipBack(event)
        return when (event.type) {
            KeyEventType.KeyDown -> {
                val repeatCount = event.nativeKeyEvent.repeatCount
                if (repeatCount > 0) {
                    if (repeatCount < HOLD_TO_SEEK_REPEAT_START_COUNT) {
                        setHandledByRepeat(isBack = isBack, handled = false)
                        return true
                    }
                    val multiplier =
                        calculateSeekAccelerationMultiplier(
                            repeatCount = repeatCount - HOLD_TO_SEEK_REPEAT_START_COUNT,
                            durationMs = normalizedDurationMs(),
                        )
                    setHandledByRepeat(isBack = isBack, handled = true)
                    seekWithMultiplier(isBack = isBack, multiplier = multiplier)
                } else {
                    setHandledByRepeat(isBack = isBack, handled = false)
                }
                true
            }

            KeyEventType.KeyUp -> {
                if (!handledByRepeat(isBack = isBack)) {
                    seekWithMultiplier(isBack = isBack, multiplier = 1)
                }
                setHandledByRepeat(isBack = isBack, handled = false)
                true
            }

            else -> {
                false
            }
        }
    }

    private fun seekWithMultiplier(
        isBack: Boolean,
        multiplier: Int,
    ) {
        if (isBack) {
            val skipDuration = seekBack * multiplier
            seekBy(-skipDuration)
        } else {
            val skipDuration = seekForward * multiplier
            seekBy(skipDuration)
        }
    }

    private fun seekBy(duration: Duration) {
        val durationMs = duration.inWholeMilliseconds
        if (dpadSeekMode == DpadSeekMode.SEEKBAR_TRICKPLAY) {
            onDpadSeek.invoke(durationMs)
        } else {
            if (duration < Duration.ZERO) {
                player.seekBack(-duration)
            } else {
                player.seekForward(duration)
            }
            updateSkipIndicator(durationMs)
        }
    }

    private fun setHandledByRepeat(
        isBack: Boolean,
        handled: Boolean,
    ) {
        if (isBack) {
            leftHandledByRepeat = handled
        } else {
            rightHandledByRepeat = handled
        }
    }

    private fun handledByRepeat(isBack: Boolean): Boolean =
        if (isBack) {
            leftHandledByRepeat
        } else {
            rightHandledByRepeat
        }

    private fun normalizedDurationMs(): Long = getDurationMs().coerceAtLeast(0L)

    companion object {
        private const val ZAP_HOLD_REPEAT_INTERVAL = 5
    }
}
