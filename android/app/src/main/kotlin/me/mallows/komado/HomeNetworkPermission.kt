package me.mallows.komado

import android.os.Bundle
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import androidx.savedstate.SavedStateRegistryOwner
import me.mallows.komado.protocol.PairingInvitation

internal class HomeNetworkPermission(
    owner: SavedStateRegistryOwner,
    registry: ActivityResultRegistry,
    private val onConnect: (String) -> Unit,
    private val onPair: (PairingInvitation?) -> Unit,
) {
    private var connecting: String? = null
    private var pairing = false
    var replacingHostId: String? = null

    init {
        val saved = owner.savedStateRegistry.consumeRestoredStateForKey("network")
        connecting = saved?.getString("connecting")
        pairing = saved?.getBoolean("pairing") == true
        replacingHostId = saved?.getString("replacing")
        owner.savedStateRegistry.registerSavedStateProvider("network") {
            Bundle().apply {
                putString("connecting", connecting)
                putBoolean("pairing", pairing)
                putString("replacing", replacingHostId)
            }
        }
    }

    // ローカルネットワークへのアクセスを拒否しても、許可が不要な経路では接続できる。
    private val permission = registry.register("network", owner, ActivityResultContracts.RequestPermission()) { resume() }

    fun connect(hostId: String, requestPermission: String?) {
        if (connecting != null || pairing) return
        connecting = hostId
        proceed(requestPermission)
    }

    fun pair(requestPermission: String?) {
        if (connecting != null || pairing) return
        pairing = true
        proceed(requestPermission)
    }

    private fun proceed(requestPermission: String?) {
        if (requestPermission != null) permission.launch(requestPermission) else resume()
    }

    private fun resume() {
        val id = connecting
        connecting = null
        if (id != null) onConnect(id)
        else if (pairing) {
            pairing = false
            onPair(ScannedPairing.take())
        }
    }
}
