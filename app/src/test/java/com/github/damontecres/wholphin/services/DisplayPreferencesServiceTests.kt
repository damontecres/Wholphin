package com.github.damontecres.wholphin.services

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.extensions.displayPreferenceApi
import org.jellyfin.sdk.api.operations.DisplayPreferenceApi
import org.junit.Test
import java.util.UUID

class DisplayPreferencesServiceTests {
    private val userId = UUID.randomUUID()

    private val mockContext = mockk<Context>()
    private val mockApi = mockk<ApiClient>()
    private val mockDisplayPreferenceApi =
        mockk<DisplayPreferenceApi>(relaxed = true)

    private val service =
        DisplayPreferencesService(mockContext, mockApi)

    init {
        every { mockApi.displayPreferenceApi } returns
            mockDisplayPreferenceApi
    }

    @Test
    fun `Default identifier and client are preserved`() =
        runTest {
            verifyUpdate(
                DisplayPreferencesService.DEFAULT_DISPLAY_PREF_ID,
                DisplayPreferencesService.DEFAULT_CLIENT,
            )
        }

    @Test
    fun `Custom identifier is used for both read and write`() =
        runTest {
            verifyUpdate(
                "custom_preferences",
                DisplayPreferencesService.DEFAULT_CLIENT,
            )
        }

    @Test
    fun `Custom client is used for both read and write`() =
        runTest {
            verifyUpdate(
                DisplayPreferencesService.DEFAULT_DISPLAY_PREF_ID,
                "Custom Client",
            )
        }

    @Test
    fun `Custom identifier and client are preserved`() =
        runTest {
            verifyUpdate(
                "custom_preferences",
                "Custom Client",
            )
        }

    private suspend fun verifyUpdate(
        displayPreferencesId: String,
        client: String,
    ) {
        val original =
            testDisplayPreferencesDto.copy(
                customPrefs = mapOf("existing" to "preserved"),
            )

        val expected =
            original.copy(
                customPrefs =
                    mapOf(
                        "existing" to "preserved",
                        "updated" to "value",
                    ),
            )

        coEvery {
            mockDisplayPreferenceApi.getDisplayPreferences(
                userId = userId,
                displayPreferencesId = any(),
                client = any(),
            )
        } returns
            Response(
                content = original,
                status = 200,
                headers = mapOf(),
            )

        service.updateDisplayPreferences(
            userId = userId,
            displayPreferencesId = displayPreferencesId,
            client = client,
        ) {
            put("updated", "value")
        }

        coVerify(exactly = 1) {
            mockDisplayPreferenceApi.getDisplayPreferences(
                userId = userId,
                displayPreferencesId = displayPreferencesId,
                client = client,
            )
        }

        coVerify(exactly = 1) {
            mockDisplayPreferenceApi.updateDisplayPreferences(
                displayPreferencesId = displayPreferencesId,
                userId = userId,
                client = client,
                data = expected,
            )
        }
    }
}
