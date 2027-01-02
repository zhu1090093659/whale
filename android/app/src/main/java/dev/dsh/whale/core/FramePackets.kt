package dev.dsh.whale.core

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class FramePacketException(message: String) : Exception(message)

// Host-to-client packet framing. Each piece is itself an ordinary sealed W1 frame, so a
// retransmission or receipt covers a bounded amount of work and cannot monopolize the socket.
internal class FramePacketAssembler {
    private data class Pending(val encoding: String, val total: Int, val parts: MutableList<String>, var chars: Int)

    private val lock = Any()
    private val pending = HashMap<String, Pending>()
    private var retained = 0

    fun reset() = synchronized(lock) { pending.clear(); retained = 0 }

    /** Returns a complete JSON frame, or null while more authenticated packets are needed. */
    fun accept(text: String): String? = synchronized(lock) {
        if (!text.startsWith(PREFIX)) return text
        val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw FramePacketException("packet frame is not a JSON object")
        if (obj["t"]?.stringOrNull != "pkt" || (obj["v"] as? JsonPrimitive)?.intOrNull != 1) {
            throw FramePacketException("packet frame has an unsupported version")
        }
        val encoding = obj["e"]?.stringOrNull?.takeIf { it == "raw" || it == "deflate" }
            ?: throw FramePacketException("packet frame has an unsupported encoding")
        val id = obj["id"]?.stringOrNull?.takeIf { ID.matches(it) }
            ?: throw FramePacketException("packet frame has an invalid id")
        val total = (obj["n"] as? JsonPrimitive)?.intOrNull ?: throw FramePacketException("packet frame has no count")
        val index = (obj["i"] as? JsonPrimitive)?.intOrNull ?: throw FramePacketException("packet frame has no index")
        val data = obj["d"]?.stringOrNull?.takeIf { it.isNotEmpty() }
            ?: throw FramePacketException("packet frame has no data")
        if (total !in 1..MAX_CHUNKS || index !in 0 until total) {
            throw FramePacketException("packet frame index is out of bounds")
        }
        val entry = pending[id] ?: run {
            if (pending.size >= 8) throw FramePacketException("too many concurrent packet frames")
            Pending(encoding, total, ArrayList(total), 0).also { pending[id] = it }
        }
        if (entry.encoding != encoding || entry.total != total || index != entry.parts.size ||
            retained + data.length > MAX_RETAINED_CHARS
        ) {
            discard(id)
            throw FramePacketException("packet frame sequence is invalid or too large")
        }
        entry.parts += data
        entry.chars += data.length
        retained += data.length
        if (entry.parts.size != entry.total) return null
        pending.remove(id)
        retained -= entry.chars
        val decoded = if (encoding == "raw") entry.parts.joinToString("") else inflate(entry.parts.joinToString(""))
        if (decoded.toByteArray(Charsets.UTF_8).size > ProtocolV1.MAX_FRAME_BYTES || !decoded.startsWith("{") ||
            decoded.startsWith(PREFIX)
        ) throw FramePacketException("packet frame expands past the protocol limit or nests packets")
        decoded
    }

    private fun discard(id: String) {
        pending.remove(id)?.let { retained -= it.chars }
    }

    private fun inflate(encoded: String): String {
        val bytes = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull()
            ?: throw FramePacketException("packet frame compression is not base64url")
        val inflater = Inflater(true)
        try {
            inflater.setInput(bytes)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    if (out.size() + count > ProtocolV1.MAX_FRAME_BYTES) {
                        throw FramePacketException("packet frame expands past the protocol limit")
                    }
                    out.write(buffer, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    throw FramePacketException("packet frame compression ended early")
                }
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        } finally { inflater.end() }
    }

    companion object {
        const val CAPABILITY = "frame.packet.v1"
        const val CHUNK_CHARS = 64 * 1024
        const val MAX_CHUNKS = 256
        private const val MAX_RETAINED_CHARS = ProtocolV1.MAX_FRAME_BYTES + 1024
        private const val PREFIX = "{\"t\":\"pkt\",\"v\":1,"
        private val ID = Regex("^[A-Za-z0-9_-]{8,32}$")
    }
}

internal object FramePacketEncoder {
    private val random = SecureRandom()

    /** Raw-only uplink fragmentation (§46.3). Each piece is sealed independently after scheduling. */
    fun fragmentRawUplink(text: String): List<String> {
        if (!text.startsWith("{") || text.startsWith("{\"t\":\"pkt\",\"v\":1,")) {
            throw FramePacketException("only non-packet JSON objects may be packetized")
        }
        if (text.toByteArray(Charsets.UTF_8).size > ProtocolV1.MAX_FRAME_BYTES) {
            throw FramePacketException("packetized frame exceeds protocol byte limit")
        }
        val parts = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(text.length, start + FramePacketAssembler.CHUNK_CHARS)
            if (end < text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
            if (end <= start) throw FramePacketException("packet boundary made no progress")
            parts += text.substring(start, end); start = end
        }
        if (parts.size !in 1..FramePacketAssembler.MAX_CHUNKS) throw FramePacketException("frame needs too many packets")
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(8).also(random::nextBytes))
        return parts.mapIndexed { index, part ->
            buildJsonObject {
                put("t", "pkt"); put("v", 1); put("e", "raw"); put("id", id)
                put("i", index); put("n", parts.size); put("d", part)
            }.toString()
        }
    }

    /** Used by protocol probes and tests; production clients currently receive packets only. */
    fun encode(text: String, compress: Boolean = true): List<String> {
        val source = text.toByteArray(Charsets.UTF_8)
        var body = text
        var encoding = "raw"
        if (compress && source.size >= 1024) {
            val deflater = Deflater(6, true)
            val out = ByteArrayOutputStream()
            try {
                deflater.setInput(source); deflater.finish()
                val buffer = ByteArray(8 * 1024)
                while (!deflater.finished()) {
                    val count = deflater.deflate(buffer)
                    if (count > 0) out.write(buffer, 0, count)
                }
            } finally { deflater.end() }
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
            if (encoded.length + 160 < source.size) { body = encoded; encoding = "deflate" }
        }
        if (encoding == "raw" && text.length <= FramePacketAssembler.CHUNK_CHARS) return listOf(text)
        val parts = ArrayList<String>()
        var start = 0
        while (start < body.length) {
            var end = minOf(body.length, start + FramePacketAssembler.CHUNK_CHARS)
            if (end < body.length && Character.isHighSurrogate(body[end - 1]) && Character.isLowSurrogate(body[end])) end--
            if (end <= start) throw FramePacketException("packet boundary made no progress")
            parts += body.substring(start, end); start = end
        }
        if (parts.size > FramePacketAssembler.MAX_CHUNKS) throw FramePacketException("frame needs too many packets")
        val idBytes = ByteArray(8).also(random::nextBytes)
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(idBytes)
        return parts.mapIndexed { index, part ->
            buildJsonObject {
                put("t", "pkt"); put("v", 1); put("e", encoding); put("id", id)
                put("i", index); put("n", parts.size); put("d", part)
            }.toString()
        }
    }
}
