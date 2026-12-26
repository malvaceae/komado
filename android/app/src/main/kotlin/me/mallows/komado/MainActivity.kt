package me.mallows.komado

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.window.DialogProperties

class MainActivity : ComponentActivity() {
    private val store by lazy { HostStore(applicationContext) }
    private val registration by viewModels<MacRegistration>()
    private var records by mutableStateOf<HostRecords?>(null)
    private val hosts get() = records?.hosts.orEmpty()
    private val readable get() = records != null
    private val hasInvalidEntries get() = records?.hasInvalidEntries == true
    private val busy get() = registration.busy
    private var dialog by mutableStateOf<HomeDialog?>(null)
    private val messages = ScreenMessages(lifecycleScope)
    private lateinit var network: HomeNetworkPermission
    private val connection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getStringExtra(VideoActivity.HOST_ID)
        if (result.resultCode == Activity.RESULT_OK && id != null && records?.pending == null && !busy && hosts.any { it.id == id }) {
            openScanner(replacing = id)
        }
    }
    private val pairingSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        registration.continueAfterPermissionGranted()
    }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            network.pair(localNetworkPermissionRequest())
        } else {
            ScannedPairing.clear()
            network.replacingHostId = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 初回の起動方法が異なると、ホームから戻ったときに共有画面の上に一覧が開く。
        if (!isTaskRoot && intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish()
            return
        }
        network = HomeNetworkPermission(this, activityResultRegistry, ::connect) { invitation ->
            val replacing = network.replacingHostId?.let { id ->
                hosts.firstOrNull { it.id == id } ?: run {
                    toast(R.string.save_error)
                    return@HomeNetworkPermission
                }
            }
            if (invitation == null) toast(R.string.scan_expired) else registration.start(invitation, replacing)
        }
        enableEdgeToEdge()
        refresh()
        dialog = HomeDialog.restore(savedInstanceState?.getBundle(HOME_DIALOG), records)
        setContent {
            KomadoTheme {
                CompositionLocalProvider(LocalScreenMessages provides messages) {
                    Box(Modifier.fillMaxSize()) {
                        HostHome()
                        ScreenMessageHost(Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
                    }
                }
                HomeDialogs()
                val result = registration.state
                LaunchedEffect(result) {
                    when (result) {
                        MacRegistration.State.REMOVED, MacRegistration.State.REMOVE_FAILED -> {
                            refresh()
                            if (result == MacRegistration.State.REMOVED) registration.retryKeyCleanup()
                            else toast(R.string.remove_registration_error)
                            registration.acknowledgeResult()
                        }
                        MacRegistration.State.UNCONFIRMED -> {
                            refresh()
                            registration.acknowledgeResult()
                        }
                        MacRegistration.State.FAILED -> refresh()
                        MacRegistration.State.REGISTERED, MacRegistration.State.ALREADY_REGISTERED -> {
                            network.replacingHostId = null
                            refresh()
                            toast(if (result == MacRegistration.State.REGISTERED) R.string.pair_success else R.string.pair_already_registered)
                            registration.acknowledgeResult()
                        }
                        else -> Unit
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
        dialog?.let { outState.putBundle(HOME_DIALOG, it.save()) }
    }

    private fun isDuplicate(host: Host) = hosts.any { it.id != host.id && it.name == host.name }

    private fun registrationLabel(host: Host): String =
        if (isDuplicate(host)) getString(R.string.host_with_registration, host.name, host.displayAddress, host.registrationCode)
        else host.name

    private fun refresh() {
        records = runCatching { store.snapshot() }.getOrNull()
        dialog = when (val current = dialog) {
            is HomeDialog.Details -> hosts.firstOrNull { it.id == current.host.id }?.let { HomeDialog.Details(it) }
            is HomeDialog.Delete -> current.takeIf { hosts.any { it.id == current.host.id } }
            is HomeDialog.RemoveInvalid -> current.takeIf { hasInvalidEntries }
            else -> current
        }
    }

    @Composable
    private fun HostHome() {
        val compact = LocalWindowInfo.current.containerDpSize.height < 480.dp
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 8.dp else 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.hosts), style = MaterialTheme.typography.headlineMedium)
                    if (hasInvalidEntries) {
                        var expanded by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { expanded = true }, enabled = !busy) {
                                Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.home_actions))
                            }
                            DropdownMenu(expanded = expanded && !busy, onDismissRequest = { expanded = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.remove_invalid_hosts)) }, onClick = {
                                    expanded = false
                                    dialog = HomeDialog.RemoveInvalid(records?.damagedFile == true)
                                })
                            }
                        }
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
                if (registration.state == MacRegistration.State.REMOVING) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (busy) {
                    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(if (registration.verifying) R.string.registration_verifying else R.string.pairing_in_progress),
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
                                    network.replacingHostId = hosts.find { it.id == unfinished.id }?.id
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
                            TextButton(onClick = { dialog = HomeDialog.RemoveInvalid(records?.damagedFile == true) }, enabled = !busy) {
                                Text(stringResource(R.string.remove_invalid_hosts), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    } else if (!readable || (hosts.isEmpty() && !busy && unfinished == null)) {
                        item {
                            if (!readable) TextButton(onClick = ::refresh) { Text(stringResource(R.string.reload_hosts)) }
                            Text(stringResource(if (readable) R.string.empty_hosts else R.string.storage_error),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge)
                            if (readable) Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(R.string.empty_hosts_step_open, R.string.empty_hosts_step_add, R.string.empty_hosts_step_scan)
                                    .forEachIndexed { index, step ->
                                        Text(stringResource(R.string.numbered_step, index + 1, stringResource(step)),
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                            }
                        }
                    }
                    items(hosts, key = { it.id }) { host ->
                        Card(onClick = { network.connect(host.id, localNetworkPermissionRequest()) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (compact) 8.dp else 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                        Icon(painterResource(R.drawable.ic_computer), contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer)
                                    }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(host.name, style = MaterialTheme.typography.titleMedium)
                                    val detail = if (isDuplicate(host)) stringResource(R.string.registration_details,
                                        host.displayAddress, host.registrationCode) else stringResource(R.string.paired)
                                    Text(detail,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                }
                                HostMenu(host)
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
    private fun HostMenu(host: Host) {
        var expanded by remember(host.id) { mutableStateOf(false) }
        Box {
            IconButton(onClick = { expanded = true }, enabled = !busy) {
                Icon(painterResource(R.drawable.ic_more),
                    contentDescription = stringResource(R.string.host_actions, registrationLabel(host)))
            }
            DropdownMenu(expanded = expanded && !busy, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.host_details)) }, onClick = {
                    expanded = false
                    dialog = HomeDialog.Details(host)
                })
                DropdownMenuItem(text = { Text(stringResource(R.string.remove_registration)) },
                    enabled = records?.pending?.id != host.id, onClick = {
                        expanded = false
                        dialog = HomeDialog.Delete(host)
                    })
            }
        }
    }

    @Composable
    private fun HomeDialogs() {
        val shortLandscape = LocalWindowInfo.current.containerDpSize.isShortLandscape
        val dialogModifier = if (shortLandscape) Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth() else Modifier
        val dialogProperties = DialogProperties(usePlatformDefaultWidth = !shortLandscape)
        val registrationState = registration.state
        if (registrationState == MacRegistration.State.CONFIRM_REPLACEMENT) {
            val original = requireNotNull(registration.replacingHost)
            val cancel = {
                network.replacingHostId = null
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
            registrationState == MacRegistration.State.CONNECTION_UNAVAILABLE ||
            registrationState == MacRegistration.State.VERIFICATION_FAILED || registrationState == MacRegistration.State.FAILED ||
            registrationState == MacRegistration.State.MAC_UPDATE_REQUIRED || registrationState == MacRegistration.State.ANDROID_UPDATE_REQUIRED) {
            val (message, actionLabel) = when (registrationState) {
                MacRegistration.State.NETWORK_PERMISSION_REQUIRED -> R.string.pairing_network_failed_message to R.string.open_app_settings
                MacRegistration.State.CONNECTION_UNAVAILABLE -> R.string.pairing_connection_unavailable to R.string.retry_connection
                MacRegistration.State.VERIFICATION_FAILED -> R.string.verification_failed to R.string.retry_connection
                MacRegistration.State.MAC_UPDATE_REQUIRED -> R.string.mac_update_required to R.string.close_dialog
                MacRegistration.State.ANDROID_UPDATE_REQUIRED -> R.string.android_update_required to R.string.close_dialog
                else -> R.string.pair_failed to R.string.scan_title
            }
            AlertDialog(
                onDismissRequest = registration::acknowledgeResult,
                title = { Text(stringResource(if (registration.verifying) R.string.verification_failed_title else R.string.pairing_failed_title)) },
                text = { Text(stringResource(message), Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = {
                    when (registrationState) {
                        MacRegistration.State.NETWORK_PERMISSION_REQUIRED -> pairingSettings.launch(appSettingsIntent())
                        MacRegistration.State.CONNECTION_UNAVAILABLE, MacRegistration.State.VERIFICATION_FAILED -> registration.retry()
                        MacRegistration.State.MAC_UPDATE_REQUIRED, MacRegistration.State.ANDROID_UPDATE_REQUIRED -> registration.acknowledgeResult()
                        else -> {
                            registration.acknowledgeResult()
                            openScanner(network.replacingHostId)
                        }
                    }
                }) {
                    Text(stringResource(actionLabel))
                } },
                dismissButton = if (actionLabel == R.string.close_dialog) null else {
                    { TextButton(onClick = registration::acknowledgeResult) { Text(stringResource(R.string.cancel)) } }
                },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            return
        }
        val current = dialog ?: return
        val scroll = rememberScrollState()
        when (current) {
            is HomeDialog.Details -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(current.host.name) },
                text = {
                    val host = current.host
                    Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.registered_endpoint, host.endpoint.displayAddress),
                            style = MaterialTheme.typography.bodyMedium)
                        host.lastConnectedEndpoint?.takeUnless { it == host.endpoint }?.let { endpoint ->
                            Text(stringResource(R.string.last_connected_endpoint, endpoint.displayAddress),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        Text(stringResource(R.string.device_code, host.registrationCode), style = MaterialTheme.typography.bodyMedium)
                        host.lastConnectedAt?.let { at ->
                            val dateTime = DateUtils.formatDateTime(this@MainActivity, at,
                                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
                            Text(stringResource(R.string.last_connected, dateTime), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                        registration.discard(current.host)
                        network.replacingHostId = null
                        dialog = null
                    }) { Text(stringResource(R.string.discard_registration), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            is HomeDialog.RemoveInvalid -> AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.remove_invalid_hosts)) },
                text = {
                    Text(stringResource(if (current.damagedFile) R.string.reset_hosts_message else R.string.remove_invalid_hosts_message),
                        modifier = Modifier.verticalScroll(rememberScrollState()))
                },
                confirmButton = {
                    TextButton(onClick = {
                        registration.removeInvalid(current.damagedFile)
                        dialog = null
                    }) { Text(stringResource(R.string.remove_registration), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
                modifier = dialogModifier,
                properties = dialogProperties,
            )
            is HomeDialog.Delete -> {
                AlertDialog(
                    onDismissRequest = { dialog = null },
                    title = { Text(stringResource(R.string.remove_registration_title)) },
                    text = {
                        Text(
                            stringResource(R.string.remove_registration_message, registrationLabel(current.host)),
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            registration.remove(current.host)
                            dialog = null
                        }) {
                            Text(stringResource(R.string.remove_registration), color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
                    modifier = dialogModifier,
                    properties = dialogProperties,
                )
            }
        }
    }

    private fun openScanner(replacing: String? = null) {
        network.replacingHostId = replacing
        ScannedPairing.clear()
        scanner.launch(Intent(this, PairingScannerActivity::class.java))
    }

    private fun connect(hostId: String) {
        connection.launch(Intent(this, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, hostId)
            .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true))
    }

    private fun toast(message: Int) = messages.show(getString(message), long = true)

    private companion object {
        const val HOME_DIALOG = "homeDialog"
    }
}
