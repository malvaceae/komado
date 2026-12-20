package me.mallows.komado

import android.app.Activity
import android.app.UiAutomation
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.view.Display
import android.view.Surface
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry

private val display: Display
    get() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return requireNotNull(context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
    }

internal fun ComposeTestRule.withRestoredOrientation(test: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val initial = display.rotation
    val resolver = instrumentation.targetContext.contentResolver
    val autoRotate = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1) != 0
    val restore = AutoCloseable {
        val automation = instrumentation.uiAutomation
        try {
            check(automation.setRotation(initial))
            waitUntil(10_000) { display.rotation == initial }
        } finally {
            if (autoRotate) check(automation.setRotation(UiAutomation.ROTATION_UNFREEZE))
        }
    }
    restore.use { test() }
}

internal fun <T : Activity> ComposeTestRule.rotateTo(scenario: ActivityScenario<T>, orientation: Int) {
    fun applied(): Boolean {
        var matches = false
        scenario.onActivity { matches = it.resources.configuration.orientation == orientation }
        return matches
    }
    if (applied()) return
    // 大画面ではActivityの向き指定が無視されるため、端末自体を回転する。
    val rotation = when (display.rotation) {
        Surface.ROTATION_0, Surface.ROTATION_180 -> UiAutomation.ROTATION_FREEZE_90
        else -> UiAutomation.ROTATION_FREEZE_0
    }
    check(InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(rotation))
    waitUntil(10_000) { applied() }
}
