package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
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

    @Test fun missingDeviceKeyStopsAutomaticReconnectAndShowsRegistrationInstructions() {
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = host(server.listener.localPort, server.fingerprint.joinToString("") { "%02X".format(it) })
            val pairing = requireNotNull(host.pairing)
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
                        assertEquals(SignalMessage.Authenticate(device), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Challenge(ByteArray(32)))
                        assertEquals(-1, socket.inputStream.read())
                    }
                }
                ActivityScenario.launch<VideoActivity>(intent(host)).use {
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(25_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    key.delete()
                    disconnect.countDown()
                    val status = hasText(context.getString(R.string.device_signing_key_unavailable))
                    compose.waitUntil(15_000) { compose.onAllNodes(status).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(status).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.retry_connection)).assertDoesNotExist()
                    compose.onNodeWithText(context.getString(R.string.retry_application_selection)).assertDoesNotExist()
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.load().firstOrNull { it.id == host.id }?.let { store.remove(it) }
                key.delete()
            }
        }
    }

    private fun host(port: Int, fingerprint: String) = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", port,
        Pairing(UUID.randomUUID().toString(), fingerprint, "me.mallows.komado.pair.${UUID.randomUUID()}"))

    private fun intent(host: Host) = Intent(context, VideoActivity::class.java)
        .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
}
