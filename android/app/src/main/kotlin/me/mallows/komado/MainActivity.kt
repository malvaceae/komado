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
import androidx.activity.viewModels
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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import me.mallows.komado.protocol.PairingInvitation

class MainActivity : ComponentActivity() {
    private sealed interface HomeDialog {
        data object Manage : HomeDialog
        data class RemoveInvalid(val damagedFile: Boolean) : HomeDialog
        data class Discard(val host: Host) : HomeDialog
        data class Delete(val host: Host) : HomeDialog
    }
    private val store by lazy { HostStore(applicationContext) }
    private val registration by viewModels<MacRegistration>()
    private var records by mutableStateOf<HostStore.Snapshot?>(null)
    private val hosts get() = records?.hosts.orEmpty()
    private val readable get() = records != null
    private val busy get() = registration.state == MacRegistration.State.REGISTERING
    private var dialog by mutableStateOf<HomeDialog?>(null)
    private var pendingHostId: String? = null
    private var replacingHostId: String? = null
    private val connection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getStringExtra(VideoActivity.HOST_ID)
        if (result.resultCode == Activity.RESULT_OK && id != null && records?.pending == null && !busy && hosts.any { it.id == id }) {
            openScanner(replacing = id)
        }
    }
    private val connectPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val hostId = pendingHostId
        pendingHostId = null
        if (hostId != null) connect(hostId)
    }
    private val pairingPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { pairScannedMac() }
    private val pairingSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        registration.continueAfterPermissionGranted()
    }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (needsLocalNetworkPermission()) pairingPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            else pairScannedMac()
        } else {
            ScannedPairing.clear()
            replacingHostId = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingHostId = savedInstanceState?.getString(PENDING_HOST_ID)
        replacingHostId = savedInstanceState?.getString(REPLACING_HOST_ID)
        enableEdgeToEdge()
        refresh()
        if (readable && savedInstanceState?.getBoolean(MANAGING_HOSTS) == true) {
            val deleteHostId = savedInstanceState.getString(DELETE_HOST_ID)
            dialog = hosts.firstOrNull { it.id == deleteHostId }?.let { HomeDialog.Delete(it) } ?: HomeDialog.Manage
        }
        setContent {
            KomadoTheme {
                HostHome()
                HomeDialogs()
                val result = registration.state
                LaunchedEffect(result) {
                    if (result == MacRegistration.State.UNCONFIRMED) {
                        refresh()
                        registration.acknowledgeResult()
                    } else if (result == MacRegistration.State.FAILED) {
                        refresh()
                    } else if (result == MacRegistration.State.REGISTERED || result == MacRegistration.State.ALREADY_REGISTERED) {
                        replacingHostId = null
                        refresh()
                        toast(if (result == MacRegistration.State.REGISTERED) R.string.pair_success else R.string.pair_already_registered)
                        registration.acknowledgeResult()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        registration.retryKeyCleanup()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PENDING_HOST_ID, pendingHostId)
        outState.putString(REPLACING_HOST_ID, replacingHostId)
        val current = dialog
        outState.putBoolean(MANAGING_HOSTS, current != null)
        outState.putString(DELETE_HOST_ID, (current as? HomeDialog.Delete)?.host?.id)
    }

    private fun isDuplicate(host: Host) = hosts.any { it.id != host.id && it.name == host.name }

    private fun registrationLabel(host: Host): String =
        if (isDuplicate(host)) getString(R.string.host_with_registration, host.name, host.displayAddress, host.registrationCode)
        else host.name

    private fun refresh() {
        records = runCatching { store.snapshot() }.getOrNull()
    }

    @Composable
    private fun HostHome() {
        val compact = LocalConfiguration.current.screenHeightDp < 480
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 8.dp else 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.hosts), style = MaterialTheme.typography.headlineMedium)
                    IconButton(onClick = { dialog = HomeDialog.Manage }, enabled = readable && !busy) {
                        Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.host_settings))
                    }
                }
                if (!compact) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.registered_hosts), style = MaterialTheme.typography.titleSmall)
                        if (readable) Text(stringResource(R.string.host_count, hosts.size),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (busy) {
                    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.pairing_in_progress),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val unfinished = records?.pending
                    if (unfinished != null && !busy) {
                        item {
                            Text(stringResource(R.string.registration_unconfirmed, unfinished.name, unfinished.displayAddress))
                            Row {
                                TextButton(onClick = {
                                    replacingHostId = hosts.find { it.id == unfinished.id }?.id
                                    registration.verify(unfinished)
                                }) { Text(stringResource(R.string.check_registration)) }
                                TextButton(onClick = { dialog = HomeDialog.Discard(unfinished) }) {
                                    Text(stringResource(R.string.discard_registration))
                                }
                            }
                        }
                    }
                    if (registration.keyCleanupFailed && records?.hasInvalidEntries == false) {
                        item {
                            Text(stringResource(R.string.key_delete_error), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = registration::retryKeyCleanup) { Text(stringResource(R.string.retry_key_delete)) }
                        }
                    }
                    if (records?.hasInvalidEntries == true) {
                        item {
                            Text(stringResource(if (records?.damagedFile == true) R.string.storage_damaged else R.string.registration_damaged),
                                color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { dialog = HomeDialog.Manage }) { Text(stringResource(R.string.host_settings)) }
                        }
                    } else if (!readable || (hosts.isEmpty() && !busy && unfinished == null)) {
                        item {
                            if (!readable) TextButton(onClick = ::refresh) { Text(stringResource(R.string.reload_hosts)) }
                            Text(stringResource(if (readable) R.string.empty_hosts else R.string.storage_error),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    items(hosts, key = { it.id }) { host ->
                        Card(onClick = { openHost(host) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (compact) 8.dp else 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                        Icon(painterResource(R.drawable.ic_computer), contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer)
                                    }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(host.name, style = MaterialTheme.typography.titleMedium)
                                    val detail = if (isDuplicate(host)) stringResource(R.string.registration_details,
                                        host.displayAddress, host.registrationCode) else stringResource(R.string.paired)
                                    Text(detail,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                Button(onClick = { openScanner() }, enabled = records?.damagedFile == false && records?.pending == null && !busy,
                    modifier = Modifier.fillMaxWidth().padding(top = if (compact) 8.dp else 0.dp, bottom = 16.dp)) {
                    Text(stringResource(R.string.add_host))
                }
            }
        }
    }

    @Composable
    private fun HomeDialogs() {
        val configuration = LocalConfiguration.current
        val shortLandscape = configuration.screenHeightDp < 480 && configuration.screenWidthDp > configuration.screenHeightDp
        val dialogModifier = if (shortLandscape) Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth() else Modifier
        val dialogProperties = DialogProperties(usePlatformDefaultWidth = !shortLandscape)
        val registrationState = registration.state
        if (registrationState == MacRegistration.State.CONFIRM_REPLACEMENT) {
            val original = requireNotNull(registration.replacingHost)
            val cancel = {
                replacingHostId = null
                registration.acknowledgeResult()
            }
            AlertDialog(
                onDismissRequest = cancel,
                title = { Text(stringResource(R.string.replace_registration_title)) },
                text = {
                    Text(stringResource(R.string.replace_registration_message, original.name, original.displayAddress,
                        registration.scannedName.orEmpty(), requireNotNull(registration.scannedEndpoint).displayAddress),
                        modifier = Modifier.verticalScroll(rememberScrollState()))
                },
                confirmButton = {
                    TextButton(onClick = registration::confirmReplacement) {
                        Text(stringResource(R.string.replace_registration), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            return
        }
        if (registrationState == MacRegistration.State.NETWORK_PERMISSION_REQUIRED ||
            registrationState == MacRegistration.State.CONNECTION_UNAVAILABLE || registrationState == MacRegistration.State.FAILED) {
            val (message, actionLabel) = when (registrationState) {
                MacRegistration.State.NETWORK_PERMISSION_REQUIRED -> R.string.pairing_network_failed_message to R.string.open_app_settings
                MacRegistration.State.CONNECTION_UNAVAILABLE -> R.string.pairing_connection_unavailable to R.string.retry_connection
                else -> R.string.pair_failed to R.string.scan_title
            }
            AlertDialog(
                onDismissRequest = registration::acknowledgeResult,
                title = { Text(stringResource(R.string.pairing_failed_title)) },
                text = { Text(stringResource(message), Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = {
                    when (registrationState) {
                        MacRegistration.State.NETWORK_PERMISSION_REQUIRED -> pairingSettings.launch(appSettingsIntent())
                        MacRegistration.State.CONNECTION_UNAVAILABLE -> registration.retry()
                        else -> {
                            registration.acknowledgeResult()
                            openScanner(replacingHostId)
                        }
                    }
                }) {
                    Text(stringResource(actionLabel))
                } },
                dismissButton = { TextButton(onClick = registration::acknowledgeResult) { Text(stringResource(R.string.cancel)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            return
        }
        val current = dialog ?: return
        val scroll = rememberScrollState()
        when (current) {
            HomeDialog.Manage -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.host_settings)) },
                text = {
                    Column(Modifier.heightIn(max = 480.dp).verticalScroll(scroll)) {
                        val entries = records
                        if (entries?.hasInvalidEntries == true) {
                            Text(stringResource(if (entries.damagedFile) R.string.storage_damaged else R.string.registration_damaged))
                            TextButton(onClick = { dialog = HomeDialog.RemoveInvalid(entries.damagedFile) }) {
                                Text(stringResource(R.string.remove_invalid_hosts), color = MaterialTheme.colorScheme.error)
                            }
                        } else if (hosts.isEmpty()) Text(stringResource(if (readable) R.string.empty_hosts else R.string.storage_error))
                        hosts.forEachIndexed { index, host ->
                            if (index > 0) HorizontalDivider()
                            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                Text(host.name, style = MaterialTheme.typography.titleMedium)
                                Text(host.displayAddress, style = MaterialTheme.typography.bodyMedium)
                                Text(stringResource(R.string.device_code, host.registrationCode), style = MaterialTheme.typography.bodySmall)
                                host.lastConnectedAt?.let { at ->
                                    val dateTime = DateUtils.formatDateTime(this@MainActivity, at,
                                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
                                    Text(stringResource(R.string.last_connected, dateTime), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                val removeLabel = stringResource(R.string.remove_named_registration, registrationLabel(host))
                                TextButton(onClick = { dialog = HomeDialog.Delete(host) }, enabled = records?.pending?.id != host.id,
                                    modifier = Modifier.align(Alignment.End).semantics { contentDescription = removeLabel }) {
                                    Text(stringResource(R.string.remove_registration))
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.close_dialog)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            is HomeDialog.Discard -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.discard_registration_title)) },
                text = {
                    Text(stringResource(R.string.discard_registration_message, current.host.name, current.host.registrationCode),
                        modifier = Modifier.verticalScroll(rememberScrollState()))
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (!runCatching { store.finishRegistration(current.host, accepted = false) }.getOrDefault(false)) {
                            toast(R.string.remove_registration_error)
                        }
                        replacingHostId = null
                        refresh()
                        registration.retryKeyCleanup()
                        dialog = null
                    }) { Text(stringResource(R.string.discard_registration), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            is HomeDialog.RemoveInvalid -> AlertDialog(
                onDismissRequest = { dialog = HomeDialog.Manage },
                title = { Text(stringResource(R.string.remove_invalid_hosts)) },
                text = {
                    Text(stringResource(if (current.damagedFile) R.string.reset_hosts_message else R.string.remove_invalid_hosts_message),
                        modifier = Modifier.verticalScroll(rememberScrollState()))
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (!runCatching { store.removeInvalidEntries(current.damagedFile) }.getOrDefault(false)) {
                            toast(R.string.remove_registration_error)
                        }
                        refresh()
                        registration.retryKeyCleanup()
                        dialog = HomeDialog.Manage
                    }) { Text(stringResource(R.string.remove_registration), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { dialog = HomeDialog.Manage }) { Text(stringResource(R.string.cancel)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            is HomeDialog.Delete -> {
                AlertDialog(
                    onDismissRequest = { dialog = HomeDialog.Manage },
                    title = { Text(stringResource(R.string.remove_registration_title)) },
                    text = {
                        Text(
                            stringResource(R.string.remove_registration_message, registrationLabel(current.host)),
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { removeHost(current.host) }) {
                            Text(stringResource(R.string.remove_registration), color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = { TextButton(onClick = { dialog = HomeDialog.Manage }) { Text(stringResource(R.string.cancel)) } },
                    modifier = dialogModifier,
                    properties = dialogProperties,
                )
            }
        }
    }

    private fun openScanner(replacing: String? = null) {
        replacingHostId = replacing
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
        connection.launch(Intent(this, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
            .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true))
    }

    private fun pairScannedMac() {
        val invitation = ScannedPairing.take()
        if (invitation == null) toast(R.string.scan_expired) else confirmScannedPairing(invitation)
    }

    private fun confirmScannedPairing(invitation: PairingInvitation) {
        val replacing = replacingHostId?.let { id ->
            hosts.firstOrNull { it.id == id } ?: run { toast(R.string.save_error); return }
        }
        registration.start(invitation, replacing)
    }

    private fun removeHost(host: Host) {
        val removed = runCatching { store.remove(host) }.getOrDefault(false)
        if (removed) registration.retryKeyCleanup() else toast(R.string.remove_registration_error)
        refresh()
        dialog = if (readable) HomeDialog.Manage else null
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val PENDING_HOST_ID = "pendingHostId"
        const val REPLACING_HOST_ID = "replacingHostId"
        const val MANAGING_HOSTS = "managingHosts"
        const val DELETE_HOST_ID = "deleteHostId"
    }
}
