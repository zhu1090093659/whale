package dev.dsh.whale.platform

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrScannerTest {
    @Test fun decodesRotatedPaddedPlanesWithNonZeroOffset() {
        val text = "wss://host.example/ios/v1#token=test-ticket"
        val side = 220
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, side, side)
        for (step in listOf(1, 2)) {
            val stride = side * step + 7
            val plane = ByteBuffer.allocateDirect(stride * side + 4)
            plane.position(4)
            for (y in 0 until side) for (x in 0 until side) {
                plane.put(4 + y * stride + x * step, if (matrix[y, side - x - 1]) 0 else (-1).toByte())
            }
            assertEquals(text, decodeQrPlane(plane, side, side, stride, step))
            assertEquals(4, plane.position())
            plane.limit(side * stride - 20)
            assertNull(decodeQrPlane(plane, side, side, stride, step))
        }
        assertNull(decodeQrPlane(ByteBuffer.allocate(10000), 100, 100, 100, 1))
    }

    @Test fun malformedStandaloneCodesAreDispatchedForErrorUiWhileUnrelatedQrIgnored() {
        val route = dev.dsh.whale.core.StandaloneRelay.encodeBase64Url(ByteArray(16) { it.toByte() })
        assertTrue(shouldDispatchScannedQr("wss://host.example/ios/v1#token=test-ticket"))
        assertTrue(shouldDispatchScannedQr("wss://host.example/ios/v1#token=t&relay=standalone-v2&route=$route"))
        assertTrue(shouldDispatchScannedQr("wss://host.example/ios/v1#token=t&route=$route"))
        assertTrue(shouldDispatchScannedQr("wss://host.example/ios/v1#token=t&relay=standalone-v1"))
        assertFalse(shouldDispatchScannedQr("https://example.com/"))
        assertFalse(shouldDispatchScannedQr("hello world random"))
        assertFalse(shouldDispatchScannedQr("   "))
        assertFalse(shouldDispatchScannedQr("token=" + "x".repeat(20_000)))
    }
}
