package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.toServerString
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.TimerInfoDto
import org.jellyfin.sdk.model.api.request.GetLiveTvChannelsRequest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Functions for recording live tv programs
 */
@Singleton
class LiveTvService
    @Inject
    constructor(
        private val api: ApiClient,
    ) {
        /**
         * Fetch Live TV channels ordered according to user preferences
         */
        suspend fun getChannels(
            userId: UUID?,
            sortByRecentlyWatched: Boolean,
            favoriteChannelsAtBeginning: Boolean,
            addCurrentProgram: Boolean = false,
        ): List<BaseItemDto> =
            api.liveTvApi
                .getLiveTvChannels(
                    GetLiveTvChannelsRequest(
                        startIndex = 0,
                        userId = userId,
                        enableFavoriteSorting = favoriteChannelsAtBeginning,
                        sortBy =
                            if (sortByRecentlyWatched) {
                                listOf(ItemSortBy.DATE_PLAYED)
                            } else {
                                null
                            },
                        sortOrder =
                            if (sortByRecentlyWatched) {
                                SortOrder.DESCENDING
                            } else {
                                null
                            },
                        addCurrentProgram = addCurrentProgram,
                    ),
                ).content.items

        /**
         * Fetch a tv program by ID
         */
        suspend fun fetchProgramForDialog(programId: UUID): BaseItem {
            val result =
                api.liveTvApi
                    .getProgram(programId.toServerString())
                    .content
                    .let { BaseItem(it) }
            return result
        }

        /**
         * Cancel a recording by [timerId]
         *
         * @param series whether the timerId is a series recording or not
         * @param timerId the recording ID
         */
        suspend fun cancelRecording(
            series: Boolean,
            timerId: String?,
        ): Boolean =
            if (timerId != null) {
                if (series) {
                    api.liveTvApi.cancelSeriesTimer(timerId)
                } else {
                    api.liveTvApi.cancelTimer(timerId)
                }
                true
            } else {
                false
            }

        /**
         * Record tv program
         *
         * @param programId the tv program ID
         * @param series whether to set up series recording or just a single recording
         */
        suspend fun record(
            programId: UUID,
            series: Boolean,
        ) {
            val d by api.liveTvApi.getDefaultTimer(programId.toServerString())
            if (series) {
                api.liveTvApi.createSeriesTimer(d)
            } else {
                val payload =
                    TimerInfoDto(
                        id = d.id,
                        type = d.type,
                        serverId = d.serverId,
                        externalId = d.externalId,
                        channelId = d.channelId,
                        externalChannelId = d.externalChannelId,
                        channelName = d.channelName,
                        programId = d.programId,
                        externalProgramId = d.externalProgramId,
                        name = d.name,
                        overview = d.overview,
                        startDate = d.startDate,
                        endDate = d.endDate,
                        serviceName = d.serviceName,
                        priority = d.priority,
                        prePaddingSeconds = d.prePaddingSeconds,
                        postPaddingSeconds = d.postPaddingSeconds,
                        isPrePaddingRequired = d.isPrePaddingRequired,
                        isPostPaddingRequired = d.isPostPaddingRequired,
                        keepUntil = d.keepUntil,
                    )
                api.liveTvApi.createTimer(payload)
            }
        }
    }
