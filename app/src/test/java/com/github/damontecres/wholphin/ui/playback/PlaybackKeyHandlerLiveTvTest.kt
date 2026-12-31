package com.github.damontecres.wholphin.ui.playback

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.ui.input.key.KeyEvent
import androidx.media3.common.Player
import com.github.damontecres.wholphin.preferences.DpadSeekMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class PlaybackKeyHandlerLiveTvTest {
    private fun keyDown(
        keyCode: Int,
        repeatCount: Int = 0,
    ) = KeyEvent(AndroidKeyEvent(0L, 0L, AndroidKeyEvent.ACTION_DOWN, keyCode, repeatCount))

    private fun keyUp(keyCode: Int) = KeyEvent(AndroidKeyEvent(AndroidKeyEvent.ACTION_UP, keyCode))

    private class Harness(
        var isLiveTv: Boolean = true,
        var liveTvZapEnabled: Boolean = true,
        var carouselVisible: Boolean = false,
        var controlsVisible: Boolean = false,
        var oneClickPause: Boolean = true,
    ) {
        val player = mockk<Player>(relaxed = true)
        val controllerViewState =
            ControllerViewState(5000L, true).apply {
                if (this@Harness.controlsVisible) showControls()
            }
        val zaps = mutableListOf<ZapDirection>()
        var carouselOpens = 0
        var nextCalls = 0
        var prevCalls = 0
        var dpadSeekCalls = 0
        var interactions = 0

        init {
            every { player.isPlaying } returns true
            every { player.playWhenReady } returns true
            every { player.playbackState } returns Player.STATE_READY
            every { player.duration } returns 600_000L
            every { player.isCommandAvailable(any()) } returns true
        }

        val handler =
            PlaybackKeyHandler(
                player = player,
                controlsEnabled = true,
                skipWithLeftRight = true,
                seekBack = 10.seconds,
                seekForward = 30.seconds,
                getDurationMs = { 600_000L },
                controllerViewState = controllerViewState,
                updateSkipIndicator = {},
                clearSkipIndicator = {},
                skipBackOnResume = null,
                oneClickPause = oneClickPause,
                onInteraction = { interactions++ },
                onStop = {},
                onPlaybackDialogTypeClick = {},
                onDpadSeek = { dpadSeekCalls++ },
                dpadSeekMode = DpadSeekMode.SEEKBAR_MINIMAL,
                onSeekToNext = { nextCalls++ },
                onPSeekToPrevious = { prevCalls++ },
                isLiveTv = { isLiveTv },
                liveTvZapEnabled = { liveTvZapEnabled },
                isChannelCarouselVisible = { carouselVisible },
                onZap = { zaps.add(it) },
                onOpenChannelCarousel = { carouselOpens++ },
            )
    }

    @Test
    fun `DPAD_UP goes up the list and DPAD_DOWN goes down on KeyDown without double zap on KeyUp`() {
        val h = Harness()
        assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_UP)))
        assertEquals(listOf(ZapDirection.UP_THE_LIST), h.zaps)
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_UP)))
        assertEquals(listOf(ZapDirection.UP_THE_LIST), h.zaps)

        assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_DOWN)))
        assertEquals(listOf(ZapDirection.UP_THE_LIST, ZapDirection.DOWN_THE_LIST), h.zaps)
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_DOWN)))
        assertEquals(2, h.zaps.size)
        assertFalse(h.controllerViewState.controlsVisible)
    }

    @Test
    fun `held DPAD_DOWN throttles auto-repeat to every 5th repeat`() {
        val h = Harness()
        h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 0))
        (1..4).forEach { r ->
            assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_DOWN, repeatCount = r)))
        }
        assertEquals(1, h.zaps.size)

        assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 5)))
        assertEquals(2, h.zaps.size)
    }

    @Test
    fun `CHANNEL_UP is next and CHANNEL_DOWN is previous even when controls are visible`() {
        val h = Harness(controlsVisible = true)
        assertTrue(h.controllerViewState.controlsVisible)

        assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_CHANNEL_UP)))
        assertFalse(h.controllerViewState.controlsVisible)
        assertEquals(listOf(ZapDirection.DOWN_THE_LIST), h.zaps)
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_UP)))
        assertEquals(1, h.zaps.size)

        h.controllerViewState.showControls()
        assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_CHANNEL_DOWN)))
        assertFalse(h.controllerViewState.controlsVisible)
        assertEquals(listOf(ZapDirection.DOWN_THE_LIST, ZapDirection.UP_THE_LIST), h.zaps)
    }

    @Test
    fun `Left and Right open carousel and never seek on Live TV`() {
        val h = Harness()
        h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_LEFT, repeatCount = 0))
        h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_LEFT, repeatCount = 10))
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_LEFT)))

        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_RIGHT)))
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_BUTTON_L1)))

        assertEquals(3, h.carouselOpens)
        assertEquals(0, h.dpadSeekCalls)
        verify(exactly = 0) { h.player.seekBack() }
        verify(exactly = 0) { h.player.seekForward() }
        verify(exactly = 0) { h.player.seekTo(any<Long>()) }
    }

    @Test
    fun `KeyDown of Left Right and Enter is consumed on Live TV so Compose does not move focus away`() {
        val h = Harness()
        listOf(
            AndroidKeyEvent.KEYCODE_DPAD_LEFT,
            AndroidKeyEvent.KEYCODE_DPAD_RIGHT,
            AndroidKeyEvent.KEYCODE_DPAD_CENTER,
        ).forEach { keyCode ->
            assertTrue(
                "KeyDown for $keyCode must be consumed",
                h.handler.onKeyEvent(keyDown(keyCode)),
            )
        }
        // Acting happens on KeyUp, not KeyDown
        assertEquals(0, h.carouselOpens)
        assertFalse(h.controllerViewState.controlsVisible)
    }

    @Test
    fun `KeyDown is not consumed while the OSD is visible so the OSD buttons keep their focus navigation`() {
        val h = Harness(controlsVisible = true)
        assertFalse(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_LEFT)))
        assertFalse(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_RIGHT)))
        assertEquals(0, h.carouselOpens)
    }

    @Test
    fun `Enter shows controls and never triggers oneClickPause on Live TV`() {
        val h = Harness(oneClickPause = true)
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(h.controllerViewState.controlsVisible)
        verify(exactly = 0) { h.player.pause() }
    }

    @Test
    fun `zap disabled pref shows controls on DPAD_UP instead of zapping`() {
        val h = Harness(liveTvZapEnabled = false)
        h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_UP))
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_UP)))
        assertTrue(h.zaps.isEmpty())
        assertTrue(h.controllerViewState.controlsVisible)
    }

    @Test
    fun `when carousel is visible handler returns false so dialog owns input`() {
        val h = Harness(carouselVisible = true)
        assertFalse(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_UP)))
        assertFalse(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_LEFT)))
        assertFalse(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(h.zaps.isEmpty())
        assertEquals(0, h.carouselOpens)
    }

    @Test
    fun `MediaNext and MediaPrevious zap on Live TV and skip playlist on VOD`() {
        val h = Harness(isLiveTv = true)
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_MEDIA_NEXT)))
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS)))
        assertEquals(listOf(ZapDirection.DOWN_THE_LIST, ZapDirection.UP_THE_LIST), h.zaps)
        assertEquals(0, h.nextCalls)
        assertEquals(0, h.prevCalls)

        h.isLiveTv = false
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_MEDIA_NEXT)))
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS)))
        assertEquals(1, h.nextCalls)
        assertEquals(1, h.prevCalls)
    }

    @Test
    fun `VOD regression pack Left Right seek, Enter pauses, Channel keys do not zap`() {
        val h = Harness(isLiveTv = false, oneClickPause = true)
        assertTrue(h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_DPAD_RIGHT)))
        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_RIGHT)))
        verify(exactly = 1) { h.player.seekTo(any<Long>()) }
        assertEquals(0, h.carouselOpens)

        assertTrue(h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_DPAD_CENTER)))
        verify(exactly = 1) { h.player.pause() }

        h.handler.onKeyEvent(keyDown(AndroidKeyEvent.KEYCODE_CHANNEL_UP))
        h.handler.onKeyEvent(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_UP))
        assertTrue(h.zaps.isEmpty())
    }
}
