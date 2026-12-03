package me.mallows.komado

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.mallows.komado.protocol.ApplicationInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectingScreen(hostName: String, status: Int, onBack: () -> Unit) {
    Scaffold(topBar = {
        TopAppBar(title = { Text(hostName) }, navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
            }
        })
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text(stringResource(status), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ApplicationSelectionScreen(
    hostName: String,
    applications: List<ApplicationInfo>?,
    icons: Map<Long, Bitmap>,
    loading: Boolean,
    launchable: Boolean,
    canLaunch: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onLaunch: () -> Unit,
    onDesktop: () -> Unit,
    onApplication: (ApplicationInfo) -> Unit,
    onIcon: (ApplicationInfo) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    var menuExpanded by remember { mutableStateOf(false) }
    val visible = applications.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) }
    Scaffold(modifier = Modifier.imePadding(), topBar = {
        TopAppBar(title = { Text(if (launchable) stringResource(R.string.launch_picker_title) else hostName) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                }
            },
            actions = {
                Box {
                    IconButton(onClick = { menuExpanded = true }, enabled = !loading) {
                        Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.connection_menu))
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.refresh)) }, onClick = {
                            menuExpanded = false
                            onRefresh()
                        })
                        if (canLaunch && !launchable) DropdownMenuItem(text = { Text(stringResource(R.string.launch_application)) }, onClick = {
                            menuExpanded = false
                            onLaunch()
                        })
                    }
                }
            })
    }) { padding ->
        LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 104.dp),
            modifier = Modifier.fillMaxSize().padding(padding),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 24.dp, vertical = 16.dp)) {
            if (!launchable) item(span = { GridItemSpan(maxLineSpan) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(8.dp)) {}
                    Text(stringResource(R.string.host_connected), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                OutlinedTextField(value = query, onValueChange = onQueryChange, modifier = Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text(stringResource(R.string.application_search)) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }))
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(if (launchable) R.string.launch_picker_title else R.string.applications),
                        style = MaterialTheme.typography.titleMedium)
                }
            }
            if (loading) item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (applications == null && !loading) item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Text(stringResource(R.string.capture_catalog_unavailable), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onRefresh, enabled = !loading) {
                        Text(stringResource(R.string.retry_capture_catalog))
                    }
                }
            } else if (!loading && visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(R.string.application_search_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(visible, key = { it.id }) { application ->
                LaunchedEffect(application.id) { onIcon(application) }
                Card(onClick = { onApplication(application) }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().heightIn(min = 112.dp).padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        val icon = icons[application.id]
                        if (icon != null) Image(icon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(48.dp))
                        else Icon(painterResource(R.drawable.ic_computer), contentDescription = null, modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.primary)
                        Text(application.name, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
            if (!launchable) item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    TextButton(onClick = onDesktop, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(R.drawable.ic_computer), contentDescription = null)
                            Text(stringResource(R.string.open_desktop))
                        }
                    }
                }
            }
        }
    }
}
