package com.github.damontecres.wholphin.ui.data

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.MusicService
import com.github.damontecres.wholphin.services.PlaylistCreator
import com.github.damontecres.wholphin.ui.detail.PlaylistDialog
import com.github.damontecres.wholphin.ui.detail.PlaylistLoadingState
import com.github.damontecres.wholphin.ui.detail.music.addToQueue
import com.github.damontecres.wholphin.ui.detail.music.playMusic
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.ExceptionHandler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import org.jellyfin.sdk.api.client.ApiClient
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject

/**
 * A supplementary [ViewModel] for adding items to a server playlist
 * @see AddToPlaylistDialog
 * @see PlaylistDialog
 */
@HiltViewModel
class AddToPlaylistViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val playlistCreator: PlaylistCreator,
        private val musicService: MusicService,
    ) : ViewModel() {
        val playlistState = MutableStateFlow<PlaylistLoadingState>(PlaylistLoadingState.Pending)

        fun loadPlaylists(query: String = "") {
            viewModelScope.launchIO {
                this@AddToPlaylistViewModel.playlistState.value = PlaylistLoadingState.Loading
                try {
                    val playlists = playlistCreator.getServerPlaylists(query, null)
                    this@AddToPlaylistViewModel.playlistState.value =
                        PlaylistLoadingState.Success(playlists, query)
                } catch (ex: Exception) {
                    playlistState.value = PlaylistLoadingState.Error(ex)
                }
            }
        }

        fun addToPlaylist(
            playlistId: UUID,
            itemId: UUID,
        ) {
            viewModelScope.launchIO(ExceptionHandler(autoToast = true)) {
                try {
                    playlistCreator.addToServerPlaylist(playlistId, itemId)
                    showToast(context, context.getString(R.string.success), Toast.LENGTH_SHORT)
                } catch (ex: Exception) {
                    Timber.e(ex, "Error adding %s to playlist %s", itemId, playlistId)
                    showToast(context, "Error: ${ex.localizedMessage}", Toast.LENGTH_SHORT)
                }
            }
        }

        fun createPlaylistAndAddItem(
            playlistName: String,
            itemId: UUID,
        ) {
            viewModelScope.launchIO(ExceptionHandler(autoToast = true)) {
                val playlistId = playlistCreator.createServerPlaylist(playlistName, listOf(itemId))
                if (playlistId == null) {
                    showToast(context, "Error creating playlist", Toast.LENGTH_LONG)
                } else {
                    showToast(context, context.getString(R.string.success), Toast.LENGTH_SHORT)
                }
            }
        }

        fun addToQueue(item: BaseItem) {
            viewModelScope.launchDefault {
                addToQueue(api, musicService, item, -1)
            }
        }

        fun playMusic(item: BaseItem) = playMusic(api, musicService, item)
    }

/**
 * Helper class for displaying a dialog for adding something to a playlist
 *
 * Usage:
 * ```
 * val dialog = rememberAddToPlaylistDialog()
 * ...
 *     onClickItem = { itemId -> dialog.showFor(itemId) }
 * ...
 * dialog.Compose() // Will only show if `showFor` was called
 * ```
 *
 * @see rememberAddToPlaylistDialog
 */
class AddToPlaylistDialog {
    private var itemId by mutableStateOf<UUID?>(null)

    /**
     * Show the add to playlist dialog with the specified ID as the item to add
     */
    fun showFor(itemId: UUID) {
        this.itemId = itemId
    }

    /**
     * Hide the dialog
     */
    fun hide() {
        this.itemId = null
    }

    /**
     * Show the add to playlist iff [showFor] has been called to set the item id to add
     */
    @Composable
    fun Compose(playlistViewModel: AddToPlaylistViewModel = hiltViewModel()) {
        val playlistState by playlistViewModel.playlistState.collectAsState()
        itemId?.let { itemId ->
            LaunchedEffect(Unit) {
                playlistViewModel.loadPlaylists()
            }

            PlaylistDialog(
                title = stringResource(R.string.add_to_playlist),
                state = playlistState,
                onDismissRequest = ::hide,
                onClick = {
                    playlistViewModel.addToPlaylist(it.id, itemId)
                    hide()
                },
                createEnabled = true,
                onCreatePlaylist = {
                    playlistViewModel.createPlaylistAndAddItem(it, itemId)
                    hide()
                },
                onSearch = playlistViewModel::loadPlaylists,
                elevation = 3.dp,
            )
        }
    }
}

/**
 * Remember a [AddToPlaylistDialog]
 */
@Composable
fun rememberAddToPlaylistDialog() = remember { AddToPlaylistDialog() }
