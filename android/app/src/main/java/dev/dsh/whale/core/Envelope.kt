package dev.dsh.whale.core

import java.io.ByteArrayOutputStream
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class BridgeFailure(val code: String, override val message: String) : Exception("$code: $message") {
    val requiresRepairing: Boolean
        get() = code in setOf(
            ProtocolV1.Code.UNPAIRED, ProtocolV1.Code.TOKEN_INVALID,
            ProtocolV1.Code.NONCE_INVALID, ProtocolV1.Code.SIGNATURE_INVALID,
        )
}

sealed interface ServerFrame {
    data class Response(val id: Long, val result: JsonElement?, val failure: BridgeFailure?) : ServerFrame
    data class Event(val seq: Long, val topic: String, val payload: JsonElement) : ServerFrame
    data class Ping(val timestamp: Double) : ServerFrame
    data class Pong(val timestamp: Double) : ServerFrame
}

sealed class EnvelopeException(message: String) : Exception(message) {
    class TooLarge(val bytes: Long) : EnvelopeException(
        "frame of $bytes bytes exceeds the ${ProtocolV1.MAX_FRAME_BYTES} byte ceiling",
    )
    class Malformed(detail: String) : EnvelopeException("malformed frame: $detail")
    class DirectionViolation(detail: String) : EnvelopeException("direction violation: $detail")
}

object Envelope {
    fun request(id: Long, method: String, payload: JsonObject): String = buildJsonObject {
        put("t", "req")
        put("id", id)
        put("m", method)
        put("p", payload)
    }.toString()

    fun ping(timestamp: Double): String = heartbeat("ping", timestamp)
    fun pong(timestamp: Double): String = heartbeat("pong", timestamp)

    private fun heartbeat(kind: String, timestamp: Double): String = buildJsonObject {
        put("t", kind)
        put("ts", timestamp)
    }.toString()

    fun decode(text: String): ServerFrame {
        val data = text.toByteArray(StandardCharsets.UTF_8)
        if (data.size > ProtocolV1.MAX_FRAME_BYTES) throw EnvelopeException.TooLarge(data.size.toLong())
        return decodeJson(data)
    }

    fun decode(data: ByteArray): ServerFrame {
        if (data.size > ProtocolV1.MAX_FRAME_BYTES) throw EnvelopeException.TooLarge(data.size.toLong())
        return decodeJson(data)
    }

    fun inflate(data: ByteArray): String {
        if (data.isEmpty()) throw EnvelopeException.Malformed(shapeNote(data))
        val inflater = Inflater(true)
        val output = ByteArrayOutputStream(minOf(data.size * 4, ProtocolV1.MAX_FRAME_BYTES))
        val scratch = ByteArray(64 * 1024)
        try {
            inflater.setInput(data)
            while (!inflater.finished()) {
                if (output.size() > ProtocolV1.MAX_FRAME_BYTES) {
                    throw EnvelopeException.TooLarge(ProtocolV1.MAX_FRAME_BYTES + 1L)
                }
                val count = try {
                    inflater.inflate(scratch, 0, minOf(scratch.size, ProtocolV1.MAX_FRAME_BYTES + 1 - output.size()))
                } catch (error: DataFormatException) {
                    throw EnvelopeException.Malformed(shapeNote(data))
                }
                if (count > 0) output.write(scratch, 0, count)
                if (output.size() > ProtocolV1.MAX_FRAME_BYTES) {
                    throw EnvelopeException.TooLarge(ProtocolV1.MAX_FRAME_BYTES + 1L)
                }
                if (count == 0 && !inflater.finished()) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw EnvelopeException.Malformed(shapeNote(data))
                    }
                }
            }
            if (inflater.remaining != 0) throw EnvelopeException.Malformed("raw DEFLATE has trailing bytes")
        } finally {
            inflater.end()
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(output.toByteArray())).toString()
        } catch (error: CharacterCodingException) {
            throw EnvelopeException.Malformed("frame is not valid UTF-8")
        }
    }

    fun decodeDeflated(data: ByteArray): ServerFrame = decode(inflate(data))

    private fun decodeJson(data: ByteArray): ServerFrame {
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(data)).toString()
        } catch (error: CharacterCodingException) {
            throw EnvelopeException.Malformed("frame is not valid UTF-8")
        }
        val root = try {
            WireJson.parseToJsonElement(text)
        } catch (error: Exception) {
            throw EnvelopeException.Malformed("frame is not JSON")
        }
        val obj = root as? JsonObject ?: throw EnvelopeException.Malformed("frame is not a JSON object")
        return when (val kind = obj.string("t")) {
            "ping", "pong" -> {
                val timestamp = obj["ts"].doubleOrNull
                    ?: throw EnvelopeException.Malformed("$kind requires a numeric ts")
                if (kind == "ping") ServerFrame.Ping(timestamp) else ServerFrame.Pong(timestamp)
            }
            "req" -> throw EnvelopeException.DirectionViolation("a server must not send a req frame")
            "res" -> response(obj)
            "ev" -> {
                val seq = obj.long("seq")?.takeIf { it >= 0 }
                    ?: throw EnvelopeException.Malformed("ev requires an integer seq")
                val topic = obj.string("m")?.takeIf { it.isNotEmpty() }
                    ?: throw EnvelopeException.Malformed("ev requires a topic")
                ServerFrame.Event(seq, topic, obj["p"].orNullObject())
            }
            else -> throw EnvelopeException.Malformed("frame has no known t discriminator")
        }
    }

    private fun response(obj: JsonObject): ServerFrame.Response {
        val id = obj.long("id")?.takeIf { it >= 0 && it <= 9_007_199_254_740_991 }
            ?: throw EnvelopeException.Malformed("res requires an integer id")
        val ok = obj.bool("ok") ?: throw EnvelopeException.Malformed("res requires a boolean ok")
        if (ok) return ServerFrame.Response(id, obj["r"].orNullObject(), null)
        val error = obj.obj("e")
        return ServerFrame.Response(
            id,
            null,
            BridgeFailure(
                error?.string("code") ?: ProtocolV1.Code.INTERNAL,
                error?.string("msg") ?: "the bridge refused without a message",
            ),
        )
    }

    internal fun shapeNote(data: ByteArray): String {
        val head = data.take(4).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val count = data.size
        if (data.isEmpty()) return "binary frame is not raw DEFLATE (wire 0 bytes, empty payload)"
        val first = data[0].toInt() and 0xff
        if (first == 0x78 && count >= 2) {
            val header = (first shl 8) or (data[1].toInt() and 0xff)
            if (header % 31 == 0) return "binary frame is not raw DEFLATE (wire $count bytes, head $head, zlib-wrapped)"
        }
        if (first == 0x1f && count >= 2 && data[1].toInt() and 0xff == 0x8b) {
            return "binary frame is not raw DEFLATE (wire $count bytes, head $head, gzip-wrapped)"
        }
        if (first == 0x7b) return "binary frame is not raw DEFLATE (wire $count bytes, head $head, looks like uncompressed JSON)"
        if ((first and 0x06) != 0x06) {
            return "binary frame is not raw DEFLATE (wire $count bytes, head $head, damaged or truncated)"
        }
        return "binary frame is not raw DEFLATE (wire $count bytes, head $head, unrecognised)"
    }
}
