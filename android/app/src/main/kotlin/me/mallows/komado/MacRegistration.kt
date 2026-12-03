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

    private var pendingInvitation: PairingInvitation? = null
    var state by mutableStateOf<State?>(null)
        private set

    fun start(invitation: PairingInvitation) {
        if (state != null) return
        state = State.REGISTERING
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { register(invitation) }
            pendingInvitation = invitation.takeIf { result == State.NETWORK_PERMISSION_REQUIRED || result == State.CONNECTION_UNAVAILABLE }
            state = result
        }
    }

    fun continueAfterPermissionGranted() {
        if (app.needsLocalNetworkPermission()) return
        retry()
    }

    fun retry() {
        val invitation = pendingInvitation ?: return
        acknowledgeResult()
        start(invitation)
    }

    fun acknowledgeResult() {
        if (state == State.REGISTERING) return
        pendingInvitation = null
        state = null
    }

    private fun register(invitation: PairingInvitation): State {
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
            val host = Host(UUID.randomUUID().toString(), invitation.name, invitation.host, invitation.port,
                pairing, lastConnectedAt = System.currentTimeMillis())
            saved = HostStore(app).add(host)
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
