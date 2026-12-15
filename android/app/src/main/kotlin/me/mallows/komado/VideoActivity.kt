package me.mallows.komado

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import me.mallows.komado.network.DeviceAuthenticationRejected
import me.mallows.komado.network.HostCatalogUnavailableException
import me.mallows.komado.network.HostPermissionException
import me.mallows.komado.network.HostSessionEndedException
import me.mallows.komado.network.HostSessionInactiveException
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.HostSessionEndReason
import me.mallows.komado.protocol.InputBlocked
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SignalMessageCodec
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowSize
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.KeyboardPreview
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerScroll
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import me.mallows.komado.protocol.ClipboardOperation
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.math.roundToInt

class VideoActivity : ComponentActivity() {
    private val remote = RemoteScreenState()
    private val executor = Executors.newSingleThreadExecutor()
    private val switchExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile private var active = true
    private var connection: AuthenticatedHostConnection? = null
    private var media: AndroidMediaSession? = null
    private var renderer: RemoteVideoRenderer? = null
    private class ApplicationPickerState(val target: Picker.Applications, applications: List<ApplicationInfo>?) {
        val launchable get() = target.returnTo is Picker
        var applications by mutableStateOf(applications)
        val icons = mutableStateMapOf<Long, Bitmap>()
        val requestedIcons = mutableSetOf<Long>()
        val cancelled = AtomicBoolean(false)
        var loading by mutableStateOf(false)
    }
    private var applicationPicker: ApplicationPickerState? = null
    private var streamingApplicationPicker by mutableStateOf<ApplicationPickerState?>(null)
    private class WindowPickerState(initial: List<WindowInfo>) {
        val icons = mutableStateMapOf<Long, Bitmap>()
        var windows by mutableStateOf(initial)
        var loading by mutableStateOf(false)
    }
    private var windowPicker: WindowPickerState? = null
    private var windowQuery by mutableStateOf("")
    private var showingApplicationPicker = false
    private var windowWatch: AuthenticatedHostConnection.WindowWatch? = null
    private var statisticsGeneration = 0
    private var statisticsTimeout: Runnable? = null
    private var statisticsRefresh: Runnable? = null
    private var viewport: VideoViewportState? = null
    private var captureRevision: Long? = null
    private val controlSequence = ControlSequence()
    private val tapMapper = TapClickMapper(controlSequence)
    private val textMapper = CommittedTextMapper(controlSequence)
    private var controlMode = false
    private var keyboard: RemoteKeyboardView? = null
    private val trackpadSettings by lazy { TrackpadSettings(applicationContext) }
    private var trackpadEnabled: Boolean
        get() = remote.trackpadEnabled
        set(value) {
            remote.trackpadEnabled = value
            viewport?.setTrackpadMode(value)
        }
    private enum class ClipboardAction(val automatic: Boolean) {
        GET(false), PREPARE_SEND(false), SEND(false),
        AUTO_START(true), AUTO_POLL(true), AUTO_PREPARE(true), AUTO_SEND(true),
    }
    private var clipboardAction: ClipboardAction? = null
    private val manualClipboardPending get() = clipboardAction?.automatic == false
    private var clipboardRequestOnFocus: ClipboardAction? = null
    private var clipboardChangeGuard: ClipboardChangeGuard? = null
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var automaticWanted: Boolean
        get() = remote.automaticClipboard
        set(value) { remote.automaticClipboard = value }
    private var automaticStarted = false
    private var automaticEpoch = 0L
    private var automaticRequestEpoch = 0L
    private var automaticRequestTimestamp: Long? = null
    private var automaticState: AutomaticClipboardState? = null
    private var automaticListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private val automaticTick = Runnable { automaticStep() }
    private sealed interface Target
    private sealed interface Picker : Target {
        data class Windows(val notice: Int? = null, val failedWindow: WindowInfo? = null) : Picker
        class Applications(val returnTo: Target, val returnSize: WindowSize? = null) : Picker {
            var query by mutableStateOf("")
        }
    }
    private sealed interface Selection : Target {
        data object Main : Selection
        data class Display(val info: DisplayInfo) : Selection
        data class Application(val info: ApplicationInfo) : Selection
        data class Window(val info: WindowInfo, val viewOnly: Boolean = false) : Selection
    }
    private var recoveryTarget: Selection? = null
    private var sessionHost: Host? = null
    private val hostConnector by lazy { HostConnector(applicationContext) }
    private var mediaRequested = false
    private val retryConnection = Runnable { reconnect() }
    private val networkSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!active && remote.status == R.string.local_network_connection_failed && !needsLocalNetworkPermission()) {
            reopenConnection(controlMode)
        }
    }
    private enum class TargetPhase { STOPPING, OPENING, WAITING_FOR_FRAME, PICKING, RECONNECTING, SHARING }
    private data class TargetState(val target: Target, val size: WindowSize?, val phase: TargetPhase,
                                   val returnToApps: Boolean = false, val refreshingWindow: Boolean = false)
    @Volatile private var targetState: TargetState? = null
    private val selected get() = targetState?.target as? Selection
    private val switching get() = targetState?.phase == TargetPhase.STOPPING
    private val reconnecting get() = targetState?.phase == TargetPhase.RECONNECTING
    private val firstFrameShown get() = targetState?.phase == TargetPhase.SHARING
    private val resumableSelection: Selection?
        get() {
            val state = targetState ?: return null
            if (state.returnToApps) return null
            var target = state.target
            while (target is Picker.Applications) target = target.returnTo
            return target as? Selection
        }
    private val hasUnconfirmedText get() = remote.textDeliveryUnconfirmed || media?.hasUnconfirmedText() == true
    private val returningToApps get() = targetState?.returnToApps == true
    private var lastVideoTapSent = false
    private var firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
    private val resizeForLayout = object : Runnable {
        override fun run() {
            if (!active || !remote.controlMode || !remote.windowSelected || !remote.resizeWindow) return
            if (switching || !firstFrameShown || remote.choosingTarget || remote.displayPicker != null || streamingApplicationPicker != null ||
                manualClipboardPending || media?.hasUnconfirmedText() != false) {
                mainHandler.postDelayed(this, 500)
                return
            }
            (selected as? Selection.Window)?.let(::beginTargetSwitch)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        windowQuery = (savedInstanceState?.getString(WINDOW_QUERY) ?: intent.getStringExtra(WINDOW_QUERY)).orEmpty()
        controlMode = intent.getBooleanExtra(CONTROL_MODE, false)
        val host = runCatching { HostStore(applicationContext).load().firstOrNull { it.id == intent.getStringExtra(HOST_ID) } }.getOrNull()
        remote.hostName = host?.name.orEmpty()
        remote.controlMode = controlMode
        if (savedInstanceState != null) {
            active = false
            remote.ended = true
            sessionHost = host
            recoveryTarget = decodeRecoveryTarget(savedInstanceState.getByteArray(RECOVERY_TARGET),
                savedInstanceState.getBoolean(RECOVERY_VIEW_ONLY))
            remote.textDeliveryUnconfirmed = savedInstanceState.getBoolean(TEXT_DELIVERY_UNCONFIRMED)
            if (sessionHost != null) {
                remote.status = savedInstanceState.getInt(RECOVERY_STATUS, R.string.screen_closed)
                remote.retryLabel = savedInstanceState.getInt(RECOVERY_ACTION, R.string.retry_application_selection)
                    .takeUnless { it == 0 }
            } else remote.status = R.string.screen_failed
            renderRemoteScreen()
            return
        }
        try {
            val video = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    val current = targetState
                    if (!active || switching || current?.target !is Selection || current.returnToApps) return
                    viewport?.cancelGesture()
                    targetState = current.copy(phase = TargetPhase.SHARING)
                    mainHandler.removeCallbacks(retryConnection)
                    firstFrameDeadline.finish()
                    remote.status = R.string.screen_connected
                    updateControlAvailability()
                    if (current.phase == TargetPhase.RECONNECTING && remote.displayPicker is DisplayPicker.Loading) showDisplays()
                    if (current.phase != TargetPhase.SHARING && remote.statisticsMessage != null) startVideoStatistics()
                }
                override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                    if (!active || switching) return
                    viewport?.setFrameSize(width, height, rotation)
                    remote.zoomAvailable = width > 0 && height > 0 && rotation in listOf(0, 90, 180, 270)
                    if (trackpadEnabled && viewport?.supportsTrackpad() != true) {
                        trackpadEnabled = false
                        configureControlFeatures()
                    }
                    updateControlAvailability()
                }
            })
            renderer = video
            viewport = VideoViewportState(this)
            val sensitivity = trackpadSettings.load()
            viewport?.setTrackpadSensitivity(sensitivity.cursor, sensitivity.scroll)
            if (controlMode) viewport?.contentDescription = getString(R.string.video_control_initial_description)
            viewport?.onVideoTap = { x, y ->
                lastVideoTapSent = sendPointerClick(x, y, PointerClick.Button.LEFT)
            }
            viewport?.onVideoLongPress = { x, y -> sendPointerClick(x, y, PointerClick.Button.RIGHT) }
            viewport?.onMouseClick = { x, y, button -> sendPointerClick(x, y, button) }
            viewport?.onVideoDoubleTap = { x, y ->
                sendPointerClick(x, y, PointerClick.Button.LEFT,
                    count = if (lastVideoTapSent) 2 else 1)
                lastVideoTapSent = false
            }
            viewport?.onVideoScroll = { x, y, dx, dy ->
                if (active && remote.controlMode && firstFrameShown && dx.isFinite() && dy.isFinite()) {
                    val horizontal = (dx / resources.displayMetrics.density).roundToInt().coerceIn(-120, 120)
                    val vertical = (dy / resources.displayMetrics.density).roundToInt().coerceIn(-120, 120)
                    if (horizontal != 0 || vertical != 0) {
                        val location = viewport?.mapTap(x, y, captureRevision, tapMapper)
                        if (location != null) {
                            val scroll = PointerScroll(location.sequence, location.captureRevision, location.x, location.y, horizontal, vertical)
                            if (media?.sendScroll(scroll) != true) controlSendFailed()
                        }
                    }
                }
            }
        } catch (_: Exception) { active = false; remote.status = R.string.screen_failed }
        if (controlMode) {
            keyboard = RemoteKeyboardView(this, sendKey = ::sendRemoteKey, sendText = ::sendCommittedText,
                requestPreview = ::requestKeyboardPreview,
                onTextTooLarge = { Toast.makeText(this, R.string.text_input_too_large, Toast.LENGTH_SHORT).show() })
        }
        val recoveryData = intent.getByteArrayExtra(RECOVERY_TARGET)
        val recoveryTarget = decodeRecoveryTarget(recoveryData, intent.getBooleanExtra(RECOVERY_VIEW_ONLY, false))
        showingApplicationPicker = intent.getBooleanExtra(CHOOSE_APPLICATION, false) || (recoveryData != null && recoveryTarget == null)
        if (showingApplicationPicker) {
            setContent { SelectionTheme { ConnectingScreen(host?.name.orEmpty(), remote.status, onBack = { finish() }) } }
        } else renderRemoteScreen()
        if (host == null || !active) {
            stopSession(failed = true)
            return
        }
        sessionHost = host
        val target = recoveryTarget ?: if (showingApplicationPicker) Picker.Windows() else Selection.Main
        remote.windowSelected = target is Selection.Window
        targetState = TargetState(target, null, TargetPhase.OPENING)
        executor.execute {
            try {
                val (established, endpoint) = hostConnector.connect(host)
                val keep = synchronized(lock) {
                    if (!active) false else { connection = established; true }
                }
                if (!keep) { established.close(); return@execute }
                runCatching { HostStore(applicationContext).recordConnection(host, endpoint, System.currentTimeMillis()) }
                prepareTarget(established, target)
            } catch (error: Exception) {
                runOnUiThread {
                    if (!active) return@runOnUiThread
                    when {
                        error is HostSessionEndedException -> stopAfterFailure(error)
                        error.isConnectionFailure() -> stopAfterConnectionFailure(needsLocalNetworkPermission())
                        else -> stopAfterAuthenticationFailure(registrationError(error))
                    }
                }
            }
        }
    }

    private fun prepareTarget(established: AuthenticatedHostConnection, target: Target, size: WindowSize? = null) {
        if (!isCurrent(established)) return
        val request = targetState
        try {
            when (target) {
                Selection.Main -> startMedia(established, Selection.Main)
                is Selection.Display -> {
                    val display = established.listDisplays().firstOrNull { it.id == target.info.id }
                    if (display == null) return targetUnavailable(established)
                    startMedia(established, Selection.Display(display))
                }
                is Selection.Application -> {
                    if (target.info !in established.listApplications()) return targetUnavailable(established)
                    startMedia(established, target)
                }
                is Selection.Window -> {
                    if (!reconnecting) showProgress(R.string.window_list_waiting)
                    val windows = established.listWindows()
                    val window = windows.firstOrNull { it.isSameWindow(target.info) } ?: return targetUnavailable(established, windows)
                    startMedia(established, target.copy(info = window), size)
                }
                is Picker.Applications -> {
                    if (request?.target !== target) return
                    val launchable = target.returnTo is Picker
                    showProgress(if (launchable) R.string.launch_list_waiting else R.string.application_list_waiting)
                    val applications = try {
                        if (launchable) established.listLaunchableApplications() else established.listApplications()
                    } catch (_: HostCatalogUnavailableException) { null }
                    runOnUiThread {
                        if (isCurrent(established) && targetState === request) chooseApplication(established, applications, target)
                    }
                }
                is Picker.Windows -> {
                    showProgress(R.string.application_list_waiting)
                    val windows = established.listWindows()
                    runOnUiThread { if (isCurrent(established) && targetState === request) chooseWindows(established, windows, target) }
                }
            }
        } catch (error: Exception) {
            val message = when (target) {
                is Selection.Display -> R.string.screen_selection_failed
                is Selection.Window, is Picker.Windows -> R.string.window_selection_failed
                is Picker.Applications -> R.string.application_selection_failed
                Selection.Main, is Selection.Application -> null
            }
            signalingFailed(established, error, message)
        }
    }

    private fun targetUnavailable(established: AuthenticatedHostConnection, windows: List<WindowInfo>? = null) {
        val refreshed = windows ?: try { established.listWindows() } catch (_: HostCatalogUnavailableException) { null }
        runOnUiThread {
            if (!isCurrent(established)) return@runOnUiThread
            chooseWindows(established, refreshed, if (returningToApps) Picker.Windows() else pickerAfterUnavailable())
        }
    }

    private fun WindowInfo.isSameWindow(other: WindowInfo) =
        id == other.id && applicationId == other.applicationId && application == other.application

    private fun pickerAfterUnavailable(textUnconfirmed: Boolean = false): Picker.Windows {
        if (textUnconfirmed) return Picker.Windows(R.string.target_unavailable_text_unconfirmed)
        val window = (selected as? Selection.Window)?.takeIf(::canControl)?.info
        return Picker.Windows(R.string.target_unavailable, failedWindow = window)
    }

    private fun showTargetChoices() {
        if (active && !switching) remote.choosingTarget = true
    }

    private var pendingCaptureTarget: Target? = null
    private val refreshCapture = Runnable {
        val target = pendingCaptureTarget ?: return@Runnable
        beginTargetSwitch(target, captureRefresh = true)
    }

    private fun requestCaptureRefresh(target: Target) {
        pendingCaptureTarget = target
        viewport?.cancelGesture()
        captureRevision = null
        updateControlAvailability()
        mainHandler.removeCallbacks(refreshCapture)
        refreshCapture.run()
    }

    private fun beginTargetSwitch(target: Target, captureRefresh: Boolean = false) {
        if (!active || switching) return
        val current = synchronized(lock) { connection } ?: return
        if (media?.hasUnconfirmedText() != false ||
            (captureRefresh && (remote.choosingTarget || remote.displayPicker != null || streamingApplicationPicker != null))) {
            if (captureRefresh) mainHandler.postDelayed(refreshCapture, 500)
            else if (target is Selection.Window) mainHandler.postDelayed(resizeForLayout, 500)
            else Toast.makeText(this, R.string.switch_waiting_input, Toast.LENGTH_SHORT).show()
            return
        }
        mainHandler.removeCallbacks(refreshCapture)
        pendingCaptureTarget = null
        dismissStreamingApplications()
        val selectionChanged = target != selected
        val controlledWindow = target is Selection.Window && canControl(target)
        val refreshing = captureRefresh && controlledWindow && !selectionChanged
        val size = when {
            refreshing -> targetState?.size
            controlledWindow -> desiredWindowSize()
            else -> null
        }
        targetState = TargetState(target, size, TargetPhase.STOPPING, refreshingWindow = refreshing)
        pauseVideoStatistics()
        remote.choosingTarget = false
        remote.displayPicker = null
        captureRevision = null
        firstFrameDeadline.finish()
        viewport?.clearFrame()
        lastVideoTapSent = false
        if (selectionChanged) {
            setFullscreen(false)
            keyboard?.clearFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
            if (target !is Picker.Applications) {
                viewport?.resetZoom()
                trackpadEnabled = false
            }
        }
        mainHandler.removeCallbacks(resizeForLayout)
        suspendAutomaticClipboard()
        clipboardAction = null
        clipboardRequestOnFocus = null
        removeClipboardListener()
        updateControlAvailability()
        remote.status = if (target is Picker.Windows) R.string.returning_to_apps else R.string.switching_target
        switchExecutor.execute {
            try { current.requestMediaStop(refreshWindow = refreshing) } catch (error: Exception) { signalingFailed(current, error) }
        }
    }

    private fun desiredWindowSize(): WindowSize? {
        if (!remote.resizeWindow) return null
        val view = viewport ?: return null
        if (view.width !in 1..65_535 || view.height !in 1..65_535) return null
        return WindowSize(view.width, view.height)
    }

    private fun finishTargetSwitch(established: AuthenticatedHostConnection) {
        if (!isCurrent(established)) return
        val request = targetState?.takeIf { it.phase == TargetPhase.STOPPING } ?: return
        media?.close()
        media = null
        try { renderer?.reset() } catch (_: Exception) { stopSession(failed = true); return }
        targetState = request.copy(phase = TargetPhase.OPENING, refreshingWindow = false)
        remote.windowSelected = request.target is Selection.Window
        firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
        remote.zoomAvailable = false
        if (automaticWanted && hasWindowFocus()) beginAutomaticClipboard()
        executor.execute {
            if (request.refreshingWindow && request.target is Selection.Window) {
                startMedia(established, request.target, request.size, refreshing = true)
            } else prepareTarget(established, request.target, request.size)
        }
    }

    private fun showDisplays() {
        val established = synchronized(lock) { connection } ?: return
        val picker = DisplayPicker.Loading()
        remote.displayPicker = picker
        switchExecutor.execute {
            if (!isCurrent(established)) return@execute
            try {
                established.discardQueuedStreamingDisplayRequests()
                established.requestStreamingDisplays { displays ->
                    runOnUiThread {
                        if (isCurrent(established) && !switching && remote.displayPicker === picker) {
                            remote.displayPicker = if (displays == null) DisplayPicker.Unavailable else DisplayPicker.Ready(displays)
                        }
                    }
                }
            } catch (error: Exception) { signalingFailed(established, error) }
        }
    }

    private fun dismissDisplays() {
        remote.displayPicker = null
        val established = synchronized(lock) { connection } ?: return
        switchExecutor.execute { established.discardQueuedStreamingDisplayRequests() }
    }

    private fun showStreamingApplications() {
        val current = targetState ?: return
        val source = current.target as? Selection ?: return
        val picker = ApplicationPickerState(Picker.Applications(source, returnSize = current.size), null)
        keyboard?.hideKeyboard()
        streamingApplicationPicker = picker
        reloadStreamingApplications(picker)
    }

    private fun reloadStreamingApplications(picker: ApplicationPickerState) {
        val established = synchronized(lock) { connection } ?: return
        picker.loading = true
        picker.applications = null
        picker.icons.clear()
        picker.requestedIcons.clear()
        switchExecutor.execute {
            if (!isCurrent(established) || picker.cancelled.get()) return@execute
            try {
                established.discardQueuedStreamingApplicationRequests()
                established.requestStreamingApplications { applications ->
                    runOnUiThread {
                        if (isCurrent(established) && !switching && streamingApplicationPicker === picker) {
                            picker.applications = applications
                            picker.loading = false
                        }
                    }
                }
            } catch (error: Exception) { signalingFailed(established, error) }
        }
    }

    private fun dismissStreamingApplications() {
        val picker = streamingApplicationPicker ?: return
        picker.cancelled.set(true)
        streamingApplicationPicker = null
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        val established = synchronized(lock) { connection } ?: return
        switchExecutor.execute { established.discardQueuedStreamingApplicationRequests() }
    }

    @Composable
    private fun StreamingApplications(picker: ApplicationPickerState) {
        BackHandler { dismissStreamingApplications() }
        Box(Modifier.keepScreenOn()) {
            ApplicationSelectionScreen(
                hostName = sessionHost?.name.orEmpty(), applications = picker.applications,
                icons = picker.icons, loading = picker.loading, launchable = false, canLaunch = controlMode,
                query = picker.target.query, onQueryChange = { picker.target.query = it },
                onBack = ::dismissStreamingApplications, onRefresh = { reloadStreamingApplications(picker) },
                onLaunch = { beginTargetSwitch(Picker.Applications(returnTo = picker.target)) },
                onDesktop = {
                    if (selected == Selection.Main) dismissStreamingApplications()
                    else beginTargetSwitch(Selection.Main)
                },
                onApplication = {
                    val application = Selection.Application(it)
                    if (selected == application) dismissStreamingApplications()
                    else beginTargetSwitch(application)
                },
                onIcon = { application ->
                    val established = synchronized(lock) { connection }
                    if (established != null && picker.requestedIcons.add(application.id)) {
                        switchExecutor.execute {
                            if (!isCurrent(established) || picker.cancelled.get() || picker.loading) return@execute
                            try { established.requestStreamingApplicationIcon(application.id) }
                            catch (error: Exception) { signalingFailed(established, error) }
                        }
                    }
                },
            )
        }
    }

    private fun openSelection(established: AuthenticatedHostConnection, selection: Selection, restoreFrom: Picker.Applications? = null) {
        if (!isCurrent(established) || (!showingApplicationPicker && restoreFrom == null)) return
        if (applicationPicker != null && restoreFrom == null) {
            viewport?.resetZoom()
            trackpadEnabled = false
        }
        remote.textDeliveryUnconfirmed = false
        showRemoteView()
        remote.windowSelected = selection is Selection.Window
        val size = when {
            restoreFrom != null -> restoreFrom.returnSize
            selection is Selection.Window && canControl(selection) -> desiredWindowSize()
            else -> null
        }
        targetState = TargetState(selection, size, TargetPhase.OPENING)
        remote.status = R.string.screen_waiting
        executor.execute {
            if (selection is Selection.Application && restoreFrom == null) startMedia(established, selection)
            else prepareTarget(established, selection, size)
        }
    }

    private fun stopWindowWatch() {
        val watch = windowWatch ?: return
        windowWatch = null
        watch.stop()
    }

    private fun loadPicker(established: AuthenticatedHostConnection, target: Picker) {
        if (!isCurrent(established)) return
        val request = TargetState(target, null, TargetPhase.OPENING)
        targetState = request
        executor.execute { if (targetState === request) prepareTarget(established, target) }
    }

    private fun chooseWindows(established: AuthenticatedHostConnection, windows: List<WindowInfo>?, target: Picker.Windows) {
        clearSelection(target)
        applicationPicker?.cancelled?.set(true)
        applicationPicker = null
        stopWindowWatch()
        val picker = WindowPickerState(windows.orEmpty())
        windowPicker = picker
        showingApplicationPicker = true
        val retry: (() -> Unit)? = if (windows == null) {
            {
                if (windowPicker === picker) {
                    picker.loading = true
                    loadPicker(established, target)
                }
            }
        } else null
        setContent {
            SelectionTheme {
                BackHandler { finish() }
                val failedWindow = target.failedWindow?.let { failed -> picker.windows.firstOrNull { it.isSameWindow(failed) } }
                val notice = when {
                    retry != null -> target.notice.takeIf {
                        it == R.string.target_unavailable_text_unconfirmed || it == R.string.capture_failed_text_unconfirmed
                    }
                    failedWindow?.onScreen == true -> R.string.retry_window_selection
                    failedWindow != null -> R.string.offscreen_target_unavailable
                    else -> target.notice
                }
                val viewing = failedWindow?.takeUnless { it.onScreen }?.let { window ->
                    {
                        if (windowPicker === picker) openSelection(established, Selection.Window(window, viewOnly = true))
                    }
                }
                WindowSelectionScreen(hostName = sessionHost?.name.orEmpty(), windows = picker.windows, icons = picker.icons,
                    loading = picker.loading, canControl = controlMode, notice = notice, onViewWindow = viewing, onRetry = retry,
                    query = windowQuery, onQueryChange = { windowQuery = it }, onBack = { finish() },
                    onLaunch = {
                        if (windowPicker === picker) {
                            picker.loading = true
                            stopWindowWatch()
                            loadPicker(established, Picker.Applications(returnTo = target))
                        }
                    },
                    onDesktop = {
                        if (windowPicker === picker) openSelection(established, Selection.Main)
                    },
                    onWindow = { window ->
                        if (windowPicker === picker) openSelection(established, Selection.Window(window))
                    },
                    onWindowAction = { window, action ->
                        stopWindowWatch()
                        picker.loading = true
                        executor.execute {
                            val result = runCatching {
                                val success = established.performWindowAction(window, action)
                                success to established.listWindows()
                            }
                            runOnUiThread {
                                if (active && windowPicker === picker) {
                                    picker.loading = false
                                    result.onSuccess { (success, updated) ->
                                        picker.windows = updated
                                        Toast.makeText(this, if (success) R.string.window_action_sent else R.string.window_action_failed, Toast.LENGTH_SHORT).show()
                                        watchWindows(established, picker)
                                    }.onFailure {
                                        if (it is HostCatalogUnavailableException) chooseWindows(established, null, target)
                                        else signalingFailed(established, it, R.string.window_selection_failed)
                                    }
                                }
                            }
                        }
                    })
            }
        }
        if (windows != null) watchWindows(established, picker)
    }

    private fun watchWindows(established: AuthenticatedHostConnection, picker: WindowPickerState) {
        lateinit var watch: AuthenticatedHostConnection.WindowWatch
        watch = established.watchWindows(onWindows = { windows ->
            runOnUiThread {
                if (active && windowPicker === picker && windowWatch === watch) {
                    picker.windows = windows
                    picker.icons.keys.retainAll(windows.mapTo(mutableSetOf()) { it.applicationId })
                }
            }
        }, onIcon = { id, bytes ->
            val bitmap = decodeIcon(bytes)
            runOnUiThread {
                if (active && windowPicker === picker && windowWatch === watch && picker.windows.any { it.applicationId == id }) {
                    if (bitmap != null) picker.icons[id] = bitmap else picker.icons.remove(id)
                }
            }
        }, onFailure = { error ->
            runOnUiThread {
                if (active && windowPicker === picker && windowWatch === watch) {
                    signalingFailed(established, error, R.string.window_selection_failed)
                }
            }
        })
        windowWatch = watch
    }

    private fun chooseApplication(established: AuthenticatedHostConnection, applications: List<ApplicationInfo>?, target: Picker.Applications) {
        clearSelection(target, keepView = true)
        windowPicker = null
        applicationPicker?.cancelled?.set(true)
        stopWindowWatch()
        val launchParent = target.returnTo as? Picker
        val launchable = launchParent != null
        val picker = ApplicationPickerState(target, applications)
        applicationPicker = picker
        showingApplicationPicker = true
        fun reload(next: Picker) {
            picker.loading = true
            picker.cancelled.set(true)
            loadPicker(established, next)
        }
        fun back() {
            when (val parent = target.returnTo) {
                is Picker -> {
                    if (targetState?.target === parent) finish() else reload(parent)
                }
                is Selection -> openSelection(established, parent, restoreFrom = target)
            }
        }
        setContent {
            SelectionTheme {
                BackHandler { back() }
                ApplicationSelectionScreen(
                    hostName = sessionHost?.name.orEmpty(), applications = picker.applications,
                    icons = picker.icons, loading = picker.loading, launchable = launchable, canLaunch = controlMode,
                    query = target.query, onQueryChange = { target.query = it },
                    onBack = { back() }, onRefresh = { reload(target) }, onLaunch = { reload(Picker.Applications(returnTo = target)) },
                    onDesktop = {
                        if (applicationPicker === picker) openSelection(established, Selection.Main)
                    },
                    onApplication = { application ->
                        picker.loading = true
                        if (launchParent != null) {
                            executor.execute {
                                if (picker.cancelled.get() || !isCurrent(established)) return@execute
                                val success = try { established.launchApplication(application.id) } catch (error: Exception) {
                                    signalingFailed(established, error, R.string.launch_failed)
                                    return@execute
                                }
                                runOnUiThread {
                                    if (isCurrent(established) && applicationPicker === picker && !picker.cancelled.get()) {
                                        Toast.makeText(this, if (success) R.string.launch_succeeded else R.string.launch_failed, Toast.LENGTH_LONG).show()
                                        if (success) {
                                            when (launchParent) {
                                                is Picker.Windows -> windowQuery = ""
                                                is Picker.Applications -> launchParent.query = ""
                                            }
                                        }
                                        reload(if (success) launchParent else target)
                                    }
                                }
                            }
                        } else if (applicationPicker === picker) {
                            openSelection(established, Selection.Application(application))
                        }
                    },
                    onIcon = { application -> requestApplicationIcon(established, picker, application) },
                )
            }
        }
    }

    private fun requestApplicationIcon(established: AuthenticatedHostConnection, picker: ApplicationPickerState, application: ApplicationInfo) {
        if (!picker.requestedIcons.add(application.id)) return
        executor.execute {
            if (!active || picker.cancelled.get() || picker.loading) return@execute
            val bytes = try {
                if (picker.launchable) established.launchableApplicationIcon(application.id) else established.applicationIcon(application.id)
            } catch (error: Exception) {
                if (!picker.cancelled.get()) signalingFailed(established, error, R.string.application_selection_failed)
                return@execute
            }
            val bitmap = decodeIcon(bytes) ?: return@execute
            runOnUiThread { if (active && !picker.cancelled.get() && applicationPicker === picker) picker.icons[application.id] = bitmap }
        }
    }

    private fun decodeIcon(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 1..96 || options.outHeight !in 1..96) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun showRemoteView() {
        dismissStreamingApplications()
        applicationPicker?.cancelled?.set(true)
        applicationPicker = null
        windowPicker = null
        stopWindowWatch()
        if (showingApplicationPicker) {
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
            showingApplicationPicker = false
            renderRemoteScreen()
        }
    }

    private fun backFromRemote() {
        if (streamingApplicationPicker != null) {
            dismissStreamingApplications()
            return
        }
        val request = targetState
        if (request?.returnToApps == true || (request?.phase == TargetPhase.STOPPING && request.target is Picker.Windows)) {
            finish()
            return
        }
        val appPicker = request?.target as? Picker.Applications
        val previous = appPicker?.returnTo
        if (active && appPicker != null && previous != null) {
            when (request.phase) {
                TargetPhase.STOPPING -> {
                    targetState = request.copy(target = previous, size = appPicker.returnSize)
                    remote.status = if (previous is Picker) R.string.returning_to_apps else R.string.screen_waiting
                }
                TargetPhase.OPENING -> {
                    val established = synchronized(lock) { connection } ?: return
                    when (previous) {
                        is Picker -> loadPicker(established, previous)
                        is Selection -> openSelection(established, previous, restoreFrom = appPicker)
                    }
                }
                TargetPhase.RECONNECTING -> {
                    targetState = request.copy(target = previous, size = appPicker.returnSize)
                    remote.windowSelected = previous is Selection.Window
                }
                else -> finish()
            }
            return
        }
        if (request?.phase == TargetPhase.STOPPING) {
            targetState = if (request.refreshingWindow) request.copy(returnToApps = true)
                          else request.copy(target = Picker.Windows(), size = null)
            remote.status = R.string.returning_to_apps
            return
        }
        if (!active || request?.target !is Selection) {
            finish()
            return
        }
        when (request.phase) {
            TargetPhase.OPENING -> {
                targetState = request.copy(returnToApps = true)
                remote.status = R.string.returning_to_apps
                val current = synchronized(lock) { connection } ?: return
                switchExecutor.execute {
                    try { current.cancelPendingOffer { isCurrent(current) && returningToApps } }
                    catch (error: Exception) { signalingFailed(current, error) }
                }
            }
            TargetPhase.WAITING_FOR_FRAME, TargetPhase.SHARING -> beginTargetSwitch(Picker.Windows())
            else -> finish()
        }
    }

    private fun renderRemoteScreen() {
        val actions = RemoteScreenActions(
            back = ::backFromRemote,
            close = { finish() },
            retry = {
                when {
                    remote.retryLabel == null -> Unit
                    reconnecting -> {
                        mainHandler.removeCallbacks(retryConnection)
                        reconnect()
                    }
                    remote.retryLabel == R.string.reregister_mac -> {
                        sessionHost?.let { host ->
                            setResult(RESULT_OK, Intent().putExtra(HOST_ID, host.id))
                            finish()
                        }
                    }
                    else -> reopenConnection(controlMode)
                }
            },
            retryViewing = { reopenConnection(control = false) },
            openNetworkSettings = { networkSettings.launch(appSettingsIntent()) },
            applications = { beginTargetSwitch(Picker.Windows()) },
            keyboard = { keyboard?.showKeyboard() },
            trackpad = {
                trackpadEnabled = !trackpadEnabled
                configureControlFeatures()
                updateControlAvailability()
            },
            target = { showTargetChoices() },
            chooseTarget = { option ->
                remote.choosingTarget = false
                when (option) {
                    TargetOption.DESKTOP -> beginTargetSwitch(Selection.Main)
                    TargetOption.DISPLAY -> showDisplays()
                    TargetOption.CURRENT_APPLICATION -> (selected as? Selection.Window)?.info?.let { window ->
                        beginTargetSwitch(Selection.Application(ApplicationInfo(window.applicationId, window.application)))
                    }
                    TargetOption.APPLICATIONS -> showStreamingApplications()
                }
            },
            dismissTarget = { remote.choosingTarget = false },
            chooseDisplay = { display ->
                remote.displayPicker = null
                beginTargetSwitch(Selection.Display(display))
            },
            reloadDisplays = ::showDisplays,
            dismissDisplays = ::dismissDisplays,
            sendClipboard = { requestClipboard(ClipboardAction.PREPARE_SEND) },
            receiveClipboard = { requestClipboard(ClipboardAction.GET) },
            automaticClipboard = { enabled ->
                automaticWanted = enabled
                if (enabled) beginAutomaticClipboard() else suspendAutomaticClipboard()
            },
            resizeWindow = { enabled ->
                if (manualClipboardPending || media?.hasUnconfirmedText() != false) {
                    Toast.makeText(this, R.string.switch_waiting_input, Toast.LENGTH_SHORT).show()
                } else {
                    remote.resizeWindow = enabled
                    (selected as? Selection.Window)?.let(::beginTargetSwitch)
                }
            },
            zoom = { step -> when (step) {
                1 -> viewport?.zoomBy(1.5)
                -1 -> viewport?.zoomBy(1.0 / 1.5)
                else -> viewport?.resetZoom()
            } },
            fullscreen = { setFullscreen(it) },
            statistics = { showVideoStatistics() },
            dismissStatistics = { dismissVideoStatistics() },
            editTrackpadSettings = { remote.trackpadSettings = trackpadSettings.load() },
            saveTrackpadSettings = { values ->
                trackpadSettings.save(values)
                viewport?.setTrackpadSensitivity(values.cursor, values.scroll)
                remote.trackpadSettings = null
            },
            dismissTrackpadSettings = { remote.trackpadSettings = null },
            key = ::sendRemoteKey,
        )
        setContent {
            SelectionTheme {
                val picker = streamingApplicationPicker
                if (picker == null) RemoteScreen(remote, renderer, viewport, keyboard.takeIf { remote.controlMode }, actions)
                else StreamingApplications(picker)
            }
        }
    }

    private fun reopenConnection(control: Boolean) {
        val host = sessionHost ?: return
        if (isFinishing) return
        val target = recoveryTarget
        startActivity(Intent(this, VideoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT).putExtra(HOST_ID, host.id)
            .putExtra(CHOOSE_APPLICATION, target == null).putExtra(CONTROL_MODE, control).putExtra(WINDOW_QUERY, windowQuery)
            .putExtra(RECOVERY_TARGET, target?.encodeRecoveryTarget())
            .putExtra(RECOVERY_VIEW_ONLY, (target as? Selection.Window)?.viewOnly == true))
        finish()
    }

    private fun Selection.encodeRecoveryTarget(): ByteArray = SignalMessageCodec.encode(when (this) {
        Selection.Main -> SignalMessage.StartMedia
        is Selection.Display -> SignalMessage.Displays(listOf(info))
        is Selection.Application -> SignalMessage.Applications(0, listOf(info))
        is Selection.Window -> SignalMessage.Windows(0, listOf(info))
    })

    private fun decodeRecoveryTarget(data: ByteArray?, viewOnly: Boolean): Selection? {
        val message = data?.let { runCatching { SignalMessageCodec.decode(it) }.getOrNull() }
        return when (message) {
            SignalMessage.StartMedia -> Selection.Main
            is SignalMessage.Displays -> message.values.singleOrNull()?.let { Selection.Display(it) }
            is SignalMessage.Applications -> message.values.singleOrNull()?.let { Selection.Application(it) }
            is SignalMessage.Windows -> message.values.singleOrNull()?.let { Selection.Window(it, viewOnly) }
            else -> null
        }
    }

    @Composable
    private fun SelectionTheme(content: @Composable () -> Unit) {
        val dark = isSystemInDarkTheme()
        SideEffect { WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark }
        KomadoTheme(content)
    }

    private fun canControl(selection: Selection) =
        controlMode && (selection !is Selection.Window || !selection.viewOnly)

    private fun startMedia(established: AuthenticatedHostConnection, selection: Selection, size: WindowSize? = null,
                           refreshing: Boolean = false) {
        if (!isCurrent(established)) return
        if (!refreshing && returningToApps) {
            prepareTarget(established, Picker.Windows())
            return
        }
        val controlsTarget = canControl(selection)
        runOnUiThread {
            if (!isCurrent(established)) return@runOnUiThread
            val current = targetState ?: return@runOnUiThread
            targetState = current.copy(target = selection, size = size)
            val modeChanged = remote.controlMode != controlsTarget
            remote.controlMode = controlsTarget
            if (modeChanged) {
                if (controlsTarget) beginAutomaticClipboard()
                else suspendAutomaticClipboard()
            }
            when (selection) {
                Selection.Main -> { remote.title = getString(R.string.open_desktop); remote.subtitle = remote.hostName }
                is Selection.Display -> { remote.title = selection.info.name; remote.subtitle = remote.hostName }
                is Selection.Application -> { remote.title = selection.info.name; remote.subtitle = "" }
                is Selection.Window -> { remote.title = selection.info.application; remote.subtitle = selection.info.title }
            }
            if (!reconnecting && !returningToApps) remote.status = R.string.screen_waiting
        }
        val previousMediaRequest = mediaRequested
        try {
            mediaRequested = true
            if (!refreshing) established.requestMedia(
                displayId = (selection as? Selection.Display)?.info?.id,
                windowId = (selection as? Selection.Window)?.info?.id,
                control = controlsTarget,
                windowSize = size,
                applicationId = (selection as? Selection.Application)?.info?.id,
            )
            established.cancelPendingOffer { isCurrent(established) && returningToApps }
            val offer = established.receiveOffer()
            if (offer == null) {
                mediaRequested = previousMediaRequest
                return targetUnavailable(established)
            }
            runOnUiThread {
                if (!isCurrent(established)) return@runOnUiThread
                try {
                    configureControlFeatures()
                    var owner: AndroidMediaSession? = null
                    val session = AndroidMediaSession(applicationContext, object : AndroidMediaSession.Listener {
                        override fun onAnswer(sdp: String) {
                            if (!isCurrent(established) || media !== owner) return
                            executor.execute {
                                try {
                                    if (!isCurrent(established)) return@execute
                                    established.sendAnswer(sdp)
                                    runOnUiThread {
                                        if (isCurrent(established) && media === owner && !switching) {
                                            val opening = targetState?.takeIf { it.phase == TargetPhase.OPENING }
                                            if (opening?.returnToApps == true) beginTargetSwitch(Picker.Windows())
                                            else if (opening != null) targetState = opening.copy(phase = TargetPhase.WAITING_FOR_FRAME)
                                        }
                                    }
                                    val stopped = established.awaitClosure(onCaptureChanged = {
                                        runOnUiThread {
                                            if (isCurrent(established) && media === owner && !switching && pendingCaptureTarget !is Picker.Windows) {
                                                selected?.let(::requestCaptureRefresh)
                                            }
                                        }
                                    }, onCaptureUnavailable = { notice ->
                                        runOnUiThread {
                                            if (isCurrent(established) && media === owner && !switching) {
                                                remote.choosingTarget = false
                                                remote.displayPicker = null
                                                // 終了した収録にドラッグ終了を送らず、手元の操作だけ取り消す。
                                                captureRevision = null
                                                val textUnconfirmed = owner?.endCapture() == true || remote.textDeliveryUnconfirmed
                                                remote.textDeliveryUnconfirmed = textUnconfirmed
                                                clipboardAction = null
                                                removeClipboardListener()
                                                val picker = when {
                                                    notice != SignalMessage.CaptureFailed -> pickerAfterUnavailable(textUnconfirmed)
                                                    textUnconfirmed -> Picker.Windows(R.string.capture_failed_text_unconfirmed)
                                                    else -> Picker.Windows(R.string.capture_failed_return_to_apps)
                                                }
                                                requestCaptureRefresh(picker)
                                            }
                                        }
                                    }, onApplicationIcon = { id, bytes ->
                                        val bitmap = decodeIcon(bytes)
                                        runOnUiThread {
                                            val picker = streamingApplicationPicker
                                            if (bitmap != null && isCurrent(established) && media === owner &&
                                                !switching && picker?.applications?.any { it.id == id } == true) {
                                                picker.icons[id] = bitmap
                                            }
                                        }
                                    })
                                    if (stopped) runOnUiThread { if (media === owner) finishTargetSwitch(established) }
                                    else connectionLost(established)
                                } catch (error: Exception) { signalingFailed(established, error) }
                            }
                        }
                        override fun onCaptureReady(revision: Long) {
                            if (switching || returningToApps || pendingCaptureTarget != null || media !== owner || !isCurrent(established)) return
                            viewport?.cancelGesture()
                            captureRevision = revision
                            firstFrameDeadline.start()
                            updateControlAvailability()
                        }
                        override fun onVideo(track: VideoTrack?) {
                            if (media === owner && (track == null || (isCurrent(established) && !switching && !returningToApps))) renderer?.show(track)
                        }
                        override fun onFailure() {
                            if (isCurrent(established) && media === owner && !switching) stopAfterMediaFailure()
                        }
                        override fun onCaptureStartTimeout(): Boolean {
                            if (!isCurrent(established) || media !== owner) return false
                            if (!switching) {
                                beginTargetSwitch(Picker.Windows(R.string.capture_start_timeout))
                            }
                            return switching
                        }
                        override fun onTransportFailure() {
                            if (!isCurrent(established) || media !== owner || switching) return
                            captureRevision = null
                            viewport?.cancelGesture()
                            updateControlAvailability()
                            // WebRTCが先に切断を検知しても、TLSで送られた終了理由を受け取れるようにする。
                            mainHandler.postDelayed({
                                if (media === owner && !switching) connectionLost(established)
                            }, 500)
                        }
                        override fun onPreviewConfirmed(sequence: Long) {
                            if (isCurrent(established) && media === owner && remote.available && hasWindowFocus()) {
                                keyboard?.confirmPreview(sequence)
                            }
                        }
                        override fun onTextDeliveryUnconfirmed() {
                            if (!isCurrent(established) || media !== owner) return
                            remote.textDeliveryUnconfirmed = true
                            remote.status = R.string.text_delivery_unconfirmed
                        }
                        override fun onTextRejected(partial: Boolean) {
                            if (!isCurrent(established) || media !== owner) return
                            val message = if (partial) R.string.text_partially_rejected else R.string.text_rejected
                            Toast.makeText(this@VideoActivity, message, Toast.LENGTH_LONG).show()
                        }
                        override fun onInputBlocked(input: InputBlocked) {
                            if (!isCurrent(established) || media !== owner || switching || !firstFrameShown) return
                            val message = when (input) {
                                InputBlocked.POINTER_CLICK -> R.string.pointer_click_blocked
                                InputBlocked.KEYBOARD_KEY -> R.string.keyboard_key_blocked
                            }
                            Toast.makeText(this@VideoActivity, message, Toast.LENGTH_SHORT).show()
                        }
                        override fun onClipboardResponse(response: ClipboardResponse) {
                            if (isCurrent(established) && media === owner) handleClipboardResponse(response)
                        }
                    }, requireNotNull(renderer).eglContext)
                    owner = session
                    media = session
                    session.acceptOffer(offer)
                } catch (_: Exception) { stopAfterMediaFailure() }
            }
        } catch (error: Exception) {
            if (error is HostCatalogUnavailableException) mediaRequested = previousMediaRequest
            signalingFailed(established, error)
        }
    }

    private fun isCurrent(established: AuthenticatedHostConnection): Boolean =
        synchronized(lock) { active && connection === established }

    private fun failureStatus(error: Throwable, fallback: Int): Int = when (error) {
        is HostSessionInactiveException -> R.string.mac_session_inactive
        is HostSessionEndedException -> when (error.reason) {
            HostSessionEndReason.HOST_STOPPED -> R.string.mac_sharing_stopped
            HostSessionEndReason.CAPTURE_FAILED -> R.string.mac_capture_failed
        }
        is HostPermissionException -> when (error.permission) {
            HostPermission.SCREEN_RECORDING -> R.string.mac_screen_recording_required
            HostPermission.ACCESSIBILITY -> R.string.mac_accessibility_required
        }
        else -> fallback
    }

    private fun signalingFailed(established: AuthenticatedHostConnection, error: Throwable, fallback: Int? = null) {
        if (error is HostCatalogUnavailableException) {
            runOnUiThread {
                if (!isCurrent(established)) return@runOnUiThread
                val target = targetState?.target
                if (target is Selection.Display) loadPicker(established, Picker.Windows(R.string.screen_list_unavailable))
                else chooseWindows(established, null, target as? Picker.Windows ?: Picker.Windows())
            }
        } else if (error is EOFException || error is SocketException || error is SocketTimeoutException ||
            (error is SSLException && error !is SSLHandshakeException)) connectionLost(established)
        else runOnUiThread { if (isCurrent(established)) stopAfterFailure(error, fallback) }
    }

    private fun stopAfterFailure(error: Throwable, fallback: Int? = null) {
        val reason = (error as? HostSessionEndedException)?.reason
        val stoppedByHost = reason == HostSessionEndReason.HOST_STOPPED
        if (error is HostPermissionException || error is HostSessionInactiveException || reason == HostSessionEndReason.CAPTURE_FAILED) {
            recoveryTarget = resumableSelection
        }
        stopSession(failed = !stoppedByHost, retryAction = if (stoppedByHost) null else retryActionFor(recoveryTarget))
        remote.status = failureStatus(error, fallback?.takeUnless { remote.textDeliveryUnconfirmed } ?: remote.status)
    }

    private fun firstFrameTimedOut() {
        if (!active || switching || firstFrameShown) return
        if (synchronized(lock) { connection != null } && media != null) {
            beginTargetSwitch(Picker.Windows(R.string.first_frame_unavailable))
        } else {
            stopSession(failed = true)
            remote.status = R.string.first_frame_unavailable
        }
    }

    private fun connectionLost(established: AuthenticatedHostConnection) {
        runOnUiThread {
            if (!isCurrent(established)) return@runOnUiThread
            val current = targetState
            val openApplicationList = streamingApplicationPicker?.target
            val target = openApplicationList ?: pendingCaptureTarget ?: if (returningToApps) Picker.Windows() else current?.target
            if (target == null || (target is Selection && hasUnconfirmedText)) {
                stopAfterMediaFailure()
                return@runOnUiThread
            }
            val retryFailed = current?.phase == TargetPhase.RECONNECTING
            val size = if (target is Selection && target == current?.target) current.size else null
            targetState = TargetState(target, size, TargetPhase.RECONNECTING)
            pauseVideoStatistics()
            showRemoteView()
            remote.windowSelected = target is Selection.Window
            if (remote.displayPicker != null) remote.displayPicker = DisplayPicker.Loading()
            remote.choosingTarget = false
            if (target !is Selection || target != current?.target) setFullscreen(false)
            lastVideoTapSent = false
            captureRevision = null
            firstFrameDeadline.finish()
            keyboard?.clearFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
            if (openApplicationList == null && (target !is Selection || target != current?.target)) trackpadEnabled = false
            viewport?.clearFrame()
            remote.zoomAvailable = false
            automaticWanted = false
            suspendAutomaticClipboard()
            clipboardAction = null
            clipboardRequestOnFocus = null
            removeClipboardListener()
            mainHandler.removeCallbacks(resizeForLayout)
            mainHandler.removeCallbacks(refreshCapture)
            pendingCaptureTarget = null
            runCatching { media?.close() }
            media = null
            synchronized(lock) { if (connection === established) connection = null }
            runCatching { established.close() }
            try { renderer?.reset() } catch (_: Exception) { stopSession(failed = true); return@runOnUiThread }
            firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
            updateControlAvailability()
            scheduleReconnect(afterFailure = retryFailed)
        }
    }

    private fun scheduleReconnect(afterFailure: Boolean) {
        remote.status = if (afterFailure) R.string.reconnect_waiting else R.string.screen_reconnecting
        remote.retryLabel = R.string.retry_connection.takeIf { afterFailure }
        mainHandler.removeCallbacks(retryConnection)
        mainHandler.postDelayed(retryConnection, if (afterFailure) 8_000L else 1_000L)
    }

    private fun reconnect() {
        if (!active || !reconnecting) return
        val host = sessionHost ?: return stopSession(failed = true)
        remote.status = R.string.screen_reconnecting
        remote.retryLabel = null
        executor.execute {
            try {
                val (established, endpoint) = hostConnector.connect(host)
                val keep = synchronized(lock) {
                    if (!active || !reconnecting || connection != null) false else { connection = established; true }
                }
                if (!keep) { established.close(); return@execute }
                runCatching { HostStore(applicationContext).recordConnection(host, endpoint, System.currentTimeMillis()) }
                // 共有を要求する前は、再認証すれば一覧を取得できる。
                if (mediaRequested && !established.canResume()) {
                    runOnUiThread { if (isCurrent(established)) { stopSession(failed = false); remote.status = R.string.reconnect_stopped } }
                    return@execute
                }
                runOnUiThread {
                    if (!isCurrent(established)) return@runOnUiThread
                    val request = targetState?.takeIf { it.phase == TargetPhase.RECONNECTING } ?: return@runOnUiThread
                    if (request.target is Picker.Applications) loadPicker(established, request.target)
                    else executor.execute {
                        if (targetState === request) prepareTarget(established, request.target, request.size)
                    }
                }
            } catch (error: Exception) {
                val current = synchronized(lock) { connection }
                if (current != null) signalingFailed(current, error)
                else runOnUiThread {
                    if (active && reconnecting) {
                        val message = registrationError(error)
                        if (error is HostSessionEndedException) {
                            stopAfterFailure(error)
                        } else if (error.isConnectionFailure() && needsLocalNetworkPermission()) {
                            stopAfterConnectionFailure(missingPermission = true)
                        } else if (message != null || error is SSLHandshakeException || error is SecurityException) {
                            stopAfterAuthenticationFailure(message)
                        } else {
                            scheduleReconnect(afterFailure = true)
                        }
                    }
                }
            }
        }
    }

    private fun clearSelection(picker: Picker? = null, keepView: Boolean = false) {
        setFullscreen(false)
        targetState = picker?.let { TargetState(it, null, TargetPhase.PICKING) }
        remote.displayPicker = null
        if (!keepView) {
            trackpadEnabled = false
            viewport?.resetZoom()
        }
        remote.windowSelected = false
        mainHandler.removeCallbacks(retryConnection)
        dismissVideoStatistics()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val request = clipboardRequestOnFocus
            clipboardRequestOnFocus = null
            request?.let(::requestClipboard)
            if (automaticWanted) beginAutomaticClipboard()
        } else {
            viewport?.cancelGesture()
            keyboard?.hidePreview()
            removeClipboardListener()
            if (automaticWanted) suspendAutomaticClipboard()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduleWindowResize()
    }

    private fun scheduleWindowResize() {
        mainHandler.removeCallbacks(resizeForLayout)
        if (remote.controlMode && remote.windowSelected && remote.resizeWindow) mainHandler.postDelayed(resizeForLayout, 500)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(WINDOW_QUERY, windowQuery)
        val textUnconfirmed = hasUnconfirmedText
        val status = when {
            !active -> remote.status
            textUnconfirmed -> R.string.text_delivery_unconfirmed
            else -> R.string.screen_closed
        }
        val target = if (active) resumableSelection else recoveryTarget
        val action = if (active) retryActionFor(target) else remote.retryLabel
        outState.putInt(RECOVERY_STATUS, status)
        outState.putInt(RECOVERY_ACTION, action ?: 0)
        outState.putBoolean(TEXT_DELIVERY_UNCONFIRMED, textUnconfirmed)
        outState.putByteArray(RECOVERY_TARGET, target?.encodeRecoveryTarget())
        outState.putBoolean(RECOVERY_VIEW_ONLY, (target as? Selection.Window)?.viewOnly == true)
    }

    override fun onStop() {
        if (active) {
            recoveryTarget = resumableSelection
            stopSession(failed = false, retryAction = retryActionFor(recoveryTarget).takeUnless { isFinishing })
        }
        super.onStop()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        switchExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun registrationError(error: Exception): Int? = when {
        error is DeviceAuthenticationRejected -> R.string.device_authentication_rejected
        error is KeyStoreException || error is UnrecoverableKeyException || error is InvalidKeyException ->
            R.string.device_signing_key_unavailable
        error.isHostCertificateRejected() -> R.string.host_certificate_untrusted
        else -> null
    }

    private fun stopAfterAuthenticationFailure(message: Int?) {
        stopSession(failed = true, retryAction = R.string.retry_application_selection.takeIf { message == null })
        if (message != null) {
            remote.status = message
            remote.retryLabel = R.string.reregister_mac
        }
    }

    private fun stopAfterConnectionFailure(missingPermission: Boolean) {
        recoveryTarget = resumableSelection
        stopSession(failed = true)
        remote.status = if (missingPermission) R.string.local_network_connection_failed else R.string.mac_connection_failed
        remote.retryLabel = R.string.retry_connection
    }

    private fun showProgress(message: Int) {
        runOnUiThread { if (active) remote.status = message }
    }

    private fun updateControlAvailability() {
        val available = active && firstFrameShown && captureRevision != null
        remote.available = available && !switching
        if (!remote.available) keyboard?.hidePreview()
        remote.videoReady = active && firstFrameShown
        remote.trackpadAvailable = available && remote.controlMode && viewport?.supportsTrackpad() == true
        remote.clipboardAvailable = available && remote.controlMode && clipboardAction == null
    }

    private fun setFullscreen(value: Boolean) {
        if (value && (!active || !firstFrameShown)) return
        if (remote.fullscreen == value) return
        remote.fullscreen = value
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (value) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        scheduleWindowResize()
    }

    private fun requestKeyboardPreview(): Long? {
        if (!active || !remote.available || !remote.controlMode || !hasWindowFocus()) return null
        val revision = captureRevision ?: return null
        val sequence = controlSequence.next() ?: return null
        return sequence.takeIf { media?.requestPreview(KeyboardPreview(it, revision)) == true }
    }

    private fun sendCommittedText(text: String): Boolean {
        if (!active || !remote.controlMode) return false
        val revision = captureRevision
        val session = media
        val result = if (!firstFrameShown || revision == null || session == null) AndroidMediaSession.TextSubmission.UNAVAILABLE
        else {
            val batch = textMapper.messages(text, revision)
            if (batch == null) AndroidMediaSession.TextSubmission.INVALID else session.sendText(batch)
        }
        val message = when (result) {
            AndroidMediaSession.TextSubmission.ACCEPTED -> return true
            AndroidMediaSession.TextSubmission.INVALID -> R.string.text_input_invalid
            AndroidMediaSession.TextSubmission.BUSY -> R.string.text_input_busy
            AndroidMediaSession.TextSubmission.UNAVAILABLE -> R.string.text_input_unavailable
        }
        if (active) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        return false
    }

    private fun sendRemoteKey(key: SpecialKey, modifiers: Int): Boolean {
        val revision = captureRevision ?: return false
        if (!active || !remote.controlMode || !firstFrameShown) return false
        val sequence = controlSequence.next()
        keyboard?.hidePreview()
        val sent = sequence != null && media?.sendKey(KeyboardKey(sequence, revision, key, modifiers)) == true
        if (!sent) controlSendFailed()
        return sent
    }

    private fun requestClipboard(action: ClipboardAction) {
        if (!active || clipboardAction != null) return
        val revision = captureRevision ?: return
        if (!hasWindowFocus()) {
            clipboardRequestOnFocus = action
            return
        }
        val sequence = controlSequence.next() ?: run { showClipboardMessage(R.string.clipboard_unavailable); return }
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val guard = ClipboardChangeGuard(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            guard.onNotification(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
        }
        if (runCatching { manager.addPrimaryClipChangedListener(listener) }.isFailure) {
            showClipboardMessage(R.string.clipboard_unavailable); return
        }
        clipboardChangeGuard = guard
        clipboardListener = listener
        guard.compareTimestamp(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
        val operation = if (action == ClipboardAction.GET) ClipboardOperation.Get else ClipboardOperation.Prepare
        if (media?.sendClipboard(ClipboardRequest(sequence, revision, operation)) != true) {
            removeClipboardListener(); showClipboardMessage(R.string.clipboard_unavailable); return
        }
        clipboardAction = action
        updateControlAvailability()
    }

    private fun handleClipboardResponse(response: ClipboardResponse) {
        val action = clipboardAction ?: return
        clipboardAction = null
        if (action.automatic) {
            handleAutomaticClipboardResponse(action, response.result)
            updateControlAvailability()
            return
        }
        scheduleAutomaticClipboard()
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val guard = clipboardChangeGuard
        val canAccess = guard != null && active && hasWindowFocus() &&
            runCatching { manager.primaryClipDescription }.onSuccess { guard.compareTimestamp(it?.timestamp) }.isSuccess
        if (action == ClipboardAction.PREPARE_SEND && response.result == ClipboardResult.Ready) {
            val clip = if (canAccess && !guard.changed) runCatching { manager.primaryClip }.getOrNull() else null
            if (clip != null) guard?.compareTimestamp(clip.description.timestamp)
            val text = if (guard?.changed == false) ClipboardContent.text(clip) else null
            removeClipboardListener()
            val revision = captureRevision
            val sequence = if (text != null && revision != null) controlSequence.next() else null
            if (text != null && revision != null && sequence != null &&
                media?.sendClipboard(ClipboardRequest(sequence, revision, ClipboardOperation.Set(text))) == true) {
                clipboardAction = ClipboardAction.SEND
                updateControlAvailability()
                return
            }
            updateControlAvailability()
            showClipboardMessage(if (guard?.changed == true) R.string.clipboard_changed else R.string.clipboard_unavailable)
            return
        }
        removeClipboardListener()
        updateControlAvailability()
        val message = when (val result = response.result) {
            ClipboardResult.Ok -> if (action == ClipboardAction.SEND) R.string.clipboard_sent else R.string.clipboard_unavailable
            ClipboardResult.Ready, ClipboardResult.Started, ClipboardResult.Unchanged -> R.string.clipboard_unavailable
            ClipboardResult.Busy -> R.string.clipboard_busy
            ClipboardResult.Changed -> R.string.clipboard_mac_changed
            ClipboardResult.Unavailable -> R.string.clipboard_unavailable
            is ClipboardResult.Text -> {
                val clip = if (action == ClipboardAction.GET && canAccess && !guard.changed)
                    ClipboardContent.remote(result.value, getString(R.string.clipboard_label)) else null
                if (guard?.changed == true) R.string.clipboard_changed
                else if (clip != null && runCatching { manager.setPrimaryClip(clip) }.isSuccess) R.string.clipboard_received
                else R.string.clipboard_unavailable
            }
        }
        showClipboardMessage(message)
    }

    private fun beginAutomaticClipboard() {
        suspendAutomaticClipboard()
        if (!automaticWanted || !active || !remote.controlMode || !hasWindowFocus()) return
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val state = AutomaticClipboardState(null)
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (automaticState !== state) return@OnPrimaryClipChangedListener
            val description = runCatching { manager.primaryClipDescription }.getOrElse {
                return@OnPrimaryClipChangedListener disableAutomaticClipboard(R.string.clipboard_local_failure)
            }
            state.changed(description?.timestamp, ClipboardContent.automaticAllowed(description))
            scheduleAutomaticClipboard()
        }
        if (runCatching { manager.addPrimaryClipChangedListener(listener) }.isFailure) {
            disableAutomaticClipboard(R.string.clipboard_local_failure)
            return
        }
        automaticState = state
        automaticListener = listener
        state.reset(runCatching { manager.primaryClipDescription?.timestamp }.getOrElse {
            return disableAutomaticClipboard(R.string.clipboard_local_failure)
        })
        scheduleAutomaticClipboard(0)
    }

    private fun suspendAutomaticClipboard() {
        automaticEpoch++
        automaticStarted = false
        automaticState = null
        mainHandler.removeCallbacks(automaticTick)
        automaticListener?.let { listener ->
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            runCatching { manager.removePrimaryClipChangedListener(listener) }
        }
        automaticListener = null
    }

    private fun disableAutomaticClipboard(reason: Int = R.string.clipboard_automatic_unavailable) {
        automaticWanted = false
        suspendAutomaticClipboard()
        showClipboardMessage(reason)
    }

    private fun scheduleAutomaticClipboard(delay: Long = 1000) {
        mainHandler.removeCallbacks(automaticTick)
        if (automaticWanted && active && hasWindowFocus() && automaticState != null) mainHandler.postDelayed(automaticTick, delay)
    }

    private fun automaticStep() {
        if (!automaticWanted || !active || !hasWindowFocus() || automaticState == null) return
        if (clipboardAction != null || !firstFrameShown || captureRevision == null) { scheduleAutomaticClipboard(); return }
        val state = automaticState ?: return
        val action = if (!automaticStarted) ClipboardAction.AUTO_START
            else if (state.dirty) ClipboardAction.AUTO_PREPARE else ClipboardAction.AUTO_POLL
        val operation = when (action) {
            ClipboardAction.AUTO_START -> ClipboardOperation.AutoStart
            ClipboardAction.AUTO_PREPARE -> ClipboardOperation.AutoPrepare
            else -> ClipboardOperation.AutoPoll
        }
        automaticRequestTimestamp = state.timestamp
        automaticRequestEpoch = automaticEpoch
        if (!sendAutomaticClipboard(action, operation)) disableAutomaticClipboard()
    }

    private fun sendAutomaticClipboard(action: ClipboardAction, operation: ClipboardOperation): Boolean {
        val revision = captureRevision ?: return false
        val sequence = controlSequence.next() ?: return false
        if (media?.sendClipboard(ClipboardRequest(sequence, revision, operation)) != true) return false
        clipboardAction = action
        updateControlAvailability()
        return true
    }

    private fun handleAutomaticClipboardResponse(action: ClipboardAction, result: ClipboardResult) {
        if (!automaticWanted || !active || !hasWindowFocus() || automaticRequestEpoch != automaticEpoch) {
            scheduleAutomaticClipboard(0)
            return
        }
        val state = automaticState ?: return
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val description = runCatching { manager.primaryClipDescription }.getOrElse {
            return disableAutomaticClipboard(R.string.clipboard_local_failure)
        }
        val currentTimestamp = description?.timestamp
        when {
            result == ClipboardResult.Unavailable -> { disableAutomaticClipboard(); return }
            result == ClipboardResult.Busy -> Unit
            result == ClipboardResult.Changed -> state.delivered(automaticRequestTimestamp)
            action == ClipboardAction.AUTO_START && result == ClipboardResult.Started -> automaticStarted = true
            action == ClipboardAction.AUTO_PREPARE && result == ClipboardResult.Ready -> {
                if (state.dirty && state.matches(automaticRequestTimestamp) && state.matches(currentTimestamp) &&
                    ClipboardContent.automaticAllowed(description)) {
                    val clip = runCatching { manager.primaryClip }.getOrElse {
                        return disableAutomaticClipboard(R.string.clipboard_local_failure)
                    }
                    if (clip != null && ClipboardContent.automaticAllowed(clip.description) &&
                        clip.description.timestamp == automaticRequestTimestamp) {
                        ClipboardContent.text(clip)?.let { text ->
                            if (!sendAutomaticClipboard(ClipboardAction.AUTO_SEND, ClipboardOperation.AutoSet(text))) {
                                disableAutomaticClipboard()
                            }
                            return
                        }
                    }
                }
                state.delivered(automaticRequestTimestamp)
            }
            action == ClipboardAction.AUTO_SEND && result == ClipboardResult.Ok -> state.delivered(automaticRequestTimestamp)
            action == ClipboardAction.AUTO_POLL && result is ClipboardResult.Text -> {
                val unchanged = if (description == null) state.timestamp == null && automaticRequestTimestamp == null
                    else state.matches(currentTimestamp) && state.matches(automaticRequestTimestamp)
                if (state.dirty || !unchanged) {
                    state.changed(currentTimestamp, ClipboardContent.automaticAllowed(description))
                } else {
                    val clip = ClipboardContent.remote(result.value, getString(R.string.clipboard_label))
                        ?: return disableAutomaticClipboard(R.string.clipboard_local_failure)
                    val updated = runCatching {
                        manager.setPrimaryClip(clip)
                        manager.primaryClipDescription
                    }.getOrNull() ?: return disableAutomaticClipboard(R.string.clipboard_local_failure)
                    state.reset(updated.timestamp)
                }
            }
            action == ClipboardAction.AUTO_POLL && result == ClipboardResult.Unchanged -> Unit
            else -> { disableAutomaticClipboard(); return }
        }
        scheduleAutomaticClipboard()
    }

    private fun removeClipboardListener() {
        val listener = clipboardListener ?: return
        clipboardListener = null
        clipboardChangeGuard = null
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        runCatching { manager.removePrimaryClipChangedListener(listener) }
    }

    private fun showClipboardMessage(message: Int) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }

    private fun showVideoStatistics() {
        if (!active || remote.statisticsMessage != null) return
        startVideoStatistics()
    }

    private fun startVideoStatistics() {
        stopVideoStatisticsUpdates()
        val generation = statisticsGeneration
        remote.statisticsMessage = getString(R.string.statistics_loading)
        val current = media
        var previous: VideoStatistics? = null
        var expired = false
        lateinit var refresh: Runnable
        val timeout = Runnable {
            if (statisticsGeneration == generation && remote.statisticsMessage != null) {
                expired = true
                remote.statisticsMessage = getString(R.string.statistics_unavailable)
            }
        }
        refresh = Runnable {
            if (active && statisticsGeneration == generation && remote.statisticsMessage != null && !expired) {
                val requested = if (current != null && media === current) current.requestVideoStatistics { snapshot ->
                    if (active && statisticsGeneration == generation && remote.statisticsMessage != null && !expired && media === current) {
                        mainHandler.removeCallbacks(timeout)
                        val unknown = getString(R.string.statistics_unknown)
                        val size = if (snapshot.width != null && snapshot.height != null)
                            getString(R.string.statistics_size_value, snapshot.width, snapshot.height) else unknown
                        val fps = snapshot.framesPerSecond?.let { getString(R.string.statistics_fps_value, it) } ?: unknown
                        val rtt = snapshot.roundTripSeconds?.let { getString(R.string.statistics_rtt_value, it * 1000) } ?: unknown
                        val intervalUnavailable = if (previous == null) getString(R.string.statistics_measuring) else unknown
                        val packetLoss = previous?.let { snapshot.packetLossPercentSince(it) }
                            ?.let { getString(R.string.statistics_percent_value, it) } ?: intervalUnavailable
                        val dropped = snapshot.framesDropped?.let { getString(R.string.statistics_count_value, it) } ?: unknown
                        val bitrate = previous?.let { snapshot.receiveBitsPerSecond(it) }
                            ?.let { getString(R.string.statistics_bitrate_value, it / 1_000_000) } ?: intervalUnavailable
                        val connection = getString(when (snapshot.iceState) {
                            "new" -> R.string.statistics_connection_new
                            "checking" -> R.string.statistics_connection_checking
                            "connected", "completed" -> R.string.statistics_connection_connected
                            "disconnected" -> R.string.statistics_connection_disconnected
                            "failed" -> R.string.statistics_connection_failed
                            "closed" -> R.string.statistics_connection_closed
                            else -> R.string.statistics_unknown
                        })
                        remote.statisticsMessage = getString(R.string.statistics_message, size, fps, rtt,
                            snapshot.codec ?: unknown, snapshot.decoder ?: unknown, packetLoss, dropped, bitrate,
                            connection)
                        previous = snapshot
                        mainHandler.postDelayed(refresh, 1_000)
                    }
                } else false
                if (requested) mainHandler.postDelayed(timeout, 5_000)
                else remote.statisticsMessage = getString(R.string.statistics_unavailable)
            }
        }
        statisticsTimeout = timeout
        statisticsRefresh = refresh
        refresh.run()
    }

    private fun pauseVideoStatistics() {
        if (remote.statisticsMessage == null) return
        stopVideoStatisticsUpdates()
        remote.statisticsMessage = getString(R.string.statistics_loading)
    }

    private fun stopVideoStatisticsUpdates() {
        statisticsGeneration++
        statisticsTimeout?.let { mainHandler.removeCallbacks(it) }
        statisticsRefresh?.let { mainHandler.removeCallbacks(it) }
        statisticsTimeout = null
        statisticsRefresh = null
    }

    private fun dismissVideoStatistics() {
        stopVideoStatisticsUpdates()
        remote.statisticsMessage = null
    }

    private fun configureControlFeatures() {
        if (!remote.controlMode) {
            viewport?.contentDescription = getString(R.string.video_description)
            viewport?.onVideoHover = null
            viewport?.onVideoDrag = null
            return
        }
        val descriptions = mutableListOf(getString(if (trackpadEnabled) R.string.control_trackpad else R.string.control_tap))
        descriptions.add(getString(R.string.control_double))
        descriptions.add(getString(R.string.control_long_press))
        descriptions.add(getString(R.string.control_drag))
        descriptions.add(getString(R.string.control_scroll))
        descriptions.add(getString(R.string.control_hover))
        descriptions.add(getString(R.string.control_zoom))
        viewport?.contentDescription = descriptions.joinToString("。", postfix = "。")
        viewport?.onVideoHover = { x, y ->
            if (active && firstFrameShown) {
                val location = viewport?.mapTap(x, y, captureRevision, tapMapper)
                if (location != null) {
                    val move = PointerMove(location.sequence, location.captureRevision, location.x, location.y)
                    if (media?.sendMove(move) != true) controlSendFailed()
                }
            }
        }
        viewport?.onVideoDrag = { phase, x, y ->
            if (!active || !firstFrameShown) false else {
                val location = viewport?.mapTap(x, y, captureRevision, tapMapper)
                if (location == null) false else {
                    val drag = PointerDrag(location.sequence, location.captureRevision, location.x, location.y, phase)
                    if (phase == PointerDrag.Phase.BEGIN) keyboard?.hidePreview()
                    val sent = media?.sendDrag(drag) == true
                    if (!sent) controlSendFailed()
                    sent
                }
            }
        }
    }

    private fun sendPointerClick(x: Float, y: Float, button: PointerClick.Button, count: Int = 1): Boolean {
        if (!active || !remote.controlMode || !firstFrameShown) return false
        val click = viewport?.mapTap(x, y, captureRevision, tapMapper, button, count) ?: return false
        keyboard?.hidePreview()
        val sent = media?.sendClick(click) == true
        if (!sent) controlSendFailed()
        return sent
    }

    private fun controlSendFailed() {
        // チャネルが閉じる途中なら、切断処理に任せてMacからの終了理由を受け取る。
        if (active && media?.isTransportClosing() != true) stopAfterMediaFailure()
    }

    private fun stopAfterMediaFailure() {
        recoveryTarget = selected.takeUnless { returningToApps }
        stopSession(failed = true, retryAction = retryActionFor(recoveryTarget))
    }

    private fun retryActionFor(target: Selection?) =
        if (target == null) R.string.retry_application_selection else R.string.resume_sharing

    private fun stopSession(failed: Boolean, retryAction: Int? = if (failed) R.string.retry_application_selection else null) {
        val wasSharing = firstFrameShown
        showRemoteView()
        clearSelection()
        remote.textDeliveryUnconfirmed = hasUnconfirmedText
        firstFrameDeadline.finish()
        val current = synchronized(lock) {
            active = false
            val old = connection
            connection = null
            old
        }
        windowWatch = null
        mainHandler.removeCallbacks(resizeForLayout)
        mainHandler.removeCallbacks(refreshCapture)
        pendingCaptureTarget = null
        hostConnector.close()
        runCatching { current?.close() }
        remote.choosingTarget = false
        remote.trackpadSettings = null
        runCatching { media?.close() }
        media = null
        captureRevision = null
        viewport?.onVideoHover = null
        automaticWanted = false
        suspendAutomaticClipboard()
        clipboardAction = null
        clipboardRequestOnFocus = null
        removeClipboardListener()
        updateControlAvailability()
        keyboard?.close()
        keyboard = null
        remote.zoomAvailable = false
        remote.retryLabel = retryAction.takeIf { sessionHost != null }
        remote.ended = true
        runCatching { renderer?.close() }
        renderer = null
        remote.status = if (remote.textDeliveryUnconfirmed) R.string.text_delivery_unconfirmed else if (!failed) R.string.screen_closed
            else if (wasSharing) R.string.screen_disconnected else R.string.screen_failed
    }

    companion object {
        const val HOST_ID = "me.mallows.komado.host_id"
        const val CHOOSE_APPLICATION = "me.mallows.komado.choose_application"
        const val CONTROL_MODE = "me.mallows.komado.control_mode"
        private const val WINDOW_QUERY = "me.mallows.komado.window_query"
        private const val RECOVERY_STATUS = "me.mallows.komado.recovery_status"
        private const val RECOVERY_ACTION = "me.mallows.komado.recovery_action"
        private const val RECOVERY_TARGET = "me.mallows.komado.recovery_target"
        private const val RECOVERY_VIEW_ONLY = "me.mallows.komado.recovery_view_only"
        private const val TEXT_DELIVERY_UNCONFIRMED = "me.mallows.komado.text_delivery_unconfirmed"
    }
}
