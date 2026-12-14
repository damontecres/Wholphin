package com.github.damontecres.wholphin.services.syncplay

import android.content.Context
import android.widget.Toast
import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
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
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val preferencesDataStore: DataStore<AppPreferences>,
        private val serverRepository: ServerRepository,
        private val navigationManager: NavigationManager,
    ) {
        companion object {
            // Sync tuning (web client defaults)
            private const val MIN_DELAY_SKIP_TO_SYNC_MS = 400L
            private const val SYNC_POLL_INTERVAL_MS = 1_000L
            private const val START_PLAYBACK_FALLBACK_MS = 10_000L
            private const val SEEK_READY_FALLBACK_MS = 5_000L
            private const val BUFFERING_REPORT_GRACE_MS = 1_500L

            // The player is considered to have rendered a seek target once its content
            // position (the last rendered frame) is within this distance of the target
            private const val SEEK_SETTLE_TOLERANCE_MS = 1_000L

            // Extra times the seek ready fallback re-arms while the seek is still in
            // flight (slow decoders take several seconds per seek), before reporting
            // anyway
            private const val SEEK_FALLBACK_MAX_REARMS = 3

            // Consecutive sync polls (one per second) that observe a waiting-unpause the
            // group can't leave on its own (e.g. a web client with a stuck buffering
            // flag) before this client re-requests the unpause, which force-starts the
            // group playback
            private const val UNPAUSE_FORCE_START_POLLS = 8

            // Rapid successive seek requests (e.g. scrubbing the timeline) are coalesced
            // into a single seek to the latest position: each seek starts a new waiting
            // period on the server that the other clients have to re-seek through
            private const val SEEK_REQUEST_COALESCE_MS = 1_500L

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

            // How long a SkipToSync correction seek is treated as in flight. While it is, no
            // other correction seek is issued: the group keeps advancing at 1x while the
            // player catches up, so an immediate re-seek would always land behind again and
            // loop forever. The window covers the full seek latency plus
            // SEEK_READY_FALLBACK_MS; a stale marker that outlives it (a missed ready
            // event) is cleared and seeking resumes
            private const val SEEK_LATENCY_MAX_MS = 10_000L

            // The observed resume transition is only trusted as a position anchor when it
            // happened after the last command's `when` by at least this much, i.e. the
            // command's position model is stale (the command was lost and the client resumed
            // later on its own)
            private const val RESUME_ANCHOR_TOLERANCE_MS = 1_000L

            // How far before an item's end a client may start playback. A late joiner whose
            // group's position was frozen at (or beyond) the item's end would otherwise start
            // on the very last frame, from which the player immediately reports end of media
            private const val QUEUE_START_MARGIN_MS = 1_000L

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

        // Id of the item the manager opened the playback page for when joining a group that
        // already has media. Consumed by [startLocalPlayback] so the join follows the group's
        // existing queue instead of replacing it. Null when no such navigation is pending
        @Volatile
        private var joinPlaybackItem: UUID? = null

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

        // The latest position requested during the seek coalescing window. The seek request
        // goes out once the requests have been quiet for SEEK_REQUEST_COALESCE_MS, so a
        // scrub gesture is a single seek to the final position
        @Volatile
        private var coalescedSeekPosition: Long? = null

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

        // Local time when the last SkipToSync correction seek was issued; non-zero while
        // that seek is treated as in flight (see SEEK_LATENCY_MAX_MS)
        @Volatile
        private var syncSeekIssuedAt = 0L

        // Local time when the player entered buffering while the last SkipToSync seek was
        // in flight; together with syncSeekIssuedAt it attributes the ready event's
        // latency to that seek
        @Volatile
        private var syncSeekBufferingAt = 0L

        // Exponential moving average of the observed SkipToSync seek latencies (ready
        // event time minus seek issue time). It persists across groups and detach: it is
        // a property of this device's decoder, not of the current group
        @Volatile
        private var seekLatencyEstimateMs = 0L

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

        // The target of the seek in flight, set when a local seek is issued and cleared
        // once the player has rendered it (or the seek fallback has reported). A non-null
        // value distinguishes a slow seek (a local seek was issued; media3's current
        // position returns the target while the seek is still pending) from a lost seek
        // command (no local seek was issued; the player is at its old position)
        @Volatile
        private var pendingSeekTargetMs: Long? = null

        // How many times the seek ready fallback has re-armed for the current seek
        @Volatile
        private var seekFallbackRearms = 0

        // Whether the unpause force-start (a re-requested unpause that makes the server
        // start the group ignoring not-ready sessions) has been sent for the current
        // waiting phase
        @Volatile
        private var unpauseForceStartRequested = false

        // Consecutive sync polls that have observed a waiting-unpause the group can't
        // leave on its own since this client last reported ready for the current waiting
        // phase
        @Volatile
        private var stuckUnpausePolls = 0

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

        // Whether a ready report is currently in flight (the API call is async; a report
        // cancelled mid-flight must not count as sent, and the state updates must belong
        // to a report that actually went out)
        @Volatile
        private var readyReportInFlight = false

        // Whether a buffering report is currently in flight
        @Volatile
        private var bufferingReportInFlight = false

        private var subscribeJob: Job? = null
        private var syncPollJob: Job? = null
        private var pendingCommandJob: Job? = null
        private var seekFallbackJob: Job? = null
        private var seekCoalesceJob: Job? = null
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
                    // Match the web client, which toasts the user when a client joins
                    showToast(context, context.getString(R.string.syncplay_user_joined, update.data), Toast.LENGTH_SHORT)
                }

                is SyncPlayUserLeftUpdate -> {
                    Timber.i("User left SyncPlay group: %s", update.data)
                    _groupInfo.update {
                        it?.copy(participants = it.participants.filter { name -> name != update.data })
                    }
                    // Match the web client, which toasts the user when a client leaves
                    showToast(context, context.getString(R.string.syncplay_user_left, update.data), Toast.LENGTH_SHORT)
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
                        // The group position is frozen while the group waits, so the player
                        // must be paused: media3 keeps playWhenReady across seeks and
                        // buffering episodes, so a player that isn't paused auto-resumes
                        // after a seek's buffering, runs ahead of the frozen position, and
                        // the resume command finds it out of position and seeks it backwards
                        // in a loop. The resume comes from the unpause command, which also
                        // resumes the player. A waiting group that is about to resume (an
                        // unpause command is scheduled for the future) is left alone, and
                        // the initial handshake owns the player until it has reported ready
                        if (!awaitingInitialReady &&
                            pendingScheduledCommand?.command != SendCommandType.UNPAUSE
                        ) {
                            Timber.v("SyncPlay group is waiting, pausing the player")
                            controller?.pause()
                        }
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
                            stuckUnpausePolls = 0
                            unpauseForceStartRequested = false
                        }
                        if (update.data.reason == PlaybackRequestType.SEEK && !seekPending) {
                            // The seek command travels in the same websocket burst as this
                            // update, so it can arrive later, or be lost. Until a local
                            // seek is applied, the player is at its old position; a ready
                            // report now would freeze the group at the wrong position, and
                            // the server's corrective seek would interrupt the in-flight
                            // seek. The seek's fallback reports the player's state once
                            // the seek settles, or reports the old position if the command
                            // was lost, so the server can correct this client
                            //
                            // A seek that is already in flight keeps its own fallback: the
                            // server re-broadcasts the waiting state on every report from
                            // the other clients, and re-arming on each re-broadcast would
                            // restart the timer and the re-arm budget, pushing the report
                            // out indefinitely
                            armSeekFallback()
                        }
                        // Re-report the current state so the server can correct the position
                        // if needed. This also runs when the waiting state was already
                        // derived from an applied command, which settles the report the
                        // command owes without waiting for the next sync poll
                        scope.launch { ensureReadyReported() }
                    } else {
                        lastWaitingReason = null
                        stuckUnpausePolls = 0
                        unpauseForceStartRequested = false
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
            joinPlaybackItem = null
            followingGroupPlayback = true
            groupStateChangeAt = 0L
            positionAtGroupStateChange = 0L
            lastSyncSeekAt = 0L
            readyReportedSinceWaiting = false
            lastWaitingReason = null
            pauseCommandPendingReport = null
            pendingScheduledCommand = null
            pendingSeekTargetMs = null
            seekFallbackRearms = 0
            stuckUnpausePolls = 0
            unpauseForceStartRequested = false
            selfHealSuppressedAt = 0L
            lastBufferingReportAt = 0L
            lastReportWasBuffering = false
            pendingCommandJob?.cancel()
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
            joinPlaybackItem = null
            awaitingInitialReady = false
            readySent = false
            seekPending = false
            isBuffering = false
            followingGroupPlayback = true
            groupStateChangeAt = 0L
            positionAtGroupStateChange = 0L
            lastSyncSeekAt = 0L
            syncSeekIssuedAt = 0L
            syncSeekBufferingAt = 0L
            readyReportedSinceWaiting = true
            lastWaitingReason = null
            pauseCommandPendingReport = null
            pendingScheduledCommand = null
            pendingSeekTargetMs = null
            seekFallbackRearms = 0
            stuckUnpausePolls = 0
            unpauseForceStartRequested = false
            selfHealSuppressedAt = 0L
            lastBufferingReportAt = 0L
            lastReportWasBuffering = false
            _groupInfo.value = null
            _groupState.value = null
            _playQueueUpdate.value = null
            _queueItems.value = emptyList()
            stopSyncPolling()
            timeSync.stopPolling()
            pendingCommandJob?.cancel()
            startPlaybackFallbackJob?.cancel()
            seekFallbackJob?.cancel()
            seekCoalesceJob?.cancel()
            coalescedSeekPosition = null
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
         * Attaches the given player controller as the group's player. If in a group, re-enters the
         * ready handshake: the server may be waiting for this client's state (e.g. the client was
         * detached while the group was waiting). Group-driven playback itself starts from the
         * group's queue update or when local playback is started ([startLocalPlayback]).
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
            pendingSeekTargetMs = null
            syncSeekIssuedAt = 0L
            syncSeekBufferingAt = 0L
            seekFallbackRearms = 0
            stuckUnpausePolls = 0
            unpauseForceStartRequested = false
            pendingCommandJob?.cancel()
            startPlaybackFallbackJob?.cancel()
            seekFallbackJob?.cancel()
            seekCoalesceJob?.cancel()
            coalescedSeekPosition = null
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
                dispatchReady(controller)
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
            if (syncSeekIssuedAt != 0L) {
                // This buffering episode belongs to a SkipToSync correction seek that is
                // still in flight; the ready event attributes its latency to that seek
                // (a group seek command cannot reach here, it returns above)
                syncSeekBufferingAt = now
            }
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
                            // Detached: this job is cancelled on the next state change, and
                            // the report must not die with it
                            dispatchBuffering(controller)
                        }
                    }
            } else {
                dispatchBuffering(controller)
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
                // The group is waiting, so the player must be paused. media3 keeps
                // playWhenReady across seeks and buffering episodes, so a player that
                // settled while the group was waiting would otherwise auto-resume, run
                // ahead of the frozen group position, and make the resume command seek it
                // backwards in a loop. The waiting-state update pauses the player too, but
                // it can arrive after the player has already resumed; pausing here also
                // makes the ready report below carry isPlaying=false, which is what the
                // server expects from a waiting client
                if (_groupState.value == GroupStateType.WAITING &&
                    pendingScheduledCommand?.command != SendCommandType.UNPAUSE &&
                    controller.isPlaying()
                ) {
                    Timber.i("SyncPlay player became ready while the group is waiting, pausing")
                    controller.pause()
                }
                // Attribute this ready event to the SkipToSync seek that preceded it, if
                // there is one: the time from seek issue to ready is this device's seek
                // latency, which SkipToSync compensates for on its next correction. A
                // fast seek (no buffering episode) just clears the marker
                val issuedAt = syncSeekIssuedAt
                val bufferingAt = syncSeekBufferingAt
                syncSeekIssuedAt = 0L
                syncSeekBufferingAt = 0L
                if (issuedAt != 0L && bufferingAt != 0L) {
                    val seekLatencyMs =
                        (System.currentTimeMillis() - issuedAt).coerceIn(0L, SEEK_LATENCY_MAX_MS)
                    seekLatencyEstimateMs =
                        ((seekLatencyEstimateMs + seekLatencyMs) / 2).coerceIn(0L, SEEK_LATENCY_MAX_MS)
                }
                val wasBuffering = isBuffering
                isBuffering = false
                when {
                    seekPending -> {
                        // The seek has settled; report the player's actual state. The group's
                        // state decides whether we should be playing: a waiting group paused
                        // the player above, otherwise it keeps playing
                        seekPending = false
                        seekFallbackJob?.cancel()
                        pendingSeekTargetMs = null
                        readySent = true
                        dispatchReady(controller)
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
                                    // Detached: this job is cancelled on the next state
                                    // change, and the report must not die with it
                                    dispatchReady(controller)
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
         * Requests the group to seek to the given position. Rapid successive requests (e.g.
         * scrubbing the timeline) are coalesced: the latest position wins and the seek goes
         * out once the requests have been quiet, so a scrub gesture is a single seek that
         * starts a single waiting period for the group.
         *
         * The seek is marked as pending when the request goes out: the waiting state update
         * and the seek command travel in the same websocket burst and the update can be
         * processed first, which would otherwise send a ready report for the stale position.
         * If the command never arrives the fallback reports the current position so the
         * server can correct the client with a targeted seek
         */
        fun requestSeek(positionMs: Long) {
            coalescedSeekPosition = positionMs
            seekCoalesceJob?.cancel()
            seekCoalesceJob =
                scope.launch {
                    delay(SEEK_REQUEST_COALESCE_MS)
                    val position = coalescedSeekPosition ?: return@launch
                    coalescedSeekPosition = null
                    armSeekFallback()
                    launchRequest {
                        api.syncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks = position.millisToTicks()))
                    }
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
         *
         * When this playback was opened by the manager to join a group that already has media (see
         * [processPlayQueueUpdate]), the group's existing queue is followed instead of being
         * replaced by the local playlist.
         */
        fun startLocalPlayback(
            itemIds: List<UUID>,
            startIndex: Int,
            startPositionTicks: Long,
        ) {
            if (!inGroup) return
            selfHealSuppressedAt = System.currentTimeMillis()
            followingGroupPlayback = true
            // A join navigation is pending for the item this playback is starting: start from
            // the group's existing queue instead of replacing it with the local playlist
            val joinItem = joinPlaybackItem
            if (joinItem != null && itemIds.getOrNull(startIndex) == joinItem) {
                joinPlaybackItem = null
                scope.launch {
                    val controller = controller
                    val update = _playQueueUpdate.value
                    if (controller != null && update != null) {
                        startPlayback(controller, update, lastQueueUpdateTime)
                    }
                }
                return
            }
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
            pendingCommandJob?.cancel()
            pendingCommandJob =
                scope.launch {
                    val whenLocal = timeSync.remoteToLocal(command.`when`.toEpochMillis())
                    val delayMs = whenLocal - System.currentTimeMillis()
                    if (delayMs > 0) {
                        Timber.v("Scheduled SyncPlay %s in %d ms", command.command, delayMs)
                        pendingScheduledCommand = command
                        try {
                            delay(delayMs)
                        } finally {
                            if (pendingScheduledCommand === command) {
                                pendingScheduledCommand = null
                            }
                        }
                    }
                    // The player may have been detached (or the group left) while the
                    // command was scheduled
                    if (controller !== this@SyncPlayManager.controller || !inGroup) return@launch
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
                // Not a SkipToSync correction seek; drop a stale marker from a previous
                // correction so it doesn't suppress the next one
                syncSeekIssuedAt = 0L
                syncSeekBufferingAt = 0L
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
            seekFallbackRearms = 0
            seekFallbackJob?.cancel()
            seekFallbackJob = scope.launch { seekFallbackTick() }
        }

        /**
         * The seek fallback: once the player should have rendered the seek target, report
         * the player's state so the group doesn't stay waiting on this client.
         *
         * The report must reflect what the player is actually showing, because the server
         * trusts it: media3's current position returns the seek target while a seek is
         * still pending, so reporting it would make the timestamps match while the frames
         * are still stale. The content position (the last rendered frame) is the truth:
         * if it is at the target the seek settled and the report is accepted; if it
         * isn't, the seek is still in flight (re-arm, bounded) or was never applied
         * (the command was lost; report the old position so the server sends a targeted
         * corrective seek)
         */
        private suspend fun seekFallbackTick() {
            delay(SEEK_READY_FALLBACK_MS)
            if (!seekPending) return
            val controller = controller
            if (controller == null) {
                seekPending = false
                return
            }
            val targetMs = pendingSeekTargetMs
            if (targetMs != null) {
                // A local seek was issued; the content position (the last rendered frame)
                // tells whether it has settled
                val contentMs = controller.contentPositionMillis()
                if (abs(contentMs - targetMs) <= SEEK_SETTLE_TOLERANCE_MS) {
                    // The seek settled; the content position is at the target
                    seekPending = false
                    pendingSeekTargetMs = null
                    readySent = true
                    isBuffering = false
                    Timber.w("Player ready after seek, reporting at %d ms", contentMs)
                    // Detached: this job is re-armed and cancelled by the next seek
                    dispatchReady(controller, contentMs)
                    return
                }
                if (seekFallbackRearms < SEEK_FALLBACK_MAX_REARMS) {
                    // The player hasn't rendered the target yet (slow decoders take
                    // several seconds per seek); wait a bit longer
                    seekFallbackRearms++
                    Timber.w("Player still seeking after %d ms, re-arming the ready fallback", SEEK_READY_FALLBACK_MS)
                    seekFallbackJob = scope.launch { seekFallbackTick() }
                    return
                }
                // The seek budget is exhausted; report the last rendered frame, the server
                // corrects the position if it is off
                seekPending = false
                pendingSeekTargetMs = null
                readySent = true
                isBuffering = false
                Timber.w("Timed out waiting for player ready after seek, reporting at %d ms", contentMs)
                // Detached: this job is re-armed and cancelled by the next seek
                dispatchReady(controller, contentMs)
                return
            }
            // No local seek was issued: the seek command was lost in transit and the
            // player is at its old position. Report it so the server sends a targeted
            // corrective seek instead of waiting for the timeout
            seekPending = false
            pendingSeekTargetMs = null
            readySent = true
            isBuffering = false
            Timber.w("No seek in flight, reporting current position %d ms", controller.currentPositionMillis())
            // Detached: this job is re-armed and cancelled by the next seek
            dispatchReady(controller)
        }

        private suspend fun seekToPosition(controller: SyncPlayPlayerController, positionMs: Long) {
            armSeekFallback()
            pendingSeekTargetMs = positionMs
            // A group seek command is not a SkipToSync correction seek; drop a stale
            // marker from a previous correction so it doesn't suppress the next one
            syncSeekIssuedAt = 0L
            syncSeekBufferingAt = 0L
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
            dispatchReady(controller)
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
            // unpause command was lost in transit), so resume playback. A waiting group is
            // never treated as expecting playback: the group position is frozen while the
            // group waits, so a playing client runs ahead of it, and the resume comes from
            // the unpause command (or the force-start re-request below)
            val groupState = _groupState.value
            val groupExpectsPlaying = groupState == GroupStateType.PLAYING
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
            // Self-heal: the group is paused or waiting, but this client is still playing
            // (e.g. the pause command was lost in transit while the paused state update
            // survived, or the player auto-resumed after a seek while the group was
            // waiting), so pause the player. The position drift is corrected when the
            // group resumes, since the unpause command seeks the client back to the group
            // position. A waiting group that is about to resume (an unpause command is
            // scheduled for the future) expects the player to resume on schedule, so it is
            // left alone
            val groupExpectsPaused = groupState == GroupStateType.PAUSED ||
                (groupState == GroupStateType.WAITING &&
                    pendingScheduledCommand?.command != SendCommandType.UNPAUSE)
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
            // The group is waiting for an unpause and this client has already reported
            // ready in position, but the wait can't end: another client never reports
            // ready (a web client never reports ready for a paused video, so a stale
            // buffering flag sticks). The server force-starts the group on a duplicate
            // unpause request, ignoring sessions that are not ready, so re-request it
            // once the wait has been stuck for a few polls
            if (groupState == GroupStateType.WAITING &&
                lastWaitingReason == PlaybackRequestType.UNPAUSE &&
                readySent &&
                !awaitingInitialReady &&
                !isBuffering &&
                readyReportedSinceWaiting &&
                pauseCommandPendingReport == null &&
                !unpauseForceStartRequested
            ) {
                stuckUnpausePolls++
                if (stuckUnpausePolls >= UNPAUSE_FORCE_START_POLLS) {
                    unpauseForceStartRequested = true
                    Timber.i("SyncPlay group is stuck waiting for an unpause, re-requesting it")
                    launchRequest { api.syncPlayApi.syncPlayUnpause() }
                }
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
                val seekInFlight =
                    syncSeekIssuedAt != 0L && now - syncSeekIssuedAt < SEEK_LATENCY_MAX_MS
                if (seekInFlight) {
                    // The previous correction seek is still catching up; the group advances
                    // at 1x during the seek, so seeking again now would only land behind
                    // again
                    Timber.v(
                        "SyncPlay SkipToSync suppressed, previous seek in flight since %d ms ago",
                        now - syncSeekIssuedAt,
                    )
                } else {
                    // A stale marker outlived the in-flight window (a missed ready event);
                    // clear it and proceed
                    if (syncSeekIssuedAt != 0L) {
                        syncSeekIssuedAt = 0L
                        syncSeekBufferingAt = 0L
                    }
                    // Compensate for this device's observed seek latency: the group will
                    // have advanced by about that much again by the time the seek lands
                    val targetMs = serverPositionMs + seekLatencyEstimateMs
                    Timber.i(
                        "SyncPlay SkipToSync: diff %d ms, seeking to %d ms (latency est. %d ms)",
                        diffMs,
                        targetMs,
                        seekLatencyEstimateMs,
                    )
                    lastSyncSeekAt = now
                    syncSeekIssuedAt = now
                    controller.seek(targetMs)
                    bufferingReportEnabledAt = now + BUFFERING_REPORT_GRACE_MS
                }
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

        /**
         * Computes the start position (in local milliseconds) for a play queue position.
         *
         * The server already advances the position by the time elapsed since the group's last
         * activity before sending a play queue update, and the update's lastUpdate refers to
         * the last *playlist* change, which can be arbitrarily old for an idle group (a
         * session that joins a group whose media has sat paused for hours). Advancing the
         * position by now - lastUpdate on top of that would overshoot the item's end, so the
         * position is used as-is. It is clamped to the item's runtime so playback never
         * starts beyond the item's end
         */
        private fun queueStartPositionMs(
            startPositionTicks: Long,
            item: BaseItem?,
        ): Long {
            val positionMs = startPositionTicks.ticksToMillis().coerceAtLeast(0)
            val runtimeMs = item?.data?.runTimeTicks?.ticksToMillis() ?: return positionMs
            return positionMs.coerceAtMost(maxOf(0L, runtimeMs - QUEUE_START_MARGIN_MS))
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
            if (controller == null) {
                // No local player is attached. The server sends the group's queue to a session
                // that joins a group which already has media, so this is a late joiner: open
                // the playback page with the group's current item. When the player attaches and
                // [startLocalPlayback] runs, playback starts from the group's queue (following
                // it instead of replacing it) and the ready handshake pulls the group out of
                // its waiting state
                if (inGroup && update.reason == PlayQueueUpdateReason.NEW_PLAYLIST) {
                    val item = _queueItems.value.getOrNull(update.playingItemIndex)
                    if (item != null) {
                        val startPositionMs = queueStartPositionMs(update.startPositionTicks, item)
                        Timber.i(
                            "Joining SyncPlay group with existing media, opening playback of %s at %d ms",
                            item.id,
                            startPositionMs,
                        )
                        joinPlaybackItem = item.id
                        scope.launch {
                            navigationManager.navigateTo(
                                Destination.Playback(itemId = item.id, positionMs = startPositionMs)
                            )
                        }
                    }
                }
                return
            }
            if (!followingGroupPlayback) return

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
                    queueStartPositionMs(
                        update.startPositionTicks,
                        _queueItems.value.getOrNull(update.playingItemIndex),
                    )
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
            pendingSeekTargetMs = null
            seekFallbackRearms = 0
            readyReportedSinceWaiting = false
            lastWaitingReason = null
            pauseCommandPendingReport = null
            stuckUnpausePolls = 0
            unpauseForceStartRequested = false
            lastBufferingReportAt = 0L
            lastReportWasBuffering = false
            syncSeekIssuedAt = 0L
            syncSeekBufferingAt = 0L
            pendingCommandJob?.cancel()
            seekFallbackJob?.cancel()
            readyStabilityJob?.cancel()
            startPlaybackFallbackJob?.cancel()
            // A position scrubbed on the previous item is invalid once the item changed
            seekCoalesceJob?.cancel()
            coalescedSeekPosition = null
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
                        // Detached: this job is cancelled when playback does start
                        dispatchReady(controller)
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

        /**
         * Dispatches a ready report in a detached job. The in-flight flag is reserved
         * synchronously at dispatch time: the report can be dispatched in the same scheduler
         * batch as the sync poll's report (e.g. when the seek fallback settles), and the flag
         * must be held before either job runs, or both would pass the guard and the group
         * would receive two reports (the poll's at the stale player position)
         */
        private fun dispatchReady(
            controller: SyncPlayPlayerController,
            positionMs: Long? = null,
        ) {
            if (readyReportInFlight) return
            readyReportInFlight = true
            scope.launch {
                try {
                    sendReadyReport(controller, positionMs)
                } finally {
                    readyReportInFlight = false
                }
            }
        }

        private suspend fun sendReadyReport(
            controller: SyncPlayPlayerController,
            positionMs: Long? = null,
        ) {
            val playlistItemId = currentPlaylistItemId() ?: return
            try {
                api.syncPlayApi.syncPlayReady(
                    ReadyRequestDto(
                        `when` = timeSync.localToRemote(System.currentTimeMillis()).toDateTime(),
                        // The position to report; defaults to the player's current position,
                        // but must be explicit when it is known to differ from what the
                        // player reports (e.g. a pending seek reports its target)
                        positionTicks = (positionMs ?: controller.currentPositionMillis()).millisToTicks(),
                        isPlaying = controller.isPlaying(),
                        playlistItemId = playlistItemId,
                    )
                )
                readyReportedSinceWaiting = true
                pauseCommandPendingReport = null
                lastReportWasBuffering = false
            } catch (ex: CancellationException) {
                // Cancellation (a detach) is not a failure; leave the state alone so the
                // report is owed again
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Failed to send SyncPlay ready")
            }
        }

        /**
         * Dispatches a buffering report in a detached job; see [dispatchReady] for why the
         * in-flight flag is reserved at dispatch time
         */
        private fun dispatchBuffering(controller: SyncPlayPlayerController) {
            if (bufferingReportInFlight) return
            bufferingReportInFlight = true
            scope.launch {
                try {
                    sendBufferingReport(controller)
                } finally {
                    bufferingReportInFlight = false
                }
            }
        }

        private suspend fun sendBufferingReport(controller: SyncPlayPlayerController) {
            val playlistItemId = currentPlaylistItemId() ?: return
            try {
                api.syncPlayApi.syncPlayBuffering(
                    BufferRequestDto(
                        `when` = timeSync.localToRemote(System.currentTimeMillis()).toDateTime(),
                        positionTicks = controller.currentPositionMillis().millisToTicks(),
                        isPlaying = controller.isPlaying(),
                        playlistItemId = playlistItemId,
                    )
                )
                lastBufferingReportAt = System.currentTimeMillis()
                lastReportWasBuffering = true
            } catch (ex: CancellationException) {
                // Cancellation (a detach) is not a failure; leave the state alone so the
                // report is owed again
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Failed to send SyncPlay buffering")
                // The report didn't reach the server, so it must be retried on the next state
                // change
                lastBufferingReportAt = 0L
            }
        }

        // endregion
    }
