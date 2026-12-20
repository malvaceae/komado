package me.mallows.komado

import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.mallows.komado.protocol.ApplicationInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectingScreen(hostName: String, status: Int, onBack: () -> Unit) {
    Scaffold(snackbarHost = { ScreenMessageHost() }, topBar = {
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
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
    gridState: LazyGridState = rememberLazyGridState(),
) = BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
    val shortLandscape = LocalWindowInfo.current.containerDpSize.isShortLandscape
    val condensed = if (shortLandscape) maxHeight < 240.dp else maxHeight < 320.dp
    val largeText = LocalDensity.current.fontScale >= 1.5f
    val keyboard = LocalSoftwareKeyboardController.current
    var menuExpanded by remember { mutableStateOf(false) }
    val menu: @Composable () -> Unit = {
        SelectionMenu(enabled = !loading, expanded = menuExpanded, onExpandedChange = { menuExpanded = it }, onRefresh = onRefresh, onLaunch = onLaunch.takeIf { canLaunch && !launchable },
            onDesktop = onDesktop.takeIf { condensed && !launchable })
    }
    val visible = applications.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) }
    Scaffold(snackbarHost = { ScreenMessageHost() }, topBar = {
        if (!condensed) TopAppBar(title = { Text(if (launchable) stringResource(R.string.launch_picker_title) else hostName) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                }
            },
            actions = { menu() })
    }) { padding ->
        val search: @Composable () -> Unit = {
            ApplicationSearch(query, onQueryChange, Modifier.fillMaxWidth(), compact = shortLandscape)
        }
        Row(Modifier.fillMaxSize().padding(padding)) {
            if (shortLandscape) {
                Column(Modifier.widthIn(min = 120.dp).fillMaxWidth(if (largeText) 0.30f else 0.36f)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    search()
                    if (condensed) SelectionNavigation(onBack, menu)
                }
            }
            LazyVerticalGrid(columns = GridCells.Adaptive(minSize = if (largeText) 240.dp else 104.dp), state = gridState,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(if (condensed) 2.dp else 12.dp),
                contentPadding = PaddingValues(horizontal = if (shortLandscape) 12.dp else 24.dp,
                    vertical = if (shortLandscape || condensed) 4.dp else 16.dp)) {
                if (condensed && !shortLandscape) item(key = "navigation", span = { GridItemSpan(maxLineSpan) }) {
                    SelectionNavigation(onBack, menu)
                }
                if (!launchable && !shortLandscape && !condensed) item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(8.dp)) {}
                        Text(stringResource(R.string.host_connected), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (!shortLandscape) item(span = { GridItemSpan(maxLineSpan) }) { search() }
                if (!launchable && !shortLandscape && !condensed) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.applications), style = MaterialTheme.typography.titleMedium)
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
                    val select = {
                        keyboard?.hide()
                        onApplication(application)
                    }
                    val icon = icons[application.id]
                    if (largeText) {
                        ListItem(
                            leadingContent = { ApplicationIcon(icon, Modifier.size(24.dp)) },
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !loading, onClick = select),
                        ) { Text(application.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    } else {
                        val (height, padding, iconSize) = when {
                            condensed -> Triple(64.dp, 4.dp, 24.dp)
                            shortLandscape -> Triple(80.dp, 8.dp, 36.dp)
                            else -> Triple(112.dp, 12.dp, 48.dp)
                        }
                        Card(onClick = select, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().heightIn(min = height).padding(padding),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                ApplicationIcon(icon, Modifier.size(iconSize))
                                Text(application.name, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = if (condensed) 4.dp else 8.dp))
                            }
                        }
                    }
                }
                if (!launchable && !condensed) item(span = { GridItemSpan(maxLineSpan) }) {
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
}

@Composable
internal fun SelectionNavigation(onBack: () -> Unit, menu: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
        }
        menu()
    }
}

@Composable
internal fun SelectionMenu(enabled: Boolean, expanded: Boolean, onExpandedChange: (Boolean) -> Unit,
                           onLaunch: (() -> Unit)?, onDesktop: (() -> Unit)?, onRefresh: (() -> Unit)? = null) {
    if (onLaunch == null && onDesktop == null && onRefresh == null) return
    Box {
        IconButton(onClick = { onExpandedChange(true) }, enabled = enabled) {
            Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.connection_menu))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            if (onRefresh != null) DropdownMenuItem(text = { Text(stringResource(R.string.refresh)) }, onClick = {
                onExpandedChange(false)
                onRefresh()
            })
            if (onLaunch != null) DropdownMenuItem(text = { Text(stringResource(R.string.launch_application)) }, onClick = {
                onExpandedChange(false)
                onLaunch()
            })
            if (onDesktop != null) DropdownMenuItem(text = { Text(stringResource(R.string.open_desktop)) }, onClick = {
                onExpandedChange(false)
                onDesktop()
            })
        }
    }
}
