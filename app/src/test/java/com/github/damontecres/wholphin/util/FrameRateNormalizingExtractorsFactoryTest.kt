package com.github.damontecres.wholphin.util

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameRateNormalizingExtractorsFactoryTest {
    @Test
    fun infers23976FpsFrom1msQuantizedMkvBFrameTimestamps() {
        // Real 1ms-quantized MKV timestamps for 24000/1001 fps in decoding (B-frame) order
        val ptsUs = listOf(
            0L,
            167_000L,
            83_000L,
            42_000L,
            125_000L,
            209_000L,
            375_000L,
            292_000L,
            250_000L,
            334_000L,
            459_000L,
            417_000L,
        )
        val fps = FrameRateNormalizingExtractorsFactory.inferFrameRateFromPts(ptsUs)
        assertEquals(24000f / 1001f, fps, 0.0001f)
    }

    @Test
    fun infersExact24FpsFrom1msQuantizedMkvBFrameTimestamps() {
        // Real 1ms-quantized MKV timestamps for exact 24.000 fps in decoding order
        val ptsUs = listOf(
            0L,
            167_000L,
            83_000L,
            42_000L,
            125_000L,
            208_000L,
            375_000L,
            292_000L,
            250_000L,
            333_000L,
            458_000L,
            417_000L,
        )
        val fps = FrameRateNormalizingExtractorsFactory.inferFrameRateFromPts(ptsUs)
        assertEquals(24f, fps, 0.0001f)
    }

    @Test
    fun snapsSlightlyDriftedRatesAndPreservesNonStandardRates() {
        assertEquals(24000f / 1001f, FrameRateNormalizingExtractorsFactory.snapFrameRate(23.96f), 0.0001f)
        assertEquals(24f, FrameRateNormalizingExtractorsFactory.snapFrameRate(24.01f), 0.0001f)
        assertEquals(25f, FrameRateNormalizingExtractorsFactory.snapFrameRate(25.0f), 0.0001f)
        assertEquals(30000f / 1001f, FrameRateNormalizingExtractorsFactory.snapFrameRate(29.97f), 0.0001f)
        assertEquals(60000f / 1001f, FrameRateNormalizingExtractorsFactory.snapFrameRate(59.94f), 0.0001f)
        assertEquals(17.5f, FrameRateNormalizingExtractorsFactory.snapFrameRate(17.5f), 0.0001f)
    }
}
