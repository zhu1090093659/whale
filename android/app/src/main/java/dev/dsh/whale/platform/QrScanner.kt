package dev.dsh.whale.platform

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.parse
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

data class QrScanResult(val raw: String, val token: BootstrapToken? = null)

/** Dispatches valid legacy codes plus malformed standalone-looking codes so the UI can explain the exact error. */
internal fun shouldDispatchScannedQr(raw: String): Boolean {
    if (raw.isBlank() || raw.length > 16_384) return false
    if (BootstrapToken.parse(raw) != null) return true
    val lower = raw.lowercase()
    return "token" in lower || "relay=" in lower || "route=" in lower || "pin=" in lower || raw.trim().startsWith("{")
}

/** CameraX supplies YUV_420_888. Read only luminance, including when rows have padding. */
internal fun decodeQrPlane(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int): String? {
    if (width <= 0 || height <= 0 || pixelStride <= 0 || rowStride <= 0) return null
    val rowBytes = (width - 1L) * pixelStride + 1
    if (rowBytes > rowStride || (height - 1L) * rowStride + rowBytes > buffer.remaining()) return null
    val source = buffer.slice()
    val y = ByteArray(width * height)
    for (row in 0 until height) {
        if (pixelStride == 1) {
            source.position(row * rowStride)
            source.get(y, row * width, width)
        } else {
            for (x in 0 until width) y[row * width + x] = source.get(row * rowStride + x * pixelStride)
        }
    }
    val image = PlanarYUVLuminanceSource(y, width, height, 0, 0, width, height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(image))).text
    } catch (_: ReaderException) {
        null // No readable code in this frame. Keep scanning.
    }
}

@Composable
fun QrScanner(
    onToken: (QrScanResult) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    rawOnly: Boolean = false,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val accepted = remember { AtomicBoolean(false) }
    val disposed = remember { AtomicBoolean(false) }
    val currentToken = rememberUpdatedState(onToken)
    val main = remember(context) { ContextCompat.getMainExecutor(context) }
    val providerState = remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    LaunchedEffect(Unit) {
        try {
            providerState.value = suspendCancellableCoroutine { continuation ->
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener({
                    if (continuation.isActive) {
                        try { continuation.resume(future.get()) } catch (error: Throwable) { continuation.resumeWithException(error) }
                    }
                }, ContextCompat.getMainExecutor(context))
            }
            val cameraProvider = providerState.value ?: return@LaunchedEffect
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(executor) { proxy ->
                try {
                    if (disposed.get() || accepted.get()) return@setAnalyzer
                    val plane = proxy.planes.firstOrNull() ?: return@setAnalyzer
                    val raw = decodeQrPlane(plane.buffer, proxy.width, proxy.height, plane.rowStride, plane.pixelStride)
                        ?: return@setAnalyzer
                    if (rawOnly) {
                        if (raw.isBlank() || raw.length > 4096) return@setAnalyzer
                    } else if (!shouldDispatchScannedQr(raw)) {
                        return@setAnalyzer
                    }
                    val token = BootstrapToken.parse(raw)
                    if (accepted.compareAndSet(false, true)) main.execute {
                        if (!disposed.get()) currentToken.value(QrScanResult(raw, token))
                    }
                } finally {
                    proxy.close()
                }
            }
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            onError(error.message ?: "the camera could not start")
        }
    }
    DisposableEffect(Unit) { onDispose { disposed.set(true); providerState.value?.unbindAll(); executor.shutdown() } }
    AndroidView(factory = { previewView }, modifier = modifier.fillMaxSize())
}
