@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import timber.log.Timber
import kotlin.math.abs
import kotlin.math.roundToLong

class SoftPulldownExtractorsFactory(
    delegate: ExtractorsFactory,
) : ForwardingExtractorsFactory(delegate) {
    override fun createExtractors(): Array<Extractor> = wrap(super.createExtractors())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> = wrap(super.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> = Array(extractors.size) { SoftPulldownExtractor(extractors[it]) }
}

private class SoftPulldownExtractor(
    delegate: Extractor,
) : ForwardingExtractor(delegate) {
    private val videoTracks = mutableListOf<SoftPulldownTrack>()

    override fun init(output: ExtractorOutput) {
        super.init(
            object : ForwardingExtractorOutput(output) {
                override fun track(
                    id: Int,
                    type: Int,
                ): TrackOutput {
                    val output = super.track(id, type)
                    return if (type == C.TRACK_TYPE_VIDEO) {
                        SoftPulldownTrack(output).also(videoTracks::add)
                    } else {
                        output
                    }
                }
            },
        )
    }

    override fun seek(
        position: Long,
        timeUs: Long,
    ) {
        videoTracks.forEach { it.reset() }
        super.seek(position, timeUs)
    }
}

private class SoftPulldownTrack(
    delegate: TrackOutput,
) : ForwardingTrackOutput(delegate) {
    private val header = ByteArray(4096)
    private val cadence = sortedMapOf<Long, Boolean>()
    private var captured = 0
    private var sourceFormat: Format? = null
    private var anchorUs: Long? = null
    private val recentSlots = LinkedHashSet<Long>()

    override fun format(format: Format) {
        reset()
        sourceFormat = format.takeIf { it.sampleMimeType == MimeTypes.VIDEO_MPEG2 && it.height in 1..480 }
        super.format(format)
    }

    fun reset() {
        captured = 0
        clearCadence()
    }

    private fun clearCadence() {
        cadence.clear()
        releaseFilmClock()
    }

    private fun releaseFilmClock() {
        recentSlots.clear()
        if (anchorUs != null) {
            anchorUs = null
            sourceFormat?.let { super.format(it) }
        }
    }

    private fun capture(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val count = minOf(length, header.size - captured)
        bytes.copyInto(header, captured, offset, offset + count)
        captured += count
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
    ): Int = sampleData(input, length, allowEndOfInput, TrackOutput.SAMPLE_DATA_PART_MAIN)

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        if (sourceFormat == null || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            return super.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        val reader =
            DataReader { bytes, offset, count ->
                input.read(bytes, offset, count).also { read ->
                    if (read > 0) capture(bytes, offset, read)
                }
            }
        return super.sampleData(reader, length, allowEndOfInput, sampleDataPart)
    }

    override fun sampleData(
        data: ParsableByteArray,
        length: Int,
    ) = sampleData(data, length, TrackOutput.SAMPLE_DATA_PART_MAIN)

    override fun sampleData(
        data: ParsableByteArray,
        length: Int,
        sampleDataPart: Int,
    ) {
        if (sourceFormat != null && sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
            capture(data.data, data.position, length)
        }
        super.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        val repeat = if (offset == 0 && cryptoData == null) repeatFirstField() else null
        captured = 0
        val adjustedUs =
            if (repeat == null || sourceFormat == null || timeUs < 0) {
                clearCadence()
                timeUs
            } else {
                retime(timeUs, repeat)
            }
        super.sampleMetadata(adjustedUs, flags, size, offset, cryptoData)
    }

    private fun repeatFirstField(): Boolean? {
        for (i in 0 until captured - 8) {
            if (header[i].toInt() != 0 || header[i + 1].toInt() != 0 || header[i + 2].toInt() != 1) continue
            if ((header[i + 3].toInt() and 255) != 0xb5 || (header[i + 4].toInt() and 240) != 0x80) continue
            if ((header[i + 6].toInt() and 3) != 3 || (header[i + 8].toInt() and 128) == 0) return null
            return (header[i + 7].toInt() and 2) != 0
        }
        return null
    }

    private fun retime(
        timeUs: Long,
        repeat: Boolean,
    ): Long {
        val periodUs = 1_001_000_000.0 / 24_000
        cadence[timeUs] = repeat
        if (cadence.size < 28) return timeUs
        // Decode order can lead display order by several pictures. Exclude the newest
        // timestamps when confirming the pattern so B-pictures can fill those gaps.
        val confirmed = cadence.entries.take(24)
        cadence.remove(cadence.firstKey())
        val startUs = confirmed.first().key
        val offsets =
            confirmed.mapIndexed { index, picture ->
                picture.key - startUs - index * periodUs
            }
        val earliest = offsets.min()
        val latest = offsets.max()
        val pairs = confirmed.zipWithNext()
        val continuous =
            pairs.all { (a, b) -> b.key - a.key in 25_000L..59_000L } &&
                latest - earliest <= 24_000
        val alternating = pairs.count { (a, b) -> a.value != b.value }
        val previousAnchor = anchorUs
        // Require clean repeat-field evidence to start. Keep a locked clock through
        // one isolated flag error only while picture timing still fits the film grid.
        val requiredAlternation = if (previousAnchor == null) pairs.size else pairs.size - 2
        if (!continuous || alternating < requiredAlternation) {
            if (previousAnchor != null) {
                Timber.d("ExoPlayer soft pulldown lost cadence; resuming source timestamps")
                releaseFilmClock()
            }
            return timeUs
        }

        val anchor = previousAnchor ?: (startUs + ((earliest + latest) / 2).roundToLong())

        fun slot(timestamp: Long): Long = ((timestamp - anchor) / periodUs).roundToLong()
        val firstSlot = slot(startUs)
        val ordered =
            confirmed.withIndex().all { (index, picture) ->
                slot(picture.key) == firstSlot + index
            }
        val currentSlot = slot(timeUs)
        val adjustedUs = anchor + (currentSlot * periodUs).roundToLong()
        if (!ordered || abs(adjustedUs - timeUs) > 14_000 || currentSlot in recentSlots) {
            if (previousAnchor != null) {
                Timber.d("ExoPlayer soft pulldown lost film timing; resuming source timestamps")
                releaseFilmClock()
            }
            return timeUs
        }

        if (previousAnchor == null) {
            anchorUs = anchor
            sourceFormat?.let { format ->
                super.format(format.buildUpon().setFrameRate(24_000f / 1001).build())
            }
            Timber.i("ExoPlayer soft pulldown confirmed at 23.976 fps")
        }
        recentSlots.add(currentSlot)
        if (recentSlots.size > 32) recentSlots.remove(recentSlots.first())
        return adjustedUs
    }
}
