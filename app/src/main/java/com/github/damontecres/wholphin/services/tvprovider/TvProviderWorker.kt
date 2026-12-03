package com.github.damontecres.wholphin.services.tvprovider

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.hilt.work.HiltWorker
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.TvContractCompat.Channels
import androidx.tvprovider.media.tv.TvContractCompat.WatchNextPrograms
import androidx.tvprovider.media.tv.WatchNextProgram
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.github.damontecres.wholphin.MainActivity
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.RestoredSession
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.IntentService
import com.github.damontecres.wholphin.services.LatestNextUpService
import com.github.damontecres.wholphin.ui.SlimItemFields
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.firstOrNull
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.request.GetLatestMediaRequest
import org.jellyfin.sdk.model.extensions.ticks
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.collections.contains
import kotlin.collections.orEmpty
import kotlin.time.Duration.Companion.minutes

/**
 * Updates the Android OS resume watching row for a given Jellyfin user
 *
 * @see TvProviderSchedulerService
 */
@HiltWorker
class TvProviderWorker
    @AssistedInject
    constructor(
        @Assisted private val context: Context,
        @Assisted workerParams: WorkerParameters,
        private val serverRepository: ServerRepository,
        private val preferences: DataStore<AppPreferences>,
        private val api: ApiClient,
        private val latestNextUpService: LatestNextUpService,
        private val imageUrlService: ImageUrlService,
    ) : CoroutineWorker(context, workerParams) {
        fun BaseItem.getLocalImage(imageType: ImageType? = null): Uri? {
            val imageType =
                imageType
                    ?: when (this.type) {
                        BaseItemKind.EPISODE -> {
                            ImageType.THUMB
                        }

                        else -> {
                            if (ImageType.THUMB in this.data.imageTags.orEmpty()) {
                                ImageType.THUMB
                            } else {
                                ImageType.PRIMARY
                            }
                        }
                    }
            val serverUri = imageUrlService.getItemImageUrl(this, imageType) ?: return null
            return ImageProvider.getImageUri(serverUri)
        }

        override suspend fun doWork(): Result {
            Timber.d("Start")
            val serverId =
                inputData.getString(PARAM_SERVER_ID)?.toUUIDOrNull() ?: return Result.failure()
            val userId =
                inputData.getString(PARAM_USER_ID)?.toUUIDOrNull() ?: return Result.failure()

            if (api.baseUrl.isNullOrBlank() || api.accessToken.isNullOrBlank()) {
                // Not active
                val result = serverRepository.restoreLastSession()
                if (result !is RestoredSession.Success) {
                    Timber.w("No user found during run")
                    return Result.failure()
                }
            }
            try {
                val prefs = preferences.data.firstOrNull() ?: AppPreferences.getDefaultInstance()
                val potentialItemsToAdd =
                    getPotentialItems(
                        userId,
                        prefs.homePagePreferences.enableRewatchingNextUp,
                        prefs.homePagePreferences.maxDaysNextUp,
                    )
                val potentialItemsToAddIds = potentialItemsToAdd.map { it.first.id.toString() }

                Timber.v("potentialItemsToAddIds=%s", potentialItemsToAddIds)
                val currentItems = getCurrentTvChannelNextUp()
                val currentItemIds = currentItems.map { it.internalProviderId }

                // TODO Remove after v0.6.5 release
                // This cleans up movies that are using the poster image, see https://github.com/damontecres/Wholphin/issues/1425
                currentItems
                    .filter {
                        it.type == WatchNextPrograms.TYPE_MOVIE &&
                            it.posterArtUri
                                .toString()
                                .lowercase()
                                .contains("primary")
                    }.map { TvContractCompat.buildWatchNextProgramUri(it.id) }
                    .forEach {
                        context.contentResolver.delete(it, null, null)
                    }
                // End temporary clean up

                val toRemove =
                    currentItems.filterNot { it.internalProviderId in potentialItemsToAddIds }

                val userRemoved = currentItems.filterNot { it.isBrowsable }
                val userRemovedIds = userRemoved.map { it.internalProviderId }
                Timber.v("toRemove (%s)=%s", toRemove.size, toRemove.map { it.internalProviderId })

                val wanted =
                    potentialItemsToAdd.filterNot { (item, _) -> item.id.toString() in userRemovedIds }
                val toAdd = wanted.filterNot { (item, _) -> item.id.toString() in currentItemIds }
                val toUpdate = wanted.filter { (item, _) -> item.id.toString() in currentItemIds }
                Timber.v("toAdd (%s)=%s", toAdd.size, toAdd.map { it.first.id })
                Timber.v("toUpdate (%s)=%s", toUpdate.size, toUpdate.map { it.first.id })

                // Remove existing items if they are no longer in the next up from server
                (toRemove + userRemoved)
                    .map { TvContractCompat.buildWatchNextProgramUri(it.id) }
                    .forEach {
                        context.contentResolver.delete(it, null, null)
                    }

                // Refresh existing items and drop any duplicates of the same item
                val survivingByItemId =
                    currentItems
                        .filter { it.isBrowsable }
                        .groupBy { it.internalProviderId }
                var updatedCount = 0
                var duplicateCount = 0
                toUpdate.forEach { (item, lastPlayed) ->
                    val rows = survivingByItemId[item.id.toString()].orEmpty()
                    val primary = rows.firstOrNull() ?: return@forEach
                    updatedCount +=
                        context.contentResolver.update(
                            TvContractCompat.buildWatchNextProgramUri(primary.id),
                            convert(item, lastPlayed).toContentValues(),
                            null,
                            null,
                        )
                    rows.drop(1).forEach { duplicate ->
                        duplicateCount +=
                            context.contentResolver.delete(
                                TvContractCompat.buildWatchNextProgramUri(duplicate.id),
                                null,
                                null,
                            )
                    }
                }
                Timber.v("Updated %s, removed %s duplicates", updatedCount, duplicateCount)

                // Add new ones
                val addedCount =
                    context.contentResolver.bulkInsert(
                        WatchNextPrograms.CONTENT_URI,
                        toAdd
                            .map { (item, lastPlayed) -> convert(item, lastPlayed).toContentValues() }
                            .toTypedArray(),
                    )
                Timber.v("Added %s", addedCount)

                addOtherChannels()

                Timber.d("Completed successfully")
            } catch (_: ApiClientException) {
                return Result.retry()
            } catch (_: Exception) {
                return Result.failure()
            }
            return Result.success()
        }

        private suspend fun getPotentialItems(
            userId: UUID,
            enableRewatching: Boolean,
            maxDaysNextUp: Int,
        ): List<Pair<BaseItem, LocalDateTime?>> {
            val resumeItems = latestNextUpService.getResume(userId, 10, true)
            val seriesIds = resumeItems.mapNotNull { it.data.seriesId }
            val nextUpItems =
                latestNextUpService
                    .getNextUp(userId, 10, enableRewatching, false, maxDaysNextUp)
                    .filter { it.data.seriesId != null && it.data.seriesId !in seriesIds }
            return latestNextUpService.buildCombinedWithLastPlayed(resumeItems, nextUpItems)
        }

        private suspend fun getCurrentTvChannelNextUp(): List<WatchNextProgram> =
            context.contentResolver
                .query(
                    WatchNextPrograms.CONTENT_URI,
                    WatchNextProgram.PROJECTION,
                    null,
                    null,
                    null,
                )?.map(WatchNextProgram::fromCursor)
                .orEmpty()

        private fun convert(
            item: BaseItem,
            lastPlayed: LocalDateTime?,
        ): WatchNextProgram =
            WatchNextProgram
                .Builder()
                .apply {
                    val dto = item.data
                    setInternalProviderId(item.id.toString())

                    val type =
                        when (item.type) {
                            BaseItemKind.EPISODE -> WatchNextPrograms.TYPE_TV_EPISODE
                            BaseItemKind.MOVIE -> WatchNextPrograms.TYPE_MOVIE
                            else -> WatchNextPrograms.TYPE_CLIP
                        }
                    setType(type)

                    val resumePosition = dto.userData?.playbackPositionTicks?.ticks
                    if (resumePosition != null && resumePosition >= 2.minutes) {
                        // https://developer.android.com/training/tv/discovery/guidelines-app-developers#types-of-content
                        setWatchNextType(WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                        setLastPlaybackPositionMillis(resumePosition.inWholeMilliseconds.toInt())
                    } else {
                        setWatchNextType(WatchNextPrograms.WATCH_NEXT_TYPE_NEXT)
                    }
                    dto.runTimeTicks
                        ?.ticks
                        ?.inWholeMilliseconds
                        ?.toInt()
                        ?.let(::setDurationMillis)

                    setLastEngagementTimeUtcMillis(
                        lastPlayed
                            ?.atZone(ZoneId.systemDefault())
                            ?.toInstant()
                            ?.toEpochMilli()
                            ?: 0L,
                    )

                    setTitle(item.title)
                    setDescription(dto.overview)
                    if (item.type == BaseItemKind.EPISODE) {
                        setEpisodeTitle(item.name)
                        dto.indexNumber?.let(::setEpisodeNumber)
                        dto.parentIndexNumber?.let(::setSeasonNumber)
                    }

                    setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)

                    setPosterArtUri(item.getLocalImage())

                    setIntent(
                        Intent(context, MainActivity::class.java)
                            .putExtra(IntentService.INTENT_ITEM_ID, item.id.toString())
                            .putExtra(IntentService.INTENT_ITEM_TYPE, item.type.serialName)
                            .apply {
                                if (item.type == BaseItemKind.EPISODE) {
                                    putExtra(
                                        IntentService.INTENT_SERIES_ID,
                                        dto.seriesId?.toString(),
                                    )
                                    putExtra(
                                        IntentService.INTENT_SEASON_ID,
                                        dto.seasonId?.toString(),
                                    )
                                    dto.parentIndexNumber?.let {
                                        putExtra(
                                            IntentService.INTENT_SEASON_NUMBER,
                                            it,
                                        )
                                    }
                                    dto.indexNumber?.let {
                                        putExtra(
                                            IntentService.INTENT_EPISODE_NUMBER,
                                            it,
                                        )
                                    }
                                }
                            },
                    )
                }.build()

        private suspend fun addOtherChannels() {
            val preferences = preferences.data.firstOrNull()
            val channelsPrefs = context.getSharedPreferences("channels", Context.MODE_PRIVATE)

            val latest =
                api.libraryApi
                    .getLatestMedia(
                        GetLatestMediaRequest(
                            fields = SlimItemFields,
                            includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE),
                            imageTypeLimit = 1,
                            parentId = null,
                            groupItems = true,
                            limit =
                                preferences?.homePagePreferences?.maxItemsPerRow
                                    ?: AppPreference.HomePageItems.defaultValue.toInt(),
                            isPlayed = null, // Server will handle user's preference
                        ),
                    ).content
                    .map { BaseItem(it, true) }

            var channelId = channelsPrefs.getString("latest", null)?.toUri()
            if (channelId == null) {
                Timber.d("channelId for latest is null")
                val channel =
                    Channel
                        .Builder()
                        .apply {
                            setDisplayName(context.getString(R.string.recently_added))
                            setType(Channels.TYPE_PREVIEW)
                            setAppLinkIntent(Intent(context, MainActivity::class.java))
                        }.build()
                channelId =
                    context.contentResolver.insert(
                        Channels.CONTENT_URI,
                        channel.toContentValues(),
                    )
                if (channelId != null) {
                    channelsPrefs.edit(true) {
                        putString("latest", channelId.toString())
                    }
                    TvContractCompat.requestChannelBrowsable(
                        context,
                        ContentUris.parseId(channelId),
                    )
                } else {
                    Timber.w("channelId was null")
                    throw IllegalStateException("channelId was null")
                }
            }
            val programs = latest.map { convert(channelId, it).toContentValues() }.toTypedArray()

            // Delete & replace
            context.contentResolver.delete(TvContractCompat.PreviewPrograms.CONTENT_URI, null, null)
            val count =
                context.contentResolver.bulkInsert(
                    TvContractCompat.PreviewPrograms.CONTENT_URI,
                    programs,
                )
            Timber.v("Inserted $count records")
        }

        private fun convert(
            channelId: Uri,
            item: BaseItem,
        ): PreviewProgram =
            PreviewProgram
                .Builder()
                .apply {
                    setChannelId(ContentUris.parseId(channelId))

                    val dto = item.data
                    setInternalProviderId(item.id.toString())

                    val type =
                        when (item.type) {
                            BaseItemKind.SERIES -> WatchNextPrograms.TYPE_TV_SERIES
                            BaseItemKind.SEASON -> WatchNextPrograms.TYPE_TV_SEASON
                            BaseItemKind.EPISODE -> WatchNextPrograms.TYPE_TV_EPISODE
                            BaseItemKind.MOVIE -> WatchNextPrograms.TYPE_MOVIE
                            else -> WatchNextPrograms.TYPE_CLIP
                        }
                    setType(type)

                    val resumePosition = dto.userData?.playbackPositionTicks?.ticks
                    if (resumePosition != null && resumePosition >= 2.minutes) {
                        // https://developer.android.com/training/tv/discovery/guidelines-app-developers#types-of-content
                        setLastPlaybackPositionMillis(resumePosition.inWholeMilliseconds.toInt())
                    }
                    dto.runTimeTicks
                        ?.ticks
                        ?.inWholeMilliseconds
                        ?.toInt()
                        ?.let(::setDurationMillis)

                    setTitle(item.title)
                    setDescription(dto.overview)
                    if (item.type == BaseItemKind.EPISODE) {
                        setEpisodeTitle(item.name)
                        dto.indexNumber?.let(::setEpisodeNumber)
                        dto.parentIndexNumber?.let(::setSeasonNumber)
                    }

                    setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
                    setPosterArtUri(item.getLocalImage(ImageType.THUMB))

                    setIntent(
                        Intent(context, MainActivity::class.java)
                            .putExtra(IntentService.INTENT_ITEM_ID, item.id.toString())
                            .putExtra(IntentService.INTENT_ITEM_TYPE, item.type.serialName)
                            .apply {
                                if (item.type == BaseItemKind.EPISODE) {
                                    putExtra(
                                        IntentService.INTENT_SERIES_ID,
                                        dto.seriesId?.toString(),
                                    )
                                    putExtra(
                                        IntentService.INTENT_SEASON_ID,
                                        dto.seasonId?.toString(),
                                    )
                                    dto.parentIndexNumber?.let {
                                        putExtra(
                                            IntentService.INTENT_SEASON_NUMBER,
                                            it,
                                        )
                                    }
                                    dto.indexNumber?.let {
                                        putExtra(
                                            IntentService.INTENT_EPISODE_NUMBER,
                                            it,
                                        )
                                    }
                                }
                            },
                    )
                }.build()

        companion object {
            const val WORK_NAME = "com.github.damontecres.wholphin.services.tvprovider.TvProviderWorker"
            const val PARAM_USER_ID = "userId"
            const val PARAM_SERVER_ID = "serverId"
        }
    }

fun <T> Cursor.map(transform: (Cursor) -> T): List<T> =
    this.use {
        buildList {
            if (moveToFirst()) {
                do {
                    add(transform.invoke(this@map))
                } while (moveToNext())
            }
        }
    }
