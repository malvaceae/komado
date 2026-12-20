package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MainActivityLaunchTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun reopeningFromTheLauncherReturnsToTheExistingActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launch = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            lateinit var lifecycle: Lifecycle
            scenario.onActivity {
                lifecycle = it.lifecycle
                assertTrue(it.moveTaskToBack(true))
            }
            compose.waitUntil(5_000) { lifecycle.currentStateFlow.value == Lifecycle.State.CREATED }
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            compose.waitUntil(5_000) { lifecycle.currentStateFlow.value == Lifecycle.State.RESUMED }
        }
    }
}
