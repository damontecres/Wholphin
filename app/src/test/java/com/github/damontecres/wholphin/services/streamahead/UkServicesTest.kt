package com.github.damontecres.wholphin.services.streamahead

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UkServicesTest {
    @Test
    fun `finds services whichever way the name is written`() {
        val result = findUkServices(listOf(1 to "Disney Plus", 2 to "Paramount+", 3 to "BBC iPlayer"))
        assertEquals(listOf("Disney+", "Paramount+", "BBC iPlayer"), result.map { it.name })
        assertEquals(listOf(listOf(1), listOf(2), listOf(3)), result.map { it.providerIds })
    }

    @Test
    fun `groups several providers into one service`() {
        val result = findUkServices(listOf(1 to "Now TV", 2 to "Sky Go", 3 to "Netflix", 4 to "Netflix Standard with Ads"))
        assertEquals(listOf(3, 4), result.first { it.slug == "netflix" }.providerIds)
        assertEquals(listOf(1, 2), result.first { it.slug == "now-sky" }.providerIds)
    }

    @Test
    fun `leaves out resold channels and stores`() {
        val result =
            findUkServices(
                listOf(1 to "Paramount+ Amazon Channel", 2 to "ITVX Amazon Channel", 3 to "Amazon Video", 4 to "Apple TV Store"),
            )
        assertTrue(result.isEmpty())
    }
}
