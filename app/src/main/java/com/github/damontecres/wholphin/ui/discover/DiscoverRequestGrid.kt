package com.github.damontecres.wholphin.ui.discover

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.filter.DiscoverFilter
import com.github.damontecres.wholphin.data.filter.DiscoverFilterBy
import com.github.damontecres.wholphin.data.filter.DiscoverSort
import com.github.damontecres.wholphin.data.filter.DiscoverSortAndDirection
import com.github.damontecres.wholphin.data.filter.FilterValueOption
import com.github.damontecres.wholphin.data.filter.discoverMovieFilters
import com.github.damontecres.wholphin.data.filter.discoverTvFilters
import com.github.damontecres.wholphin.data.model.DiscoverDisplayInfo
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrPermission
import com.github.damontecres.wholphin.data.model.hasPermission
import com.github.damontecres.wholphin.services.FilterOptionCache
import com.github.damontecres.wholphin.services.KeyValueService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SeerrApi
import com.github.damontecres.wholphin.services.SeerrServerRepository
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.ui.cards.DiscoverItemCard
import com.github.damontecres.wholphin.ui.components.ErrorMessage
import com.github.damontecres.wholphin.ui.components.LoadingPage
import com.github.damontecres.wholphin.ui.detail.CardGrid
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.tryRequestFocus
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.DiscoverMovieRequestHandler
import com.github.damontecres.wholphin.util.DiscoverRequestList
import com.github.damontecres.wholphin.util.DiscoverRequestType
import com.github.damontecres.wholphin.util.DiscoverTvRequestHandler
import com.github.damontecres.wholphin.util.TrendingRequestHandler
import com.github.damontecres.wholphin.util.UpcomingMovieRequestHandler
import com.github.damontecres.wholphin.util.UpcomingTvRequestHandler
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import timber.log.Timber

@HiltViewModel(assistedFactory = DiscoverRequestViewModel.Factory::class)
class DiscoverRequestViewModel
    @AssistedInject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val seerrService: SeerrService,
        private val seerrServerRepository: SeerrServerRepository,
        private val serverRepository: ServerRepository,
        val navigationManager: NavigationManager,
        private val api: SeerrApi,
        private val filterOptionCache: FilterOptionCache,
        private val keyValueService: KeyValueService,
        @Assisted val type: DiscoverRequestType,
        @Assisted startIndex: Int,
        @Assisted initialFilter: DiscoverFilter,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(
                type: DiscoverRequestType,
                startIndex: Int,
                initialFilter: DiscoverFilter,
            ): DiscoverRequestViewModel
        }

        private val _state = MutableStateFlow(DiscoverRequestState())
        val state: StateFlow<DiscoverRequestState> = _state

        // A page opened with a filter always uses it, instead of the saved sort & filter
        private val hasInitialFilter = initialFilter != DiscoverFilter()

        private val discoverDisplayKey = "discover_display_${type.name}"

        init {
            viewModelScope.launchDefault {
                val displayInfo =
                    if (hasInitialFilter) {
                        null
                    } else if (type == DiscoverRequestType.DISCOVER_TV || type == DiscoverRequestType.DISCOVER_MOVIES) {
                        val userId = serverRepository.currentUser?.id ?: return@launchDefault
                        keyValueService
                            .get(
                                userId = userId,
                                key = discoverDisplayKey,
                                DiscoverDisplayInfo(
                                    sort = DiscoverSortAndDirection(),
                                    filter = DiscoverFilter(),
                                ),
                            ).firstOrNull()
                    } else {
                        null
                    }
                val (sortOptions, potentialFilterOptions) =
                    when (type) {
                        DiscoverRequestType.DISCOVER_TV -> DiscoverSort.entries.toList() to discoverTvFilters
                        DiscoverRequestType.DISCOVER_MOVIES -> DiscoverSort.entries.toList() to discoverMovieFilters
                        DiscoverRequestType.TRENDING -> emptyList<DiscoverSort>() to emptyList()
                        DiscoverRequestType.UPCOMING_TV -> emptyList<DiscoverSort>() to emptyList()
                        DiscoverRequestType.UPCOMING_MOVIES -> emptyList<DiscoverSort>() to emptyList()
                        DiscoverRequestType.UNKNOWN -> emptyList<DiscoverSort>() to emptyList()
                    }
                val sortAndDirection =
                    when (type) {
                        DiscoverRequestType.DISCOVER_TV,
                        DiscoverRequestType.DISCOVER_MOVIES,
                        -> displayInfo?.sort ?: initialFilter.sortBy ?: DiscoverSortAndDirection()

                        DiscoverRequestType.TRENDING,
                        DiscoverRequestType.UPCOMING_TV,
                        DiscoverRequestType.UPCOMING_MOVIES,
                        DiscoverRequestType.UNKNOWN,
                        -> DiscoverSortAndDirection()
                    }
                val filter =
                    when (type) {
                        DiscoverRequestType.DISCOVER_TV,
                        DiscoverRequestType.DISCOVER_MOVIES,
                        -> displayInfo?.filter ?: initialFilter

                        DiscoverRequestType.TRENDING,
                        DiscoverRequestType.UPCOMING_TV,
                        DiscoverRequestType.UPCOMING_MOVIES,
                        DiscoverRequestType.UNKNOWN,
                        -> initialFilter
                    }

                val filterOptions =
                    if (potentialFilterOptions.isNotEmpty()) {
                        // If the initial filter includes filtering (eg genres), then don't allow for changing it
                        potentialFilterOptions.filter { it.get(initialFilter) == null }
                    } else {
                        potentialFilterOptions
                    }
                _state.update {
                    it.copy(
                        startIndex = startIndex,
                        sortOptions = sortOptions,
                        filterOptions = filterOptions,
                        sortAndDirection = sortAndDirection,
                        filter = filter,
                    )
                }
                fetchData(sortAndDirection, filter, startIndex)
            }
        }

        private var fetchJob: Job? = null

        private suspend fun fetchData(
            sortAndDirection: DiscoverSortAndDirection,
            filter: DiscoverFilter,
            startIndex: Int = 0,
        ) {
            fetchJob?.cancel()
            try {
                seerrServerRepository.refreshSettings()
                val server = seerrServerRepository.current.first() ?: return
                val hideBlocklisted =
                    !server.config.hasPermission(SeerrPermission.MANAGE_BLOCKLIST) ||
                        server.serverConfig.hideBlocklisted == true

                _state.update {
                    it.copy(
                        filter = filter,
                        sortAndDirection = sortAndDirection,
                        loading = DataLoadingState.Loading,
                    )
                }
                val filter = filter.copy(sortBy = sortAndDirection)
                fetchJob =
                    viewModelScope.launchDefault {
                        val pager =
                            when (type) {
                                DiscoverRequestType.DISCOVER_TV -> {
                                    DiscoverRequestList(
                                        api,
                                        DiscoverTvRequestHandler(filter),
                                        seerrService::createDiscoverItem,
                                        viewModelScope,
                                        hideBlocklisted,
                                    )
                                }

                                DiscoverRequestType.DISCOVER_MOVIES -> {
                                    DiscoverRequestList(
                                        api,
                                        DiscoverMovieRequestHandler(filter),
                                        seerrService::createDiscoverItem,
                                        viewModelScope,
                                        hideBlocklisted,
                                    )
                                }

                                DiscoverRequestType.TRENDING -> {
                                    DiscoverRequestList(
                                        api,
                                        TrendingRequestHandler,
                                        seerrService::createDiscoverItem,
                                        viewModelScope,
                                        hideBlocklisted,
                                    )
                                }

                                DiscoverRequestType.UPCOMING_TV -> {
                                    DiscoverRequestList(
                                        api,
                                        UpcomingTvRequestHandler,
                                        seerrService::createDiscoverItem,
                                        viewModelScope,
                                        hideBlocklisted,
                                    )
                                }

                                DiscoverRequestType.UPCOMING_MOVIES -> {
                                    DiscoverRequestList(
                                        api,
                                        UpcomingMovieRequestHandler,
                                        seerrService::createDiscoverItem,
                                        viewModelScope,
                                        hideBlocklisted,
                                    )
                                }

                                DiscoverRequestType.UNKNOWN -> {
                                    throw IllegalArgumentException("Cannot display grid for DiscoverRequestType.UNKNOWN")
                                }
                            }.init(startIndex)
                        _state.update {
                            it.copy(
                                loading = DataLoadingState.Success(pager),
                            )
                        }
                    }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error initializing %s", type)
                _state.update {
                    it.copy(
                        loading = DataLoadingState.Error(ex),
                    )
                }
            }
        }

        fun onSortChange(newSort: DiscoverSortAndDirection) {
            viewModelScope.launchDefault {
                _state.update { it.copy(startIndex = 0) }
                updateSortAndFilter(newSort, state.value.filter)
                fetchData(newSort, state.value.filter)
            }
        }

        fun onFilterChange(newFilter: DiscoverFilter) {
            viewModelScope.launchDefault {
                _state.update { it.copy(startIndex = 0) }
                updateSortAndFilter(state.value.sortAndDirection, newFilter)
                fetchData(state.value.sortAndDirection, newFilter)
            }
        }

        private fun updateSortAndFilter(
            newSort: DiscoverSortAndDirection,
            newFilter: DiscoverFilter,
        ) {
            if (hasInitialFilter) return
            viewModelScope.launchIO {
                if (type == DiscoverRequestType.DISCOVER_TV || type == DiscoverRequestType.DISCOVER_MOVIES) {
                    val userId = serverRepository.currentUser?.id ?: return@launchIO
                    val displayInfo = DiscoverDisplayInfo(newSort, newFilter)
                    keyValueService.save(userId, discoverDisplayKey, displayInfo)
                }
            }
        }

        suspend fun getPossibleFilterValues(filter: DiscoverFilterBy<*>): List<FilterValueOption> =
            filterOptionCache.getFilterOptionValues(null, filter)
    }

data class DiscoverRequestState(
    val loading: DataLoadingState<List<DiscoverItem?>> = DataLoadingState.Pending,
    val startIndex: Int = 0,
    val sortOptions: List<DiscoverSort> = emptyList(),
    val filterOptions: List<DiscoverFilterBy<*>> = emptyList(),
    val filter: DiscoverFilter = DiscoverFilter(),
    val sortAndDirection: DiscoverSortAndDirection = DiscoverSortAndDirection(),
)

@Composable
fun DiscoverRequestGrid(
    destination: Destination.DiscoverMoreResult,
    showTitle: Boolean,
    positionCallback: (columns: Int, position: Int) -> Unit,
    modifier: Modifier = Modifier,
    viewModelKey: String? = null,
    viewModel: DiscoverRequestViewModel =
        hiltViewModel<DiscoverRequestViewModel, DiscoverRequestViewModel.Factory>(
            key = viewModelKey,
            creationCallback = {
                it.create(
                    destination.type,
                    destination.startIndex,
                    destination.initialFilter,
                )
            },
        ),
) {
    val state by viewModel.state.collectAsState()

    var showHeader by rememberSaveable { mutableStateOf(state.startIndex < 6) }
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        DiscoverGridHeader(
            showHeader = showHeader,
            showTitle = showTitle,
            title =
                destination.titleOverride?.getString()
                    ?: stringResource(destination.type.stringRes),
            sortAndDirection = state.sortAndDirection,
            onSortChange = viewModel::onSortChange,
            sortOptions = state.sortOptions,
            getPossibleFilterValues = viewModel::getPossibleFilterValues,
            onClickShowViewOptions = {},
            currentFilter = state.filter,
            filterOptions = state.filterOptions,
            onFilterChange = viewModel::onFilterChange,
            modifier = Modifier.fillMaxWidth(),
        )
        when (val s = state.loading) {
            DataLoadingState.Pending,
            DataLoadingState.Loading,
            -> {
                LoadingPage(Modifier)
            }

            is DataLoadingState.Error -> {
                ErrorMessage(s, Modifier)
            }

            is DataLoadingState.Success<List<DiscoverItem?>> -> {
                val gridFocusRequester = remember { FocusRequester() }
                LaunchedEffect(Unit) { gridFocusRequester.tryRequestFocus() }
                CardGrid(
                    initialPosition = state.startIndex,
                    pager = s.data,
                    onClickItem = { index, item ->
                        viewModel.navigationManager.navigateTo(item.destination)
                    },
                    onLongClickItem = { index, item -> },
                    onClickPlay = { _, _ -> },
                    letterPosition = { 0 },
                    gridFocusRequester = gridFocusRequester,
                    showJumpButtons = false,
                    showLetterButtons = false,
                    cardContent = { (item, index, onClick, onLongClick, widthPx, mod) ->
                        DiscoverItemCard(
                            item = item,
                            onClick = onClick,
                            onLongClick = onLongClick,
                            modifier = mod,
                            width = Dp.Unspecified,
                        )
                    },
                    columns = 6,
                    positionCallback = { columns, index ->
                        showHeader = index < columns
                        positionCallback.invoke(columns, index)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
