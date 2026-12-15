package me.mallows.komado

import android.app.Application
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.mallows.komado.network.PairingConnectionUnavailable
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.security.DeviceSigningKey
import java.util.UUID

internal class MacRegistration(private val app: Application) : AndroidViewModel(app) {
    enum class State { CONFIRM_REPLACEMENT, REGISTERING, REGISTERED, ALREADY_REGISTERED, NETWORK_PERMISSION_REQUIRED, CONNECTION_UNAVAILABLE, FAILED }

    private data class Request(val invitation: PairingInvitation, val replacing: Host?)
    private var pending: Request? = null
    val replacingHost get() = pending?.replacing
    val scannedName get() = pending?.invitation?.name
    val scannedEndpoint get() = pending?.invitation?.let { HostEndpoint(it.host, it.port) }
    var state by mutableStateOf<State?>(null)
        private set

    var keyCleanupFailed by mutableStateOf(false)
        private set

    fun retryKeyCleanup() {
        viewModelScope.launch {
            keyCleanupFailed = registrationLock.withLock {
                withContext(Dispatchers.IO) { !runCatching { HostStore(app).deleteUnusedKeys() }.getOrDefault(false) }
            }
        }
    }

    fun start(invitation: PairingInvitation, replacing: Host? = null) {
        if (state != null) return
        pending = Request(invitation, replacing)
        if (replacing != null && replacing.pairing.fingerprint != invitation.fingerprint) {
            state = State.CONFIRM_REPLACEMENT
        } else registerPending()
    }

    fun confirmReplacement() {
        if (state == State.CONFIRM_REPLACEMENT) registerPending()
    }

    private fun registerPending() {
        val request = pending ?: return
        state = State.REGISTERING
        viewModelScope.launch {
            val result = registrationLock.withLock { withContext(Dispatchers.IO) { register(request) } }
            pending = request.takeIf { result == State.NETWORK_PERMISSION_REQUIRED || result == State.CONNECTION_UNAVAILABLE }
            state = result
            retryKeyCleanup()
        }
    }

    fun continueAfterPermissionGranted() {
        if (app.needsLocalNetworkPermission()) return
        retry()
    }

    fun retry() {
        if (state == State.NETWORK_PERMISSION_REQUIRED || state == State.CONNECTION_UNAVAILABLE) registerPending()
    }

    fun acknowledgeResult() {
        if (state == State.REGISTERING) return
        pending = null
        state = null
    }

    private fun register(request: Request): State {
        val (invitation, replacing) = request
        val store = HostStore(app)
        if (replacing?.pairing?.fingerprint != invitation.fingerprint) {
            val hosts = runCatching { store.load() }.getOrElse { return State.FAILED }
            if (hosts.any { it.pairing.fingerprint == invitation.fingerprint }) return State.ALREADY_REGISTERED
        }
        val alias = runCatching { store.reserveSigningKey() }.getOrElse { return State.FAILED }
        val key = DeviceSigningKey(alias)
        val token = hexBytes(invitation.token)
        try {
            val model = Build.MODEL
            val deviceName = if (HostStore.validName(model)) model else "Android"
            val connection = HostConnector(app).use { it.pair(invitation, deviceName, token, key) }
            val deviceId = connection.session.use { it.deviceID }
            val pairing = Pairing(deviceId.toString(), invitation.fingerprint, alias)
            val initial = HostEndpoint(invitation.host, invitation.port)
            val host = Host(replacing?.id ?: UUID.randomUUID().toString(), invitation.name, invitation.host, invitation.port,
                pairing, lastConnectedAt = System.currentTimeMillis(),
                lastConnectedEndpoint = connection.endpoint.takeUnless { it == initial })
            val saved = if (replacing == null) store.add(host) else store.replaceRegistration(replacing, host)
            return if (saved) State.REGISTERED else State.FAILED
        } catch (_: PairingConnectionUnavailable) {
            return if (app.needsLocalNetworkPermission()) State.NETWORK_PERMISSION_REQUIRED else State.CONNECTION_UNAVAILABLE
        } catch (_: Exception) {
            return State.FAILED
        } finally {
            token.fill(0)
        }
    }

    private fun hexBytes(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        val registrationLock = Mutex()
    }
}
