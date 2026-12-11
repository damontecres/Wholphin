package com.github.damontecres.wholphin.services.syncplay

import com.github.damontecres.wholphin.data.model.BaseItem

/**
 * Bridge between the [SyncPlayManager] and the local media player.
 *
 * Implementations are called from a background thread, so all player access must be dispatched to
 * the main thread (see [com.github.damontecres.wholphin.ui.onMain]).
 */
interface SyncPlayPlayerController {
    /**
     * Whether the player currently has media loaded
     */
    suspend fun isPlaybackActive(): Boolean

    /**
     * Whether the player is currently playing (not paused)
     */
    suspend fun isPlaying(): Boolean

    /**
     * Current playback position in milliseconds
     */
    suspend fun currentPositionMillis(): Long

    /**
     * Position in milliseconds of the last rendered frame. Unlike [currentPositionMillis],
     * it does not jump to the target while a seek is still pending
     */
    suspend fun contentPositionMillis(): Long

    suspend fun unpause()

    suspend fun pause()

    suspend fun seek(positionMillis: Long)

    /**
     * Stops playback entirely (the playback page is left)
     */
    suspend fun stop()

    /**
     * Replaces the local playlist with the sync queue items
     *
     * @param items the queue items in order
     * @param playingIndex the index of the group's currently playing item
     */
    suspend fun updateSyncPlayQueue(
        items: List<BaseItem>,
        playingIndex: Int,
    )

    /**
     * Starts playing the item at [index] in the current local playlist at [positionMillis]
     */
    suspend fun playPlaylistItemAt(
        index: Int,
        positionMillis: Long,
    )

    /**
     * Called when playback starts (isPlaying became true)
     */
    fun onPlaybackStarted()

    /**
     * Called when the player starts buffering
     */
    fun onPlaybackStateBuffering()

    /**
     * Called when the player is ready to play
     */
    fun onPlaybackStateReady()
}
