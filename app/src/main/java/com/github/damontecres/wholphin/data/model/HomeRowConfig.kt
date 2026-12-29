@file:UseSerializers(
    UUIDSerializer::class,
    DateTimeSerializer::class,
)

package com.github.damontecres.wholphin.data.model

import com.github.damontecres.wholphin.preferences.PrefContentScale
import com.github.damontecres.wholphin.ui.AspectRatio
import com.github.damontecres.wholphin.ui.Cards
import com.github.damontecres.wholphin.ui.components.ViewOptionImageType
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.main.settings.Options
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.serializer.DateTimeSerializer
import org.jellyfin.sdk.model.serializer.UUIDSerializer
import java.util.UUID

@Serializable
sealed interface HomeRowConfig {
    val viewOptions: HomeRowViewOptions

    fun updateViewOptions(viewOptions: HomeRowViewOptions): HomeRowConfig

    /**
     * Continue watching media that the user has started but not finished
     */
    @Serializable
    @SerialName("ContinueWatching")
    data class ContinueWatching(
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): ContinueWatching = this.copy(viewOptions = viewOptions)
    }

    /**
     * Next up row for next episodes in a series the user has started
     */
    @Serializable
    @SerialName("NextUp")
    data class NextUp(
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): NextUp = this.copy(viewOptions = viewOptions)
    }

    /**
     * Combined [ContinueWatching] and [NextUp]
     */
    @Serializable
    @SerialName("ContinueWatchingCombined")
    data class ContinueWatchingCombined(
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): ContinueWatchingCombined = this.copy(viewOptions = viewOptions)
    }

    /**
     * Media recently added to a library
     */
    @Serializable
    @SerialName("RecentlyAdded")
    data class RecentlyAdded(
        val parentId: UUID,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): RecentlyAdded = this.copy(viewOptions = viewOptions)
    }

    /**
     * Media recently released (premiere date) in a library
     */
    @Serializable
    @SerialName("RecentlyReleased")
    data class RecentlyReleased(
        val parentId: UUID,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): RecentlyReleased = this.copy(viewOptions = viewOptions)
    }

    /**
     * Row of a genres in a library
     */
    @Serializable
    @SerialName("Genres")
    data class Genres(
        val parentId: UUID,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions.genreDefault,
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): Genres = this.copy(viewOptions = viewOptions)
    }

    /**
     * Row of a studios in a library
     */
    @Serializable
    @SerialName("Studios")
    data class Studios(
        val parentId: UUID,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions.genreDefault,
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): Studios = this.copy(viewOptions = viewOptions)
    }

    /**
     * Favorites for a specific type
     */
    @Serializable
    @SerialName("Favorite")
    data class Favorite(
        val kind: BaseItemKind,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): Favorite = this.copy(viewOptions = viewOptions)
    }

    /**
     * Currently recording
     */
    @Serializable
    @SerialName("Recordings")
    data class Recordings(
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): Recordings = this.copy(viewOptions = viewOptions)
    }

    /**
     * Programs on now/recommended
     */
    @Serializable
    @SerialName("TvPrograms")
    data class TvPrograms(
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions.liveTvDefault,
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): TvPrograms = this.copy(viewOptions = viewOptions)
    }

    /**
     * Live TV channels
     */
    @Serializable
    @SerialName("TvChannels")
    data class TvChannels(
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions.liveTvDefault,
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): TvChannels = this.copy(viewOptions = viewOptions)
    }

    /**
     * Fetch suggestions from [com.github.damontecres.wholphin.services.SuggestionService] for the given parent ID
     */
    @Serializable
    @SerialName("Suggestions")
    data class Suggestions(
        val parentId: UUID,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): Suggestions = this.copy(viewOptions = viewOptions)
    }

    /**
     * Fetch by parent ID such as a library, collection, or playlist with optional simple sorting
     */
    @Serializable
    @SerialName("ByParent")
    data class ByParent(
        val parentId: UUID,
        val recursive: Boolean = false,
        val sort: SortAndDirection? = null,
        val filter: GetItemsFilter = GetItemsFilter(),
        override val title: String? = null,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig,
        HasHomeRowTitle {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): ByParent = this.copy(viewOptions = viewOptions)
    }

    /**
     * An arbitrary [HomeGetItemsFilter] allowing to query for most anything
     */
    @Serializable
    @SerialName("GetItems")
    data class GetItems(
        override val title: String,
        val filter: HomeGetItemsFilter,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig,
        HasHomeRowTitle {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): GetItems = this.copy(viewOptions = viewOptions)
    }

    /**
     * Fetch items from an arbitrary Jellyfin endpoint that returns a QueryResult<BaseItemDto>.
     * Lets third-party plugins (e.g. home-sections) contribute rows without Wholphin needing
     * specific knowledge of them.
     *
     * Headers/Query are a list of [KeyValueEntry] (not a Map) because the server-side plugin
     * config is persisted as XML, which doesn't support IDictionary.
     */
    @Serializable
    @SerialName("CustomEndpoint")
    data class CustomEndpoint(
        val endpoint: String,
        override val title: String,
        val headers: List<KeyValueEntry>? = null,
        val query: List<KeyValueEntry>? = null,
        override val viewOptions: HomeRowViewOptions = HomeRowViewOptions(),
    ) : HomeRowConfig,
        HasHomeRowTitle {
        override fun updateViewOptions(viewOptions: HomeRowViewOptions): CustomEndpoint = this.copy(viewOptions = viewOptions)
    }
}

@Serializable
data class KeyValueEntry(
    val key: String,
    val value: String,
)

/**
 * Root class for home page settings
 *
 * Contains the list of rows and a version
 */
@Serializable
@SerialName("HomePageSettings")
data class HomePageSettings(
    val rows: List<HomeRowConfig>,
    val version: Int,
) {
    companion object {
        val EMPTY = HomePageSettings(listOf(), SUPPORTED_HOME_PAGE_SETTINGS_VERSION)
    }
}

/**
 * This is the max version supported by this version of the app
 */
const val SUPPORTED_HOME_PAGE_SETTINGS_VERSION = 1

/**
 * View options for displaying a row
 *
 * Allows for changing things like height or aspect ratio
 */
@Serializable
data class HomeRowViewOptions(
    val heightDp: Int = Cards.HEIGHT_2X3_DP,
    val spacing: Int = 16,
    val contentScale: PrefContentScale = PrefContentScale.FILL,
    val aspectRatio: AspectRatio = AspectRatio.TALL,
    val imageType: ViewOptionImageType = ViewOptionImageType.PRIMARY,
    val showTitles: Boolean = false,
    val useSeries: Boolean = true,
    val episodeContentScale: PrefContentScale = PrefContentScale.FILL,
    val episodeAspectRatio: AspectRatio = AspectRatio.TALL,
    val episodeImageType: ViewOptionImageType = ViewOptionImageType.PRIMARY,
) {
    /**
     * Returns a valid [HomeRowViewOptions] based on minimum and maximum values
     */
    fun ensureValid(): HomeRowViewOptions =
        copy(
            heightDp = heightDp.coerceIn(Options.ViewOptionsCardHeight.min.toInt(), Options.ViewOptionsCardHeight.max.toInt()),
            spacing = spacing.coerceIn(Options.ViewOptionsSpacing.min.toInt(), Options.ViewOptionsSpacing.max.toInt()),
        )

    companion object {
        val genreDefault =
            HomeRowViewOptions(
                heightDp = Cards.HEIGHT_EPISODE,
                aspectRatio = AspectRatio.WIDE,
            )

        val liveTvDefault =
            HomeRowViewOptions(
                heightDp = Cards.HEIGHT_LIVE_TV,
                aspectRatio = AspectRatio.WIDE,
                contentScale = PrefContentScale.FIT,
            )
    }
}

/**
 * Subset of [GetItemsFilter]
 */
@Serializable
data class HomeGetItemsFilter(
    val sortBy: List<ItemSortBy>? = null,
    val sortOrder: List<SortOrder>? = null,
    val ids: List<UUID>? = null,
    val minCommunityRating: Double? = null,
    val minCriticRating: Double? = null,
    val recursive: Boolean? = null,
    val searchTerm: String? = null,
    val parentId: UUID? = null,
    val includeItemTypes: List<BaseItemKind>? = null,
    val isFavorite: Boolean? = null,
    val isPlayed: Boolean? = null,
    val officialRatings: Collection<String>? = null,
    val tags: List<String>? = null,
    val years: List<Int>? = null,
    val personIds: List<UUID>? = null,
    val minOfficialRating: String? = null,
    val hasOfficialRating: Boolean? = null,
    val studioIds: List<UUID>? = null,
    val genreIds: List<UUID>? = null,
    val minPremiereDate: LocalDateTime? = null,
    val maxPremiereDate: LocalDateTime? = null,
) {
    fun asGetItemsRequest() =
        GetItemsRequest(
            sortBy = sortBy,
            sortOrder = sortOrder,
            ids = ids,
            minCommunityRating = minCommunityRating,
            minCriticRating = minCriticRating,
            recursive = recursive,
            searchTerm = searchTerm,
            parentId = parentId,
            includeItemTypes = includeItemTypes,
            isFavorite = isFavorite,
            isPlayed = isPlayed,
            officialRatings = officialRatings,
            tags = tags,
            years = years,
            personIds = personIds,
            minOfficialRating = minOfficialRating,
            hasOfficialRating = hasOfficialRating,
            studioIds = studioIds,
            genreIds = genreIds,
        )
}

/**
 * Marks that a [HomeRowConfig] has a specific title instead of a predefined one
 */
interface HasHomeRowTitle {
    val title: String?
}
