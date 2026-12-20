package com.github.damontecres.wholphin.util.profile

import com.github.damontecres.wholphin.preferences.AssPlaybackMode
import com.github.damontecres.wholphin.preferences.PlaybackOverrides
import io.mockk.every
import io.mockk.mockk
import org.jellyfin.sdk.model.api.CodecType
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.ProfileConditionValue
import org.junit.Assert
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies that forceEnabledHdr/forceDisabledHdr correctly override the device's own
 * codec-capability detection when building the unsupported video range type list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class TestDeviceProfileUtils {
    private fun unsupportedRangeTypes(
        profile: DeviceProfile,
        codec: String,
    ): Set<String> =
        profile.codecProfiles
            .filter { it.type == CodecType.VIDEO && it.codec == codec }
            .firstNotNullOf { codecProfile ->
                codecProfile.applyConditions.firstOrNull { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE }?.value
            }.split("|")
            .toSet()

    private fun videoLevelForCodec(
        profile: DeviceProfile,
        codec: String,
        videoProfileContains: String,
    ): String? =
        profile.codecProfiles
            .filter { it.type == CodecType.VIDEO && it.codec == codec }
            .firstOrNull { codecProfile ->
                codecProfile.applyConditions.any {
                    it.property == ProfileConditionValue.VIDEO_PROFILE &&
                        it.value?.contains(videoProfileContains) == true
                }
            }?.conditions
            ?.firstOrNull { it.property == ProfileConditionValue.VIDEO_LEVEL }
            ?.value

    private fun buildProfile(
        mediaTest: MediaCodecCapabilitiesTest,
        jellyfinTenEleven: Boolean = false,
        decodeAv1: Boolean = false,
        avcLevel: Int = 0,
        forceEnabledHdr: Set<String> = emptySet(),
        forceDisabledHdr: Set<String> = emptySet(),
        directPlayInvalidDolbyVision: Boolean = false,
    ): DeviceProfile =
        createDeviceProfile(
            mediaTest = mediaTest,
            maxBitrate = 100_000_000,
            overrides =
                PlaybackOverrides
                    .newBuilder()
                    .apply {
                        ac3Supported = true
                        downmixStereo = false
                        assPlaybackMode = AssPlaybackMode.ASS_LIBASS
                        directPlayPgs = true
                        this.decodeAv1 = decodeAv1
                        maxResolution = 0
                        this.avcLevel = avcLevel
                    }.build(),
            jellyfinTenEleven = jellyfinTenEleven,
            preferAc3ForSurround = false,
            forceEnabledHdr = forceEnabledHdr,
            forceDisabledHdr = forceDisabledHdr,
            directPlayInvalidDolbyVision = directPlayInvalidDolbyVision,
        )

    @Test
    fun `Test DOVIInvalid direct play option with HEVC Dolby Vision decoder`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsHevcDolbyVision() } returns true

        val off = buildProfile(mediaTest, jellyfinTenEleven = true)
        Assert.assertTrue(unsupportedRangeTypes(off, Codec.Video.HEVC).contains(WholphinVideoRangeType.DOVI_INVALID.serialName))

        val on = buildProfile(mediaTest, jellyfinTenEleven = true, directPlayInvalidDolbyVision = true)
        Assert.assertFalse(unsupportedRangeTypes(on, Codec.Video.HEVC).contains(WholphinVideoRangeType.DOVI_INVALID.serialName))
    }

    @Test
    fun `Test DOVIInvalid direct play option ignored without HEVC Dolby Vision decoder`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsHevcDolbyVision() } returns false

        val profile = buildProfile(mediaTest, jellyfinTenEleven = true, directPlayInvalidDolbyVision = true)
        Assert.assertTrue(unsupportedRangeTypes(profile, Codec.Video.HEVC).contains(WholphinVideoRangeType.DOVI_INVALID.serialName))
    }

    @Test
    fun `Test HEVC Profile 7 unsupported when device does not support it`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsHevcDolbyVisionEL() } returns false
        every { mediaTest.supportsHevcDolbyVision() } returns true
        every { mediaTest.supportsHevcHDR10Plus() } returns true

        val profile = buildProfile(mediaTest, jellyfinTenEleven = true)
        Assert.assertTrue(unsupportedRangeTypes(profile, Codec.Video.HEVC).contains(WholphinVideoRangeType.DOVI_WITH_EL.serialName))
    }

    @Test
    fun `Test force enable overrides HEVC Profile 7 device support check`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsHevcDolbyVisionEL() } returns false
        every { mediaTest.supportsHevcDolbyVision() } returns true
        every { mediaTest.supportsHevcHDR10Plus() } returns true

        val profile =
            buildProfile(
                mediaTest,
                jellyfinTenEleven = true,
                forceEnabledHdr =
                    setOf(
                        WholphinVideoRangeType.DOVI_WITH_EL.serialName,
                        WholphinVideoRangeType.DOVI_WITH_EL_HDR10_PLUS.serialName,
                    ),
            )
        Assert.assertFalse(unsupportedRangeTypes(profile, Codec.Video.HEVC).contains(WholphinVideoRangeType.DOVI_WITH_EL.serialName))
    }

    @Test
    fun `Test force disable overrides HEVC Profile 7 device support check`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsHevcDolbyVisionEL() } returns true
        every { mediaTest.supportsHevcDolbyVision() } returns true
        every { mediaTest.supportsHevcHDR10Plus() } returns true

        val profile =
            buildProfile(
                mediaTest,
                jellyfinTenEleven = true,
                forceDisabledHdr =
                    setOf(
                        WholphinVideoRangeType.DOVI_WITH_EL.serialName,
                        WholphinVideoRangeType.DOVI_WITH_EL_HDR10_PLUS.serialName,
                    ),
            )
        Assert.assertTrue(unsupportedRangeTypes(profile, Codec.Video.HEVC).contains(WholphinVideoRangeType.DOVI_WITH_EL.serialName))
    }

    @Test
    fun `Test AV1 Profile 5 unsupported when device does not support it`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsAV1DolbyVision() } returns false

        val profile = buildProfile(mediaTest, decodeAv1 = false)
        Assert.assertTrue(unsupportedRangeTypes(profile, Codec.Video.AV1).contains(WholphinVideoRangeType.DOVI.serialName))
    }

    @Test
    fun `Test force enable overrides AV1 Profile 5 device support check`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsAV1DolbyVision() } returns false

        val profile =
            buildProfile(
                mediaTest,
                decodeAv1 = false,
                forceEnabledHdr = setOf(WholphinVideoRangeType.DOVI.serialName),
            )
        Assert.assertFalse(unsupportedRangeTypes(profile, Codec.Video.AV1).contains(WholphinVideoRangeType.DOVI.serialName))
    }

    @Test
    fun `Test force disable overrides AV1 Profile 5 device support check`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsAV1DolbyVision() } returns true

        val profile =
            buildProfile(
                mediaTest,
                decodeAv1 = false,
                forceDisabledHdr = setOf(WholphinVideoRangeType.DOVI.serialName),
            )
        Assert.assertTrue(unsupportedRangeTypes(profile, Codec.Video.AV1).contains(WholphinVideoRangeType.DOVI.serialName))
    }

    @Test
    fun `Test H264 level uses detected level in Auto mode and allows explicit override to 52`() {
        val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true)
        every { mediaTest.supportsAVC() } returns true
        every { mediaTest.getAVCMainLevel() } returns AvcLevel.LEVEL_5_1.level

        val autoProfile = buildProfile(mediaTest, avcLevel = 0)
        Assert.assertEquals("51", videoLevelForCodec(autoProfile, Codec.Video.H264, "main"))

        val overrideProfile = buildProfile(mediaTest, avcLevel = AvcLevel.LEVEL_5_2.level)
        Assert.assertEquals("52", videoLevelForCodec(overrideProfile, Codec.Video.H264, "main"))
    }
}
