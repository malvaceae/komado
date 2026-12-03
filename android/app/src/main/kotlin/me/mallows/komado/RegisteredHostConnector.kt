package me.mallows.komado

import android.annotation.TargetApi
import android.content.Context
import android.net.Network
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.PatternMatcher
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.security.DeviceSigningKey
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

internal class RegisteredHostConnector(context: Context) : Closeable {
    data class Connection(val session: AuthenticatedHostConnection, val endpoint: HostEndpoint)

    private data class Endpoint(val host: HostEndpoint, val network: Network? = null)

    private val nsd = context.getSystemService(NsdManager::class.java)
    private var preferred: Endpoint? = null
    private val lock = Any()
    private var closed = false
    private var pending: Closeable? = null

    fun connect(host: Host, pairing: Pairing): Connection {
        val fingerprint = pairing.fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val deviceID = UUID.fromString(pairing.deviceID)
        val key = DeviceSigningKey(pairing.keyAlias)
        fun connect(endpoint: Endpoint): Connection {
            if (synchronized(lock) { closed }) throw CancellationException()
            val session = try {
                AuthenticatedHostConnection.reconnect(endpoint.host.address, endpoint.host.port, fingerprint, deviceID, key) {
                    val transport = endpoint.network?.socketFactory?.createSocket() ?: Socket()
                    registerPending(transport)
                    transport
                }
            } finally {
                synchronized(lock) { pending = null }
            }
            if (synchronized(lock) { closed }) {
                runCatching { session.close() }
                throw CancellationException()
            }
            preferred = endpoint
            return Connection(session, endpoint.host)
        }

        val initial = listOfNotNull(preferred, host.lastConnectedEndpoint?.let { Endpoint(it) }, Endpoint(host.endpoint)).distinct()
        var failure: IOException? = null
        for (endpoint in initial) {
            try {
                return connect(endpoint)
            } catch (error: IOException) {
                if (!error.canTryAnotherAddress()) throw error
                failure = error
            }
        }
        val name = "Komado-" + pairing.fingerprint.take(40).lowercase(Locale.ROOT)
        for (endpoint in discover(name).filterNot(initial::contains)) {
            try {
                return connect(endpoint)
            } catch (error: IOException) {
                if (!error.canTryAnotherAddress()) throw error
            }
        }
        throw checkNotNull(failure)
    }

    override fun close() {
        val resource = synchronized(lock) {
            closed = true
            pending.also { pending = null }
        }
        runCatching { resource?.close() }
    }

    private fun registerPending(resource: Closeable) {
        synchronized(lock) {
            if (!closed) {
                pending = resource
                return
            }
        }
        runCatching { resource.close() }
        throw CancellationException()
    }

    private fun IOException.canTryAnotherAddress() = isConnectionFailure() || this is SSLException

    private fun discover(name: String): List<Endpoint> {
        val manager = nsd ?: return emptyList()
        val result = CompletableFuture<List<Endpoint>>()
        registerPending(Closeable { result.cancel(false) })
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) discoverCurrent(manager, name, result)
            else discoverLegacy(manager, name, result)
        } catch (_: TimeoutException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        } finally {
            synchronized(lock) { pending = null }
        }
    }

    @TargetApi(Build.VERSION_CODES.CINNAMON_BUN)
    private fun discoverCurrent(manager: NsdManager, name: String, result: CompletableFuture<List<Endpoint>>): List<Endpoint> {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) {
                if (info.serviceName != name || info.port !in 1..65535) return
                val endpoints = info.hostAddresses.filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
                    .mapNotNull { address -> address.hostAddress?.let { Endpoint(HostEndpoint(it, info.port), info.network) } }
                if (endpoints.isNotEmpty()) result.complete(endpoints)
            }
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) { result.complete(emptyList()) }
            override fun onServiceInfoCallbackUnregistered() { result.complete(emptyList()) }
            override fun onServiceLost() = Unit
        }
        val request = DiscoveryRequest.Builder(SERVICE_TYPE)
            .setServiceNameFilter(PatternMatcher(name, PatternMatcher.PATTERN_LITERAL)).build()
        manager.registerServiceInfoCallback(request, Runnable::run, callback)
        return try { result.get(4, TimeUnit.SECONDS) }
        finally { runCatching { manager.unregisterServiceInfoCallback(callback) } }
    }

    @Suppress("DEPRECATION")
    private fun discoverLegacy(manager: NsdManager, name: String, result: CompletableFuture<List<Endpoint>>): List<Endpoint> {
        val resolving = AtomicBoolean()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceName.equals(name, ignoreCase = true) || result.isDone || !resolving.compareAndSet(false, true)) return
                runCatching {
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val address = resolved.host
                            if (address != null && !address.isAnyLocalAddress && !address.isMulticastAddress && resolved.port in 1..65535) {
                                address.hostAddress?.let { result.complete(listOf(Endpoint(HostEndpoint(it, resolved.port)))) }
                            }
                            resolving.set(false)
                        }
                        override fun onResolveFailed(info: NsdServiceInfo, code: Int) { resolving.set(false) }
                    })
                }.onFailure { result.complete(emptyList()) }
            }
            override fun onStartDiscoveryFailed(type: String, code: Int) { result.complete(emptyList()) }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) { result.complete(emptyList()) }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        return try { result.get(4, TimeUnit.SECONDS) }
        finally {
            result.cancel(false)
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    private companion object { const val SERVICE_TYPE = "_komado._tcp" }
}
