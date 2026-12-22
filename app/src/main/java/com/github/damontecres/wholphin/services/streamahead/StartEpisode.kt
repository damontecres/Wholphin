package com.github.damontecres.wholphin.services.streamahead

import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * An episode that can be chosen as the place to start a series
 */
data class StartEpisode(
    val season: Int,
    val number: Int,
    val name: String?,
    val airDate: LocalDate?,
    val aired: Boolean,
) {
    /**
     * For example S03E04
     */
    val code: String get() = episodeCode(season, number)
}

fun episodeCode(
    season: Int,
    number: Int,
): String = "S${season.toString().padStart(2, '0')}E${number.toString().padStart(2, '0')}"

/**
 * Parse a date from Seerr, which can be null, blank, or malformed
 */
fun parseAirDate(date: String?): LocalDate? =
    if (date.isNullOrBlank()) {
        null
    } else {
        try {
            LocalDate.parse(date.take(10))
        } catch (_: DateTimeParseException) {
            null
        }
    }

/**
 * An episode without a date is treated as not aired, because StreamAhead cannot search for it
 */
fun hasAired(
    airDate: LocalDate?,
    today: LocalDate,
): Boolean = airDate != null && !airDate.isAfter(today)

/**
 * The seasons to offer, in order. Specials (season 0) are left out.
 */
fun startableSeasons(seasonNumbers: List<Int?>): List<Int> =
    seasonNumbers
        .filterNotNull()
        .filter { it > 0 }
        .distinct()
        .sorted()
