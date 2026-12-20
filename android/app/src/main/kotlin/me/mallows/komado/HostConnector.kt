package me.mallows.komado

import android.content.Context
import android.net.Network
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.PatternMatcher
import androidx.annotation.RequiresApi
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.network.PairingConnectionUnavailable
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.security.DeviceSigningKey
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

internal class HostConnector(private val context: Context) : Closeable {
    data class Connection(val session: AuthenticatedHostConnection, val endpoint: HostEndpoint)

    // 探索で見つけた接続先は同じ名前で広告した別の機器の場合がある。
    private data class Endpoint(val host: HostEndpoint, val network: Network? = null, val discovered: Boolean = false)

    private val nsd = context.getSystemService(NsdManager::class.java)
    private var preferred: Endpoint? = null
    private val lock = Any()
    private var closed = false
    private var pending: Closeable? = null

    fun pair(invitation: PairingInvitation, name: String, token: ByteArray, key: DeviceSigningKey,
             saveRegistration: (UUID, HostEndpoint) -> Unit): Connection {
        val fingerprint = fingerprintBytes(invitation.fingerprint)
        fun pair(endpoint: Endpoint) = open(endpoint) { createSocket ->
            AuthenticatedHostConnection.pair(endpoint.host.address, endpoint.host.port, fingerprint, name, token, key, createSocket) {
                saveRegistration(it, endpoint.host)
            }
        }

        val initial = Endpoint(HostEndpoint(invitation.host, invitation.port))
        val failure = try {
            return pair(initial)
        } catch (error: PairingConnectionUnavailable) {
            error
        }
        for (endpoint in discover(invitation.fingerprint)) {
            if (endpoint.host == initial.host) continue
            try {
                return pair(endpoint)
            } catch (_: PairingConnectionUnavailable) {
            } catch (error: IOException) {
                if (!error.isHostCertificateRejected()) throw error
            }
        }
        throw failure
    }

    fun connect(host: Host, sharingID: UUID = UUID.randomUUID()): Connection {
        val pairing = host.pairing
        val fingerprint = fingerprintBytes(pairing.fingerprint)
        val deviceID = UUID.fromString(pairing.deviceID)
        val key = DeviceSigningKey(pairing.keyAlias)
        fun connect(endpoint: Endpoint) = open(endpoint) { createSocket ->
            AuthenticatedHostConnection.reconnect(endpoint.host.address, endpoint.host.port, fingerprint, deviceID, key, sharingID, createSocket)
        }

        val endpoints = sequence {
            preferred?.let { yield(it) }
            host.lastConnectedEndpoint?.let { yield(Endpoint(it)) }
            yield(Endpoint(host.endpoint))
            yieldAll(discover(pairing.fingerprint))
        }
        var failure: IOException? = null
        val tried = mutableSetOf<HostEndpoint>()
        for (endpoint in endpoints) {
            if (!tried.add(endpoint.host)) continue
            try {
                return connect(endpoint)
            } catch (error: IOException) {
                Diagnostics.failure(if (endpoint.discovered) "探索したアドレスに接続できない" else "登録したアドレスに接続できない", error)
                if (!error.canTryAnotherAddress()) throw error
                // 登録した証明書と違うのは別の機器なので、Macのリセットではなく接続できなかったものとして扱う。
                val effective = if (endpoint.discovered && error.isHostCertificateRejected()) {
                    SocketException("A discovered service presented another certificate").apply { initCause(error) }
                } else error
                failure = effective.preferredOver(failure)
            }
        }
        throw checkNotNull(failure)
    }

    private fun open(endpoint: Endpoint, handshake: (() -> Socket) -> AuthenticatedHostConnection): Connection {
        if (synchronized(lock) { closed }) throw CancellationException()
        val session = try {
            handshake {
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

    private fun fingerprintBytes(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun discover(fingerprint: String): List<Endpoint> {
        if (context.needsLocalNetworkPermission()) return emptyList()
        val manager = nsd ?: return emptyList()
        val name = "Komado-" + fingerprint.take(40).lowercase(Locale.ROOT)
        val result = DiscoveryResult<Endpoint>()
        registerPending(Closeable { result.cancel() })
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) discoverCurrent(manager, name, result)
            else discoverLegacy(manager, name, result)
        } catch (_: SecurityException) {
            emptyList()
        } finally {
            synchronized(lock) { pending = null }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun discoverCurrent(manager: NsdManager, name: String, result: DiscoveryResult<Endpoint>): List<Endpoint> {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) {
                if (!info.serviceName.equals(name, ignoreCase = true) || info.port !in 1..65535) return
                result.add(info.hostAddresses.filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
                    .mapNotNull { address -> address.hostAddress?.let { Endpoint(HostEndpoint(it, info.port), info.network, discovered = true) } })
            }
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) { result.finish() }
            override fun onServiceInfoCallbackUnregistered() { result.finish() }
            override fun onServiceLost() = Unit
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            val request = DiscoveryRequest.Builder(SERVICE_TYPE)
                .setServiceNameFilter(PatternMatcher(name, PatternMatcher.PATTERN_LITERAL))
                .setFlags(DiscoveryRequest.FLAG_NO_PICKER)
                .build()
            manager.registerServiceInfoCallback(request, Runnable::run, callback)
        } else {
            val service = NsdServiceInfo().apply { serviceName = name; serviceType = SERVICE_TYPE }
            manager.registerServiceInfoCallback(service, Runnable::run, callback)
        }
        return try { result.await() }
        finally { runCatching { manager.unregisterServiceInfoCallback(callback) } }
    }

    @Suppress("DEPRECATION")
    private fun discoverLegacy(manager: NsdManager, name: String, result: DiscoveryResult<Endpoint>): List<Endpoint> {
        // Android 13以前は同時に1件しか解決できないため、見つけた順に解決する。
        val found = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
        val resolving = AtomicBoolean()
        fun resolveNext() {
            if (result.isDone || !resolving.compareAndSet(false, true)) return
            val info = found.poll() ?: run { resolving.set(false); return }
            val resolved = runCatching {
                manager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val address = resolved.host
                        if (address != null && !address.isAnyLocalAddress && !address.isMulticastAddress && resolved.port in 1..65535) {
                            address.hostAddress?.let { result.add(listOf(Endpoint(HostEndpoint(it, resolved.port), discovered = true))) }
                        }
                        resolving.set(false)
                        resolveNext()
                    }
                    override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                        resolving.set(false)
                        resolveNext()
                    }
                })
            }
            if (resolved.isFailure) { resolving.set(false); result.finish() }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceName.equals(name, ignoreCase = true)) return
                found.add(info)
                resolveNext()
            }
            override fun onStartDiscoveryFailed(type: String, code: Int) { result.finish() }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) { result.finish() }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        return try { result.await() }
        finally {
            result.finish()
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    private companion object { const val SERVICE_TYPE = "_komado._tcp" }
}

// 同じ名前の広告が複数あると最初の応答が目的のMacとは限らないため、最初の応答の後も少し待って集める。
internal class DiscoveryResult<T>(private val limitMillis: Long = 4_000, private val settleMillis: Long = 1_000) {
    private val lock = Object()
    private val endpoints = LinkedHashSet<T>()
    private var firstAt = 0L
    private var finished = false
    private var cancelled = false
    val isDone get() = synchronized(lock) { finished || cancelled }

    fun add(values: List<T>) = synchronized(lock) {
        if (finished || cancelled || values.isEmpty()) return
        if (endpoints.isEmpty()) firstAt = System.nanoTime()
        endpoints.addAll(values)
        lock.notifyAll()
    }

    fun finish() = synchronized(lock) { finished = true; lock.notifyAll() }

    fun cancel() = synchronized(lock) { cancelled = true; lock.notifyAll() }

    fun await(): List<T> = synchronized(lock) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMillis)
        while (!finished && !cancelled) {
            val now = System.nanoTime()
            val until = if (endpoints.isEmpty()) deadline else minOf(deadline, firstAt + TimeUnit.MILLISECONDS.toNanos(settleMillis))
            if (now >= until) break
            lock.wait(maxOf(1L, TimeUnit.NANOSECONDS.toMillis(until - now)))
        }
        if (cancelled) throw CancellationException()
        finished = true
        endpoints.toList()
    }
}

internal fun IOException.preferredOver(previous: IOException?): IOException = when {
    previous == null || isHostCertificateRejected() -> this
    previous.isConnectionFailure() -> this
    else -> previous
}

internal fun Throwable.isConnectionFailure() = this is EOFException || this is SocketException ||
    this is SocketTimeoutException || this is UnknownHostException || this is SSLException && this !is SSLHandshakeException

internal fun Throwable.isHostCertificateRejected() = this is SSLHandshakeException &&
    generateSequence<Throwable>(this) { it.cause }.any { it is CertificateException }
