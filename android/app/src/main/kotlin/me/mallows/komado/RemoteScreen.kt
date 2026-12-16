package me.mallows.komado

import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.draggable2D
import androidx.compose.foundation.gestures.rememberDraggable2DState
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
    var recoveryAction by mutableStateOf<RecoveryAction?>(null)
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
    val recover: (RecoveryAction) -> Unit,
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
    val showReturnToMacs = state.recoveryAction == RecoveryAction.RETURN_TO_MACS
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
        val density = LocalDensity.current
        val imeHeight = WindowInsets.ime.getBottom(density)
        val keyboardOpen = imeHeight > 0 || imeVisible
        val inputVisible = keyboardOpen || shortcutOpen
        val hideStatus = landscape && canSendInput && keyboardOpen
        val sideKeys = hideStatus && !shortcutOpen && maxHeight - with(density) { imeHeight.toDp() } < 80.dp
        if (state.fullscreen || hideStatus) {
            val bars = if (state.fullscreen) WindowInsetsCompat.Type.systemBars() else WindowInsetsCompat.Type.statusBars()
            HideSystemBars(bars, keyboardOpen)
        }
        if (keyboard != null) AndroidView(factory = { keyboard }, modifier = Modifier.size(1.dp))
        Scaffold(modifier = Modifier.imePadding(),
            contentWindowInsets = if (state.fullscreen) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
            containerColor = if (state.fullscreen) Color.Black else MaterialTheme.colorScheme.background,
            topBar = {
            if (!state.fullscreen && !landscape && !inputVisible) TopAppBar(title = {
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
            if (!showRecovery && (!state.fullscreen || (state.controlMode && inputVisible))) Column(
                Modifier.navigationBarsPadding().then(if (state.fullscreen) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier)) {
                if (state.controlMode && !sideKeys) {
                    if (!landscape && !inputVisible) Text(stringResource(if (state.trackpadEnabled) R.string.trackpad_mode else R.string.direct_touch_mode),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (landscape && keyboardOpen && !state.fullscreen && !shortcutOpen && screenWidth >= 600.dp) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) { keyBar() }
                            VerticalDivider(Modifier.height(28.dp))
                            CompactToolbar(state, actions, { more = true }, Modifier.width(240.dp))
                        }
                    } else keyBar()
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
                if (viewport != null && !showRecovery) VideoSurface(renderer, viewport, Modifier.fillMaxSize(), inputVisible)
                if (!state.videoReady) ConnectionStatus(state, actions.recover, Modifier.align(Alignment.Center))
                if (canSendInput && keyboardOpen && !shortcutOpen) keyboard?.previewText?.let { text ->
                    Text(
                        text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.inverseOnSurface,
                        maxLines = 1, softWrap = false, overflow = TextOverflow.StartEllipsis, textDecoration = TextDecoration.Underline,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                            .background(MaterialTheme.colorScheme.inverseSurface, MaterialTheme.shapes.small)
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }
                if (state.fullscreen) FullscreenControls(state, actions, hidden = inputVisible)
              }
              if (sideKeys) {
                  Box(Modifier.width(minOf(320.dp, screenWidth * 2 / 3)).align(Alignment.CenterVertically)) { keyBar() }
              } else if (landscape && shortcutOpen && !keyboardOpen) {
                  val direction = LocalLayoutDirection.current
                  val width = screenWidth - padding.calculateLeftPadding(direction) - padding.calculateRightPadding(direction)
                  ShortcutKeyboard(landscape = true, onKey = sendShortcutKey,
                      modifier = Modifier.width((width * 0.6f).coerceIn(0.dp, 420.dp)).align(Alignment.CenterVertically))
              } else if (landscape && !state.fullscreen && !showReturnToMacs && !inputVisible) {
                  BoxWithConstraints(Modifier.fillMaxHeight()) {
                      val lineHeight = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() }
                      val labeledButtonHeight = maxOf(48.dp, 32.dp + lineHeight)
                      val requiredHeight = if (showRecovery) labeledButtonHeight else labeledButtonHeight * 2
                      if (maxHeight < requiredHeight) {
                          CompactToolbar(state, actions, { more = true },
                              Modifier.widthIn(max = maxOf(96.dp, maxWidth / 2)).align(Alignment.CenterEnd))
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
            item { MoreAction(R.string.fullscreen, state.videoReady) { more = false; actions.fullscreen(true) } }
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
private fun FullscreenControls(state: RemoteScreenState, actions: RemoteScreenActions, hidden: Boolean) {
    var horizontalBias by remember { mutableFloatStateOf(1f) }
    var verticalBias by remember { mutableFloatStateOf(-1f) }
    if (hidden) return
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(
        WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    )) {
        var size by remember { mutableStateOf(IntSize.Zero) }
        val drag = rememberDraggable2DState { delta ->
            val width = constraints.maxWidth - size.width
            val height = constraints.maxHeight - size.height
            if (width > 0) horizontalBias = (horizontalBias + 2 * delta.x / width).coerceIn(-1f, 1f)
            if (height > 0) verticalBias = (verticalBias + 2 * delta.y / height).coerceIn(-1f, 1f)
        }
        Surface(
            modifier = Modifier.align(BiasAbsoluteAlignment(horizontalBias, verticalBias))
                .onSizeChanged { size = it }.draggable2D(drag),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { verticalBias = if (verticalBias < 0) 1f else -1f }) {
                    Icon(painterResource(R.drawable.ic_drag_indicator),
                        contentDescription = stringResource(if (verticalBias < 0) R.string.move_controls_down else R.string.move_controls_up))
                }
                if (state.controlMode && !state.ended) IconButton(onClick = actions.keyboard, enabled = state.available) {
                    Icon(painterResource(R.drawable.ic_keyboard), contentDescription = stringResource(R.string.keyboard))
                }
                TextButton(onClick = { actions.fullscreen(false) }) { Text(stringResource(R.string.exit_fullscreen)) }
            }
        }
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
private fun HideSystemBars(bars: Int, keyboardOpen: Boolean) {
    val window = LocalActivity.current?.window ?: return
    val controller = remember(window) { WindowCompat.getInsetsController(window, window.decorView) }
    DisposableEffect(controller, bars) {
        val behavior = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            controller.show(bars)
            controller.systemBarsBehavior = behavior
        }
    }
    // Android 8ではIMEの表示で全画面の指定が解除される。
    LaunchedEffect(controller, bars, keyboardOpen) { controller.hide(bars) }
}

@Composable
private fun CompactToolbar(state: RemoteScreenState, actions: RemoteScreenActions, showMore: () -> Unit, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        RemoteToolbarButton(R.drawable.ic_arrow_back, R.string.back, true, actions.back, Modifier, iconOnly = true)
        if (!state.ended) {
            Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) {
                RemoteShareButtons(state, actions, Modifier, iconOnly = true)
            }
            RemoteToolbarButton(R.drawable.ic_more, R.string.more, state.videoReady, showMore, Modifier, iconOnly = true)
        }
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
        Triple("Ctrl", R.string.modifier_control, 4), Triple("Shift", R.string.modifier_shift, 8))
    val keys = listOf("↑" to SpecialKey.UP, "←" to SpecialKey.LEFT, "↓" to SpecialKey.DOWN, "→" to SpecialKey.RIGHT,
        "Enter" to SpecialKey.ENTER, "Backspace" to SpecialKey.BACKSPACE, "Delete" to SpecialKey.DELETE) +
        (1..12).map { "F$it" to SpecialKey.valueOf("F$it") } +
        listOf("Home" to SpecialKey.HOME, "End" to SpecialKey.END, "PgUp" to SpecialKey.PAGEUP, "PgDn" to SpecialKey.PAGEDOWN)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        val gap = 4.dp
        val keyWidth = with(LocalDensity.current) {
            val spacing = gap.roundToPx()
            val total = constraints.maxWidth + spacing
            val columns = (total / (48.dp.roundToPx() + spacing)).coerceAtLeast(1)
            (total / columns - spacing).toDp()
        }
        val keySize = Modifier.widthIn(min = keyWidth)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(gap)) {
            listOf("Esc" to SpecialKey.ESCAPE, "Tab" to SpecialKey.TAB).forEach { (label, key) ->
                RemoteKey(label, available, keySize) { onKey(key) }
            }
            modifierKeys.forEach { (label, description, mask) ->
                val accessibleName = stringResource(description)
                val active = modifiers and mask != 0
                RemoteKey(label, available, keySize.semantics { contentDescription = accessibleName; selected = active }, active) {
                    toggleModifier(mask)
                }
            }
            keys.forEach { (label, key) ->
                RemoteKey(label, available, keySize.symbolKeyDescription(key)) { onKey(key) }
            }
        }
    }
}

@Composable
private fun RemoteKey(label: String, enabled: Boolean, modifier: Modifier, active: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick, enabled = enabled, modifier = modifier,
        shape = MaterialTheme.shapes.small,
        contentPadding = PaddingValues(horizontal = 6.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (active) colors.primaryContainer else Color.Transparent,
            contentColor = if (active) colors.onPrimaryContainer else colors.onSurface,
        ),
    ) {
        Text(label, style = if (label.length == 1) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Modifier.symbolKeyDescription(key: SpecialKey): Modifier {
    val name = when (key) {
        SpecialKey.UP -> R.string.key_up
        SpecialKey.LEFT -> R.string.key_left
        SpecialKey.DOWN -> R.string.key_down
        SpecialKey.RIGHT -> R.string.key_right
        SpecialKey.SEMICOLON -> R.string.key_semicolon
        SpecialKey.COMMA -> R.string.key_comma
        SpecialKey.PERIOD -> R.string.key_period
        SpecialKey.SLASH -> R.string.key_slash
        SpecialKey.GRAVE -> R.string.key_grave
        SpecialKey.MINUS -> R.string.key_minus
        SpecialKey.EQUAL -> R.string.key_equal
        SpecialKey.LEFTBRACKET -> R.string.key_leftbracket
        SpecialKey.RIGHTBRACKET -> R.string.key_rightbracket
        SpecialKey.BACKSLASH -> R.string.key_backslash
        SpecialKey.APOSTROPHE -> R.string.key_apostrophe
        else -> return this
    }
    val description = stringResource(name)
    return semantics { contentDescription = description }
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
                            modifier = Modifier.weight(if (key == SpecialKey.SPACE) 4f else 1f).height(keyHeight)
                                .symbolKeyDescription(key)) {
                            Text(label, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
