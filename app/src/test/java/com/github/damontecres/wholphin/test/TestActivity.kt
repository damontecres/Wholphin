package com.github.damontecres.wholphin.test

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.AndroidEntryPoint
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.robolectric.Shadows.shadowOf
import kotlin.reflect.KClass

@AndroidEntryPoint
class HiltTestActivity : ComponentActivity()

class NoHiltTestActivity : ComponentActivity()

inline fun <reified T : ComponentActivity> addActivityToRobolectricRule(): TestWatcher = RoboElectricTestWatcher(T::class)

// From https://github.com/robolectric/robolectric/pull/4736#issuecomment-1831034882
class RoboElectricTestWatcher<T : ComponentActivity>(
    private val klass: KClass<T>,
) : TestWatcher() {
    override fun starting(description: Description?) {
        super.starting(description)
        val appContext: Application = ApplicationProvider.getApplicationContext()
        val activityInfo =
            ActivityInfo().apply {
                name = klass.java.name
                packageName = appContext.packageName
            }
        shadowOf(appContext.packageManager).addOrUpdateActivity(activityInfo)
    }
}
