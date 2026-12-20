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
import me.mallows.komado.network.DeviceAuthenticationRejected
import me.mallows.komado.network.HostProtocolMismatchException
import me.mallows.komado.network.PairingConnectionUnavailable
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.security.DeviceSigningKey
import java.util.UUID

internal class MacRegistration(private val app: Application) : AndroidViewModel(app) {
    enum class State {
        CONFIRM_REPLACEMENT, REGISTERING, UNCONFIRMED, REGISTERED, ALREADY_REGISTERED,
        NETWORK_PERMISSION_REQUIRED, CONNECTION_UNAVAILABLE, VERIFICATION_FAILED, FAILED,
        MAC_UPDATE_REQUIRED, ANDROID_UPDATE_REQUIRED,
        REMOVING, REMOVED, REMOVE_FAILED
    }

    private sealed interface Request {
        data class Register(val invitation: PairingInvitation, val replacing: Host?) : Request
        data class Verify(val host: Host) : Request
    }

    private val store by lazy { HostStore(app) }
    private var pending: Request? = null
    private val registering get() = pending as? Request.Register
    val replacingHost get() = registering?.replacing
    val scannedName get() = registering?.invitation?.name
    val scannedEndpoint get() = registering?.invitation?.let { HostEndpoint(it.host, it.port) }
    val verifying get() = pending is Request.Verify
    val busy get() = state == State.REGISTERING || state == State.REMOVING
    var state by mutableStateOf<State?>(null)
        private set

    var keyCleanupFailed by mutableStateOf(false)
        private set

    fun retryKeyCleanup() {
        viewModelScope.launch {
            keyCleanupFailed = registrationLock.withLock {
                withContext(Dispatchers.IO) { !runCatching { store.deleteUnusedKeys() }.getOrDefault(false) }
            }
        }
    }

    fun remove(host: Host) = removeRegistration { store.remove(host) }

    fun discard(host: Host) = removeRegistration { store.finishRegistration(host, accepted = false) }

    fun removeInvalid(damagedFile: Boolean) = removeRegistration { store.removeInvalidEntries(damagedFile) }

    private fun removeRegistration(change: () -> Boolean) {
        if (state != null) return
        state = State.REMOVING
        viewModelScope.launch {
            val removed = registrationLock.withLock {
                withContext(Dispatchers.IO) { runCatching(change).getOrDefault(false) }
            }
            state = if (removed) State.REMOVED else State.REMOVE_FAILED
        }
    }

    fun start(invitation: PairingInvitation, replacing: Host? = null) {
        if (state != null) return
        pending = Request.Register(invitation, replacing)
        if (replacing != null && replacing.pairing.fingerprint != invitation.fingerprint) {
            state = State.CONFIRM_REPLACEMENT
        } else registerPending()
    }

    fun confirmReplacement() {
        if (state == State.CONFIRM_REPLACEMENT) registerPending()
    }

    fun verify(host: Host) {
        if (state != null) return
        pending = Request.Verify(host)
        registerPending()
    }

    private fun verifyRegistration(host: Host): State {
        if (store.snapshot().pending != host) return State.FAILED
        val accepted = try {
            HostConnector(app).use { it.connect(host) }.session.close()
            true
        } catch (_: DeviceAuthenticationRejected) {
            false
        } catch (error: HostProtocolMismatchException) {
            return error.updateState
        } catch (error: Exception) {
            Diagnostics.failure("登録を確認できない", error)
            return when {
                error.isConnectionFailure() -> connectionUnavailable()
                else -> State.VERIFICATION_FAILED
            }
        }
        val result = complete(host, accepted)
        return if (result == State.UNCONFIRMED) State.VERIFICATION_FAILED else result
    }

    private val HostProtocolMismatchException.updateState
        get() = if (macNeedsUpdate) State.MAC_UPDATE_REQUIRED else State.ANDROID_UPDATE_REQUIRED

    private fun connectionUnavailable() =
        if (app.needsLocalNetworkPermission()) State.NETWORK_PERMISSION_REQUIRED else State.CONNECTION_UNAVAILABLE

    private fun registerPending() {
        val request = pending ?: return
        state = State.REGISTERING
        viewModelScope.launch {
            val result = registrationLock.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        when (request) {
                            is Request.Register -> register(request)
                            is Request.Verify -> verifyRegistration(request.host)
                        }
                    } catch (_: Exception) {
                        if (request is Request.Verify) State.VERIFICATION_FAILED else State.FAILED
                    }
                }
            }
            if (!result.retryable) pending = null
            state = result
            retryKeyCleanup()
        }
    }

    private val State.retryable get() =
        this == State.NETWORK_PERMISSION_REQUIRED || this == State.CONNECTION_UNAVAILABLE || this == State.VERIFICATION_FAILED

    fun continueAfterPermissionGranted() {
        if (app.needsLocalNetworkPermission()) return
        retry()
    }

    fun retry() {
        if (state?.retryable == true) registerPending()
    }

    fun acknowledgeResult() {
        if (busy) return
        pending = null
        state = null
    }

    private fun complete(host: Host, accepted: Boolean): State {
        if (!runCatching { store.finishRegistration(host, accepted) }.getOrDefault(false)) return State.UNCONFIRMED
        return if (accepted) State.REGISTERED else State.FAILED
    }

    private fun register(request: Request.Register): State {
        val (invitation, replacing) = request
        val records = store.snapshot()
        if (records.pending != null) return State.UNCONFIRMED
        if (records.damagedFile) return State.FAILED
        if (records.hosts.any { it.id != replacing?.id && it.pairing.fingerprint == invitation.fingerprint }) {
            return State.ALREADY_REGISTERED
        }
        val alias = runCatching { store.reserveSigningKey() }.getOrElse { return State.FAILED }
        val key = DeviceSigningKey(alias)
        val token = hexBytes(invitation.token)
        var staged: Host? = null
        try {
            val model = Build.MODEL
            val deviceName = if (Host.validName(model)) model else "Android"
            val initial = HostEndpoint(invitation.host, invitation.port)
            HostConnector(app).use { connector ->
                connector.pair(invitation, deviceName, token, key) { deviceID, endpoint ->
                    val host = Host(replacing?.id ?: UUID.randomUUID().toString(), invitation.name, invitation.host, invitation.port,
                        Pairing(deviceID.toString(), invitation.fingerprint, alias), lastConnectedAt = System.currentTimeMillis(),
                        lastConnectedEndpoint = endpoint.takeUnless { it == initial })
                    check(store.stageRegistration(host, replacing))
                    staged = host
                }.session.close()
            }
            return complete(checkNotNull(staged), accepted = true)
        } catch (_: DeviceAuthenticationRejected) {
            Diagnostics.failure("Macが登録を拒否")
            return complete(staged ?: return State.FAILED, accepted = false)
        } catch (error: PairingConnectionUnavailable) {
            Diagnostics.failure("登録先のMacに接続できない", error)
            return connectionUnavailable()
        } catch (error: HostProtocolMismatchException) {
            Diagnostics.failure("通信仕様の版が異なる")
            return if (staged != null) State.UNCONFIRMED else error.updateState
        } catch (error: Exception) {
            Diagnostics.failure("登録できない", error)
            return if (staged != null) State.UNCONFIRMED else State.FAILED
        } finally {
            token.fill(0)
        }
    }

    private fun hexBytes(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        val registrationLock = Mutex()
    }
}
