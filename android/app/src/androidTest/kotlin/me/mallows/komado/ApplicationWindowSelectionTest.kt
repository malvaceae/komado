package me.mallows.komado

import android.content.Intent
import android.Manifest
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

@RunWith(AndroidJUnit4::class)
class ApplicationWindowSelectionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun opensAppsFromTheMacAndStartsTheDesktop() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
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
                    sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"), ApplicationInfo(456, "Browser"))))
                    while (true) {
                        when (val request = receiveSignal(socket)) {
                            is SignalMessage.ApplicationIcon -> sendSignal(socket, SignalMessage.ApplicationIconResult(request.id, ByteArray(0)))
                            SignalMessage.StartControl -> break
                            else -> error("Unexpected request: $request")
                        }
                    }
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            val hostName = "Test Mac ${hostId.take(8)}"
            assertTrue(HostStore(context).add(Host(hostId, hostName, "127.0.0.1", server.listener.localPort,
                Pairing(deviceId.toString(), fingerprint, alias))))
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithText(hostName).assertIsDisplayed().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Editor").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("アプリを検索").performTextInput("Editor")
                compose.onNodeWithText("Browser").assertDoesNotExist()
                compose.onNodeWithText("デスクトップ全体を開く").assertIsDisplayed().performClick()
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
    @Test fun opensSingleWindowAndFallsBackToAnApplicationWithoutWindows() {
        checkDirectSelection(listOf(WindowInfo(7, 300, 200, "Editor", "Only", true, 123)), SignalMessage.StartWindow(7))
        checkDirectSelection(emptyList(), SignalMessage.StartApplication(123))
    }

    private fun checkDirectSelection(windows: List<WindowInfo>, expected: SignalMessage) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
        val ready = CountDownLatch(1)
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 15_000
                    socket.startHandshake()
                    assertEquals(SignalMessage.Authenticate(deviceId), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                    receiveSignal(socket) as SignalMessage.Proof
                    sendSignal(socket, SignalMessage.Accepted(deviceId))
                    assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"))))
                    ready.countDown()
                    while (true) {
                        when (val request = receiveSignal(socket)) {
                            is SignalMessage.ApplicationIcon -> sendSignal(socket, SignalMessage.ApplicationIconResult(request.id, ByteArray(0)))
                            is SignalMessage.ListWindows -> { sendSignal(socket, SignalMessage.Windows(0, windows)); break }
                            else -> error("Unexpected request: $request")
                        }
                    }
                    if (windows.size == 1) {
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, windows))
                    }
                    assertEquals(expected, receiveSignal(socket))
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            assertTrue(HostStore(context).add(Host(hostId, "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(deviceId.toString(), fingerprint, alias))))
            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
                .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
            ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                assertTrue(ready.await(10, TimeUnit.SECONDS))
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Editor").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Editor").assertIsDisplayed().performClick()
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

    @Test fun selectingAnApplicationShowsOnlyItsWindows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val server = TestTlsServer()
        val executor = Executors.newSingleThreadExecutor()
        val applicationsReady = CountDownLatch(1)
        val windowsReady = CountDownLatch(1)
        val allowUpdate = CountDownLatch(1)
        val windows = listOf(
            WindowInfo(1, 300, 200, "Editor", "First", true, 123),
            WindowInfo(2, 300, 200, "Editor", "Second", true, 123),
            WindowInfo(3, 300, 200, "Editor", "Other process", true, 456),
        )
        val updatedWindows = windows + WindowInfo(4, 300, 200, "Editor", "Third", true, 123)
        try {
            key.getOrCreatePublicKeyDER()
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 15_000
                    socket.startHandshake()
                    assertEquals(SignalMessage.Authenticate(deviceId), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                    receiveSignal(socket) as SignalMessage.Proof
                    sendSignal(socket, SignalMessage.Accepted(deviceId))
                    assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(123, "Editor"))))
                    applicationsReady.countDown()
                    while (true) {
                        when (val request = receiveSignal(socket)) {
                            is SignalMessage.ApplicationIcon -> sendSignal(socket, SignalMessage.ApplicationIconResult(request.id, ByteArray(0)))
                            is SignalMessage.ListWindows -> { sendSignal(socket, SignalMessage.Windows(0, windows)); break }
                            else -> error("Unexpected request: $request")
                        }
                    }
                    assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatching)
                    windowsReady.countDown()
                    assertTrue(allowUpdate.await(10, TimeUnit.SECONDS))
                    sendSignal(socket, SignalMessage.WindowsChanged)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, updatedWindows))
                    assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                    sendSignal(socket, SignalMessage.WindowsWatchStopped)
                    assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                    sendSignal(socket, SignalMessage.Windows(0, updatedWindows))
                    assertEquals(SignalMessage.StartWindow(2), receiveSignal(socket))
                }
            }
            val fingerprint = server.fingerprint.joinToString("") { "%02X".format(it) }
            val host = Host(hostId, "Test Mac", "127.0.0.1", server.listener.localPort,
                pairing = Pairing(deviceId.toString(), fingerprint, alias))
            assertTrue(HostStore(context).add(host))
            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
                .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
            ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                assertTrue(applicationsReady.await(10, TimeUnit.SECONDS))
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Editor").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Editor").assertIsDisplayed().performClick()
                assertTrue(windowsReady.await(10, TimeUnit.SECONDS))
                compose.onNodeWithText("First").assertIsDisplayed()
                compose.onNodeWithText("Other process").assertDoesNotExist()
                allowUpdate.countDown()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Third").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Third").assertIsDisplayed()
                compose.onNodeWithText("Second").assertIsDisplayed().performClick()
                task.get(15, TimeUnit.SECONDS)
            }
        } finally {
            allowUpdate.countDown()
            server.close()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            HostStore(context).load().firstOrNull { it.id == hostId }?.let { HostStore(context).remove(it) }
            key.delete()
        }
    }

}
