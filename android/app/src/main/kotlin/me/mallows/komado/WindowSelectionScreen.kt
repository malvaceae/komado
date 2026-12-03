package me.mallows.komado

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.protocol.WindowInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WindowSelectionScreen(
    hostName: String,
    windows: List<WindowInfo>,
    icons: Map<Long, Bitmap>,
    loading: Boolean,
    canControl: Boolean,
    notice: Int?,
    onViewWindow: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onLaunch: () -> Unit,
    onDesktop: () -> Unit,
    onWindow: (WindowInfo) -> Unit,
    onWindowAction: (WindowInfo, WindowAction) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
    val configuration = LocalConfiguration.current
    val shortLandscape = configuration.screenHeightDp < 480 && configuration.screenWidthDp > configuration.screenHeightDp
    val compact = shortLandscape || maxHeight < 480.dp
    val limitedHeight = shortLandscape && maxHeight < 160.dp
    val cardHeight = when {
        limitedHeight -> 72.dp
        compact -> 92.dp
        else -> 138.dp
    }
    val cardPadding = when {
        limitedHeight -> 2.dp
        compact -> 4.dp
        else -> 10.dp
    }
    val iconSize = when {
        limitedHeight -> 24.dp
        compact -> 40.dp
        else -> 50.dp
    }
    var menu by remember { mutableStateOf(false) }
    val visible = windows.filter {
        it.title.contains(query.trim(), ignoreCase = true) || it.application.contains(query.trim(), ignoreCase = true)
    }
    Scaffold(topBar = {
        if (!limitedHeight) TopAppBar(title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(hostName, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (compact) ConnectedStatus()
            }
        }, navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
            }
        }, actions = {
            if (canControl) Box {
                IconButton(onClick = { menu = true }, enabled = !loading) {
                    Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.connection_menu))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.launch_application)) }, onClick = {
                        menu = false
                        onLaunch()
                    })
                }
            }
        })
    }, bottomBar = {
        if (!limitedHeight) TextButton(onClick = onDesktop, enabled = !loading,
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 24.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_computer), contentDescription = null)
                Text(stringResource(R.string.open_desktop))
            }
        }
    }) { padding ->
        Row(Modifier.fillMaxSize().padding(padding)) {
            if (shortLandscape && onRetry == null) {
                Column(Modifier.fillMaxWidth(0.36f).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    if (!limitedHeight) {
                        Text(stringResource(R.string.applications), style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(bottom = 8.dp))
                    }
                    ApplicationSearch(query, onChange = onQueryChange, modifier = Modifier.fillMaxWidth(), showIcon = false)
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            LazyVerticalGrid(columns = GridCells.Fixed(3), modifier = Modifier.weight(1f).fillMaxHeight().wrapContentWidth().widthIn(max = 720.dp),
                contentPadding = PaddingValues(horizontal = if (shortLandscape) 12.dp else 24.dp, vertical = if (compact) 4.dp else 16.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                if (notice != null || onRetry != null) item(span = { GridItemSpan(maxLineSpan) }) {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            notice?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
                            if (onViewWindow != null) {
                                TextButton(onClick = onViewWindow, enabled = !loading) {
                                    Text(stringResource(R.string.view_window_only))
                                }
                            }
                            if (onRetry != null) {
                                Text(stringResource(R.string.capture_catalog_unavailable), style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = onRetry, enabled = !loading) { Text(stringResource(R.string.retry_capture_catalog)) }
                                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
                if (onRetry == null && !shortLandscape) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        if (!compact) ConnectedStatus()
                        ApplicationSearch(query, onChange = onQueryChange,
                            modifier = Modifier.fillMaxWidth().padding(top = if (compact) 0.dp else 16.dp))
                        Text(stringResource(R.string.applications), modifier = Modifier.padding(top = if (compact) 8.dp else 20.dp, bottom = 8.dp),
                            style = MaterialTheme.typography.titleMedium)
                        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (onRetry == null && visible.isEmpty() && !loading) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.application_search_empty), modifier = Modifier.padding(vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(visible, key = { it.id }) { window ->
                    Box(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().heightIn(min = cardHeight).clickable(enabled = !loading) { onWindow(window) }
                            .padding(horizontal = 4.dp, vertical = cardPadding), horizontalAlignment = Alignment.CenterHorizontally) {
                            val icon = icons[window.applicationId]
                            if (icon != null) Image(icon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(iconSize))
                            else Icon(painterResource(R.drawable.ic_computer), contentDescription = null, modifier = Modifier.size(iconSize),
                                tint = MaterialTheme.colorScheme.primary)
                            Text(window.application, modifier = Modifier.fillMaxWidth().padding(top = if (limitedHeight) 4.dp else 8.dp), textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(window.title, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (canControl) {
                            var expanded by remember(window.id) { mutableStateOf(false) }
                            Box(Modifier.align(Alignment.TopEnd)) {
                                IconButton(onClick = { expanded = true }, enabled = !loading, modifier = Modifier.size(32.dp)) {
                                    Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.window_action_title))
                                }
                                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                    listOf(R.string.window_minimize to WindowAction.MINIMIZE, R.string.window_restore to WindowAction.RESTORE,
                                        R.string.window_close to WindowAction.CLOSE).forEach { (label, action) ->
                                        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                                            expanded = false
                                            onWindowAction(window, action)
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectedStatus() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(8.dp)) {}
        Text(stringResource(R.string.host_connected), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ApplicationSearch(query: String, onChange: (String) -> Unit, modifier: Modifier, showIcon: Boolean = true) {
    val keyboard = LocalSoftwareKeyboardController.current
    TextField(value = query, onValueChange = onChange, modifier = modifier,
        singleLine = true, label = { Text(stringResource(R.string.application_search)) },
        leadingIcon = if (showIcon) ({ Icon(painterResource(R.drawable.ic_search), contentDescription = null) }) else null,
        shape = MaterialTheme.shapes.large,
        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }))
}
