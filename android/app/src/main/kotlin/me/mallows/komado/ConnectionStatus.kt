package me.mallows.komado

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class RecoveryAction(@StringRes val label: Int, val alternative: RecoveryAction? = null) {
    RETURN_TO_MACS(R.string.return_to_macs),
    REREGISTER(R.string.reregister_mac),
    SELECT_APP(R.string.retry_application_selection),
    RESUME(R.string.resume_sharing),
    RECONNECT(R.string.retry_connection),
    RETRY_CONTROL(R.string.retry_control),
    VIEW_ONLY(R.string.retry_view_only, RETRY_CONTROL),
    NETWORK_SETTINGS(R.string.open_app_settings, RECONNECT),
}

@Composable
internal fun ConnectionStatus(state: RemoteScreenState, onAction: (RecoveryAction) -> Unit, modifier: Modifier = Modifier) {
    val color = if (state.ended) MaterialTheme.colorScheme.onSurface else Color.White
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(state.status), style = MaterialTheme.typography.bodyMedium, color = color,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (state.textDeliveryUnconfirmed && state.status != R.string.text_delivery_unconfirmed) {
            Text(stringResource(R.string.text_delivery_unconfirmed), style = MaterialTheme.typography.bodyMedium, color = color)
        }
        state.recoveryAction?.let { action ->
            Button(onClick = { onAction(action) }) { Text(stringResource(action.label)) }
            action.alternative?.let { alternative ->
                TextButton(onClick = { onAction(alternative) }) { Text(stringResource(alternative.label)) }
            }
        }
    }
}
