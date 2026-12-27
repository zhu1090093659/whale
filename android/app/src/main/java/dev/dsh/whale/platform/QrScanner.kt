package dev.dsh.whale.platform

import android.annotation.SuppressLint
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.parse
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

data class QrScanResult(val raw: String, val token: BootstrapToken)

@OptIn(ExperimentalGetImage::class)
@SuppressLint("UnsafeOptInUsageError")
@Composable
fun QrScanner(onToken: (QrScanResult) -> Unit, onError: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val accepted = remember { AtomicBoolean(false) }
    val providerState = remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val scannerState = remember { mutableStateOf<com.google.mlkit.vision.barcode.BarcodeScanner?>(null) }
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
            val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
            scannerState.value = scanner
            val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(executor) { proxy ->
                val media = proxy.image
                if (media == null || accepted.get()) {
                    proxy.close()
                } else {
                    scanner.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
                        .addOnSuccessListener { codes ->
                            val raw = codes.firstNotNullOfOrNull { it.rawValue } ?: return@addOnSuccessListener
                            val token = BootstrapToken.parse(raw)
                            if (token != null && accepted.compareAndSet(false, true)) onToken(QrScanResult(raw, token))
                        }
                        .addOnFailureListener { onError(it.message ?: "QR scanning failed") }
                        .addOnCompleteListener { proxy.close() }
                }
            }
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        } catch (error: Throwable) {
            onError(error.message ?: "the camera could not start")
        }
    }
    DisposableEffect(Unit) { onDispose { providerState.value?.unbindAll(); scannerState.value?.close(); executor.shutdown() } }
    AndroidView(factory = { previewView }, modifier = modifier.fillMaxSize())
}
