package cn.youzifeile.chirp.ui

import android.os.SystemClock
import android.util.Size
import android.view.ViewOutlineProvider
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.repeatOnLifecycle
import cn.youzifeile.chirp.R
import com.google.zxing.PlanarYUVLuminanceSource
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal fun scanPairingFrame(plane: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int): String? {
    if (width <= 0 || height <= 0 || pixelStride <= 0) return null
    val rowBytes = (width - 1L) * pixelStride + 1
    if (rowStride < rowBytes || (height - 1L) * rowStride + rowBytes > plane.remaining()) return null
    val buffer = plane.duplicate()
    val start = buffer.position()
    val pixels = ByteArray(width * height)
    return try {
        for (y in 0 until height) {
            val row = start + y * rowStride
            if (pixelStride == 1) {
                buffer.position(row)
                buffer.get(pixels, y * width, width)
            } else {
                for (x in 0 until width) pixels[y * width + x] = buffer[row + x * pixelStride]
            }
        }
        decodeChirpQr(PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false))
    } finally { pixels.fill(0) }
}

@Composable
internal fun PairingScanner(activity: ComponentActivity, purpose: String, close: () -> Unit, chooseImage: () -> Unit, onCode: (String) -> Unit) {
    var attempt by remember(activity) { mutableIntStateOf(0) }
    val previewView = remember(activity, attempt) { PreviewView(activity).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        // CameraX scales its TextureView past the square's edges to fill the viewfinder.
        outlineProvider = ViewOutlineProvider.BOUNDS
        clipToOutline = true
        contentDescription = activity.getString(R.string.scan_camera_preview)
    } }
    var failed by remember(previewView) { mutableStateOf(false) }
    var cameraReady by remember(previewView) { mutableStateOf(false) }
    val deliver by rememberUpdatedState(onCode)
    fun permitted() = activity.checkSelfPermission(android.Manifest.permission.CAMERA) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED
    if (!failed) DisposableEffect(activity, previewView) {
        val active = AtomicBoolean(true)
        val delivered = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        val main = activity.mainExecutor
        val preview = Preview.Builder().build().apply { surfaceProvider = previewView.surfaceProvider }
        val resolution = ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy(
            Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
        val analysis = ImageAnalysis.Builder().setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        var lastFrame = -250L
        analysis.setAnalyzer(executor) { frame: ImageProxy ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (active.get() && !delivered.get() && now - lastFrame >= 250) {
                    lastFrame = now
                    val y = frame.planes[0]
                    val code = scanPairingFrame(y.buffer, frame.width, frame.height, y.rowStride, y.pixelStride)
                    if (code != null && delivered.compareAndSet(false, true)) {
                        main.execute {
                            if (active.get() && cameraReady && !failed && permitted() &&
                                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) deliver(code)
                            else delivered.set(false)
                        }
                    }
                }
            } catch (_: RuntimeException) {
                // A camera can close while the analyzer is still draining its last frame.
            } finally { frame.close() }
        }
        var provider: ProcessCameraProvider? = null
        var camera: CameraInfo? = null
        val streamChanged = Observer<PreviewView.StreamState> { stream ->
            if (active.get()) cameraReady = stream == PreviewView.StreamState.STREAMING
        }
        val stateChanged = Observer<CameraState> { state ->
            if (active.get() && state.error?.type == CameraState.ErrorType.CRITICAL) failed = true
        }
        previewView.previewStreamState.observe(activity, streamChanged)
        val pending = try { ProcessCameraProvider.getInstance(activity) }
        catch (_: Exception) { failed = true; null }
        if (pending != null) pending.addListener({
            if (active.get()) {
                try {
                    val ready = pending.get()
                    check(permitted())
                    provider = ready
                    val lens = if (ready.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
                        else CameraSelector.DEFAULT_FRONT_CAMERA
                    camera = ready.bindToLifecycle(activity, lens, preview, analysis).cameraInfo
                    camera.cameraState.observe(activity, stateChanged)
                } catch (_: Exception) { failed = true }
            }
        }, main)
        onDispose {
            active.set(false)
            previewView.previewStreamState.removeObserver(streamChanged)
            camera?.cameraState?.removeObserver(stateChanged)
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
            executor.shutdown()
        }
    }
    // Opening the camera does not mean the viewfinder has a frame. CameraX
    // can remain pending while another application holds the device.
    if (!failed && !cameraReady) LaunchedEffect(previewView) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(12_000)
            if (!cameraReady) failed = true
        }
    }
    PairingCameraDialog(purpose, close, chooseImage, failed, cameraReady, if (permitted()) ({ attempt++ }) else null) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
    }
}

@Composable
internal fun PairingCameraDialog(
    purpose: String, close: () -> Unit, chooseImage: () -> Unit, failed: Boolean, ready: Boolean,
    retry: (() -> Unit)?, preview: @Composable () -> Unit,
) {
    ChirpDialog(icon = R.drawable.ic_camera, onDismissRequest = close, title = { Text(purpose) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (failed) {
                Notice(stringResource(R.string.scan_camera_unavailable), icon = R.drawable.ic_camera)
                if (retry != null) ChirpSoftButton(retry, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.scan_camera_retry))
                }
            } else {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.large).viewfinder()) {
                    preview()
                    if (!ready) Box(Modifier.fillMaxSize().background(LocalTidePainting.current.sea),
                        contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(60.dp), color = Color.White,
                            trackColor = Color.White.copy(alpha = .2f), strokeWidth = 3.dp)
                        Glyph(R.drawable.ic_qr, Modifier.size(26.dp), tint = Color.White)
                    }
                }
                var showTip by remember(ready) { mutableStateOf(false) }
                if (ready) LaunchedEffect(Unit) {
                    delay(5_000)
                    showTip = true
                }
                Text(stringResource(if (ready) R.string.scan_camera_hint else R.string.camera_preparing),
                    style = MaterialTheme.typography.labelLarge)
                Text(stringResource(if (showTip) R.string.scan_camera_adjust else R.string.pair_camera_help),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }, confirmButton = { TextButton(chooseImage) { Text(stringResource(R.string.pair_choose_image)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}

/** Guidance only. Analysis still uses the full camera frame. */
private fun Modifier.viewfinder() = drawWithCache {
    val margin = size.minDimension * .11f
    val radius = 16.dp.toPx()
    val box = Rect(margin, margin, size.width - margin, size.height - margin)
    val shade = Path().apply {
        fillType = PathFillType.EvenOdd
        addRect(Rect(0f, 0f, size.width, size.height))
        addRoundRect(RoundRect(box, CornerRadius(radius)))
    }
    val corner = Path().apply {
        moveTo(box.left, box.top + radius * 2)
        lineTo(box.left, box.top + radius)
        quadraticTo(box.left, box.top, box.left + radius, box.top)
        lineTo(box.left + radius * 2, box.top)
    }
    val line = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
    val edge = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
    onDrawWithContent {
        drawContent()
        drawPath(shade, Color.Black.copy(alpha = .28f))
        repeat(4) { side ->
            rotate(side * 90f) {
                drawPath(corner, Color.Black.copy(alpha = .35f), style = edge)
                drawPath(corner, Color.White, style = line)
            }
        }
    }
}
