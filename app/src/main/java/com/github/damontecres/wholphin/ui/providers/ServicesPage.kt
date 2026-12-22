package com.github.damontecres.wholphin.ui.providers

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.services.streamahead.DISCOVER_REGION
import com.github.damontecres.wholphin.services.streamahead.StreamingService
import com.github.damontecres.wholphin.services.streamahead.findUkServices
import com.github.damontecres.wholphin.ui.cards.GenreCard
import com.github.damontecres.wholphin.ui.components.ErrorMessage
import com.github.damontecres.wholphin.ui.components.LoadingPage
import com.github.damontecres.wholphin.ui.detail.CardGrid
import com.github.damontecres.wholphin.ui.detail.CardGridItem
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.tryRequestFocus
import com.github.damontecres.wholphin.util.DataLoadingState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class ServicesViewModel
    @Inject
    constructor(
        private val seerrService: SeerrService,
        val navigationManager: NavigationManager,
    ) : ViewModel() {
        private val _state =
            MutableStateFlow<DataLoadingState<List<StreamingServiceItem>>>(DataLoadingState.Pending)
        val state: StateFlow<DataLoadingState<List<StreamingServiceItem>>> = _state

        init {
            viewModelScope.launchIO {
                _state.value = DataLoadingState.Loading
                try {
                    val providers =
                        seerrService.api.otherApi
                            .watchprovidersTvGet(DISCOVER_REGION)
                            .mapNotNull { provider ->
                                val id = provider.id
                                val name = provider.name
                                if (id != null && name != null) id to name else null
                            }
                    _state.value =
                        DataLoadingState.Success(findUkServices(providers).map(::StreamingServiceItem))
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error getting streaming services")
                    _state.value = DataLoadingState.Error(ex)
                }
            }
        }
    }

data class StreamingServiceItem(
    val service: StreamingService,
) : CardGridItem {
    // Gives each service its own stable card color
    val colorId: UUID = UUID.nameUUIDFromBytes(service.slug.toByteArray())
    override val gridId: String get() = service.slug
    override val playable: Boolean get() = false
    override val sortName: String get() = service.name
}

/**
 * Shows the main UK streaming services
 */
@Composable
fun ServicesPage(
    modifier: Modifier = Modifier,
    viewModel: ServicesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    when (val st = state) {
        DataLoadingState.Pending,
        DataLoadingState.Loading,
        -> {
            LoadingPage(modifier.focusable())
        }

        is DataLoadingState.Error -> {
            ErrorMessage(st, modifier.focusable())
        }

        is DataLoadingState.Success<List<StreamingServiceItem>> -> {
            if (st.data.isEmpty()) {
                ErrorMessage(stringResource(R.string.services_none), null, modifier.focusable())
            } else {
                ServicesGrid(
                    services = st.data,
                    onClick = {
                        viewModel.navigationManager.navigateTo(
                            Destination.Provider(it.name, it.providerIds),
                        )
                    },
                    modifier = modifier,
                )
            }
        }
    }
}

@Composable
private fun ServicesGrid(
    services: List<StreamingServiceItem>,
    onClick: (StreamingService) -> Unit,
    modifier: Modifier = Modifier,
) {
    val gridFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { gridFocusRequester.tryRequestFocus("services") }
    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier.padding(top = 32.dp),
    ) {
        Text(
            text = stringResource(R.string.services),
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 16.dp),
        )
        CardGrid(
            pager = services,
            onClickItem = { _, item -> onClick.invoke(item.service) },
            onLongClickItem = { _, _ -> },
            onClickPlay = { _, _ -> },
            letterPosition = { 0 },
            gridFocusRequester = gridFocusRequester,
            showJumpButtons = false,
            showLetterButtons = false,
            columns = 3,
            modifier = Modifier.fillMaxSize(),
            cardContent = { details ->
                GenreCard(
                    genreId = details.item?.colorId,
                    name = details.item?.service?.name,
                    imageUrl = null,
                    onClick = details.onClick,
                    onLongClick = details.onLongClick,
                    modifier = details.mod,
                )
            },
        )
    }
}
