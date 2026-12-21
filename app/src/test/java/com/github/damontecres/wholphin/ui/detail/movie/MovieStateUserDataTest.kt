package com.github.damontecres.wholphin.ui.detail.movie

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.UserDataUpdate
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.successValue
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert
import org.junit.Test
import java.util.UUID

class MovieStateUserDataTest {
    private fun userData(
        itemId: UUID,
        played: Boolean,
    ) = UserItemDataDto(
        playbackPositionTicks = 0L,
        playCount = if (played) 1 else 0,
        isFavorite = false,
        played = played,
        key = "",
        itemId = itemId,
    )

    @Test
    fun `movie and similar items are patched`() {
        val id = UUID.randomUUID()
        val similarId = UUID.randomUUID()
        val state =
            MovieState(
                loading = DataLoadingState.Success(BaseItem(movie(id))),
                similar = listOf(BaseItem(movie(similarId)), BaseItem(movie())),
            )

        val movieUpdated = state.withUserData(UserDataUpdate(id, userData(id, true)))
        Assert.assertTrue(movieUpdated.loading.successValue!!.played)
        Assert.assertSame(state.similar, movieUpdated.similar)

        val similarUpdated = state.withUserData(UserDataUpdate(similarId, userData(similarId, true)))
        Assert.assertTrue(similarUpdated.similar[0].played)
        Assert.assertSame(state.similar[1], similarUpdated.similar[1])
        Assert.assertSame(state.loading, similarUpdated.loading)
    }

    @Test
    fun `unrelated update keeps the state`() {
        val state = MovieState(loading = DataLoadingState.Success(BaseItem(movie())))
        val other = UUID.randomUUID()
        Assert.assertSame(state, state.withUserData(UserDataUpdate(other, userData(other, true))))
    }
}
