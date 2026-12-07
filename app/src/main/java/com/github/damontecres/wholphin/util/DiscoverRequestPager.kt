package com.github.damontecres.wholphin.util

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.api.seerr.model.MovieResult
import com.github.damontecres.wholphin.api.seerr.model.TvResult
import com.github.damontecres.wholphin.data.filter.DiscoverFilter
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.services.SeerrApi
import com.github.damontecres.wholphin.services.SeerrSearchResult
import com.github.damontecres.wholphin.ui.discover.discoverGenreTitle
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.ui.util.StringProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.util.function.Predicate

/**
 * A [RequestPager] for Seerr server queries
 */
class DiscoverRequestPager<T>(
    private val api: SeerrApi,
    val requestHandler: DiscoverRequestHandler<T>,
    val transform: suspend (T) -> DiscoverItem,
    scope: CoroutineScope,
    pageSize: Int = SEERR_PAGE_SIZE,
    cacheSize: Long = 16,
) : RequestPager<DiscoverItem>(scope, pageSize, cacheSize) {
    override suspend fun init(initialPosition: Int): DiscoverRequestPager<T> = super.init(initialPosition) as DiscoverRequestPager<T>

    override suspend fun fetchPage(
        pageNumber: Int,
        includeTotalCount: Boolean,
    ): QueryResult<DiscoverItem> {
        val result = requestHandler.execute(api, pageNumber + 1) // Seerr pages are 1-indexed
        val transformed = result.items.map { transform.invoke(it) }
        return QueryResult(transformed, result.totalCount)
    }
}

const val SEERR_PAGE_SIZE = 20

enum class DiscoverRequestType(
    @param:StringRes val stringRes: Int,
) {
    DISCOVER_TV(R.string.discover_tv),
    DISCOVER_MOVIES(R.string.discover_movies),
    TRENDING(R.string.trending),
    UPCOMING_TV(R.string.upcoming_tv),
    UPCOMING_MOVIES(R.string.upcoming_movies),
    UNKNOWN(R.string.unknown),
}

@Serializable
sealed interface DiscoverPagerType {
    val title: StringProvider

    @Serializable
    data class RequestType(
        val type: DiscoverRequestType,
    ) : DiscoverPagerType {
        override val title: StringProvider = ResStringProvider(type.stringRes)
    }

    @Serializable
    data class Genre(
        val genreId: Int,
        val name: String,
        val type: SeerrItemType,
    ) : DiscoverPagerType {
        override val title: StringProvider = discoverGenreTitle(name, type)
    }
}

/**
 * Specifies how a [RequestPager] should prepare and execute API calls
 */
interface DiscoverRequestHandler<T> {
    suspend fun execute(
        api: SeerrApi,
        pageNumber: Int,
    ): QueryResult<T>
}

class DiscoverTvRequestHandler(
    val filter: DiscoverFilter = DiscoverFilter(),
) : DiscoverRequestHandler<TvResult> {
    override suspend fun execute(
        api: SeerrApi,
        pageNumber: Int,
    ): QueryResult<TvResult> =
        filter.discoverTv(api.api.searchApi, pageNumber).let {
            QueryResult(it.results.orEmpty(), it.totalResults ?: 0)
        }
}

class DiscoverMovieRequestHandler(
    val filter: DiscoverFilter = DiscoverFilter(),
) : DiscoverRequestHandler<MovieResult> {
    override suspend fun execute(
        api: SeerrApi,
        pageNumber: Int,
    ): QueryResult<MovieResult> =
        filter.discoverMovies(api.api.searchApi, pageNumber).let {
            QueryResult(it.results.orEmpty(), it.totalResults ?: 0)
        }
}

val TrendingRequestHandler =
    object : DiscoverRequestHandler<SeerrSearchResult> {
        override suspend fun execute(
            api: SeerrApi,
            pageNumber: Int,
        ): QueryResult<SeerrSearchResult> =
            api.api.searchApi.discoverTrendingGet(page = pageNumber).let {
                QueryResult(it.results.orEmpty(), it.totalResults ?: 0)
            }
    }

val UpcomingTvRequestHandler =
    object : DiscoverRequestHandler<TvResult> {
        override suspend fun execute(
            api: SeerrApi,
            pageNumber: Int,
        ): QueryResult<TvResult> =
            api.api.searchApi.discoverTvUpcomingGet(page = pageNumber).let {
                QueryResult(it.results.orEmpty(), it.totalResults ?: 0)
            }
    }

val UpcomingMovieRequestHandler =
    object : DiscoverRequestHandler<MovieResult> {
        override suspend fun execute(
            api: SeerrApi,
            pageNumber: Int,
        ): QueryResult<MovieResult> =
            api.api.searchApi.discoverMoviesUpcomingGet(page = pageNumber).let {
                QueryResult(it.results.orEmpty(), it.totalResults ?: 0)
            }
    }

class DiscoverRequestPager2<T>(
    private val api: SeerrApi,
    private val requestHandler: DiscoverRequestHandler<T>,
    private val transform: suspend (T) -> DiscoverItem,
    private val scope: CoroutineScope,
    private val hideBlocklistedItems: Boolean,
    private val filter: (T) -> Boolean = { true },
    private val pageSize: Int = SEERR_PAGE_SIZE,
) : AbstractList<DiscoverItem?>(),
    BlockingList<DiscoverItem?> {
    private var totalCount by mutableIntStateOf(-1)
    private val mutex = Mutex()
    private var items = mutableStateListOf<DiscoverItem>()
    private val itemIds = mutableSetOf<Int>()

    override val size: Int
        get() = totalCount

    private var pagesFetched = 0

    suspend fun init(initialPosition: Int = 0): DiscoverRequestPager2<T> {
        if (totalCount < 0) {
            fetchPageBlocking(initialPosition)
        }
        return this
    }

    override operator fun get(index: Int): DiscoverItem? {
        when (index) {
            in items.indices -> {
                return items[index]
            }

            in 0..<totalCount -> {
                scope.launch(ExceptionHandler() + WholphinDispatchers.IO) { fetchPageBlocking(index) }
                return null
            }

            else -> {
                throw IndexOutOfBoundsException("$index of $totalCount")
            }
        }
    }

    private suspend fun fetchPageBlocking(position: Int) {
        mutex.withLock {
            val pageNumber = position / pageSize + 1 // Seerr pages are 1-indexed
            ((pagesFetched + 1)..pageNumber).forEach { pageNumber ->
                Timber.v("fetchPage: $pageNumber")
                val rawResult = requestHandler.execute(api, pageNumber)
                val result =
                    rawResult.items
                        .filter(filter)
                        .map { transform.invoke(it) }
                        .distinctBy { it.id }
                        .filter { it.id !in itemIds }
                        .let { list ->
                            if (hideBlocklistedItems) {
                                list.filter { it.availability != SeerrAvailability.BLOCKLISTED }
                            } else {
                                list
                            }
                        }
                totalCount = rawResult.totalCount ?: result.size
                itemIds.addAll(result.map { it.id })
                items.addAll(result)
            }
            pagesFetched = pageNumber
        }
    }

    override suspend fun getBlocking(index: Int): DiscoverItem? {
        when (index) {
            in items.indices -> {
                return items[index]
            }

            in 0..<totalCount -> {
                fetchPageBlocking(index)
                return items.getOrNull(index)
            }

            else -> {
                throw IndexOutOfBoundsException("$index of $totalCount")
            }
        }
    }

    override suspend fun indexOfBlocking(predicate: Predicate<DiscoverItem?>): Int {
        init(0)
        for (i in 0 until totalCount) {
            val currentItem = getBlocking(i)
            if (currentItem != null && predicate.test(currentItem)) {
                return i
            }
        }
        return -1
    }
}
