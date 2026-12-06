package com.github.damontecres.wholphin.services.syncplay

import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.ExperimentalPreferences
import com.github.damontecres.wholphin.preferences.update
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.syncPlayApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.api.operations.SystemApi
import org.jellyfin.sdk.api.operations.SyncPlayApi
import org.jellyfin.sdk.api.sockets.SocketApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupRepeatMode
import org.jellyfin.sdk.model.api.GroupShuffleMode
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.GroupStateUpdate
import org.jellyfin.sdk.model.api.IgnoreWaitRequestDto
import org.jellyfin.sdk.model.api.JoinGroupRequestDto
import org.jellyfin.sdk.model.api.NextItemRequestDto
import org.jellyfin.sdk.model.api.PlayQueueUpdate
import org.jellyfin.sdk.model.api.PlayQueueUpdateReason
import org.jellyfin.sdk.model.api.PlayRequestDto
import org.jellyfin.sdk.model.api.PreviousItemRequestDto
import org.jellyfin.sdk.model.api.PlaybackRequestType
import org.jellyfin.sdk.model.api.SeekRequestDto
import org.jellyfin.sdk.model.api.SendCommand
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupLeftUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.SyncPlayPlayQueueUpdate
import org.jellyfin.sdk.model.api.SyncPlayQueueItem
import org.jellyfin.sdk.model.api.SyncPlayStateUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserJoinedUpdate
import org.jellyfin.sdk.model.api.UtcTimeResponse
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SyncPlayManagerTest {
    private val testDispatcher = StandardTestDispatcher()

    private val mockApi = mockk<ApiClient>(relaxed = true)
    private val mockSocketApi = mockk<SocketApi>()
    private val mockSyncPlayApi = mockk<SyncPlayApi>(relaxed = true)
    private val mockSystemApi = mockk<SystemApi>()
    private val mockLibraryApi = mockk<LibraryApi>()
    private val mockDataStore = mockk<DataStore<AppPreferences>>(relaxed = true)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockController = mockk<SyncPlayPlayerController>(relaxed = true)
    private var mockControllerIsPlaying = true

    private val groupUpdateFlow =
        MutableSharedFlow<SyncPlayGroupUpdateMessage>(extraBufferCapacity = 64)
    private val commandFlow = MutableSharedFlow<SyncPlayCommandMessage>(extraBufferCapacity = 64)

    private val prefs =
        AppPreferences.getDefaultInstance().update {
            experimentalPreferences =
                ExperimentalPreferences.newBuilder()
                    .setEnabled(true)
                    .setSyncPlayEnabled(true)
                    .build()
        }

    private val groupId = UUID.randomUUID()
    private val itemId = UUID.randomUUID()
    private val playlistItemId = UUID.randomUUID()
    private val movieDto: BaseItemDto = movie(id = itemId, name = "Test Movie")

    private fun groupInfoDto(lastUpdatedAt: Long): GroupInfoDto =
        GroupInfoDto(
            groupId = groupId,
            groupName = "Test Group",
            state = GroupStateType.IDLE,
            participants = listOf("user1"),
            lastUpdatedAt = lastUpdatedAt.toDateTime(),
        )

    private fun playQueueUpdate(
        reason: PlayQueueUpdateReason = PlayQueueUpdateReason.NEW_PLAYLIST,
        lastUpdate: Long = System.currentTimeMillis(),
    ): PlayQueueUpdate =
        PlayQueueUpdate(
            reason = reason,
            lastUpdate = lastUpdate.toDateTime(),
            playlist = listOf(SyncPlayQueueItem(itemId, playlistItemId)),
            playingItemIndex = 0,
            startPositionTicks = 0L,
            isPlaying = true,
            shuffleMode = GroupShuffleMode.SORTED,
            repeatMode = GroupRepeatMode.REPEAT_NONE,
        )

    private fun groupMessage(update: org.jellyfin.sdk.model.api.GroupUpdate) =
        SyncPlayGroupUpdateMessage(data = update, messageId = UUID.randomUUID())

    /**
     * Creates the manager and waits for its websocket subscriptions to start
     */
    private fun TestScope.createManager(): SyncPlayManager {
        val manager = SyncPlayManager(mockApi, mockDataStore, mockServerRepository)
        testScheduler.runCurrent()
        return manager
    }

    /**
     * Runs the test body with a fresh manager, cancelling the manager's coroutines before
     * [runTest]'s final scheduler flush: once a group is joined, the manager leaves infinite
     * polling loops on the test scheduler that would otherwise spin forever
     */
    private fun runManagerTest(body: suspend TestScope.(SyncPlayManager) -> Unit) {
        runTest(testDispatcher) {
            val manager = createManager()
            try {
                body(manager)
            } finally {
                manager.release()
                testScheduler.runCurrent()
            }
        }
    }

    /**
     * Joins a group via a websocket update and waits for a time sync measurement
     */
    private suspend fun TestScope.joinTestGroup(
        manager: SyncPlayManager,
        joinedAt: Long = System.currentTimeMillis(),
    ) {
        groupUpdateFlow.emit(
            groupMessage(SyncPlayGroupJoinedUpdate(groupId = groupId, data = groupInfoDto(joinedAt)))
        )
        testScheduler.runCurrent()
        // Let the time sync polling take a measurement
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
    }

    private suspend fun TestScope.setQueue(
        manager: SyncPlayManager,
        reason: PlayQueueUpdateReason = PlayQueueUpdateReason.NEW_PLAYLIST,
        lastUpdate: Long = System.currentTimeMillis(),
    ) {
        groupUpdateFlow.emit(
            groupMessage(
                SyncPlayPlayQueueUpdate(
                    groupId = groupId,
                    data = playQueueUpdate(reason, lastUpdate),
                )
            )
        )
        testScheduler.runCurrent()
    }

    private suspend fun TestScope.emitCommand(
        command: SendCommandType,
        itemPlaylistId: UUID = playlistItemId,
        positionTicks: Long? = null,
        whenMillis: Long = System.currentTimeMillis(),
        emittedAt: Long = System.currentTimeMillis(),
    ) {
        commandFlow.emit(
            SyncPlayCommandMessage(
                data =
                    SendCommand(
                        groupId = groupId,
                        playlistItemId = itemPlaylistId,
                        `when` = whenMillis.toDateTime(),
                        positionTicks = positionTicks,
                        command = command,
                        emittedAt = emittedAt.toDateTime(),
                    ),
                messageId = UUID.randomUUID(),
            )
        )
        testScheduler.runCurrent()
        // Flush the (sub-millisecond) delay the manager schedules based on the time sync offset
        testScheduler.advanceTimeBy(10)
        testScheduler.runCurrent()
    }

    private suspend fun TestScope.setState(
        manager: SyncPlayManager,
        state: GroupStateType,
        reason: PlaybackRequestType = PlaybackRequestType.PLAY,
    ) {
        groupUpdateFlow.emit(
            groupMessage(
                SyncPlayStateUpdate(
                    groupId = groupId,
                    data = GroupStateUpdate(state = state, reason = reason),
                )
            )
        )
        testScheduler.runCurrent()
    }

    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)

        every { mockApi.webSocket } returns mockSocketApi
        every {
            mockSocketApi.subscribe<SyncPlayGroupUpdateMessage>(SyncPlayGroupUpdateMessage::class)
        } returns groupUpdateFlow
        every {
            mockSocketApi.subscribe<SyncPlayCommandMessage>(SyncPlayCommandMessage::class)
        } returns commandFlow
        every { mockApi.syncPlayApi } returns mockSyncPlayApi
        every { mockApi.systemApi } returns mockSystemApi
        every { mockApi.libraryApi } returns mockLibraryApi

        coEvery { mockSyncPlayApi.syncPlayCreateGroup(any()) } returns successResponse(groupInfoDto(System.currentTimeMillis()))
        coEvery { mockSyncPlayApi.syncPlayJoinGroup(any()) } returns successResponse(Unit)
        coEvery { mockSyncPlayApi.syncPlayLeaveGroup() } returns successResponse(Unit)
        coEvery { mockLibraryApi.getItems(ids = any(), fields = any()) } returns successQueryResult(listOf(movieDto))

        coEvery { mockSystemApi.getUtcTime() } coAnswers {
            val now = System.currentTimeMillis()
            successResponse(UtcTimeResponse(now.toDateTime(), now.toDateTime()))
        }

        every { mockDataStore.data } returns flowOf(prefs)
        every { mockServerRepository.current } returns MutableStateFlow<CurrentUser?>(null)

        coEvery { mockController.currentPositionMillis() } returns 1_000L
        coEvery { mockController.isPlaying() } answers { mockControllerIsPlaying }
        coEvery { mockController.pause() } answers { mockControllerIsPlaying = false }
        coEvery { mockController.unpause() } answers { mockControllerIsPlaying = true }
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
    }

    @Test
    fun `Feature enabled reflects preferences`() =
        runManagerTest { manager ->
            Assert.assertTrue(manager.isFeatureEnabled.value)
        }

    @Test
    fun `Joining a group via websocket update sets group info`() =
        runManagerTest { manager ->
            Assert.assertFalse(manager.inGroup)

            joinTestGroup(manager)

            Assert.assertTrue(manager.inGroup)
            val info = manager.groupInfo.value
            Assert.assertNotNull(info)
            Assert.assertEquals(groupId, info?.groupId)
            Assert.assertEquals("Test Group", info?.groupName)
            Assert.assertEquals(listOf("user1"), info?.participants)
            Assert.assertEquals(manager.groupState.value, info?.state)
        }

    @Test
    fun `User joined update adds participant`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            groupUpdateFlow.emit(groupMessage(SyncPlayUserJoinedUpdate(groupId = groupId, data = "user2")))
            testScheduler.runCurrent()

            Assert.assertEquals(listOf("user1", "user2"), manager.groupInfo.value?.participants)
        }

    @Test
    fun `State update changes group state`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            Assert.assertEquals(GroupStateType.IDLE, manager.groupState.value)

            groupUpdateFlow.emit(
                groupMessage(
                    SyncPlayStateUpdate(
                        groupId = groupId,
                        data = GroupStateUpdate(state = GroupStateType.PLAYING, reason = PlaybackRequestType.PLAY),
                    )
                )
            )
            testScheduler.runCurrent()

            Assert.assertEquals(GroupStateType.PLAYING, manager.groupState.value)
        }

    @Test
    fun `Leaving a group clears state`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            setQueue(manager)
            Assert.assertTrue(manager.inGroup)

            groupUpdateFlow.emit(
                groupMessage(SyncPlayGroupLeftUpdate(groupId = groupId, data = "user1"))
            )
            testScheduler.runCurrent()

            Assert.assertFalse(manager.inGroup)
            Assert.assertNull(manager.groupInfo.value)
            Assert.assertNull(manager.groupState.value)
            Assert.assertNull(manager.playQueueUpdate.value)
            Assert.assertTrue(manager.queueItems.value.isEmpty())
        }

    @Test
    fun `New queue update starts playback`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)

            setQueue(manager)

            coVerify(exactly = 1) {
                mockController.updateSyncPlayQueue(listOf(BaseItem(movieDto)), 0)
            }
            coVerify(exactly = 1) { mockController.playPlaylistItemAt(0, match { it in 0L..5_000L }) }
            Assert.assertEquals(listOf(BaseItem(movieDto)), manager.queueItems.value)
        }

    @Test
    fun `Next item queue update plays the new item at zero`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)

            // Start with a new playlist from 10 seconds in the past
            setQueue(manager, lastUpdate = System.currentTimeMillis() - 10_000)
            coVerify(exactly = 1) {
                mockController.playPlaylistItemAt(0, match { it in 9_000L..12_000L })
            }

            setQueue(
                manager,
                reason = PlayQueueUpdateReason.NEXT_ITEM,
                lastUpdate = System.currentTimeMillis(),
            )

            // The server resets the position to 0 on item changes
            coVerify(exactly = 1) { mockController.playPlaylistItemAt(0, 0L) }
        }

    @Test
    fun `Ready handshake pauses the player and reports ready`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            coVerify(exactly = 1) { mockController.pause() }
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayReady(
                    match {
                        it.playlistItemId == playlistItemId &&
                            it.positionTicks == 1_000L.millisToTicks() &&
                            !it.isPlaying
                    }
                )
            }
        }

    @Test
    fun `Buffering is reported after the ready handshake`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayBuffering(
                    match { it.playlistItemId == playlistItemId }
                )
            }

            // Ready again after buffering; the report waits for the player to stay ready
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            testScheduler.advanceTimeBy(400)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayBuffering(any()) }
        }

    @Test
    fun `No buffering report during the initial ready handshake`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            // Still waiting for playback to start
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()

            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayBuffering(any()) }
        }

    @Test
    fun `Pause command pauses and seeks to the given position`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            // The player is out of position relative to the pause target
            coEvery { mockController.currentPositionMillis() } returns 100_000L
            emitCommand(SendCommandType.PAUSE, positionTicks = 12_340_000L)

            coVerify(exactly = 1) { mockController.pause() }
            coVerify(exactly = 1) { mockController.seek(1_234L) }
            coVerify(exactly = 0) { mockController.unpause() }
        }

    @Test
    fun `Pause command does not re-seek when the player is in position`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            // The server re-emits pause commands to clients that are out of step; the player
            // is already where the group expects it, so a re-seek would only re-buffer
            emitCommand(SendCommandType.PAUSE, positionTicks = 1_234L.millisToTicks())

            coVerify(exactly = 1) { mockController.pause() }
            coVerify(exactly = 0) { mockController.seek(any()) }
            coVerify(exactly = 0) { mockController.unpause() }
        }

    @Test
    fun `Pause command reports ready once the group enters the waiting state`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PLAYING)
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())

            // The pause arrives while the group state still reads playing; the ready report
            // the server now waits for is owed but not yet sent
            emitCommand(SendCommandType.PAUSE, positionTicks = 1_000L.millisToTicks())
            coVerify(exactly = 0) { mockController.seek(any()) }
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The waiting state update settles the owed report
            setState(manager, GroupStateType.WAITING)
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Lost seek command is reconciled when the group enters the waiting state`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PLAYING)

            // The group enters the waiting state (e.g. another client sought), but this
            // client lost the seek command and is still playing the old position. It must
            // re-report its state so the server can correct the position
            setState(manager, GroupStateType.WAITING)

            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Duplicate unpause commands are applied only once`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The server can emit the same unpause twice (a broadcast plus a targeted
            // re-send), both carrying the same anchor
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())

            coVerify(exactly = 1) { mockController.unpause() }
            coVerify(exactly = 0) { mockController.seek(any()) }
        }

    @Test
    fun `Self-heal is suppressed while a scheduled command is pending`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group is waiting for a resume that is scheduled in the future; the player
            // is paused and must stay paused until the resume is applied
            setState(manager, GroupStateType.WAITING)
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 1_000L.millisToTicks(),
                whenMillis = System.currentTimeMillis() + 2_000,
            )

            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockController.unpause() }

            // Once the resume is due, it is applied
            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockController.unpause() }
        }

    @Test
    fun `Self-heal is suppressed right after a user pause request`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PLAYING)
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())

            // The user pauses; the pause command and the group state update are still in
            // flight, so the group state still reads playing
            mockController.pause()
            manager.requestPause()
            testScheduler.runCurrent()

            // While the request is in flight, the self-heal must not resume playback; the
            // only unpause is the one from the command
            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockController.unpause() }

            // After the grace expires, the (stale) playing state wins and the player resumes
            Thread.sleep(3_200)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.unpause() }
        }

    @Test
    fun `Ready report after buffering requires a stable ready state`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The player buffers and the buffering is reported
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayBuffering(any()) }

            // The player recovers, but the report waits for the player to stay ready
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The player flaps back to buffering within the stability window; the pending
            // report is cancelled and no new buffering report is sent, the group already
            // knows
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayBuffering(any()) }

            // The player recovers for good and the report goes out once it's stable
            manager.onPlaybackStateReady()
            testScheduler.advanceTimeBy(400)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Overdue unpause command seeks to the estimated position`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            val fiveSecondsAgo = System.currentTimeMillis() - 5_000
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 0L,
                whenMillis = fiveSecondsAgo,
            )

            coVerify(exactly = 1) { mockController.seek(match { it in 3_000L..8_000L }) }
            coVerify(exactly = 1) { mockController.unpause() }
        }

    @Test
    fun `Unpause command does not seek when the player is already in position`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The auto-resume command arrives a moment after its scheduled time, but the
            // player is already at the group's position, so no seek should happen
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())

            coVerify(exactly = 0) { mockController.seek(any()) }
            coVerify(exactly = 1) { mockController.unpause() }
        }

    @Test
    fun `SkipToSync does not seek while the group is waiting`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 1_000L.millisToTicks(),
                whenMillis = System.currentTimeMillis() - 5_000,
            )
            // The player caught up to the group's position
            coEvery { mockController.currentPositionMillis() } returns 6_000L
            setState(manager, GroupStateType.WAITING)

            // While the group is waiting, the server freezes the group position, so the
            // anchor extrapolation must not run and no seeks should happen
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()

            // Only the seek from applying the unpause command
            coVerify(exactly = 1) { mockController.seek(any()) }
        }

    @Test
    fun `SkipToSync does not seek before the resume command is due`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PLAYING)
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 0L,
                whenMillis = System.currentTimeMillis() + 5_000,
            )

            testScheduler.advanceTimeBy(1_500)
            testScheduler.runCurrent()

            // The resume is scheduled in the future; extrapolating backwards from its When
            // would report the player as ahead and cause a spurious seek
            coVerify(exactly = 0) { mockController.seek(any()) }
        }

    @Test
    fun `SkipToSync re-anchors to the resume position after a waiting period`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The resume command anchors the group at position zero ten seconds ago, but the
            // player is at the position the group is actually playing at, so the command
            // application does not seek
            coEvery { mockController.currentPositionMillis() } returns 10_000L
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 0L,
                whenMillis = System.currentTimeMillis() - 10_000,
            )
            // The group starts waiting, freezing the group position
            setState(manager, GroupStateType.WAITING)

            // The group waits for a couple of seconds, then resumes; this client's position
            // at the resume is the best anchor for the group position afterwards
            Thread.sleep(2_000)
            setState(manager, GroupStateType.PLAYING)

            // The group plays on; this client briefly buffers and ends up a second behind.
            // The anchor extrapolation must not run through the waiting period, which would
            // put the group two seconds further ahead
            Thread.sleep(1_500)
            coEvery { mockController.currentPositionMillis() } returns 10_500L

            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()

            // The sync seek targets the resume position plus the elapsed time
            coVerify(exactly = 1) { mockController.seek(match { it in 11_000L..12_000L }) }
        }

    @Test
    fun `Buffering that starts during the report grace is reported when the grace expires`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The unpause enables the buffering report grace period
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayBuffering(any()) }

            testScheduler.advanceTimeBy(1_500)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayBuffering(any()) }
        }

    @Test
    fun `No buffering report if the player recovers within the report grace`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()

            // The player recovers before the grace expires
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()

            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()

            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayBuffering(any()) }
            // The recovery is still reported so the group can resume
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Seek command seeks and reports ready when the player is ready`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            emitCommand(SendCommandType.SEEK, positionTicks = 987_654_321L)
            coVerify(exactly = 1) { mockController.seek(98_765L) }
            // The player keeps its play state through the seek
            coVerify(exactly = 0) { mockController.pause() }

            manager.onPlaybackStateReady()
            testScheduler.runCurrent()

            // The group's state decides whether the player should keep playing, so no pause
            coVerify(exactly = 0) { mockController.pause() }
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayReady(
                    match { it.playlistItemId == playlistItemId }
                )
            }
        }

    @Test
    fun `Stale commands are ignored`() =
        runManagerTest { manager ->
            val joinedAt = System.currentTimeMillis()
            joinTestGroup(manager, joinedAt)
            manager.attachController(mockController)
            setQueue(manager)

            // Emitted before we joined the group
            emitCommand(
                SendCommandType.PAUSE,
                positionTicks = 55_555_000L,
                emittedAt = joinedAt - 10_000,
            )

            coVerify(exactly = 0) { mockController.pause() }
            coVerify(exactly = 0) { mockController.seek(any()) }
        }

    @Test
    fun `Commands for a different item are ignored`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            emitCommand(
                SendCommandType.PAUSE,
                itemPlaylistId = UUID.randomUUID(),
                positionTicks = 55_555_000L,
            )

            coVerify(exactly = 0) { mockController.pause() }
            coVerify(exactly = 0) { mockController.seek(any()) }
        }

    @Test
    fun `Stop command stops playback`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)

            emitCommand(SendCommandType.STOP)

            coVerify(exactly = 1) { mockController.stop() }
        }

    @Test
    fun `User requests pause`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            manager.requestPause()
            testScheduler.runCurrent()

            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayPause() }
        }

    @Test
    fun `User requests unpause and stop`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            manager.requestUnpause()
            manager.requestStop()
            testScheduler.runCurrent()

            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayUnpause() }
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayStop() }
        }

    @Test
    fun `User requests seek`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            manager.requestSeek(1_234L)
            testScheduler.runCurrent()

            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks = 1_234L.millisToTicks()))
            }
        }

    @Test
    fun `User requests next and previous item`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            setQueue(manager)

            manager.requestNextItem()
            manager.requestPreviousItem()
            testScheduler.runCurrent()

            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayNextItem(NextItemRequestDto(playlistItemId = playlistItemId))
            }
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayPreviousItem(PreviousItemRequestDto(playlistItemId = playlistItemId))
            }
        }

    @Test
    fun `Attaching a controller while in a group disables ignore wait`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            manager.attachController(mockController)
            testScheduler.runCurrent()

            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySetIgnoreWait(IgnoreWaitRequestDto(ignoreWait = false))
            }
        }

    @Test
    fun `Detaching a controller while in a group enables ignore wait`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            testScheduler.runCurrent()

            manager.detachController()
            testScheduler.runCurrent()

            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySetIgnoreWait(IgnoreWaitRequestDto(ignoreWait = true))
            }
        }

    @Test
    fun `Get groups returns the group list`() =
        runManagerTest { manager ->
            val group = groupInfoDto(System.currentTimeMillis())
            coEvery { mockSyncPlayApi.syncPlayGetGroups() } returns successResponse(listOf(group))

            Assert.assertEquals(listOf(group), manager.getGroups())
        }

    @Test
    fun `Create group and join group call the api`() =
        runManagerTest { manager ->
            val otherGroupId = UUID.randomUUID()

            manager.createGroup("My Group")
            manager.joinGroup(otherGroupId)
            manager.leaveGroup()
            testScheduler.runCurrent()

            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayCreateGroup(any()) }
            // Creating a group joins the created group; the stubbed create response carries
            // the test group id
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayJoinGroup(JoinGroupRequestDto(groupId = groupId)) }
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayJoinGroup(JoinGroupRequestDto(groupId = otherGroupId))
            }
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayJoinGroup(any()) }
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayLeaveGroup() }
        }

    @Test
    fun `Starting local playback sets the new queue`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            manager.startLocalPlayback(listOf(itemId), 0, 123_450_000L)
            testScheduler.runCurrent()

            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySetNewQueue(
                    PlayRequestDto(
                        playingQueue = listOf(itemId),
                        playingItemPosition = 0,
                        startPositionTicks = 123_450_000L,
                    )
                )
            }
        }

    @Test
    fun `Starting local playback falls back to local playback on failure`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            coEvery { mockSyncPlayApi.syncPlaySetNewQueue(any()) } throws Exception("Failed")

            manager.startLocalPlayback(listOf(itemId), 0, 123_450_000L)
            testScheduler.runCurrent()

            // Wait for the fallback delay
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()

            coVerify(exactly = 1) { mockController.playPlaylistItemAt(0, 12_345L) }
        }

    @Test
    fun `Starting local playback outside a group does nothing`() =
        runManagerTest { manager ->

            manager.startLocalPlayback(listOf(itemId), 0, 0L)
            testScheduler.runCurrent()

            coVerify(exactly = 0) { mockSyncPlayApi.syncPlaySetNewQueue(any()) }
        }

    @Test
    fun `Unpause command sets the group state to playing without a state update`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.WAITING)

            // The state update with the playing state can be lost in the same websocket
            // burst as the command; the command alone must update the state view
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())

            Assert.assertEquals(GroupStateType.PLAYING, manager.groupState.value)
        }

    @Test
    fun `Pause command sets the group state to waiting without a state update`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PLAYING)
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())

            // The waiting state update can be lost in the same websocket burst as the
            // command; the command alone must update the state view
            emitCommand(SendCommandType.PAUSE, positionTicks = 1_000L.millisToTicks())

            Assert.assertEquals(GroupStateType.WAITING, manager.groupState.value)
        }

    @Test
    fun `SkipToSync trusts the command anchor when the state update arrives early`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group was waiting at 10 seconds in; the player is paused there
            coEvery { mockController.currentPositionMillis() } returns 10_000L

            val whenLocal = System.currentTimeMillis() - 500
            // The state update arrives before the resume takes effect, while the player is
            // still paused; the position it records is stale
            setState(manager, GroupStateType.PLAYING)
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 10_000L.millisToTicks(),
                whenMillis = whenLocal,
            )
            // The catch-up seek put the player at the group's position; from now on it
            // plays at normal speed, exactly where the command model says the group is
            coEvery { mockController.currentPositionMillis() } answers {
                10_000L + (System.currentTimeMillis() - whenLocal)
            }

            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()

            // Only the catch-up seek from applying the command: extrapolating from the
            // stale observed transition would run ahead of the group and seek repeatedly
            coVerify(exactly = 1) { mockController.seek(any()) }
        }

    @Test
    fun `No buffering report while a seek is in flight`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            mockControllerIsPlaying = true
            emitCommand(SendCommandType.SEEK, positionTicks = 60_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(60_000L) }

            // The buffering belongs to the seek in flight; it must not be reported
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayBuffering(any()) }

            // ...even after the report grace would have expired
            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayBuffering(any()) }

            // The seek's own ready reporting tells the server once it settles
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Pause command seek does not report buffering and updates the state view`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PLAYING)
            mockControllerIsPlaying = true

            // The player is out of position, so the pause seeks
            emitCommand(SendCommandType.PAUSE, positionTicks = 60_000L.millisToTicks())
            Assert.assertEquals(GroupStateType.WAITING, manager.groupState.value)

            // The seek buffers; the report must be suppressed for the whole seek
            manager.onPlaybackStateBuffering()
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayBuffering(any()) }

            // The ready report settles once the seek settles
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Ready is re-reported when the server starts a new waiting phase`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The group is waiting on a seek, and the player is seeking
            emitCommand(
                SendCommandType.SEEK,
                positionTicks = 60_000L.millisToTicks(),
                whenMillis = System.currentTimeMillis() - 100,
            )
            coVerify(exactly = 1) { mockController.seek(60_000L) }
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)

            // The server re-sends the waiting state after another client's report; the
            // seek is still in flight, so nothing is reported yet
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.READY)
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The seek settles and the client reports ready for the seek phase
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }

            // The user then asks the (paused) group to resume; the server starts a new
            // waiting phase. The ready report sent for the seek phase doesn't count, so
            // the client must report again or the group stays waiting on it
            manager.requestUnpause()
            testScheduler.runCurrent()
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.UNPAUSE)

            coVerify(exactly = 3) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Repeated waiting updates with the same reason do not re-report ready`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group is waiting on another client's seek and this client is in
            // position, so it reports ready
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }

            // The server re-sends the waiting state for the same phase (e.g. after
            // another client's report); this client already reported for this phase, so
            // it must not report again
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Seek request suppresses the ready report until the seek command is applied`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The user requests a seek; the waiting state update travels in the same
            // websocket burst as the seek command and can be processed first
            manager.requestSeek(60_000L)
            testScheduler.runCurrent()
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks = 60_000L.millisToTicks()))
            }
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.READY)

            // No ready report for the stale position before the command is applied
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The seek command arrives and the player seeks
            emitCommand(SendCommandType.SEEK, positionTicks = 60_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(60_000L) }

            // The seek settles and the client reports ready at the new position
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Lost seek command reports ready via the fallback`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The user requests a seek and the waiting state arrives, but the seek
            // command is lost in transit
            manager.requestSeek(60_000L)
            testScheduler.runCurrent()
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The fallback (5s) reports the current position so the server can correct
            // the client with a targeted seek instead of waiting for the timeout
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Lost pause command pauses the player via self-heal`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group is playing and this client is playing in sync
            setState(manager, GroupStateType.PLAYING)
            emitCommand(SendCommandType.UNPAUSE, positionTicks = 1_000L.millisToTicks())
            Assert.assertTrue(mockControllerIsPlaying)

            // Another client pauses; the pause command and the paused state update travel
            // in the same burst and the command is lost, so only the state update is
            // processed and the player keeps playing
            setState(manager, GroupStateType.PAUSED, reason = PlaybackRequestType.PAUSE)
            Assert.assertEquals(GroupStateType.PAUSED, manager.groupState.value)
            coVerify(exactly = 1) { mockController.pause() }

            // The self-heal pauses the player on the next sync poll
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.pause() }
        }
}
