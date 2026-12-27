package dev.dsh.whale.core

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class EventRecord(val at: Instant, val tag: String, val message: String)
data class TrafficSummary(val receivedBytes: Long, val sentBytes: Long, val receivedFrames: Long, val sentFrames: Long)

class EventLog(private val capacity: Int = 500) {
    private val receivedBytes = AtomicLong()
    private val sentBytes = AtomicLong()
    private val receivedFrames = AtomicLong()
    private val sentFrames = AtomicLong()
    private val _records = MutableStateFlow<List<EventRecord>>(emptyList())
    val records: StateFlow<List<EventRecord>> = _records
    val traffic: TrafficSummary
        get() = TrafficSummary(receivedBytes.get(), sentBytes.get(), receivedFrames.get(), sentFrames.get())

    fun write(tag: String, message: String) {
        val clean = redactSecrets(message)
        val bounded = if (clean.length > MAX_MESSAGE_CHARS) clean.take(MAX_MESSAGE_CHARS) + "… <${clean.length - MAX_MESSAGE_CHARS} chars omitted>" else clean
        _records.update { (it + EventRecord(Instant.now(), tag, bounded)).takeLast(capacity) }
    }

    fun received(frame: String, byteCount: Int = frame.toByteArray().size) {
        receivedBytes.addAndGet(byteCount.toLong())
        receivedFrames.incrementAndGet()
        write("RECV", redact(frame))
    }

    fun sent(frame: String) {
        sentBytes.addAndGet(frame.toByteArray().size.toLong())
        sentFrames.incrementAndGet()
        write("SENT", redact(frame))
    }

    private fun redact(frame: String): String {
        if (frame.length > MAX_MESSAGE_CHARS * 2) {
            return "<large frame omitted: ${frame.length} chars>"
        }
        return try {
            sanitize(WireJson.parseToJsonElement(frame)).toString()
        } catch (_: Exception) {
            redactSecrets(frame)
        }
    }

    private fun redactSecrets(text: String): String = SECRET_PATTERN.replace(text, "$1<redacted>")

    private companion object {
        const val MAX_MESSAGE_CHARS = 2048
        val SECRET_KEYS = setOf(
            "token", "devicetoken", "readtoken", "grant", "authorization", "privatekey",
            "privatescalar", "ephemeralprivatescalar", "secret", "leasesecret", "prk",
            "kc2s", "ks2c", "kconfirmc", "kconfirms", "sharedsecret",
        )
        val SECRET_PATTERN = Regex(
            "(\"?(?:token|deviceToken|readToken|grant|Authorization|privateKey|privateScalar|ephemeralPrivateScalar|leaseSecret|secret|prk|kC2S|kS2C|kConfirmC|kConfirmS|sharedSecret)\"?\\s*[=:]\\s*\"?(?:bearer\\s+)?)([^\",\\s}]+)",
            RegexOption.IGNORE_CASE,
        )
    }

    private fun sanitize(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (key, value) ->
            if (key.lowercase() in SECRET_KEYS) {
                JsonPrimitive("<redacted>")
            } else sanitize(value)
        })
        is JsonArray -> JsonArray(element.map(::sanitize))
        else -> element
    }
}
