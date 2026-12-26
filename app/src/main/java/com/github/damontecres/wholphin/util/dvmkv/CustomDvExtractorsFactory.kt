package com.github.damontecres.wholphin.util.dvmkv

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory

/**
 * [ExtractorsFactory] that swaps Media3's default [androidx.media3.extractor.mkv.MatroskaExtractor]
 * for the bundled `dvmkv` [MatroskaExtractor] while keeping [DefaultSubtitleParserFactory] wired
 * so embedded text subtitles (e.g. SRT) continue to direct play without legacy decoding errors.
 */
@UnstableApi
class CustomDvExtractorsFactory : ExtractorsFactory {
    private val subtitleParserFactory = DefaultSubtitleParserFactory()

    private val delegate =
        DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .setSubtitleParserFactory(subtitleParserFactory)

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
        extractors
            .map { extractor ->
                if (extractor is androidx.media3.extractor.mkv.MatroskaExtractor) {
                    MatroskaExtractor(subtitleParserFactory)
                } else {
                    extractor
                }
            }.toTypedArray()

    override fun createExtractors(): Array<Extractor> = wrap(delegate.createExtractors())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> = wrap(delegate.createExtractors(uri, responseHeaders))
}
