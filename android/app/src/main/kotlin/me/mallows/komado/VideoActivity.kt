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
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import me.mallows.komado.network.DeviceAuthenticationRejected
import me.mallows.komado.network.HostPermissionException
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.network.AuthenticatedHostConnection
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowSize
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerScroll
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import me.mallows.komado.protocol.ClipboardOperation
import me.mallows.komado.security.DeviceSigningKey
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.UUID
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
    private class ApplicationPickerState(val applications: List<ApplicationInfo>, val launchable: Boolean) {
        val icons = mutableStateMapOf<Long, Bitmap>()
        val requestedIcons = mutableSetOf<Long>()
        val cancelled = AtomicBoolean(false)
        var loading by mutableStateOf(false)
    }
    private var applicationPicker: ApplicationPickerState? = null
    private class WindowPickerState(initial: List<WindowInfo>, val applications: MutableList<ApplicationInfo>) {
        val icons = mutableStateMapOf<Long, Bitmap>()
        val requestedIcons = mutableSetOf<Long>()
        val cancelled = AtomicBoolean(false)
        var windows by mutableStateOf(initial)
        var loading by mutableStateOf(false)
        var fetchingIcons = false
    }
    private var windowPicker: WindowPickerState? = null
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
        set(value) { remote.trackpadEnabled = value }
    private val fullscreenBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { setFullscreen(false) }
    }
    private var currentWindowId: Long? = null
    private var reloadWindowId: Long? = null
    private enum class ClipboardAction { GET, PREPARE_SEND, SEND, AUTO_START, AUTO_POLL, AUTO_PREPARE, AUTO_SEND }
    private var clipboardAction: ClipboardAction? = null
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
    private var firstFrameShown = false
    private enum class Target { MAIN, DISPLAY, APPLICATION, WINDOW }
    private sealed interface Selection {
        data object Main : Selection
        data class Display(val info: DisplayInfo) : Selection
        data class Application(val info: ApplicationInfo) : Selection
        data class Window(val info: WindowInfo) : Selection
    }
    @Volatile private var selected: Selection? = null
    private var sessionHost: Host? = null
    @Volatile private var reconnecting = false
    private var reconnectedSize: WindowSize? = null
    private val retryConnection = Runnable { reconnect() }
    private var nextTarget: Target? = null
    private var nextWholeApplication = false
    @Volatile private var switching = false
    @Volatile private var rendererGeneration = 0
    private var textDeliveryUnconfirmed = false
    private var lastVideoTapSent = false
    private var firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
    private val resizeForLayout = object : Runnable {
        override fun run() {
            if (!active || !remote.windowSelected || !remote.resizeWindow) return
            if (switching || !firstFrameShown || clipboardAction != null || media?.hasUnconfirmedText() != false) {
                mainHandler.postDelayed(this, 500)
                return
            }
            currentWindowId?.let { beginTargetSwitch(Target.WINDOW, it) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, fullscreenBack)
        controlMode = intent.getBooleanExtra(CONTROL_MODE, false)
        val host = runCatching { HostStore(applicationContext).load().firstOrNull { it.id == intent.getStringExtra(HOST_ID) } }.getOrNull()
        val pairing = host?.pairing
        remote.hostName = host?.name.orEmpty()
        remote.controlMode = controlMode
        try {
            val video = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    if (switching) return
                    val generation = rendererGeneration
                    runOnUiThread {
                        if (active && !switching && generation == rendererGeneration) {
                            firstFrameShown = true
                            reconnecting = false
                            mainHandler.removeCallbacks(retryConnection)
                            firstFrameDeadline.finish()
                            remote.status = R.string.screen_connected
                            updateControlAvailability()
                        }
                    }
                }
                override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                    if (switching) return
                    val generation = rendererGeneration
                    runOnUiThread {
                        if (active && !switching && generation == rendererGeneration) {
                            viewport?.setFrameSize(width, height, rotation)
                            val valid = width > 0 && height > 0 && rotation in listOf(0, 90, 180, 270)
                            remote.zoomAvailable = valid
                            if (trackpadEnabled && viewport?.supportsTrackpad() != true) {
                                viewport?.setTrackpadMode(false)
                                trackpadEnabled = false
                                configureControlFeatures()
                            }
                            updateControlAvailability()
                        }
                    }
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
                if (active && controlMode && firstFrameShown && dx.isFinite() && dy.isFinite()) {
                    val horizontal = (dx / resources.displayMetrics.density).roundToInt().coerceIn(-120, 120)
                    val vertical = (dy / resources.displayMetrics.density).roundToInt().coerceIn(-120, 120)
                    if (horizontal != 0 || vertical != 0) {
                        val location = viewport?.mapTap(x, y, captureRevision, tapMapper)
                        if (location != null) {
                            val scroll = PointerScroll(location.sequence, location.captureRevision, location.x, location.y, horizontal, vertical)
                            if (media?.sendScroll(scroll) != true) stopSession(failed = true)
                        }
                    }
                }
            }
        } catch (_: Exception) { active = false; remote.status = R.string.screen_failed }
        if (controlMode) {
            keyboard = RemoteKeyboardView(this, sendKey = ::sendRemoteKey, sendText = { text ->
                if (!active || !firstFrameShown) false else
                    textMapper.send(text, captureRevision, { media?.sendText(it) == true },
                        { if (active) { textDeliveryUnconfirmed = true; stopSession(failed = true) } })
            })
        }
        if (intent.getBooleanExtra(CHOOSE_APPLICATION, false)) {
            showingApplicationPicker = true
            setContent { SelectionTheme { ConnectingScreen(host?.name.orEmpty(), onBack = { finish() }) } }
        } else renderRemoteScreen()
        if (host == null || pairing == null || !active) {
            stopSession(failed = true)
            return
        }
        sessionHost = host
        executor.execute {
            try {
                val established = AuthenticatedHostConnection.reconnect(host.address, host.port, hexBytes(pairing.fingerprint),
                    UUID.fromString(pairing.deviceID), DeviceSigningKey(pairing.keyAlias))
                val keep = synchronized(lock) {
                    if (!active) false else { connection = established; true }
                }
                if (!keep) { established.close(); return@execute }
                runCatching { HostStore(applicationContext).recordConnection(host, System.currentTimeMillis()) }
                val target = when {
                    intent.getBooleanExtra(CHOOSE_APPLICATION, false) -> Target.APPLICATION
                    intent.getBooleanExtra(CHOOSE_DISPLAY, false) -> Target.DISPLAY
                    else -> Target.MAIN
                }
                prepareTarget(established, target)
            } catch (error: Exception) {
                runOnUiThread { if (active) stopAfterAuthenticationFailure(registrationError(error)) }
            }
        }
    }

    private fun prepareTarget(established: AuthenticatedHostConnection, target: Target,
                              reload: Long? = null, size: WindowSize? = null, expectedApplication: String? = null,
                              expectedApplicationId: Long? = null, wholeApplication: Boolean = false) {
        when (target) {
            Target.MAIN -> {
                selected = Selection.Main
                startMedia(established, null)
            }
            Target.DISPLAY -> {
                showProgress(R.string.screen_list_waiting)
                val displays = try { established.listDisplays() } catch (error: Exception) {
                    runOnUiThread { if (active) { stopSession(failed = true); remote.status = failureStatus(error, R.string.screen_selection_failed) } }
                    return
                }
                runOnUiThread { if (active) { remote.status = R.string.screen_choosing; chooseDisplay(established, displays) } }
            }
            Target.APPLICATION -> {
                showProgress(R.string.application_list_waiting)
                val applications = try { established.listApplications() } catch (error: Exception) {
                    runOnUiThread { if (active) { stopSession(failed = true); remote.status = failureStatus(error, R.string.application_selection_failed) } }
                    return
                }
                val windows = if (!wholeApplication) try { established.listWindows() } catch (error: Exception) {
                    runOnUiThread { if (active) { stopSession(failed = true); remote.status = failureStatus(error, R.string.window_selection_failed) } }
                    return
                } else emptyList()
                runOnUiThread {
                    if (active) {
                        if (wholeApplication) {
                            remote.status = R.string.application_choosing
                            chooseApplication(established, applications, wholeApplication = true)
                        } else {
                            remote.status = R.string.application_choosing
                            chooseWindows(established, applications, windows)
                        }
                    }
                }
            }
            Target.WINDOW -> {
                if (!reconnecting) showProgress(R.string.window_list_waiting)
                val windows = try { established.listWindows() } catch (error: Exception) {
                    if (reconnecting) { signalingFailed(established, error); return }
                    runOnUiThread { if (isCurrent(established)) { stopSession(failed = true); remote.status = failureStatus(error, R.string.window_selection_failed) } }
                    return
                }
                val window = windows.firstOrNull {
                    it.id == reload && (expectedApplication == null || it.application == expectedApplication) &&
                        (expectedApplicationId == null || it.applicationId == expectedApplicationId)
                }
                if (window == null) {
                    runOnUiThread {
                        if (isCurrent(established)) {
                            reconnecting = false
                            reconnectedSize = null
                            selected = null
                            currentWindowId = null
                            remote.windowSelected = false
                            Toast.makeText(this, R.string.window_no_longer_available, Toast.LENGTH_SHORT).show()
                            chooseWindows(established, emptyList(), windows)
                        }
                    }
                    return
                }
                selected = Selection.Window(window)
                startMedia(established, null, window.id, size)

            }
        }
    }

    private fun showTargetChoices() {
        if (active && !switching) remote.choosingTarget = true
    }

    private fun beginTargetSwitch(target: Target, reload: Long? = null, wholeApplication: Boolean = false) {
        if (!active || switching) return
        val current = synchronized(lock) { connection } ?: return
        if (clipboardAction != null || media?.hasUnconfirmedText() != false) {
            if (reload != null) mainHandler.postDelayed(resizeForLayout, 500)
            else Toast.makeText(this, R.string.switch_waiting_input, Toast.LENGTH_SHORT).show()
            return
        }
        mainHandler.removeCallbacks(resizeForLayout)
        nextTarget = target
        nextWholeApplication = wholeApplication
        reloadWindowId = reload
        switching = true
        rendererGeneration++
        firstFrameShown = false
        captureRevision = null
        firstFrameDeadline.finish()
        keyboard?.clearFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        suspendAutomaticClipboard()
        updateControlAvailability()
        remote.status = R.string.switching_target
        switchExecutor.execute { try { current.requestMediaStop() } catch (_: Exception) { showFailure() } }
    }

    private fun desiredWindowSize(): WindowSize? {
        if (!remote.resizeWindow) return null
        val view = viewport ?: return null
        if (view.width !in 1..65_535 || view.height !in 1..65_535) return null
        return WindowSize(view.width, view.height)
    }

    private fun finishTargetSwitch(established: AuthenticatedHostConnection) {
        if (!active || !switching || synchronized(lock) { connection !== established }) return
        val target = nextTarget ?: run { stopSession(failed = true); return }
        nextTarget = null
        val wholeApplication = nextWholeApplication
        nextWholeApplication = false
        val reload = reloadWindowId
        reloadWindowId = null
        media?.close()
        media = null
        try { renderer?.reset() } catch (_: Exception) { stopSession(failed = true); return }
        switching = false
        remote.windowSelected = controlMode && target == Target.WINDOW
        if (reload == null) currentWindowId = null
        firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
        viewport?.setTrackpadMode(false)
        trackpadEnabled = false
        remote.zoomAvailable = false
        if (automaticWanted && hasWindowFocus()) beginAutomaticClipboard()
        val size = if (reload != null) desiredWindowSize() else null
        val window = if (reload != null) (selected as? Selection.Window)?.info else null
        executor.execute { prepareTarget(established, target, reload, size, window?.application, window?.applicationId,
            wholeApplication = wholeApplication) }
    }

    private fun chooseDisplay(established: AuthenticatedHostConnection, displays: List<DisplayInfo>) {
        if (isCurrent(established)) remote.displays = displays
    }

    private fun openWindow(established: AuthenticatedHostConnection, window: WindowInfo) {
        remote.windowSelected = controlMode
        selected = Selection.Window(window)
        currentWindowId = window.id
        val size = desiredWindowSize()
        if (active) executor.execute { prepareTarget(established, Target.WINDOW, window.id, size, window.application, window.applicationId) }
    }

    private fun stopWindowWatch() {
        val watch = windowWatch ?: return
        windowWatch = null
        watch.stop()
    }

    private fun prepareLaunchableApplications(established: AuthenticatedHostConnection, wholeApplication: Boolean = false) {
        showProgress(R.string.launch_list_waiting)
        val applications = try { established.listLaunchableApplications() } catch (error: Exception) {
            runOnUiThread { if (active) { stopSession(failed = true); remote.status = failureStatus(error, R.string.application_selection_failed) } }
            return
        }
        runOnUiThread { if (active) chooseApplication(established, applications, launchable = true, wholeApplication = wholeApplication) }
    }

    private fun chooseWindows(established: AuthenticatedHostConnection, applications: List<ApplicationInfo>, windows: List<WindowInfo>) {
        applicationPicker?.cancelled?.set(true)
        applicationPicker = null
        windowPicker?.cancelled?.set(true)
        stopWindowWatch()
        val picker = WindowPickerState(windows, applications.toMutableList())
        windowPicker = picker
        showingApplicationPicker = true
        setContent {
            SelectionTheme {
                BackHandler { finish() }
                WindowSelectionScreen(hostName = sessionHost?.name.orEmpty(), windows = picker.windows, icons = picker.icons,
                    loading = picker.loading, canControl = controlMode, onBack = { finish() },
                    onLaunch = {
                        picker.cancelled.set(true)
                        stopWindowWatch()
                        executor.execute { prepareLaunchableApplications(established) }
                    },
                    onDesktop = {
                        showRemoteView()
                        remote.windowSelected = false
                        selected = Selection.Main
                        executor.execute { startMedia(established, null) }
                    },
                    onWindow = { window -> showRemoteView(); openWindow(established, window) },
                    onWindowAction = { window, action ->
                        stopWindowWatch()
                        picker.loading = true
                        executor.execute {
                            val result = runCatching {
                                val current = established.listWindows().any { it.id == window.id && it.applicationId == window.applicationId }
                                val success = current && established.performWindowAction(window.id, action)
                                success to established.listWindows()
                            }
                            runOnUiThread {
                                if (active && windowPicker === picker && !picker.cancelled.get()) {
                                    picker.loading = false
                                    result.onSuccess { (success, updated) ->
                                        picker.windows = updated
                                        Toast.makeText(this, if (success) R.string.window_action_sent else R.string.window_action_failed, Toast.LENGTH_SHORT).show()
                                        refreshWindowIcons(established, picker)
                                    }.onFailure { stopSession(failed = true); remote.status = failureStatus(it, R.string.window_selection_failed) }
                                }
                            }
                        }
                    })
            }
        }
        refreshWindowIcons(established, picker)
    }

    private fun refreshWindowIcons(established: AuthenticatedHostConnection, picker: WindowPickerState) {
        if (picker.fetchingIcons || picker.loading || picker.cancelled.get()) return
        val missing = picker.windows.map { it.applicationId }.distinct().filter { it !in picker.requestedIcons }
        if (missing.isEmpty()) {
            if (windowWatch == null) watchWindows(established, picker)
            return
        }
        picker.requestedIcons.addAll(missing)
        picker.fetchingIcons = true
        stopWindowWatch()
        executor.execute {
            val result = runCatching {
                if (missing.any { id -> picker.applications.none { it.id == id } }) {
                    picker.applications.clear()
                    picker.applications.addAll(established.listApplications())
                }
                val icons = mutableMapOf<Long, Bitmap>()
                for (id in missing) {
                    if (picker.cancelled.get()) break
                    if (picker.applications.none { it.id == id }) continue
                    val bytes = established.applicationIcon(id)
                    if (bytes.isEmpty()) continue
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth in 1..96 && bounds.outHeight in 1..96) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { icons[id] = it }
                    }
                }
                icons to if (picker.cancelled.get()) emptyList() else established.listWindows()
            }
            runOnUiThread {
                if (active && windowPicker === picker && !picker.cancelled.get()) {
                    picker.fetchingIcons = false
                    result.onSuccess { (icons, updated) ->
                        picker.icons.putAll(icons)
                        picker.windows = updated
                        refreshWindowIcons(established, picker)
                    }.onFailure { stopSession(failed = true); remote.status = failureStatus(it, R.string.window_selection_failed) }
                }
            }
        }
    }

    private fun watchWindows(established: AuthenticatedHostConnection, picker: WindowPickerState) {
        lateinit var watch: AuthenticatedHostConnection.WindowWatch
        watch = established.watchWindows(onWindows = { windows ->
            runOnUiThread {
                if (active && windowPicker === picker && windowWatch === watch) {
                    picker.windows = windows
                    refreshWindowIcons(established, picker)
                }
            }
        }, onFailure = { error ->
            runOnUiThread {
                if (active && windowPicker === picker && windowWatch === watch) {
                    stopSession(failed = true)
                    remote.status = failureStatus(error, R.string.window_selection_failed)
                }
            }
        })
        windowWatch = watch
    }

    private fun chooseApplication(established: AuthenticatedHostConnection, applications: List<ApplicationInfo>,
                                  launchable: Boolean = false, wholeApplication: Boolean = false) {
        windowPicker?.cancelled?.set(true)
        windowPicker = null
        applicationPicker?.cancelled?.set(true)
        stopWindowWatch()
        val picker = ApplicationPickerState(applications, launchable)
        applicationPicker = picker
        showingApplicationPicker = true
        fun reload(launch: Boolean) {
            picker.loading = true
            picker.cancelled.set(true)
            stopWindowWatch()
            executor.execute {
                if (launch) prepareLaunchableApplications(established, wholeApplication) else prepareTarget(established, Target.APPLICATION, wholeApplication = wholeApplication)
            }
        }
        fun back() {
            if (launchable) reload(false) else finish()
        }
        setContent {
            SelectionTheme {
                BackHandler { back() }
                ApplicationSelectionScreen(
                    hostName = sessionHost?.name.orEmpty(), applications = picker.applications,
                    icons = picker.icons, loading = picker.loading, launchable = launchable, canLaunch = controlMode,
                    onBack = { back() }, onRefresh = { reload(launchable) }, onLaunch = { reload(true) },
                    onDesktop = {
                        showRemoteView()
                        remote.windowSelected = false
                        selected = Selection.Main
                        executor.execute { startMedia(established, null) }
                    },
                    onApplication = { application ->
                        picker.loading = true
                        executor.execute {
                            if (launchable) {
                                val success = try { established.launchApplication(application.id) } catch (_: Exception) { showFailure(); return@execute }
                                runOnUiThread { if (active) Toast.makeText(this, if (success) R.string.launch_succeeded else R.string.launch_failed, Toast.LENGTH_LONG).show() }
                                if (success) prepareTarget(established, Target.APPLICATION, wholeApplication = wholeApplication)
                                else prepareLaunchableApplications(established, wholeApplication)
                            } else {
                                runOnUiThread {
                                    if (active && applicationPicker === picker) {
                                        showRemoteView()
                                        selected = Selection.Application(application)
                                        executor.execute { startMedia(established, null, applicationId = application.id) }
                                    }
                                }
                            }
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
            if (!active || picker.cancelled.get()) return@execute
            val bytes = try {
                if (picker.launchable) established.launchableApplicationIcon(application.id) else established.applicationIcon(application.id)
            } catch (_: Exception) {
                if (!picker.cancelled.get()) showFailure()
                return@execute
            }
            if (bytes.isEmpty()) return@execute
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth !in 1..96 || options.outHeight !in 1..96) return@execute
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
            runOnUiThread { if (active && !picker.cancelled.get() && applicationPicker === picker) picker.icons[application.id] = bitmap }
        }
    }

    private fun showRemoteView() {
        applicationPicker?.cancelled?.set(true)
        applicationPicker = null
        windowPicker?.cancelled?.set(true)
        windowPicker = null
        stopWindowWatch()
        if (showingApplicationPicker) {
            showingApplicationPicker = false
            renderRemoteScreen()
        }
    }

    private fun renderRemoteScreen() {
        val actions = RemoteScreenActions(
            back = { if (remote.available) beginTargetSwitch(Target.APPLICATION) else finish() },
            close = { finish() },
            retry = {
                sessionHost?.let { host ->
                    startActivity(Intent(this, VideoActivity::class.java).putExtra(HOST_ID, host.id)
                        .putExtra(CHOOSE_APPLICATION, true).putExtra(CONTROL_MODE, controlMode))
                    finish()
                }
            },
            applications = { beginTargetSwitch(Target.APPLICATION) },
            keyboard = { keyboard?.showKeyboard() },
            trackpad = {
                trackpadEnabled = !trackpadEnabled
                viewport?.setTrackpadMode(trackpadEnabled)
                configureControlFeatures()
                updateControlAvailability()
            },
            target = { showTargetChoices() },
            chooseTarget = { index ->
                remote.choosingTarget = false
                beginTargetSwitch(Target.entries[index], wholeApplication = index == 2)
            },
            dismissTarget = { remote.choosingTarget = false },
            chooseDisplay = { display ->
                remote.displays = null
                val established = synchronized(lock) { connection }
                if (active && established != null) {
                    selected = Selection.Display(display)
                    executor.execute { startMedia(established, display.id) }
                }
            },
            dismissDisplays = { remote.displays = null; finish() },
            sendClipboard = { requestClipboard(get = false) },
            receiveClipboard = { requestClipboard(get = true) },
            automaticClipboard = { enabled ->
                automaticWanted = enabled
                if (enabled) beginAutomaticClipboard() else suspendAutomaticClipboard()
            },
            resizeWindow = { enabled ->
                if (clipboardAction != null || media?.hasUnconfirmedText() != false) {
                    Toast.makeText(this, R.string.switch_waiting_input, Toast.LENGTH_SHORT).show()
                } else {
                    remote.resizeWindow = enabled
                    currentWindowId?.let { beginTargetSwitch(Target.WINDOW, it) }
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
        setContent { SelectionTheme { RemoteScreen(remote, renderer, viewport, keyboard, actions) } }
    }

    @Composable
    private fun SelectionTheme(content: @Composable () -> Unit) {
        val dark = isSystemInDarkTheme()
        SideEffect { WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark }
        KomadoTheme(content)
    }

    private fun startMedia(established: AuthenticatedHostConnection, displayId: Long?, windowId: Long? = null,
                           size: WindowSize? = null, applicationId: Long? = null) {
        if (!isCurrent(established)) return
        runOnUiThread {
            when (val target = selected) {
                Selection.Main -> { remote.title = getString(R.string.open_desktop); remote.subtitle = remote.hostName }
                is Selection.Display -> { remote.title = target.info.name; remote.subtitle = remote.hostName }
                is Selection.Application -> { remote.title = target.info.name; remote.subtitle = "" }
                is Selection.Window -> { remote.title = target.info.application; remote.subtitle = target.info.title }
                null -> Unit
            }
        }
        if (!reconnecting) showProgress(R.string.screen_waiting)
        try {
            established.requestMedia(displayId, windowId, control = controlMode, windowSize = size, applicationId = applicationId)
            val offer = established.receiveOffer()
            runOnUiThread {
                if (!isCurrent(established)) return@runOnUiThread
                try {
                    if (controlMode) configureControlFeatures()
                    var owner: AndroidMediaSession? = null
                    val session = AndroidMediaSession(applicationContext, object : AndroidMediaSession.Listener {
                        override fun onAnswer(sdp: String) {
                            if (!isCurrent(established)) return
                            executor.execute {
                                try {
                                    if (!isCurrent(established)) return@execute
                                    established.sendAnswer(sdp)
                                    if (established.awaitClosure()) runOnUiThread { finishTargetSwitch(established) }
                                    else connectionLost(established)
                                } catch (error: Exception) { signalingFailed(established, error) }
                            }
                        }
                        override fun onCaptureReady(revision: Long) {
                            if (switching || !isCurrent(established)) return
                            captureRevision = revision
                            firstFrameDeadline.start()
                            updateControlAvailability()
                        }
                        override fun onVideo(track: VideoTrack?) {
                            if ((isCurrent(established) || (track == null && media === owner)) && (!switching || track == null)) renderer?.show(track)
                        }
                        override fun onFailure() { if (isCurrent(established) && !switching) stopSession(failed = true) }
                        override fun onTransportFailure() { if (!switching) connectionLost(established) }
                        override fun onTextDeliveryUnconfirmed() {
                            if (!isCurrent(established)) return
                            textDeliveryUnconfirmed = true
                            remote.status = R.string.text_delivery_unconfirmed
                        }
                        override fun onClipboardResponse(response: ClipboardResponse) { if (isCurrent(established)) handleClipboardResponse(response) }
                    }, requireNotNull(renderer).eglContext)
                    owner = session
                    media = session
                    session.acceptOffer(offer)
                } catch (_: Exception) { stopSession(failed = true) }
            }
        } catch (error: Exception) { signalingFailed(established, error) }
    }

    private fun isCurrent(established: AuthenticatedHostConnection): Boolean =
        synchronized(lock) { active && connection === established }

    private fun failureStatus(error: Throwable, fallback: Int): Int = when ((error as? HostPermissionException)?.permission) {
        HostPermission.SCREEN_RECORDING -> R.string.mac_screen_recording_required
        HostPermission.ACCESSIBILITY -> R.string.mac_accessibility_required
        null -> fallback
    }

    private fun signalingFailed(established: AuthenticatedHostConnection, error: Exception) {
        if (error is EOFException || error is SocketException || error is SocketTimeoutException ||
            (error is SSLException && error !is SSLHandshakeException)) connectionLost(established)
        else runOnUiThread {
            if (isCurrent(established)) {
                stopSession(failed = true)
                remote.status = failureStatus(error, remote.status)
            }
        }
    }

    private fun firstFrameTimedOut() {
        val current = synchronized(lock) { connection }
        if (reconnecting && current != null) connectionLost(current)
        else if (active) {
            stopSession(failed = true)
            remote.status = R.string.first_frame_unavailable
        }
    }

    private fun connectionLost(established: AuthenticatedHostConnection) {
        runOnUiThread {
            if (!isCurrent(established)) return@runOnUiThread
            if (switching || selected == null || (!firstFrameShown && !reconnecting) || media?.hasUnconfirmedText() == true) {
                stopSession(failed = true)
                return@runOnUiThread
            }
            val retryDelay = if (reconnecting) 8_000L else 1_000L
            if (!reconnecting) reconnectedSize = if (selected is Selection.Window) desiredWindowSize() else null
            reconnecting = true
            setFullscreen(false)
            rendererGeneration++
            firstFrameShown = false
            lastVideoTapSent = false
            captureRevision = null
            firstFrameDeadline.finish()
            keyboard?.clearFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
            viewport?.setTrackpadMode(false)
            trackpadEnabled = false
                automaticWanted = false
            suspendAutomaticClipboard()
            clipboardAction = null
            removeClipboardListener()
            mainHandler.removeCallbacks(resizeForLayout)
            runCatching { media?.close() }
            media = null
            synchronized(lock) { if (connection === established) connection = null }
            runCatching { established.close() }
            try { renderer?.reset() } catch (_: Exception) { stopSession(failed = true); return@runOnUiThread }
            firstFrameDeadline = FirstFrameDeadline(mainHandler) { firstFrameTimedOut() }
            updateControlAvailability()
            remote.status = R.string.screen_reconnecting
            mainHandler.removeCallbacks(retryConnection)
            mainHandler.postDelayed(retryConnection, retryDelay)
        }
    }

    private fun reconnectTargetUnavailable(established: AuthenticatedHostConnection) {
        runOnUiThread {
            if (isCurrent(established)) {
                stopSession(failed = true)
                remote.status = R.string.reconnect_target_unavailable
            }
        }
    }

    private fun reconnect() {
        val host = sessionHost ?: return stopSession(failed = true)
        val pairing = host.pairing ?: return stopSession(failed = true)
        val target = selected ?: return stopSession(failed = true)
        val size = reconnectedSize
        if (!active || !reconnecting) return
        executor.execute {
            try {
                val established = AuthenticatedHostConnection.reconnect(host.address, host.port, hexBytes(pairing.fingerprint),
                    UUID.fromString(pairing.deviceID), DeviceSigningKey(pairing.keyAlias))
                val keep = synchronized(lock) {
                    if (!active || !reconnecting || connection != null) false else { connection = established; true }
                }
                if (!keep) { established.close(); return@execute }
                runCatching { HostStore(applicationContext).recordConnection(host, System.currentTimeMillis()) }
                if (!established.canResume()) {
                    runOnUiThread { if (isCurrent(established)) { stopSession(failed = false); remote.status = R.string.reconnect_stopped } }
                    return@execute
                }
                when (target) {
                    Selection.Main -> startMedia(established, null)
                    is Selection.Window -> prepareTarget(established, Target.WINDOW, target.info.id, size,
                        target.info.application, target.info.applicationId)
                    is Selection.Display -> {
                        if (established.listDisplays().any { it.id == target.info.id }) startMedia(established, target.info.id)
                        else reconnectTargetUnavailable(established)
                    }
                    is Selection.Application -> {
                        if (established.listApplications().any { it.id == target.info.id && it.name == target.info.name }) {
                            startMedia(established, null, applicationId = target.info.id)
                        } else reconnectTargetUnavailable(established)
                    }
                }
            } catch (error: Exception) {
                val current = synchronized(lock) { connection }
                if (current != null) signalingFailed(current, error)
                else runOnUiThread {
                    if (active && reconnecting) {
                        val message = registrationError(error)
                        if (message != null || error is SSLHandshakeException || error is SecurityException) {
                            stopAfterAuthenticationFailure(message)
                        } else {
                            remote.status = R.string.screen_reconnecting
                            mainHandler.postDelayed(retryConnection, 8_000)
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!automaticWanted) return
        if (hasFocus) beginAutomaticClipboard() else suspendAutomaticClipboard()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduleWindowResize()
    }

    private fun scheduleWindowResize() {
        mainHandler.removeCallbacks(resizeForLayout)
        if (remote.windowSelected && remote.resizeWindow) mainHandler.postDelayed(resizeForLayout, 500)
    }

    override fun onStop() {
        stopSession(failed = false)
        super.onStop()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        switchExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun registrationError(error: Exception): Int? = when {
        error is DeviceAuthenticationRejected -> R.string.device_authentication_rejected
        error is SSLHandshakeException && generateSequence<Throwable>(error) { it.cause }.any { it is CertificateException } ->
            R.string.host_certificate_untrusted
        else -> null
    }

    private fun stopAfterAuthenticationFailure(message: Int?) {
        stopSession(failed = true)
        if (message != null) {
            remote.retryAvailable = false
            remote.status = message
        }
    }

    private fun showFailure() {
        runOnUiThread { if (active) stopSession(failed = true) }
    }

    private fun showProgress(message: Int) {
        runOnUiThread { if (active) remote.status = message }
    }

    private fun updateControlAvailability() {
        val available = active && firstFrameShown && captureRevision != null
        remote.available = available && !switching
        remote.videoReady = active && firstFrameShown
        remote.trackpadAvailable = available && viewport?.supportsTrackpad() == true
        remote.clipboardAvailable = available && controlMode && clipboardAction == null
    }

    private fun setFullscreen(value: Boolean) {
        if (value && (!active || !firstFrameShown)) return
        if (remote.fullscreen == value) return
        remote.fullscreen = value
        fullscreenBack.isEnabled = value
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (value) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        scheduleWindowResize()
    }

    private fun sendRemoteKey(key: SpecialKey, modifiers: Int): Boolean {
        val revision = captureRevision ?: return false
        if (!active || !firstFrameShown) return false
        val sequence = controlSequence.next()
        val sent = sequence != null && media?.sendKey(KeyboardKey(sequence, revision, key, modifiers)) == true
        if (!sent && active) stopSession(failed = true)
        return sent
    }

    private fun requestClipboard(get: Boolean) {
        if (!active || !hasWindowFocus() || clipboardAction != null) return
        val revision = captureRevision ?: return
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
        guard.afterRegistration(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
        val operation = if (get) ClipboardOperation.Get else ClipboardOperation.Prepare
        if (media?.sendClipboard(ClipboardRequest(sequence, revision, operation)) != true) {
            removeClipboardListener(); showClipboardMessage(R.string.clipboard_unavailable); return
        }
        clipboardAction = if (get) ClipboardAction.GET else ClipboardAction.PREPARE_SEND
        updateControlAvailability()
    }

    private fun handleClipboardResponse(response: ClipboardResponse) {
        val action = clipboardAction ?: return
        clipboardAction = null
        if (action in setOf(ClipboardAction.AUTO_START, ClipboardAction.AUTO_POLL, ClipboardAction.AUTO_PREPARE, ClipboardAction.AUTO_SEND)) {
            handleAutomaticClipboardResponse(action, response.result)
            updateControlAvailability()
            return
        }
        scheduleAutomaticClipboard()
        val changed = clipboardChangeGuard?.changed != false
        if (action == ClipboardAction.PREPARE_SEND && response.result == ClipboardResult.Ready) {
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = if (active && hasWindowFocus() && !changed) ClipboardContent.text(runCatching { manager.primaryClip }.getOrNull()) else null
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
            showClipboardMessage(if (changed) R.string.clipboard_changed else R.string.clipboard_unavailable)
            return
        }
        removeClipboardListener()
        updateControlAvailability()
        val message = when (val result = response.result) {
            ClipboardResult.Ok -> if (action == ClipboardAction.SEND) R.string.clipboard_sent else R.string.clipboard_unavailable
            ClipboardResult.Ready, ClipboardResult.Started, ClipboardResult.Unchanged -> R.string.clipboard_unavailable
            ClipboardResult.Busy -> R.string.clipboard_busy
            ClipboardResult.Unavailable -> R.string.clipboard_unavailable
            is ClipboardResult.Text -> {
                val clip = if (action == ClipboardAction.GET && active && hasWindowFocus() && !changed)
                    ClipboardContent.remote(result.value, getString(R.string.clipboard_label)) else null
                val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                if (changed && action == ClipboardAction.GET) R.string.clipboard_changed
                else if (clip != null && runCatching { manager.setPrimaryClip(clip) }.isSuccess) R.string.clipboard_received
                else R.string.clipboard_unavailable
            }
        }
        showClipboardMessage(message)
    }

    private fun beginAutomaticClipboard() {
        suspendAutomaticClipboard()
        if (!automaticWanted || !active || !hasWindowFocus()) return
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val state = AutomaticClipboardState(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            val description = runCatching { manager.primaryClipDescription }.getOrNull()
            state.changed(description?.timestamp, ClipboardContent.automaticAllowed(description))
            scheduleAutomaticClipboard()
        }
        if (runCatching { manager.addPrimaryClipChangedListener(listener) }.isFailure) {
            disableAutomaticClipboard()
            return
        }
        automaticState = state
        automaticListener = listener
        state.reset(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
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

    private fun disableAutomaticClipboard() {
        automaticWanted = false
        suspendAutomaticClipboard()
        showClipboardMessage(R.string.clipboard_automatic_unavailable)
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
        val descriptionResult = runCatching { manager.primaryClipDescription }
        if (descriptionResult.isFailure) { disableAutomaticClipboard(); return }
        val description = descriptionResult.getOrNull()
        val currentTimestamp = description?.timestamp
        when {
            result == ClipboardResult.Unavailable -> { disableAutomaticClipboard(); return }
            result == ClipboardResult.Busy -> Unit
            action == ClipboardAction.AUTO_START && result == ClipboardResult.Started -> automaticStarted = true
            action == ClipboardAction.AUTO_PREPARE && result == ClipboardResult.Ready -> {
                if (state.dirty && state.matches(automaticRequestTimestamp) && state.matches(currentTimestamp) &&
                    ClipboardContent.automaticAllowed(description)) {
                    val clip = runCatching { manager.primaryClip }.getOrNull()
                    val text = if (ClipboardContent.automaticAllowed(clip?.description) &&
                        clip?.description?.timestamp == automaticRequestTimestamp) ClipboardContent.text(clip) else null
                    if (text != null && sendAutomaticClipboard(ClipboardAction.AUTO_SEND, ClipboardOperation.AutoSet(text))) return
                }
                state.delivered(automaticRequestTimestamp)
            }
            action == ClipboardAction.AUTO_SEND && result == ClipboardResult.Ok -> state.delivered(automaticRequestTimestamp)
            action == ClipboardAction.AUTO_POLL && result is ClipboardResult.Text -> {
                val unchanged = if (description == null) state.timestamp == null && automaticRequestTimestamp == null
                    else state.matches(currentTimestamp) && state.matches(automaticRequestTimestamp)
                if (!state.dirty && unchanged) {
                    val clip = ClipboardContent.remote(result.value, getString(R.string.clipboard_label))
                    if (clip != null && runCatching { manager.setPrimaryClip(clip) }.isSuccess) {
                        val updated = runCatching { manager.primaryClipDescription }.getOrNull()
                        state.reset(updated?.timestamp)
                    }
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
        val generation = ++statisticsGeneration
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
                        val packetLoss = snapshot.packetLossPercent?.let { getString(R.string.statistics_percent_value, it) } ?: unknown
                        val dropped = snapshot.framesDropped?.let { getString(R.string.statistics_count_value, it) } ?: unknown
                        val bitrate = previous?.let { snapshot.receiveBitsPerSecond(it) }
                            ?.let { getString(R.string.statistics_bitrate_value, it / 1_000_000) } ?: unknown
                        remote.statisticsMessage = getString(R.string.statistics_message, size, fps, rtt,
                            snapshot.codec ?: unknown, snapshot.decoder ?: unknown, packetLoss, dropped, bitrate,
                            snapshot.iceState ?: unknown)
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

    private fun dismissVideoStatistics() {
        statisticsGeneration++
        statisticsTimeout?.let { mainHandler.removeCallbacks(it) }
        statisticsRefresh?.let { mainHandler.removeCallbacks(it) }
        statisticsTimeout = null
        statisticsRefresh = null
        remote.statisticsMessage = null
    }

    private fun configureControlFeatures() {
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
                    if (media?.sendMove(move) != true) stopSession(failed = true)
                }
            }
        }
        viewport?.onVideoDrag = { phase, x, y ->
            if (!active || !firstFrameShown) false else {
                val location = viewport?.mapTap(x, y, captureRevision, tapMapper)
                if (location == null) false else {
                    val drag = PointerDrag(location.sequence, location.captureRevision, location.x, location.y, phase)
                    val sent = media?.sendDrag(drag) == true
                    if (!sent) stopSession(failed = true)
                    sent
                }
            }
        }
    }

    private fun sendPointerClick(x: Float, y: Float, button: PointerClick.Button, count: Int = 1): Boolean {
        if (!active || !controlMode || !firstFrameShown) return false
        val click = viewport?.mapTap(x, y, captureRevision, tapMapper, button, count) ?: return false
        val sent = media?.sendClick(click) == true
        if (!sent) stopSession(failed = true)
        return sent
    }

    private fun stopSession(failed: Boolean) {
        setFullscreen(false)
        showRemoteView()
        reconnecting = false
        mainHandler.removeCallbacks(retryConnection)
        textDeliveryUnconfirmed = textDeliveryUnconfirmed || media?.hasUnconfirmedText() == true
        firstFrameDeadline.finish()
        val current = synchronized(lock) {
            active = false
            val old = connection
            connection = null
            old
        }
        switching = false
        nextTarget = null
        nextWholeApplication = false
        reloadWindowId = null
        currentWindowId = null
        windowWatch = null
        mainHandler.removeCallbacks(resizeForLayout)
        runCatching { current?.close() }
        remote.choosingTarget = false
        remote.displays = null
        remote.trackpadSettings = null
        dismissVideoStatistics()
        runCatching { media?.close() }
        media = null
        captureRevision = null
        viewport?.setTrackpadMode(false)
        trackpadEnabled = false
        viewport?.onVideoHover = null
        automaticWanted = false
        suspendAutomaticClipboard()
        clipboardAction = null
        removeClipboardListener()
        updateControlAvailability()
        keyboard?.close()
        keyboard = null
        remote.zoomAvailable = false
        remote.retryAvailable = failed && sessionHost != null
        runCatching { renderer?.close() }
        renderer = null
        remote.status = if (textDeliveryUnconfirmed) R.string.text_delivery_unconfirmed else if (!failed) R.string.screen_closed
            else if (firstFrameShown) R.string.screen_disconnected else R.string.screen_failed
    }

    private fun hexBytes(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    companion object {
        const val HOST_ID = "me.mallows.komado.host_id"
        const val CHOOSE_DISPLAY = "me.mallows.komado.choose_display"
        const val CHOOSE_APPLICATION = "me.mallows.komado.choose_application"
        const val CONTROL_MODE = "me.mallows.komado.control_mode"
    }
}
