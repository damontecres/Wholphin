package com.github.damontecres.wholphin.ui.playback

import com.github.damontecres.wholphin.data.model.BaseItem

/**
 * Direction of a Live TV channel zap, used both for stepping through the channel list
 * and for driving the rolling direction of the channel banner animation.
 */
enum class ZapDirection {
    /** Move up the channel list toward channel 1 (index - 1). */
    UP_THE_LIST,

    /** Move down the channel list away from channel 1 (index + 1). */
    DOWN_THE_LIST,
}

/**
 * Pure, Android-free helper for stepping through an ordered list of Live TV channels.
 */
data class LiveTvChannelList(
    val channels: List<BaseItem>,
    val currentIndex: Int,
) {
    val hasChannels: Boolean get() = channels.size > 1

    /**
     * Returns the next channel index from [from] in [direction], wrapping around at both ends.
     * Returns [from] unchanged when the list has fewer than 2 channels, or `0` if [from] is out of bounds
     * for a non-empty list.
     */
    fun step(
        from: Int,
        direction: ZapDirection,
    ): Int {
        val delta =
            when (direction) {
                ZapDirection.UP_THE_LIST -> -1
                ZapDirection.DOWN_THE_LIST -> 1
            }
        return stepBy(from, delta)
    }

    /**
     * Returns the channel index offset by [delta] from [from], wrapping around at both ends.
     */
    fun stepBy(
        from: Int,
        delta: Int,
    ): Int {
        val size = channels.size
        if (size == 0) return -1
        if (size == 1) return 0
        val base = if (from in channels.indices) from else 0
        return ((base + delta) % size + size) % size
    }
}
