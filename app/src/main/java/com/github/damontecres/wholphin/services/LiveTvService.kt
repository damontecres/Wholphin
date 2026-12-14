package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.toServerString
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.TimerInfoDto
import org.jellyfin.sdk.model.api.GetProgramsDto
import org.jellyfin.sdk.model.api.request.GetLiveTvChannelsRequest
import java.time.LocalDateTime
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
         * Fetch the programme following the current one for each channel using a single request
         */
        suspend fun getNextPrograms(
            userId: UUID?,
            channelIds: List<UUID>,
            now: LocalDateTime = LocalDateTime.now(),
        ): Map<UUID, BaseItemDto> {
            if (channelIds.isEmpty()) return emptyMap()
            val programs =
                api.liveTvApi
                    .getPrograms(
                        GetProgramsDto(
                            userId = userId,
                            channelIds = channelIds,
                            minEndDate = now.plusMinutes(1),
                            maxStartDate = now.plusHours(NEXT_PROGRAM_WINDOW_HOURS),
                            sortBy = listOf(ItemSortBy.START_DATE),
                            limit = channelIds.size * 2,
                            enableImages = false,
                            enableUserData = false,
                        ),
                    ).content.items
            return pickNextPrograms(programs, now)
        }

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

private const val NEXT_PROGRAM_WINDOW_HOURS = 6L

/** For each channel, the earliest programme that starts after [now] */
internal fun pickNextPrograms(
    programs: List<BaseItemDto>,
    now: LocalDateTime,
): Map<UUID, BaseItemDto> =
    programs
        .filter { it.channelId != null && it.startDate?.isAfter(now) == true }
        .groupBy { it.channelId!! }
        .mapValues { (_, list) -> list.minBy { it.startDate!! } }
