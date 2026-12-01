package com.github.damontecres.wholphin.ui.playback.overlay

import android.view.Gravity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.surfaceColorAtElevation
import coil3.compose.AsyncImage
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.LocalImageUrlService
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.github.damontecres.wholphin.ui.tryRequestFocus
import kotlinx.coroutines.delay
import org.jellyfin.sdk.model.api.ImageType
import timber.log.Timber
import kotlin.time.Duration.Companion.seconds
import org.jellyfin.sdk.model.api.BaseItemDto
import java.util.UUID

/**
 * Bottom channel carousel opened via D-pad Left/Right during Live TV playback.
 * Shows channel logo, number, name, and currently airing program information.
 * Uses select-to-tune (never hover-to-tune); Back or idle timeout dismisses without changing channels.
 */
@Composable
fun LiveTvChannelCarousel(
    channels: List<BaseItem>,
    currentIndex: Int,
    onSelectChannel: (BaseItem) -> Unit,
    onDismiss: () -> Unit,
    onUserInteraction: () -> Unit,
    modifier: Modifier = Modifier,
    logoUrlProvider: @Composable (BaseItem) -> String? = {
        LocalImageUrlService.current.rememberImageUrl(it, ImageType.PRIMARY)
    },
    idleTimeoutMs: Long = DEFAULT_CAROUSEL_IDLE_TIMEOUT_MS,
    nextPrograms: Map<UUID, BaseItemDto> = emptyMap(),
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val dialogWindowProvider = LocalView.current.parent as? DialogWindowProvider
        dialogWindowProvider?.window?.let { window ->
            window.setGravity(Gravity.BOTTOM)
            window.setDimAmount(0f)
        }

        Timber.d("LiveTvChannelCarousel shown: channels=%s, current=%s", channels.size, currentIndex)
        // The dialog window is full width (so gravity can't be relied on); anchor the content to the bottom ourselves
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            LiveTvChannelCarouselContent(
                channels = channels,
                currentIndex = currentIndex,
                onSelectChannel = onSelectChannel,
                onUserInteraction = onUserInteraction,
                onIdleTimeout = onDismiss,
                logoUrlProvider = logoUrlProvider,
                idleTimeoutMs = idleTimeoutMs,
                nextPrograms = nextPrograms,
                modifier = modifier,
            )
        }
    }
}

@Composable
internal fun LiveTvChannelCarouselContent(
    channels: List<BaseItem>,
    currentIndex: Int,
    onSelectChannel: (BaseItem) -> Unit,
    onUserInteraction: () -> Unit,
    onIdleTimeout: () -> Unit,
    modifier: Modifier = Modifier,
    logoUrlProvider: @Composable (BaseItem) -> String? = {
        LocalImageUrlService.current.rememberImageUrl(it, ImageType.PRIMARY)
    },
    idleTimeoutMs: Long = DEFAULT_CAROUSEL_IDLE_TIMEOUT_MS,
    nextPrograms: Map<UUID, BaseItemDto> = emptyMap(),
) {
    val initialIndex = currentIndex.coerceIn(0, (channels.size - 1).coerceAtLeast(0))
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    val initialFocusRequester = remember { FocusRequester() }
    var interactionTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        initialFocusRequester.tryRequestFocus()
    }

    LaunchedEffect(interactionTick, idleTimeoutMs) {
        if (idleTimeoutMs > 0L) {
            delay(idleTimeoutMs)
            onIdleTimeout.invoke()
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .background(
                    MaterialTheme.colorScheme.surfaceColorAtElevation(4.dp).copy(alpha = 0.94f),
                    shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                ).padding(vertical = 16.dp)
                .testTag(LiveTvCarouselTags.CONTAINER),
    ) {
        Text(
            text = stringResource(R.string.live_tv_channels),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        LazyRow(
            state = listState,
            contentPadding = PaddingValues(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            itemsIndexed(
                items = channels,
                key = { _, item -> item.id },
            ) { index, channel ->
                val isCurrent = index == currentIndex
                val logoUrl = logoUrlProvider(channel)
                ChannelCarouselCard(
                    channel = channel,
                    logoUrl = logoUrl,
                    isCurrent = isCurrent,
                    nextProgram = nextPrograms[channel.id],
                    onClick = {
                        onUserInteraction.invoke()
                        onSelectChannel.invoke(channel)
                    },
                    onFocused = {
                        interactionTick++
                        onUserInteraction.invoke()
                    },
                    modifier =
                        Modifier
                            .testTag("${LiveTvCarouselTags.CARD_PREFIX}$index")
                            .let { base ->
                                if (index == initialIndex) {
                                    base.focusRequester(initialFocusRequester)
                                } else {
                                    base
                                }
                            },
                )
            }
        }
    }
}

@Composable
private fun ChannelCarouselCard(
    channel: BaseItem,
    logoUrl: String?,
    isCurrent: Boolean,
    nextProgram: BaseItemDto?,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val program = channel.data.currentProgram
    val channelNumber = channel.data.channelNumber
    val channelName = channel.data.channelName ?: channel.name ?: ""

    Card(
        onClick = onClick,
        colors =
            CardDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(8.dp),
                focusedContainerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(12.dp),
            ),
        border =
            CardDefaults.border(
                border =
                    if (isCurrent) {
                        Border(BorderStroke(2.dp, MaterialTheme.colorScheme.primary))
                    } else {
                        Border.None
                    },
                focusedBorder = Border(BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface)),
            ),
        modifier =
            modifier
                .width(240.dp)
                .onFocusChanged {
                    if (it.isFocused) {
                        onFocused.invoke()
                    }
                },
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (logoUrl.isNotNullOrBlank()) {
                    AsyncImage(
                        model = logoUrl,
                        contentDescription = channelName,
                        contentScale = ContentScale.Fit,
                        modifier =
                            Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(6.dp)),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (channelNumber.isNotNullOrBlank()) {
                            Text(
                                text = channelNumber,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (isCurrent) {
                            Text(
                                text = stringResource(R.string.live_tv_now),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Text(
                        text = channelName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val programTitle = program?.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.no_data)
            val timeRange = remember(program?.id) { program?.let { formatProgramTimeRange(context, it) } }
            val progress = remember(program?.id) { program?.let { calculateProgramProgress(it) } }
            Text(
                text = programTitle,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = timeRange ?: "",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            nextProgram?.name?.takeIf { it.isNotBlank() }?.let { nextName ->
                Text(
                    text = "${stringResource(R.string.live_tv_next)}: $nextName",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            if (progress != null) {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
                            } else {
                                Color.Transparent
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
    }
}

private val DEFAULT_CAROUSEL_IDLE_TIMEOUT_MS = 10.seconds.inWholeMilliseconds

object LiveTvCarouselTags {
    const val CONTAINER = "livetv_carousel_container"
    const val CARD_PREFIX = "livetv_carousel_card_"
}
