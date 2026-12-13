package com.github.damontecres.wholphin.ui.syncplay

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.surfaceColorAtElevation
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.ui.components.CircularProgress
import com.github.damontecres.wholphin.ui.components.EditTextBox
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

    var showCreateGroupDialog by remember { mutableStateOf(false) }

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
                        joinButtonFocusRequester = if (index == 0) firstGroupFocusRequester else null,
                    )
                }
            }

            item(key = "create_group") {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        stringRes = R.string.syncplay_create_group,
                        onClick = { showCreateGroupDialog = true },
                    )
                }
            }
        }
    }

    // The initial focus request above fires while the group list is still loading, so focus
    // lands on the create group button. Once the groups have loaded, move it to the join
    // button of the first group instead (also re-focuses after leaving a group on this page)
    if (groupInfo == null && state.groups.isNotEmpty()) {
        LaunchedEffect(Unit) {
            firstGroupFocusRequester.tryRequestFocus()
        }
    }

    // Entering a group closes the create dialog & resets it so it can be re-opened later
    LaunchedEffect(groupInfo) {
        if (groupInfo != null) {
            showCreateGroupDialog = false
        }
    }

    if (showCreateGroupDialog && groupInfo == null) {
        CreateGroupDialog(
            busy = state.busy,
            onCreate = viewModel::createGroup,
            onDismiss = { showCreateGroupDialog = false },
        )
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
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.groupName,
                    style = MaterialTheme.typography.titleLarge,
                )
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
            }
            TextButton(
                onClick = onLeave,
                enabled = !busy,
            ) {
                Text(text = stringResource(R.string.syncplay_leave))
            }
        }
    }
}

@Composable
private fun CreateGroupDialog(
    busy: Boolean,
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.tryRequestFocus()
    }

    Dialog(
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
            ),
        onDismissRequest = onDismiss,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier
                    .padding(16.dp)
                    .width(512.dp)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp),
                        shape = RoundedCornerShape(8.dp),
                    ),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier =
                    Modifier
                        .padding(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.syncplay_create_group),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                EditTextBox(
                    value = name,
                    onValueChange = { name = it },
                    keyboardOptions =
                        KeyboardOptions(
                            imeAction = ImeAction.Done,
                        ),
                    keyboardActions =
                        KeyboardActions(
                            onDone = {
                                if (name.isNotBlank() && !busy) {
                                    onCreate(name)
                                }
                            },
                        ),
                    placeholder = { Text(text = stringResource(R.string.syncplay_group_name)) },
                    modifier =
                        Modifier
                            .focusRequester(focusRequester)
                            .fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.SpaceAround,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TextButton(
                        stringRes = R.string.cancel,
                        onClick = onDismiss,
                    )
                    TextButton(
                        onClick = { onCreate(name) },
                        enabled = name.isNotBlank() && !busy,
                    ) {
                        if (busy) {
                            CircularProgress(Modifier.size(24.dp))
                        } else {
                            Text(text = stringResource(R.string.syncplay_create_group))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupRow(
    group: GroupInfoDto,
    busy: Boolean,
    onJoin: () -> Unit,
    joinButtonFocusRequester: FocusRequester? = null,
) {
    ListItem(
        enabled = true,
        selected = false,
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
            TextButton(
                onClick = onJoin,
                enabled = !busy,
                modifier = joinButtonFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
            ) {
                Text(text = stringResource(R.string.syncplay_join))
            }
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
