package me.mallows.komado

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.HapticFeedbackConstants
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import me.mallows.komado.network.DeviceAuthenticationRejected
import me.mallows.komado.network.HostProtocolMismatchException
import me.mallows.komado.network.HostCatalogUnavailableException
import me.mallows.komado.network.HostPermissionException
import me.mallows.komado.network.HostSessionEndedException
import me.mallows.komado.network.HostSessionInactiveException
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.HostSessionEndReason
import me.mallows.komado.protocol.InputBlocked
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowSize
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.KeyboardField
import me.mallows.komado.protocol.KeyboardFocus
import me.mallows.komado.protocol.KeyboardPreview
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerScroll
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardOperation
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class VideoActivity : ComponentActivity() {
    private val remote = RemoteScreenState()
    private val sharingID = UUID.randomUUID()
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
    // 共有画面から戻ったときに同じ位置を表示するよう、画面を作り直しても同じ状態を使う。
    private val windowGrid = LazyGridState()
    private var showingApplicationPicker = false
    private var windowWatch: AuthenticatedHostConnection.WindowWatch? = null
    private var statisticsUpdates: Job? = null
    private var viewport: VideoViewportState? = null
    private var captureRevision: Long? = null
    private val controlSequence = ControlSequence()
    private val tapMapper = TapClickMapper(controlSequence)
    private val textMapper = CommittedTextMapper(controlSequence)
    private var controlMode = false
    private var keyboard: RemoteKeyboardView? = null
    private val trackpadSettings by lazy { TrackpadSettings(applicationContext) }
    private var trackpadSelected = false
    private val messages = ScreenMessages(lifecycleScope)
    private val clipboard = ClipboardSharing(this, remote, ::sendClipboard) { messages.show(getString(it)) }
    private val manualClipboardPending get() = media?.pendingClipboardAction?.automatic == false

    private var recoveryTarget: Selection? = null
    private var sessionHost: Host? = null
    @Volatile private var hostConnector: HostConnector? = null
    private var resumeOnStart = false
    private var mediaRequested = false
    private val retryConnection = Runnable { reconnect() }
    private val networkSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (remote.recoveryAction != RecoveryAction.NETWORK_SETTINGS || needsLocalNetworkPermission()) return@registerForActivityResult
        if (reconnecting) reconnect() else if (!active) reopenConnection(controlMode)
    }
    @Volatile private var targetState: TargetState? = null
    private val selected get() = targetState?.target as? Selection
    private val switching get() = targetState?.phase == TargetPhase.STOPPING
    private val reconnecting get() = targetState?.phase == TargetPhase.RECONNECTING
    private val firstFrameShown get() = targetState?.phase == TargetPhase.SHARING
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
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        windowQuery = (savedInstanceState?.getString(WINDOW_QUERY) ?: intent.getStringExtra(WINDOW_QUERY)).orEmpty()
        controlMode = intent.getBooleanExtra(CONTROL_MODE, false)
        val records = runCatching { HostStore(applicationContext).snapshot() }.getOrNull()
        val hostId = intent.getStringExtra(HOST_ID)
        val host = records?.hosts?.firstOrNull { it.id == hostId }
        sessionHost = host
        remote.controlMode = controlMode
        remote.textDeliveryUnconfirmed = savedInstanceState?.getBoolean(TEXT_DELIVERY_UNCONFIRMED) == true
        if (host == null) {
            val status = when {
                records == null -> R.string.storage_error
                records.damagedFile -> R.string.storage_damaged
                else -> R.string.registration_unavailable
            }
            showRecovery(status, RecoveryAction.RETURN_TO_MACS)
            return
        }
        remote.hostName = host.name
        if (savedInstanceState != null) {
            recoveryTarget = decodeRecoveryTarget(savedInstanceState.getByteArray(RECOVERY_TARGET),
                savedInstanceState.getBoolean(RECOVERY_VIEW_ONLY))
            val actionName = savedInstanceState.getString(RECOVERY_ACTION)
            val action = RecoveryAction.entries.firstOrNull { it.name == actionName } ?: retryActionFor(recoveryTarget)
            showRecovery(savedInstanceState.getInt(RECOVERY_STATUS, R.string.screen_closed), action)
            return
        }
        val recoveryData = intent.getByteArrayExtra(RECOVERY_TARGET)
        val selection = decodeRecoveryTarget(recoveryData, intent.getBooleanExtra(RECOVERY_VIEW_ONLY, false))
        showingApplicationPicker = intent.getBooleanExtra(CHOOSE_APPLICATION, false) || (recoveryData != null && selection == null)
        val target = selection ?: if (showingApplicationPicker) Picker.Windows() else Selection.Main
        try {
            prepareVideo()
        } catch (_: Exception) {
            runCatching { renderer?.close() }
            renderer = null
            recoveryTarget = target as? Selection
            showRecovery(R.string.video_setup_failed, retryActionFor(recoveryTarget))
            return
        }
        if (showingApplicationPicker) {
            setContent { SelectionTheme { ConnectingScreen(host.name, remote.status, onBack = { finish() }) } }
        } else renderRemoteScreen()
        remote.windowSelected = target is Selection.Window
        targetState = TargetState(target, null, TargetPhase.OPENING)
        connect(host)
    }

    private fun showRecovery(message: Int, action: RecoveryAction) {
        active = false
        remote.ended = true
        remote.status = message
        remote.recoveryAction = action
        renderRemoteScreen()
    }

    private fun prepareVideo() {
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
                configureControlFeatures()
                updateControlAvailability()
            }
        }) { viewport?.cancelGesture() }
        renderer = video
        viewport = VideoViewportState(this)
        val sensitivity = trackpadSettings.load()
        viewport?.setTrackpadSensitivity(sensitivity.cursor, sensitivity.scroll)
        if (controlMode) viewport?.contentDescription = getString(R.string.video_control_initial_description)
        viewport?.onVideoTap = { x, y ->
            lastVideoTapSent = sendPointerClick(x, y, PointerClick.Button.LEFT)
        }
        viewport?.onVideoLongPress = { x, y -> sendPointerClick(x, y, PointerClick.Button.RIGHT) }
        viewport?.onTwoFingerTap = { x, y -> sendPointerClick(x, y, PointerClick.Button.RIGHT) }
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
                    val location = viewport?.mapTap(x, y, pointerRevision(), tapMapper)
                    if (location != null) {
                        val scroll = PointerScroll(location.sequence, location.captureRevision, location.x, location.y, horizontal, vertical)
                        if (media?.sendPointer(scroll) != true) controlSendFailed()
                    }
                }
            }
        }
        if (controlMode) {
            keyboard = RemoteKeyboardView(this, sendKey = ::sendRemoteKey, sendText = ::sendCommittedText,
                requestPreview = ::requestKeyboardPreview,
                onTextRejected = { messages.show(getString(R.string.text_rejected), long = true) },
                onTextTooLarge = { messages.show(getString(R.string.text_input_too_large)) })
        }
    }

    private fun prepareTarget(established: AuthenticatedHostConnection, target: ShareTarget, size: WindowSize? = null) {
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

    private var pendingCaptureTarget: ShareTarget? = null
    private val refreshCapture = Runnable {
        val target = pendingCaptureTarget ?: return@Runnable
        beginTargetSwitch(target, captureRefresh = true)
    }

    private fun requestCaptureRefresh(target: ShareTarget) {
        pendingCaptureTarget = target
        viewport?.cancelGesture()
        captureRevision = null
        updateControlAvailability()
        mainHandler.removeCallbacks(refreshCapture)
        refreshCapture.run()
    }

    private fun beginTargetSwitch(target: ShareTarget, captureRefresh: Boolean = false) {
        if (!active || switching) return
        val current = synchronized(lock) { connection } ?: return
        if (media?.hasUnconfirmedText() != false ||
            (captureRefresh && (remote.choosingTarget || remote.displayPicker != null || streamingApplicationPicker != null))) {
            if (captureRefresh) mainHandler.postDelayed(refreshCapture, 500)
            else if (target is Selection.Window) mainHandler.postDelayed(resizeForLayout, 500)
            else messages.show(getString(R.string.switch_waiting_input))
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
            if (target !is Picker.Applications) viewport?.resetForTarget()
        }
        mainHandler.removeCallbacks(resizeForLayout)
        updateControlAvailability()
        remote.status = if (target is Picker.Windows) R.string.returning_to_apps else R.string.switching_target
        switchExecutor.execute {
            try { current.requestMediaStop(refreshWindow = refreshing) } catch (error: Exception) { signalingFailed(current, error) }
        }
    }

    private fun desiredWindowSize(): WindowSize? {
        if (!remote.resizeWindow) return null
        val view = viewport?.fitSize ?: return null
        if (view.width !in 1..65_535 || view.height !in 1..65_535) return null
        return WindowSize(view.width, view.height)
    }

    private fun finishTargetSwitch(established: AuthenticatedHostConnection) {
        if (!isCurrent(established)) return
        val request = targetState?.takeIf { it.phase == TargetPhase.STOPPING } ?: return
        media?.close()
        media = null
        remote.connectionInterrupted = false
        try { renderer?.reset() } catch (_: Exception) { stopSession(failed = true); return }
        targetState = request.copy(phase = TargetPhase.OPENING, refreshingWindow = false)
        remote.windowSelected = request.target is Selection.Window
        firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
        remote.zoomAvailable = false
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
                gridState = picker.target.grid,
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
        if (applicationPicker != null && restoreFrom == null) viewport?.resetForTarget()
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
                    query = windowQuery, onQueryChange = { windowQuery = it }, gridState = windowGrid, onBack = { finish() },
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
                                        messages.show(getString(if (success) R.string.window_action_sent else R.string.window_action_failed))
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
                    query = target.query, onQueryChange = { target.query = it }, gridState = target.grid,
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
                                        messages.show(getString(if (success) R.string.launch_succeeded else R.string.launch_failed), long = true)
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
            recover = ::recover,
            keyboard = { keyboard?.showKeyboard() },
            trackpad = {
                trackpadSelected = !trackpadSelected
                configureControlFeatures()
                updateControlAvailability()
            },
            target = { showTargetChoices() },
            chooseTarget = { option ->
                remote.choosingTarget = false
                when (option) {
                    TargetOption.WINDOWS -> beginTargetSwitch(Picker.Windows())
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
            sendClipboard = clipboard::copyToMac,
            receiveClipboard = clipboard::copyFromMac,
            automaticClipboard = clipboard::setAutomatic,
            resizeWindow = { enabled ->
                if (manualClipboardPending || media?.hasUnconfirmedText() != false) {
                    messages.show(getString(R.string.switch_waiting_input))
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
        )
        setContent {
            SelectionTheme {
                val picker = streamingApplicationPicker
                if (picker == null) RemoteScreen(remote, renderer, viewport, keyboard.takeIf { remote.controlMode }, actions)
                else StreamingApplications(picker)
            }
        }
    }

    private fun recover(action: RecoveryAction) {
        val current = remote.recoveryAction ?: return
        if (isFinishing || (action != current && action != current.alternative)) return
        when (action) {
            RecoveryAction.RETURN_TO_MACS -> finish()
            RecoveryAction.REREGISTER -> sessionHost?.let { host ->
                setResult(RESULT_OK, Intent().putExtra(HOST_ID, host.id))
                finish()
            }
            RecoveryAction.NETWORK_SETTINGS -> networkSettings.launch(appSettingsIntent())
            RecoveryAction.VIEW_ONLY -> reopenConnection(control = false)
            RecoveryAction.RECONNECT -> if (reconnecting) {
                mainHandler.removeCallbacks(retryConnection)
                reconnect()
            } else reopenConnection(controlMode)
            RecoveryAction.SELECT_APP, RecoveryAction.RESUME, RecoveryAction.RETRY_CONTROL -> reopenConnection(controlMode)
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

    @Composable
    private fun SelectionTheme(content: @Composable () -> Unit) {
        val dark = isSystemInDarkTheme()
        SideEffect { WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark }
        CompositionLocalProvider(LocalScreenMessages provides messages) { KomadoTheme(content) }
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
            remote.controlMode = controlsTarget
            updateControlAvailability()
            if (!refreshing) when (selection) {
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
                                                if (textUnconfirmed) dismissStreamingApplications()
                                                val picker = when {
                                                    notice != SignalMessage.CaptureFailed -> pickerAfterUnavailable(textUnconfirmed)
                                                    textUnconfirmed -> Picker.Windows(R.string.capture_failed_text_unconfirmed)
                                                    else -> Picker.Windows(R.string.capture_failed_return_to_apps)
                                                }
                                                requestCaptureRefresh(picker)
                                            }
                                        }
                                    }, onWindowTitle = { update ->
                                        runOnUiThread {
                                            if (isCurrent(established) && media === owner && !switching &&
                                                (selected as? Selection.Window)?.info?.id == update.id) {
                                                remote.subtitle = update.title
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
                            keyboard?.setField(KeyboardField.TEXT)
                            firstFrameDeadline.start()
                            updateControlAvailability()
                        }
                        override fun onPointerLayoutChanged() {
                            if (media !== owner || switching || !isCurrent(established)) return
                            val layout = owner?.pointerLayout ?: return
                            renderer?.expectPointerLayout(layout.width, layout.height)
                            lastVideoTapSent = false
                            viewport?.cancelGesture()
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
                        override fun onTransportInterrupted(interrupted: Boolean) {
                            if (!isCurrent(established) || media !== owner || switching) return
                            remote.connectionInterrupted = interrupted
                            if (interrupted) viewport?.cancelGesture()
                            updateControlAvailability()
                        }
                        override fun onTransportFailure() {
                            if (!isCurrent(established) || media !== owner || switching) return
                            remote.connectionInterrupted = false
                            captureRevision = null
                            viewport?.cancelGesture()
                            updateControlAvailability()
                            // WebRTCが先に切断を検知しても、TLSで送られた終了理由を受け取れるようにする。
                            mainHandler.postDelayed({
                                if (media === owner && !switching) connectionLost(established)
                            }, 500)
                        }
                        override fun onKeyboardFieldChanged(field: KeyboardField) {
                            if (isCurrent(established) && media === owner && !switching && !returningToApps) {
                                keyboard?.setField(field)
                            }
                        }
                        override fun onKeyboardFocus(result: KeyboardFocus) {
                            if (isCurrent(established) && media === owner && remote.available) {
                                keyboard?.confirmFocus(result)
                            }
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
                            messages.show(getString(message), long = true)
                        }
                        override fun onInputBlocked(input: InputBlocked) {
                            if (!isCurrent(established) || media !== owner || switching || !firstFrameShown) return
                            val message = when (input) {
                                InputBlocked.POINTER_CLICK -> R.string.pointer_click_blocked
                                InputBlocked.KEYBOARD_KEY -> R.string.keyboard_key_blocked
                            }
                            messages.show(getString(message))
                        }
                        override fun onClipboardResponse(action: ClipboardAction, response: ClipboardResponse) {
                            if (!isCurrent(established) || media !== owner || switching) return
                            clipboard.receive(action, response.result)
                            updateControlAvailability()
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
        is HostProtocolMismatchException -> if (error.macNeedsUpdate) R.string.mac_update_required else R.string.android_update_required
        is HostSessionEndedException -> when (error.reason) {
            HostSessionEndReason.HOST_STOPPED -> R.string.mac_sharing_stopped
            HostSessionEndReason.CAPTURE_FAILED -> R.string.mac_capture_failed
            HostSessionEndReason.DISPLAY_SLEEP -> R.string.mac_display_sleep
        }
        is HostPermissionException -> when (error.permission) {
            HostPermission.SCREEN_RECORDING -> R.string.mac_screen_recording_required
            HostPermission.ACCESSIBILITY -> R.string.mac_accessibility_required
        }
        else -> fallback
    }

    private fun signalingFailed(established: AuthenticatedHostConnection, error: Throwable, fallback: Int? = null) {
        Diagnostics.failure("共有中の通信が失敗", error)
        if (error is HostCatalogUnavailableException) {
            runOnUiThread {
                if (!isCurrent(established)) return@runOnUiThread
                val target = targetState?.target
                if (target is Selection.Display) loadPicker(established, Picker.Windows(R.string.screen_list_unavailable))
                else chooseWindows(established, null, target as? Picker.Windows ?: Picker.Windows())
            }
        } else if (error.isConnectionFailure()) connectionLost(established)
        else runOnUiThread { if (isCurrent(established)) stopAfterFailure(error, fallback) }
    }

    private fun stopAfterFailure(error: Throwable, fallback: Int? = null) {
        val reason = (error as? HostSessionEndedException)?.reason
        val stoppedByHost = reason == HostSessionEndReason.HOST_STOPPED || error is HostProtocolMismatchException
        if (error is HostPermissionException || error is HostSessionInactiveException ||
            reason == HostSessionEndReason.CAPTURE_FAILED || reason == HostSessionEndReason.DISPLAY_SLEEP) {
            recoveryTarget = targetState?.resumableSelection
        }
        val action = when {
            stoppedByHost -> RecoveryAction.RETURN_TO_MACS
            remote.controlMode && error is HostPermissionException && error.permission == HostPermission.ACCESSIBILITY -> RecoveryAction.VIEW_ONLY
            else -> retryActionFor(recoveryTarget)
        }
        stopSession(failed = !stoppedByHost, retryAction = action)
        remote.status = failureStatus(error, fallback?.takeUnless { remote.textDeliveryUnconfirmed } ?: remote.status)
    }

    private fun firstFrameTimedOut() {
        if (!active || switching || firstFrameShown) return
        Diagnostics.failure("最初の映像が届かない")
        if (synchronized(lock) { connection != null } && media != null) {
            beginTargetSwitch(Picker.Windows(R.string.first_frame_unavailable))
        } else {
            stopSession(failed = true)
            remote.status = R.string.first_frame_unavailable
        }
    }

    private fun connectionLost(established: AuthenticatedHostConnection) {
        Diagnostics.event("Macとの接続が切れた")
        runOnUiThread {
            if (!isCurrent(established)) return@runOnUiThread
            val current = targetState
            val openApplicationList = streamingApplicationPicker?.target
            val next = current?.afterDisconnect(openApplicationList, pendingCaptureTarget, hasUnconfirmedText)
            if (next == null) {
                stopAfterMediaFailure()
                return@runOnUiThread
            }
            if (prepareReconnect(current, next)) scheduleReconnect(afterFailure = current.phase == TargetPhase.RECONNECTING)
        }
    }

    private fun prepareReconnect(current: TargetState, next: TargetState): Boolean {
        val established = synchronized(lock) { connection.also { connection = null } }
        val target = next.target
        targetState = next
        pauseVideoStatistics()
        showRemoteView()
        remote.windowSelected = target is Selection.Window
        if (remote.displayPicker != null) remote.displayPicker = DisplayPicker.Loading()
        remote.choosingTarget = false
        viewport?.clearFrame()
        if (target !is Selection || target != current.target) {
            setFullscreen(false)
            if (target !is Picker.Applications) viewport?.resetForTarget()
        }
        lastVideoTapSent = false
        captureRevision = null
        firstFrameDeadline.finish()
        keyboard?.clearFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        remote.zoomAvailable = false
        mainHandler.removeCallbacks(retryConnection)
        mainHandler.removeCallbacks(resizeForLayout)
        mainHandler.removeCallbacks(refreshCapture)
        pendingCaptureTarget = null
        runCatching { media?.close() }
        media = null
        remote.connectionInterrupted = false
        BackgroundRelease.close(established)
        try { renderer?.reset() } catch (_: Exception) { stopSession(failed = true); return false }
        firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
        updateControlAvailability()
        return true
    }

    private fun scheduleReconnect(afterFailure: Boolean) {
        remote.status = if (afterFailure) R.string.reconnect_waiting else R.string.screen_reconnecting
        remote.recoveryAction = RecoveryAction.RECONNECT.takeIf { afterFailure }
        mainHandler.removeCallbacks(retryConnection)
        mainHandler.postDelayed(retryConnection, if (afterFailure) 8_000L else 1_000L)
    }

    // 許可がないまま自動で再試行しても失敗するため、共有の再開を保ったまま利用者の操作を待つ。
    private fun waitForLocalNetworkPermission() {
        mainHandler.removeCallbacks(retryConnection)
        remote.status = R.string.local_network_connection_failed
        remote.recoveryAction = RecoveryAction.NETWORK_SETTINGS
    }

    private fun reconnect() {
        if (!active || !reconnecting) return
        val host = sessionHost ?: return stopSession(failed = true)
        remote.status = R.string.screen_reconnecting
        remote.recoveryAction = null
        connect(host)
    }

    private fun connect(host: Host) {
        val connector = hostConnector ?: HostConnector(applicationContext).also { hostConnector = it }
        executor.execute {
            try {
                val (established, endpoint) = connector.connect(host, sharingID)
                val keep = synchronized(lock) {
                    if (!active || hostConnector !== connector || connection != null) false else { connection = established; true }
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
                    val request = targetState ?: return@runOnUiThread
                    if (request.target is Picker.Applications) loadPicker(established, request.target)
                    else executor.execute {
                        if (targetState === request) prepareTarget(established, request.target, request.size)
                    }
                }
            } catch (error: Exception) {
                val current = synchronized(lock) { connection.takeIf { hostConnector === connector } }
                if (current != null) signalingFailed(current, error)
                else runOnUiThread {
                    if (active && hostConnector === connector) connectionAttemptFailed(error)
                }
            }
        }
    }

    private fun clearSelection(picker: Picker? = null, keepView: Boolean = false) {
        setFullscreen(false)
        targetState = picker?.let { TargetState(it, null, TargetPhase.PICKING) }
        remote.displayPicker = null
        if (!keepView) viewport?.resetForTarget()
        remote.windowSelected = false
        mainHandler.removeCallbacks(retryConnection)
        dismissVideoStatistics()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            viewport?.cancelGesture()
            keyboard?.hidePreview()
        }
        clipboard.update()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        viewport?.updateDensity(this)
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
        val target = if (active) targetState?.resumableSelection else recoveryTarget
        val action = if (active) retryActionFor(target) else remote.recoveryAction
        outState.putInt(RECOVERY_STATUS, status)
        outState.putString(RECOVERY_ACTION, action?.name)
        outState.putBoolean(TEXT_DELIVERY_UNCONFIRMED, textUnconfirmed)
        outState.putByteArray(RECOVERY_TARGET, target?.encodeRecoveryTarget())
        outState.putBoolean(RECOVERY_VIEW_ONLY, (target as? Selection.Window)?.viewOnly == true)
    }

    override fun onStart() {
        super.onStart()
        if (resumeOnStart) {
            resumeOnStart = false
            reconnect()
        }
    }

    override fun onStop() {
        if (active) {
            val current = targetState
            val resume = !isFinishing && !isChangingConfigurations && !hasUnconfirmedText && !manualClipboardPending &&
                getSystemService(PowerManager::class.java).isInteractive
            if (resume && current != null) {
                // 認証途中でもソケットを閉じ、戻ったときにMacが再開を許可した共有先だけを開く。
                closeConnector()
                remote.displayPicker = null
                remote.trackpadSettings = null
                val target = current.resumableSelection ?: Picker.Windows()
                val size = current.size.takeIf { current.target == target }
                resumeOnStart = prepareReconnect(current, TargetState(target, size, TargetPhase.RECONNECTING))
            } else {
                recoveryTarget = current?.resumableSelection
                stopSession(failed = false, retryAction = if (isFinishing) RecoveryAction.RETURN_TO_MACS else retryActionFor(recoveryTarget))
            }
        }
        super.onStop()
    }

    private fun closeConnector() {
        val connector = hostConnector
        hostConnector = null
        BackgroundRelease.close(connector)
    }

    override fun onDestroy() {
        if (active) stopSession(failed = false)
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

    private fun connectionAttemptFailed(error: Exception) {
        Diagnostics.failure("Macに接続できない", error)
        if (error is HostSessionEndedException || error is HostPermissionException || error is HostSessionInactiveException ||
            error is HostProtocolMismatchException) {
            stopAfterFailure(error)
            return
        }
        val registration = registrationError(error)
        if (registration != null) {
            stopSession(failed = true, retryAction = RecoveryAction.REREGISTER)
            remote.status = registration
            return
        }
        val (message, action) = when {
            !error.isConnectionFailure() -> R.string.mac_authentication_failed to RecoveryAction.RECONNECT
            needsLocalNetworkPermission() && reconnecting -> return waitForLocalNetworkPermission()
            needsLocalNetworkPermission() -> R.string.local_network_connection_failed to RecoveryAction.NETWORK_SETTINGS
            reconnecting -> return scheduleReconnect(afterFailure = true)
            else -> R.string.mac_connection_failed to RecoveryAction.RECONNECT
        }
        recoveryTarget = targetState?.resumableSelection
        stopSession(failed = true, retryAction = action)
        remote.status = message
    }

    private fun showProgress(message: Int) {
        runOnUiThread { if (active) remote.status = message }
    }

    private fun updateControlAvailability() {
        val available = active && firstFrameShown && captureRevision != null && !remote.connectionInterrupted
        remote.available = available && !switching
        if (!remote.available) {
            keyboard?.cancelPendingKeys()
            keyboard?.hidePreview()
            keyboard?.selectModifiers(0)
        }
        remote.videoReady = active && firstFrameShown
        remote.trackpadAvailable = available && remote.controlMode && viewport?.supportsTrackpad() == true
        remote.clipboardAvailable = remote.available && remote.controlMode && media?.pendingClipboardAction == null
        clipboard.update()
        setKeyboardCapture(remote.available && remote.controlMode)
    }

    // 操作中は⌘+←や⌘+Hなどをシステムの操作にせずMacへ送る。Escの長押しで利用者はいつでも解除できる。
    private fun setKeyboardCapture(enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA ||
            Build.VERSION.SDK_INT_FULL < Build.VERSION_CODES_FULL.BAKLAVA_1) return
        val attributes = window.attributes
        if (attributes.hasKeyboardCapture() == enabled) return
        attributes.setKeyboardCaptureEnabled(enabled)
        window.attributes = attributes
    }

    private fun setFullscreen(value: Boolean) {
        if (value && (!active || !firstFrameShown)) return
        if (remote.fullscreen == value) return
        remote.fullscreen = value
        scheduleWindowResize()
    }

    private fun requestKeyboardPreview(composition: Long?): Long? {
        if (!active || !remote.available || !remote.controlMode || !hasWindowFocus()) return null
        val revision = captureRevision ?: return null
        val sequence = controlSequence.next() ?: return null
        return sequence.takeIf { media?.requestPreview(KeyboardPreview(it, revision, composition ?: it, keyboard?.inputFocus)) == true }
    }

    private fun sendCommittedText(text: String, composition: Long?): Boolean {
        if (!active || !remote.controlMode) return false
        val revision = captureRevision
        val session = media
        val result = if (!firstFrameShown || revision == null || session == null) AndroidMediaSession.TextSubmission.UNAVAILABLE
        else {
            val batch = textMapper.messages(text, revision, composition, keyboard?.inputFocus)
            if (batch == null) AndroidMediaSession.TextSubmission.INVALID else session.sendText(batch)
        }
        val message = when (result) {
            AndroidMediaSession.TextSubmission.ACCEPTED -> return true
            AndroidMediaSession.TextSubmission.INVALID -> R.string.text_input_invalid
            AndroidMediaSession.TextSubmission.BUSY -> R.string.text_input_busy
            AndroidMediaSession.TextSubmission.UNAVAILABLE -> R.string.text_input_unavailable
        }
        if (active) messages.show(getString(message))
        return false
    }

    private fun sendRemoteKey(key: SpecialKey, modifiers: Int): Boolean {
        val revision = captureRevision ?: return false
        if (!active || !remote.controlMode || !firstFrameShown) return false
        if (keyboard?.finishComposition() == false) return false
        val sequence = controlSequence.next()
        val sent = sequence != null && media?.sendKey(KeyboardKey(sequence, revision, key, modifiers)) == true
        if (sent && key == SpecialKey.TAB && (modifiers == 0 || modifiers == 8)) keyboard?.expectFocus(sequence, fromTab = true)
        if (!sent) controlSendFailed()
        return sent
    }

    private fun sendClipboard(operation: ClipboardOperation): Boolean {
        if (!remote.available || !remote.controlMode || !hasWindowFocus()) return false
        val revision = captureRevision ?: return false
        val sequence = controlSequence.next() ?: return false
        if (media?.sendClipboard(ClipboardRequest(sequence, revision, operation)) != true) return false
        updateControlAvailability()
        return true
    }

    private fun showVideoStatistics() {
        if (!active || remote.statisticsMessage != null) return
        startVideoStatistics()
    }

    private fun startVideoStatistics() {
        statisticsUpdates?.cancel()
        remote.statisticsMessage = getString(R.string.statistics_loading)
        val current = media ?: run {
            remote.statisticsMessage = getString(R.string.statistics_unavailable)
            return
        }
        statisticsUpdates = lifecycleScope.launch {
            var previous: VideoStatistics? = null
            while (active && media === current) {
                val snapshot = current.videoStatistics()
                if (snapshot == null) {
                    remote.statisticsMessage = getString(R.string.statistics_unavailable)
                    break
                }
                remote.statisticsMessage = snapshot.message(this@VideoActivity, previous)
                previous = snapshot
                delay(1_000)
            }
        }
    }

    private fun pauseVideoStatistics() {
        if (remote.statisticsMessage == null) return
        statisticsUpdates?.cancel()
        remote.statisticsMessage = getString(R.string.statistics_loading)
    }

    private fun dismissVideoStatistics() {
        statisticsUpdates?.cancel()
        statisticsUpdates = null
        remote.statisticsMessage = null
    }

    private fun configureControlFeatures() {
        remote.trackpadEnabled = remote.controlMode && trackpadSelected && viewport?.supportsTrackpad() == true
        viewport?.setTrackpadMode(remote.trackpadEnabled)
        if (!remote.controlMode) {
            viewport?.contentDescription = getString(R.string.video_description)
            viewport?.onVideoHover = null
            viewport?.onVideoDrag = null
            viewport?.onLongPressReady = null
            remote.controlHelp = emptyList()
            return
        }
        val descriptions = mutableListOf(getString(if (remote.trackpadEnabled) R.string.control_trackpad else R.string.control_tap))
        descriptions.add(getString(R.string.control_double))
        descriptions.add(getString(R.string.control_long_press))
        if (remote.trackpadEnabled) descriptions.add(getString(R.string.control_two_finger_tap))
        descriptions.add(getString(R.string.control_drag))
        descriptions.add(getString(R.string.control_scroll))
        descriptions.add(getString(R.string.control_hover))
        descriptions.add(getString(R.string.control_zoom))
        remote.controlHelp = descriptions
        val surface = getString(if (remote.trackpadEnabled) R.string.trackpad else R.string.video_control_initial_description)
        viewport?.contentDescription = (listOf(surface) + descriptions).joinToString("。", postfix = "。")
        viewport?.onLongPressReady = { window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
        viewport?.onVideoHover = { x, y ->
            if (active && firstFrameShown) {
                val location = viewport?.mapTap(x, y, pointerRevision(), tapMapper)
                if (location != null) {
                    val move = PointerMove(location.sequence, location.captureRevision, location.x, location.y)
                    if (media?.sendPointer(move) != true) controlSendFailed()
                }
            }
        }
        viewport?.onVideoDrag = { phase, x, y ->
            val revision = pointerRevision()
            if (!active || !firstFrameShown || revision == null ||
                phase == PointerDrag.Phase.BEGIN && keyboard?.finishComposition() == false) false else {
                val location = viewport?.mapTap(x, y, revision, tapMapper)
                if (location == null) false else {
                    val drag = PointerDrag(location.sequence, location.captureRevision, location.x, location.y, phase, pointerModifiers())
                    val sent = media?.sendPointer(drag) == true
                    if (!sent) controlSendFailed()
                    sent
                }
            }
        }
    }

    // 画面の修飾キーは文字入力と同じく選んでいる間だけ、クリックやドラッグにも重ねる。
    private fun pointerModifiers() = (keyboard?.modifiers ?: 0) or (viewport?.heldModifiers ?: 0)

    private fun pointerRevision(): Long? {
        val revision = captureRevision ?: return null
        val layout = media?.pointerLayout ?: return revision
        // WebRTCの映像と操作チャネルの通知は前後する。新しい映像を表示するまでは座標を送らない。
        return layout.revision.takeIf { renderer?.isDisplaying(layout.width, layout.height) == true }
    }

    private fun sendPointerClick(x: Float, y: Float, button: PointerClick.Button, count: Int = 1): Boolean {
        if (!active || !remote.controlMode || !firstFrameShown) return false
        val revision = pointerRevision() ?: return false
        if (keyboard?.finishComposition() == false) return false
        val click = viewport?.mapTap(x, y, revision, tapMapper, button, count)?.copy(modifiers = pointerModifiers()) ?: return false
        val sent = media?.sendPointer(click) == true
        if (sent && button == PointerClick.Button.LEFT) keyboard?.expectFocus(click.sequence)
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
        if (target == null) RecoveryAction.SELECT_APP else RecoveryAction.RESUME

    private fun stopSession(failed: Boolean, retryAction: RecoveryAction = if (failed) RecoveryAction.SELECT_APP else RecoveryAction.RETURN_TO_MACS) {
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
        closeConnector()
        BackgroundRelease.close(current)
        remote.choosingTarget = false
        remote.trackpadSettings = null
        runCatching { media?.close() }
        media = null
        remote.connectionInterrupted = false
        captureRevision = null
        viewport?.onVideoHover = null
        clipboard.close()
        updateControlAvailability()
        keyboard?.close()
        keyboard = null
        remote.zoomAvailable = false
        remote.recoveryAction = if (sessionHost != null) retryAction else RecoveryAction.RETURN_TO_MACS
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
