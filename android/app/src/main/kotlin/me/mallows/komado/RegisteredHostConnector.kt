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
import java.io.IOException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

internal class RegisteredHostConnector(context: Context) {
    private data class Endpoint(val address: String, val port: Int, val network: Network? = null)

    private val nsd = context.getSystemService(NsdManager::class.java)
    private var preferred: Endpoint? = null

    fun connect(host: Host, pairing: Pairing): AuthenticatedHostConnection {
        val fingerprint = pairing.fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val deviceID = UUID.fromString(pairing.deviceID)
        val key = DeviceSigningKey(pairing.keyAlias)
        val registered = Endpoint(host.address, host.port)
        fun connect(endpoint: Endpoint) = AuthenticatedHostConnection.reconnect(
            endpoint.address, endpoint.port, fingerprint, deviceID, key,
        ) { endpoint.network?.socketFactory?.createSocket() ?: Socket() }

        val initial = listOfNotNull(preferred, registered).distinct()
        var failure: IOException? = null
        for (endpoint in initial) {
            try {
                return connect(endpoint).also { preferred = endpoint.takeUnless { it == registered } }
            } catch (error: IOException) {
                if (!error.canTryAnotherAddress()) throw error
                failure = error
            }
        }
        val name = "Komado-" + pairing.fingerprint.take(40).lowercase(Locale.ROOT)
        for (endpoint in discover(name).filterNot(initial::contains)) {
            try {
                return connect(endpoint).also { preferred = endpoint }
            } catch (error: IOException) {
                if (!error.canTryAnotherAddress()) throw error
            }
        }
        throw checkNotNull(failure)
    }

    private fun IOException.canTryAnotherAddress() = this is SocketException || this is SocketTimeoutException ||
        this is UnknownHostException || this is SSLException

    private fun discover(name: String): List<Endpoint> = try {
        when {
            nsd == null -> emptyList()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN -> discoverCurrent(nsd, name)
            else -> discoverLegacy(nsd, name)
        }
    } catch (_: TimeoutException) {
        emptyList()
    } catch (_: SecurityException) {
        emptyList()
    }

    @TargetApi(Build.VERSION_CODES.CINNAMON_BUN)
    private fun discoverCurrent(manager: NsdManager, name: String): List<Endpoint> {
        val result = CompletableFuture<List<Endpoint>>()
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) {
                if (info.serviceName != name || info.port !in 1..65535) return
                val endpoints = info.hostAddresses.filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
                    .mapNotNull { address -> address.hostAddress?.let { Endpoint(it, info.port, info.network) } }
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
    private fun discoverLegacy(manager: NsdManager, name: String): List<Endpoint> {
        val result = CompletableFuture<List<Endpoint>>()
        val resolving = AtomicBoolean()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceName.equals(name, ignoreCase = true) || result.isDone || !resolving.compareAndSet(false, true)) return
                runCatching {
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val address = resolved.host
                            if (address != null && !address.isAnyLocalAddress && !address.isMulticastAddress && resolved.port in 1..65535) {
                                address.hostAddress?.let { result.complete(listOf(Endpoint(it, resolved.port))) }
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
