package me.mallows.komado

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.core.app.ActivityScenario

internal fun <T : Activity> ComposeTestRule.withRestoredOrientation(scenario: ActivityScenario<T>, test: () -> Unit) {
    var request = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    var orientation = Configuration.ORIENTATION_UNDEFINED
    scenario.onActivity {
        request = it.requestedOrientation
        orientation = it.resources.configuration.orientation
    }
    val resetOrientation = AutoCloseable {
        scenario.onActivity { it.requestedOrientation = request }
        waitUntil(10_000) {
            var restored = false
            scenario.onActivity { restored = it.resources.configuration.orientation == orientation }
            restored
        }
    }
    resetOrientation.use { test() }
}
