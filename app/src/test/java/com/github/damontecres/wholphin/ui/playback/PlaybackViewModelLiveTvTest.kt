package com.github.damontecres.wholphin.ui.playback

import android.content.Context
import androidx.media3.common.Player
import com.github.damontecres.wholphin.data.ItemPlaybackDao
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.ServerUserConfig
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.preferences.updateLiveTvPreferences
import com.github.damontecres.wholphin.services.DatePlayedService
import com.github.damontecres.wholphin.services.DeviceProfileService
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.LiveTvService
import com.github.damontecres.wholphin.services.MusicService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PlayerCreation
import com.github.damontecres.wholphin.services.PlayerFactory
import com.github.damontecres.wholphin.services.PlaylistCreator
import com.github.damontecres.wholphin.services.RefreshRateService
import com.github.damontecres.wholphin.services.ScreensaverService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.test.TestTracks
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.api.client.extensions.mediaSegmentApi
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.api.client.extensions.videoApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.api.operations.MediaInfoApi
import org.jellyfin.sdk.api.operations.MediaSegmentApi
import org.jellyfin.sdk.api.operations.SessionApi
import org.jellyfin.sdk.api.operations.VideoApi
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.PlaybackInfoResponse
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class PlaybackViewModelLiveTvTest {
    private val ZAP_DELAY = 1000L

    private val testDispatcher = StandardTestDispatcher()

    private val mockContext = mockk<Context>(relaxed = true)
    private val mockApi = mockk<ApiClient>(relaxed = true)
    private val mockNavigationManager = mockk<NavigationManager>(relaxed = true)
    private val mockPlaylistCreator = mockk<PlaylistCreator>(relaxed = true)
    private val mockItemPlaybackDao = mockk<ItemPlaybackDao>(relaxed = true)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockItemPlaybackRepository = mockk<ItemPlaybackRepository>(relaxed = true)
    private val mockPlayerFactory = mockk<PlayerFactory>()
    private val mockDatePlayedService = mockk<DatePlayedService>(relaxed = true)
    private val mockDeviceInfo = mockk<DeviceInfo>(relaxed = true)
    private val mockDeviceProfileService = mockk<DeviceProfileService>(relaxed = true)
    private val mockRefreshRateService = mockk<RefreshRateService>(relaxed = true)
    private val mockStreamChoiceService = mockk<StreamChoiceService>(relaxed = true)
    private val mockUserPreferencesService = mockk<UserPreferencesService>(relaxed = true)
    private val mockImageUrlService = mockk<ImageUrlService>(relaxed = true)
    private val mockScreensaverService = mockk<ScreensaverService>(relaxed = true)
    private val mockMusicService = mockk<MusicService>(relaxed = true)
    private val mockLiveTvService = mockk<LiveTvService>()

    private val mockLibraryApi = mockk<LibraryApi>()
    private val mockMediaInfoApi = mockk<MediaInfoApi>()
    private val mockVideosApi = mockk<VideoApi>()
    private val mockMediaSegmentsApi = mockk<MediaSegmentApi>()
    private val mockSessionApi = mockk<SessionApi>(relaxed = true)
    private val mockPlayer = mockk<Player>(relaxed = true)

    private val serverId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val user =
        JellyfinUser(
            rowId = 1,
            id = userId,
            serverId = serverId,
            name = "test-user",
            accessToken = "token",
            pin = "1234",
        )
    private val userDto = ServerUserConfig(id = userId, name = "test-user")
    private val baseMediaSource =
        TestTracks
            .Builder()
            .addVideo()
            .addAudio()
            .buildMediaSourceInfo()

    private val ch1 =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.TV_CHANNEL,
            name = "Channel 1",
            channelNumber = "1",
        )
    private val ch2 =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.TV_CHANNEL,
            name = "Channel 2",
            channelNumber = "2",
        )
    private val ch3 =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.LIVE_TV_CHANNEL,
            name = "Channel 3",
            channelNumber = "3",
        )
    private val channels = listOf(ch1, ch2, ch3)

    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)
        every { mockApi.libraryApi } returns mockLibraryApi
        every { mockApi.mediaInfoApi } returns mockMediaInfoApi
        every { mockApi.videoApi } returns mockVideosApi
        every { mockApi.mediaSegmentApi } returns mockMediaSegmentsApi
        every { mockApi.sessionApi } returns mockSessionApi
        coEvery { mockServerRepository.currentUser } returns user
        coEvery { mockServerRepository.currentUserDto } returns userDto
        coEvery { mockPlayerFactory.createVideoPlayer(any(), any()) } returns PlayerCreation(mockPlayer)
        every { mockPlayerFactory.createMediaSession(any()) } returns mockk(relaxed = true)

        val prefs =
            UserPreferences(
                AppPreferences.getDefaultInstance().updateLiveTvPreferences {
                    favoriteChannelsAtBeginning = true
                    sortByRecentlyWatched = true
                },
                null,
            )
        coEvery { mockUserPreferencesService.getCurrent() } returns prefs
        coEvery {
            mockLiveTvService.getChannels(
                userId = userId,
                sortByRecentlyWatched = true,
                favoriteChannelsAtBeginning = true,
                addCurrentProgram = true,
            )
        } returns channels

        coEvery { mockMediaInfoApi.getPostedPlaybackInfo(any(), any()) } answers {
            val id = firstArg<UUID>()
            val source =
                baseMediaSource.copy(
                    id = "src-$id",
                    supportsDirectPlay = true,
                    supportsDirectStream = true,
                    supportsTranscoding = true,
                    liveStreamId = "live-$id",
                    eTag = "etag",
                )
            successResponse(
                PlaybackInfoResponse(
                    mediaSources = listOf(source),
                    playSessionId = "session-$id",
                ),
            )
        }
        every {
            mockVideosApi.getVideoStreamUrl(
                itemId = any(),
                mediaSourceId = any(),
                liveStreamId = any(),
                static = true,
                tag = any(),
                playSessionId = any(),
            )
        } returns "http://localhost:8096/live/stream"
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
    }

    private fun createVm(itemId: UUID): PlaybackViewModel =
        PlaybackViewModel(
            context = mockContext,
            api = mockApi,
            navigationManager = mockNavigationManager,
            playlistCreator = mockPlaylistCreator,
            itemPlaybackDao = mockItemPlaybackDao,
            serverRepository = mockServerRepository,
            itemPlaybackRepository = mockItemPlaybackRepository,
            playerFactory = mockPlayerFactory,
            datePlayedService = mockDatePlayedService,
            deviceInfo = mockDeviceInfo,
            deviceProfileService = mockDeviceProfileService,
            refreshRateService = mockRefreshRateService,
            streamChoiceService = mockStreamChoiceService,
            userPreferencesService = mockUserPreferencesService,
            imageUrlService = mockImageUrlService,
            screensaverService = mockScreensaverService,
            musicService = mockMusicService,
            liveTvService = mockLiveTvService,
            destination = Destination.Playback(itemId, 0L),
        )

    private fun TestScope.createAndInit(itemId: UUID): PlaybackViewModel {
        val vm = createVm(itemId)
        testScheduler.runCurrent()
        advanceTimeBy(100)
        testScheduler.runCurrent()
        return vm
    }

    @Test
    fun `init with TV_CHANNEL loads channels and skips PlaylistCreator and segments`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val vm = createAndInit(ch1.id)

            assertTrue(vm.state.value.liveTv.active)
            assertEquals(3, vm.state.value.liveTv.channels.size)
            assertEquals(0, vm.state.value.liveTv.currentIndex)
            coVerify(exactly = 0) { mockPlaylistCreator.createFrom(any(), any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { mockMediaSegmentsApi.getItemSegments(any(), any()) }
        }

    @Test
    fun `zap updates banner state synchronously before debounce`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val vm = createAndInit(ch1.id)

            vm.zapChannel(ZapDirection.DOWN_THE_LIST)
            assertEquals(1, vm.state.value.liveTv.pendingIndex)
            assertTrue(vm.state.value.liveTv.isTuning)
            // Still counting down: the stream isn't being opened yet
            assertFalse(vm.state.value.liveTv.tuneStarted)
            assertEquals(ZapDirection.DOWN_THE_LIST, vm.state.value.liveTv.lastZap?.direction)
            // Not yet tuned before debounce
            coVerify(exactly = 1) { mockMediaInfoApi.getPostedPlaybackInfo(ch1.id, any()) }
            coVerify(exactly = 0) { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) }
        }

    @Test
    fun `rapid zaps x3 debounce and open exactly one stream for final channel`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val vm = createAndInit(ch1.id)

            vm.zapChannel(ZapDirection.DOWN_THE_LIST)
            runCurrent()
            advanceTimeBy(100)
            runCurrent()
            vm.zapChannel(ZapDirection.DOWN_THE_LIST)
            runCurrent()
            advanceTimeBy(100)
            runCurrent()
            vm.zapChannel(ZapDirection.UP_THE_LIST)
            runCurrent()
            assertEquals(1, vm.state.value.liveTv.pendingIndex)

            advanceTimeBy(ZAP_DELAY + 50)
            runCurrent()

            coVerify(exactly = 1) { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) }
            coVerify(exactly = 0) { mockMediaInfoApi.getPostedPlaybackInfo(ch3.id, any()) }
            assertEquals(1, vm.state.value.liveTv.currentIndex)
            assertNull(vm.state.value.liveTv.pendingIndex)
            assertFalse(vm.state.value.liveTv.isTuning)
            assertFalse(vm.state.value.liveTv.tuneStarted)
        }

    @Test
    fun `zap during in-flight tune does not cancel it and tunes latest afterward`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val ch2Gate = CompletableDeferred<Unit>()
            coEvery { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) } coAnswers {
                ch2Gate.await()
                val source =
                    baseMediaSource.copy(
                        id = "src-${ch2.id}",
                        supportsDirectPlay = true,
                        supportsDirectStream = true,
                        supportsTranscoding = true,
                        liveStreamId = "live-${ch2.id}",
                        eTag = "etag",
                    )
                successResponse(PlaybackInfoResponse(mediaSources = listOf(source), playSessionId = "s2"))
            }

            val vm = createAndInit(ch1.id)
            vm.zapChannel(ZapDirection.DOWN_THE_LIST) // ch2
            runCurrent()
            advanceTimeBy(ZAP_DELAY + 10)
            runCurrent()

            // While ch2 is mid-request, isLiveTv stays true even though currentPlayback was cleared
            assertTrue(vm.state.value.liveTv.active)
            // Countdown is over and the (gated) stream open is in flight
            assertTrue(vm.state.value.liveTv.tuneStarted)

            // A new zap restarts the countdown even though the previous tune is still opening
            // User zaps again to ch3 while ch2 is still opening
            vm.zapChannel(ZapDirection.DOWN_THE_LIST)
            runCurrent()
            advanceTimeBy(ZAP_DELAY + 10)
            runCurrent()

            // Complete ch2; while ch3 is still pending, ch2 must NOT call prepare/play and must close its stream
            ch2Gate.complete(Unit)
            runCurrent()
            assertEquals(0, vm.state.value.liveTv.currentIndex)
            assertEquals(2, vm.state.value.liveTv.pendingIndex)
            assertTrue(vm.state.value.liveTv.isTuning)
            coVerify(atLeast = 1) {
                mockSessionApi.reportPlaybackStopped(
                    match<PlaybackStopInfo> { it.itemId == ch2.id && it.liveStreamId == "live-${ch2.id}" },
                )
            }
            // Only initial ch1 triggered player.prepare() so far (ch2 was superseded)
            io.mockk.verify(exactly = 1) { mockPlayer.prepare() }

            advanceTimeBy(ZAP_DELAY + 50)
            runCurrent()
            io.mockk.verify(exactly = 2) { mockPlayer.prepare() }

            coVerify(exactly = 1) { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) }
            coVerify(exactly = 1) { mockMediaInfoApi.getPostedPlaybackInfo(ch3.id, any()) }
            assertEquals(2, vm.state.value.liveTv.currentIndex)
        }

    @Test
    fun `previous stream is reported stopped with liveStreamId before next opens`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val vm = createAndInit(ch1.id)
            every { mockPlayer.isPlaying } returns true
            vm.onPlaybackStateChanged(Player.STATE_READY)

            vm.tuneChannelFromCarousel(BaseItem(ch2, false))
            runCurrent()

            // The previous stream must be closed (and acknowledged) before the next one is opened
            coVerifyOrder {
                mockSessionApi.reportPlaybackStopped(
                    match<PlaybackStopInfo> { it.itemId == ch1.id && it.liveStreamId == "live-${ch1.id}" },
                )
                mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any())
            }
        }

    @Test
    fun `configured zap delay is honored`() =
        runTest(testDispatcher) {
            coEvery { mockUserPreferencesService.getCurrent() } returns
                UserPreferences(
                    AppPreferences.getDefaultInstance().updateLiveTvPreferences {
                        favoriteChannelsAtBeginning = true
                        sortByRecentlyWatched = true
                        zapDelayMs = 2000
                    },
                    null,
                )
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val vm = createAndInit(ch1.id)

            vm.zapChannel(ZapDirection.DOWN_THE_LIST)
            runCurrent()
            advanceTimeBy(1500)
            runCurrent()
            coVerify(exactly = 0) { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) }

            advanceTimeBy(600)
            runCurrent()
            coVerify(exactly = 1) { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) }
        }

    @Test
    fun `tune failure keeps previous channel and clears tuning`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            coEvery { mockMediaInfoApi.getPostedPlaybackInfo(ch2.id, any()) } throws RuntimeException("tuner busy")
            val vm = createAndInit(ch1.id)

            vm.zapChannel(ZapDirection.DOWN_THE_LIST)
            runCurrent()
            advanceTimeBy(ZAP_DELAY + 50)
            runCurrent()

            assertEquals(0, vm.state.value.liveTv.currentIndex)
            assertNull(vm.state.value.liveTv.pendingIndex)
            assertFalse(vm.state.value.liveTv.isTuning)
        }

    @Test
    fun `carousel back closes without tuning and vod never loads channels`() =
        runTest(testDispatcher) {
            coEvery { mockLibraryApi.getItem(ch1.id) } returns successResponse(ch1)
            val vm = createAndInit(ch1.id)
            vm.openChannelCarousel()
            assertTrue(vm.state.value.liveTv.carouselVisible)
            vm.closeChannelCarousel()
            assertFalse(vm.state.value.liveTv.carouselVisible)
            coVerify(exactly = 1) { mockMediaInfoApi.getPostedPlaybackInfo(any(), any()) }

            val m = movie()
            coEvery { mockLibraryApi.getItem(m.id) } returns successResponse(m)
            coEvery { mockStreamChoiceService.chooseSource(any(), any()) } returns
                baseMediaSource.copy(
                    id = "m-src",
                    supportsDirectPlay = true,
                    supportsDirectStream = true,
                    supportsTranscoding = true,
                )
            val vodVm = createAndInit(m.id)
            assertFalse(vodVm.state.value.liveTv.active)
            coVerify(exactly = 1) { mockLiveTvService.getChannels(any(), any(), any(), any()) }
        }
}
