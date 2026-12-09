package com.github.damontecres.wholphin.services

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.model.api.UserItemDataDto
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Publishes changes to an item's user data (played state, resume position, ...) so that view models
 * anywhere in the back stack can update their items while the user is still on another page.
 *
 * Updates always carry the complete user data as returned by the server, never a locally derived
 * state. Modelled on [MediaManagementService.deletedItemFlow].
 */
@Singleton
class UserDataService
    @Inject
    constructor(
        private val api: ApiClient,
    ) {
        private val _userDataFlow =
            MutableSharedFlow<UserDataUpdate>(
                // No replay: a view model created later loads fresh data from the server anyway, and a
                // replayed update could be older than that data
                replay = 0,
                extraBufferCapacity = 16,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )

        /**
         * Listen for user data changes, e.g. to update a cached item
         */
        val userDataFlow: SharedFlow<UserDataUpdate> = _userDataFlow

        suspend fun publish(update: UserDataUpdate) {
            Timber.d(
                "User data for %s: played=%s, position=%s",
                update.itemId,
                update.userData.played,
                update.userData.playbackPositionTicks,
            )
            _userDataFlow.emit(update)
        }

        /**
         * Fetch the current user data of the item from the server and publish it
         */
        suspend fun refresh(
            itemId: UUID,
            seriesId: UUID? = null,
        ) {
            val userData = api.userDataApi.getItemUserData(itemId).content
            publish(UserDataUpdate(itemId, userData, seriesId))
        }
    }

/**
 * The user data of [itemId] changed to [userData]. [seriesId] is set for episodes so views showing
 * the series can update it too.
 */
data class UserDataUpdate(
    val itemId: UUID,
    val userData: UserItemDataDto,
    val seriesId: UUID? = null,
)
