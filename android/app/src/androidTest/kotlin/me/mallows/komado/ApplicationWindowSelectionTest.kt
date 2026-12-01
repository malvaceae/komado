package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

@RunWith(AndroidJUnit4::class)
class ApplicationWindowSelectionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun failedConnectionCanReturnToApplicationSelection() {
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
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 20_000
                        socket.startHandshake()
                        assertEquals(SignalMessage.Authenticate(deviceId), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                        receiveSignal(socket) as SignalMessage.Proof
                        sendSignal(socket, SignalMessage.Accepted(deviceId))
                        if (attempt == 0) {
                            assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.PermissionRequired(HostPermission.SCREEN_RECORDING))
                        } else {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"))))
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(WindowInfo(1, 300, 200, "Editor", "First", true, 123))))
                            assertEquals(SignalMessage.ApplicationIcon(123), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.ApplicationIconResult(123, ByteArray(0)))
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
                .putExtra(VideoActivity.CONTROL_MODE, true)
            ActivityScenario.launch<VideoActivity>(intent).use {
                compose.waitUntil(15_000) { compose.onAllNodesWithText(context.getString(R.string.retry_application_selection)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(context.getString(R.string.mac_screen_recording_required)).assertIsDisplayed()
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
            HostStore(context).load().firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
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
        val watchingAfterUpdate = CountDownLatch(1)
        val watchingAfterSelection = CountDownLatch(1)
        val update = CountDownLatch(1)
        val first = WindowInfo(1, 300, 200, "Editor", "First", true, 123)
        val second = WindowInfo(2, 300, 200, "Editor", "Second", true, 123)
        val third = WindowInfo(3, 300, 200, "Browser", "Third", true, 456)
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 20_000
                    socket.startHandshake()
                    assertEquals(SignalMessage.Authenticate(deviceId), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                    receiveSignal(socket) as SignalMessage.Proof
                    sendSignal(socket, SignalMessage.Accepted(deviceId))
                    assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"), ApplicationInfo(456, "Browser"), ApplicationInfo(789, "Resident"))))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second)))
                    assertEquals(SignalMessage.ApplicationIcon(123), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(123, ByteArray(0)))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second)))
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watching.countDown()
                    assertTrue(update.await(10, TimeUnit.SECONDS))
                    sendSignal(socket, SignalMessage.WindowsChanged)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second, third)))
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ApplicationIcon(456), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(456, ByteArray(0)))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first, second, third)))
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watchingAfterUpdate.countDown()
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    // The second window closes between the tap and the refreshed list.
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first)))
                    assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"))))
                    assertEquals(SignalMessage.ApplicationIcon(123), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(123, ByteArray(0)))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first)))
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watchingAfterSelection.countDown()
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(first)))
                    assertEquals(SignalMessage.StartWindow(1), receiveSignal(socket))
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            assertTrue(HostStore(context).add(Host(hostId, "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(deviceId.toString(), fingerprint, alias))))
            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
                .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
            ActivityScenario.launch<VideoActivity>(intent).use {
                assertTrue(watching.await(10, TimeUnit.SECONDS))
                compose.onNodeWithText("First").assertIsDisplayed()
                compose.onNodeWithText("Second").assertIsDisplayed()
                val firstBounds = compose.onNodeWithText("First").getUnclippedBoundsInRoot()
                val secondBounds = compose.onNodeWithText("Second").getUnclippedBoundsInRoot()
                assertTrue(secondBounds.left > firstBounds.left && secondBounds.top == firstBounds.top)
                compose.onNodeWithText(context.getString(R.string.open_desktop)).assertIsDisplayed()
                val search = compose.onNodeWithText(context.getString(R.string.application_search)).getUnclippedBoundsInRoot()
                val heading = compose.onNodeWithText(context.getString(R.string.applications)).getUnclippedBoundsInRoot()
                assertTrue(heading.top >= search.bottom || heading.right <= search.left)
                compose.onNodeWithText("Resident").assertDoesNotExist()
                compose.onNodeWithText(context.getString(R.string.application_search)).performTextInput("Second")
                compose.onNodeWithText("First").assertDoesNotExist()
                assertEquals(2, compose.onAllNodesWithText("Second").fetchSemanticsNodes().size)
                compose.onNodeWithText(context.getString(R.string.application_search)).performTextClearance()
                update.countDown()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Third").fetchSemanticsNodes().isNotEmpty() }
                assertTrue(watchingAfterUpdate.await(10, TimeUnit.SECONDS))
                val thirdBounds = compose.onNodeWithText("Third").getUnclippedBoundsInRoot()
                val secondAfterUpdate = compose.onNodeWithText("Second").getUnclippedBoundsInRoot()
                assertTrue(thirdBounds.left > secondAfterUpdate.left && thirdBounds.top == secondAfterUpdate.top)
                compose.onNodeWithText("Second").performClick()
                assertTrue(watchingAfterSelection.await(10, TimeUnit.SECONDS))
                compose.onNodeWithText("Second").assertDoesNotExist()
                compose.onNodeWithText("First").performClick()
                task.get(15, TimeUnit.SECONDS)
            }
        } finally {
            update.countDown()
            server.close()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            HostStore(context).load().firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
            key.delete()
        }
    }

    @Test fun windowActionRefreshesTheDirectList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val restarted = CountDownLatch(1)
        val window = WindowInfo(1, 300, 200, "Editor", "First", true, 123)
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 20_000
                    socket.startHandshake()
                    assertEquals(SignalMessage.Authenticate(deviceId), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                    receiveSignal(socket) as SignalMessage.Proof
                    sendSignal(socket, SignalMessage.Accepted(deviceId))
                    assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"))))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                    assertEquals(SignalMessage.ApplicationIcon(123), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.ApplicationIconResult(123, ByteArray(0)))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    watching.countDown()
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                    assertEquals(SignalMessage.WindowActionRequest(1, WindowAction.MINIMIZE), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowActionResult(1, true))
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(window.copy(onScreen = false))))
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    restarted.countDown()
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, listOf(window.copy(onScreen = false))))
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
                compose.onAllNodesWithContentDescription(context.getString(R.string.window_action_title))[0].performClick()
                compose.onNodeWithText(context.getString(R.string.window_minimize)).performClick()
                assertTrue(restarted.await(10, TimeUnit.SECONDS))
                compose.onNodeWithText(context.getString(R.string.window_offscreen)).assertIsDisplayed()
                compose.onNodeWithText("First").performClick()
                task.get(15, TimeUnit.SECONDS)
            }
        } finally {
            server.close()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            HostStore(context).load().firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
            key.delete()
        }
    }
}
