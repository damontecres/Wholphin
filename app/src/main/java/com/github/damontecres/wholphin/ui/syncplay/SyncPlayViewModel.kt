package com.github.damontecres.wholphin.ui.syncplay

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.services.syncplay.SyncPlayManager
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.showToast
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.GroupInfoDto
import timber.log.Timber

@HiltViewModel
class SyncPlayViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val syncPlayManager: SyncPlayManager,
        private val serverRepository: ServerRepository,
    ) : ViewModel() {
        data class State(
            val groups: List<GroupInfoDto> = emptyList(),
            val loading: Boolean = true,
            val busy: Boolean = false,
        )

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state.asStateFlow()

        /**
         * The group the user is currently in, or null
         */
        val groupInfo: StateFlow<GroupInfoDto?> = syncPlayManager.groupInfo

        /**
         * The current group's state, or null
         */
        val groupState = syncPlayManager.groupState

        init {
            viewModelScope.launchIO {
                while (isActive) {
                    loadGroups()
                    delay(GROUPS_REFRESH_INTERVAL_MS)
                }
            }
        }

        fun createGroup() {
            if (_state.value.busy) return
            // Like the web client, the group name is generated from the current user's name
            val name =
                context.getString(
                    R.string.syncplay_group_default_title,
                    serverRepository.currentUser?.name.orEmpty(),
                )
            busyJob?.cancel()
            busyJob =
                viewModelScope.launchIO {
                    _state.update { it.copy(busy = true) }
                    runCatching { syncPlayManager.createGroup(name) }
                        .onFailure {
                            Timber.e(it, "Failed to create SyncPlay group")
                            showToast(context, context.getString(R.string.syncplay_error), Toast.LENGTH_SHORT)
                        }
                    _state.update { it.copy(busy = false) }
                    loadGroups()
                }
        }

        fun joinGroup(groupId: UUID) {
            if (_state.value.busy) return
            busyJob?.cancel()
            busyJob =
                viewModelScope.launchIO {
                    _state.update { it.copy(busy = true) }
                    runCatching { syncPlayManager.joinGroup(groupId) }
                        .onFailure {
                            Timber.e(it, "Failed to join SyncPlay group")
                            showToast(context, context.getString(R.string.syncplay_error), Toast.LENGTH_SHORT)
                        }
                    _state.update { it.copy(busy = false) }
                }
        }

        fun leaveGroup() {
            if (_state.value.busy) return
            busyJob?.cancel()
            busyJob =
                viewModelScope.launchIO {
                    _state.update { it.copy(busy = true) }
                    runCatching { syncPlayManager.leaveGroup() }
                        .onFailure {
                            Timber.e(it, "Failed to leave SyncPlay group")
                            showToast(context, context.getString(R.string.syncplay_error), Toast.LENGTH_SHORT)
                        }
                    _state.update { it.copy(busy = false) }
                    loadGroups()
                }
        }

        private suspend fun loadGroups() {
            val groups =
                runCatching { syncPlayManager.getGroups() }.getOrElse {
                    Timber.w(it, "Failed to load SyncPlay groups")
                    null
                }
            if (groups != null) {
                _state.update { it.copy(groups = groups, loading = false) }
            }
        }

        private var busyJob: Job? = null

        companion object {
            private const val GROUPS_REFRESH_INTERVAL_MS = 60_000L
        }
    }
