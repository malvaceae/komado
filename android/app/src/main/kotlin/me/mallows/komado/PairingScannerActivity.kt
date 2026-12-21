package me.mallows.komado

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LiveData
import androidx.lifecycle.Lifecycle
import me.mallows.komado.protocol.PairingInvitationCodec
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PairingScannerActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val delivered = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var preview: PreviewView
    private var status by mutableIntStateOf(R.string.camera_opening)
    private var canRequestCamera by mutableStateOf(false)
    private var provider: ProcessCameraProvider? = null
    private var cameraStarting = false
    private var cameraPreview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var cameraState: LiveData<CameraState>? = null
    private var boundCamera: Camera? = null
    private var torchAvailable by mutableStateOf(false)
    private var torchOn by mutableStateOf(false)
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showCameraPermissionRequired()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        preview = PreviewView(this).apply {
            // カメラ映像の拡大が隣の説明やボタンに重ならないようにする。
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        setContent {
            KomadoTheme {
                Surface(Modifier.fillMaxSize()) {
                    ScannerScreen()
                }
            }
        }
        when {
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> startCamera()
            savedInstanceState == null -> cameraPermission.launch(Manifest.permission.CAMERA)
            else -> showCameraPermissionRequired()
        }
    }

    @Composable
    private fun ScannerScreen() {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            val showsCamera = status != R.string.camera_permission_denied && status != R.string.camera_unavailable
            if (showsCamera && maxWidth > maxHeight) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CameraPreview(Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                            ScannerInstructions(
                                titleStyle = MaterialTheme.typography.titleLarge,
                                showTitle = status != R.string.scan_pairing_instruction,
                            )
                        }
                        CancelButton()
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    if (showsCamera) {
                        ScannerInstructions()
                        CameraPreview(Modifier.weight(1f).fillMaxWidth())
                    } else {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            ScannerInstructions()
                        }
                    }
                    CancelButton()
                }
            }
        }
    }

    @Composable
    private fun ScannerInstructions(titleStyle: TextStyle = MaterialTheme.typography.headlineSmall, showTitle: Boolean = true) {
        if (showTitle) Text(stringResource(R.string.scan_title), style = titleStyle.copy(lineBreak = LineBreak.Heading))
        val message = if (status == R.string.camera_permission_denied && !canRequestCamera) {
            R.string.camera_permission_settings
        } else status
        Text(stringResource(message), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = if (showTitle) 8.dp else 0.dp))
        val actionModifier = Modifier.padding(top = 16.dp).fillMaxWidth()
        when (status) {
            R.string.camera_permission_denied -> Button(onClick = {
                if (canRequestCamera) {
                    cameraPermission.launch(Manifest.permission.CAMERA)
                } else {
                    startActivity(appSettingsIntent())
                }
            }, modifier = actionModifier) {
                Text(stringResource(if (canRequestCamera) R.string.request_camera else R.string.open_app_settings))
            }
            R.string.camera_unavailable -> Button(onClick = ::startCamera, modifier = actionModifier) {
                Text(stringResource(R.string.retry_camera))
            }
        }
    }

    @Composable
    private fun CameraPreview(modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Box(Modifier.padding(12.dp).aspectRatio(1f).clip(RoundedCornerShape(16.dp))) {
                AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
                if (status == R.string.scan_pairing_instruction) {
                    Box(Modifier.matchParentSize().border(2.dp, Color.White, RoundedCornerShape(16.dp)))
                    if (torchAvailable) FilledTonalIconToggleButton(checked = torchOn, onCheckedChange = { boundCamera?.cameraControl?.enableTorch(it) },
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                        Icon(painterResource(if (torchOn) R.drawable.ic_flashlight_on else R.drawable.ic_flashlight_off),
                            contentDescription = stringResource(R.string.flashlight))
                    }
                }
            }
        }
    }

    @Composable
    private fun CancelButton() {
        OutlinedButton(onClick = { finish() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Text(stringResource(R.string.cancel))
        }
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    private fun showCameraPermissionRequired() {
        canRequestCamera = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        status = R.string.camera_permission_denied
    }

    private fun startCamera() {
        if (cameraStarting || provider != null || delivered.get()) return
        cameraStarting = true
        status = R.string.camera_opening
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraStarting = false
            if (isFinishing || isDestroyed) return@addListener
            try {
                val current = future.get()
                val selector = when {
                    current.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                    current.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    else -> throw IllegalStateException("Camera unavailable")
                }
                val camera = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val frames = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                frames.setAnalyzer(worker) { image ->
                    try {
                        if (!delivered.get() && image.planes.isNotEmpty()) {
                            val plane = image.planes[0]
                            val crop = image.cropRect
                            val invitation = PairingQrDecoder.decode(crop.width(), crop.height(), plane.rowStride,
                                plane.pixelStride, plane.buffer, crop.left, crop.top)?.let {
                                PairingInvitationCodec.decode(it.toByteArray(Charsets.UTF_8))
                            }
                            if (invitation != null && delivered.compareAndSet(false, true)) {
                                main.post {
                                    if (!isFinishing && !isDestroyed) {
                                        ScannedPairing.put(invitation)
                                        setResult(RESULT_OK)
                                        finish()
                                    }
                                }
                            }
                        }
                    } catch (_: PairingInvitationCodec.MessageException) {
                        return@setAnalyzer
                    } catch (_: Exception) {
                        // カメラの停止中は、受け取ったフレームを読み出せないことがある。
                    } finally { image.close() }
                }
                provider = current
                cameraPreview = camera
                analysis = frames
                val group = UseCaseGroup.Builder()
                    .setViewPort(ViewPort.Builder(Rational(1, 1), camera.targetRotation).setScaleType(ViewPort.FILL_CENTER).build())
                    .addUseCase(camera)
                    .addUseCase(frames)
                    .build()
                val bound = current.bindToLifecycle(this, selector, group)
                boundCamera = bound
                torchAvailable = bound.cameraInfo.hasFlashUnit()
                bound.cameraInfo.torchState.observe(this) { torchOn = it == TorchState.ON }
                val states = bound.cameraInfo.cameraState
                cameraState = states
                var openingStarted = false
                preview.previewStreamState.observe(this) { stream ->
                    if (stream == PreviewView.StreamState.STREAMING) {
                        openingStarted = true
                        status = R.string.scan_pairing_instruction
                    }
                }
                states.observe(this) { state ->
                    // CameraStateには前の画面で開いたカメラのOPENや終了通知も届く。
                    if (state.type == CameraState.Type.OPENING || state.type == CameraState.Type.PENDING_OPEN) {
                        openingStarted = true
                    }
                    if (!openingStarted) return@observe
                    val error = state.error
                    // CameraXは停止時のエラーが消えて、CLOSEDだけを通知することがある。
                    val closedDuringUse = state.type == CameraState.Type.CLOSED &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    status = when {
                        error?.type == CameraState.ErrorType.CRITICAL || closedDuringUse -> {
                            releaseCamera()
                            R.string.camera_unavailable
                        }
                        state.type == CameraState.Type.PENDING_OPEN || error != null -> R.string.camera_waiting
                        preview.previewStreamState.value == PreviewView.StreamState.STREAMING -> R.string.scan_pairing_instruction
                        else -> R.string.camera_opening
                    }
                }
            } catch (_: Exception) {
                releaseCamera()
                status = R.string.camera_unavailable
            }
        }, { command -> main.post(command) })
    }

    private fun releaseCamera() {
        preview.previewStreamState.removeObservers(this)
        cameraState?.removeObservers(this)
        cameraState = null
        boundCamera?.cameraInfo?.torchState?.removeObservers(this)
        boundCamera = null
        torchAvailable = false
        torchOn = false
        analysis?.clearAnalyzer()
        val useCases = listOfNotNull(cameraPreview, analysis).toTypedArray()
        if (useCases.isNotEmpty()) provider?.unbind(*useCases)
        provider = null
        cameraPreview = null
        analysis = null
    }

    override fun onDestroy() {
        releaseCamera()
        worker.shutdown()
        if (!delivered.get()) ScannedPairing.clear()
        super.onDestroy()
    }
}
