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
class TestActivity : ComponentActivity()

class NoHiltTestActivity : ComponentActivity()

// From https://github.com/robolectric/robolectric/pull/4736#issuecomment-1831034882
fun <T : ComponentActivity> addActivityToRobolectricRule(klass: KClass<T>) =
    object : TestWatcher() {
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
