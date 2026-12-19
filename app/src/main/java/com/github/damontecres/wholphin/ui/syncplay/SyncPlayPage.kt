package com.github.damontecres.wholphin.ui.syncplay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.ui.components.CircularProgress
import com.github.damontecres.wholphin.ui.components.TextButton
import com.github.damontecres.wholphin.ui.tryRequestFocus
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupStateType

/**
 * Page for creating/joining/leaving SyncPlay groups
 */
@Composable
fun SyncPlayPage(
    modifier: Modifier = Modifier,
    viewModel: SyncPlayViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val groupInfo by viewModel.groupInfo.collectAsState()
    val groupState by viewModel.groupState.collectAsState()

    val focusRequester = remember { FocusRequester() }
    val firstGroupFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.tryRequestFocus()
    }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .padding(horizontal = 32.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(
                text = stringResource(R.string.syncplay),
                style = MaterialTheme.typography.headlineSmall,
            )
        }

        if (groupInfo != null) {
            item(key = "current_group") {
                CurrentGroupContent(
                    group = groupInfo!!,
                    state = groupState,
                    busy = state.busy,
                    onLeave = viewModel::leaveGroup,
                )
            }
        } else {
            if (state.loading && state.groups.isEmpty()) {
                item(key = "loading") {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                        CircularProgress(Modifier.size(32.dp))
                    }
                }
            } else if (state.groups.isEmpty()) {
                item(key = "no_groups") {
                    Text(
                        text = stringResource(R.string.syncplay_no_groups),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                itemsIndexed(state.groups, key = { _, group -> group.groupId }) { index, group ->
                    GroupRow(
                        group = group,
                        busy = state.busy,
                        onJoin = { viewModel.joinGroup(group.groupId) },
                        focusRequester = if (index == 0) firstGroupFocusRequester else null,
                    )
                }
            }

            item(key = "create_group") {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = { viewModel.createGroup() },
                        enabled = !state.busy,
                    ) {
                        if (state.busy) {
                            CircularProgress(Modifier.size(24.dp))
                        } else {
                            Text(text = stringResource(R.string.syncplay_create_group))
                        }
                    }
                }
            }
        }
    }

    // The initial focus request above fires while the group list is still loading, so focus
    // lands on the create group button. Once the groups have loaded, move it to the row of
    // the first group instead (also re-focuses after leaving a group on this page)
    if (groupInfo == null && state.groups.isNotEmpty()) {
        LaunchedEffect(Unit) {
            firstGroupFocusRequester.tryRequestFocus()
        }
    }
}

@Composable
private fun CurrentGroupContent(
    group: GroupInfoDto,
    state: GroupStateType?,
    busy: Boolean,
    onLeave: () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.syncplay_current_group),
            style = MaterialTheme.typography.titleMedium,
        )
        ListItem(
            enabled = !busy,
            selected = false,
            headlineContent = {
                Text(
                    text = group.groupName,
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            supportingContent = {
                Text(
                    text =
                        stringResource(group.stateStringRes()) +
                            " · " +
                            group.participants.size +
                            " " +
                            stringResource(R.string.syncplay_participants),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (state != null) {
                    Text(
                        text =
                            stringResource(R.string.syncplay_state) + ": " +
                                stringResource(state.stringRes()),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            trailingContent = {
                Text(
                    text = stringResource(R.string.syncplay_leave),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            onClick = onLeave,
        )
    }
}

@Composable
private fun GroupRow(
    group: GroupInfoDto,
    busy: Boolean,
    onJoin: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    ListItem(
        enabled = !busy,
        selected = false,
        modifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
        headlineContent = {
            Text(
                text = group.groupName,
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        supportingContent = {
            Text(
                text =
                    stringResource(group.stateStringRes()) +
                        " · " +
                        group.participants.size +
                        " " +
                        stringResource(R.string.syncplay_participants),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            Text(
                text = stringResource(R.string.syncplay_join),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        onClick = onJoin,
    )
}

private fun GroupStateType.stringRes(): Int =
    when (this) {
        GroupStateType.IDLE -> R.string.syncplay_state_idle
        GroupStateType.WAITING -> R.string.syncplay_state_waiting
        GroupStateType.PAUSED -> R.string.syncplay_state_paused
        GroupStateType.PLAYING -> R.string.syncplay_state_playing
    }

private fun GroupInfoDto.stateStringRes(): Int = state.stringRes()
