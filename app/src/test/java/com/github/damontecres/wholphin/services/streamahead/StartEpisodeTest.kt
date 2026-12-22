package com.github.damontecres.wholphin.services.streamahead

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class StartEpisodeTest {
    private val today = LocalDate.of(2026, 12, 22)

    @Test
    fun `formats codes`() {
        assertEquals("S03E04", episodeCode(3, 4))
        assertEquals("S12E101", episodeCode(12, 101))
    }

    @Test
    fun `parses dates and tolerates bad ones`() {
        assertEquals(LocalDate.of(2024, 9, 5), parseAirDate("2024-09-05"))
        assertEquals(LocalDate.of(2024, 9, 5), parseAirDate("2024-09-05T00:00:00.000Z"))
        assertNull(parseAirDate(null))
        assertNull(parseAirDate(""))
        assertNull(parseAirDate("soon"))
    }

    @Test
    fun `an episode airing today has aired, an undated one has not`() {
        assertTrue(hasAired(today, today))
        assertFalse(hasAired(today.plusDays(1), today))
        assertFalse(hasAired(null, today))
    }

    @Test
    fun `offers seasons in order without specials`() {
        assertEquals(listOf(1, 2, 3), startableSeasons(listOf(0, 3, 1, null, 2, 2)))
    }
}
