@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.*

private const val QR_IMAGE_MAX_BYTES = 8 * 1024 * 1024
private const val QR_DECODE_EDGE = 2560

internal class QrImageTooLarge : IllegalArgumentException()

internal fun checkQrImageBytes(size: Int) {
    if (size > QR_IMAGE_MAX_BYTES) throw QrImageTooLarge()
    verify(size > 0, "INVALID_CODE")
}

internal fun qrSampleSize(width: Int, height: Int, animated: Boolean): Int {
    if (width > 4096 || height > 4096) throw QrImageTooLarge()
    verify(!animated && width > 0 && height > 0, "INVALID_CODE")
    return (maxOf(width, height) + QR_DECODE_EDGE - 1) / QR_DECODE_EDGE
}

internal fun qrPixels(text: String, size: Int): IntArray {
    verify(text.utf8Length(2048) > 0 && size in 256..1536, "INVALID_CODE")
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(
        EncodeHintType.MARGIN to 4,
        EncodeHintType.CHARACTER_SET to "UTF-8",
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
    ))
    verify(matrix.width == size && matrix.height == size, "INVALID_CODE")
    return IntArray(size * size) { if (matrix[it % size, it / size]) 0xff000000.toInt() else -1 }
}

internal fun isChirpQrPayload(text: String) =
    (text.startsWith("chirp://connect?") || text.startsWith("chirp://pair?")) && text.utf8Length(4096) > 0

private fun readQrCodes(source: LuminanceSource) = try {
    QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(source)),
        mapOf(DecodeHintType.TRY_HARDER to true))
} catch (_: ReaderException) { emptyArray() }

internal fun decodeChirpQr(source: LuminanceSource): String? {
    // Terminal themes can reverse the foreground and background of a printed invitation.
    // Count both polarities before filtering by scheme, even when the first pass succeeds.
    val codes = readQrCodes(source) + readQrCodes(source.invert())
    return codes.singleOrNull()?.text?.takeIf(::isChirpQrPayload)
}

internal fun readPixels(pixels: IntArray, width: Int, height: Int): String {
    verify(width in 1..QR_DECODE_EDGE && height in 1..QR_DECODE_EDGE && width * height == pixels.size, "INVALID_CODE")
    return decodeChirpQr(RGBLuminanceSource(width, height, pixels)) ?: invalid("INVALID_CODE")
}

internal suspend fun ContentResolver.readQrImage(uri: Uri) =
    decodePickedImage(uri, QR_IMAGE_MAX_BYTES + 1, "INVALID_CODE") { bytes ->
        checkQrImageBytes(bytes.size)
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val size = info.size
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(qrSampleSize(size.width, size.height, info.isAnimated))
        }
        try {
            val w = bitmap.width
            val h = bitmap.height
            verify(w in 1..QR_DECODE_EDGE && h in 1..QR_DECODE_EDGE, "INVALID_CODE")
            val pixels = IntArray(w * h)
            try {
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                readPixels(pixels, w, h)
            } finally { pixels.fill(0) }
        } finally { bitmap.recycle() }
    }

/** Each launcher is scoped to a single purpose. Never route an imported code by its contents. */
@Composable
internal fun ScanButtons(
    activity: ComponentActivity, purpose: String, enabled: Boolean, result: (String) -> Unit,
    onBegin: () -> Unit = {}, checkingOnWake: Boolean = false,
    onEnterCode: (() -> Unit)? = null,
) {
    var scanning by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val consume by rememberUpdatedState(result)
    val permitted by rememberUpdatedState(enabled)
    var pending by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pending, checkingOnWake) {
        val value = pending ?: return@LaunchedEffect
        if (!checkingOnWake) {
            pending = null
            if (permitted) consume(value)
        }
    }
    val camera = rememberPermission(activity, ChirpPermission.Camera, onRetryableDenial = {
        error = R.string.camera_denied_import
    }) { scanning = true }
    val importImage: (Uri?) -> Unit = { uri ->
        if (uri != null) scope.launch {
            loading = true
            try {
                pending = activity.contentResolver.readQrImage(uri)
            }
            catch (e: CancellationException) { throw e }
            catch (_: QrImageTooLarge) { error = R.string.qr_image_too_large }
            catch (e: Exception) {
                error = if ((e as? ChirpException)?.code == "DOCUMENT_UNAVAILABLE") R.string.qr_image_unavailable
                    else R.string.qr_image_invalid
            }
            finally { loading = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), importImage)
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(), importImage)
    var sources by remember { mutableStateOf(false) }
    val choose = {
        onBegin()
        scanning = false
        error = 0
        sources = true
    }
    if (sources) ReadOnlyDialog(purpose, { sources = false }, R.drawable.ic_image) {
        WideButton(stringResource(R.string.pick_photo), R.drawable.ic_image, enabled = enabled) {
            sources = false
            try { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: Exception) { error = R.string.qr_image_unavailable }
        }
        OutlinedButton({
            sources = false
            try { picker.launch(arrayOf("image/*")) } catch (_: Exception) { error = R.string.qr_image_unavailable }
        }, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(R.string.choose_photo_file)) }
    }
    val canStart = enabled && !loading && pending == null && !checkingOnWake
    val startScan = { onBegin(); error = 0; camera() }
    if (onEnterCode != null) {
        WideButton(
            stringResource(R.string.scan_connection_qr), R.drawable.ic_qr, Modifier.heightIn(min = 60.dp),
            enabled = canStart, labelStyle = MaterialTheme.typography.titleMedium, click = startScan,
        )
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val button = Modifier.weight(1f).widthIn(min = 136.dp).heightIn(min = 48.dp)
        val padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
        val shape = RoundedCornerShape(14.dp)
        if (onEnterCode == null) {
            FilledTonalButton(startScan, button, enabled = canStart, shape = shape, contentPadding = padding) {
                Glyph(R.drawable.ic_camera, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.scan_qr))
            }
        }
        OutlinedButton(choose, button, enabled = canStart, shape = shape, contentPadding = padding) {
            Glyph(R.drawable.ic_image, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.pair_choose_image))
        }
        if (onEnterCode != null) {
            OutlinedButton({ error = 0; onEnterCode() }, button, enabled = canStart, shape = shape, contentPadding = padding) {
                Glyph(R.drawable.ic_link, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.enter_connection_code))
            }
        }
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error != 0) Notice(stringResource(error), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, isError = true)
    if (scanning && !checkingOnWake && enabled) PairingScanner(activity, purpose, { scanning = false }, choose) { code ->
        scanning = false
        pending = code
    }
}

@Composable
internal fun ShowPairingQr(value: String, deadline: Long) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember(value) { mutableStateOf<Bitmap?>(null) }
    var error by remember(value) { mutableStateOf(false) }
    var saved by remember(value) { mutableStateOf(false) }
    LaunchedEffect(value) {
        try {
            bitmap = withContext(Dispatchers.Default) {
                val pixels = qrPixels(value, 1024)
                try { Bitmap.createBitmap(pixels, 1024, 1024, Bitmap.Config.ARGB_8888) }
                finally { pixels.fill(0) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    fun expired() = SystemClock.elapsedRealtime() >= deadline
    var exporting by remember(value) { mutableStateOf<Bitmap?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val current = exporting
        if (uri == null || current == null || current !== bitmap || expired()) {
            exporting = null
        } else scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val out = ByteArrayOutputStream()
                    verify(current.compress(Bitmap.CompressFormat.PNG, 100, out))
                    verify(!expired(), "VERIFICATION_ENDED")
                    out.toByteArray().using { context.contentResolver.saveDocument(uri, it) }
                }
                saved = true
                error = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { exporting = null }
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val pixels = bitmap
        if (pixels != null || !error) {
            Box(Modifier.widthIn(max = 276.dp).fillMaxWidth().aspectRatio(1f)
                .clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerLow),
                contentAlignment = Alignment.Center) {
                if (pixels == null) CircularProgressIndicator()
                else Image(pixels.asImageBitmap(), stringResource(R.string.device_pair_qr), Modifier.fillMaxSize(),
                    filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
            }
        }
        if (pixels != null) {
            OutlinedButton({
                if (exporting != null || expired()) return@OutlinedButton
                saved = false
                error = false
                exporting = pixels
                try { create.launch("Chirp-pair.png") } catch (_: Exception) { exporting = null; error = true }
            }, enabled = exporting == null && !expired()) {
                Glyph(R.drawable.ic_image)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.save_qr))
            }
        }
        if (error) Notice(stringResource(if (pixels == null) R.string.qr_generate_failed else R.string.qr_save_failed),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, isError = true)
        if (saved) Detail(stringResource(R.string.pair_qr_saved), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
