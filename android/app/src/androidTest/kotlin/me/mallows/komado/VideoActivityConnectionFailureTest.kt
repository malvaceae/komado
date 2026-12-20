package me.mallows.komado

import android.content.Intent
import android.view.KeyEvent
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.HostSessionEndReason
import me.mallows.komado.protocol.SignalFrame
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class VideoActivityConnectionFailureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = HostStore(context)

    @Test fun removedRegistrationReturnsToMacListEvenAfterRecreation() {
        val host = host(48365, "AB".repeat(32))
        assertTrue(store.add(host))
        assertTrue(store.remove(host))
        ActivityScenario.launch<VideoActivity>(intent(host)).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.registration_unavailable)).assertIsDisplayed()
            scenario.recreate()
            compose.onNodeWithText(context.getString(R.string.registration_unavailable)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.retry_connection)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.return_to_macs)).performClick()
            compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
    }

    @Test fun unexpectedAuthenticationReplyStopsAutomaticRetries() {
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val key = DeviceSigningKey(host.pairing.keyAlias)
            val device = UUID.fromString(host.pairing.deviceID)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val result = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertTrue(disconnect.await(15, TimeUnit.SECONDS))
                    }
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(device, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                        sendSignal(socket, SignalMessage.WindowsWatching)
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host).putExtra(VideoActivity.CHOOSE_APPLICATION, true)).use { scenario ->
                    val picker = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(15_000) { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
                    disconnect.countDown()
                    result.get(15, TimeUnit.SECONDS)
                    val failure = hasText(context.getString(R.string.mac_authentication_failed))
                    compose.waitUntil(5_000) { compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty() }
                    scenario.recreate()
                    compose.onNode(failure).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.retry_connection)).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.reregister_mac)).assertDoesNotExist()
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun olderMacAsksToUpdateTheMac() = showsUpdateInstructions(SignalMessage.ProtocolUnsupported(1), R.string.mac_update_required)

    @Test fun newerMacAsksToUpdateThisDevice() = showsUpdateInstructions(SignalMessage.ProtocolUnsupported(2), R.string.android_update_required)

    @Test fun unknownMessageFromMacAsksToUpdateThisDevice() =
        showsUpdateInstructions(null, R.string.android_update_required)

    private fun showsUpdateInstructions(reply: SignalMessage?, message: Int) {
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val key = DeviceSigningKey(host.pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val result = executor.submit {
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertTrue(receiveSignal(socket) is SignalMessage.Authenticate)
                        if (reply != null) sendSignal(socket, reply)
                        else {
                            socket.outputStream.write(SignalFrame.encode("""["1","future.message"]""".toByteArray()))
                            socket.outputStream.flush()
                        }
                        socket.inputStream.read()
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host).putExtra(VideoActivity.CHOOSE_APPLICATION, true)).use {
                    val failure = hasText(context.getString(message))
                    compose.waitUntil(15_000) { compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(failure).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.return_to_macs)).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.retry_connection)).assertDoesNotExist()
                    result.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun backingOutClosesInitialAuthentication() = cancelAuthentication(reconnecting = false)

    @Test fun backingOutClosesAutomaticReauthentication() = cancelAuthentication(reconnecting = true)

    @Test fun changedCertificateDuringReconnectShowsRegistrationInstructionsDespiteUnreachableFallback() {
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val activePort = server.listener.localPort
            val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val host = host(closedPort, server.fingerprint.joinToString("") { "%02X".format(it) }).copy(
                lastConnectedAt = System.currentTimeMillis(), lastConnectedEndpoint = HostEndpoint("127.0.0.1", activePort))
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val result = executor.submit {
                    server.acceptAuthenticated(UUID.fromString(pairing.deviceID)).use { socket ->
                        server.listener.close()
                        TestTlsServer(port = activePort).use { newServer ->
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            assertTrue(disconnect.await(18, TimeUnit.SECONDS))
                            socket.close()
                            (newServer.listener.accept() as SSLSocket).use { reconnect ->
                                reconnect.soTimeout = 8_000
                                assertTrue(runCatching { reconnect.startHandshake() }.exceptionOrNull() is IOException)
                            }
                        }
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host).putExtra(VideoActivity.CHOOSE_APPLICATION, true)).use {
                    val picker = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(15_000) { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
                    disconnect.countDown()
                    val rejected = hasText(context.getString(R.string.host_certificate_untrusted))
                    val failure = rejected or hasText(context.getString(R.string.reconnect_waiting)) or
                        hasText(context.getString(R.string.local_network_connection_failed))
                    compose.waitUntil(15_000) { compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(rejected).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.reregister_mac)).assertIsDisplayed()
                    result.get(8, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun secondBackClosesTheConnectionWhileWaitingForAnApplicationLaunch() {
        val executor = Executors.newSingleThreadExecutor()
        val launching = CountDownLatch(1)
        val application = ApplicationInfo(71, "Test application")
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(UUID.fromString(pairing.deviceID)).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListLaunchableApplications(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.LaunchableApplications(0, listOf(application)))
                        var command = receiveSignal(socket)
                        if (command == SignalMessage.LaunchableApplicationIcon(application.id)) {
                            sendSignal(socket, SignalMessage.LaunchableApplicationIconResult(application.id, ByteArray(0)))
                            command = receiveSignal(socket)
                        }
                        assertEquals(SignalMessage.LaunchApplication(application.id), command)
                        launching.countDown()
                        assertEquals(-1, socket.inputStream.read())
                    }
                }
                val picker = intent(host).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(picker).use { scenario ->
                    val menu = hasContentDescription(context.getString(R.string.connection_menu)) and hasClickAction()
                    compose.waitUntil(15_000) { compose.onAllNodes(menu).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(menu).performClick()
                    compose.onNodeWithText(context.getString(R.string.launch_application)).performClick()
                    val candidate = hasText(application.name) and hasClickAction()
                    compose.waitUntil(15_000) { compose.onAllNodes(candidate).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(candidate).performClick()
                    assertTrue(launching.await(10, TimeUnit.SECONDS))
                    val instrumentation = InstrumentationRegistry.getInstrumentation()
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    request.get(5, TimeUnit.SECONDS)
                    compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun cancelAuthentication(reconnecting: Boolean) {
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        val authenticating = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val reopened = CountDownLatch(1)
        val picker = hasText(context.getString(R.string.application_search))
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            val device = UUID.fromString(pairing.deviceID)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    fun showPicker(socket: SSLSocket) {
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                    }
                    if (reconnecting) server.acceptAuthenticated(device).use { socket ->
                        showPicker(socket)
                        assertTrue(disconnect.await(20, TimeUnit.SECONDS))
                    }
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(device, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                        authenticating.countDown()
                        socket.soTimeout = 4_000
                        assertEquals(-1, socket.inputStream.read())
                        cancelled.countDown()
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        showPicker(socket)
                        assertTrue(reopened.await(15, TimeUnit.SECONDS))
                    }
                }
                val intent = intent(host).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    if (reconnecting) {
                        compose.waitUntil(15_000) { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
                        disconnect.countDown()
                    }
                    assertTrue(authenticating.await(15, TimeUnit.SECONDS))
                    val back = context.getString(R.string.back)
                    compose.onNode(hasContentDescription(back) or hasText(back)).performClick()
                    compose.waitUntil(8_000) { scenario.state == Lifecycle.State.DESTROYED }
                    assertTrue("Authentication socket was left open", cancelled.await(5, TimeUnit.SECONDS))
                }
                ActivityScenario.launch<VideoActivity>(intent).use {
                    compose.waitUntil(15_000) { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(picker).assertIsDisplayed()
                    reopened.countDown()
                    request.get(10, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                reopened.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun unreachableMacShowsConnectionInstructionsAndRetry() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val host = host(port, "AB".repeat(32))
        assertTrue(store.add(host))
        try {
            ActivityScenario.launch<VideoActivity>(intent(host)).use {
                val needsPermission = context.needsLocalNetworkPermission()
                val message = if (needsPermission) R.string.local_network_connection_failed else R.string.mac_connection_failed
                val status = hasText(context.getString(message))
                compose.waitUntil(15_000) { compose.onAllNodes(status).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(status).assertIsDisplayed()
                compose.onNodeWithText(context.getString(R.string.retry_connection)).assertIsDisplayed()
                compose.onNodeWithText(context.getString(R.string.retry_application_selection)).assertDoesNotExist()
                val settings = compose.onNodeWithText(context.getString(R.string.open_app_settings))
                if (needsPermission) settings.assertIsDisplayed() else settings.assertDoesNotExist()
            }
        } finally {
            store.remove(host)
        }
    }

    @Test fun interruptedTlsHandshakeCanRetryTheSameShare() {
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            server.listener.soTimeout = 25_000
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.listener.accept().close()
                    server.acceptAuthenticated(UUID.fromString(pairing.deviceID)).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket) { channel ->
                            assertEquals(1L, TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS)).captureRevision)
                        }
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host)).use {
                    val message = if (context.needsLocalNetworkPermission()) R.string.local_network_connection_failed
                        else R.string.mac_connection_failed
                    val disconnected = hasText(context.getString(message))
                    val generic = hasText(context.getString(R.string.screen_failed))
                    compose.waitUntil(18_000) { compose.onAllNodes(disconnected or generic).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(disconnected).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.retry_connection)).performClick()
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(25_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(12, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun captureFailureWhileCancellingDoesNotResumeTheCancelledShare() {
        val executor = Executors.newSingleThreadExecutor()
        val requested = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val device = UUID.fromString(pairing.deviceID)
            val key = DeviceSigningKey(pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        requested.countDown()
                        assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.SessionEnded(HostSessionEndReason.CAPTURE_FAILED))
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket) { channel ->
                            assertEquals(1L, TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS)).captureRevision)
                        }
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host)).use { scenario ->
                    assertTrue(requested.await(10, TimeUnit.SECONDS))
                    compose.waitUntil(5_000) {
                        var focused = false
                        scenario.onActivity { focused = it.hasWindowFocus() }
                        focused
                    }
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    val failure = hasText(context.getString(R.string.mac_capture_failed))
                    compose.waitUntil(10_000) {
                        if (request.isDone) request.get()
                        compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithText(context.getString(R.string.resume_sharing)).assertDoesNotExist()
                    compose.onNodeWithText(context.getString(R.string.retry_application_selection)).performClick()
                    val desktop = hasText(context.getString(R.string.open_desktop)) and hasClickAction()
                    compose.waitUntil(15_000) { compose.onAllNodes(desktop).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(desktop).performClick()
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(25_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(12, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun rejectedMediaOfferAllowsResumingTheSelectedScreen() {
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            val device = UUID.fromString(pairing.deviceID)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Offer("v=0\r\n"))
                        assertEquals(-1, socket.inputStream.read())
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host)).use { scenario ->
                    val failure = hasText(context.getString(R.string.screen_failed))
                    compose.waitUntil(15_000) { compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty() }
                    scenario.recreate()
                    compose.onNode(failure).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.resume_sharing)).assertIsDisplayed().performClick()
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(25_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(12, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun missingDeviceKeyStopsAutomaticReconnectAndShowsRegistrationInstructions() {
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            val device = UUID.fromString(pairing.deviceID)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { assertTrue(disconnect.await(35, TimeUnit.SECONDS)) }
                    }
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(device, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                        sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                        assertEquals(-1, socket.inputStream.read())
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host)).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(25_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    key.delete()
                    disconnect.countDown()
                    val status = hasText(context.getString(R.string.device_signing_key_unavailable))
                    compose.waitUntil(15_000) { compose.onAllNodes(status).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(status).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.retry_connection)).assertDoesNotExist()
                    compose.onNodeWithText(context.getString(R.string.retry_application_selection)).assertDoesNotExist()
                    compose.onNodeWithText(context.getString(R.string.reregister_mac)).assertIsDisplayed()
                    request.get(15, TimeUnit.SECONDS)
                    scenario.recreate()
                    compose.onNode(status).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.reregister_mac)).assertIsDisplayed()
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.snapshot().hosts.firstOrNull { it.id == host.id }?.let { store.remove(it) }
                key.delete()
            }
        }
    }

    @Test fun unreachableMacDuringReconnectOffersTheApplicableRecovery() {
        val needsPermission = context.needsLocalNetworkPermission()
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            val device = UUID.fromString(pairing.deviceID)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertTrue(disconnect.await(20, TimeUnit.SECONDS))
                        server.listener.close()
                    }
                }
                val picker = intent(host).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(picker).use {
                    val search = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(15_000) { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }
                    disconnect.countDown()
                    val notice = hasText(context.getString(if (needsPermission) R.string.local_network_connection_failed else R.string.reconnect_waiting))
                    compose.waitUntil(18_000) {
                        runCatching { compose.onAllNodes(notice).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
                    }
                    compose.onNode(notice).assertIsDisplayed()
                    val settings = compose.onNodeWithText(context.getString(R.string.open_app_settings))
                    if (needsPermission) settings.assertIsDisplayed() else settings.assertDoesNotExist()
                    compose.onNodeWithText(context.getString(R.string.retry_connection)).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.screen_reconnecting)).assertDoesNotExist()
                    request.get(10, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.snapshot().hosts.firstOrNull { it.id == host.id }?.let(store::remove)
                key.delete()
            }
        }
    }

    @Test fun retryAfterLosingConnectionInApplicationPickerResumesSharing() {
        val needsPermission = context.needsLocalNetworkPermission()
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = host.pairing
            val key = DeviceSigningKey(pairing.keyAlias)
            val device = UUID.fromString(pairing.deviceID)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                            assertTrue(disconnect.await(20, TimeUnit.SECONDS))
                        }
                    }
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(device, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        if (!needsPermission) {
                            assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.ResumeAllowed)
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                        }
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            assertEquals(1L, TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS)).captureRevision)
                        }
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host)).use {
                    fun waitFor(node: SemanticsMatcher) {
                        compose.waitUntil(20_000) {
                            request.isDone || runCatching { compose.onAllNodes(node).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
                        }
                        if (request.isDone) request.get()
                    }
                    fun click(label: Int) = compose.onNodeWithText(context.getString(label)).performClick()
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    waitFor(keyboard)
                    click(R.string.more)
                    click(R.string.change_target)
                    click(R.string.select_whole_application)
                    waitFor(hasText(context.getString(R.string.application_search)))
                    disconnect.countDown()
                    waitFor(hasText(context.getString(if (needsPermission) R.string.local_network_connection_failed else R.string.reconnect_waiting)))
                    click(R.string.retry_connection)
                    if (!needsPermission) {
                        waitFor(hasText(context.getString(R.string.application_search)))
                        compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
                    }
                    waitFor(keyboard)
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.snapshot().hosts.firstOrNull { it.id == host.id }?.let(store::remove)
                key.delete()
            }
        }
    }

    private fun host(port: Int, fingerprint: String) = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", port,
        Pairing(UUID.randomUUID().toString(), fingerprint, "me.mallows.komado.pair.${UUID.randomUUID()}"))

    private fun intent(host: Host) = Intent(context, VideoActivity::class.java)
        .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
}
