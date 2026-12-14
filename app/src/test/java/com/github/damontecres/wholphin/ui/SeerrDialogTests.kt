package com.github.damontecres.wholphin.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.SeerrAuthMethod
import com.github.damontecres.wholphin.services.SeerrConnectionStatus
import com.github.damontecres.wholphin.services.SeerrServerRepository
import com.github.damontecres.wholphin.services.SeerrState
import com.github.damontecres.wholphin.services.ServerPluginApi
import com.github.damontecres.wholphin.test.NoHiltTestActivity
import com.github.damontecres.wholphin.test.addActivityToRobolectricRule
import com.github.damontecres.wholphin.test.testStringResource
import com.github.damontecres.wholphin.test.user
import com.github.damontecres.wholphin.ui.setup.seerr.AddSeerServerDialog
import com.github.damontecres.wholphin.ui.setup.seerr.SeerrDialog
import com.github.damontecres.wholphin.ui.setup.seerr.SeerrDialogMode
import com.github.damontecres.wholphin.ui.setup.seerr.SwitchSeerrViewModel
import com.github.damontecres.wholphin.ui.theme.WholphinTheme
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import dagger.hilt.android.testing.HiltTestApplication
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import okhttp3.OkHttpClient
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.authenticationApi
import org.jellyfin.sdk.api.operations.AuthenticationApi
import org.jellyfin.sdk.model.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(application = HiltTestApplication::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SeerrDialogTests {
    @get:Rule(order = 1)
    val addActivityToRobolectricRule = addActivityToRobolectricRule(NoHiltTestActivity::class)

    @get:Rule(order = 2)
    val composeTestRule = createAndroidComposeRule<NoHiltTestActivity>()

    lateinit var switchSeerrViewModel: SwitchSeerrViewModel

    @Before
    fun setup() {
        WholphinDispatchers.configure(TestModule.testDispatcher)
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
    }

    private val labelUrl = composeTestRule.onNodeWithText(testStringResource(R.string.url))
    private val labelUsername = composeTestRule.onNodeWithText(testStringResource(R.string.username))
    private val labelPassword = composeTestRule.onNodeWithText(testStringResource(R.string.password))
    private val labelApiKey = composeTestRule.onNodeWithText(testStringResource(R.string.api_key))

    private val editTextUrl = composeTestRule.onNodeWithTag("url")
    private val editTextUsername = composeTestRule.onNodeWithTag("username")
    private val editTextPassword = composeTestRule.onNodeWithTag("password")
    private val editTextApiKey = composeTestRule.onNodeWithTag("apikey")

    private val buttonSubmit = composeTestRule.onNodeWithText(testStringResource(R.string.submit))

    @Test
    fun `Basic submit url username password`() {
        var submitUrl = ""
        var submitUsername = ""
        var submitPassword = ""
        var submitAuthMethod: SeerrAuthMethod? = null
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = null,
                    initialUrl = null,
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod ->
                        submitUrl = url
                        submitUsername = username
                        submitPassword = password
                        submitAuthMethod = authMethod
                    },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.JELLYFIN,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        labelUrl.assertIsDisplayed()
        labelUsername.assertIsDisplayed()
        labelPassword.assertIsDisplayed()

        val buttonSubmit = buttonSubmit
        buttonSubmit.assertIsDisplayed()
        buttonSubmit.assertIsNotEnabled()

        editTextUrl.assertIsFocused()

        editTextUrl.performTextInput("localhost")
        editTextUsername.performTextInput("username123")
        editTextPassword.performTextInput("password123")

        buttonSubmit.assertIsEnabled()

        buttonSubmit.requestFocus().performClickEnter()

        assertEquals("localhost", submitUrl)
        assertEquals("username123", submitUsername)
        assertEquals("password123", submitPassword)
        assertEquals(SeerrAuthMethod.JELLYFIN, submitAuthMethod)
    }

    @Test
    fun `Basic submit provided username`() {
        var submitUrl = ""
        var submitUsername = ""
        var submitPassword = ""
        var submitAuthMethod: SeerrAuthMethod? = null
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = "username456",
                    initialUrl = null,
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod ->
                        submitUrl = url
                        submitUsername = username
                        submitPassword = password
                        submitAuthMethod = authMethod
                    },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.JELLYFIN,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        editTextUrl.assertIsFocused()

        labelUrl.assertIsDisplayed()
        labelUsername.assertIsDisplayed()
        labelPassword.assertIsDisplayed()

        val buttonSubmit = buttonSubmit
        buttonSubmit.assertIsDisplayed()
        buttonSubmit.assertIsNotEnabled()

        editTextUrl.performTextInput("localhost")
        editTextPassword.performTextInput("password123")

        buttonSubmit.assertIsEnabled()

        buttonSubmit.requestFocus().performClickEnter()

        assertEquals("localhost", submitUrl)
        assertEquals("username456", submitUsername)
        assertEquals("password123", submitPassword)
        assertEquals(SeerrAuthMethod.JELLYFIN, submitAuthMethod)
    }

    @Test
    fun `Test username focused with provided URL`() {
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = null,
                    initialUrl = "localhost",
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod -> },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.JELLYFIN,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        editTextUsername.assertIsFocused()
    }

    @Test
    fun `Test password focused with provided URL and username`() {
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = "username123",
                    initialUrl = "localhost",
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod -> },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.JELLYFIN,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        editTextPassword.assertIsFocused()
    }

    @Test
    fun `Test use different username for quick connect`() {
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = "username123",
                    initialUrl = "localhost",
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod -> },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.QUICK_CONNECT,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        labelUrl.assertIsDisplayed()
        labelUsername.assertIsNotDisplayed()
        labelPassword.assertIsNotDisplayed()

        composeTestRule.onNodeWithText("Use different username").requestFocus().performClickEnter()

        // Now should show username & password fields
        labelUrl.assertIsDisplayed()
        labelUsername.assertIsDisplayed()
        labelPassword.assertIsDisplayed()
        composeTestRule.onNodeWithText("Use different username").assertIsNotDisplayed()
    }

    @Test
    fun `Basic submit with local username`() {
        var submitUrl = ""
        var submitUsername = ""
        var submitPassword = ""
        var submitAuthMethod: SeerrAuthMethod? = null
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = "username456",
                    initialUrl = null,
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod ->
                        submitUrl = url
                        submitUsername = username
                        submitPassword = password
                        submitAuthMethod = authMethod
                    },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.LOCAL,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        editTextUrl.assertIsFocused()

        labelUrl.assertIsDisplayed()
        labelUsername.assertIsDisplayed()
        labelPassword.assertIsDisplayed()

        val buttonSubmit = buttonSubmit
        buttonSubmit.assertIsDisplayed()
        buttonSubmit.assertIsNotEnabled()

        editTextUrl.performTextInput("localhost")
        editTextPassword.performTextInput("password123")

        buttonSubmit.assertIsEnabled()

        buttonSubmit.requestFocus().performClickEnter()

        assertEquals("localhost", submitUrl)
        assertEquals("username456", submitUsername)
        assertEquals("password123", submitPassword)
        assertEquals(SeerrAuthMethod.LOCAL, submitAuthMethod)
    }

    @Test
    fun `Basic submit with api key`() {
        var submitUrl = ""
        var submitUsername = ""
        var submitPassword = ""
        var submitAuthMethod: SeerrAuthMethod? = null
        composeTestRule.setContent {
            WholphinTheme {
                AddSeerServerDialog(
                    currentUsername = "username456",
                    initialUrl = null,
                    status = LoadingState.Success,
                    quickConnectEnable = false,
                    onSubmit = { url, username, password, authMethod ->
                        submitUrl = url
                        submitUsername = username
                        submitPassword = password
                        submitAuthMethod = authMethod
                    },
                    onResetStatus = {},
                    onDismissRequest = {},
                    authMethod = SeerrAuthMethod.API_KEY,
                )
            }
        }
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        editTextUrl.assertIsFocused()

        labelUrl.assertIsDisplayed()
        composeTestRule.onNodeWithText("API Key").assertIsDisplayed()
        labelUsername.assertIsNotDisplayed()
        labelPassword.assertIsNotDisplayed()

        buttonSubmit.assertIsDisplayed()
        buttonSubmit.assertIsNotEnabled()

        editTextUrl.performTextInput("localhost")
        composeTestRule.onNodeWithTag("apikey").performTextInput("apikey1234")

        buttonSubmit.assertIsEnabled()

        buttonSubmit.requestFocus().performClickEnter()

        assertEquals("localhost", submitUrl)
        assertEquals("", submitUsername)
        assertEquals("apikey1234", submitPassword)
        assertEquals(SeerrAuthMethod.API_KEY, submitAuthMethod)
    }

    @Test
    fun `Test SeerrDialog`() {
        val seerrState =
            SeerrState(
                connection = SeerrConnectionStatus.NotConfigured,
                pluginProvided = false,
            )
        val api: ApiClient = mockk()
        val okHttpClient: OkHttpClient = mockk()
        val seerrServerRepository: SeerrServerRepository = mockk()
        val serverRepository: ServerRepository = mockk()
        val serverPluginApi: ServerPluginApi = mockk()
        val context: Context = ApplicationProvider.getApplicationContext()

        coEvery { serverRepository.currentUserFlow } returns flow { user(UUID.randomUUID()) }
        coEvery { serverRepository.serverPluginInstalled } returns MutableStateFlow(false)

        val authenticationApi: AuthenticationApi = mockk()
        every { api.authenticationApi } returns authenticationApi
        coEvery { authenticationApi.getQuickConnectEnabled() } returns successResponse(false)

        coEvery {
            seerrServerRepository.testConnection(any(), any(), any(), any())
        } coAnswers { LoadingState.Success }

        val url = slot<String>()
        val username = slot<String>()
        val password = slot<String>()
        val authMethod = slot<SeerrAuthMethod>()
        coEvery {
            seerrServerRepository.addAndChangeServer(
                url = capture(url),
                authMethod = capture(authMethod),
                username = capture(username),
                password = capture(password),
            )
        } just Runs

        switchSeerrViewModel =
            SwitchSeerrViewModel(
                context = context,
                api = api,
                okHttpClient = okHttpClient,
                seerrServerRepository = seerrServerRepository,
                serverRepository = serverRepository,
                serverPluginApi = serverPluginApi,
            )
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(LoadingState.Success, switchSeerrViewModel.state.value.loading)

        composeTestRule.setContent {
            WholphinTheme {
                SeerrDialog(
                    seerrDialogMode = SeerrDialogMode.Add,
                    seerrConnection = seerrState,
                    onDismissRequest = {},
                    seerrVm = switchSeerrViewModel,
                )
            }
        }

        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        // Pick auth method
        composeTestRule.onNodeWithText(testStringResource(R.string.api_key)).assertIsDisplayed()
        composeTestRule.onNodeWithText(testStringResource(R.string.seerr_jellyfin_user)).assertIsDisplayed()
        composeTestRule.onNodeWithText(testStringResource(R.string.seerr_local_user)).assertIsDisplayed()

        composeTestRule.onNodeWithText(testStringResource(R.string.seerr_jellyfin_user)).requestFocus().performClickEnter()

        // Enter credentials & submit
        labelUrl.assertIsDisplayed()
        labelUsername.assertIsDisplayed()
        labelPassword.assertIsDisplayed()

        buttonSubmit.assertIsDisplayed()
        buttonSubmit.assertIsNotEnabled()

        editTextUrl.performTextInput("localhost")
        editTextUsername.performTextInput("username123")
        editTextPassword.performTextInput("password123")

        buttonSubmit.requestFocus().performClickEnter()
        TestModule.testDispatcher.scheduler.advanceUntilIdle()

        // URL will be changed
        assertEquals("http://localhost/", url.captured)
        assertEquals("username123", username.captured)
        assertEquals("password123", password.captured)
        assertEquals(SeerrAuthMethod.JELLYFIN, authMethod.captured)

        coVerify(exactly = 1) {
            // createUrls for 'localhost' should create 4 options, but break after success for the first
            seerrServerRepository.testConnection(SeerrAuthMethod.JELLYFIN, any(), "username123", "password123")
        }
        coVerify(
            exactly = 1,
        ) { seerrServerRepository.addAndChangeServer(any(), SeerrAuthMethod.JELLYFIN, "username123", "password123") }
        coVerify(exactly = 0) { seerrServerRepository.addAndChangeServer(any(), any()) }
    }
}
