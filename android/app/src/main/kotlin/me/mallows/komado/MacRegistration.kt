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
import kotlinx.coroutines.withContext
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.network.PairingConnectionUnavailable
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.security.DeviceSigningKey
import java.util.UUID

internal class MacRegistration(private val app: Application) : AndroidViewModel(app) {
    enum class State { REGISTERING, REGISTERED, NETWORK_PERMISSION_REQUIRED, CONNECTION_UNAVAILABLE, FAILED }

    private data class Request(val invitation: PairingInvitation, val replacing: Host?)
    private var pending: Request? = null
    var state by mutableStateOf<State?>(null)
        private set

    fun start(invitation: PairingInvitation, replacing: Host? = null) {
        if (state != null) return
        val request = Request(invitation, replacing)
        state = State.REGISTERING
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { register(request) }
            pending = request.takeIf { result == State.NETWORK_PERMISSION_REQUIRED || result == State.CONNECTION_UNAVAILABLE }
            state = result
        }
    }

    fun continueAfterPermissionGranted() {
        if (app.needsLocalNetworkPermission()) return
        retry()
    }

    fun retry() {
        val request = pending ?: return
        acknowledgeResult()
        start(request.invitation, request.replacing)
    }

    fun acknowledgeResult() {
        if (state == State.REGISTERING) return
        pending = null
        state = null
    }

    private fun register(request: Request): State {
        val (invitation, replacing) = request
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val token = hexBytes(invitation.token)
        var saved = false
        try {
            val model = Build.MODEL
            val deviceName = if (HostStore.validName(model)) model else "Android"
            val deviceId = AuthenticatedHostConnection.pair(invitation.host, invitation.port,
                hexBytes(invitation.fingerprint), deviceName, token, key).use { it.deviceID }
            val pairing = Pairing(deviceId.toString(), invitation.fingerprint, alias)
            val host = Host(replacing?.id ?: UUID.randomUUID().toString(), invitation.name, invitation.host, invitation.port,
                pairing, lastConnectedAt = System.currentTimeMillis())
            val store = HostStore(app)
            saved = if (replacing == null) store.add(host) else store.replaceRegistration(replacing, host)
            if (saved) replacing?.pairing?.let { runCatching { DeviceSigningKey(it.keyAlias).delete() } }
            return if (saved) State.REGISTERED else State.FAILED
        } catch (_: PairingConnectionUnavailable) {
            return if (app.needsLocalNetworkPermission()) State.NETWORK_PERMISSION_REQUIRED else State.CONNECTION_UNAVAILABLE
        } catch (_: Exception) {
            return State.FAILED
        } finally {
            token.fill(0)
            if (!saved) runCatching { key.delete() }
        }
    }

    private fun hexBytes(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
