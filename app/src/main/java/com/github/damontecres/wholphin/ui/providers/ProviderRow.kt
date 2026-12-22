package com.github.damontecres.wholphin.ui.providers

import androidx.annotation.StringRes
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.filter.DiscoverFilter
import com.github.damontecres.wholphin.data.filter.DiscoverSort
import com.github.damontecres.wholphin.data.filter.DiscoverSortAndDirection
import java.time.LocalDate

private const val NEW_SERIES_DAYS = 60L
private const val MIN_VOTES = 200
private const val MIN_RATING = 8

// TMDB genre IDs for TV
private const val GENRE_COMEDY = 35
private const val GENRE_CRIME = 80
private const val GENRE_DOCUMENTARY = 99
private const val GENRE_DRAMA = 18

/**
 * A row on a provider page and the Seerr query that fills it
 */
data class ProviderRow(
    @param:StringRes val title: Int,
    val filter: DiscoverFilter,
)

/**
 * The rows that Seerr can supply for a streaming service
 *
 * "Newly added" and "trending on this service" are missing on purpose: Seerr has neither. They will
 * come from StreamAhead.
 */
fun providerRows(
    providerIds: List<Int>,
    today: LocalDate,
): List<ProviderRow> {
    val base = DiscoverFilter(networkIds = providerIds, sortBy = DiscoverSortAndDirection())
    return listOf(
        ProviderRow(R.string.provider_popular, base),
        ProviderRow(
            R.string.provider_new_series,
            base.copy(
                firstAirDateGte = today.minusDays(NEW_SERIES_DAYS),
                firstAirDateLte = today,
            ),
        ),
        ProviderRow(
            R.string.provider_highly_rated,
            base.copy(
                sortBy = DiscoverSortAndDirection(DiscoverSort.TMDB_VOTE),
                voteAverageGte = MIN_RATING,
                voteCountGte = MIN_VOTES,
            ),
        ),
        ProviderRow(R.string.provider_crime, base.copy(genreIds = listOf(GENRE_CRIME))),
        ProviderRow(R.string.provider_drama, base.copy(genreIds = listOf(GENRE_DRAMA))),
        ProviderRow(R.string.provider_comedy, base.copy(genreIds = listOf(GENRE_COMEDY))),
        ProviderRow(R.string.provider_documentaries, base.copy(genreIds = listOf(GENRE_DOCUMENTARY))),
    )
}
