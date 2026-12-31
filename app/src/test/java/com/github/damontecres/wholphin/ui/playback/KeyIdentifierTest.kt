package com.github.damontecres.wholphin.ui.playback

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.ui.input.key.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class KeyIdentifierTest {
    private fun keyUp(keyCode: Int) = KeyEvent(AndroidKeyEvent(AndroidKeyEvent.ACTION_UP, keyCode))

    @Test
    fun `isChannelUp and isChannelDown identify channel keys`() {
        assertTrue(isChannelUp(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_UP)))
        assertFalse(isChannelUp(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_DOWN)))

        assertTrue(isChannelDown(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_DOWN)))
        assertFalse(isChannelDown(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_UP)))
    }

    @Test
    fun `isBackwardButton and isForwardButton preserve channel keys for CardGrid paging`() {
        assertTrue(isBackwardButton(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_UP)))
        assertTrue(isForwardButton(keyUp(AndroidKeyEvent.KEYCODE_CHANNEL_DOWN)))
    }
}
