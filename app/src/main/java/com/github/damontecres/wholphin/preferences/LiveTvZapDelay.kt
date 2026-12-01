package com.github.damontecres.wholphin.preferences

/** Selectable Live TV zap delays; the longer ones suit slower devices whose tuner/streams take longer to open */
val LIVE_TV_ZAP_DELAY_OPTIONS_MS = listOf(500, 1000, 1500, 2000)

/** Zap delay in ms, falling back to the default for unset (0) or out of range values */
fun LiveTvPreferences.effectiveZapDelayMs(): Long =
    (zapDelayMs.takeIf { it > 0 } ?: LIVE_TV_ZAP_DELAY_OPTIONS_MS[1])
        .coerceIn(LIVE_TV_ZAP_DELAY_OPTIONS_MS.first(), LIVE_TV_ZAP_DELAY_OPTIONS_MS.last())
        .toLong()
