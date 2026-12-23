package com.github.damontecres.wholphin.data

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.ItemTrackModification
import com.github.damontecres.wholphin.data.model.RelativeMediaStream
import com.github.damontecres.wholphin.data.model.SeriesTrackChoice
import com.github.damontecres.wholphin.data.model.SeriesTrackChoiceType
import com.github.damontecres.wholphin.data.model.TrackIndex
import com.github.damontecres.wholphin.preferences.MaxResolution
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.StreamChoiceResult
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

/**
 * Wrapper for [ItemPlaybackDao] to save [ItemPlayback] objects and also convert them into [ChosenStreams]
 */
@Singleton
class ItemPlaybackRepository
    @Inject
    constructor(
        val serverRepository: ServerRepository,
        val itemPlaybackDao: ItemPlaybackDao,
        private val seriesTrackChoiceDao: SeriesTrackChoiceDao,
        private val streamChoiceService: StreamChoiceService,
    ) {
        /**
         * Get the chosen source & stream for the given item
         *
         * This will be either the explicit choice from the user ([ItemPlayback]) or the default choices
         *
         * @see getChosenItemFromPlayback
         */
        suspend fun getSelectedTracks(
            itemId: UUID,
            item: BaseItem,
            prefs: UserPreferences,
        ): ChosenStreams? =
            serverRepository.currentUser?.let { user ->
                val itemPlayback = itemPlaybackDao.getItem(user = user, itemId = itemId)
                return getChosenItemFromPlayback(item, itemPlayback, prefs)
            }

        suspend fun getChosenItemFromPlayback(
            item: BaseItem,
            itemPlayback: ItemPlayback?,
            prefs: UserPreferences,
        ): ChosenStreams? {
            val audioStc =
                streamChoiceService.getSeriesTrackChoices(
                    item.data,
                    SeriesTrackChoiceType.AUDIO,
                )
            val subtitleStc =
                streamChoiceService.getSeriesTrackChoices(
                    item.data,
                    SeriesTrackChoiceType.SUBTITLE,
                )
            return getChosenItemFromPlayback(item, itemPlayback, audioStc, subtitleStc, prefs)
        }

        /**
         * Get the chosen source & stream for the given item
         *
         * This will be either the explicit choice from the provided [ItemPlayback] & [SeriesTrackChoice] or the default choices if they are null
         */
        fun getChosenItemFromPlayback(
            item: BaseItem,
            itemPlayback: ItemPlayback?,
            audioStc: List<SeriesTrackChoice>,
            subtitleStc: List<SeriesTrackChoice>,
            prefs: UserPreferences,
        ): ChosenStreams? {
            Timber.v(
                "For %s: itemPlayback=%s, audioStc=%s, subtitleStc=%s",
                item.id,
                itemPlayback != null,
                audioStc.isNotEmpty(),
                subtitleStc.isNotEmpty(),
            )
            val source =
                item.data.mediaSources?.firstOrNull { it.id?.toUUIDOrNull() == itemPlayback?.sourceId }
                    ?: streamChoiceService.chooseSource(
                        item.data.mediaSources.orEmpty(),
                        MaxResolution.fromValue(prefs.appPreferences.playbackPreferences.overrides.maxResolution),
                    )
            if (source != null) {
                val audioResult =
                    streamChoiceService.chooseAudioStream(
                        candidates =
                            source.mediaStreams
                                ?.filter { it.type == MediaStreamType.AUDIO }
                                .orEmpty(),
                        itemPlayback = itemPlayback,
                        stc = audioStc,
                        prefs = prefs,
                    )
                val subtitleStream =
                    streamChoiceService.chooseSubtitleStream(
                        audioStreamLang = audioResult.stream?.language,
                        candidates =
                            source.mediaStreams
                                ?.filter { it.type == MediaStreamType.SUBTITLE }
                                .orEmpty(),
                        itemPlayback = itemPlayback,
                        stc = subtitleStc,
                        prefs = prefs,
                    )
                return ChosenStreams(
                    itemPlayback = itemPlayback,
                    audioStc = audioStc,
                    subtitleStc = subtitleStc,
                    itemId = item.id,
                    source = source,
                    videoStream = source.mediaStreams?.firstOrNull { it.type == MediaStreamType.VIDEO },
                    audioStream = audioResult,
                    subtitleStream = subtitleStream,
                    subtitlesDisabled = itemPlayback?.subtitleIndex == TrackIndex.DISABLED,
                )
            } else {
                return null
            }
        }

        /**
         * Save the choice for a specific media source for an item
         */
        suspend fun savePlayVersion(
            itemId: UUID,
            sourceId: UUID,
        ): ItemPlayback? =
            withContext(WholphinDispatchers.IO) {
                serverRepository.currentUser?.let { user ->
                    val itemPlayback =
                        ItemPlayback(
                            userId = user.rowId,
                            itemId = itemId,
                            sourceId = sourceId,
                        )
                    Timber.v("Saving play version %s", itemPlayback)
                    saveItemPlayback(itemPlayback)
                }
            }

        /**
         * Save the chosen track (index & type) for an item
         *
         * Additionally, if the item is part of a TV Series, store the language as the preferred one for this series
         */
        suspend fun saveTrackSelection(
            item: BaseItem,
            itemPlayback: ItemPlayback?,
            trackIndex: Int,
            type: MediaStreamType,
        ): ItemPlayback =
            serverRepository.current.value!!.let { current ->
                val source =
                    itemPlayback?.sourceId?.let { sourceId ->
                        item.data.mediaSources?.firstOrNull { it.id?.toUUIDOrNull() == sourceId }
                    } ?: streamChoiceService.chooseSource(item.data, null)
                if (source == null) {
                    Timber.w("Could not find media source for ${item.id}")
                    throw IllegalArgumentException("Could not find media source for ${item.id}")
                }
                var toSave =
                    itemPlayback ?: ItemPlayback(
                        userId = current.user.rowId,
                        itemId = item.id,
                        sourceId = source.id?.toUUIDOrNull(),
                    )
                toSave =
                    when (type) {
                        MediaStreamType.AUDIO -> toSave.copy(audioIndex = trackIndex)
                        MediaStreamType.SUBTITLE -> toSave.copy(subtitleIndex = trackIndex)
                        else -> toSave
                    }
                Timber.v("Saving track selection %s", toSave)
                toSave = saveItemPlayback(toSave)
                val seriesId = item.data.seriesId
                if (seriesId != null || item.data.parentId != null) {
                    if (type == MediaStreamType.AUDIO) {
                        val stream =
                            RelativeMediaStream.from(trackIndex, source.mediaStreams.orEmpty())
                        if (stream?.language != null) {
                            streamChoiceService.saveSeriesTrackChoice(
                                item.data,
                                stream.type,
                                stream,
                            )
                        }
                    } else if (type == MediaStreamType.SUBTITLE) {
                        if (trackIndex == TrackIndex.DISABLED) {
                            streamChoiceService.saveDisabledSeriesTrackChoice(
                                item.data,
                                MediaStreamType.SUBTITLE,
                            )
                        } else if (trackIndex == TrackIndex.ONLY_FORCED) {
                            streamChoiceService.saveOnlyForcedSeriesTrackChoice(
                                item.data,
                                MediaStreamType.SUBTITLE,
                            )
                        } else {
                            val stream =
                                RelativeMediaStream.from(trackIndex, source.mediaStreams.orEmpty())
                            if (stream?.language != null) {
                                streamChoiceService.saveSeriesTrackChoice(
                                    item.data,
                                    stream.type,
                                    stream,
                                )
                            }
                        }
                    }
                }
                toSave
            }

        /**
         * Saves the [ItemPlayback] into the database, returning the same object with the rowId updated if needed
         */
        suspend fun saveItemPlayback(itemPlayback: ItemPlayback): ItemPlayback {
            val toSave =
                if (itemPlayback.userId < 0) {
                    val userRowId =
                        serverRepository.currentUser
                            ?.rowId
                            ?.takeIf { it >= 0 }
                            ?: throw IllegalStateException("Trying to save an ItemPlayback without a user, but there is no current user")
                    itemPlayback.copy(userId = userRowId)
                } else {
                    itemPlayback
                }
            val id = itemPlaybackDao.saveItem(toSave)
            return toSave.copy(rowId = id)
        }

        /**
         * Wrapper for [ItemPlaybackDao.getTrackModifications] to get the [ItemTrackModification] for an item, if any
         */
        suspend fun getTrackModifications(
            itemId: UUID,
            trackIndex: Int,
        ): ItemTrackModification? =
            serverRepository.currentUser?.rowId?.let { userId ->
                itemPlaybackDao.getTrackModifications(userId, itemId, trackIndex)
            }

        /**
         * Create and save a [ItemTrackModification] via [ItemPlaybackDao.saveItem]
         */
        suspend fun saveTrackModifications(
            itemId: UUID,
            trackIndex: Int,
            delay: Duration,
        ) {
            serverRepository.currentUser?.rowId?.let { userId ->
                Timber.v("Saving track mod item=%s, track=%s, delay=%s", itemId, trackIndex, delay)
                itemPlaybackDao.saveItem(
                    ItemTrackModification(
                        userId,
                        itemId,
                        trackIndex,
                        delay.inWholeMilliseconds,
                    ),
                )
            }
        }

        /**
         * Clear the user's source/stream choices for an item
         */
        suspend fun deleteChosenStreams(chosenStreams: ChosenStreams?) {
            Timber.d("deleteChosenStreams: %s", chosenStreams)
            val stc = chosenStreams?.audioStc.orEmpty() + chosenStreams?.subtitleStc.orEmpty()
            if (stc.isNotEmpty()) {
                Timber.d("Deleting %s", stc)
                seriesTrackChoiceDao.delete(stc)
            }
            chosenStreams?.itemPlayback?.let {
                Timber.d("Deleting %s", it)
                itemPlaybackDao.deleteItem(it)
            }
        }
    }

/**
 * Info about which media source and streams the user/app has chosen for playback
 */
data class ChosenStreams(
    val itemPlayback: ItemPlayback?,
    val audioStc: List<SeriesTrackChoice>,
    val subtitleStc: List<SeriesTrackChoice>,
    val itemId: UUID,
    val source: MediaSourceInfo,
    val videoStream: MediaStream?,
    val audioStream: StreamChoiceResult,
    val subtitleStream: StreamChoiceResult,
    val subtitlesDisabled: Boolean,
)
