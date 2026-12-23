package com.github.damontecres.wholphin.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import coil3.compose.AsyncImagePainter
import coil3.compose.CrossfadePainter
import org.junit.Assert.assertSame
import org.junit.Test

class ScreensaverImageTest {
    @Test
    fun `backdrop loading keeps the last image without retaining its unfinished crossfade`() {
        val previous = ColorPainter(Color.Black)
        val current = ColorPainter(Color.White)
        val loading = AsyncImagePainter.State.Loading(CrossfadePainter(previous, current))

        assertSame(current, screensaverImageTransform(loading).painter)
    }
}
