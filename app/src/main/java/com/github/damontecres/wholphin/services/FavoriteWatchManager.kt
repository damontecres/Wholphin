package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import kotlinx.coroutines.CancellationException
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles toggling media as favorited or watched
 */
@Singleton
class FavoriteWatchManager
    @Inject
    constructor(
        private val api: ApiClient,
        private val datePlayedService: DatePlayedService,
        private val userDataService: UserDataService,
    ) {
        suspend fun setWatched(
            itemId: UUID,
            played: Boolean,
        ): UserItemDataDto {
            datePlayedService.invalidate(itemId)
            val userData =
                if (played) {
                    api.userDataApi.markPlayedItem(itemId).content
                } else {
                    api.userDataApi.markUnplayedItem(itemId).content
                }
            userDataService.publish(UserDataUpdate(itemId, userData, seriesIdOf(itemId)))
            return userData
        }

        /**
         * The series of an episode or season, so views showing the series can update its counts. The
         * answer of markPlayed/markUnplayed does not contain it. Null on failure: the update itself
         * must still go out.
         */
        private suspend fun seriesIdOf(itemId: UUID): UUID? =
            try {
                val item = api.libraryApi.getItem(itemId).content
                if (item.type == BaseItemKind.EPISODE || item.type == BaseItemKind.SEASON) {
                    item.seriesId
                } else {
                    null
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Could not get the series of %s", itemId)
                null
            }

        suspend fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
        ): UserItemDataDto =
            if (favorite) {
                api.userDataApi.markFavoriteItem(itemId).content
            } else {
                api.userDataApi.unmarkFavoriteItem(itemId).content
            }

        suspend fun removeContinueWatching(item: BaseItem) {
        }
    }
