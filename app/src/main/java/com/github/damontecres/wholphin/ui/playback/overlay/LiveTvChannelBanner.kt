package com.github.damontecres.wholphin.ui.playback.overlay

import android.text.format.DateUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import androidx.tv.material3.surfaceColorAtElevation
import coil3.compose.AsyncImage
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.LocalImageUrlService
import com.github.damontecres.wholphin.ui.components.CircularProgress
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.github.damontecres.wholphin.ui.playback.ZapDirection
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ImageType
import java.time.Duration
import java.time.LocalDateTime

/**
 * Brief bottom banner shown when zapping Live TV channels.
 * Animates directionally (rolling up or down) to give immediate situational feedback
 * before the debounced stream tune completes.
 */
@Composable
fun LiveTvChannelBanner(
    channel: BaseItem,
    direction: ZapDirection,
    zapSequence: Long,
    isTuning: Boolean,
    modifier: Modifier = Modifier,
    logoUrlOverride: String? = null,
) {
    val logoUrl =
        logoUrlOverride ?: LocalImageUrlService.current.rememberImageUrl(channel, ImageType.PRIMARY)

    Surface(
        colors =
            SurfaceDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(6.dp).copy(alpha = 0.92f),
            ),
        shape = RoundedCornerShape(12.dp),
        modifier =
            modifier
                .widthIn(min = 360.dp, max = 560.dp)
                .testTag(LiveTvBannerTags.CONTAINER),
    ) {
        AnimatedContent(
            targetState = BannerContentState(zapSequence, channel, direction, logoUrl),
            label = "LiveTvChannelBannerRoll",
            transitionSpec = {
                val enterOffset: (Int) -> Int = { fullHeight ->
                    when (targetState.direction) {
                        ZapDirection.DOWN_THE_LIST -> fullHeight
                        ZapDirection.UP_THE_LIST -> -fullHeight
                    }
                }
                val exitOffset: (Int) -> Int = { fullHeight ->
                    when (targetState.direction) {
                        ZapDirection.DOWN_THE_LIST -> -fullHeight
                        ZapDirection.UP_THE_LIST -> fullHeight
                    }
                }
                (slideInVertically(tween(220), initialOffsetY = enterOffset) + fadeIn(tween(180)))
                    .togetherWith(
                        slideOutVertically(tween(220), targetOffsetY = exitOffset) + fadeOut(tween(140)),
                    )
            },
        ) { target ->
            LiveTvChannelBannerContent(
                channel = target.channel,
                direction = target.direction,
                logoUrl = target.logoUrl,
                isTuning = isTuning,
            )
        }
    }
}

private data class BannerContentState(
    val sequence: Long,
    val channel: BaseItem,
    val direction: ZapDirection,
    val logoUrl: String?,
)

@Composable
private fun LiveTvChannelBannerContent(
    channel: BaseItem,
    direction: ZapDirection,
    logoUrl: String?,
    isTuning: Boolean,
) {
    val context = LocalContext.current
    val program = channel.data.currentProgram
    val channelNumber = channel.data.channelNumber
    val channelName = channel.data.channelName ?: channel.name ?: ""

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag(LiveTvBannerTags.CONTENT),
    ) {
        Text(
            text = if (direction == ZapDirection.UP_THE_LIST) "▲" else "▼",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        if (logoUrl.isNotNullOrBlank()) {
            AsyncImage(
                model = logoUrl,
                contentDescription = channelName,
                contentScale = ContentScale.Fit,
                modifier =
                    Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(6.dp)),
            )
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (channelNumber.isNotNullOrBlank()) {
                    Text(
                        text = channelNumber,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = channelName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (program != null && program.name.isNotNullOrBlank()) {
                val timeRange = remember(program.id) { formatProgramTimeRange(context, program) }
                val progress = remember(program.id) { calculateProgramProgress(program) }
                Text(
                    text =
                        listOfNotNull(program.name, timeRange).joinToString(" • "),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (progress != null) {
                    Box(
                        modifier =
                            Modifier
                                .padding(top = 4.dp)
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)),
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth(progress)
                                    .height(3.dp)
                                    .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                }
            }
        }
        if (isTuning) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.testTag(LiveTvBannerTags.TUNING),
            ) {
                CircularProgress(modifier = Modifier.size(16.dp))
                Text(
                    text = stringResource(R.string.live_tv_tuning),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun formatProgramTimeRange(
    context: android.content.Context,
    program: BaseItemDto,
): String? {
    val start = program.startDate ?: return null
    val end = program.endDate ?: return null
    val zone = java.time.ZoneId.systemDefault()
    return DateUtils.formatDateRange(
        context,
        start.atZone(zone).toInstant().toEpochMilli(),
        end.atZone(zone).toInstant().toEpochMilli(),
        DateUtils.FORMAT_SHOW_TIME,
    )
}

internal fun calculateProgramProgress(program: BaseItemDto): Float? {
    val start = program.startDate ?: return null
    val end = program.endDate ?: return null
    val totalMs = Duration.between(start, end).toMillis()
    if (totalMs <= 0L) return null
    val elapsedMs = Duration.between(start, LocalDateTime.now()).toMillis()
    return (elapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
}

object LiveTvBannerTags {
    const val CONTAINER = "livetv_banner_container"
    const val CONTENT = "livetv_banner_content"
    const val TUNING = "livetv_banner_tuning"
}
