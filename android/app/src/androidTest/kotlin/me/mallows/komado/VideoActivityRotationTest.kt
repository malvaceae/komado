package me.mallows.komado

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Rule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class VideoActivityRotationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun landscapeKeyboardLeavesRoomForVideo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.CONTROL_MODE, true)
        ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
            compose.withRestoredOrientation(scenario) {
                fun field(name: String) = VideoActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
                val viewport = field("viewport")
                scenario.onActivity { activity ->
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    field("keyboard").set(activity, RemoteKeyboardView(activity, { _, _ -> true }, { true }))
                    (field("remote").get(activity) as RemoteScreenState).apply { available = true; videoReady = true }
                    VideoActivity::class.java.getDeclaredMethod("renderRemoteScreen").apply { isAccessible = true }.invoke(activity)
                }
                var initialHeight = 0
                compose.waitUntil(10_000) {
                    scenario.onActivity {
                        val video = viewport.get(it) as VideoViewportState
                        if (it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && video.width > video.height)
                            initialHeight = video.height
                    }
                    initialHeight > 0
                }
                compose.onNodeWithText(context.getString(R.string.keyboard)).performClick()
                compose.waitUntil(10_000) {
                    var resized = false
                    scenario.onActivity {
                        val ime = ViewCompat.getRootWindowInsets(it.window.decorView)?.getInsets(WindowInsetsCompat.Type.ime())
                        val height = (viewport.get(it) as VideoViewportState).height
                        resized = ime != null && ime.bottom > 0 && height in 1 until initialHeight
                    }
                    resized
                }
                compose.onNodeWithText("Esc").assertIsDisplayed()
            }
        }
    }

    @Test fun controlScreenKeepsVideoAreaInLandscape() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.CONTROL_MODE, true)
        val viewportField = VideoActivity::class.java.getDeclaredField("viewport").apply { isAccessible = true }
        ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
            compose.withRestoredOrientation(scenario) {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var height = 0
                var minimumHeight = 0
                while ((minimumHeight == 0 || height < minimumHeight) && System.nanoTime() < deadline) {
                    scenario.onActivity { activity ->
                        val video = viewportField.get(activity) as? VideoViewportState
                        if (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                            video != null && video.height > 0) {
                            height = video.height
                            minimumHeight = (activity.resources.displayMetrics.heightPixels * 0.65).toInt()
                        }
                    }
                    if (minimumHeight == 0 || height < minimumHeight) Thread.sleep(50)
                }
                assertTrue("Landscape video area must remain usable, height=$height", height >= minimumHeight && height > 0)
                compose.onNodeWithText("キーボード").assertIsDisplayed()
                compose.onNodeWithText("その他").assertIsDisplayed().performClick()
                compose.onNodeWithText("表示対象を変更").assertIsDisplayed()
            }
        }
    }

    @Test fun rotationKeepsActivityAndDoesNotStopIt() {
        var original: Activity? = null
        val stops = AtomicInteger()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStopped(activity: Activity) { if (activity === original) stops.incrementAndGet() }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        ActivityScenario.launch(VideoActivity::class.java).use { scenario ->
            try {
                compose.withRestoredOrientation(scenario) {
                    scenario.onActivity { activity ->
                        original = activity
                        activity.application.registerActivityLifecycleCallbacks(callbacks)
                        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    var landscape = false
                    while (!landscape && System.nanoTime() < deadline) {
                        scenario.onActivity { activity ->
                            assertSame(original, activity)
                            landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        }
                        if (!landscape) Thread.sleep(50)
                    }
                    assertTrue("Landscape configuration was not applied", landscape)
                    assertEquals(0, stops.get())
                }
            } finally {
                scenario.onActivity { activity ->
                    activity.application.unregisterActivityLifecycleCallbacks(callbacks)
                }
            }
        }
    }
}
