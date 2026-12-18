package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.ui.successResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.api.operations.UserDataApi
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class UserDataServiceTest {
    private val itemId = UUID.randomUUID()
    private val seriesId = UUID.randomUUID()

    private val mockUserDataApi = mockk<UserDataApi>()
    private val mockApi =
        mockk<ApiClient>(relaxed = true) {
            every { userDataApi } returns mockUserDataApi
        }
    private val userDataService = UserDataService(mockApi)

    private fun userData(
        played: Boolean,
        positionTicks: Long,
        playedPercentage: Double?,
    ) = UserItemDataDto(
        playbackPositionTicks = positionTicks,
        playedPercentage = playedPercentage,
        playCount = if (played) 1 else 0,
        isFavorite = false,
        played = played,
        key = "",
        itemId = itemId,
    )

    @Test
    fun `publish reaches collectors`() =
        runTest {
            val updates = mutableListOf<UserDataUpdate>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                userDataService.userDataFlow.toList(updates)
            }
            val update = UserDataUpdate(itemId, userData(true, 0L, null))
            userDataService.publish(update)
            Assert.assertEquals(listOf(update), updates)
        }

    @Test
    fun `publish without collectors does not suspend and is not replayed`() =
        runTest {
            userDataService.publish(UserDataUpdate(itemId, userData(true, 0L, null)))
            val updates = mutableListOf<UserDataUpdate>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                userDataService.userDataFlow.toList(updates)
            }
            Assert.assertEquals(emptyList<UserDataUpdate>(), updates)
        }

    @Test
    fun `refresh publishes the server's user data`() =
        runTest {
            val serverData = userData(false, 12_320_000_000L, 19.5)
            coEvery { mockUserDataApi.getItemUserData(itemId, any()) } returns successResponse(serverData)
            val updates = mutableListOf<UserDataUpdate>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                userDataService.userDataFlow.toList(updates)
            }
            userDataService.refresh(itemId, seriesId)
            coVerify(exactly = 1) { mockUserDataApi.getItemUserData(itemId, any()) }
            Assert.assertEquals(listOf(UserDataUpdate(itemId, serverData, seriesId)), updates)
        }

    @Test
    fun `setWatched publishes the complete answer of the server`() =
        runTest {
            // Unwatching clears the percentage on the server; the update must carry that, not only
            // played and position (the stale progress bar of the old pull cache)
            val unplayed = userData(false, 0L, null)
            coEvery { mockUserDataApi.markUnplayedItem(itemId, any()) } returns successResponse(unplayed)
            val manager = FavoriteWatchManager(mockApi, mockk(relaxed = true), userDataService)
            val updates = mutableListOf<UserDataUpdate>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                userDataService.userDataFlow.toList(updates)
            }
            val result = manager.setWatched(itemId, false)
            Assert.assertEquals(unplayed, result)
            Assert.assertEquals(1, updates.size)
            Assert.assertEquals(itemId, updates[0].itemId)
            Assert.assertNull(updates[0].userData.playedPercentage)
            Assert.assertFalse(updates[0].userData.played)
        }
}
