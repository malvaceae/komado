package me.mallows.komado

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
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
    gridState: LazyGridState = rememberLazyGridState(),
) = BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
    val shortLandscape = LocalWindowInfo.current.containerDpSize.isShortLandscape
    val compact = shortLandscape || maxHeight < 480.dp
    val condensed = if (shortLandscape) maxHeight < 240.dp else maxHeight < 320.dp
    val density = LocalDensity.current
    val compactResults = condensed || (compact && WindowInsets.ime.getBottom(density) > 0)
    val largeText = density.fontScale >= 1.5f
    val iconSize = if (compactResults) 24.dp else 40.dp
    val inlineActions = condensed || (compactResults && largeText)
    var menuExpanded by remember { mutableStateOf(false) }
    val menu: @Composable () -> Unit = {
        SelectionMenu(enabled = !loading, expanded = menuExpanded, onExpandedChange = { menuExpanded = it }, onLaunch = onLaunch.takeIf { canControl },
            onDesktop = onDesktop.takeIf { inlineActions })
    }
    val numbers = remember(windows) { duplicateWindowNumbers(windows) }
    val visible = windows.filter {
        it.title.contains(query.trim(), ignoreCase = true) || it.application.contains(query.trim(), ignoreCase = true)
    }
    Scaffold(snackbarHost = { ScreenMessageHost() }, topBar = {
        if (!inlineActions) TopAppBar(title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(hostName, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (compact) ConnectedStatus()
            }
        }, navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
            }
        }, actions = { menu() })
    }, bottomBar = {
        if (!inlineActions) TextButton(onClick = onDesktop, enabled = !loading,
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxWidth()
                .padding(horizontal = 24.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_computer), contentDescription = null)
                Text(stringResource(R.string.open_desktop))
            }
        }
    }) { padding ->
        Row(Modifier.fillMaxSize().padding(padding)) {
            if (shortLandscape && onRetry == null) {
                Column(Modifier.widthIn(min = 120.dp).fillMaxWidth(if (largeText) 0.30f else 0.36f)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    if (!compactResults) {
                        Text(stringResource(R.string.windows), style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(bottom = 8.dp))
                    }
                    ApplicationSearch(query, onChange = onQueryChange, modifier = Modifier.fillMaxWidth(), compact = true,
                        labelResource = R.string.window_search)
                    if (inlineActions) SelectionNavigation(onBack, menu)
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            // タイトルで見分けられるよう、1行に複数並べず幅の広い画面だけ列を増やす。
            LazyVerticalGrid(columns = GridCells.Adaptive(320.dp), state = gridState,
                modifier = Modifier.weight(1f).fillMaxHeight().wrapContentWidth().widthIn(max = 720.dp),
                contentPadding = PaddingValues(horizontal = if (shortLandscape) 12.dp else 24.dp, vertical = if (compact) 4.dp else 16.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(if (compactResults) 2.dp else 7.dp)) {
                if (inlineActions && (!shortLandscape || onRetry != null)) item(key = "navigation", span = { GridItemSpan(maxLineSpan) }) {
                    SelectionNavigation(onBack, menu)
                }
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
                            modifier = Modifier.fillMaxWidth().padding(top = if (compact) 0.dp else 16.dp), labelResource = R.string.window_search)
                        if (!compactResults) {
                            Text(stringResource(R.string.windows), modifier = Modifier.padding(top = if (compact) 8.dp else 20.dp, bottom = 8.dp),
                                style = MaterialTheme.typography.titleMedium)
                        }
                        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (onRetry == null && visible.isEmpty() && !loading) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.window_search_empty), modifier = Modifier.padding(vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(visible, key = { it.id }) { window ->
                    val icon = icons[window.applicationId]
                    val detail = numbers[window.id]?.let { stringResource(R.string.window_detail, it, window.width, window.height) }
                    val label = if (detail == null) window.title else stringResource(R.string.window_with_detail, window.title, detail)
                    val actions: @Composable (() -> Unit)? = if (canControl) {
                        {
                            WindowActions(window, label, enabled = !loading,
                                onAction = { onWindowAction(window, it) })
                        }
                    } else null
                    ListItem(
                        headlineContent = { Text(window.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(if (detail == null) window.application else "${window.application}・$detail",
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        leadingContent = { ApplicationIcon(icon, Modifier.size(iconSize)) },
                        trailingContent = actions,
                        modifier = Modifier.fillMaxWidth().clickable(enabled = !loading) { onWindow(window) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ApplicationIcon(icon: Bitmap?, modifier: Modifier) {
    if (icon != null) Image(icon.asImageBitmap(), contentDescription = null, modifier = modifier)
    else Icon(painterResource(R.drawable.ic_computer), contentDescription = null, modifier = modifier,
        tint = MaterialTheme.colorScheme.primary)
}

internal fun duplicateWindowNumbers(windows: List<WindowInfo>): Map<Long, Int> = buildMap {
    windows.groupBy { it.application to it.title }.values.forEach { group ->
        if (group.size > 1) group.sortedBy { it.id }.forEachIndexed { index, window -> put(window.id, index + 1) }
    }
}

@Composable
private fun WindowActions(window: WindowInfo, label: String, enabled: Boolean, onAction: (WindowAction) -> Unit) {
    var expanded by remember(window.id, window.applicationId) { mutableStateOf(false) }
    var confirmingClose by remember(window.id, window.applicationId) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled) {
            Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.window_action_title, window.application, label))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            // 一覧に出ていないウインドウは最小化されているか別のデスクトップにあるため、戻す操作だけを出す。
            val visibility = if (window.onScreen) R.string.window_minimize to WindowAction.MINIMIZE
            else R.string.window_restore to WindowAction.RESTORE
            DropdownMenuItem(text = { Text(stringResource(visibility.first)) }, onClick = {
                expanded = false
                onAction(visibility.second)
            })
            DropdownMenuItem(text = { Text(stringResource(R.string.window_close)) }, onClick = {
                expanded = false
                confirmingClose = true
            })
        }
    }
    if (confirmingClose) {
        AlertDialog(
            onDismissRequest = { confirmingClose = false },
            title = { Text(stringResource(R.string.window_close_title, label)) },
            text = { Text(stringResource(R.string.window_close_message, window.application)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClose = false
                    onAction(WindowAction.CLOSE)
                }) { Text(stringResource(R.string.window_close)) }
            },
            dismissButton = { TextButton(onClick = { confirmingClose = false }) { Text(stringResource(R.string.cancel)) } },
        )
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
internal fun ApplicationSearch(query: String, onChange: (String) -> Unit, modifier: Modifier, compact: Boolean = false,
                               labelResource: Int = R.string.application_search) {
    val keyboard = LocalSoftwareKeyboardController.current
    val label = stringResource(labelResource)
    val shortLabel = compact || LocalDensity.current.fontScale >= 1.5f
    TextField(value = query, onValueChange = onChange,
        modifier = if (shortLabel) modifier.semantics { contentDescription = label } else modifier,
        singleLine = true, label = if (shortLabel) null else ({ Text(label) }),
        placeholder = if (shortLabel) ({ Text(stringResource(R.string.search)) }) else null,
        leadingIcon = if (compact) null else ({ Icon(painterResource(R.drawable.ic_search), contentDescription = null) }),
        trailingIcon = if (query.isEmpty()) null else ({
            IconButton(onClick = { onChange("") }) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.clear_application_search))
            }
        }),
        shape = MaterialTheme.shapes.large,
        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }))
}
