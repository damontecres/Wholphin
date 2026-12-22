package com.github.damontecres.wholphin.ui.detail.discover

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Text
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.services.streamahead.StartEpisode
import com.github.damontecres.wholphin.services.streamahead.StreamAheadException
import com.github.damontecres.wholphin.services.streamahead.StreamAheadService
import com.github.damontecres.wholphin.services.streamahead.episodeCode
import com.github.damontecres.wholphin.services.streamahead.hasAired
import com.github.damontecres.wholphin.services.streamahead.parseAirDate
import com.github.damontecres.wholphin.ui.components.DialogItem
import com.github.damontecres.wholphin.ui.components.DialogPopup
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.DataLoadingState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

@HiltViewModel
class StartEpisodeViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val seerrService: SeerrService,
        private val streamAheadService: StreamAheadService,
    ) : ViewModel() {
        val enabled: Boolean get() = streamAheadService.enabled

        private val _episodes =
            MutableStateFlow<DataLoadingState<List<StartEpisode>>>(DataLoadingState.Pending)
        val episodes: StateFlow<DataLoadingState<List<StartEpisode>>> = _episodes

        private var loadJob: Job? = null

        fun loadSeason(
            tvId: Int,
            season: Int,
        ) {
            loadJob?.cancel()
            _episodes.value = DataLoadingState.Loading
            loadJob =
                viewModelScope.launchIO {
                    try {
                        val today = LocalDate.now()
                        val episodes =
                            seerrService.api.tvApi
                                .tvTvIdSeasonSeasonNumberGet(tvId = tvId, seasonNumber = season)
                                .episodes
                                .orEmpty()
                                .mapNotNull { episode ->
                                    episode.episodeNumber?.let { number ->
                                        val airDate = parseAirDate(episode.airDate)
                                        StartEpisode(
                                            season = season,
                                            number = number,
                                            name = episode.name,
                                            airDate = airDate,
                                            aired = hasAired(airDate, today),
                                        )
                                    }
                                }
                        _episodes.value = DataLoadingState.Success(episodes)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error getting season %s of %s", season, tvId)
                        _episodes.value = DataLoadingState.Error(ex)
                    }
                }
        }

        fun start(
            tvId: Int,
            season: Int,
            episode: Int,
        ) {
            viewModelScope.launchIO {
                try {
                    streamAheadService.startSeries(tvId, season, episode)
                    showToast(
                        context,
                        context.getString(R.string.getting_episode, episodeCode(season, episode)),
                    )
                } catch (ex: StreamAheadException) {
                    Timber.e(ex, "Error starting %s", tvId)
                    showToast(context, ex.message ?: context.getString(R.string.unknown))
                }
            }
        }
    }

/**
 * Choose a season and then the episode to start from
 *
 * @param seasons season numbers, at least one
 */
@Composable
fun StartEpisodeDialog(
    title: String,
    tvId: Int,
    seasons: List<Int>,
    viewModel: StartEpisodeViewModel,
    onDismissRequest: () -> Unit,
) {
    // With a single season there is nothing to choose
    var season by remember { mutableStateOf(seasons.singleOrNull()) }
    val chosen = season
    if (chosen == null) {
        DialogPopup(
            showDialog = true,
            title = title,
            dialogItems =
                seasons.map { number ->
                    DialogItem(
                        headlineContent = { Text(stringResource(R.string.season_number, number)) },
                        onClick = { season = number },
                    )
                },
            onDismissRequest = onDismissRequest,
            dismissOnClick = false,
            waitToLoad = false,
        )
    } else {
        LaunchedEffect(chosen) { viewModel.loadSeason(tvId, chosen) }
        val state by viewModel.episodes.collectAsState()
        val dialogItems =
            when (val st = state) {
                DataLoadingState.Pending,
                DataLoadingState.Loading,
                -> {
                    listOf(messageItem(stringResource(R.string.loading)))
                }

                is DataLoadingState.Error -> {
                    listOf(messageItem(st.localizedMessage))
                }

                is DataLoadingState.Success<List<StartEpisode>> -> {
                    st.data
                        .map { episode ->
                            episodeItem(episode) {
                                viewModel.start(tvId, episode.season, episode.number)
                                onDismissRequest.invoke()
                            }
                        }.ifEmpty { listOf(messageItem(stringResource(R.string.no_episodes_yet))) }
                }
            }
        // The popup remembers its focus targets, so it must be rebuilt when the list changes
        key(chosen, state) {
            DialogPopup(
                showDialog = true,
                title = "$title - " + stringResource(R.string.season_number, chosen),
                dialogItems = dialogItems,
                onDismissRequest = {
                    if (seasons.size > 1) season = null else onDismissRequest.invoke()
                },
                dismissOnClick = false,
                waitToLoad = false,
            )
        }
    }
}

private fun messageItem(text: String) =
    DialogItem(
        headlineContent = { Text(text) },
        onClick = {},
    )

private fun episodeItem(
    episode: StartEpisode,
    onClick: () -> Unit,
) = DialogItem(
    headlineContent = {
        Text(listOfNotNull("${episode.number}.", episode.name).joinToString(" "))
    },
    supportingContent = {
        val date =
            episode.airDate?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        Text(
            when {
                date == null -> stringResource(R.string.no_air_date)
                episode.aired -> date
                else -> stringResource(R.string.airs_on, date)
            },
        )
    },
    enabled = episode.aired,
    onClick = onClick,
)
