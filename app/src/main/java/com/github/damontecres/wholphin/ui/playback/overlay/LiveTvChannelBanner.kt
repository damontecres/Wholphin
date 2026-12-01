package com.github.damontecres.wholphin.ui.playback.overlay

import android.text.format.DateUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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

private val BannerWidth = 560.dp
private val BannerHeight = 108.dp
private val LogoSize = 52.dp
private val TuningSlotWidth = 92.dp
private const val ROLL_DURATION_MS = 200
private const val DEFAULT_COUNTDOWN_MS = 1000L

/**
 * Brief bottom banner shown when zapping Live TV channels.
 *
 * Only the content rolls (up or down depending on [direction]); the surface itself has a fixed size and every slot
 * (logo, tuning indicator) reserves its space, so nothing re-measures while the animation runs.
 */
@Composable
fun LiveTvChannelBanner(
    channel: BaseItem,
    direction: ZapDirection,
    zapSequence: Long,
    isTuning: Boolean,
    modifier: Modifier = Modifier,
    logoUrlOverride: String? = null,
    tuneStarted: Boolean = false,
    countdownMs: Long = DEFAULT_COUNTDOWN_MS,
    nextProgram: BaseItemDto? = null,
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
                .width(BannerWidth)
                .height(BannerHeight)
                .testTag(LiveTvBannerTags.CONTAINER),
    ) {
        AnimatedContent(
            targetState = BannerContentState(zapSequence, channel, direction, nextProgram),
            contentKey = { it.sequence },
            label = "LiveTvChannelBannerRoll",
            transitionSpec = {
                // DOWN_THE_LIST: new content enters from below, old leaves upward. UP_THE_LIST is the mirror.
                val sign = if (targetState.direction == ZapDirection.DOWN_THE_LIST) 1 else -1
                ContentTransform(
                    targetContentEnter =
                        slideInVertically(tween(ROLL_DURATION_MS, easing = FastOutSlowInEasing)) { sign * it } +
                            fadeIn(tween(ROLL_DURATION_MS)),
                    initialContentExit =
                        slideOutVertically(tween(ROLL_DURATION_MS, easing = FastOutSlowInEasing)) { -sign * it } +
                            fadeOut(tween(ROLL_DURATION_MS)),
                    sizeTransform = SizeTransform(clip = true) { _, _ -> snap() },
                )
            },
        ) { target ->
            LiveTvChannelBannerContent(
                channel = target.channel,
                direction = target.direction,
                logoUrl = if (target.sequence == zapSequence) logoUrl else null,
                isTuning = isTuning,
                tuneStarted = tuneStarted,
                zapSequence = zapSequence,
                countdownMs = countdownMs,
                nextProgram = target.nextProgram,
            )
        }
    }
}

private data class BannerContentState(
    val sequence: Long,
    val channel: BaseItem,
    val direction: ZapDirection,
    val nextProgram: BaseItemDto?,
)

@Composable
private fun LiveTvChannelBannerContent(
    channel: BaseItem,
    direction: ZapDirection,
    logoUrl: String?,
    isTuning: Boolean,
    tuneStarted: Boolean,
    zapSequence: Long,
    countdownMs: Long,
    nextProgram: BaseItemDto?,
) {
    val context = LocalContext.current
    val program = channel.data.currentProgram
    val channelNumber = channel.data.channelNumber
    val channelName = channel.data.channelName ?: channel.name ?: ""
    // The outgoing content keeps rendering during the roll, so resolve its own logo instead of the incoming one
    val ownLogoUrl = logoUrl ?: LocalImageUrlService.current.rememberImageUrl(channel, ImageType.PRIMARY)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier =
            Modifier
                .fillMaxWidth()
                .height(BannerHeight)
                .padding(horizontal = 16.dp)
                .testTag(LiveTvBannerTags.CONTENT),
    ) {
        Text(
            text = if (direction == ZapDirection.UP_THE_LIST) "▲" else "▼",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(20.dp),
        )
        Box(
            modifier = Modifier.size(LogoSize),
            contentAlignment = Alignment.Center,
        ) {
            if (ownLogoUrl.isNotNullOrBlank()) {
                AsyncImage(
                    model = ownLogoUrl,
                    contentDescription = channelName,
                    contentScale = ContentScale.Fit,
                    modifier =
                        Modifier
                            .size(LogoSize)
                            .clip(RoundedCornerShape(6.dp)),
                )
            }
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
            val timeRange = remember(program?.id) { program?.let { formatProgramTimeRange(context, it) } }
            Text(
                text =
                    listOfNotNull(program?.name?.takeIf { it.isNotBlank() }, timeRange)
                        .joinToString(" • "),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val progress = remember(program?.id) { program?.let { calculateProgramProgress(it) } }
            nextProgram?.name?.takeIf { it.isNotBlank() }?.let { nextName ->
                val nextStart = remember(nextProgram.id) { formatProgramStart(context, nextProgram) }
                Text(
                    text = listOfNotNull(stringResource(R.string.live_tv_next), nextStart, nextName).joinToString(" • "),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(LiveTvBannerTags.NEXT_PROGRAM),
                )
            }
            Box(
                modifier =
                    Modifier
                        .padding(top = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            if (progress != null) {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
                            } else {
                                androidx.compose.ui.graphics.Color.Transparent
                            },
                        ),
            ) {
                if (progress != null) {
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
        // Fixed slot so the indicator appearing/disappearing never re-measures the text column
        Box(
            modifier = Modifier.width(TuningSlotWidth),
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (isTuning) {
                if (tuneStarted) {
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
                } else {
                    // Every new zap restarts the countdown, exactly like the debounce it visualises
                    CountdownRing(
                        sequence = zapSequence,
                        durationMs = countdownMs,
                        modifier = Modifier.testTag(LiveTvBannerTags.COUNTDOWN),
                    )
                }
            }
        }
    }
}

/**
 * A ring that drains over [durationMs] to show when the channel will actually switch.
 * Restarts whenever [sequence] changes. The progress is only read while drawing so it never recomposes.
 */
@Composable
private fun CountdownRing(
    sequence: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
) {
    val progress = remember(sequence) { Animatable(1f) }
    LaunchedEffect(sequence, durationMs) {
        progress.snapTo(1f)
        progress.animateTo(0f, tween(durationMs.toInt(), easing = LinearEasing))
    }
    val color = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    Canvas(modifier = modifier.size(32.dp)) {
        val stroke = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
        val inset = stroke.width / 2
        val arcSize = Size(size.width - stroke.width, size.height - stroke.width)
        drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = stroke)
        drawArc(color, -90f, 360f * progress.value, false, Offset(inset, inset), arcSize, style = stroke)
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

internal fun formatProgramStart(
    context: android.content.Context,
    program: BaseItemDto,
): String? {
    val start = program.startDate ?: return null
    return DateUtils.formatDateTime(
        context,
        start.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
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
    const val NEXT_PROGRAM = "livetv_banner_next_program"
    const val COUNTDOWN = "livetv_banner_countdown"
}
