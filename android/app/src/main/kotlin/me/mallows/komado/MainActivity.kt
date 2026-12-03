package me.mallows.komado

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.security.DeviceSigningKey
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private sealed interface HomeDialog {
        data object Manage : HomeDialog
        data object PairingNetworkFailure : HomeDialog
        data class Delete(val host: Host) : HomeDialog
    }
    private val store by lazy { HostStore(applicationContext) }
    private val executor = Executors.newSingleThreadExecutor()
    private var hosts by mutableStateOf(emptyList<Host>())
    private var readable by mutableStateOf(true)
    private var busy by mutableStateOf(false)
    private var dialog by mutableStateOf<HomeDialog?>(null)
    private var pendingHostId: String? = null
    private val connectPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val hostId = pendingHostId
        pendingHostId = null
        if (hostId != null) connect(hostId)
    }
    private val pairingPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { pairScannedMac() }
    private val pairingSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (dialog == HomeDialog.PairingNetworkFailure && !needsLocalNetworkPermission()) {
            dialog = null
            openScanner()
        }
    }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (needsLocalNetworkPermission()) pairingPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            else pairScannedMac()
        } else ScannedPairing.clear()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingHostId = savedInstanceState?.getString(PENDING_HOST_ID)
        if (savedInstanceState?.getBoolean(PAIRING_NETWORK_FAILURE) == true) dialog = HomeDialog.PairingNetworkFailure
        enableEdgeToEdge()
        refresh()
        setContent {
            KomadoTheme { HostHome(); HomeDialogs() }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PENDING_HOST_ID, pendingHostId)
        outState.putBoolean(PAIRING_NETWORK_FAILURE, dialog == HomeDialog.PairingNetworkFailure)
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun refresh() {
        try {
            hosts = store.load()
            readable = true
        } catch (_: Exception) {
            hosts = emptyList()
            readable = false
        }
    }

    @Composable
    private fun HostHome() {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.hosts), style = MaterialTheme.typography.headlineMedium)
                    IconButton(onClick = { dialog = HomeDialog.Manage }, enabled = readable && !busy) {
                        Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.host_settings))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.registered_hosts), style = MaterialTheme.typography.titleSmall)
                    if (readable) Text(stringResource(R.string.host_count, hosts.size),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!readable || hosts.isEmpty()) {
                        item {
                            Text(stringResource(if (readable) R.string.empty_hosts else R.string.storage_error),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    items(hosts, key = { it.id }) { host ->
                        Card(onClick = { openHost(host) }, enabled = !busy && host.pairing != null, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                        Icon(painterResource(R.drawable.ic_computer), contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer)
                                    }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(host.name, style = MaterialTheme.typography.titleMedium)
                                    Text(stringResource(if (host.pairing == null) R.string.not_paired else R.string.paired),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    if (readable && hosts.isNotEmpty()) {
                        item {
                            Text(stringResource(if (busy) R.string.connecting else R.string.select_mac_hint),
                                modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Button(onClick = ::openScanner, enabled = readable && !busy,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                    Text(stringResource(R.string.add_host))
                }
            }
        }
    }

    @Composable
    private fun HomeDialogs() {
        when (val current = dialog) {
            HomeDialog.Manage -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.host_settings)) },
                text = {
                    Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                        if (hosts.isEmpty()) Text(stringResource(R.string.empty_hosts))
                        hosts.forEachIndexed { index, host ->
                            if (index > 0) HorizontalDivider()
                            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                Text(host.name, style = MaterialTheme.typography.titleMedium)
                                val address = host.address.removeSurrounding("[", "]")
                                Text(if (':' in address) "[$address]:${host.port}" else "$address:${host.port}",
                                    style = MaterialTheme.typography.bodyMedium)
                                host.lastConnectedAt?.let { at ->
                                    val dateTime = DateUtils.formatDateTime(this@MainActivity, at,
                                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
                                    Text(stringResource(R.string.last_connected, dateTime), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                val removeLabel = stringResource(R.string.remove_named_registration, host.name)
                                TextButton(onClick = { dialog = HomeDialog.Delete(host) },
                                    modifier = Modifier.align(Alignment.End).semantics { contentDescription = removeLabel }) {
                                    Text(stringResource(R.string.remove_registration))
                                }
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
            )
            is HomeDialog.Delete -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.delete_host_title)) },
                text = { Text(if (current.host.pairing == null) current.host.name else getString(R.string.delete_paired_message, current.host.name)) },
                confirmButton = { TextButton(onClick = { removeHost(current.host) }) { Text(stringResource(R.string.delete)) } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
            )
            HomeDialog.PairingNetworkFailure -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.pairing_network_failed_title)) },
                text = { Text(stringResource(R.string.pairing_network_failed_message)) },
                confirmButton = { TextButton(onClick = { pairingSettings.launch(appSettingsIntent()) }) {
                    Text(stringResource(R.string.open_app_settings))
                } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
            )
            null -> Unit
        }
    }

    private fun openScanner() {
        ScannedPairing.clear()
        scanner.launch(Intent(this, PairingScannerActivity::class.java))
    }

    private fun openHost(host: Host) {
        if (needsLocalNetworkPermission()) {
            pendingHostId = host.id
            connectPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else connect(host.id)
    }

    private fun connect(hostId: String) {
        startActivity(Intent(this, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
            .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true))
    }

    private fun pairScannedMac() {
        val invitation = ScannedPairing.take()
        if (invitation == null) toast(R.string.scan_expired) else confirmScannedPairing(invitation)
    }

    private fun confirmScannedPairing(invitation: PairingInvitation) {
        val host = Host(UUID.randomUUID().toString(), invitation.name, invitation.host, invitation.port)
        startPairing(host, invitation.fingerprint, invitation.token)
    }

    private fun removeHost(host: Host) {
        val removed = runCatching { store.remove(host) }.getOrDefault(false)
        if (removed) {
            host.pairing?.let {
                if (runCatching { DeviceSigningKey(it.keyAlias).delete() }.isFailure) toast(R.string.key_delete_error)
            }
        } else toast(R.string.save_error)
        dialog = null
        refresh()
    }

    private fun startPairing(host: Host, pinText: String, tokenText: String) {
        if (busy) return
        busy = true
        refresh()
        val repository = HostStore(applicationContext)
        executor.execute {
            val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
            val key = DeviceSigningKey(alias)
            val token = hexBytes(tokenText)
            var saved = false
            var mayNeedPermission = false
            try {
                val model = android.os.Build.MODEL
                val deviceName = if (HostStore.validName(model)) model else "Android"
                val connection = AuthenticatedHostConnection.pair(host.address, host.port, hexBytes(pinText),
                    deviceName, token, key)
                val deviceID = connection.deviceID.toString()
                connection.close()
                val pairing = Pairing(deviceID, pinText, alias)
                saved = repository.add(host.copy(pairing = pairing))
                if (saved) runCatching { repository.recordConnection(host.copy(pairing = pairing), System.currentTimeMillis()) }
            } catch (error: Exception) {
                mayNeedPermission = error.isConnectionFailure() && needsLocalNetworkPermission()
            } finally {
                token.fill(0)
                if (!saved) runCatching { key.delete() }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    busy = false
                    refresh()
                    if (mayNeedPermission) dialog = HomeDialog.PairingNetworkFailure
                    else toast(if (saved) R.string.pair_success else R.string.pair_failed)
                }
            }
        }
    }

    private fun hexBytes(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val PENDING_HOST_ID = "pendingHostId"
        const val PAIRING_NETWORK_FAILURE = "pairingNetworkFailure"
    }
}
