package com.github.damontecres.wholphin.ui.playback.overlay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import com.github.damontecres.wholphin.ui.PreviewTvSpec
import com.github.damontecres.wholphin.ui.theme.WholphinTheme
import org.jellyfin.sdk.model.api.TrickplayInfoDto
import org.jellyfin.sdk.model.extensions.inWholeTicks
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The compact overlay shown during D-Pad seeking in trickplay mode.
 */
@Composable
fun DpadSeekOverlay(
    player: Player,
    seekPositionMs: Long,
    trickplayInfo: TrickplayInfoDto?,
    trickplayUrlFor: (Int) -> String?,
    modifier: Modifier = Modifier,
    previewScale: Float = 1f,
) {
    val durationMs = player.duration.coerceAtLeast(0L)
    val seekProgressPercent =
        if (durationMs > 0) {
            (seekPositionMs.toDouble() / durationMs).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
    val bufferedProgress =
        if (durationMs > 0) {
            (player.bufferedPosition.toDouble() / durationMs).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
        ) {
            TrickplayPreview(
                seekProgressMs = seekPositionMs,
                previewScale = previewScale,
                trickplayInfo = trickplayInfo,
                trickplayUrlFor = trickplayUrlFor,
                modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .offsetByPercent(xPercentage = seekProgressPercent),
            )
        }
        StaticSeekBarImpl(
            progress = seekProgressPercent,
            bufferedProgress = bufferedProgress,
            durationMs = durationMs,
            modifier = Modifier.fillMaxWidth(),
        )
        SeekTimecodes(
            positionMs = seekPositionMs,
            durationMs = durationMs,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@PreviewTvSpec
@Composable
fun PreviewDpadSeekOverlay() {
    WholphinTheme {
        DpadSeekOverlay(
            player = PreviewPlayer(),
            seekPositionMs = 45.minutes.inWholeMilliseconds,
            trickplayInfo =
                TrickplayInfoDto(
                    width = 1280,
                    height = 720,
                    tileWidth = 1280,
                    tileHeight = 720,
                    thumbnailCount = 1,
                    interval = 30.seconds.inWholeTicks.toInt(),
                    bandwidth = 0,
                ),
            trickplayUrlFor = { "http://localhost" },
            modifier = Modifier.padding(16.dp),
        )
    }
}
