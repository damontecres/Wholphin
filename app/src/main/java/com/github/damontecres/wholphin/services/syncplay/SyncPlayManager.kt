package com.github.damontecres.wholphin.services.syncplay

import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.util.WholphinDispatchers
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.syncPlayApi
import org.jellyfin.sdk.api.sockets.subscribe
import org.jellyfin.sdk.model.ServerVersion
import org.jellyfin.sdk.model.api.BufferRequestDto
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.GroupUpdate
import org.jellyfin.sdk.model.api.IgnoreWaitRequestDto
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.JoinGroupRequestDto
import org.jellyfin.sdk.model.api.NextItemRequestDto
import org.jellyfin.sdk.model.api.NewGroupRequestDto
import org.jellyfin.sdk.model.api.PingRequestDto
import org.jellyfin.sdk.model.api.PlaybackRequestType
import org.jellyfin.sdk.model.api.PlayQueueUpdate
import org.jellyfin.sdk.model.api.PlayQueueUpdateReason
import org.jellyfin.sdk.model.api.PlayRequestDto
import org.jellyfin.sdk.model.api.PreviousItemRequestDto
import org.jellyfin.sdk.model.api.ReadyRequestDto
import org.jellyfin.sdk.model.api.SeekRequestDto
import org.jellyfin.sdk.model.api.SendCommand
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupDoesNotExistUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupLeftUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.SyncPlayLibraryAccessDeniedUpdate
import org.jellyfin.sdk.model.api.SyncPlayNotInGroupUpdate
import org.jellyfin.sdk.model.api.SyncPlayPlayQueueUpdate
import org.jellyfin.sdk.model.api.SyncPlayStateUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserLeftUpdate
import timber.log.Timber
import kotlin.math.abs

/**
 * Manages the SyncPlay feature, replicating the Jellyfin web client's SyncPlay implementation.
 *
 * Handles joining/leaving groups, keeps the local clock in sync with the server ([TimeSync]),
 * applies playback commands (unpause/pause/stop/seek) at their scheduled time, reports local
 * ready/buffering state, and keeps the local playback position in sync with the group.
 */
@Singleton
class SyncPlayManager
    @Inject
    constructor(
        private val api: ApiClient,
        private val preferencesDataStore: DataStore<AppPreferences>,
        private val serverRepository: ServerRepository,
    ) {
        companion object {
            // Sync tuning (web client defaults)
            private const val MIN_DELAY_SKIP_TO_SYNC_MS = 400L
            private const val SYNC_POLL_INTERVAL_MS = 1_000L
            private const val START_PLAYBACK_FALLBACK_MS = 10_000L
            private const val SEEK_READY_FALLBACK_MS = 5_000L
            private const val BUFFERING_REPORT_GRACE_MS = 1_500L

            // Ready reports wait for the player to stay in that state for this long, so a
            // ready/buffering flap (common after a seek on slow decoders) doesn't
            // ping-pong the group state
            private const val READY_STABILITY_MS = 400L

            // Self-healing is suspended for this long after a pause command is applied or a
            // user request is made, while the group state update and the server's response
            // haven't arrived yet
            private const val SELF_HEAL_GRACE_MS = 3_000L

            // Minimum time between two SkipToSync seeks, so a stuck player isn't seek-spammed
            private const val SYNC_SEEK_COOLDOWN_MS = 2_000L

            // The observed resume transition is only trusted as a position anchor when it
            // happened after the last command's `when` by at least this much, i.e. the
            // command's position model is stale (the command was lost and the client resumed
            // later on its own)
            private const val RESUME_ANCHOR_TOLERANCE_MS = 1_000L

            /**
             * SyncPlay requires Jellyfin 12
             */
            private val MIN_SERVER_VERSION = ServerVersion(12, 0, 0)

            /**
             * Fields required for playback and queue display. Collection fetches do not include media
             * sources by default, unlike single item requests
             */
            private val SYNC_QUEUE_ITEM_FIELDS =
                listOf(
                    ItemFields.CHAPTERS,
                    ItemFields.TRICKPLAY,
                    ItemFields.DISPLAY_PREFERENCES_ID,
                    ItemFields.GENRES,
                    ItemFields.MEDIA_SOURCES,
                    ItemFields.OVERVIEW,
                    ItemFields.PARENT_ID,
                    ItemFields.PATH,
                    ItemFields.PLAY_ACCESS,
                    ItemFields.PRIMARY_IMAGE_ASPECT_RATIO,
                    ItemFields.SORT_NAME,
                    ItemFields.STUDIOS,
                )
        }

        private val scope = CoroutineScope(SupervisorJob() + WholphinDispatchers.Default)

        /**
         * Synchronizes the local clock with the server's clock
         */
        val timeSync = TimeSync(api, scope)

        // region State

        /**
         * Whether the SyncPlay feature is enabled in the app's settings
         */
        val isFeatureEnabled: StateFlow<Boolean> = preferencesDataStore.data
            .map { it.experimentalPreferences.enabled && it.experimentalPreferences.syncPlayEnabled }
            .stateIn(scope, SharingStarted.Eagerly, false)

        /**
         * Whether the current server supports SyncPlay (Jellyfin 12 or newer)
         */
        val isServerSupported: StateFlow<Boolean> = serverRepository.current
            .map { user -> user?.server?.serverVersion?.let { it >= MIN_SERVER_VERSION } ?: false }
            .stateIn(scope, SharingStarted.Eagerly, false)

        private val _groupInfo = MutableStateFlow<GroupInfoDto?>(null)

        /**
         * Information about the joined group, or null if not in a group
         */
        val groupInfo: StateFlow<GroupInfoDto?> = _groupInfo

        /**
         * Whether the user is currently in a group
         */
        val inGroup: Boolean
            get() = _groupInfo.value != null

        private val _groupState = MutableStateFlow<GroupStateType?>(null)

        /**
         * The group's current state (idle, waiting, paused, playing)
         */
        val groupState: StateFlow<GroupStateType?> = _groupState

        private val _playQueueUpdate = MutableStateFlow<PlayQueueUpdate?>(null)

        /**
         * The group's current play queue update, or null if not in a group
         */
        val playQueueUpdate: StateFlow<PlayQueueUpdate?> = _playQueueUpdate

        private val _queueItems = MutableStateFlow<List<BaseItem>>(emptyList())

        /**
         * The group's play queue items, in queue order
         */
        val queueItems: StateFlow<List<BaseItem>> = _queueItems

        // endregion

        private var controller: SyncPlayPlayerController? = null

        // Remote time at which we joined the current group, used to filter stale commands
        @Volatile
        private var groupJoinedAt: Long? = null

        // Whether time sync has a measurement to rely on
        @Volatile
        private var syncReady = false

        // Command received before time sync was ready
        private var queuedCommand: SendCommand? = null

        // Last received playback command
        @Volatile
        private var lastCommand: SendCommand? = null

        // Remote time of the last applied play queue update
        @Volatile
        private var lastQueueUpdateTime: Long? = null

        // Waiting for the new item's playback to start (ready handshake)
        @Volatile
        private var awaitingInitialReady = false

        // Whether the ready handshake for the current item has completed
        @Volatile
        private var readySent = false

        // Waiting for the player to report ready after a seek. Set when this client requests
        // a seek (so no ready report is sent for the stale position before the seek command
        // is applied) and when a seek command is applied
        @Volatile
        private var seekPending = false

        @Volatile
        private var isBuffering = false

        // Whether this client should follow the group's playback
        @Volatile
        private var followingGroupPlayback = true

        // Until this time (local), buffering reports are suppressed (lets seeks settle)
        @Volatile
        private var bufferingReportEnabledAt = 0L

        // Local time when the group last transitioned to playing
        @Volatile
        private var groupStateChangeAt = 0L

        // This client's playback position when the group last transitioned to playing
        @Volatile
        private var positionAtGroupStateChange = 0L

        // Local time of the last SkipToSync seek
        @Volatile
        private var lastSyncSeekAt = 0L

        // Whether this client has reported ready since the group last entered the waiting
        // state. The server waits for a ready report from each client before leaving the
        // waiting state, so a client that lost the command that started the wait (e.g. a
        // seek) must re-report its state; the server then corrects the position if needed
        @Volatile
        private var readyReportedSinceWaiting = true

        // The reason of the last observed waiting state. The server starts a new waiting
        // phase with a new reason (e.g. it was waiting on a seek, then on an unpause), so
        // a ready report already sent for the previous phase doesn't count and a fresh one
        // must be sent
        @Volatile
        private var lastWaitingReason: PlaybackRequestType? = null

        // A pause command was applied while this client still believed the group was
        // playing, i.e. the waiting state update hasn't been observed yet. A ready report
        // is owed to the server for this pause until it is sent
        @Volatile
        private var pauseCommandPendingReport: SendCommand? = null

        // A command was received and scheduled for a future time but not applied yet
        @Volatile
        private var pendingScheduledCommand: SendCommand? = null

        // Local time when self-healing was last suspended: a user request is in flight, or a
        // pause command was just applied and the group state update hasn't arrived yet
        @Volatile
        private var selfHealSuppressedAt = 0L

        // Local time when this client last reported buffering, used to coalesce
        // ready/buffering flaps
        @Volatile
        private var lastBufferingReportAt = 0L

        // Whether the server's last report from this client was a buffering report
        @Volatile
        private var lastReportWasBuffering = false

        private var subscribeJob: Job? = null
        private var syncPollJob: Job? = null
        private var seekFallbackJob: Job? = null
        private var startPlaybackFallbackJob: Job? = null
        private var bufferingReportJob: Job? = null
        private var readyStabilityJob: Job? = null

        init {
            timeSync.onMeasurement = { _, pingMs ->
                if (!syncReady) {
                    syncReady = true
                    queuedCommand?.let { command ->
                        queuedCommand = null
                        scope.launch { processCommand(command) }
                    }
                }
                if (_groupInfo.value != null) {
                    // Report ping to the server
                    scope.launch {
                        runCatching { api.syncPlayApi.syncPlayPing(PingRequestDto(ping = pingMs)) }
                            .onFailure { Timber.w(it, "Failed to send SyncPlay ping") }
                    }
                }
            }

            // Leave the group if the feature gets disabled in the settings
            scope.launch {
                isFeatureEnabled
                    .combine(groupInfo) { enabled, group -> enabled to group }
                    .collect { (enabled, group) ->
                        if (!enabled && group != null) {
                            Timber.i("SyncPlay feature disabled, leaving group")
                            runCatching { leaveGroup() }
                        }
                    }
            }

            subscribeToWebSocket()
        }

        fun release() {
            scope.cancel()
        }

        // region WebSocket

        private fun subscribeToWebSocket() {
            subscribeJob?.cancel()
            try {
                subscribeJob =
                    scope.launch {
                        coroutineScope {
                            api.webSocket
                                .subscribe<SyncPlayGroupUpdateMessage>()
                                .onEach { message ->
                                    Timber.v("Received SyncPlay group update: %s", message.data.type)
                                    scope.launch { processGroupUpdate(message.data) }
                                }.catch { ex ->
                                    Timber.e(ex, "Error in SyncPlay group update subscription")
                                }.launchIn(this)
                            api.webSocket
                                .subscribe<SyncPlayCommandMessage>()
                                .onEach { message ->
                                    message.data?.let { command ->
                                        Timber.v("Received SyncPlay command: %s", command.command)
                                        scope.launch { processCommand(command) }
                                    }
                                }.catch { ex ->
                                    Timber.e(ex, "Error in SyncPlay command subscription")
                                }.launchIn(this)
                        }
                    }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error in SyncPlay websocket subscription")
                if (scope.isActive) {
                    scope.launch {
                        delay(1_000)
                        subscribeToWebSocket()
                    }
                }
            }
        }

        private suspend fun processGroupUpdate(update: GroupUpdate) {
            when (update) {
                is SyncPlayGroupJoinedUpdate -> {
                    enableSyncPlay(update.data)
                }

                is SyncPlayGroupLeftUpdate, is SyncPlayNotInGroupUpdate -> {
                    disableSyncPlay()
                }

                is SyncPlayUserJoinedUpdate -> {
                    Timber.i("User joined SyncPlay group: %s", update.data)
                    _groupInfo.update {
                        it?.copy(participants = (it.participants + update.data).distinct())
                    }
                }

                is SyncPlayUserLeftUpdate -> {
                    Timber.i("User left SyncPlay group: %s", update.data)
                    _groupInfo.update {
                        it?.copy(participants = it.participants.filter { name -> name != update.data })
                    }
                }

                is SyncPlayStateUpdate -> {
                    Timber.v("SyncPlay group state: %s", update.data.state)
                    val previousState = _groupState.value
                    _groupState.value = update.data.state
                    if (update.data.state == GroupStateType.PLAYING && previousState != GroupStateType.PLAYING) {
                        // Record the resume point: while the group was waiting, the server froze
                        // the group position, so this client's position at the resume is the best
                        // anchor for extrapolating the group position afterwards
                        groupStateChangeAt = System.currentTimeMillis()
                        positionAtGroupStateChange = controller?.currentPositionMillis() ?: 0L
                    }
                    if (update.data.state == GroupStateType.WAITING) {
                        // The group is waiting for ready reports. A new reason means the
                        // server started a new waiting phase (e.g. it was waiting on a seek
                        // and is now waiting on an unpause), so a ready report already sent
                        // for the previous phase doesn't count and the report is owed again.
                        // The same applies when the command that started the wait was lost
                        // in transit: this client never applied it and would never report.
                        if (previousState != GroupStateType.WAITING || update.data.reason != lastWaitingReason) {
                            lastWaitingReason = update.data.reason
                            readyReportedSinceWaiting = false
                            pauseCommandPendingReport = null
                        }
                        // Re-report the current state so the server can correct the position
                        // if needed. This also runs when the waiting state was already
                        // derived from an applied command, which settles the report the
                        // command owes without waiting for the next sync poll
                        scope.launch { ensureReadyReported() }
                    } else {
                        lastWaitingReason = null
                    }
                }

                is SyncPlayPlayQueueUpdate -> {
                    processPlayQueueUpdate(update.data)
                }

                is SyncPlayGroupDoesNotExistUpdate, is SyncPlayLibraryAccessDeniedUpdate -> {
                    Timber.w("SyncPlay update: %s", update.type)
                }
            }
        }

        // endregion

        // region Group lifecycle

        private fun enableSyncPlay(groupInfo: GroupInfoDto) {
            if (this.groupInfo.value?.groupId == groupInfo.groupId) {
                // Already in this group, just refresh the info
                this._groupInfo.value = groupInfo
                return
            }
            if (this.groupInfo.value != null) {
                Timber.i(
                    "Switching SyncPlay group from %s to %s",
                    this.groupInfo.value?.groupName,
                    groupInfo.groupName,
                )
                disableSyncPlay()
            }
            Timber.i("Joined SyncPlay group %s", groupInfo.groupName)
            groupJoinedAt = groupInfo.lastUpdatedAt.toEpochMillis()
            syncReady = false
            queuedCommand = null
            lastCommand = null
            lastQueueUpdateTime = null
            followingGroupPlayback = true
            groupStateChangeAt = 0L
            positionAtGroupStateChange = 0L
            lastSyncSeekAt = 0L
            readyReportedSinceWaiting = false
            lastWaitingReason = null
            pauseCommandPendingReport = null
            pendingScheduledCommand = null
            selfHealSuppressedAt = 0L
            lastBufferingReportAt = 0L
            lastReportWasBuffering = false
            readyStabilityJob?.cancel()
            _groupInfo.value = groupInfo
            _groupState.value = groupInfo.state
            // Start polling for time sync measurements
            timeSync.forceUpdate()
            startSyncPolling()
        }

        private fun disableSyncPlay() {
            if (groupInfo.value == null) return
            Timber.i("Left SyncPlay group %s", groupInfo.value?.groupName)
            groupJoinedAt = null
            syncReady = false
            queuedCommand = null
            lastCommand = null
            lastQueueUpdateTime = null
            awaitingInitialReady = false
            readySent = false
            seekPending = false
            isBuffering = false
            followingGroupPlayback = true
            groupStateChangeAt = 0L
            positionAtGroupStateChange = 0L
            lastSyncSeekAt = 0L
            readyReportedSinceWaiting = true
            lastWaitingReason = null
            pauseCommandPendingReport = null
            pendingScheduledCommand = null
            selfHealSuppressedAt = 0L
            lastBufferingReportAt = 0L
            lastReportWasBuffering = false
            _groupInfo.value = null
            _groupState.value = null
            _playQueueUpdate.value = null
            _queueItems.value = emptyList()
            stopSyncPolling()
            timeSync.stopPolling()
            startPlaybackFallbackJob?.cancel()
            seekFallbackJob?.cancel()
            bufferingReportJob?.cancel()
            readyStabilityJob?.cancel()
        }

        /**
         * Creates a new group and joins it. The server only auto-joins the creator when they
         * aren't already in another group, so the join is explicit; joining a group this
         * client is already in is a no-op. A [SyncPlayGroupJoinedUpdate] is received once
         * joined.
         */
        suspend fun createGroup(name: String) {
            val group = api.syncPlayApi.syncPlayCreateGroup(NewGroupRequestDto(groupName = name)).content
            api.syncPlayApi.syncPlayJoinGroup(JoinGroupRequestDto(groupId = group.groupId))
        }

        /**
         * Joins the group with the given id. A [SyncPlayGroupJoinedUpdate] is received once joined.
         */
        suspend fun joinGroup(groupId: UUID) {
            api.syncPlayApi.syncPlayJoinGroup(JoinGroupRequestDto(groupId = groupId))
        }

        /**
         * Leaves the current group
         */
        suspend fun leaveGroup() {
            api.syncPlayApi.syncPlayLeaveGroup()
        }

        /**
         * Lists all available groups
         */
        suspend fun getGroups(): List<GroupInfoDto> = api.syncPlayApi.syncPlayGetGroups().content

        // endregion

        // region Player controller

        /**
         * Attaches the given player controller. If there is an active group with a play queue, the
         * queue is loaded into the player.
         */
        fun attachController(controller: SyncPlayPlayerController) {
            this.controller = controller
            if (inGroup) {
                followingGroupPlayback = true
                // Re-enter the ready handshake: the server may be waiting for this client's
                // state (e.g. the client was detached while the group was waiting)
                readyReportedSinceWaiting = false
                lastWaitingReason = null
                pauseCommandPendingReport = null
                scope.launch {
                    runCatching {
                        api.syncPlayApi.syncPlaySetIgnoreWait(IgnoreWaitRequestDto(ignoreWait = false))
                    }.onFailure { Timber.w(it, "Failed to set SyncPlay ignore wait") }
                }
            }
        }

        /**
         * Detaches the current player controller. The group no longer waits for this client.
         */
        fun detachController() {
            if (this.controller == null) return
            this.controller = null
            awaitingInitialReady = false
            readySent = false
            seekPending = false
            isBuffering = false
            readyReportedSinceWaiting = true
            lastWaitingReason = null
            pauseCommandPendingReport = null
            startPlaybackFallbackJob?.cancel()
            seekFallbackJob?.cancel()
            bufferingReportJob?.cancel()
            readyStabilityJob?.cancel()
            if (inGroup) {
                scope.launch {
                    runCatching {
                        api.syncPlayApi.syncPlaySetIgnoreWait(IgnoreWaitRequestDto(ignoreWait = true))
                    }.onFailure { Timber.w(it, "Failed to set SyncPlay ignore wait") }
                }
            }
        }

        /**
         * Called by the player when playback starts (isPlaying became true)
         */
        fun onPlaybackStarted() {
            val controller = controller ?: return
            if (!inGroup || !followingGroupPlayback || !awaitingInitialReady) return
            awaitingInitialReady = false
            readySent = true
            startPlaybackFallbackJob?.cancel()
            scope.launch {
                // Pause locally and notify the server that we're ready
                controller.pause()
                sendReady(controller)
            }
        }

        /**
         * Called by the player when it starts buffering
         */
        fun onPlaybackStateBuffering() {
            val controller = controller ?: return
            if (!inGroup || !followingGroupPlayback || awaitingInitialReady || !readySent) return
            if (isBuffering) return
            if (seekPending) {
                // The buffering belongs to a seek in flight; the seek's own ready reporting
                // (or its fallback) tells the server the player's state once it settles.
                // Reporting the transient buffering would needlessly pull the group into the
                // waiting state
                return
            }
            isBuffering = true
            readyStabilityJob?.cancel()
            val now = System.currentTimeMillis()
            if (now - lastBufferingReportAt < READY_STABILITY_MS && lastReportWasBuffering) {
                // The player flapped back to buffering shortly after a buffering report, with
                // no ready report in between; the group already knows this client is buffering
                return
            }
            if (now < bufferingReportEnabledAt) {
                // The buffering started while reports were suppressed (right after a seek or a
                // resume); report it once the suppression expires, if the player is still
                // buffering. Otherwise a long buffering episode would never be reported and the
                // group would keep running away from this client
                bufferingReportJob?.cancel()
                bufferingReportJob =
                    scope.launch {
                        delay(bufferingReportEnabledAt - now)
                        if (isBuffering && !seekPending) {
                            sendBuffering(controller)
                        }
                    }
            } else {
                scope.launch { sendBuffering(controller) }
            }
        }

        /**
         * Called by the player when it's ready to play
         */
        fun onPlaybackStateReady() {
            val controller = controller ?: return
            if (!inGroup || !followingGroupPlayback) return
            scope.launch {
                bufferingReportJob?.cancel()
                val wasBuffering = isBuffering
                isBuffering = false
                when {
                    seekPending -> {
                        // The seek has settled; report the player's actual state. The group's
                        // state decides whether we should be playing, so don't pause here
                        seekPending = false
                        seekFallbackJob?.cancel()
                        readySent = true
                        sendReady(controller)
                    }

                    // The buffering report was already sent and the player recovered. Wait for
                    // the player to stay ready for a bit: players (especially software
                    // decoders) flap ready/buffering after a seek, and every flap would
                    // ping-pong the group state
                    wasBuffering -> {
                        readyStabilityJob?.cancel()
                        readyStabilityJob =
                            scope.launch {
                                delay(READY_STABILITY_MS)
                                if (!isBuffering) {
                                    sendReady(controller)
                                }
                            }
                    }

                    else -> {
                        // No buffering episode; report if the group is still waiting for this
                        // client (e.g. a command was lost in transit)
                        ensureReadyReported()
                    }
                }
            }
        }

        // endregion

        // region User commands

        /**
         * Requests the group to pause
         */
        fun requestPause() {
            launchRequest { api.syncPlayApi.syncPlayPause() }
        }

        /**
         * Requests the group to resume playback. The server moves the group to the waiting
         * state as soon as the request is processed, waiting for ready reports from all
         * clients, so arm the ready report; it is sent once the waiting state is observed
         */
        fun requestUnpause() {
            readyReportedSinceWaiting = false
            pauseCommandPendingReport = null
            launchRequest { api.syncPlayApi.syncPlayUnpause() }
        }

        /**
         * Requests the group to stop
         */
        fun requestStop() {
            launchRequest { api.syncPlayApi.syncPlayStop() }
        }

        /**
         * Requests the group to seek to the given position. The seek is marked as pending
         * before the request goes out: the waiting state update and the seek command travel
         * in the same websocket burst and the update can be processed first, which would
         * otherwise send a ready report for the stale position. If the command never arrives
         * the fallback reports the current position so the server can correct the client
         * with a targeted seek
         */
        fun requestSeek(positionMs: Long) {
            armSeekFallback()
            launchRequest {
                api.syncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks = positionMs.millisToTicks()))
            }
        }

        /**
         * Requests the group to play the next item
         */
        fun requestNextItem() {
            val playlistItemId = currentPlaylistItemId() ?: return
            launchRequest {
                api.syncPlayApi.syncPlayNextItem(NextItemRequestDto(playlistItemId = playlistItemId))
            }
        }

        /**
         * Requests the group to play the previous item
         */
        fun requestPreviousItem() {
            val playlistItemId = currentPlaylistItemId() ?: return
            launchRequest {
                api.syncPlayApi.syncPlayPreviousItem(PreviousItemRequestDto(playlistItemId = playlistItemId))
            }
        }

        /**
         * Called by the player when the user starts new playback while in a group. Shares the local
         * playlist as the group's queue; all clients (including this one) start playback when the
         * [PlayQueueUpdateReason.NEW_PLAYLIST] update is received.
         */
        fun startLocalPlayback(
            itemIds: List<UUID>,
            startIndex: Int,
            startPositionTicks: Long,
        ) {
            if (!inGroup) return
            selfHealSuppressedAt = System.currentTimeMillis()
            followingGroupPlayback = true
            scope.launch {
                runCatching {
                    api.syncPlayApi.syncPlaySetNewQueue(
                        PlayRequestDto(
                            playingQueue = itemIds,
                            playingItemPosition = startIndex,
                            startPositionTicks = startPositionTicks,
                        )
                    )
                }.onFailure {
                    Timber.w(it, "Failed to set new SyncPlay queue")
                    // The group didn't accept the queue, so play locally as usual
                    scope.launch {
                        delay(1_000)
                        controller?.playPlaylistItemAt(startIndex, startPositionTicks.ticksToMillis())
                    }
                }
            }
        }

        private fun launchRequest(block: suspend () -> Unit) {
            // While the request is in flight and the server's response hasn't arrived yet,
            // the local player state may intentionally diverge from the (stale) group state,
            // so self-healing must stay off
            selfHealSuppressedAt = System.currentTimeMillis()
            scope.launch {
                runCatching { block() }.onFailure { Timber.w(it, "SyncPlay request failed") }
            }
        }

        // endregion

        // region Command processing

        private suspend fun processCommand(command: SendCommand) {
            if (!inGroup) return
            val groupJoinedAt = groupJoinedAt ?: return
            if (command.emittedAt.toEpochMillis() < groupJoinedAt) {
                Timber.v("Ignoring stale SyncPlay command: %s", command.command)
                return
            }
            if (!syncReady) {
                Timber.v("SyncPlay not ready yet, queuing command: %s", command.command)
                queuedCommand = command
                return
            }
            // The server can emit the same unpause twice (e.g. a broadcast plus a targeted
            // re-send to a client that reported ready while playing). Applying it twice can
            // re-seek the player, so ignore duplicates carrying the same anchor
            val previous = lastCommand
            if (command.command == SendCommandType.UNPAUSE &&
                previous?.command == SendCommandType.UNPAUSE &&
                previous.positionTicks == command.positionTicks &&
                abs(command.`when`.toEpochMillis() - previous.`when`.toEpochMillis()) < 1_000L
            ) {
                Timber.v("Ignoring duplicate SyncPlay command: %s", command.command)
                return
            }
            lastCommand = command
            val controller = controller
            if (controller == null) {
                Timber.v("No active player, ignoring SyncPlay command: %s", command.command)
                return
            }
            // Ignore commands for a different item (stop is always applicable)
            val playlistItemId = currentPlaylistItemId()
            if (playlistItemId != null && command.playlistItemId != playlistItemId &&
                command.command != SendCommandType.STOP
            ) {
                Timber.w("Ignoring SyncPlay command for wrong playlist item: %s", command.command)
                return
            }
            Timber.i("Applying SyncPlay command: %s", command.command)
            applyCommand(controller, command)
        }

        private fun applyCommand(
            controller: SyncPlayPlayerController,
            command: SendCommand,
        ) {
            scope.launch {
                val whenLocal = timeSync.remoteToLocal(command.`when`.toEpochMillis())
                val delayMs = whenLocal - System.currentTimeMillis()
                if (delayMs > 0) {
                    Timber.v("Scheduled SyncPlay %s in %d ms", command.command, delayMs)
                    pendingScheduledCommand = command
                    delay(delayMs)
                    if (pendingScheduledCommand === command) {
                        pendingScheduledCommand = null
                    }
                }
                if (controller !== this@SyncPlayManager.controller) return@launch
                when (command.command) {
                    SendCommandType.UNPAUSE -> applyUnpause(controller, command, delayMs <= 0)

                    SendCommandType.PAUSE -> applyPause(controller, command)

                    SendCommandType.STOP -> {
                        controller.stop()
                    }

                    SendCommandType.SEEK -> applySeek(controller, command)
                }
            }
        }

        private suspend fun applyUnpause(
            controller: SyncPlayPlayerController,
            command: SendCommand,
            overdue: Boolean,
        ) {
            val positionTicks = command.positionTicks ?: return
            // The server only sends an unpause as the group resumes; the state update carrying
            // the playing state travels in the same websocket burst and can be lost, so derive
            // the group state from the command to keep the state view (and the UI) correct
            _groupState.value = GroupStateType.PLAYING
            val targetMs =
                if (overdue) {
                    // Group playback already started, estimate the current position
                    estimateCurrentMillis(positionTicks, command.`when`.toEpochMillis())
                } else {
                    positionTicks.ticksToMillis()
                }
            // Only seek if we're noticeably out of position. The command may have arrived a
            // moment late even though the player is already where the group expects it to be,
            // and a redundant seek would re-trigger buffering for no reason
            if (abs(controller.currentPositionMillis() - targetMs) > MIN_DELAY_SKIP_TO_SYNC_MS) {
                Timber.i(
                    "SyncPlay unpause out of position: %d ms -> %d ms",
                    controller.currentPositionMillis(),
                    targetMs,
                )
                controller.seek(targetMs)
            }
            controller.unpause()
            // Let the seek settle before reporting buffering
            bufferingReportEnabledAt = System.currentTimeMillis() + BUFFERING_REPORT_GRACE_MS
        }

        private suspend fun applyPause(
            controller: SyncPlayPlayerController,
            command: SendCommand,
        ) {
            controller.pause()
            // Only seek if we're noticeably out of position. The server re-emits pause
            // commands to clients that are out of step, and a redundant seek would
            // re-trigger buffering for no reason
            val positionTicks = command.positionTicks
            if (positionTicks != null &&
                abs(controller.currentPositionMillis() - positionTicks.ticksToMillis()) >
                MIN_DELAY_SKIP_TO_SYNC_MS
            ) {
                Timber.i(
                    "SyncPlay pause out of position: %d ms -> %d ms",
                    controller.currentPositionMillis(),
                    positionTicks.ticksToMillis(),
                )
                seekToPosition(controller, positionTicks.ticksToMillis())
            }
            // The player is now paused while the group state update is in transit; without a
            // grace the self-heal would take the stale playing state as the truth and resume
            selfHealSuppressedAt = System.currentTimeMillis()
            // The server now waits for this client's ready report. If the waiting state
            // update hasn't been observed yet, remember that this pause is owed a report; it
            // is settled by the state update or the sync poll. Re-emitted pauses (arriving
            // after the waiting state was observed) don't re-arm it
            if (_groupState.value == GroupStateType.PLAYING) {
                // The pause takes the group to the waiting state as soon as it applies; the
                // state update travels in the same websocket burst as the command and can be
                // lost, so derive the state to keep the state view (and the UI) correct. The
                // server then confirms the paused state once every client has reported
                _groupState.value = GroupStateType.WAITING
                pauseCommandPendingReport = command
            }
        }

        private suspend fun applySeek(
            controller: SyncPlayPlayerController,
            command: SendCommand,
        ) {
            val positionTicks = command.positionTicks ?: return
            // The player keeps its current play state through the seek: a seek while the group
            // is playing keeps playing, a seek while the group is paused stays paused
            seekToPosition(controller, positionTicks.ticksToMillis())
        }

        /**
         * Marks a seek as in flight and waits for the player's ready event to report the
         * group. If the player doesn't report ready in time (or the seek command never
         * arrives), reports ready anyway so the group doesn't stay waiting on this client
         */
        private fun armSeekFallback() {
            seekPending = true
            seekFallbackJob?.cancel()
            seekFallbackJob =
                scope.launch {
                    delay(SEEK_READY_FALLBACK_MS)
                    if (seekPending) {
                        seekPending = false
                        val controller = controller
                        if (controller == null) return@launch
                        Timber.w("Timed out waiting for player ready after seek")
                        readySent = true
                        isBuffering = false
                        sendReady(controller)
                    }
                }
        }

        private suspend fun seekToPosition(controller: SyncPlayPlayerController, positionMs: Long) {
            armSeekFallback()
            controller.seek(positionMs)
        }

        /**
         * Reports this client's current state if the server is waiting for a ready report from
         * it. The server accepts the report if the position is in sync, or corrects the client
         * with a targeted seek command if it isn't (e.g. the command that started the wait was
         * lost in transit).
         */
        private suspend fun ensureReadyReported() {
            val controller = controller ?: return
            if (!inGroup || !followingGroupPlayback) return
            if (!readySent || awaitingInitialReady || seekPending || isBuffering) return
            val groupState = _groupState.value
            if (groupState != GroupStateType.PLAYING && groupState != GroupStateType.WAITING) return
            if (readyReportedSinceWaiting && pauseCommandPendingReport == null) return
            Timber.i(
                "SyncPlay group waiting for ready, reporting at %d ms",
                controller.currentPositionMillis(),
            )
            sendReady(controller)
        }

        /**
         * Keeps the local playback position in sync with the group's estimated position
         */
        private fun startSyncPolling() {
            if (syncPollJob?.isActive == true) return
            syncPollJob =
                scope.launch {
                    while (isActive) {
                        delay(SYNC_POLL_INTERVAL_MS)
                        syncPlaybackTime()
                    }
                }
        }

        private fun stopSyncPolling() {
            syncPollJob?.cancel()
            syncPollJob = null
        }

        private suspend fun syncPlaybackTime() {
            if (!inGroup || !followingGroupPlayback) return
            val controller = controller ?: return
            // Safety net for ready reports that were owed but never sent (e.g. a command was
            // lost in transit, or a previous report failed)
            ensureReadyReported()
            // Self-heal: the group expects this client to be playing but it isn't (e.g. the
            // unpause command was lost in transit), so resume playback
            val groupState = _groupState.value
            val groupExpectsPlaying = groupState == GroupStateType.PLAYING ||
                (groupState == GroupStateType.WAITING &&
                    lastCommand?.command == SendCommandType.UNPAUSE)
            val now = System.currentTimeMillis()
            if (groupExpectsPlaying &&
                pendingScheduledCommand == null &&
                now - selfHealSuppressedAt >= SELF_HEAL_GRACE_MS &&
                !awaitingInitialReady && readySent && !isBuffering && !controller.isPlaying()
            ) {
                Timber.i("SyncPlay group expects playback but the player is not playing, resuming")
                controller.unpause()
                bufferingReportEnabledAt = now + BUFFERING_REPORT_GRACE_MS
            }
            // Self-heal: the group is paused (fully, or waiting after a pause) but this
            // client is still playing (e.g. the pause command was lost in transit while
            // the paused state update survived), so pause the player. The position drift
            // is corrected when the group resumes, since the unpause command seeks the
            // client back to the group position
            val groupExpectsPaused = groupState == GroupStateType.PAUSED ||
                (groupState == GroupStateType.WAITING &&
                    lastCommand?.command == SendCommandType.PAUSE)
            if (groupExpectsPaused &&
                pendingScheduledCommand == null &&
                !seekPending &&
                now - selfHealSuppressedAt >= SELF_HEAL_GRACE_MS &&
                !awaitingInitialReady &&
                controller.isPlaying()
            ) {
                Timber.i("SyncPlay group is paused but the player is playing, pausing")
                controller.pause()
            }
            if (groupState != GroupStateType.PLAYING) return
            val command = lastCommand ?: return
            if (command.command != SendCommandType.UNPAUSE && command.command != SendCommandType.SEEK) return
            if (isBuffering || awaitingInitialReady || !controller.isPlaying()) return
            if (currentPlaylistItemId() != command.playlistItemId) return

            val whenLocal = timeSync.remoteToLocal(command.`when`.toEpochMillis())
            // The group hasn't resumed yet; the command application will position the player
            if (now < whenLocal) return

            // The command carries the server's model of the group position: frozen at
            // positionTicks until the command's `when`, then advancing at normal speed. It is
            // authoritative for the resume itself. The observed resume transition, on the
            // other hand, happens before the command takes effect (the state update is sent
            // early) while this client's player is still paused or seeking, so its position
            // is stale and extrapolating from it drifts the group position. Only trust the
            // observed transition when it clearly postdates the command, which means the
            // command is stale (e.g. it was lost in transit and the player resumed later on
            // its own, possibly after the group waited)
            val anchorPositionMs: Long
            val anchorTime: Long
            if (groupStateChangeAt > whenLocal + RESUME_ANCHOR_TOLERANCE_MS) {
                anchorPositionMs = positionAtGroupStateChange
                anchorTime = groupStateChangeAt
            } else {
                anchorPositionMs = (command.positionTicks ?: 0L).ticksToMillis()
                anchorTime = whenLocal
            }
            val serverPositionMs = (anchorPositionMs + (now - anchorTime)).coerceAtLeast(0L)
            val diffMs = serverPositionMs - controller.currentPositionMillis()
            if (abs(diffMs) >= MIN_DELAY_SKIP_TO_SYNC_MS && now - lastSyncSeekAt >= SYNC_SEEK_COOLDOWN_MS) {
                Timber.i("SyncPlay SkipToSync: diff %d ms", diffMs)
                lastSyncSeekAt = now
                controller.seek(serverPositionMs)
                bufferingReportEnabledAt = now + BUFFERING_REPORT_GRACE_MS
            }
        }

        /**
         * Estimates the current playback position (in local milliseconds) for a position that was
         * valid at the given remote time
         */
        private fun estimateCurrentMillis(
            positionTicks: Long,
            whenMillis: Long,
        ): Long {
            val remoteNow = timeSync.localToRemote(System.currentTimeMillis())
            return (positionTicks.ticksToMillis() + (remoteNow - whenMillis)).coerceAtLeast(0)
        }

        // endregion

        // region Play queue processing

        private suspend fun processPlayQueueUpdate(update: PlayQueueUpdate) {
            val lastUpdate = update.lastUpdate.toEpochMillis()
            val previousUpdateTime = lastQueueUpdateTime
            if (previousUpdateTime != null && lastUpdate <= previousUpdateTime) {
                Timber.v("Ignoring old SyncPlay queue update: %s", update.reason)
                return
            }
            Timber.i(
                "SyncPlay queue update: %s (%d items, playing index %d)",
                update.reason,
                update.playlist.size,
                update.playingItemIndex,
            )
            val previousPlayingItemId = currentPlaylistItemId()
            val itemIds = update.playlist.map { it.itemId }
            lastQueueUpdateTime = lastUpdate
            _playQueueUpdate.value = update

            if (itemIds.isEmpty()) {
                _queueItems.value = emptyList()
                return
            }

            // Fetch the full items for the queue
            val items =
                runCatching {
                    api.libraryApi.getItems(
                        ids = itemIds,
                        fields = SYNC_QUEUE_ITEM_FIELDS,
                    ).content.items
                }.getOrElse {
                    Timber.w(it, "Failed to fetch SyncPlay queue items")
                    return
                }
            if (lastQueueUpdateTime != lastUpdate) {
                // A newer update was applied while fetching
                return
            }
            _queueItems.value = items.map { BaseItem(it) }

            val controller = controller
            if (controller == null || !followingGroupPlayback) return

            when (update.reason) {
                PlayQueueUpdateReason.NEW_PLAYLIST -> {
                    startPlayback(controller, update, previousUpdateTime)
                }

                PlayQueueUpdateReason.NEXT_ITEM,
                PlayQueueUpdateReason.PREVIOUS_ITEM,
                PlayQueueUpdateReason.SET_CURRENT_ITEM,
                -> {
                    playCurrentQueueItem(controller, update)
                }

                PlayQueueUpdateReason.REMOVE_ITEMS -> {
                    // Only reload if the playing item changed
                    val currentPlayingItemId = currentPlaylistItemId()
                    if (previousPlayingItemId != null && previousPlayingItemId != currentPlayingItemId) {
                        playCurrentQueueItem(controller, update)
                    } else {
                        controller.updateSyncPlayQueue(_queueItems.value, update.playingItemIndex)
                    }
                }

                PlayQueueUpdateReason.MOVE_ITEM,
                PlayQueueUpdateReason.QUEUE,
                PlayQueueUpdateReason.QUEUE_NEXT,
                PlayQueueUpdateReason.REPEAT_MODE,
                PlayQueueUpdateReason.SHUFFLE_MODE,
                -> {
                    // Queue order/mode changed, but the playing item didn't
                    controller.updateSyncPlayQueue(_queueItems.value, update.playingItemIndex)
                }

                else -> {
                    Timber.w("Unknown SyncPlay queue update reason: %s", update.reason)
                }
            }
        }

        private suspend fun startPlayback(
            controller: SyncPlayPlayerController,
            update: PlayQueueUpdate,
            previousUpdateTime: Long?,
        ) {
            controller.updateSyncPlayQueue(_queueItems.value, update.playingItemIndex)
            val command = lastCommand
            val startPositionMs =
                if (command != null && previousUpdateTime != null &&
                    command.emittedAt.toEpochMillis() >= previousUpdateTime
                ) {
                    // Prefer the last playback command, it's more recent
                    estimateCurrentMillis(command.positionTicks ?: 0, command.`when`.toEpochMillis())
                } else {
                    estimateCurrentMillis(update.startPositionTicks, update.lastUpdate.toEpochMillis())
                }
            playItem(controller, update.playingItemIndex, startPositionMs)
        }

        private suspend fun playCurrentQueueItem(
            controller: SyncPlayPlayerController,
            update: PlayQueueUpdate,
        ) {
            controller.updateSyncPlayQueue(_queueItems.value, update.playingItemIndex)
            // The server resets the position to 0 on item changes
            val startPositionMs = update.startPositionTicks.ticksToMillis()
            playItem(controller, update.playingItemIndex, startPositionMs)
        }

        private suspend fun playItem(
            controller: SyncPlayPlayerController,
            index: Int,
            positionMs: Long,
        ) {
            Timber.i("Starting SyncPlay playback of item %d at %d ms", index, positionMs)
            awaitingInitialReady = true
            readySent = false
            isBuffering = false
            seekPending = false
            readyReportedSinceWaiting = false
            lastWaitingReason = null
            pauseCommandPendingReport = null
            lastBufferingReportAt = 0L
            lastReportWasBuffering = false
            readyStabilityJob?.cancel()
            startPlaybackFallbackJob?.cancel()
            startPlaybackFallbackJob =
                scope.launch {
                    // If playback never starts (e.g. the player errored), report ready anyway so the
                    // group doesn't stay waiting on this client
                    delay(START_PLAYBACK_FALLBACK_MS)
                    if (awaitingInitialReady) {
                        Timber.w("Timed out waiting for SyncPlay playback to start")
                        awaitingInitialReady = false
                        readySent = true
                        controller.pause()
                        sendReady(controller)
                    }
                }
            controller.playPlaylistItemAt(index, positionMs)
        }

        /**
         * Gets the playlist item id of the group's currently playing item, or null
         */
        private fun currentPlaylistItemId(): UUID? {
            val update = _playQueueUpdate.value ?: return null
            val index = update.playingItemIndex
            return update.playlist.getOrNull(index)?.playlistItemId
        }

        // endregion

        // region Ready / buffering

        private suspend fun sendReady(controller: SyncPlayPlayerController) {
            val playlistItemId = currentPlaylistItemId() ?: return
            runCatching {
                api.syncPlayApi.syncPlayReady(
                    ReadyRequestDto(
                        `when` = timeSync.localToRemote(System.currentTimeMillis()).toDateTime(),
                        positionTicks = controller.currentPositionMillis().millisToTicks(),
                        isPlaying = controller.isPlaying(),
                        playlistItemId = playlistItemId,
                    )
                )
            }.onSuccess {
                readyReportedSinceWaiting = true
                pauseCommandPendingReport = null
                lastReportWasBuffering = false
            }.onFailure { Timber.w(it, "Failed to send SyncPlay ready") }
        }

        private suspend fun sendBuffering(controller: SyncPlayPlayerController) {
            val playlistItemId = currentPlaylistItemId() ?: return
            runCatching {
                api.syncPlayApi.syncPlayBuffering(
                    BufferRequestDto(
                        `when` = timeSync.localToRemote(System.currentTimeMillis()).toDateTime(),
                        positionTicks = controller.currentPositionMillis().millisToTicks(),
                        isPlaying = controller.isPlaying(),
                        playlistItemId = playlistItemId,
                    )
                )
            }.onSuccess {
                lastBufferingReportAt = System.currentTimeMillis()
                lastReportWasBuffering = true
            }.onFailure {
                Timber.w(it, "Failed to send SyncPlay buffering")
                // The report didn't reach the server, so it must be retried on the next state
                // change
                lastBufferingReportAt = 0L
            }
        }

        // endregion
    }
