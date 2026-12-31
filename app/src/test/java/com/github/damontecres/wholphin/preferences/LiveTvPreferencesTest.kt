package com.github.damontecres.wholphin.preferences

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveTvPreferencesTest {
    @Test
    fun `default dpadZapMode is UP_DOWN`() {
        val serializer = AppPreferencesSerializer()
        assertEquals(
            LiveTvDpadZapMode.LIVE_TV_ZAP_UP_DOWN,
            serializer.defaultValue.interfacePreferences.liveTvPreferences.dpadZapMode,
        )
        assertEquals(
            LiveTvDpadZapMode.LIVE_TV_ZAP_UP_DOWN,
            AppPreference.LiveTvDpadZap.defaultValue,
        )
    }

    @Test
    fun `legacy proto bytes without field 5 parse with UP_DOWN default`() {
        val legacyBytes =
            LiveTvPreferences
                .newBuilder()
                .setShowHeader(true)
                .setFavoriteChannelsAtBeginning(false)
                .setSortByRecentlyWatched(true)
                .setColorCodePrograms(false)
                .build()
                .toByteArray()

        val parsed = LiveTvPreferences.parseFrom(legacyBytes)
        assertEquals(LiveTvDpadZapMode.LIVE_TV_ZAP_UP_DOWN, parsed.dpadZapMode)
        assertEquals(false, parsed.favoriteChannelsAtBeginning)
        assertEquals(true, parsed.sortByRecentlyWatched)
    }

    @Test
    fun `zap delay falls back to default and is clamped`() {
        fun delay(ms: Int) = LiveTvPreferences.newBuilder().setZapDelayMs(ms).build().effectiveZapDelayMs()
        assertEquals(1000L, delay(0))
        assertEquals(1000L, delay(-5))
        assertEquals(500L, delay(100))
        assertEquals(1500L, delay(1500))
        assertEquals(2000L, delay(60_000))
        assertEquals(1000, AppPreference.LiveTvZapDelay.defaultValue)
    }

    @Test
    fun `proto field numbers are pinned to preserve backward compatibility`() {
        assertEquals(1, LiveTvPreferences.SHOW_HEADER_FIELD_NUMBER)
        assertEquals(2, LiveTvPreferences.FAVORITE_CHANNELS_AT_BEGINNING_FIELD_NUMBER)
        assertEquals(3, LiveTvPreferences.SORT_BY_RECENTLY_WATCHED_FIELD_NUMBER)
        assertEquals(4, LiveTvPreferences.COLOR_CODE_PROGRAMS_FIELD_NUMBER)
        assertEquals(5, LiveTvPreferences.DPAD_ZAP_MODE_FIELD_NUMBER)
        assertEquals(6, LiveTvPreferences.ZAP_DELAY_MS_FIELD_NUMBER)
    }
}
