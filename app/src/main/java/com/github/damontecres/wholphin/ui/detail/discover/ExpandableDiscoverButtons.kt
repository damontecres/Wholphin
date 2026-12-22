package com.github.damontecres.wholphin.ui.detail.discover

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.Trailer
import com.github.damontecres.wholphin.ui.components.ExpandableFaButton
import com.github.damontecres.wholphin.ui.components.ExpandablePlayButton
import com.github.damontecres.wholphin.ui.components.TrailerButton
import com.github.damontecres.wholphin.ui.ifElse
import com.github.damontecres.wholphin.ui.tryRequestFocus
import kotlin.time.Duration

@Composable
fun ExpandableDiscoverButtons(
    canRequest: Boolean,
    canCancel: Boolean,
    canManageBlocklist: Boolean,
    availability: SeerrAvailability,
    trailers: List<Trailer>?,
    requestOnClick: () -> Unit,
    cancelOnClick: () -> Unit,
    goToOnClick: () -> Unit,
    moreOnClick: () -> Unit,
    toggleBlocklistOnClick: () -> Unit,
    trailerOnClick: (Trailer) -> Unit,
    buttonOnFocusChanged: (FocusState) -> Unit,
    modifier: Modifier = Modifier,
    pendingOnClick: () -> Unit = {},
    getFirstEpisodeOnClick: (() -> Unit)? = null,
    startFromOnClick: (() -> Unit)? = null,
) {
    val showFirstEpisode = getFirstEpisodeOnClick != null && availability == SeerrAvailability.UNKNOWN
    val firstFocus = remember { FocusRequester() }
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(8.dp),
        modifier =
            modifier
                .focusGroup()
                .focusRestorer(firstFocus),
    ) {
        val text =
            when (availability) {
                SeerrAvailability.UNKNOWN -> if (showFirstEpisode) R.string.request_seasons else R.string.request

                SeerrAvailability.PENDING,
                SeerrAvailability.PROCESSING,
                -> R.string.pending

                SeerrAvailability.PARTIALLY_AVAILABLE,
                SeerrAvailability.AVAILABLE,
                -> R.string.go_to

                // TODO
                SeerrAvailability.DELETED -> R.string.delete

                SeerrAvailability.BLOCKLISTED -> R.string.blocklisted
            }
        val icon =
            when (availability) {
                SeerrAvailability.UNKNOWN -> R.string.fa_download

                SeerrAvailability.PENDING,
                SeerrAvailability.PROCESSING,
                -> R.string.fa_clock

                SeerrAvailability.PARTIALLY_AVAILABLE,
                SeerrAvailability.AVAILABLE,
                -> R.string.fa_play

                SeerrAvailability.DELETED -> R.string.fa_video

                SeerrAvailability.BLOCKLISTED -> R.string.fa_xmark
            }
        if (getFirstEpisodeOnClick != null && showFirstEpisode) {
            item("first_episode") {
                ExpandableFaButton(
                    title = R.string.get_first_episode,
                    iconStringRes = R.string.fa_play,
                    onClick = getFirstEpisodeOnClick,
                    modifier =
                        Modifier
                            .focusRequester(firstFocus)
                            .onFocusChanged(buttonOnFocusChanged),
                )
            }
            if (startFromOnClick != null) {
                item("start_from") {
                    StartFromButton(startFromOnClick, buttonOnFocusChanged)
                }
            }
        }
        item("first") {
            ExpandableFaButton(
                title = text,
                iconStringRes = icon,
                enabled =
                    when (availability) {
                        SeerrAvailability.UNKNOWN -> canRequest

                        SeerrAvailability.PENDING,
                        SeerrAvailability.PROCESSING,
                        SeerrAvailability.PARTIALLY_AVAILABLE,
                        SeerrAvailability.AVAILABLE,
                        -> true

                        SeerrAvailability.BLOCKLISTED -> canManageBlocklist

                        SeerrAvailability.DELETED,
                        -> false
                    },
                onClick = {
                    when (availability) {
                        SeerrAvailability.UNKNOWN -> {
                            requestOnClick.invoke()
                        }

                        SeerrAvailability.PENDING,
                        SeerrAvailability.PROCESSING,
                        -> {
                            pendingOnClick.invoke()
                        }

                        SeerrAvailability.PARTIALLY_AVAILABLE,
                        SeerrAvailability.AVAILABLE,
                        -> {
                            goToOnClick.invoke()
                        }

                        SeerrAvailability.BLOCKLISTED -> {
                            if (canManageBlocklist) toggleBlocklistOnClick.invoke()
                        }

                        SeerrAvailability.DELETED,
                        -> {
                            // TODO
                        }
                    }
                },
                modifier =
                    Modifier
                        .ifElse(!showFirstEpisode, Modifier.focusRequester(firstFocus))
                        .onFocusChanged(buttonOnFocusChanged),
            )
        }
        if (!showFirstEpisode && startFromOnClick != null && availability != SeerrAvailability.BLOCKLISTED) {
            item("start_from") {
                StartFromButton(startFromOnClick, buttonOnFocusChanged)
            }
        }
        if (availability == SeerrAvailability.PARTIALLY_AVAILABLE) {
            item("request_partial") {
                ExpandableFaButton(
                    title = R.string.request,
                    iconStringRes = R.string.fa_download,
                    onClick = {
                        requestOnClick.invoke()
                    },
                    enabled = availability == SeerrAvailability.PARTIALLY_AVAILABLE,
                    modifier =
                        Modifier
                            .onFocusChanged(buttonOnFocusChanged),
                )
            }
        }

        if (canCancel) {
            item("cancel") {
                ExpandablePlayButton(
                    title = R.string.cancel,
                    icon = Icons.Default.Delete,
                    onClick = {
                        firstFocus.tryRequestFocus()
                        cancelOnClick.invoke()
                    },
                    resume = Duration.ZERO,
                    enabled = canCancel,
                    modifier =
                        Modifier
                            .onFocusChanged(buttonOnFocusChanged),
                )
            }
        }

        if (canManageBlocklist && availability != SeerrAvailability.BLOCKLISTED) {
            item("blocklist") {
                ExpandableFaButton(
                    title = R.string.blocklist_verb,
                    iconStringRes = R.string.fa_xmark,
                    onClick = {
                        firstFocus.tryRequestFocus()
                        toggleBlocklistOnClick.invoke()
                    },
                    enabled = canManageBlocklist && availability != SeerrAvailability.BLOCKLISTED,
                    modifier =
                        Modifier
                            .onFocusChanged(buttonOnFocusChanged),
                )
            }
        }

        if (trailers != null) {
            item("trailers") {
                TrailerButton(
                    trailers = trailers,
                    trailerOnClick = trailerOnClick,
                    modifier = Modifier.onFocusChanged(buttonOnFocusChanged),
                )
            }
        }

        // More button
        // No functionality yet
//        item("more") {
//            ExpandablePlayButton(
//                R.string.more,
//                Duration.ZERO,
//                Icons.Default.MoreVert,
//                { moreOnClick.invoke() },
//                Modifier
//                    .onFocusChanged(buttonOnFocusChanged),
//            )
//        }
    }
}

@Composable
private fun StartFromButton(
    onClick: () -> Unit,
    buttonOnFocusChanged: (FocusState) -> Unit,
) {
    ExpandableFaButton(
        title = R.string.start_from_episode,
        iconStringRes = R.string.fa_list_ul,
        onClick = onClick,
        modifier = Modifier.onFocusChanged(buttonOnFocusChanged),
    )
}
