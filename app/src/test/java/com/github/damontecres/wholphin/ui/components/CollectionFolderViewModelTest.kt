package com.github.damontecres.wholphin.ui.components

import androidx.lifecycle.SavedStateHandle
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.GetItemsFilterOverride
import com.github.damontecres.wholphin.services.DeletedItem
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.UserDataService
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.GetAlbumArtistsHandler
import com.github.damontecres.wholphin.util.GetArtistsHandler
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.GetPersonsHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetAlbumArtistsRequest
import org.jellyfin.sdk.model.api.request.GetArtistsRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/**
 * Each endpoint is stubbed with a distinct total, so a returned index identifies which endpoint
 * produced it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CollectionFolderViewModelTest {
    private val testDispatcher = StandardTestDispatcher()

    private val mockApi = mockk<ApiClient>(relaxed = true)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockMediaManagementService = mockk<MediaManagementService>(relaxed = true)
    private val mockLibraryApi = mockk<LibraryApi>()

    private val artistsRequest = slot<GetArtistsRequest>()
    private val albumArtistsRequest = slot<GetAlbumArtistsRequest>()
    private val itemsRequest = slot<GetItemsRequest>()

    private val libraryId = UUID.randomUUID()
    private var sortAndDirection: SortAndDirection? = null

    private val library =
        BaseItemDto(
            id = libraryId,
            type = BaseItemKind.COLLECTION_FOLDER,
            collectionType = CollectionType.MUSIC,
        )

    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)

        every { mockApi.libraryApi } returns mockLibraryApi
        coEvery { mockLibraryApi.getItem(libraryId) } returns successResponse(library)

        // No current user, so no saved LibraryDisplayInfo is consulted
        every { mockServerRepository.currentUser } returns null
        every { mockMediaManagementService.deletedItemFlow } returns MutableSharedFlow<DeletedItem>()

        // mockkObject spies by default, so every handler must be stubbed or the real one runs
        // against the relaxed ApiClient
        mockkObject(GetItemsRequestHandler)
        mockkObject(GetArtistsHandler)
        mockkObject(GetAlbumArtistsHandler)
        mockkObject(GetPersonsHandler)
        coEvery { GetItemsRequestHandler.execute(mockApi, capture(itemsRequest)) } returns
            successQueryResult(totalRecordCount = LIBRARY_ITEM_COUNT)
        coEvery { GetArtistsHandler.execute(mockApi, capture(artistsRequest)) } returns
            successQueryResult(totalRecordCount = ARTIST_COUNT)
        coEvery { GetAlbumArtistsHandler.execute(mockApi, capture(albumArtistsRequest)) } returns
            successQueryResult(totalRecordCount = ALBUM_ARTIST_COUNT)
        coEvery { GetPersonsHandler.execute(mockApi, any()) } returns
            successQueryResult(totalRecordCount = PERSON_COUNT)
    }

    @After
    fun tearDown() {
        sortAndDirection = null
        WholphinDispatchers.reset()
        unmockkObject(GetItemsRequestHandler)
        unmockkObject(GetArtistsHandler)
        unmockkObject(GetAlbumArtistsHandler)
        unmockkObject(GetPersonsHandler)
    }

    private fun createViewModel(
        filter: GetItemsFilter,
        viewOptions: ViewOptions = ViewOptionsSquare,
    ) = CollectionFolderViewModel(
        savedStateHandle = SavedStateHandle(),
        api = mockApi,
        context = mockk(relaxed = true),
        serverRepository = mockServerRepository,
        libraryDisplayInfoDao = mockk(relaxed = true),
        favoriteWatchManager = mockk(relaxed = true),
        backdropService = mockk(relaxed = true),
        navigationManager = mockk(relaxed = true),
        themeSongPlayer = mockk(relaxed = true),
        userPreferencesService = mockk(relaxed = true),
        mediaManagementService = mockMediaManagementService,
        musicService = mockk(relaxed = true),
        streamChoiceService = mockk(relaxed = true),
        serverReportService = mockk(relaxed = true),
        filterOptionCache = mockk(relaxed = true),
        userDataService = UserDataService(mockApi),
        itemId = libraryId.toString(),
        initialSortAndDirection = sortAndDirection,
        recursive = true,
        collectionFilter = CollectionFolderFilter(filter = filter),
        useSeriesForPrimary = false,
        defaultViewOptions = viewOptions,
    )

    /** Counting via /Items would return every song and album, overshooting the artist grid */
    @Test
    fun `positionOfLetter counts artists for the ARTIST override`() =
        runTest(testDispatcher) {
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.ARTIST))
            advanceUntilIdle()

            val position = viewModel.positionOfLetter('K')

            assertEquals(ARTIST_COUNT, position)
            assertEquals("K", artistsRequest.captured.nameLessThan)
            assertEquals(libraryId, artistsRequest.captured.parentId)
            assertEquals(0, artistsRequest.captured.limit)

            // Counting library items rather than artists is the bug this guards against
            coVerify(exactly = 0) { GetItemsRequestHandler.execute(any(), any<GetItemsRequest>()) }
        }

    @Test
    fun `positionOfLetter counts album artists for the ALBUM_ARTIST source`() =
        runTest(testDispatcher) {
            val viewModel =
                createViewModel(
                    GetItemsFilter(override = GetItemsFilterOverride.ARTIST),
                    ViewOptionsSquare.copy(extras = ViewOptionsExtras.MusicLibrary(ArtistSource.ALBUM_ARTIST)),
                )
            advanceUntilIdle()

            val position = viewModel.positionOfLetter('K')

            assertEquals(ALBUM_ARTIST_COUNT, position)
            assertEquals("K", albumArtistsRequest.captured.nameLessThan)
            assertEquals(libraryId, albumArtistsRequest.captured.parentId)
            coVerify(exactly = 0) { GetArtistsHandler.execute(any(), any<GetArtistsRequest>()) }
        }

    @Test
    fun `changing the artist source reloads from the album artists endpoint`() =
        runTest(testDispatcher) {
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.ARTIST))
            advanceUntilIdle()
            coVerify(exactly = 0) { GetAlbumArtistsHandler.execute(any(), any<GetAlbumArtistsRequest>()) }

            viewModel.saveViewOptions(ViewOptionsSquare.copy(extras = ViewOptionsExtras.MusicLibrary(ArtistSource.ALBUM_ARTIST)))
            advanceUntilIdle()

            coVerify { GetAlbumArtistsHandler.execute(any(), any<GetAlbumArtistsRequest>()) }
        }

    /**
     * Without SortName, the alphabet highlight falls back to Name and highlights "T" for artists
     * like "The Beatles" even though the grid sorts them under "B".
     */
    @Test
    fun `artist pager requests SortName for alphabet highlighting`() =
        runTest(testDispatcher) {
            createViewModel(GetItemsFilter(override = GetItemsFilterOverride.ARTIST))
            advanceUntilIdle()

            assertTrue(ItemFields.SORT_NAME in artistsRequest.captured.fields.orEmpty())
        }

    /**
     * /Persons has no nameLessThan or startIndex, so counting up to a letter is not expressible.
     * Falling back to /Items would count media rather than people, ie the same defect as the artist
     * grid, so guard against it even though no screen currently sorts people by name.
     */
    @Test
    fun `positionOfLetter does not fall back to counting items for the PERSON override`() =
        runTest(testDispatcher) {
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.PERSON))
            advanceUntilIdle()

            val position = viewModel.positionOfLetter('K')

            assertEquals(null, position)
            coVerify(exactly = 0) { GetItemsRequestHandler.execute(any(), any<GetItemsRequest>()) }
            coVerify(exactly = 0) { GetArtistsHandler.execute(any(), any<GetArtistsRequest>()) }
        }

    @Test
    fun `positionOfLetter counts items for the NONE override`() =
        runTest(testDispatcher) {
            val viewModel =
                createViewModel(
                    GetItemsFilter(
                        override = GetItemsFilterOverride.NONE,
                        includeItemTypes = listOf(BaseItemKind.MUSIC_ALBUM),
                    ),
                )
            advanceUntilIdle()

            val position = viewModel.positionOfLetter('K')

            assertEquals(LIBRARY_ITEM_COUNT, position)
            assertEquals("K", itemsRequest.captured.nameLessThan)
            assertEquals(libraryId, itemsRequest.captured.parentId)
            assertEquals(0, itemsRequest.captured.limit)
        }

    @Test
    fun `positionOfLetter reverses items offset for descending sort`() =
        runTest(testDispatcher) {
            sortAndDirection = SortAndDirection(ItemSortBy.SORT_NAME, SortOrder.DESCENDING)
            val requests = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } coAnswers {
                successQueryResult(totalRecordCount = if (requests.last().nameLessThan == null) 100 else 40)
            }
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.NONE))
            advanceUntilIdle()
            requests.clear()

            assertEquals(60, viewModel.positionOfLetter('K'))
            assertEquals(1, requests.size)
            assertEquals("K", requests[0].nameLessThan)
        }

    @Test
    fun `positionOfLetter reverses artist offset for descending sort`() =
        runTest(testDispatcher) {
            sortAndDirection = SortAndDirection(ItemSortBy.SORT_NAME, SortOrder.DESCENDING)
            val requests = mutableListOf<GetArtistsRequest>()
            coEvery { GetArtistsHandler.execute(mockApi, capture(requests)) } coAnswers {
                successQueryResult(totalRecordCount = if (requests.last().nameLessThan == null) 10 else 3)
            }
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.ARTIST))
            advanceUntilIdle()
            requests.clear()

            assertEquals(7, viewModel.positionOfLetter('K'))
            assertEquals(1, requests.size)
            assertEquals("K", requests[0].nameLessThan)
        }

    @Test
    fun `descending position stays in bounds when the letter has no earlier titles`() =
        runTest(testDispatcher) {
            sortAndDirection = SortAndDirection(ItemSortBy.SORT_NAME, SortOrder.DESCENDING)
            val requests = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } coAnswers {
                successQueryResult(totalRecordCount = if (requests.last().nameLessThan == null) 12 else 0)
            }
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.NONE))
            advanceUntilIdle()

            assertEquals(11, viewModel.positionOfLetter('A'))
        }

    companion object {
        private const val LIBRARY_ITEM_COUNT = 7315
        private const val ARTIST_COUNT = 730
        private const val ALBUM_ARTIST_COUNT = 215
        private const val PERSON_COUNT = 12
    }
}
