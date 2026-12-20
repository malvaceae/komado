package me.mallows.komado

import android.Manifest
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class HostConnectorTest {
    @Test fun pairsAndReconnectsToDiscoveredAddressWhenKnownEndpointIsUnavailable() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        val manager = context.getSystemService(NsdManager::class.java)
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val device = UUID.randomUUID()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val publicKey = key.getOrCreatePublicKeyDER()
            TestTlsServer(InetAddress.getByName("::")).use { server ->
                val closedPort = ServerSocket(0).use { it.localPort }
                val hex = server.fingerprint.joinToString("") { "%02X".format(it) }
                val pairing = Pairing(device.toString(), hex, alias)
                val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", closedPort, pairing)
                val name = "Komado-" + hex.take(40).lowercase()
                val registered = CompletableFuture<NsdServiceInfo>()
                val registration = object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(info: NsdServiceInfo) { registered.complete(info) }
                    override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                        registered.completeExceptionally(IllegalStateException("DNS-SD registration failed: $code"))
                    }
                    override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
                    override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                }
                manager.registerService(NsdServiceInfo().apply {
                    serviceName = name
                    serviceType = "_komado._tcp"
                    port = server.listener.localPort
                }, NsdManager.PROTOCOL_DNS_SD, registration)
                try {
                    assertEquals(name, registered.get(12, TimeUnit.SECONDS).serviceName)
                    val token = ByteArray(32) { 0xAB.toByte() }
                    val invitation = PairingInvitation(host.name, host.address, host.port, hex, "AB".repeat(32))
                    val pairingPeer = executor.submit {
                        (server.listener.accept() as SSLSocket).use { socket ->
                            socket.soTimeout = 10_000
                            val request = receiveSignal(socket) as SignalMessage.Pair
                            assertArrayEquals(token, request.invitation)
                            assertArrayEquals(publicKey, request.publicKeyDER)
                            sendSignal(socket, SignalMessage.PairingChallenge(device, ByteArray(32)))
                            assertTrue(receiveSignal(socket) is SignalMessage.Proof)
                            sendSignal(socket, SignalMessage.Accepted(device))
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                    HostConnector(context).use { connector ->
                        val connection = connector.pair(invitation, "Android", token, key) { id, endpoint ->
                            assertEquals(device, id)
                            assertEquals(server.listener.localPort, endpoint.port)
                        }
                        connection.session.use {
                            assertEquals(device, it.deviceID)
                            assertEquals(server.listener.localPort, connection.endpoint.port)
                        }
                    }
                    pairingPeer.get(12, TimeUnit.SECONDS)

                    val peer = executor.submit { server.acceptAuthenticated(device).use { assertEquals(-1, it.inputStream.read()) } }
                    HostConnector(context).use { connector ->
                        connector.connect(host).session.use { assertEquals(device, it.deviceID) }
                    }
                    peer.get(12, TimeUnit.SECONDS)

                    fun closeBeforeAuthentication(loopback: Boolean) {
                        (server.listener.accept() as SSLSocket).use { savedEndpoint ->
                            savedEndpoint.soTimeout = 10_000
                            assertEquals(loopback, savedEndpoint.localAddress.isLoopbackAddress)
                            assertEquals(device, (receiveSignal(savedEndpoint) as SignalMessage.Authenticate).deviceID)
                        }
                    }
                    fun acceptPicker(loopback: Boolean, opened: CompletableFuture<Unit>) {
                        server.acceptAuthenticated(device).use { socket ->
                            assertEquals("The app list must use the expected address", loopback, socket.localAddress.isLoopbackAddress)
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            opened.complete(Unit)
                            while (socket.inputStream.read() != -1) { }
                        }
                    }
                    val closingHost = host.copy(port = server.listener.localPort)
                    val store = HostStore(context)
                    assertTrue(store.add(closingHost))
                    try {
                        fun openPicker(serve: (CompletableFuture<Unit>) -> Unit) {
                            val opened = CompletableFuture<Unit>()
                            val response = executor.submit {
                                try { serve(opened) } catch (error: Throwable) {
                                    opened.completeExceptionally(error)
                                    throw error
                                }
                            }
                            val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, closingHost.id)
                                .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                            ActivityScenario.launch<VideoActivity>(intent).use { opened.get(15, TimeUnit.SECONDS) }
                            response.get(10, TimeUnit.SECONDS)
                        }
                        openPicker { opened ->
                            closeBeforeAuthentication(loopback = true)
                            acceptPicker(loopback = false, opened)
                        }
                        openPicker { opened -> acceptPicker(loopback = false, opened) }
                        openPicker { opened ->
                            closeBeforeAuthentication(loopback = false)
                            acceptPicker(loopback = true, opened)
                        }
                    } finally {
                        store.snapshot().hosts.singleOrNull { it.id == closingHost.id }?.let(store::remove)
                    }
                } finally {
                    manager.unregisterService(registration)
                }
            }
        } finally {
            executor.shutdownNow()
            key.delete()
        }
    }
}
