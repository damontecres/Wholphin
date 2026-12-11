package com.github.damontecres.wholphin.services

import androidx.lifecycle.LifecycleOwner
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.preferences.updateScreensaverPreferences
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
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
    fun `dimming alone starts when preferences arrive after resume`() =
        runTest {
            val service = startService(dimOnly = true)
            advanceTimeBy(delayMs + 1)
            assertFalse(service.state.value.show)
            assertTrue(service.state.value.showDim)
        }

    @Test
    fun `playback teardown cannot restart the screensaver after stop`() =
        runTest {
            val service = startService()
            service.keepScreenOn(true)
            runCurrent()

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
    fun `stop cancels a pending timer and ignores queued callbacks`() =
        runTest {
            val service = startService()
            service.pulse()
            runCurrent()
            service.keepScreenOn(false)
            service.onStop(owner)
            advanceTimeBy(delayMs + 1)
            assertFalse(service.state.value.show)
            assertFalse(service.state.value.showDim)
        }
}
