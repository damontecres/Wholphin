package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.SeriesTrackChoiceDao
import com.github.damontecres.wholphin.preferences.MaxResolution
import io.mockk.mockk
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaSourceType
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.MediaStreamType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The server orders the sources by its own preference and the first one is what it
 * auto-plays; picking the highest resolution instead ignored that order. A 4K source
 * next to the 1080p one also cannot play as-is: it is reported with
 * `SupportsDirectPlay = false` and `VideoResolutionNotSupported` in
 * `TranscodeReasons`, and with video transcoding disabled the server hands out a
 * copy instead of a downscale.
 */
class ChooseSourceTest {
    private val service =
        StreamChoiceService(
            mockk(relaxed = true),
            mockk<SeriesTrackChoiceDao>(),
        )

    @Test
    fun `the server's first source is chosen`() {
        assertEquals(1920, chooseSource(listOf(source(1920, 1080), source(3840, 2160))))
    }

    @Test
    fun `the server's order is kept when it prefers the higher resolution`() {
        assertEquals(3840, chooseSource(listOf(source(3840, 2160), source(1920, 1080))))
    }

    @Test
    fun `a source above the maximum resolution is skipped`() {
        val width =
            chooseSource(
                listOf(source(3840, 2160), source(1920, 1080)),
                MaxResolution.FULL_HD,
            )
        assertEquals(1920, width)
    }

    @Test
    fun `the server's first source is kept when every source is above the cap`() {
        val width =
            chooseSource(
                listOf(source(3840, 2160), source(2560, 1440)),
                MaxResolution.FULL_HD,
            )
        assertEquals(3840, width)
    }

    @Test
    fun `an empty source list has no choice`() {
        assertNull(chooseSource(emptyList()))
    }

    private fun chooseSource(
        sources: List<MediaSourceInfo>,
        maxResolution: MaxResolution = MaxResolution.NO_LIMIT,
    ): Int? =
        service
            .chooseSource(sources, maxResolution)
            ?.mediaStreams
            ?.firstOrNull { it.type == MediaStreamType.VIDEO }
            ?.width

    private fun source(
        width: Int,
        height: Int,
    ): MediaSourceInfo =
        MediaSourceInfo(
            mediaStreams = listOf(video(width, height)),
            protocol = MediaProtocol.HTTP,
            type = MediaSourceType.DEFAULT,
            isRemote = false,
            readAtNativeFramerate = false,
            ignoreDts = false,
            ignoreIndex = false,
            genPtsInput = false,
            supportsTranscoding = true,
            supportsDirectStream = true,
            supportsDirectPlay = false,
            isInfiniteStream = false,
            requiresOpening = false,
            requiresClosing = false,
            requiresLooping = false,
            supportsProbing = false,
            transcodingSubProtocol = MediaStreamProtocol.HLS,
            hasSegments = false,
        )

    private fun video(
        width: Int,
        height: Int,
    ): MediaStream =
        MediaStream(
            type = MediaStreamType.VIDEO,
            codec = "hevc",
            isInterlaced = false,
            index = 0,
            isExternal = false,
            isTextSubtitleStream = false,
            supportsExternalStream = false,
            isDefault = true,
            isForced = false,
            isHearingImpaired = false,
            isOriginal = true,
            width = width,
            height = height,
        )
}
