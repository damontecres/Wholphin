package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.test.episode
import com.github.damontecres.wholphin.ui.successResponse
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.api.operations.UserDataApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert
import org.junit.Test
import java.util.UUID

/** setWatched publishes the series of episodes, so series cards can update their counts */
@OptIn(ExperimentalCoroutinesApi::class)
class FavoriteWatchManagerTest {
    private val itemId = UUID.randomUUID()
    private val seriesId = UUID.randomUUID()

    private val mockUserDataApi = mockk<UserDataApi>()
    private val mockLibraryApi = mockk<LibraryApi>()
    private val mockApi =
        mockk<ApiClient>(relaxed = true) {
            every { userDataApi } returns mockUserDataApi
            every { libraryApi } returns mockLibraryApi
        }
    private val userDataService = UserDataService(mockApi)
    private val manager = FavoriteWatchManager(mockApi, mockk(relaxed = true), userDataService)

    private val played =
        UserItemDataDto(
            playbackPositionTicks = 0L,
            playCount = 1,
            isFavorite = false,
            played = true,
            key = "",
            itemId = itemId,
        )

    init {
        coEvery { mockUserDataApi.markPlayedItem(itemId, any(), any()) } returns successResponse(played)
    }

    private suspend fun TestScope.setWatchedAndCollect(): List<UserDataUpdate> {
        val updates = mutableListOf<UserDataUpdate>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            userDataService.userDataFlow.toList(updates)
        }
        Assert.assertEquals(played, manager.setWatched(itemId, true))
        return updates
    }

    @Test
    fun `episode carries its series`() =
        runTest {
            coEvery { mockLibraryApi.getItem(itemId, any()) } returns
                successResponse(episode(id = itemId, seriesId = seriesId))
            Assert.assertEquals(listOf(UserDataUpdate(itemId, played, seriesId)), setWatchedAndCollect())
        }

    @Test
    fun `failing lookup still publishes, without series`() =
        runTest {
            coEvery { mockLibraryApi.getItem(itemId, any()) } throws InvalidStatusException(500)
            Assert.assertEquals(listOf(UserDataUpdate(itemId, played, null)), setWatchedAndCollect())
        }

    @Test
    fun `series itself carries no series`() =
        runTest {
            // A series has no seriesId of its own anyway; also guard against servers that set one
            coEvery { mockLibraryApi.getItem(itemId, any()) } returns
                successResponse(BaseItemDto(id = itemId, type = BaseItemKind.SERIES, seriesId = itemId))
            Assert.assertEquals(listOf(UserDataUpdate(itemId, played, null)), setWatchedAndCollect())
        }
}
