package com.github.damontecres.wholphin.test

import android.graphics.Bitmap
import androidx.media3.common.text.Cue
import com.github.damontecres.wholphin.util.scaleImageCues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class TestImageSubtitleScale {
    private val planeWidth = 1920f
    private val planeHeight = 1080f

    // Mirrors the cue androidx.media3 PgsParser builds from a composition segment
    private fun pgsCue(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ): Cue =
        Cue
            .Builder()
            .setBitmap(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))
            .setPosition(x / planeWidth)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(y / planeHeight, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(width / planeWidth)
            .setBitmapHeight(height / planeHeight)
            .build()

    private fun centerX(cue: Cue) = cue.position + cue.size / 2

    private fun bottom(cue: Cue) = cue.line + cue.bitmapHeight

    @Test
    fun `scaling down keeps bottom centre and shrinks both dimensions`() {
        val original = pgsCue(x = 560, y = 950, width = 800, height = 80)

        val scaled = scaleImageCues(listOf(original), 0.5f).single()

        assertEquals(original.size * 0.5f, scaled.size, 1e-6f)
        assertEquals(original.bitmapHeight * 0.5f, scaled.bitmapHeight, 1e-6f)
        assertEquals(centerX(original), centerX(scaled), 1e-6f)
        assertEquals(bottom(original), bottom(scaled), 1e-6f)
    }

    @Test
    fun `cue without geometry is left untouched`() {
        val unsized =
            Cue
                .Builder()
                .setBitmap(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888))
                .build()

        val result = scaleImageCues(listOf(unsized), 0.5f)

        assertSame(unsized, result.single())
    }
}
