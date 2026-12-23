package com.github.damontecres.wholphin.test

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.EncryptedString
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.ibm.icu.impl.Assert
import io.mockk.MockKMatcherScope
import io.mockk.every
import io.mockk.mockk
import org.jellyfin.sdk.model.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.NameGuidPair
import org.jellyfin.sdk.model.api.UserDto
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

fun MockKMatcherScope.nonBlankString() = match<String> { it.isNotNullOrBlank() }

/**
 * Create a simple [BaseItemDto] movie
 */
fun movie(
    id: UUID = UUID.randomUUID(),
    name: String = "Test Movie",
    genres: List<NameGuidPair>? = null,
): BaseItemDto =
    BaseItemDto(
        id = id,
        type = BaseItemKind.MOVIE,
        name = name,
        seriesId = null,
        genreItems = genres,
    )

/**
 * Create a simple [BaseItemDto] tv episode
 */
fun episode(
    id: UUID = UUID.randomUUID(),
    seriesId: UUID,
    name: String = "Test Episode",
    genres: List<NameGuidPair>? = null,
): BaseItemDto =
    BaseItemDto(
        id = id,
        type = BaseItemKind.EPISODE,
        name = name,
        seriesId = seriesId,
        genreItems = genres,
    )

/**
 * Create a simple [BaseItemDto] song
 */
fun song(
    id: UUID = UUID.randomUUID(),
    albumId: UUID? = null,
    name: String = "Test Song",
    genres: List<NameGuidPair>? = null,
): BaseItemDto =
    BaseItemDto(
        id = id,
        type = BaseItemKind.AUDIO,
        name = name,
        albumId = albumId,
        seriesId = null,
        genreItems = genres,
    )

/**
 * Create a simple [BaseItemDto] playlist
 */
fun playlist(
    id: UUID = UUID.randomUUID(),
    name: String = "Test Playlist",
    genres: List<NameGuidPair>? = null,
): BaseItemDto =
    BaseItemDto(
        id = id,
        type = BaseItemKind.PLAYLIST,
        name = name,
        seriesId = null,
        genreItems = genres,
    )

/**
 * Create a simple [BaseItemDto] of the specified type
 */
fun item(
    type: BaseItemKind,
    id: UUID = UUID.randomUUID(),
    name: String = "Test $type",
    genres: List<NameGuidPair>? = null,
): BaseItemDto =
    BaseItemDto(
        id = id,
        type = type,
        name = name,
        seriesId = null,
        genreItems = genres,
    )

fun server(serverId: UUID = UUID.randomUUID()) = JellyfinServer(serverId, "test server", "http://localhost:8096", "10.11.11")

fun user(
    serverId: UUID,
    userId: UUID = UUID.randomUUID(),
) = JellyfinUser(
    rowId = 1,
    id = userId,
    serverId = serverId,
    name = "test-user",
    accessToken = mockAccessToken(),
    pin = null,
)

fun userDto(userId: UUID) =
    UserDto(
        id = userId,
        name = "test-user",
        serverName = "test server",
        hasPassword = true,
        hasConfiguredPassword = true,
        hasConfiguredEasyPassword = false,
    )

fun currentUser(
    serverId: UUID = UUID.randomUUID(),
    userId: UUID = UUID.randomUUID(),
) = CurrentUser(
    server(serverId),
    user(userId),
)

fun mockAccessToken(token: String = "token"): EncryptedString {
    val mock = mockk<EncryptedString>()
    every { mock.encrypted } returns token
    every { mock.decrypted } returns token
    return mock
}

/**
 * Asserts that the object is not null and is type `T`
 *
 * Includes a [contract] to smart-cast the object to T
 */
@OptIn(ExperimentalContracts::class)
inline fun <reified T : Any> assertIs(obj: Any?) {
    contract {
        returns() implies (obj is T)
    }
    assertNotNull(obj)
    val result = T::class.isInstance(obj)
    if (!result) {
        Assert.fail("Expected type=${T::class.qualifiedName}, actual type= ${obj!!::class.qualifiedName} ")
    }
}

/**
 * Asserts that the object is not null
 *
 * Includes a [contract] to smart-cast the object to T
 */
@OptIn(ExperimentalContracts::class)
fun assertNotNull(obj: Any?) {
    contract {
        returns() implies (obj != null)
    }
    org.junit.Assert.assertNotNull(obj)
}

/**
 * Resolves a string resource using the test application context. This is useful for UI unit tests.
 */
fun testStringResource(
    @StringRes resId: Int,
) = ApplicationProvider.getApplicationContext<Context>().getString(resId)

/**
 * Returns the [SemanticsProperties.Text] of the node iff there is exactly 1 value
 *
 * @throws [AssertionError] if there is not exactly 1 value
 */
fun SemanticsNodeInteraction.semanticTextValue(): String {
    val texts = fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)
    assertNotNull(texts)
    if (texts.size != 1) {
        throw AssertionError("Node does not have exactly 1 text: ${texts.size}")
    }
    return texts.first().toString()
}
