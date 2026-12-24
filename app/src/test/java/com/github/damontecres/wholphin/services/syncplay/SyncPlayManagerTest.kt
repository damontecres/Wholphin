package com.github.damontecres.wholphin.services.syncplay

import android.content.Context
import android.widget.Toast
import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.WholphinApplication
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.ExperimentalPreferences
import com.github.damontecres.wholphin.preferences.update
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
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
import org.jellyfin.sdk.model.api.SyncPlayUserLeftUpdate
import org.jellyfin.sdk.model.api.UtcTimeResponse
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SyncPlayManagerTest {
    private val testDispatcher = StandardTestDispatcher()

    private val mockContext = mockk<Context>(relaxed = true)
    private val mockToast = mockk<Toast>()
    private val mockApi = mockk<ApiClient>(relaxed = true)
    private val mockSocketApi = mockk<SocketApi>()
    private val mockSyncPlayApi = mockk<SyncPlayApi>(relaxed = true)
    private val mockSystemApi = mockk<SystemApi>()
    private val mockLibraryApi = mockk<LibraryApi>()
    private val mockDataStore = mockk<DataStore<AppPreferences>>(relaxed = true)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockNavigationManager = mockk<NavigationManager>(relaxed = true)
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
        startPositionTicks: Long = 0L,
    ): PlayQueueUpdate =
        PlayQueueUpdate(
            reason = reason,
            lastUpdate = lastUpdate.toDateTime(),
            playlist = listOf(SyncPlayQueueItem(itemId, playlistItemId)),
            playingItemIndex = 0,
            startPositionTicks = startPositionTicks,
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
        val manager =
            SyncPlayManager(
                mockContext,
                mockApi,
                mockDataStore,
                mockServerRepository,
                mockNavigationManager,
            )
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
        startPositionTicks: Long = 0L,
    ) {
        groupUpdateFlow.emit(
            groupMessage(
                SyncPlayPlayQueueUpdate(
                    groupId = groupId,
                    data = playQueueUpdate(reason, lastUpdate, startPositionTicks),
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
        // BaseItem's constructor formats the item's runtime through the application's
        // resources, so it needs an application instance (lateinit in production). The
        // lateinit backing field is a static on the class itself
        val instanceField = WholphinApplication::class.java.getDeclaredField("instance")
        instanceField.isAccessible = true
        if (instanceField.get(null) == null) {
            instanceField.set(null, mockk<WholphinApplication>(relaxed = true))
        }

        WholphinDispatchers.configure(testDispatcher)
        Dispatchers.setMain(testDispatcher)

        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns mockToast
        every { mockToast.show() } returns Unit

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
        // Model a real network round trip: each report suspends at least once, so a
        // duplicate dispatch of the same report (e.g. the seek fallback's detached
        // report and the sync poll's report in the same scheduler batch) overlaps
        // while the in-flight flag is set. The relaxed mock answers instantly and can
        // never overlap, which the flag cannot catch
        coEvery { mockSyncPlayApi.syncPlayReady(any()) } coAnswers {
            yield()
            successResponse(Unit)
        }
        coEvery { mockSyncPlayApi.syncPlayBuffering(any()) } coAnswers {
            yield()
            successResponse(Unit)
        }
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
        Dispatchers.resetMain()
        unmockkStatic(Toast::class)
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

            every { mockContext.getString(R.string.syncplay_user_joined, "user2") } returns
                "user2 has joined the group."
            groupUpdateFlow.emit(groupMessage(SyncPlayUserJoinedUpdate(groupId = groupId, data = "user2")))
            testScheduler.runCurrent()

            Assert.assertEquals(listOf("user1", "user2"), manager.groupInfo.value?.participants)
            verify { Toast.makeText(mockContext, "user2 has joined the group.", Toast.LENGTH_SHORT) }
            verify { mockToast.show() }
        }

    @Test
    fun `User left update removes participant`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            groupUpdateFlow.emit(groupMessage(SyncPlayUserJoinedUpdate(groupId = groupId, data = "user2")))
            testScheduler.runCurrent()
            Assert.assertEquals(listOf("user1", "user2"), manager.groupInfo.value?.participants)

            every { mockContext.getString(R.string.syncplay_user_left, "user2") } returns "user2 has left the group."
            groupUpdateFlow.emit(groupMessage(SyncPlayUserLeftUpdate(groupId = groupId, data = "user2")))
            testScheduler.runCurrent()

            Assert.assertEquals(listOf("user1"), manager.groupInfo.value?.participants)
            verify { Toast.makeText(mockContext, "user2 has left the group.", Toast.LENGTH_SHORT) }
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
            // The start position is the one the server sent, as-is
            coVerify(exactly = 1) { mockController.playPlaylistItemAt(0, 0L) }
            Assert.assertEquals(listOf(BaseItem(movieDto)), manager.queueItems.value)
        }

    @Test
    fun `New queue update without a controller opens playback for a late joiner`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            // The server sends the group's queue to a session joining a group with media.
            // The server already advances the position by the time elapsed since the
            // group's last activity, and the update's lastUpdate is the last *playlist*
            // change, which can be arbitrarily old (the group's media may have sat idle
            // for hours). So the start position must be the sent position as-is, not
            // advanced by now - lastUpdate (which would overshoot the item's end)
            val joinPositionMs = 3_167_657L
            setQueue(
                manager,
                lastUpdate = System.currentTimeMillis() - 9L * 60 * 60 * 1_000,
                startPositionTicks = joinPositionMs.millisToTicks(),
            )

            verify(exactly = 1) {
                mockNavigationManager.navigateTo(
                    match {
                        it is Destination.Playback &&
                            it.itemId == itemId &&
                            it.positionMs == joinPositionMs
                    }
                )
            }
            Assert.assertEquals(listOf(BaseItem(movieDto)), manager.queueItems.value)
        }

    @Test
    fun `Late joiner start position is clamped to the item's runtime`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            // A movie that is 10 minutes long
            val runtimeMs = 10L * 60 * 1_000
            val runtimeDto = movie(id = itemId, name = "Test Movie").copy(
                runTimeTicks = runtimeMs.millisToTicks(),
            )
            coEvery { mockLibraryApi.getItems(ids = any(), fields = any()) } returns
                successQueryResult(listOf(runtimeDto))

            // The group's position is beyond the item's end (it was frozen there)
            setQueue(
                manager,
                lastUpdate = System.currentTimeMillis() - 9L * 60 * 60 * 1_000,
                startPositionTicks = (runtimeMs * 2).millisToTicks(),
            )

            // Clamped to just before the end so playback never starts beyond it
            verify(exactly = 1) {
                mockNavigationManager.navigateTo(
                    match {
                        it is Destination.Playback &&
                            it.itemId == itemId &&
                            it.positionMs == runtimeMs - 1_000L
                    }
                )
            }
        }

    @Test
    fun `Late joiner playback follows the group queue instead of replacing it`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            // The group's current position; the update's lastUpdate is the last playlist
            // change and can be arbitrarily old, so it must not advance the start position
            val joinPositionMs = 3_167_657L
            setQueue(
                manager,
                lastUpdate = System.currentTimeMillis() - 9L * 60 * 60 * 1_000,
                startPositionTicks = joinPositionMs.millisToTicks(),
            )

            // The playback page opened for the join attaches its controller and starts the
            // group's item from the group's position, not the local start position
            manager.attachController(mockController)
            manager.startLocalPlayback(listOf(itemId), 0, 123_456_789L)
            testScheduler.runCurrent()

            coVerify(exactly = 0) { mockSyncPlayApi.syncPlaySetNewQueue(any()) }
            coVerify(exactly = 1) {
                mockController.updateSyncPlayQueue(listOf(BaseItem(movieDto)), 0)
            }
            coVerify(exactly = 1) { mockController.playPlaylistItemAt(0, joinPositionMs) }
        }

    @Test
    fun `Late joiner starting a different item sets the new queue`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            setQueue(manager)
            manager.attachController(mockController)
            val otherItemId = UUID.randomUUID()

            manager.startLocalPlayback(listOf(otherItemId), 0, 0L)
            testScheduler.runCurrent()

            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySetNewQueue(
                    PlayRequestDto(
                        playingQueue = listOf(otherItemId),
                        playingItemPosition = 0,
                        startPositionTicks = 0L,
                    )
                )
            }
            coVerify(exactly = 0) { mockController.playPlaylistItemAt(any(), any()) }
        }

    @Test
    fun `Queue update outside a group does not open playback`() =
        runManagerTest { manager ->
            setQueue(manager)

            verify(exactly = 0) { mockNavigationManager.navigateTo(any()) }
        }

    @Test
    fun `Next item queue update plays the new item at zero`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)

            // A new playlist's start position is the one the server sent, as-is, even
            // if the update's lastUpdate (the last playlist change) is in the past
            setQueue(
                manager,
                lastUpdate = System.currentTimeMillis() - 10_000,
                startPositionTicks = 30_000L.millisToTicks(),
            )
            coVerify(exactly = 1) { mockController.playPlaylistItemAt(0, 30_000L) }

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
    fun `SkipToSync does not re-seek while a correction seek is in flight`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The resume command anchors the group at position zero ten seconds ago, but the
            // player is two seconds behind, so the command application seeks to catch up
            coEvery { mockController.currentPositionMillis() } returns 8_000L
            val t0 = System.currentTimeMillis()
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 0L,
                whenMillis = t0 - 10_000,
            )
            // Applying the unpause sets the group state to playing, so the sync poll now
            // extrapolates the group position from the command: about two seconds ahead of
            // the player, so the next poll issues a SkipToSync correction seek
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.seek(any()) }

            // The correction seek is in flight: the group keeps advancing at 1x while the
            // player catches up, so seeking again now would only land behind again. The
            // seek cooldown has elapsed, but the in-flight window must suppress the seek
            Thread.sleep(2_500)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.seek(any()) }

            // Still inside the in-flight window
            Thread.sleep(5_000)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.seek(any()) }

            // The marker outlived the in-flight window (a missed ready event), so it is
            // cleared and correction seeking resumes
            Thread.sleep(3_000)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 3) { mockController.seek(any()) }
        }

    @Test
    fun `SkipToSync compensates for the observed seek latency`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // Capture the time and target of each seek to measure the applied compensation
            val seekTargets = mutableListOf<Pair<Long, Long>>()
            coEvery { mockController.seek(any()) } answers {
                seekTargets += System.currentTimeMillis() to firstArg<Long>()
            }
            coEvery { mockController.currentPositionMillis() } returns 8_000L
            val t0 = System.currentTimeMillis()
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 0L,
                whenMillis = t0 - 10_000,
            )
            // The command seek landed: the player is now at the group position
            coVerify(exactly = 1) { mockController.seek(any()) }
            coEvery { mockController.currentPositionMillis() } returns 10_100L
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockController.seek(any()) }

            // The group keeps advancing while the player is stuck, so the next poll issues
            // a correction seek with no latency estimate yet
            Thread.sleep(2_000)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.seek(any()) }

            // The player buffers for the seek and reports ready a moment later; the manager
            // attributes the latency to the correction seek and averages it in
            Thread.sleep(800)
            manager.onPlaybackStateBuffering()
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()
            // The correction seek landed at its target
            coEvery { mockController.currentPositionMillis() } returns seekTargets[1].second
            // The seek cooldown (2s real time) must elapse before the next correction
            Thread.sleep(2_500)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 3) { mockController.seek(any()) }

            Assert.assertEquals(3, seekTargets.size)
            // The group position at any time is the anchor (zero at t0 - 10_000) plus the
            // elapsed time, so the seek target minus that is the applied compensation
            seekTargets[0].let { (at, target) ->
                Assert.assertTrue("Command seek overcompensated: $at -> $target",
                    target - (10_000L + (at - t0)) in -150L..200L,
                )
            }
            seekTargets[1].let { (at, target) ->
                Assert.assertTrue("First correction seek overcompensated: $at -> $target",
                    target - (10_000L + (at - t0)) in -150L..200L,
                )
            }
            // The second correction seek compensates for the observed seek latency, which
            // is half the ~800 ms between the first correction and the ready event
            seekTargets[2].let { (at, target) ->
                Assert.assertTrue("Second correction seek didn't compensate for seek latency: $at -> $target",
                    target - (10_000L + (at - t0)) in 250L..1_100L,
                )
            }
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
            testScheduler.advanceTimeBy(1_500)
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
    fun `Repeated waiting seek updates suppress ready reports until the seek settles`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group is waiting on another client's seek; the seek command travels in
            // the same burst as the state update, so a ready report at the stale position
            // is suppressed until the player has rendered the seek target
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The server re-sends the waiting state for the same phase (e.g. after
            // another client's report); the seek is still in flight, so still no report
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The seek command arrives; the player is at the target, so the fallback
            // settles and reports the position
            coEvery { mockController.contentPositionMillis() } returns 1_000L
            emitCommand(SendCommandType.SEEK, positionTicks = 1_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(1_000L) }
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) {
                mockSyncPlayApi.syncPlayReady(
                    match { it.positionTicks == 1_000L.millisToTicks() }
                )
            }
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
            testScheduler.advanceTimeBy(1_500)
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
            testScheduler.advanceTimeBy(1_500)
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

    @Test
    fun `Self-heal pauses the player while the group is waiting`() =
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

            // The group waits for ready reports after a pause (another client paused and
            // this client's pause command was lost); the waiting state pauses the player
            // so it cannot run ahead of the frozen group position
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.PAUSE)
            coVerify(exactly = 2) { mockController.pause() }

            // The pause never reached the player (a missed event) and it is playing again;
            // the self-heal pauses it on the next sync poll so the resume command doesn't
            // find it out of position
            mockControllerIsPlaying = true
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 3) { mockController.pause() }
            Assert.assertFalse(mockControllerIsPlaying)
        }

    @Test
    fun `Player is kept paused while the group waits after a seek`() =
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

            // Another client seeks; the seek command is applied and the group enters the
            // waiting state. media3 keeps playWhenReady across the seek, so the player
            // must be paused to keep it from running ahead of the frozen group position
            emitCommand(SendCommandType.SEEK, positionTicks = 60_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(60_000L) }
            coEvery { mockController.currentPositionMillis() } returns 60_000L
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            coVerify(exactly = 2) { mockController.pause() }

            // The seek settles but the player auto-resumes anyway (the waiting update
            // arrived after it did); the ready handler must pause it so it reports ready
            // while paused, at the group position, instead of ahead of it
            mockControllerIsPlaying = true
            manager.onPlaybackStateReady()
            testScheduler.runCurrent()

            coVerify(exactly = 3) { mockController.pause() }
            Assert.assertFalse(mockControllerIsPlaying)
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayReady(
                    match {
                        it.positionTicks == 60_000L.millisToTicks() &&
                            !it.isPlaying
                    }
                )
            }

            // The group resumes: the unpause command carries the frozen group position and
            // the player is paused right there, so it resumes without a correction seek
            emitCommand(
                SendCommandType.UNPAUSE,
                positionTicks = 60_000L.millisToTicks(),
                whenMillis = System.currentTimeMillis() + 500,
            )
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            coVerify(exactly = 2) { mockController.unpause() }
            coVerify(exactly = 1) { mockController.seek(any()) }
            Assert.assertTrue(mockControllerIsPlaying)
        }

    @Test
    fun `Rapid successive seek requests are coalesced into one`() =
        runManagerTest { manager ->
            joinTestGroup(manager)

            // Scrubbing the timeline fires a burst of seeks; the coalescing window
            // restarts on each request so nothing goes out while the scrub is active
            manager.requestSeek(60_000L)
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            manager.requestSeek(61_000L)
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            manager.requestSeek(62_000L)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlaySeek(any()) }

            // Once the scrub has been quiet the single seek goes out with the latest position
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks = 62_000L.millisToTicks()))
            }
        }

    @Test
    fun `Waiting seek state suppresses the ready report until the seek command is applied`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // A web client seeks; the waiting state update is observed before the seek
            // command arrives (or was lost in the same burst)
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            testScheduler.runCurrent()

            // No ready report for the stale position
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The seek command arrives and is applied; the player is still seeking, so
            // no ready report yet
            emitCommand(SendCommandType.SEEK, positionTicks = 60_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(60_000L) }
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Seek fallback reports the stale position when the command is lost`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group waits for a seek that never arrives on this client
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            testScheduler.runCurrent()

            // The fallback reports the current (stale) position so the server can correct
            // the client with a targeted seek
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            coVerify(exactly = 2) {
                mockSyncPlayApi.syncPlayReady(
                    match { it.positionTicks == 1_000L.millisToTicks() }
                )
            }
        }

    @Test
    fun `Waiting seek re-broadcasts do not reset the seek fallback timer`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The group waits for a seek that never arrives on this client; the fallback is
            // armed with a 5s deadline
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)

            // The server re-broadcasts the waiting state after another client's report; the
            // seek is still pending and the fallback must keep its original deadline
            testScheduler.advanceTimeBy(3_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()

            // 5s after the first waiting update: the fallback reports the stale position
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }
        }

    @Test
    fun `Seek fallback re-arms while the seek is in flight and reports when it settles`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group waits for a seek and the command is applied, but the player is
            // slow; the current position jumps to the target while the seek is pending,
            // so only the content position (the last rendered frame) is the truth
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            emitCommand(SendCommandType.SEEK, positionTicks = 60_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(60_000L) }
            coEvery { mockController.contentPositionMillis() } returns 1_000L

            // The fallback re-arms instead of reporting the seek target
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayReady(any()) }

            // The seek settles and the client reports ready at the new position
            coEvery { mockController.contentPositionMillis() } returns 60_000L
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) {
                mockSyncPlayApi.syncPlayReady(
                    match { it.positionTicks == 60_000L.millisToTicks() }
                )
            }
        }

    @Test
    fun `Seek fallback reports the content position when the seek budget is exhausted`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group waits for a seek that never settles (5s initial wait plus three
            // re-arms, then the fallback gives up)
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.SEEK)
            emitCommand(SendCommandType.SEEK, positionTicks = 60_000L.millisToTicks())
            coVerify(exactly = 1) { mockController.seek(60_000L) }
            coEvery { mockController.contentPositionMillis() } returns 1_000L

            testScheduler.advanceTimeBy(20_000)
            testScheduler.runCurrent()

            // The last rendered frame is reported, not the seek target
            coVerify(exactly = 2) {
                mockSyncPlayApi.syncPlayReady(
                    match { it.positionTicks == 1_000L.millisToTicks() }
                )
            }
        }

    @Test
    fun `Stuck waiting unpause is re-requested to force-start the group`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            // The group pauses, then another client requests an unpause; this client
            // reports ready in position but the group can't leave the waiting state
            // (another client never reports ready)
            setState(manager, GroupStateType.PAUSED, reason = PlaybackRequestType.PAUSE)
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.UNPAUSE)
            coVerify(exactly = 2) { mockSyncPlayApi.syncPlayReady(any()) }

            // After a few polls of a stuck waiting state the unpause is re-requested,
            // which makes the server force-start the group playback
            testScheduler.advanceTimeBy(8_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayUnpause() }

            // The re-request happens once per waiting phase
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            coVerify(exactly = 1) { mockSyncPlayApi.syncPlayUnpause() }
        }

    @Test
    fun `No unpause re-request when the waiting phase ends`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()

            setState(manager, GroupStateType.PAUSED, reason = PlaybackRequestType.PAUSE)
            setState(manager, GroupStateType.WAITING, reason = PlaybackRequestType.UNPAUSE)
            testScheduler.advanceTimeBy(7_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayUnpause() }

            // The group resumes before the force start fires
            setState(manager, GroupStateType.PLAYING)
            testScheduler.advanceTimeBy(10_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockSyncPlayApi.syncPlayUnpause() }
        }

    @Test
    fun `Scheduled command is not applied after the controller is detached`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            setState(manager, GroupStateType.PAUSED, reason = PlaybackRequestType.PAUSE)

            // A seek command scheduled for the future
            emitCommand(
                SendCommandType.SEEK,
                positionTicks = 60_000L.millisToTicks(),
                whenMillis = System.currentTimeMillis() + 5_000,
            )
            coVerify(exactly = 0) { mockController.seek(any()) }

            manager.detachController()
            testScheduler.advanceTimeBy(10_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockController.seek(any()) }
            coVerify(exactly = 0) { mockController.unpause() }
        }

    @Test
    fun `Scheduled command is not applied after the group is left`() =
        runManagerTest { manager ->
            joinTestGroup(manager)
            manager.attachController(mockController)
            setQueue(manager)
            manager.onPlaybackStarted()
            testScheduler.runCurrent()
            setState(manager, GroupStateType.PAUSED, reason = PlaybackRequestType.PAUSE)

            emitCommand(
                SendCommandType.SEEK,
                positionTicks = 60_000L.millisToTicks(),
                whenMillis = System.currentTimeMillis() + 5_000,
            )

            // The group is left before the command is due
            groupUpdateFlow.emit(
                groupMessage(SyncPlayGroupLeftUpdate(groupId = groupId, data = "user1"))
            )
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(10_000)
            testScheduler.runCurrent()
            coVerify(exactly = 0) { mockController.seek(any()) }
        }
}
