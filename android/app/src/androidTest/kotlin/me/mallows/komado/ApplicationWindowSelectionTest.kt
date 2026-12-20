package me.mallows.komado

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

@RunWith(AndroidJUnit4::class)
class ApplicationWindowSelectionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun missingPermissionCanReturnToApplicationSelection() =
        checkRetryAfter(SignalMessage.PermissionRequired(HostPermission.SCREEN_RECORDING), R.string.mac_screen_recording_required)

    @Test fun inactiveMacCanReturnToApplicationSelection() =
        checkRetryAfter(SignalMessage.SessionInactive, R.string.mac_session_inactive)

    @Test fun unavailableCatalogAllowsReloadAndDesktopOnTheSameConnection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val store = HostStore(context)
        val window = WindowInfo(1, 320, 240, "Editor", "Document", true, 123)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.CatalogUnavailable)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.CatalogUnavailable)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    val notice = context.getString(R.string.capture_catalog_unavailable)
                    val document = compose.onNodeWithText(window.title)
                    fun waitFor(text: String) {
                        compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
                    }
                    waitFor(notice)
                    compose.onNodeWithText(context.getString(R.string.retry_capture_catalog)).performClick()
                    waitFor(window.title)
                    document.performClick()
                    waitFor(notice)
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun checkRetryAfter(reason: SignalMessage, message: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                repeat(2) { attempt ->
                    server.acceptAuthenticated(deviceId).use { socket ->
                        if (attempt == 0) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, reason)
                        } else {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(WindowInfo(1, 300, 200, "Editor", "First", true, 123))))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            watching.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        }
                    }
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            assertTrue(HostStore(context).add(Host(hostId, "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(deviceId.toString(), fingerprint, alias))))
            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
                .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                .putExtra(VideoActivity.CONTROL_MODE, true)
            ActivityScenario.launch<VideoActivity>(intent).use {
                compose.waitUntil(15_000) { compose.onAllNodesWithText(context.getString(R.string.retry_application_selection)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(context.getString(message)).assertIsDisplayed()
                compose.onNodeWithText(context.getString(R.string.retry_application_selection)).performClick()
                assertTrue(watching.await(15, TimeUnit.SECONDS))
                compose.onNodeWithText("First").assertIsDisplayed()
                release.countDown()
                task.get(15, TimeUnit.SECONDS)
            }
        } finally {
            release.countDown()
            server.close()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            HostStore(context).snapshot().hosts.firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
            key.delete()
        }
    }

    @Test fun showsWindowsDirectlyAndUpdatesWhileWatching() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val icon = ByteArrayOutputStream().use { stream ->
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.MAGENTA)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            stream.toByteArray()
        }
        val watchingAfterSelection = CountDownLatch(1)
        val update = CountDownLatch(1)
        val openingShown = CountDownLatch(1)
        val selectionChecked = CountDownLatch(1)
        val first = WindowInfo(1, 300, 200, "Editor", "First", true, 123)
        val second = WindowInfo(2, 300, 200, "Editor", "Second", true, 123)
        val third = WindowInfo(3, 300, 200, "Browser", "Third", true, 456)
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 20_000
                    socket.startHandshake()
                    assertEquals(deviceId, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                    sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                    receiveSignal(socket) as SignalMessage.Proof
                    sendSignal(socket, SignalMessage.Accepted(deviceId))

                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second)))

                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watching.countDown()
                    assertTrue(update.await(10, TimeUnit.SECONDS))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(123, byteArrayOf(1)))
                    sendSignal(socket, SignalMessage.WindowsChanged)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second, third)))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(456, icon))
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second)))
                    assertEquals(SignalMessage.StartWindowControl(second.id), receiveSignal(socket))
                    assertTrue(openingShown.await(10, TimeUnit.SECONDS))
                    sendSignal(socket, SignalMessage.TargetUnavailable)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first)))

                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watchingAfterSelection.countDown()
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(123, icon))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first)))
                    assertEquals(SignalMessage.StartWindowControl(1), receiveSignal(socket))
                    assertTrue(selectionChecked.await(10, TimeUnit.SECONDS))
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            assertTrue(HostStore(context).add(Host(hostId, "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(deviceId.toString(), fingerprint, alias))))
            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
                .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
            ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                fun keyboardVisible(): Boolean {
                    var visible = false
                    scenario.onActivity { activity ->
                        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        visible = (insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0) > 0
                    }
                    return visible
                }
                assertTrue(watching.await(10, TimeUnit.SECONDS))
                compose.onNodeWithText("First").assertIsDisplayed()
                compose.onNodeWithText("Second").assertIsDisplayed()
                val firstBounds = compose.onNodeWithText("First").getUnclippedBoundsInRoot()
                val secondBounds = compose.onNodeWithText("Second").getUnclippedBoundsInRoot()
                assertTrue(secondBounds.top >= firstBounds.bottom)
                val desktop = compose.onNodeWithText(context.getString(R.string.open_desktop)).assertIsDisplayed()
                val search = compose.onNodeWithText(context.getString(R.string.window_search)).getUnclippedBoundsInRoot()
                val heading = compose.onNodeWithText(context.getString(R.string.windows)).getUnclippedBoundsInRoot()
                assertTrue(heading.top >= search.bottom || heading.right <= search.left)
                compose.onNodeWithText("Resident").assertDoesNotExist()
                val searchField = compose.onNodeWithText(context.getString(R.string.window_search))
                searchField.performClick()
                compose.waitUntil(5_000) { keyboardVisible() }
                searchField.performTextInput("Second")
                compose.onNode(hasText("Second") and !hasSetTextAction(), useUnmergedTree = true).assertIsDisplayed()
                if (Build.VERSION.SDK_INT >= 35) {
                    compose.waitUntil(5_000) {
                        val bottom = desktop.fetchSemanticsNode().boundsInWindow.bottom
                        var aboveKeyboard = false
                        scenario.onActivity { activity ->
                            val root = activity.window.decorView
                            val keyboard = ViewCompat.getRootWindowInsets(root)?.getInsets(WindowInsetsCompat.Type.ime())
                            aboveKeyboard = keyboard != null && keyboard.bottom > 0 && bottom <= root.height - keyboard.bottom
                        }
                        aboveKeyboard
                    }
                }
                searchField.performImeAction()
                compose.waitUntil(5_000) { !keyboardVisible() }
                compose.onNodeWithText("First").assertDoesNotExist()
                assertEquals(2, compose.onAllNodesWithText("Second").fetchSemanticsNodes().size)
                searchField.performTextClearance()
                update.countDown()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Third").fetchSemanticsNodes().isNotEmpty() }
                compose.waitUntil(10_000) {
                    val tile = compose.onNodeWithText("Third").captureToImage().asAndroidBitmap()
                    val pixels = IntArray(tile.width * tile.height)
                    tile.getPixels(pixels, 0, tile.width, 0, 0, tile.width, tile.height)
                    pixels.any { it == Color.MAGENTA }
                }
                val thirdBounds = compose.onNodeWithText("Third").getUnclippedBoundsInRoot()
                val secondAfterUpdate = compose.onNodeWithText("Second").getUnclippedBoundsInRoot()
                assertTrue(thirdBounds.top >= secondAfterUpdate.bottom && thirdBounds.left == secondAfterUpdate.left)
                searchField.performTextInput("Second")
                searchField.performImeAction()
                compose.waitUntil(5_000) { !keyboardVisible() }
                compose.onNode(hasText("Second") and !hasSetTextAction()).performClick()
                val opening = context.getString(R.string.screen_waiting)
                compose.waitUntil(5_000) { compose.onAllNodesWithText(opening).fetchSemanticsNodes().isNotEmpty() }
                openingShown.countDown()
                assertTrue(watchingAfterSelection.await(10, TimeUnit.SECONDS))
                compose.onNode(hasText("Second") and !hasSetTextAction()).assertDoesNotExist()
                compose.onNode(hasText("Second") and hasSetTextAction()).assertIsDisplayed()
                compose.onNodeWithText("First").assertDoesNotExist()
                val restoredSearch = compose.onNodeWithText(context.getString(R.string.window_search))
                restoredSearch.performClick()
                compose.waitUntil(5_000) { keyboardVisible() }
                restoredSearch.performTextReplacement("First")
                compose.onNode(hasText("First") and !hasSetTextAction()).performClick()
                compose.waitUntil(5_000) { !keyboardVisible() }
                selectionChecked.countDown()
                task.get(15, TimeUnit.SECONDS)
            }
        } finally {
            update.countDown()
            openingShown.countDown()
            selectionChecked.countDown()
            server.close()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            HostStore(context).snapshot().hosts.firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
            key.delete()
        }
    }

    @Test fun launchingAnAppShowsItsWindowAndSkipsQueuedIconRequests() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val iconRequested = CountDownLatch(1)
        val releaseIcon = CountDownLatch(1)
        val windowShown = CountDownLatch(1)
        val applications = (1L..4L).map { ApplicationInfo(it, "Test App $it") }
        val selected = applications.first()
        val window = WindowInfo(1, 320, 240, selected.name, "New document", true, 123)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        watching.countDown()
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListLaunchableApplications(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.LaunchableApplications(0, applications))
                        val icon = receiveSignal(socket) as SignalMessage.LaunchableApplicationIcon
                        iconRequested.countDown()
                        assertTrue(releaseIcon.await(10, TimeUnit.SECONDS))
                        sendSignal(socket, SignalMessage.LaunchableApplicationIconResult(icon.id, ByteArray(0)))
                        assertEquals(SignalMessage.LaunchApplication(selected.id), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.LaunchApplicationResult(selected.id, true))
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertTrue(windowShown.await(10, TimeUnit.SECONDS))
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    val menu = context.getString(R.string.connection_menu)
                    compose.waitUntil(15_000) {
                        task.isDone || watching.count == 0L && compose.onAllNodesWithContentDescription(menu).fetchSemanticsNodes().isNotEmpty()
                    }
                    if (task.isDone) task.get()
                    compose.onNode(hasSetTextAction()).performTextReplacement("Previous search")
                    compose.onNodeWithContentDescription(menu).performClick()
                    compose.onNodeWithText(context.getString(R.string.launch_application)).performClick()
                    compose.waitUntil(15_000) { task.isDone || iconRequested.count == 0L }
                    if (task.isDone) task.get()
                    compose.onNodeWithText(applications[1].name).assertIsDisplayed()
                    compose.onNodeWithText(selected.name).performClick()
                    releaseIcon.countDown()
                    compose.waitUntil(10_000) { compose.onAllNodesWithText(window.title).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(window.title).assertIsDisplayed()
                    windowShown.countDown()
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                releaseIcon.countDown()
                windowShown.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun windowActionSurvivesTitleChangeAndRefreshesTheList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val rename = CountDownLatch(1)
        val restarted = CountDownLatch(1)
        val window = WindowInfo(1, 300, 200, "Editor", "First", true, 123)
        val other = window.copy(id = 2)
        val renamed = window.copy(title = "Updated")
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 20_000
                    socket.startHandshake()
                    assertEquals(deviceId, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                    sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                    receiveSignal(socket) as SignalMessage.Proof
                    sendSignal(socket, SignalMessage.Accepted(deviceId))

                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(other, window)))

                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watching.countDown()
                    assertTrue(rename.await(10, TimeUnit.SECONDS))
                    sendSignal(socket, SignalMessage.WindowsChanged)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(renamed, other)))
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.WindowActionRequest(1, WindowAction.MINIMIZE), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowActionResult(1, true))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(renamed.copy(onScreen = false))))
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    restarted.countDown()
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(renamed.copy(onScreen = false))))
                    assertEquals(SignalMessage.StartWindowControl(1), receiveSignal(socket))
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            assertTrue(HostStore(context).add(Host(hostId, "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(deviceId.toString(), fingerprint, alias))))
            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
                .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
            ActivityScenario.launch<VideoActivity>(intent).use {
                assertTrue(watching.await(10, TimeUnit.SECONDS))
                fun actionLabel(number: Int): String {
                    val detail = context.getString(R.string.window_detail, number, window.width, window.height)
                    val title = context.getString(R.string.window_with_detail, window.title, detail)
                    return context.getString(R.string.window_action_title, window.application, title)
                }
                compose.onNodeWithContentDescription(actionLabel(2)).assertIsDisplayed()
                compose.onNodeWithContentDescription(actionLabel(1)).performClick()
                val minimize = compose.onNodeWithText(context.getString(R.string.window_minimize))
                minimize.assertIsDisplayed()
                rename.countDown()
                compose.waitUntil(10_000) { compose.onAllNodesWithText(renamed.title).fetchSemanticsNodes().isNotEmpty() }
                minimize.assertIsDisplayed().performClick()
                assertTrue(restarted.await(10, TimeUnit.SECONDS))
                compose.onNodeWithContentDescription(context.getString(R.string.window_action_title, window.application, renamed.title))
                    .performClick()
                compose.onNodeWithText(context.getString(R.string.window_restore)).assertIsDisplayed()
                compose.onAllNodesWithText(context.getString(R.string.window_minimize)).assertCountEquals(0)
                compose.onNodeWithText(context.getString(R.string.window_close)).performClick()
                val closeTitle = context.getString(R.string.window_close_title, renamed.title)
                compose.onNodeWithText(closeTitle).assertIsDisplayed()
                compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
                compose.onAllNodesWithText(closeTitle).assertCountEquals(0)
                compose.onNodeWithText(renamed.title).assertIsDisplayed().performClick()
                task.get(15, TimeUnit.SECONDS)
            }
        } finally {
            server.close()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            HostStore(context).snapshot().hosts.firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
            key.delete()
        }
    }
}
