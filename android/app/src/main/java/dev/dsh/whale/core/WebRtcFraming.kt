package dev.dsh.whale.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal const val WEBRTC_LABEL = "whale-webrtc-v1"
internal const val WEBRTC_CHUNK_BYTES = 60_000
internal const val WEBRTC_MAX_MESSAGE_BYTES = 10 * 1024 * 1024
internal const val WEBRTC_SEND_BUFFER_LIMIT = 4L * 1024 * 1024

// Matches the host adapter: SCTP keeps the binary frames ordered, so a one-byte header
// (1 = more chunks, 0 = final or whole message) is enough to preserve W1 boundaries.
internal fun encodeWebRtcFrames(text: String): List<ByteArray> {
    val body = text.toByteArray(Charsets.UTF_8)
    if (body.isEmpty() || body.size > WEBRTC_MAX_MESSAGE_BYTES) return emptyList()
    val count = (body.size + WEBRTC_CHUNK_BYTES - 1) / WEBRTC_CHUNK_BYTES
    return List(count) { index ->
        val from = index * WEBRTC_CHUNK_BYTES
        val to = minOf(body.size, from + WEBRTC_CHUNK_BYTES)
        byteArrayOf((if (index == count - 1) 0 else 1).toByte()) + body.copyOfRange(from, to)
    }
}

internal class WebRtcFrameAssembler {
    private var pending: ByteArrayOutputStream? = null
    private var pendingBytes = 0
    var broken: Boolean = false
        private set

    fun reset() {
        clearPending()
        broken = false
    }

    fun accept(frame: ByteArray): String? {
        if (broken || frame.isEmpty() || frame.size > WEBRTC_CHUNK_BYTES + 1) return corrupt()
        val header = frame[0].toInt() and 0xff
        if (header != 0 && header != 1) return corrupt()
        val chunk = if (frame.size == 1) ByteArray(0) else frame.copyOfRange(1, frame.size)
        if (header == 1) {
            if (chunk.isEmpty()) return corrupt()
            if (pendingBytes + chunk.size > WEBRTC_MAX_MESSAGE_BYTES) return corrupt()
            (pending ?: ByteArrayOutputStream(chunk.size)).also { pending = it }.write(chunk)
            pendingBytes += chunk.size
            return null
        }
        val total = pendingBytes + chunk.size
        val bytes = if (pending == null) chunk else (pending ?: return corrupt()).toByteArray() + chunk
        clearPending()
        if (total == 0 || total > WEBRTC_MAX_MESSAGE_BYTES) return corrupt()
        val text = decodeStrictUtf8(bytes) ?: return corrupt()
        return text
    }

    private fun clearPending() { pending = null; pendingBytes = 0 }
    private fun corrupt(): String? { clearPending(); broken = true; return null }
    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) { null }
}
