package me.mallows.komado

import android.Manifest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class RegisteredHostConnectorTest {
    @Test fun reconnectsToDiscoveredAddressWhenRegisteredEndpointIsUnavailable() {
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
            key.getOrCreatePublicKeyDER()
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
                    val peer = executor.submit { server.acceptAuthenticated(device).use { assertEquals(-1, it.inputStream.read()) } }
                    RegisteredHostConnector(context).connect(host, pairing).use { assertEquals(device, it.deviceID) }
                    peer.get(12, TimeUnit.SECONDS)

                    val recovery = executor.submit {
                        (server.listener.accept() as SSLSocket).use { savedEndpoint ->
                            savedEndpoint.soTimeout = 10_000
                            assertEquals(SignalMessage.Authenticate(device), receiveSignal(savedEndpoint))
                        }
                        server.acceptAuthenticated(device).use { discoveredEndpoint ->
                            assertFalse(discoveredEndpoint.localAddress.isLoopbackAddress)
                            assertEquals(-1, discoveredEndpoint.inputStream.read())
                        }
                    }
                    val closingHost = host.copy(port = server.listener.localPort)
                    RegisteredHostConnector(context).connect(closingHost, pairing).use { assertEquals(device, it.deviceID) }
                    recovery.get(12, TimeUnit.SECONDS)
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
