package com.github.damontecres.wholphin.util

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.withUserData
import com.github.damontecres.wholphin.services.UserDataUpdate
import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.extensions.artistApi
import org.jellyfin.sdk.api.client.extensions.genreApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.api.client.extensions.personApi
import org.jellyfin.sdk.api.client.extensions.playlistApi
import org.jellyfin.sdk.api.client.extensions.showApi
import org.jellyfin.sdk.api.client.extensions.studioApi
import org.jellyfin.sdk.api.client.extensions.suggestionApi
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.GetProgramsDto
import org.jellyfin.sdk.model.api.request.GetAlbumArtistsRequest
import org.jellyfin.sdk.model.api.request.GetArtistsRequest
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetGenresRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetLiveTvChannelsRequest
import org.jellyfin.sdk.model.api.request.GetNextUpRequest
import org.jellyfin.sdk.model.api.request.GetPersonsRequest
import org.jellyfin.sdk.model.api.request.GetPlaylistItemsRequest
import org.jellyfin.sdk.model.api.request.GetRecordingsRequest
import org.jellyfin.sdk.model.api.request.GetResumeItemsRequest
import org.jellyfin.sdk.model.api.request.GetStudiosRequest
import org.jellyfin.sdk.model.api.request.GetSuggestionsRequest
import timber.log.Timber
import java.util.UUID

/**
 * A [RequestPager] for Jellyfin server queries
 */
class ApiRequestPager<T>(
    val api: ApiClient,
    val request: T,
    val requestHandler: RequestHandler<T>,
    scope: CoroutineScope,
    pageSize: Int = DEFAULT_PAGE_SIZE,
    cacheSize: Long = 8,
    private val useSeriesForPrimary: Boolean = false,
) : RequestPager<BaseItem>(scope, pageSize, cacheSize) {
    override suspend fun init(initialPosition: Int): ApiRequestPager<T> = super.init(initialPosition) as ApiRequestPager<T>

    override suspend fun fetchPage(
        pageNumber: Int,
        includeTotalCount: Boolean,
    ): QueryResult<BaseItem> {
        val newRequest =
            requestHandler.prepare(
                request,
                pageNumber * pageSize,
                pageSize,
                includeTotalCount,
            )
        val result = requestHandler.execute(api, newRequest).content
        val data = mutableListOf<BaseItem>()
        result.items.forEach { data.add(BaseItem(it, useSeriesForPrimary)) }
        return QueryResult(data, result.totalRecordCount)
    }

    suspend fun refreshItem(
        position: Int,
        itemId: UUID,
    ) {
        mutex.withLock {
            val item =
                api.libraryApi.getItem(itemId).content.let {
                    BaseItem.from(
                        it,
                        api,
                        useSeriesForPrimary,
                    )
                }
            val pageNumber = position / pageSize
            val index = position - pageNumber * pageSize
            val page = cachedPages.getIfPresent(pageNumber)
            if (page != null && index in page.indices) {
                page[index] = item
                cachedPages.put(pageNumber, page)
                items = ItemList(size, pageSize, cachedPages.asMap())
            }
        }
    }

    /**
     * Apply a [UserDataUpdate] to the cached items: items with the id get the new user data, a
     * series the update belongs to is fetched again (its played state and counts may have changed).
     */
    suspend fun applyUserData(update: UserDataUpdate) {
        val patched =
            replaceCached { if (it.id == update.itemId) it.withUserData(update.userData) else null }
        val seriesPositions =
            update.seriesId?.let { seriesId -> cachedPositions { it.id == seriesId } }.orEmpty()
        seriesPositions.forEach { refreshItem(it, update.seriesId!!) }
        Timber.v("applyUserData %s: patched=%s, series=%s", update.itemId, patched, seriesPositions)
    }

    /**
     * Dumps the cache for all the pages at or after the given position and fetches a new page
     */
    suspend fun refreshPagesAfter(position: Int) {
        val pageNumber = position / pageSize
        cachedPages.asMap().apply {
            keys.forEach { pageKey ->
                if (pageKey >= pageNumber) {
                    if (DEBUG) Timber.v("refreshPagesAfter: dropping %s", pageKey)
                    remove(pageKey)
                }
            }
        }
        fetchPageBlocking(position, true)
    }
}

/**
 * Specifies how a [RequestPager] should prepare and execute API calls
 */
@Serializable
sealed interface RequestHandler<T> {
    /**
     * Prepare the given request with the specified parameters (eg which page to fetch)
     */
    fun prepare(
        request: T,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): T

    /**
     * Execute the given request
     */
    suspend fun execute(
        api: ApiClient,
        request: T,
    ): Response<BaseItemDtoQueryResult>

    /**
     * Count the total number of possible results for the request.
     *
     * [request] should be efficient and use `limit = 0` and `enableTotalRecordCount = true`
     */
    suspend fun countMatching(
        api: ApiClient,
        request: T,
    ): Int {
        val result by execute(api, request)
        return result.totalRecordCount
    }
}

@Serializable
object GetItemsRequestHandler : RequestHandler<GetItemsRequest> {
    override fun prepare(
        request: GetItemsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetItemsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetItemsRequest,
    ): Response<BaseItemDtoQueryResult> = api.libraryApi.getItems(request)
}

@Serializable
object GetEpisodesRequestHandler : RequestHandler<GetEpisodesRequest> {
    override fun prepare(
        request: GetEpisodesRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetEpisodesRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetEpisodesRequest,
    ): Response<BaseItemDtoQueryResult> = api.showApi.getEpisodes(request)
}

@Serializable
object GetResumeItemsRequestHandler : RequestHandler<GetResumeItemsRequest> {
    override fun prepare(
        request: GetResumeItemsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetResumeItemsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetResumeItemsRequest,
    ): Response<BaseItemDtoQueryResult> = api.libraryApi.getResumeItems(request)
}

@Serializable
object GetNextUpRequestHandler : RequestHandler<GetNextUpRequest> {
    override fun prepare(
        request: GetNextUpRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetNextUpRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetNextUpRequest,
    ): Response<BaseItemDtoQueryResult> = api.showApi.getNextUp(request)
}

@Serializable
object GetSuggestionsRequestHandler : RequestHandler<GetSuggestionsRequest> {
    override fun prepare(
        request: GetSuggestionsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetSuggestionsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetSuggestionsRequest,
    ): Response<BaseItemDtoQueryResult> = api.suggestionApi.getSuggestions(request)
}

@Serializable
object GetPlaylistItemsRequestHandler : RequestHandler<GetPlaylistItemsRequest> {
    override fun prepare(
        request: GetPlaylistItemsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetPlaylistItemsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetPlaylistItemsRequest,
    ): Response<BaseItemDtoQueryResult> = api.playlistApi.getPlaylistItems(request)
}

@Serializable
object GetGenresRequestHandler : RequestHandler<GetGenresRequest> {
    override fun prepare(
        request: GetGenresRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetGenresRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetGenresRequest,
    ): Response<BaseItemDtoQueryResult> = api.genreApi.getGenres(request)
}

@Serializable
object GetProgramsDtoHandler : RequestHandler<GetProgramsDto> {
    override fun prepare(
        request: GetProgramsDto,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetProgramsDto =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetProgramsDto,
    ): Response<BaseItemDtoQueryResult> = api.liveTvApi.getPrograms(request)
}

@Serializable
object GetPersonsHandler : RequestHandler<GetPersonsRequest> {
    override fun prepare(
        request: GetPersonsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetPersonsRequest =
        request.copy(
//                startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetPersonsRequest,
    ): Response<BaseItemDtoQueryResult> = api.personApi.getPersons((request))
}

@Serializable
object GetStudiosRequestHandler : RequestHandler<GetStudiosRequest> {
    override fun prepare(
        request: GetStudiosRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetStudiosRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetStudiosRequest,
    ): Response<BaseItemDtoQueryResult> = api.studioApi.getStudios(request)
}

@Serializable
object GetRecordingsRequestHandler : RequestHandler<GetRecordingsRequest> {
    override fun prepare(
        request: GetRecordingsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetRecordingsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetRecordingsRequest,
    ): Response<BaseItemDtoQueryResult> = api.liveTvApi.getRecordings(request)
}

@Serializable
object GetLiveTvChannelsRequestHandler : RequestHandler<GetLiveTvChannelsRequest> {
    override fun prepare(
        request: GetLiveTvChannelsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetLiveTvChannelsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
//                enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetLiveTvChannelsRequest,
    ): Response<BaseItemDtoQueryResult> = api.liveTvApi.getLiveTvChannels(request)
}

@Serializable
object GetArtistsHandler : RequestHandler<GetArtistsRequest> {
    override fun prepare(
        request: GetArtistsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetArtistsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetArtistsRequest,
    ): Response<BaseItemDtoQueryResult> = api.artistApi.getArtists((request))
}

@Serializable
object GetAlbumArtistsHandler : RequestHandler<GetAlbumArtistsRequest> {
    override fun prepare(
        request: GetAlbumArtistsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetAlbumArtistsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetAlbumArtistsRequest,
    ): Response<BaseItemDtoQueryResult> = api.artistApi.getAlbumArtists(request)
}

val requestSerializersModule =
    SerializersModule {
        polymorphic(Any::class) {
            subclass(GetItemsRequest::class)
            subclass(GetEpisodesRequest::class)
            subclass(GetResumeItemsRequest::class)
            subclass(GetNextUpRequest::class)
            subclass(GetSuggestionsRequest::class)
            subclass(GetPlaylistItemsRequest::class)
            subclass(GetGenresRequest::class)
            subclass(GetProgramsDto::class)
            subclass(GetPersonsRequest::class)
            subclass(GetStudiosRequest::class)
            subclass(GetRecordingsRequest::class)
            subclass(GetLiveTvChannelsRequest::class)
            subclass(GetArtistsRequest::class)
            subclass(GetAlbumArtistsRequest::class)
        }
    }
