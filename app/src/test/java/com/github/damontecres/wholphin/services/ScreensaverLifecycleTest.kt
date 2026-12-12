package com.github.damontecres.wholphin.services

import androidx.lifecycle.LifecycleOwner
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.preferences.updateScreensaverPreferences
import com.github.damontecres.wholphin.ui.components.ScreensaverItem
import com.github.damontecres.wholphin.ui.components.ScreensaverViewModel
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreensaverLifecycleTest {
    private val owner = mockk<LifecycleOwner>()
    private val delayMs = 30_000L

    @Before
    fun setUp() {
        WholphinDispatchers.configure(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
    }

    private fun TestScope.startService(dimOnly: Boolean = false): ScreensaverService {
        val prefs =
            AppPreferences.getDefaultInstance().updateScreensaverPreferences {
                enabled = !dimOnly
                dimEnabled = true
                startDelay = delayMs
            }
        val user = UserPreferences(prefs, null)
        val preferences = mockk<UserPreferencesService>()
        every { preferences.flow } returns flowOf(user)
        val service = ScreensaverService(mockk(), backgroundScope, mockk(), preferences, mockk())
        service.onStart(owner)
        service.pulse()
        runCurrent()
        return service
    }

    @Test
    fun `dim-only mode works on cold start and cancels its next timer on stop`() =
        runTest {
            val service = startService(dimOnly = true)
            advanceTimeBy(delayMs + 1)
            assertFalse(service.state.value.show)
            assertTrue(service.state.value.showDim)

            // Dismiss with a key, then put the TV to sleep before the next timeout.
            service.stop()
            service.pulse()
            advanceTimeBy(delayMs / 2)
            service.onStop(owner)
            advanceTimeBy(delayMs)
            assertFalse(service.state.value.showDim)
        }

    @Test
    fun `playback teardown cannot restart the screensaver after stop`() =
        runTest {
            val service = startService()
            service.keepScreenOn(true)
            advanceTimeBy(delayMs + 1)
            assertFalse(service.state.value.show)
            assertFalse(service.state.value.showDim)

            service.onStop(owner)
            service.keepScreenOn(false)
            advanceTimeBy(delayMs + 1)
            assertFalse(service.state.value.show)
            assertFalse(service.state.value.showDim)

            service.onStart(owner)
            service.pulse()
            advanceTimeBy(delayMs)
            assertFalse(service.state.value.show)
            runCurrent()
            assertTrue(service.state.value.show)
            assertTrue(service.state.value.showDim)
        }

    @Test
    fun `hiding the screensaver cancels artwork even while the UI is still collecting`() =
        runTest {
            val state = MutableStateFlow(ScreensaverState(enabled = true, enabledTemp = false, active = true, paused = false))
            val artwork = MutableSharedFlow<ScreensaverItem?>()
            val service = mockk<ScreensaverService>()
            every { service.state } returns state
            every { service.createItemFlow(any()) } returns artwork

            ScreensaverViewModel(service, mockk()).currentItem.launchIn(backgroundScope)
            runCurrent()
            assertEquals(1, artwork.subscriptionCount.value)

            state.value = state.value.copy(active = false)
            runCurrent()
            assertEquals(0, artwork.subscriptionCount.value)
        }
}
