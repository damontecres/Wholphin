package com.github.damontecres.wholphin.ui.main.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.HasHomeRowTitle
import com.github.damontecres.wholphin.data.model.HomePageSettings
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.HomeRowConfig.ContinueWatching
import com.github.damontecres.wholphin.data.model.HomeRowConfig.ContinueWatchingCombined
import com.github.damontecres.wholphin.data.model.HomeRowConfig.Genres
import com.github.damontecres.wholphin.data.model.HomeRowConfig.NextUp
import com.github.damontecres.wholphin.data.model.HomeRowConfig.RecentlyAdded
import com.github.damontecres.wholphin.data.model.HomeRowConfig.RecentlyReleased
import com.github.damontecres.wholphin.data.model.HomeRowConfig.Suggestions
import com.github.damontecres.wholphin.data.model.HomeRowConfig.TvChannels
import com.github.damontecres.wholphin.data.model.HomeRowConfig.TvPrograms
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.SUPPORTED_HOME_PAGE_SETTINGS_VERSION
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.HomeDataService
import com.github.damontecres.wholphin.services.HomePageResolvedSettings
import com.github.damontecres.wholphin.services.HomePageSettingsSource
import com.github.damontecres.wholphin.services.HomeRowConfigDisplay
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SeerrServerRepository
import com.github.damontecres.wholphin.services.ServerPluginApi
import com.github.damontecres.wholphin.services.UnsupportedHomeSettingsVersionException
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.getRecentlyAddedTitle
import com.github.damontecres.wholphin.services.viewOptionsForCollectionType
import com.github.damontecres.wholphin.ui.formatTypeName
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.util.ResArgStringProvider
import com.github.damontecres.wholphin.ui.util.ResProviderStringProvider
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.serializer.UUIDSerializer
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import kotlin.properties.Delegates

@HiltViewModel
class HomeSettingsViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val homeSettingsService: HomeSettingsService,
        private val homeDataService: HomeDataService,
        private val serverRepository: ServerRepository,
        private val userPreferencesService: UserPreferencesService,
        private val navDrawerService: NavDrawerService,
        private val backdropService: BackdropService,
        private val seerrServerRepository: SeerrServerRepository,
        private val serverPluginApi: ServerPluginApi,
        val preferencesDataStore: DataStore<AppPreferences>,
        val navigationManager: NavigationManager,
    ) : ViewModel() {
        private val _state = MutableStateFlow(HomePageSettingsState.EMPTY)
        val state: StateFlow<HomePageSettingsState> = _state

        val serverPluginActive get() = serverRepository.serverPluginInstalled
        val currentUser
            get() =
                serverRepository.currentUserFlow.filterNotNull().stateIn(
                    viewModelScope,
                    SharingStarted.Eagerly,
                    serverRepository.currentUser!!,
                )
        val settingsChanged =
            state
                .map {
                    HomePageSettings(
                        rows = it.rows.map { it.config },
                        version = SUPPORTED_HOME_PAGE_SETTINGS_VERSION,
                    ) != originalSettings
                }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

        private var idCounter by Delegates.notNull<Int>()

        val discoverEnabled = seerrServerRepository.active

        private var originalSettings: HomePageSettings? = null

        init {
            viewModelScope.launchIO {
                val user = serverRepository.currentUser ?: return@launchIO
                val userDto = serverRepository.currentUserDto ?: return@launchIO
                val libraries = navDrawerService.getAllUserLibraries(userDto.id, userDto.tvAccess)
                val currentSettings =
                    homeSettingsService.currentSettings.first { it != HomePageResolvedSettings.EMPTY }
                originalSettings = currentSettings.asHomePageSettings()
                Timber.v("currentSettings=%s", currentSettings)
                idCounter = currentSettings.rows.maxOfOrNull { it.id }?.plus(1) ?: 0
                _state.update {
                    it.copy(
                        source = currentSettings.source,
                        libraries = libraries,
                        rows = currentSettings.rows,
                    )
                }
                fetchRowData()
            }
        }

        fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO {
                backdropService.submit(item)
            }
        }

        private suspend fun fetchRowData() {
            val limit = 8
            val semaphore = Semaphore(4)
            val rows =
                serverRepository.currentUserDto?.let { userDto ->
                    val prefs = userPreferencesService.getCurrent().appPreferences.homePagePreferences
                    state.value
                        .let { state ->
                            state.rows
                                .map { row ->
                                    viewModelScope.async(WholphinDispatchers.IO) {
                                        semaphore.withPermit {
                                            try {
                                                homeDataService.fetchDataForRow(
                                                    row = row.config,
                                                    scope = viewModelScope,
                                                    prefs = prefs,
                                                    userDto = userDto,
                                                    libraries = state.libraries,
                                                    limit = limit,
                                                    isRefresh = false,
                                                )
                                            } catch (ex: Exception) {
                                                Timber.e(ex, "Error on row %s", row)
                                                HomeRowLoadingState.Error(row.title, exception = ex)
                                            }
                                        }
                                    }
                                }
                        }.awaitAll()
                }
            rows?.let { rows ->
                rows
                    .firstOrNull { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }
                    ?.let {
                        it as HomeRowLoadingState.Success
                        it.items.firstOrNull()?.let {
                            Timber.v("Updating backdrop")
                            updateBackdrop(it)
                        }
                    }
                updateState {
                    it.copy(loading = LoadingState.Success, rowData = rows)
                }
            }
        }

        private fun <T> List<T>.move(
            direction: MoveDirection,
            index: Int,
        ): List<T> =
            toMutableList().apply {
                if (direction == MoveDirection.DOWN) {
                    val down = this[index]
                    val up = this[index + 1]
                    set(index, up)
                    set(index + 1, down)
                } else {
                    val up = this[index]
                    val down = this[index - 1]
                    set(index - 1, up)
                    set(index, down)
                }
            }

        fun moveRow(
            direction: MoveDirection,
            index: Int,
        ) {
            viewModelScope.launchIO {
                updateState {
                    val rows = it.rows.move(direction, index)
                    val rowData = it.rowData.move(direction, index)
                    it.copy(
                        rows = rows,
                        rowData = rowData,
                    )
                }
            }
//            viewModelScope.launchIO { fetchRowData() }
        }

        fun deleteRow(index: Int) {
            viewModelScope.launchIO {
                updateState {
                    val rows = it.rows.toMutableList().apply { removeAt(index) }
                    val rowData =
                        if (index in it.rowData.indices) {
                            it.rowData.toMutableList().apply { removeAt(index) }
                        } else {
                            it.rowData
                        }
                    it.copy(
                        rows = rows,
                        rowData = rowData,
                    )
                }
            }
        }

        fun addRow(type: MetaRowType): Job =
            viewModelScope.launchIO {
                val id = idCounter++
                val newRow =
                    when (type) {
                        MetaRowType.CONTINUE_WATCHING -> {
                            HomeRowConfigDisplay(
                                id = id,
                                title = ResStringProvider(R.string.continue_watching),
                                config = ContinueWatching(),
                            )
                        }

                        MetaRowType.NEXT_UP -> {
                            HomeRowConfigDisplay(
                                id = id,
                                title = ResStringProvider(R.string.next_up),
                                config = NextUp(),
                            )
                        }

                        MetaRowType.COMBINED_CONTINUE_WATCHING -> {
                            HomeRowConfigDisplay(
                                id = id,
                                title = ResStringProvider(R.string.combine_continue_next),
                                config = ContinueWatchingCombined(),
                            )
                        }

                        MetaRowType.FAVORITES,
                        MetaRowType.COLLECTION,
                        MetaRowType.PLAYLIST,
                        -> {
                            throw IllegalArgumentException("Should use a different addRow() instead")
                        }

                        MetaRowType.DISCOVER -> {
                            TODO()
                        }
                    }
                updateState {
                    it.copy(
                        loading = LoadingState.Loading,
                        rows = it.rows.toMutableList().apply { add(newRow) },
                    )
                }
                fetchRowData()
            }

        fun addRow(
            library: Library,
            rowType: LibraryRowType,
        ): Job =
            viewModelScope.launchIO {
                val viewOptions = viewOptionsForCollectionType(library.collectionType)
                val id = idCounter++
                val newRow =
                    when (rowType) {
                        LibraryRowType.RECENTLY_ADDED -> {
                            val title =
                                library.name.let {
                                    ResArgStringProvider(
                                        R.string.recently_added_in,
                                        it,
                                    )
                                }
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = RecentlyAdded(library.itemId, viewOptions),
                            )
                        }

                        LibraryRowType.RECENTLY_RELEASED -> {
                            val title =
                                library.name.let {
                                    ResArgStringProvider(
                                        R.string.recently_released_in,
                                        it,
                                    )
                                }
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = RecentlyReleased(library.itemId, viewOptions),
                            )
                        }

                        LibraryRowType.GENRES -> {
                            val title =
                                library.name.let { ResArgStringProvider(R.string.genres_in, it) }
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = Genres(library.itemId),
                            )
                        }

                        LibraryRowType.STUDIOS -> {
                            val title =
                                library.name.let { ResArgStringProvider(R.string.studios_in, it) }
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = HomeRowConfig.Studios(library.itemId),
                            )
                        }

                        LibraryRowType.SUGGESTIONS -> {
                            val title =
                                library.name.let {
                                    ResArgStringProvider(
                                        R.string.suggestions_for,
                                        it,
                                    )
                                }
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = Suggestions(library.itemId, viewOptions),
                            )
                        }

                        LibraryRowType.TV_CHANNELS -> {
                            val title = ResStringProvider(R.string.channels)
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config =
                                    TvChannels(
                                        viewOptions = HomeRowViewOptions.liveTvDefault,
                                    ),
                            )
                        }

                        LibraryRowType.TV_PROGRAMS -> {
                            val title = ResStringProvider(R.string.watch_live)
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = TvPrograms(),
                            )
                        }

                        LibraryRowType.RECENTLY_RECORDED -> {
                            val title = getRecentlyAddedTitle(library.name)
                            HomeRowConfigDisplay(
                                id = id,
                                title = title,
                                config = RecentlyAdded(library.itemId),
                            )
                        }

                        LibraryRowType.BY_PARENT -> {
                            HomeRowConfigDisplay(
                                id = id,
                                title = StringStringProvider(library.name),
                                config =
                                    HomeRowConfig.ByParent(
                                        parentId = library.itemId,
                                        title = library.name,
                                        recursive = true,
                                        filter =
                                            library.collectionType.topLevelKind?.let {
                                                GetItemsFilter(includeItemTypes = listOf(it))
                                            } ?: GetItemsFilter(),
                                    ),
                            )
                        }

                        LibraryRowType.COLLECTION,
                        LibraryRowType.PLAYLIST,
                        -> {
                            throw IllegalArgumentException("Use different addRow")
                        }
                    }
                updateState {
                    it.copy(
                        loading = LoadingState.Loading,
                        rows = it.rows.toMutableList().apply { add(newRow) },
                    )
                }
                fetchRowData()
            }

        fun addFavoriteRow(type: BaseItemKind): Job =
            viewModelScope.launchIO {
                Timber.v("Adding favorite row for $type")
                val id = idCounter++
                val newRow =
                    HomeRowConfigDisplay(
                        id = id,
                        title =
                            ResProviderStringProvider(
                                R.string.favorite_items_title,
                                ResStringProvider(formatTypeName(type)),
                            ),
                        config =
                            HomeRowConfig.Favorite(
                                kind = type,
                                viewOptions = HomeRowPresets.WholphinDefault.getByItemType(type),
                            ),
                    )
                updateState {
                    it.copy(
                        loading = LoadingState.Loading,
                        rows = it.rows.toMutableList().apply { add(newRow) },
                    )
                }
                fetchRowData()
            }

        fun addRow(
            type: BaseItemKind,
            parent: BaseItem,
        ) = viewModelScope.launchIO {
            Timber.v("Adding %s row for %s", type, parent.id)
            val id = idCounter++
            val newRow =
                HomeRowConfigDisplay(
                    id = id,
                    title = StringStringProvider(parent.name ?: ""),
                    config =
                        HomeRowConfig.ByParent(
                            parentId = parent.id,
                            recursive = false,
                        ),
                )
            updateState {
                it.copy(
                    loading = LoadingState.Loading,
                    rows = it.rows.toMutableList().apply { add(newRow) },
                )
            }
            fetchRowData()
        }

        fun updateViewOptions(
            rowId: Int,
            viewOptions: HomeRowViewOptions,
        ) {
            viewModelScope.launchIO {
                var fetchData = false
                updateState {
                    val index = it.rows.indexOfFirst { it.id == rowId }
                    val config = it.rows[index].config
                    val newRowConfig = config.updateViewOptions(viewOptions)
                    val newRow = it.rows[index].copy(config = newRowConfig)
                    if (config.viewOptions.useSeries != viewOptions.useSeries) {
                        fetchData = true
                    }
                    it.copy(
                        rows =
                            it.rows.toMutableList().apply {
                                set(index, newRow)
                            },
                        rowData =
                            it.rowData.toMutableList().apply {
                                val row = it.rowData[index]
                                val newRow =
                                    if (row is HomeRowLoadingState.Success) {
                                        row.copy(viewOptions = viewOptions)
                                    } else {
                                        row
                                    }
                                set(index, newRow)
                            },
                    )
                }
                if (fetchData) {
                    fetchRowData()
                }
            }
        }

        fun updateViewOptionsForAll(viewOptions: HomeRowViewOptions) {
            viewModelScope.launchIO {
                updateState {
                    it.copy(
                        rowData =
                            it.rowData.toMutableList().map { row ->
                                if (row is HomeRowLoadingState.Success) {
                                    row.copy(viewOptions = viewOptions)
                                } else {
                                    row
                                }
                            },
                    )
                }
            }
        }

        fun saveToRemote(): Job =
            viewModelScope.launchIO {
                serverRepository.currentUser?.let { user ->
                    Timber.d("Saving home settings to remote")
                    val rows = state.value.rows.map { it.config }
                    val settings =
                        HomePageSettings(rows = rows, SUPPORTED_HOME_PAGE_SETTINGS_VERSION)
                    try {
                        Timber.d("saveToRemote")
                        homeSettingsService.saveToServer(user.id, settings)
                        homeSettingsService.updateCurrent(
                            HomePageSettingsSource.SERVER_PROFILE,
                            settings,
                        )
                        showSaveToast()
                    } catch (ex: Exception) {
                        Timber.e(ex)
                        showToast(context, "Error saving: ${ex.localizedMessage}")
                    }
                }
            }

        fun loadFromRemote() {
            viewModelScope.launchIO {
                serverRepository.currentUser?.let { user ->
                    Timber.d("Loading home settings from remote")
                    try {
                        _state.update { it.copy(loading = LoadingState.Loading) }
                        val result = homeSettingsService.loadFromServer(user.id)
                        if (result != null) {
                            Timber.v("Got remote settings")
                            val newRows =
                                result.rows.mapIndexed { index, config ->
                                    homeSettingsService.resolve(index, config)
                                }
                            idCounter = newRows.maxOfOrNull { it.id }?.plus(1) ?: 0
                            _state.update {
                                it.copy(
                                    source = HomePageSettingsSource.SERVER_PROFILE,
                                    rows = newRows,
                                )
                            }
                        } else {
                            Timber.v("No remote settings")
                            showToast(context, "No server-side settings found")
                        }
                        fetchRowData()
                    } catch (ex: UnsupportedHomeSettingsVersionException) {
                        // TODO
                        Timber.w(ex)
                        showToast(context, "Error: ${ex.localizedMessage}")
                    } catch (ex: Exception) {
                        Timber.e(ex)
                        showToast(context, "Error: ${ex.localizedMessage}")
                    }
                }
            }
        }

        fun loadFromRemoteWeb() {
            viewModelScope.launchIO {
                serverRepository.currentUser?.let { user ->
                    Timber.d("Loading home settings from web")
                    try {
                        _state.update { it.copy(loading = LoadingState.Loading) }
                        val result = homeSettingsService.parseFromWebConfig(user.id)
                        if (result != null) {
                            Timber.v("Got web settings")
                            idCounter = result.rows.maxOfOrNull { it.id }?.plus(1) ?: 0
                            _state.update {
                                it.copy(
                                    source = HomePageSettingsSource.LOCAL,
                                    rows = result.rows,
                                )
                            }
                        } else {
                            Timber.v("No web settings")
                            showToast(context, "No server-side web settings found")
                        }
                        fetchRowData()
                    } catch (ex: Exception) {
                        Timber.e(ex)
                        showToast(context, "Error: ${ex.localizedMessage}")
                    }
                }
            }
        }

        fun saveToLocal(): Job =
            viewModelScope.launchIO {
                serverRepository.currentUser?.let { user ->
                    val rows = state.value.rows.map { it.config }
                    val settings =
                        HomePageSettings(rows = rows, SUPPORTED_HOME_PAGE_SETTINGS_VERSION)
                    try {
                        Timber.d("saveToLocal")
                        homeSettingsService.saveToLocal(user.id, settings)
                        homeSettingsService.updateCurrent(
                            HomePageSettingsSource.LOCAL,
                            settings,
                        )
                        showSaveToast()
                    } catch (ex: Exception) {
                        Timber.e(ex)
                        showToast(context, "Error saving: ${ex.localizedMessage}")
                    }
                }
            }

        private fun updateState(update: (HomePageSettingsState) -> HomePageSettingsState) {
            _state.update {
                update.invoke(it)
            }
        }

        fun resizeCards(relative: Int) {
            viewModelScope.launchIO {
                updateState {
                    val newRows =
                        it.rows.toMutableList().map { row ->
                            val vo = row.config.viewOptions
                            val newVo = vo.copy(heightDp = vo.heightDp + (4 * relative))
                            row.copy(config = row.config.updateViewOptions(newVo))
                        }
                    it.copy(
                        rows = newRows,
                        rowData =
                            it.rowData.toMutableList().mapIndexed { index, row ->
                                if (row is HomeRowLoadingState.Success) {
                                    row.copy(viewOptions = newRows[index].config.viewOptions)
                                } else {
                                    row
                                }
                            },
                    )
                }
            }
        }

        fun resetToDefault() =
            viewModelScope.launchIO {
                val user = serverRepository.currentUser ?: return@launchIO
                _state.update { it.copy(loading = LoadingState.Loading) }
                val result =
                    if (serverPluginActive.value) {
                        try {
                            val settings =
                                homeSettingsService.fetchSettingsFor(
                                    user.id,
                                    HomePageSettingsSource.PLUGIN,
                                )
                            settings
                        } catch (ex: Exception) {
                            Timber.e(ex, "Plugin is active, but error fetching home settings")
                            null
                        }
                    } else {
                        null
                    } ?: homeSettingsService.createDefault(user.id)

                idCounter = result.rows.maxOfOrNull { it.id }?.plus(1) ?: 0
                _state.update {
                    it.copy(
                        source = result.source,
                        rows = result.rows,
                        rowData = emptyList(),
                    )
                }
                fetchRowData()
            }

        private suspend fun showSaveToast() =
            showToast(
                context,
                context.getString(R.string.settings_saved),
                Toast.LENGTH_SHORT,
            )

        fun applyPreset(preset: HomeRowPresets) {
            _state.update { it.copy(loading = LoadingState.Loading) }
            viewModelScope.launchIO {
                val state = state.value

                val typeCache = mutableMapOf<UUID, CollectionType?>()

                suspend fun getCollectionType(itemId: UUID): CollectionType =
                    typeCache.getOrPut(itemId) {
                        state.libraries
                            .firstOrNull { it.itemId == itemId }
                            ?.collectionType
                            ?: api.libraryApi
                                .getItem(itemId)
                                .content.collectionType ?: CollectionType.UNKNOWN
                    } ?: CollectionType.UNKNOWN

                val newRows =
                    state.rows.map {
                        val newConfig =
                            when (it.config) {
                                is ContinueWatching,
                                is NextUp,
                                is ContinueWatchingCombined,
                                -> {
                                    it.config.updateViewOptions(preset.continueWatching)
                                }

                                is HomeRowConfig.ByParent -> {
                                    val collectionType = getCollectionType(it.config.parentId)
                                    val viewOptions = preset.getByCollectionType(collectionType)
                                    it.config.updateViewOptions(viewOptions)
                                }

                                is HomeRowConfig.Favorite -> {
                                    val viewOptions = preset.getByItemType(it.config.kind)
                                    it.config.updateViewOptions(viewOptions)
                                }

                                is Genres -> {
                                    it.config.updateViewOptions(it.config.viewOptions.copy(heightDp = preset.genreSize))
                                }

                                is HomeRowConfig.Studios -> {
                                    it.config.updateViewOptions(it.config.viewOptions.copy(heightDp = preset.genreSize))
                                }

                                is HomeRowConfig.GetItems -> {
                                    it.config
                                }

                                is RecentlyAdded -> {
                                    val collectionType = getCollectionType(it.config.parentId)
                                    val viewOptions = preset.getByCollectionType(collectionType)
                                    it.config.updateViewOptions(viewOptions)
                                }

                                is RecentlyReleased -> {
                                    val collectionType = getCollectionType(it.config.parentId)
                                    val viewOptions = preset.getByCollectionType(collectionType)
                                    it.config.updateViewOptions(viewOptions)
                                }

                                is HomeRowConfig.Recordings -> {
                                    it.config.updateViewOptions(preset.tvLibrary)
                                }

                                is Suggestions -> {
                                    val collectionType = getCollectionType(it.config.parentId)
                                    val viewOptions = preset.getByCollectionType(collectionType)
                                    it.config.updateViewOptions(viewOptions)
                                }

                                is HomeRowConfig.TvPrograms -> {
                                    it.config.updateViewOptions(preset.liveTv)
                                }

                                is HomeRowConfig.TvChannels -> {
                                    it.config.updateViewOptions(preset.liveTv)
                                }

                                is HomeRowConfig.CustomEndpoint -> {
                                    it.config
                                }
                            }
                        it.copy(config = newConfig)
                    }

                _state.update {
                    it.copy(
                        loading = LoadingState.Success,
                        rows = newRows,
                        rowData =
                            it.rowData.toMutableList().mapIndexed { index, row ->
                                if (row is HomeRowLoadingState.Success) {
                                    row.copy(viewOptions = newRows[index].config.viewOptions)
                                } else {
                                    row
                                }
                            },
                    )
                }
            }
        }

        fun loadFromRemotePlugin() {
            viewModelScope.launchIO {
                Timber.d("Loading home settings from server plugin")
                try {
                    // TODO should this remove local settings?
                    // TODO how to set up priorities
                    _state.update { it.copy(loading = LoadingState.Loading) }
                    val result = serverPluginApi.fetchHomePageSettings()
                    if (result != null) {
                        Timber.v("Got remote settings")
                        val newRows =
                            result.rows.mapIndexed { index, config ->
                                homeSettingsService.resolve(index, config)
                            }
                        idCounter = newRows.maxOfOrNull { it.id }?.plus(1) ?: 0
                        _state.update {
                            it.copy(
                                source = HomePageSettingsSource.PLUGIN,
                                rows = newRows,
                            )
                        }
                    } else {
                        Timber.v("No server plugin settings")
                        showToast(context, "No server plugin settings found")
                    }
                    fetchRowData()
                } catch (ex: UnsupportedHomeSettingsVersionException) {
                    // TODO
                    Timber.w(ex)
                    showToast(context, "Error: ${ex.localizedMessage}")
                } catch (ex: Exception) {
                    Timber.e(ex)
                    showToast(context, "Error: ${ex.localizedMessage}")
                }
            }
        }

        fun onConfigAction(
            row: HomeRowConfigDisplay,
            action: HomeRowConfigAction,
        ) {
            viewModelScope.launchDefault {
                when (action) {
                    HomeRowConfigAction.Combine -> {
                        val index =
                            state.value.rows
                                .indexOf(row)
                                .coerceAtLeast(0)
                        val rowsToRemove =
                            state.value.rows
                                .filter { it.config is ContinueWatching || it.config is NextUp }

                        updateState {
                            it.copy(
                                loading = LoadingState.Loading,
                                rows =
                                    it.rows.toMutableList().apply {
                                        set(
                                            index,
                                            HomeRowConfigDisplay(
                                                id = it.rows[index].id,
                                                title = ResStringProvider(R.string.combine_continue_next),
                                                config = ContinueWatchingCombined(row.config.viewOptions),
                                            ),
                                        )
                                        removeAll(rowsToRemove)
                                    },
                            )
                        }
                        fetchRowData()
                    }

                    HomeRowConfigAction.Split -> {
                        val index =
                            state.value.rows
                                .indexOf(row)
                                .coerceAtLeast(0)
                        updateState {
                            it.copy(
                                loading = LoadingState.Loading,
                                rows =
                                    it.rows.toMutableList().apply {
                                        set(
                                            index,
                                            HomeRowConfigDisplay(
                                                id = it.rows[index].id,
                                                title = ResStringProvider(R.string.continue_watching),
                                                config = ContinueWatching(row.config.viewOptions),
                                            ),
                                        )
                                        add(
                                            index + 1,
                                            HomeRowConfigDisplay(
                                                id = idCounter++,
                                                title = ResStringProvider(R.string.next_up),
                                                config = NextUp(row.config.viewOptions),
                                            ),
                                        )
                                    },
                            )
                        }
                        fetchRowData()
                    }
                }
            }
        }

        fun onConfigChange(
            row: HomeRowConfigDisplay,
            config: HomeRowConfig,
        ) {
            viewModelScope.launchDefault {
                val index =
                    state.value.rows
                        .indexOf(row)
                        .coerceAtLeast(0)
                val title =
                    if (config is HasHomeRowTitle) {
                        config.title?.let(::StringStringProvider)
                    } else {
                        row.title
                    } ?: row.title
                updateState {
                    it.copy(
                        loading = LoadingState.Loading,
                        rows =
                            it.rows.toMutableList().apply {
                                set(
                                    index,
                                    row.copy(
                                        title = title,
                                        config = config,
                                    ),
                                )
                            },
                    )
                }
                fetchRowData()
            }
        }

        fun discardChanges(): Job = Job().apply { complete() }
    }

data class HomePageSettingsState(
    val loading: LoadingState,
    val source: HomePageSettingsSource,
    val rows: List<HomeRowConfigDisplay>,
    val rowData: List<HomeRowLoadingState>,
    val libraries: List<Library>,
) {
    companion object {
        val EMPTY =
            HomePageSettingsState(
                LoadingState.Pending,
                HomePageSettingsSource.UNSET,
                emptyList(),
                emptyList(),
                emptyList(),
            )
    }
}

@Immutable
@Serializable
data class Library(
    @Serializable(UUIDSerializer::class) val itemId: UUID,
    val name: String,
    val type: BaseItemKind,
    val collectionType: CollectionType,
    val isRecordingFolder: Boolean,
)

/**
 * Return the "top level" [BaseItemKind] for a [CollectionType], eg [CollectionType.TVSHOWS] -> [BaseItemKind.SERIES]
 */
private val CollectionType.topLevelKind: BaseItemKind? get() =
    when (this) {
        CollectionType.UNKNOWN -> null
        CollectionType.MOVIES -> BaseItemKind.MOVIE
        CollectionType.TVSHOWS -> BaseItemKind.SERIES
        CollectionType.MUSIC -> BaseItemKind.MUSIC_ALBUM
        CollectionType.MUSICVIDEOS -> BaseItemKind.MUSIC_VIDEO
        CollectionType.TRAILERS -> BaseItemKind.TRAILER
        CollectionType.HOMEVIDEOS -> BaseItemKind.VIDEO
        CollectionType.BOXSETS -> BaseItemKind.BOX_SET
        CollectionType.BOOKS -> BaseItemKind.BOOK
        CollectionType.PHOTOS -> BaseItemKind.PHOTO_ALBUM
        CollectionType.LIVETV -> BaseItemKind.TV_CHANNEL
        CollectionType.PLAYLISTS -> BaseItemKind.PLAYLIST
        CollectionType.FOLDERS -> BaseItemKind.FOLDER
    }
