package com.github.damontecres.wholphin.util

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.withUserData
import com.github.damontecres.wholphin.test.movie
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert
import org.junit.Test
import java.util.UUID

class RequestPagerUserDataTest {
    private class ListPager<T>(
        private val all: List<T>,
        scope: kotlinx.coroutines.CoroutineScope,
    ) : RequestPager<T>(scope, pageSize = 2) {
        var fetches = 0

        override suspend fun fetchPage(
            pageNumber: Int,
            includeTotalCount: Boolean,
        ): QueryResult<T> {
            fetches++
            val from = pageNumber * pageSize
            return QueryResult(all.subList(from, minOf(from + pageSize, all.size)), all.size)
        }
    }

    private fun userData(
        itemId: UUID,
        played: Boolean,
        positionTicks: Long,
        playedPercentage: Double?,
    ) = UserItemDataDto(
        playbackPositionTicks = positionTicks,
        playedPercentage = playedPercentage,
        playCount = 0,
        isFavorite = false,
        played = played,
        key = "",
        itemId = itemId,
    )

    @Test
    fun `replaceCached patches matching items on every cached page`() =
        runTest {
            val pager = ListPager(listOf("a", "b", "c", "a", "e"), backgroundScope)
            pager.init(0)
            pager.getBlocking(2) // page 1 cached, page 2 not
            val fetchesBefore = pager.fetches

            val changed = pager.replaceCached { if (it == "a") "A" else null }

            Assert.assertEquals(listOf(0, 3), changed.sorted())
            Assert.assertEquals("A", pager.getBlocking(0))
            Assert.assertEquals("A", pager.getBlocking(3))
            Assert.assertEquals("b", pager.getBlocking(1))
            // Nothing fetched by the patch itself
            Assert.assertEquals(fetchesBefore, pager.fetches)
            Assert.assertEquals(listOf(1), pager.cachedPositions { it == "b" })
        }

    @Test
    fun `replaceCached without a match changes nothing`() =
        runTest {
            val pager = ListPager(listOf("a", "b"), backgroundScope)
            pager.init(0)
            Assert.assertEquals(emptyList<Int>(), pager.replaceCached { null })
            Assert.assertEquals("a", pager.getBlocking(0))
        }

    @Test
    fun `unwatching clears the progress bar of a cached card`() =
        runTest {
            // Progress -> watched -> unwatched: the server clears the percentage. The card draws the
            // bar from playedPercentage, so the complete user data must be replaced.
            val id = UUID.randomUUID()
            val other = UUID.randomUUID()
            val withProgress =
                BaseItem(movie(id).copy(userData = userData(id, false, 12_320_000_000L, 19.5)))
            val pager =
                ListPager(listOf(withProgress, BaseItem(movie(other))), backgroundScope)
            pager.init(0)

            val unplayed = userData(id, false, 0L, null)
            pager.replaceCached { if (it.id == id) it.withUserData(unplayed) else null }

            val card = pager.getBlocking(0)!!
            Assert.assertNull(card.data.userData?.playedPercentage)
            Assert.assertEquals(0L, card.data.userData?.playbackPositionTicks)
            Assert.assertFalse(card.played)
            Assert.assertEquals("Test Movie", card.data.name)
            Assert.assertNull(pager.getBlocking(1)!!.data.userData)
        }
}
