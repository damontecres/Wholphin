package com.github.damontecres.wholphin.util

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.roundToLong

class FrameRateNormalizingExtractorsFactoryTest {
    @Test
    fun infersAllStandardCadencesFrom1msQuantizedMkvBFrameTimestamps() {
        val cadences = listOf(
            Triple(24000.0 / 1001.0, 24000f / 1001f, 28),
            Triple(24.0, 24f, 28),
            Triple(25.0, 25f, 28),
            Triple(30000.0 / 1001.0, 30000f / 1001f, 28),
            Triple(30.0, 30f, 28),
            Triple(50.0, 50f, 36),
            Triple(60000.0 / 1001.0, 60000f / 1001f, 48),
            Triple(60.0, 60f, 48),
        )

        // Realistic 4-frame GOP decoding order (I, P, B, B)
        val decodeOrderOffsets = listOf(0, 3, 1, 2)

        for ((exactFps, expectedSnappedFps, sampleCount) in cadences) {
            val frameDurationUs = 1_000_000.0 / exactFps
            val ptsUs = ArrayList<Long>(sampleCount)
            for (gopStart in 0 until sampleCount step 4) {
                for (offset in decodeOrderOffsets) {
                    val frameIndex = gopStart + offset
                    // Matroska TimecodeScale defaults to 1ms (1000us) quantization
                    val quantizedMs = ((frameIndex * frameDurationUs) / 1000.0).roundToLong()
                    ptsUs.add(quantizedMs * 1000L)
                }
            }

            val inferred = FrameRateNormalizingExtractorsFactory.inferFrameRateFromPts(ptsUs)
            assertEquals(
                "Failed to infer cadence $expectedSnappedFps from 1ms-quantized MKV timestamps",
                expectedSnappedFps,
                inferred,
                0.0001f,
            )
        }
    }

    @Test
    fun snapsAllStandardRatesAndPreservesNonStandardRates() {
        val cases = listOf(
            23.96f to 24000f / 1001f,
            24.01f to 24f,
            24.98f to 25f,
            29.95f to 30000f / 1001f,
            30.02f to 30f,
            49.95f to 50f,
            59.92f to 60000f / 1001f,
            60.05f to 60f,
            17.5f to 17.5f,
        )

        for ((rawFps, expectedFps) in cases) {
            assertEquals(
                "Failed to snap $rawFps",
                expectedFps,
                FrameRateNormalizingExtractorsFactory.snapFrameRate(rawFps),
                0.0001f,
            )
        }
    }
}
