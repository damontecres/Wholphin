package com.github.damontecres.wholphin.ui.playback

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.test.item
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTvChannelNavigatorTest {
    private fun channels(count: Int): List<BaseItem> =
        (1..count).map { idx ->
            BaseItem(item(BaseItemKind.TV_CHANNEL, name = "Channel $idx"), false)
        }

    @Test
    fun `step up and down move toward and away from channel 1`() {
        val nav = LiveTvChannelList(channels(4), currentIndex = 1)
        assertEquals(0, nav.step(1, ZapDirection.UP_THE_LIST))
        assertEquals(2, nav.step(1, ZapDirection.DOWN_THE_LIST))
    }

    @Test
    fun `step wraps around at both ends`() {
        val nav = LiveTvChannelList(channels(4), currentIndex = 0)
        assertEquals(3, nav.step(0, ZapDirection.UP_THE_LIST))
        assertEquals(0, nav.step(3, ZapDirection.DOWN_THE_LIST))
    }

    @Test
    fun `step with empty or single channel list is safe no-op`() {
        val empty = LiveTvChannelList(emptyList(), currentIndex = -1)
        assertFalse(empty.hasChannels)
        assertEquals(-1, empty.step(-1, ZapDirection.UP_THE_LIST))
        assertEquals(-1, empty.step(0, ZapDirection.DOWN_THE_LIST))

        val single = LiveTvChannelList(channels(1), currentIndex = 0)
        assertFalse(single.hasChannels)
        assertEquals(0, single.step(0, ZapDirection.UP_THE_LIST))
        assertEquals(0, single.step(0, ZapDirection.DOWN_THE_LIST))
    }

    @Test
    fun `step with out of bounds index starts from 0`() {
        val nav = LiveTvChannelList(channels(3), currentIndex = -1)
        assertTrue(nav.hasChannels)
        assertEquals(2, nav.step(-1, ZapDirection.UP_THE_LIST))
        assertEquals(1, nav.step(99, ZapDirection.DOWN_THE_LIST))
    }

    @Test
    fun `isLiveTvChannel matches both TV_CHANNEL and LIVE_TV_CHANNEL only`() {
        assertTrue(BaseItemKind.TV_CHANNEL.isLiveTvChannel)
        assertTrue(BaseItemKind.LIVE_TV_CHANNEL.isLiveTvChannel)
        assertFalse(BaseItemKind.MOVIE.isLiveTvChannel)
        assertFalse(BaseItemKind.EPISODE.isLiveTvChannel)
        assertFalse(BaseItemKind.PROGRAM.isLiveTvChannel)
    }
}
