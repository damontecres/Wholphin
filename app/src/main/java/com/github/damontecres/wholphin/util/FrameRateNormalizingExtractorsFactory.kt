package com.github.damontecres.wholphin.util

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput

/**
 * Ensures video tracks expose a normalized [Format.frameRate] before downstream track initialization.
 *
 * By design, Media3's MatroskaExtractor (and AssMatroskaExtractor) leaves [Format.frameRate] at
 * [Format.NO_VALUE] even on constant-frame-rate MKVs. Hardware decoders such as MediaTek MtkOmxVdec
 * (e.g., on Sony BRAVIA_VH2) rely on an explicit initial frame rate and otherwise fall back to an
 * inaccurate estimate (such as 23.96fps), causing micro-stuttering during 23.976fps / 24.000fps
 * playback (notably on hybrid Dolby Vision Profile 8.1/8.6 MKVs).
 */
@OptIn(UnstableApi::class)
class FrameRateNormalizingExtractorsFactory(
    private val delegate: ExtractorsFactory,
) : ExtractorsFactory {
    companion object {
        fun inferFrameRateFromPts(ptsList: List<Long>): Float =
            VideoFrameRateNormalizingTrackOutput.inferFrameRateFromPts(ptsList)

        fun snapFrameRate(rawFps: Float): Float =
            VideoFrameRateNormalizingTrackOutput.snapFrameRate(rawFps)
    }

    override fun createExtractors(): Array<Extractor> =
        delegate.createExtractors().map { FrameRateNormalizingExtractor(it) }.toTypedArray()

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> =
        delegate.createExtractors(uri, responseHeaders).map { FrameRateNormalizingExtractor(it) }.toTypedArray()

    private class FrameRateNormalizingExtractor(
        private val delegate: Extractor,
    ) : Extractor {
        override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

        override fun init(output: ExtractorOutput) {
            delegate.init(FrameRateNormalizingExtractorOutput(output))
        }

        override fun read(
            input: ExtractorInput,
            seekPosition: PositionHolder,
        ): Int = delegate.read(input, seekPosition)

        override fun seek(
            position: Long,
            timeUs: Long,
        ) {
            delegate.seek(position, timeUs)
        }

        override fun release() = delegate.release()
    }

    private class FrameRateNormalizingExtractorOutput(
        private val delegate: ExtractorOutput,
    ) : ExtractorOutput {
        private val videoTracks = ArrayList<VideoFrameRateNormalizingTrackOutput>(1)
        private var upstreamEndedTracks = false
        private var downstreamEndedTracks = false
        private var pendingSeekMap: SeekMap? = null

        override fun track(
            id: Int,
            type: Int,
        ): TrackOutput {
            val upstream = delegate.track(id, type)
            return if (type == C.TRACK_TYPE_VIDEO) {
                VideoFrameRateNormalizingTrackOutput(upstream) { onVideoTrackReady() }.also {
                    videoTracks.add(it)
                }
            } else {
                upstream
            }
        }

        override fun endTracks() {
            upstreamEndedTracks = true
            maybeFinishTracks()
        }

        override fun seekMap(seekMap: SeekMap) {
            if (downstreamEndedTracks) {
                delegate.seekMap(seekMap)
            } else {
                pendingSeekMap = seekMap
            }
        }

        private fun onVideoTrackReady() {
            maybeFinishTracks()
        }

        private fun maybeFinishTracks() {
            if (downstreamEndedTracks || !upstreamEndedTracks) return
            if (videoTracks.all { it.isReady }) {
                downstreamEndedTracks = true
                delegate.endTracks()
                pendingSeekMap?.let {
                    pendingSeekMap = null
                    delegate.seekMap(it)
                }
            }
        }
    }

    private class VideoFrameRateNormalizingTrackOutput(
        private val delegate: TrackOutput,
        private val onReady: () -> Unit,
    ) : TrackOutput {
        private var pendingFormat: Format? = null
        var isReady: Boolean = false
            private set
        private val sampleTimesUs = ArrayList<Long>(MAX_PROBE_SAMPLES)
        private val bufferedItems = ArrayList<BufferedItem>(MAX_PROBE_SAMPLES * 3)
        private var bufferedBytes = 0

        override fun format(format: Format) {
            val snapped = snapFrameRate(format.frameRate)
            if (snapped != Format.NO_VALUE.toFloat()) {
                val updated =
                    if (snapped != format.frameRate) {
                        format.buildUpon().setFrameRate(snapped).build()
                    } else {
                        format
                    }
                publishAndFlush(updated)
            } else if (!isReady) {
                pendingFormat = format
            } else {
                delegate.format(format)
            }
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int {
            if (isReady) {
                return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
            }
            val buffer = ByteArray(length)
            val bytesRead = input.read(buffer, 0, length)
            if (bytesRead > 0) {
                val copy = if (bytesRead == length) buffer else buffer.copyOf(bytesRead)
                bufferedItems.add(BufferedItem.Data(copy, sampleDataPart))
                bufferedBytes += bytesRead
            }
            return bytesRead
        }

        override fun sampleData(
            data: ParsableByteArray,
            length: Int,
            sampleDataPart: Int,
        ) {
            if (isReady) {
                delegate.sampleData(data, length, sampleDataPart)
                return
            }
            val copy = ByteArray(length)
            data.readBytes(copy, 0, length)
            bufferedItems.add(BufferedItem.Data(copy, sampleDataPart))
            bufferedBytes += length
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (isReady) {
                delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                return
            }
            bufferedItems.add(BufferedItem.Metadata(timeUs, flags, size, offset, cryptoData))
            sampleTimesUs.add(timeUs)
            val hasMinSamples = sampleTimesUs.size >= MIN_PROBE_SAMPLES
            val spanUs = if (sampleTimesUs.size >= 2) (sampleTimesUs.max() - sampleTimesUs.min()) else 0L
            val probeComplete =
                (hasMinSamples && (spanUs >= MIN_PROBE_DURATION_US || sampleTimesUs.size >= MAX_PROBE_SAMPLES)) ||
                    bufferedBytes >= MAX_PROBE_BYTES
            if (probeComplete) {
                val inferred = inferFrameRateFromPts(sampleTimesUs)
                val baseFormat = pendingFormat
                val resolvedFormat =
                    if (baseFormat != null && inferred != Format.NO_VALUE.toFloat()) {
                        baseFormat.buildUpon().setFrameRate(inferred).build()
                    } else {
                        baseFormat
                    }
                publishAndFlush(resolvedFormat)
            }
        }

        private fun publishAndFlush(resolvedFormat: Format?) {
            if (isReady) return
            isReady = true
            pendingFormat = null
            if (resolvedFormat != null) {
                delegate.format(resolvedFormat)
            }
            onReady()
            for (item in bufferedItems) {
                when (item) {
                    is BufferedItem.Data ->
                        delegate.sampleData(
                            ParsableByteArray(item.bytes),
                            item.bytes.size,
                            item.sampleDataPart,
                        )
                    is BufferedItem.Metadata ->
                        delegate.sampleMetadata(
                            item.timeUs,
                            item.flags,
                            item.size,
                            item.offset,
                            item.cryptoData,
                        )
                }
            }
            bufferedItems.clear()
            sampleTimesUs.clear()
            bufferedBytes = 0
        }

        private sealed interface BufferedItem {
            class Data(val bytes: ByteArray, val sampleDataPart: Int) : BufferedItem
            class Metadata(
                val timeUs: Long,
                val flags: Int,
                val size: Int,
                val offset: Int,
                val cryptoData: TrackOutput.CryptoData?,
            ) : BufferedItem
        }

        companion object {
            private const val MIN_PROBE_SAMPLES = 28
        private const val MAX_PROBE_SAMPLES = 48
        private const val MIN_PROBE_DURATION_US = 780_000L
            private const val MAX_PROBE_BYTES = 16 * 1024 * 1024

            fun inferFrameRateFromPts(ptsList: List<Long>): Float {
                if (ptsList.size < 6) return Format.NO_VALUE.toFloat()
                val sorted = ptsList.sorted()
                val deltas = ArrayList<Long>(sorted.size - 1)
                for (i in 1 until sorted.size) {
                    val d = sorted[i] - sorted[i - 1]
                    if (d in 8_000L..60_000L) deltas.add(d)
                }
                if (deltas.size < 5) return Format.NO_VALUE.toFloat()
                val avgDeltaUs = deltas.average()
                return snapFrameRate((1_000_000.0 / avgDeltaUs).toFloat())
            }

            fun snapFrameRate(rawFps: Float): Float {
                if (rawFps <= 0f || rawFps.isNaN()) return Format.NO_VALUE.toFloat()
                return when {
                    rawFps in 23.94f..23.989f -> 24000f / 1001f
                    rawFps in 23.989f..24.05f -> 24f
                    rawFps in 24.90f..25.10f -> 25f
                    rawFps in 29.90f..29.989f -> 30000f / 1001f
                    rawFps in 29.989f..30.10f -> 30f
                    rawFps in 49.80f..50.20f -> 50f
                    rawFps in 59.80f..59.989f -> 60000f / 1001f
                    rawFps in 59.989f..60.20f -> 60f
                    else -> rawFps
                }
            }
        }
    }
}
