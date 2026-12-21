package com.github.damontecres.wholphin.util

import androidx.media3.common.text.Cue

/**
 * Each bitmap cue keeps its bottom-centre fixed, so lines stay where the track placed them.
 */
fun scaleImageCues(
    cues: List<Cue>,
    factor: Float,
): List<Cue> {
    if (factor == 1f) return cues
    return cues.map { cue -> if (isScalable(cue)) scale(cue, factor) else cue }
}

// Media3's bitmap parsers all emit top-left anchored fractional cues; anything else would need
// its own anchor maths, so it is left at its original size.
private fun isScalable(cue: Cue): Boolean =
    cue.bitmap != null &&
        cue.size != Cue.DIMEN_UNSET &&
        cue.bitmapHeight != Cue.DIMEN_UNSET &&
        cue.position != Cue.DIMEN_UNSET &&
        cue.line != Cue.DIMEN_UNSET &&
        cue.lineType == Cue.LINE_TYPE_FRACTION &&
        cue.positionAnchor == Cue.ANCHOR_TYPE_START &&
        cue.lineAnchor == Cue.ANCHOR_TYPE_START

private fun scale(
    cue: Cue,
    factor: Float,
): Cue {
    val width = cue.size * factor
    val height = cue.bitmapHeight * factor
    val centerX = cue.position + cue.size / 2
    val bottom = cue.line + cue.bitmapHeight
    return cue
        .buildUpon()
        .setSize(width)
        .setBitmapHeight(height)
        .setPosition(centerX - width / 2)
        .setLine(bottom - height, Cue.LINE_TYPE_FRACTION)
        .build()
}
