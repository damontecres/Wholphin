package com.github.damontecres.wholphin.ui.providers

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.filter.DiscoverFilter
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.QuickDetailsData
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.ui.components.HeaderUtils
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.discover.DiscoverRow
import com.github.damontecres.wholphin.ui.discover.DiscoverRowData
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.listToDotString
import com.github.damontecres.wholphin.ui.main.HomePageHeader
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.rememberPosition
import com.github.damontecres.wholphin.ui.tryRequestFocus
import com.github.damontecres.wholphin.ui.util.ResArgStringProvider
import com.github.damontecres.wholphin.ui.util.ScrollToTopBringIntoViewSpec
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.DiscoverRequestType
import com.github.damontecres.wholphin.util.successValue
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.time.LocalDate

@HiltViewModel(assistedFactory = ProviderViewModel.Factory::class)
class ProviderViewModel
    @AssistedInject
    constructor(
        private val seerrService: SeerrService,
        private val backdropService: BackdropService,
        val navigationManager: NavigationManager,
        @Assisted private val destination: Destination.Provider,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(destination: Destination.Provider): ProviderViewModel
        }

        private val rows = providerRows(destination.providerIds, LocalDate.now())

        private val _state =
            MutableStateFlow(
                rows.map {
                    ProviderRowState(
                        filter = it.filter,
                        data =
                            DiscoverRowData(
                                title = ResArgStringProvider(it.title, destination.name),
                                items = DataLoadingState.Pending,
                                type = DiscoverRequestType.DISCOVER_TV,
                            ),
                    )
                },
            )
        val state: StateFlow<List<ProviderRowState>> = _state

        init {
            rows.forEachIndexed { index, row -> loadRow(index, row.filter) }
        }

        private fun loadRow(
            index: Int,
            filter: DiscoverFilter,
        ) {
            viewModelScope.launchIO {
                updateRow(index, DataLoadingState.Loading)
                try {
                    val items =
                        filter
                            .discoverTv(seerrService.api.searchApi, 1)
                            .results
                            .orEmpty()
                            .map { seerrService.createDiscoverItem(it) }
                    updateRow(index, DataLoadingState.Success(items))
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error loading row %s for %s", index, destination.name)
                    updateRow(index, DataLoadingState.Error(ex))
                }
            }
        }

        private fun updateRow(
            index: Int,
            items: DataLoadingState<List<DiscoverItem>>,
        ) {
            _state.update { current ->
                current.mapIndexed { i, row ->
                    if (i == index) row.copy(data = row.data.copy(items = items)) else row
                }
            }
        }

        fun updateBackdrop(item: DiscoverItem?) {
            viewModelScope.launchIO {
                if (item != null) {
                    backdropService.submit("discover_${item.id}", item.backDropUrl)
                } else {
                    backdropService.clearBackdrop()
                }
            }
        }
    }

data class ProviderRowState(
    val filter: DiscoverFilter,
    val data: DiscoverRowData,
) {
    val items: List<DiscoverItem> get() = data.items.successValue.orEmpty()
    val isEmpty: Boolean get() = data.items is DataLoadingState.Success && items.isEmpty()
    val isFinished: Boolean
        get() = data.items is DataLoadingState.Success || data.items is DataLoadingState.Error
}

/**
 * The first row with something to focus on, or -1 while an earlier row is still loading
 */
private fun List<ProviderRowState>.firstFocusableRow(): Int {
    val index = indexOfFirst { it.items.isNotEmpty() }
    return if (index >= 0 && take(index).all { it.isFinished }) index else -1
}

/**
 * Shows rows of TV shows available on a single streaming service
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ProviderPage(
    preferences: UserPreferences,
    destination: Destination.Provider,
    modifier: Modifier = Modifier,
    viewModel: ProviderViewModel =
        hiltViewModel<ProviderViewModel, ProviderViewModel.Factory>(
            creationCallback = { it.create(destination) },
        ),
) {
    val rows by viewModel.state.collectAsState()
    val focusRequesters = remember(rows.size) { List(rows.size) { FocusRequester() } }
    var position by rememberPosition(0, -1)
    val focusedItem = rows.getOrNull(position.row)?.items?.getOrNull(position.column)
    LaunchedEffect(focusedItem) {
        viewModel.updateBackdrop(focusedItem)
    }

    var firstFocused by rememberSaveable { mutableStateOf(false) }
    val focusableRow = rows.firstFocusableRow()
    LaunchedEffect(focusableRow) {
        if (focusableRow >= 0) {
            val row = if (firstFocused) position.row else focusableRow
            if (focusRequesters.getOrNull(row)?.tryRequestFocus("provider") == true) {
                firstFocused = true
            }
        }
    }

    Column(modifier = modifier) {
        HomePageHeader(
            title = focusedItem?.title ?: destination.name,
            subtitle = focusedItem?.subtitle,
            overview = focusedItem?.overview,
            overviewTwoLines = false,
            quickDetails =
                remember(focusedItem) {
                    focusedItem?.let {
                        val year = it.releaseDate?.year?.toString()
                        QuickDetailsData(listToDotString(listOfNotNull(year), null, null))
                    }
                },
            timeRemaining = null,
            endsAt = null,
            showLogo = preferences.appPreferences.interfacePreferences.showLogos,
            logoImageUrl = focusedItem?.logoUrl,
            modifier =
                Modifier
                    .padding(
                        top = HeaderUtils.topPadding,
                        bottom = HeaderUtils.bottomPadding,
                        start = HeaderUtils.startPadding,
                    ).height(HeaderUtils.height),
        )

        // Leave space for the row title when scrolling
        val spaceAbovePx = with(LocalDensity.current) { 50.dp.toPx() }
        val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
        CompositionLocalProvider(
            LocalBringIntoViewSpec provides ScrollToTopBringIntoViewSpec(spaceAbovePx),
        ) {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 40.dp),
                modifier =
                    Modifier
                        .focusRestorer()
                        .fillMaxSize(),
            ) {
                rows.forEachIndexed { rowIndex, row ->
                    if (!row.isEmpty) {
                        item(key = rowIndex) {
                            CompositionLocalProvider(LocalBringIntoViewSpec provides defaultBringIntoViewSpec) {
                                DiscoverRow(
                                    row = row.data,
                                    onClickItem = { index, item ->
                                        position = RowColumn(rowIndex, index)
                                        viewModel.navigationManager.navigateTo(item.destination)
                                    },
                                    onLongClickItem = { _, _ -> },
                                    onCardFocus = { index -> position = RowColumn(rowIndex, index) },
                                    focusRequester = focusRequesters[rowIndex],
                                    enableViewMore = true,
                                    onClickViewMore = {
                                        position = RowColumn(rowIndex, row.items.size)
                                        viewModel.navigationManager.navigateTo(
                                            Destination.DiscoverMoreResult(
                                                type = row.data.type,
                                                startIndex = 0,
                                                initialFilter = row.filter,
                                                titleOverride = row.data.title,
                                            ),
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
