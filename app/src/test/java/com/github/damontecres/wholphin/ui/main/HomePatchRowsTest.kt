package com.github.damontecres.wholphin.ui.main

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.UserDataUpdate
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.util.EmptyStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert
import org.junit.Test
import java.util.UUID

class HomePatchRowsTest {
    private val id = UUID.randomUUID()

    private fun userData(
        played: Boolean,
        playedPercentage: Double?,
    ) = UserItemDataDto(
        playbackPositionTicks = 0L,
        playedPercentage = playedPercentage,
        playCount = 0,
        isFavorite = false,
        played = played,
        key = "",
        itemId = id,
    )

    private fun row(vararg items: BaseItem?) = HomeRowLoadingState.Success(EmptyStringProvider, items.toList())

    @Test
    fun `item is patched in every row, other rows stay the same instance`() {
        val target = BaseItem(movie(id).copy(userData = userData(false, 19.5)))
        val other = BaseItem(movie())
        val rowA = row(other, target)
        val rowB = row(target, null)
        val rowC = row(other)
        val pending = HomeRowLoadingState.Pending(EmptyStringProvider)

        val result = patchRows(listOf(rowA, rowB, rowC, pending), UserDataUpdate(id, userData(true, null)))

        val a = result[0] as HomeRowLoadingState.Success
        val b = result[1] as HomeRowLoadingState.Success
        Assert.assertTrue(a.items[1]!!.played)
        Assert.assertNull(
            a.items[1]!!
                .data.userData
                ?.playedPercentage,
        )
        Assert.assertSame(other, a.items[0])
        Assert.assertTrue(b.items[0]!!.played)
        Assert.assertNull(b.items[1])
        Assert.assertSame(rowC, result[2])
        Assert.assertSame(pending, result[3])
    }
}
