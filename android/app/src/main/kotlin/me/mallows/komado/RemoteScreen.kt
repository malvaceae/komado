package me.mallows.komado

import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.DisplayInfo

internal sealed interface DisplayPicker {
    class Loading : DisplayPicker
    data object Unavailable : DisplayPicker
    data class Ready(val displays: List<DisplayInfo>) : DisplayPicker
}

internal class RemoteScreenState {
    var hostName by mutableStateOf("")
    var title by mutableStateOf("")
    var subtitle by mutableStateOf("")
    var status by mutableIntStateOf(R.string.screen_authenticating)
    var textDeliveryUnconfirmed by mutableStateOf(false)
    var controlMode by mutableStateOf(false)
    var available by mutableStateOf(false)
    var videoReady by mutableStateOf(false)
    var ended by mutableStateOf(false)
    var retryLabel by mutableStateOf<Int?>(null)
    var zoomAvailable by mutableStateOf(false)
    var trackpadAvailable by mutableStateOf(false)
    var trackpadEnabled by mutableStateOf(false)
    var clipboardAvailable by mutableStateOf(false)
    var automaticClipboard by mutableStateOf(false)
    var windowSelected by mutableStateOf(false)
    var resizeWindow by mutableStateOf(false)
    var fullscreen by mutableStateOf(false)
    var statisticsMessage by mutableStateOf<String?>(null)
    var trackpadSettings by mutableStateOf<TrackpadSettings.Values?>(null)
    var choosingTarget by mutableStateOf(false)
    var displayPicker by mutableStateOf<DisplayPicker?>(null)
}

internal enum class TargetOption { DESKTOP, DISPLAY, CURRENT_APPLICATION, APPLICATIONS }

internal class RemoteScreenActions(
    val back: () -> Unit,
    val close: () -> Unit,
    val retry: () -> Unit,
    val retryViewing: () -> Unit,
    val openNetworkSettings: () -> Unit,
    val applications: () -> Unit,
    val keyboard: () -> Unit,
    val trackpad: () -> Unit,
    val target: () -> Unit,
    val chooseTarget: (TargetOption) -> Unit,
    val dismissTarget: () -> Unit,
    val chooseDisplay: (DisplayInfo) -> Unit,
    val reloadDisplays: () -> Unit,
    val dismissDisplays: () -> Unit,
    val sendClipboard: () -> Unit,
    val receiveClipboard: () -> Unit,
    val automaticClipboard: (Boolean) -> Unit,
    val resizeWindow: (Boolean) -> Unit,
    val zoom: (Int) -> Unit,
    val fullscreen: (Boolean) -> Unit,
    val statistics: () -> Unit,
    val dismissStatistics: () -> Unit,
    val editTrackpadSettings: () -> Unit,
    val saveTrackpadSettings: (TrackpadSettings.Values) -> Unit,
    val dismissTrackpadSettings: () -> Unit,
    val key: (SpecialKey, Int) -> Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteScreen(state: RemoteScreenState, renderer: RemoteVideoRenderer?, viewport: VideoViewportState?, keyboard: RemoteKeyboardView?, actions: RemoteScreenActions) {
    var more by remember { mutableStateOf(false) }
    var modifiers by remember { mutableIntStateOf(0) }
    var restoreKeyboard by remember { mutableStateOf(false) }
    val canSendInput = state.controlMode && state.available
    val shortcutOpen = canSendInput && modifiers != 0
    val showRecovery = state.ended
    val showReturnToMacs = showRecovery && state.retryLabel == null
    val size = LocalWindowInfo.current.containerDpSize
    val landscape = size.width > size.height
    val shortLandscape = size.isShortLandscape
    val root = LocalView.current.rootView
    var imeVisible by remember(root) { mutableStateOf(false) }
    DisposableEffect(root) {
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            imeVisible = ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        root.viewTreeObserver.addOnGlobalLayoutListener(listener)
        onDispose { if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
    }
    fun finishShortcut(restore: Boolean) {
        modifiers = 0
        if (restore && restoreKeyboard) keyboard?.showKeyboard()
        restoreKeyboard = false
    }
    LaunchedEffect(canSendInput) {
        if (!canSendInput) finishShortcut(restore = false)
    }
    LaunchedEffect(keyboard, canSendInput) {
        if (canSendInput) keyboard?.requestFocus()
    }
    LaunchedEffect(state.videoReady) {
        if (!state.videoReady) more = false
    }
    val sendKey: (SpecialKey) -> Unit = { key ->
        if (actions.key(key, modifiers) && modifiers != 0) finishShortcut(restore = true)
    }
    val sendShortcutKey: (SpecialKey) -> Unit = { key -> if (modifiers != 0) sendKey(key) }
    val keyBar: @Composable () -> Unit = {
        RemoteKeyBar(state.available, modifiers, toggleModifier = { mask ->
            val selected = modifiers xor mask
            if (selected == 0) {
                finishShortcut(restore = true)
            } else {
                if (modifiers == 0) {
                    restoreKeyboard = keyboard?.isKeyboardVisible() == true
                    keyboard?.hideKeyboard()
                }
                modifiers = selected
            }
        }, onKey = sendKey)
    }
    BackHandler {
        when {
            shortcutOpen -> finishShortcut(restore = true)
            state.fullscreen -> actions.fullscreen(false)
            else -> actions.back()
        }
    }
    val keepScreenOn = if (state.videoReady) Modifier.keepScreenOn() else Modifier
    BoxWithConstraints(Modifier.fillMaxSize().then(keepScreenOn)) {
        val screenWidth = maxWidth
        val keyboardOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0 || imeVisible
        // キーボードで映像領域が縮んでも、入力欄のフォーカスを維持する。
        if (keyboard != null) AndroidView(factory = { keyboard }, modifier = Modifier.size(1.dp))
        Scaffold(modifier = Modifier.imePadding(),
            contentWindowInsets = if (state.fullscreen) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
            containerColor = if (state.fullscreen) Color.Black else MaterialTheme.colorScheme.background,
            topBar = {
            if (!state.fullscreen && !landscape && !keyboardOpen && !shortcutOpen) TopAppBar(title = {
                Column {
                    Text(state.title.ifEmpty { state.hostName }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.subtitle.isNotEmpty()) Text(state.subtitle, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.videoReady && !state.controlMode) Text(stringResource(R.string.view_only_status),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }, navigationIcon = {
                IconButton(onClick = actions.back) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                }
            })
        }, bottomBar = {
            if (!showRecovery && (!state.fullscreen || (state.controlMode && (keyboardOpen || shortcutOpen)))) Column(
                Modifier.navigationBarsPadding().then(if (state.fullscreen) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier)) {
                if (state.controlMode) {
                    if (!landscape && !keyboardOpen && !shortcutOpen) Text(stringResource(if (state.trackpadEnabled) R.string.trackpad_mode else R.string.direct_touch_mode),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!landscape || !keyboardOpen) keyBar()
                }
                if (!landscape && shortcutOpen && !keyboardOpen) {
                    ShortcutKeyboard(landscape = false, onKey = sendShortcutKey)
                }
                if (!state.fullscreen && !landscape && !shortcutOpen) {
                    if (LocalDensity.current.fontScale >= 1.5f && screenWidth < 480.dp) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth()) {
                                RemoteTextButton(R.string.applications, state.videoReady, actions.applications, Modifier.weight(1f))
                                if (state.controlMode) RemoteTextButton(R.string.keyboard, state.available, actions.keyboard, Modifier.weight(1f))
                                else RemoteTextButton(R.string.more, state.videoReady, { more = true }, Modifier.weight(1f))
                            }
                            if (state.controlMode) Row(Modifier.fillMaxWidth()) {
                                RemoteTextButton(R.string.trackpad, state.trackpadAvailable, actions.trackpad, Modifier.weight(1f))
                                RemoteTextButton(R.string.more, state.videoReady, { more = true }, Modifier.weight(1f))
                            }
                        }
                    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        RemoteShareButtons(state, actions, Modifier.weight(1f))
                        RemoteToolbarButton(R.drawable.ic_more, R.string.more, state.videoReady, { more = true }, Modifier.weight(1f))
                    }
                }
            }
        }) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
              Box(Modifier.weight(1f).fillMaxHeight().background(if (showRecovery) MaterialTheme.colorScheme.surface else Color.Black)) {
                if (viewport != null && !showRecovery) VideoSurface(renderer, viewport, Modifier.fillMaxSize())
                if (!state.videoReady) Column(Modifier.align(Alignment.Center).padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    val statusColor = if (showRecovery) MaterialTheme.colorScheme.onSurface else Color.White
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(state.status), style = MaterialTheme.typography.bodyMedium, color = statusColor)
                        if (state.textDeliveryUnconfirmed && state.status != R.string.text_delivery_unconfirmed) {
                            Text(stringResource(R.string.text_delivery_unconfirmed), style = MaterialTheme.typography.bodyMedium, color = statusColor)
                        }
                    }
                    state.retryLabel?.let { label ->
                        if (state.controlMode && state.status == R.string.mac_accessibility_required) {
                            Button(onClick = actions.retryViewing, modifier = Modifier.padding(top = 8.dp)) {
                                Text(stringResource(R.string.retry_view_only))
                            }
                            TextButton(onClick = actions.retry) {
                                Text(stringResource(R.string.retry_control))
                            }
                        } else if (state.status == R.string.local_network_connection_failed) {
                            Button(onClick = actions.openNetworkSettings, modifier = Modifier.padding(top = 8.dp)) {
                                Text(stringResource(R.string.open_app_settings))
                            }
                            TextButton(onClick = actions.retry) {
                                Text(stringResource(label))
                            }
                        } else {
                            Button(onClick = actions.retry, modifier = Modifier.padding(top = 8.dp)) {
                                Text(stringResource(label))
                            }
                        }
                    }
                    if (showReturnToMacs) Button(onClick = actions.close, modifier = Modifier.padding(top = 8.dp)) {
                        Text(stringResource(R.string.return_to_macs))
                    }
                }
                if (canSendInput && keyboardOpen && !shortcutOpen) keyboard?.previewText?.let { text ->
                    Text(
                        text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.inverseOnSurface,
                        maxLines = 1, softWrap = false, overflow = TextOverflow.StartEllipsis, textDecoration = TextDecoration.Underline,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                            .background(MaterialTheme.colorScheme.inverseSurface, MaterialTheme.shapes.small)
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }
                if (state.fullscreen && !keyboardOpen && !shortcutOpen) Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout))) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.controlMode && !showRecovery) IconButton(onClick = actions.keyboard, enabled = state.available) {
                            Icon(painterResource(R.drawable.ic_keyboard), contentDescription = stringResource(R.string.keyboard))
                        }
                        TextButton(onClick = { actions.fullscreen(false) }) { Text(stringResource(R.string.exit_fullscreen)) }
                    }
                }
              }
              if (landscape && shortcutOpen && !keyboardOpen) {
                  val direction = LocalLayoutDirection.current
                  val width = screenWidth - padding.calculateLeftPadding(direction) - padding.calculateRightPadding(direction)
                  ShortcutKeyboard(landscape = true, onKey = sendShortcutKey,
                      modifier = Modifier.width((width * 0.6f).coerceIn(0.dp, 420.dp)).align(Alignment.CenterVertically))
              } else if (landscape && state.fullscreen && keyboardOpen && state.controlMode && !showRecovery) {
                  Box(Modifier.width((screenWidth * 0.3f).coerceAtMost(200.dp)).fillMaxHeight()
                      .background(MaterialTheme.colorScheme.surface).navigationBarsPadding(), contentAlignment = Alignment.Center) {
                      keyBar()
                  }
              } else if (landscape && !state.fullscreen && !shortcutOpen && !showReturnToMacs) {
                  if (keyboardOpen && state.controlMode && !showRecovery) {
                      BoxWithConstraints(Modifier.width((screenWidth * 0.4f).coerceAtMost(280.dp)).fillMaxHeight()) {
                          val toolbar: @Composable (Modifier) -> Unit = { modifier ->
                              Row(modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                                  RemoteToolbarButton(R.drawable.ic_arrow_back, R.string.back, true, actions.back, Modifier, iconOnly = true)
                                  RemoteShareButtons(state, actions, Modifier, iconOnly = true)
                                  RemoteToolbarButton(R.drawable.ic_more, R.string.more, state.videoReady, { more = true }, Modifier, iconOnly = true)
                              }
                          }
                          if (maxHeight < 96.dp) {
                              Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                                  toolbar(Modifier.weight(1f))
                                  Box(Modifier.weight(1.5f)) { keyBar() }
                              }
                          } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                              toolbar(Modifier.fillMaxWidth())
                              keyBar()
                          }
                      }
                  } else BoxWithConstraints(Modifier.fillMaxHeight()) {
                      val lineHeight = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() }
                      val labeledButtonHeight = maxOf(48.dp, 32.dp + lineHeight)
                      val requiredHeight = if (showRecovery) labeledButtonHeight else labeledButtonHeight * 2
                      if (maxHeight < requiredHeight) {
                          Row(Modifier.widthIn(max = maxOf(96.dp, maxWidth / 2)).align(Alignment.CenterEnd),
                              verticalAlignment = Alignment.CenterVertically) {
                              RemoteToolbarButton(R.drawable.ic_arrow_back, R.string.back, true, actions.back, Modifier, iconOnly = true)
                              if (!showRecovery) {
                                  Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) {
                                      RemoteShareButtons(state, actions, Modifier, iconOnly = true)
                                  }
                                  RemoteToolbarButton(R.drawable.ic_more, R.string.more, state.videoReady, { more = true }, Modifier, iconOnly = true)
                              }
                          }
                      } else Column(Modifier.width(92.dp).fillMaxHeight()) {
                          Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                              horizontalAlignment = Alignment.CenterHorizontally) {
                              if (state.videoReady && !state.controlMode) Text(stringResource(R.string.view_only_status),
                                  modifier = Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
                                  color = MaterialTheme.colorScheme.onSurfaceVariant)
                              RemoteToolbarButton(R.drawable.ic_arrow_back, R.string.back, true, actions.back, Modifier.fillMaxWidth())
                              if (!showRecovery) RemoteShareButtons(state, actions, Modifier.fillMaxWidth())
                          }
                          if (!showRecovery) {
                              RemoteToolbarButton(R.drawable.ic_more, R.string.more, state.videoReady, { more = true }, Modifier.fillMaxWidth())
                          }
                      }
                  }
              }
            }
        }
    }
    if (more && state.videoReady) ModalBottomSheet(onDismissRequest = { more = false }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp).padding(horizontal = 24.dp)) {
            item { Text(stringResource(R.string.more), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 8.dp)) }
            item { MoreAction(R.string.change_target, state.videoReady) { more = false; actions.target() } }
            item { MoreAction(R.string.zoom_in, state.zoomAvailable) { actions.zoom(1) } }
            item { MoreAction(R.string.zoom_out, state.zoomAvailable) { actions.zoom(-1) } }
            item { MoreAction(R.string.zoom_reset, state.zoomAvailable) { actions.zoom(0) } }
            if (state.controlMode) {
                item { MoreAction(R.string.trackpad_sensitivity, state.trackpadEnabled && state.trackpadAvailable) { more = false; actions.editTrackpadSettings() } }
                item { MoreAction(R.string.clipboard_send, state.clipboardAvailable) { more = false; actions.sendClipboard() } }
                item { MoreAction(R.string.clipboard_receive, state.clipboardAvailable) { more = false; actions.receiveClipboard() } }
                item { MoreSwitch(R.string.clipboard_automatic, state.automaticClipboard, state.available, actions.automaticClipboard) }
                if (state.windowSelected) item {
                    MoreSwitch(R.string.resize_window_automatically, state.resizeWindow, state.available, actions.resizeWindow)
                }
            }
            item { MoreAction(R.string.statistics_title, state.videoReady) { more = false; actions.statistics() } }
            item { MoreAction(R.string.fullscreen, state.videoReady) { more = false; actions.fullscreen(true) } }
            item { MoreAction(R.string.close_screen, true) { more = false; actions.close() } }
        }
    }
    val dialogModifier = if (shortLandscape) Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth() else Modifier
    val dialogProperties = DialogProperties(usePlatformDefaultWidth = !shortLandscape)
    if (state.choosingTarget) AlertDialog(onDismissRequest = actions.dismissTarget,
        title = { Text(stringResource(R.string.change_target)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MoreAction(R.string.open_desktop, true) { actions.chooseTarget(TargetOption.DESKTOP) }
                MoreAction(R.string.select_screen, true) { actions.chooseTarget(TargetOption.DISPLAY) }
                if (state.windowSelected) {
                    MoreAction(R.string.show_current_application, true) { actions.chooseTarget(TargetOption.CURRENT_APPLICATION) }
                }
                MoreAction(R.string.select_whole_application, true) { actions.chooseTarget(TargetOption.APPLICATIONS) }
            }
        }, confirmButton = { TextButton(onClick = actions.dismissTarget) { Text(stringResource(R.string.cancel)) } },
        modifier = dialogModifier,
        properties = dialogProperties)
    state.displayPicker?.let { picker ->
        AlertDialog(onDismissRequest = actions.dismissDisplays, title = { Text(stringResource(R.string.select_screen)) },
            text = {
                when (picker) {
                    is DisplayPicker.Loading -> Text(stringResource(R.string.screen_list_waiting), Modifier.verticalScroll(rememberScrollState()))
                    DisplayPicker.Unavailable -> Text(stringResource(R.string.screen_list_unavailable), Modifier.verticalScroll(rememberScrollState()))
                    is DisplayPicker.Ready -> LazyColumn(Modifier.heightIn(max = 400.dp)) {
                        if (picker.displays.isEmpty()) item { Text(stringResource(R.string.no_available_screens)) }
                        itemsIndexed(picker.displays) { index, display ->
                            TextButton(onClick = { actions.chooseDisplay(display) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.screen_option, index + 1, display.name, display.width, display.height),
                                    modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (picker == DisplayPicker.Unavailable) TextButton(onClick = actions.reloadDisplays) {
                    Text(stringResource(R.string.retry_capture_catalog))
                }
            },
            dismissButton = { TextButton(onClick = actions.dismissDisplays) { Text(stringResource(R.string.cancel)) } },
            modifier = dialogModifier,
            properties = dialogProperties)
    }
    state.statisticsMessage?.let { message ->
        val title = stringResource(R.string.statistics_title)
        val close = stringResource(R.string.close_dialog)
        AlertDialog(onDismissRequest = actions.dismissStatistics,
            title = {
                if (shortLandscape) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f))
                        TextButton(onClick = actions.dismissStatistics) { Text(close) }
                    }
                } else Text(title)
            },
            text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                if (!shortLandscape) TextButton(onClick = actions.dismissStatistics) { Text(close) }
            },
            modifier = dialogModifier,
            properties = dialogProperties)
    }
    state.trackpadSettings?.let { settings ->
        val cursor = remember(settings) { SliderState(value = settings.cursor.toFloat(), trackRange = 50f..200f) }
        val scroll = remember(settings) { SliderState(value = settings.scroll.toFloat(), trackRange = 50f..200f) }
        AlertDialog(onDismissRequest = actions.dismissTrackpadSettings, title = { Text(stringResource(R.string.trackpad_sensitivity)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column {
                        Text(stringResource(R.string.trackpad_cursor_speed, cursor.value.toInt()))
                        Slider(state = cursor, onValueChange = { cursor.value = it })
                    }
                    Column {
                        Text(stringResource(R.string.trackpad_scroll_speed, scroll.value.toInt()))
                        Slider(state = scroll, onValueChange = { scroll.value = it })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actions.saveTrackpadSettings(TrackpadSettings.Values(cursor.value.toInt(), scroll.value.toInt())) }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = actions.dismissTrackpadSettings) { Text(stringResource(R.string.cancel)) } },
            modifier = dialogModifier,
            properties = dialogProperties)
    }
}

@Composable
private fun RemoteTextButton(label: Int, enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    TextButton(onClick = onClick, enabled = enabled, modifier = modifier,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun RemoteShareButtons(state: RemoteScreenState, actions: RemoteScreenActions, modifier: Modifier, iconOnly: Boolean = false) {
    RemoteToolbarButton(R.drawable.ic_apps, R.string.applications, state.videoReady, actions.applications, modifier, iconOnly)
    if (state.controlMode) {
        RemoteToolbarButton(R.drawable.ic_keyboard, R.string.keyboard, state.available, actions.keyboard, modifier, iconOnly)
        RemoteToolbarButton(R.drawable.ic_trackpad, R.string.trackpad, state.trackpadAvailable, actions.trackpad, modifier, iconOnly)
    }
}

@Composable
private fun RemoteToolbarButton(icon: Int, label: Int, enabled: Boolean, onClick: () -> Unit, modifier: Modifier, iconOnly: Boolean = false) {
    if (iconOnly) {
        IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(48.dp)) {
            Icon(painterResource(icon), contentDescription = stringResource(label))
        }
        return
    }
    TextButton(onClick = onClick, enabled = enabled, modifier = modifier,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(painterResource(icon), contentDescription = null)
            Text(stringResource(label), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun MoreSwitch(label: Int, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
        .heightIn(min = 48.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun MoreAction(label: Int, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(label), modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun RemoteKeyBar(available: Boolean, modifiers: Int, toggleModifier: (Int) -> Unit, onKey: (SpecialKey) -> Unit) {
    val modifierKeys = listOf(Triple("⌘", R.string.modifier_command, 1), Triple("⌥", R.string.modifier_option, 2),
        Triple("Ctrl", R.string.modifier_control, 4), Triple("⇧", R.string.modifier_shift, 8))
    val keys = listOf("Enter" to SpecialKey.ENTER, "Backspace" to SpecialKey.BACKSPACE, "Delete" to SpecialKey.DELETE) +
        (1..12).map { "F$it" to SpecialKey.valueOf("F$it") } +
        listOf("Home" to SpecialKey.HOME, "End" to SpecialKey.END, "PgUp" to SpecialKey.PAGEUP, "PgDn" to SpecialKey.PAGEDOWN)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf("Esc" to SpecialKey.ESCAPE, "Tab" to SpecialKey.TAB).forEach { (label, key) ->
            AssistChip(onClick = { onKey(key) }, label = { Text(label) }, enabled = available)
        }
        modifierKeys.forEach { (label, description, mask) ->
            val accessibleName = stringResource(description)
            FilterChip(selected = modifiers and mask != 0, onClick = { toggleModifier(mask) }, enabled = available,
                label = { Text(label) }, modifier = Modifier.padding(horizontal = 1.dp).semantics { contentDescription = accessibleName })
        }
        listOf("↑" to SpecialKey.UP, "←" to SpecialKey.LEFT, "↓" to SpecialKey.DOWN, "→" to SpecialKey.RIGHT).forEach { (label, key) ->
            AssistChip(onClick = { onKey(key) }, label = { Text(label) }, enabled = available)
        }
        keys.forEach { (label, key) ->
            AssistChip(onClick = { onKey(key) }, label = { Text(label) }, enabled = available)
        }
    }
}

private val shortcutRows = listOf(
    "1234567890".map { it.toString() to SpecialKey.valueOf("DIGIT$it") },
    "QWERTYUIOP".map { it.toString() to SpecialKey.valueOf(it.toString()) },
    "ASDFGHJKL".map { it.toString() to SpecialKey.valueOf(it.toString()) } + (";" to SpecialKey.SEMICOLON),
    "ZXCVBNM".map { it.toString() to SpecialKey.valueOf(it.toString()) } +
        listOf("," to SpecialKey.COMMA, "." to SpecialKey.PERIOD, "/" to SpecialKey.SLASH),
    listOf("`" to SpecialKey.GRAVE, "-" to SpecialKey.MINUS, "=" to SpecialKey.EQUAL, "Space" to SpecialKey.SPACE,
        "[" to SpecialKey.LEFTBRACKET, "]" to SpecialKey.RIGHTBRACKET, "\\" to SpecialKey.BACKSLASH, "'" to SpecialKey.APOSTROPHE),
)

@Composable
private fun ShortcutKeyboard(landscape: Boolean, onKey: (SpecialKey) -> Unit, modifier: Modifier = Modifier) {
    val padding = 4.dp
    val spacing = 2.dp
    BoxWithConstraints(modifier.fillMaxWidth().heightIn(max = if (landscape) 216.dp else 256.dp)) {
        val keyHeight = if (landscape) {
            ((maxHeight - padding * 2 - spacing * (shortcutRows.size - 1)) / shortcutRows.size).coerceIn(32.dp, 40.dp)
        } else 48.dp
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
            .verticalScroll(rememberScrollState()).padding(padding), verticalArrangement = Arrangement.spacedBy(spacing)) {
            for (keys in shortcutRows) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    for ((label, key) in keys) {
                        FilledTonalButton(onClick = { onKey(key) }, shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(0.dp),
                            modifier = Modifier.weight(if (key == SpecialKey.SPACE) 4f else 1f).height(keyHeight)) {
                            Text(label, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
