package dev.dsh.whale.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class EventRecord(val at: Instant, val tag: String, val message: String)
data class TrafficSummary(val receivedBytes: Long, val sentBytes: Long, val receivedFrames: Long, val sentFrames: Long)

internal object EventLogText {
    fun line(record: EventRecord, zone: ZoneId = ZoneId.systemDefault()): String =
        timestamp(record.at, zone) + "  " + record.tag + "  " + record.message

    fun copyText(records: List<EventRecord>, zone: ZoneId = ZoneId.systemDefault()): String =
        records.joinToString("\n") { line(it, zone) }

    private fun timestamp(at: Instant, zone: ZoneId): String = FORMATTER.withZone(zone).format(at)

    private val FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
}

class EventLog(private val capacity: Int = 500) {
    private val receivedBytes = AtomicLong()
    private val sentBytes = AtomicLong()
    private val receivedFrames = AtomicLong()
    private val sentFrames = AtomicLong()
    private val _records = MutableStateFlow<List<EventRecord>>(emptyList())
    val records: StateFlow<List<EventRecord>> = _records
    val traffic: TrafficSummary
        get() = TrafficSummary(receivedBytes.get(), sentBytes.get(), receivedFrames.get(), sentFrames.get())

    private val methodLock = Any()
    private val inFlightMethods = LinkedHashMap<Long, String>()

    fun write(tag: String, message: String) {
        val clean = redactSecrets(message)
        val bounded = if (clean.length > MAX_MESSAGE_CHARS) clean.take(MAX_MESSAGE_CHARS) + "… <${clean.length - MAX_MESSAGE_CHARS} chars omitted>" else clean
        _records.update { (it + EventRecord(Instant.now(), tag, bounded)).takeLast(capacity) }
    }

    /** Keeps in-flight request metadata so a later response is still redacted correctly. */
    fun clear() {
        _records.value = emptyList()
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
        // Parse first even for large frames: response frames carry only an id, and pairing it back to
        // its request method is what lets us suppress files.read / jobs.output result bodies.
        val obj = runCatching { WireJson.parseToJsonElement(frame) as? JsonObject }.getOrNull()
        if (obj != null) {
            val kind = obj.string("t")
            val id = obj.long("id")
            val methodOrTopic = obj.string("m")
            var resolvedMethod: String? = null
            if (id != null) {
                synchronized(methodLock) {
                    if (kind == "req" && methodOrTopic != null) {
                        if (inFlightMethods.size >= MAX_TRACKED_REQUESTS) {
                            val eldest = inFlightMethods.entries.firstOrNull()?.key
                            if (eldest != null) inFlightMethods.remove(eldest)
                        }
                        inFlightMethods[id] = methodOrTopic
                    } else if (kind == "res") {
                        resolvedMethod = inFlightMethods.remove(id)
                    }
                }
            }
            val topic = if (kind == "ev") methodOrTopic else null
            val method = if (kind == "req") methodOrTopic else resolvedMethod
            if (method == ProtocolV1.Method.TRANSPORT_BOND || obj.obj("r")?.get("edges") != null) {
                return "bond control (omitted)"
            }
            val category = suppressionCategory(topic, method)
            if (category != null) {
                return buildJsonObject {
                    kind?.let { put("t", it) }
                    id?.let { put("id", it) }
                    methodOrTopic?.let { put("m", it) }
                    put("body", "<suppressed $category body: ${frame.length} chars>")
                }.toString()
            }
            if (kind == "req" && methodOrTopic == ProtocolV1.Method.SESSION_PROMPT) {
                // Prompt attachments carry multi-megabyte base64 image payloads.
                return summarizePrompt(obj, frame.length)
            }
        }
        if (frame.length > MAX_MESSAGE_CHARS * 2) {
            return "<large frame omitted: ${frame.length} chars>"
        }
        return try {
            sanitize(obj ?: WireJson.parseToJsonElement(frame)).toString()
        } catch (_: Exception) {
            redactSecrets(frame)
        }
    }

    private fun suppressionCategory(topic: String?, method: String?): String? {
        if (topic != null && isSuppressedTopic(topic)) return "topic"
        if (method != null && isSuppressedMethod(method)) return "method"
        return null
    }

    private fun isSuppressedTopic(topic: String): Boolean {
        val t = topic.lowercase()
        return t.startsWith("terminal") || t.startsWith("files.") || t.startsWith("files/") ||
            t.startsWith("job.output") || t.startsWith("jobs.output") || t.startsWith("job-output") ||
            t.startsWith("job/follow") || t.startsWith("jobs/follow") ||
            t.startsWith("fileupload") || t.startsWith("file-upload") || t.startsWith("upload.")
    }

    private fun isSuppressedMethod(method: String): Boolean {
        val m = method.lowercase()
        return m.startsWith("terminal") || m.startsWith("files.") || m.startsWith("files/") ||
            m == "jobs.output" || m == "job.output" || m == "job/follow" || m == "jobs/follow" ||
            m == ProtocolV1.Method.SESSION_FILE_STAGE.lowercase() ||
            m.startsWith("fileuploads/") || m.startsWith("fileupload/")
    }

    private fun summarizePrompt(obj: JsonObject, frameChars: Int): String {
        val p = obj.obj("p")
        val attachments = p?.array("attachments")
        val fileCount = attachments?.size ?: 0
        return buildJsonObject {
            put("t", "req")
            obj.long("id")?.let { put("id", it) }
            put("m", ProtocolV1.Method.SESSION_PROMPT)
            obj.obj("p")?.string("sessionId")?.let { put("sessionId", it) }
            put("textChars", p?.string("text")?.length ?: 0)
            put("attachmentCount", fileCount)
            put("body", "<prompt attachment bodies suppressed: $frameChars chars>")
        }.toString()
    }

    private fun redactSecrets(text: String): String = SECRET_PATTERN.replace(text, "$1<redacted>")

    private companion object {
        const val MAX_MESSAGE_CHARS = 2048
        const val MAX_TRACKED_REQUESTS = 512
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
            when {
                key.lowercase() in SECRET_KEYS -> JsonPrimitive("<redacted>")
                key == "data" && element.string("mediaType") != null && value is JsonPrimitive ->
                    JsonPrimitive("<base64 omitted: ${value.content.length} chars>")
                else -> sanitize(value)
            }
        })
        is JsonArray -> JsonArray(element.map(::sanitize))
        else -> element
    }
}
