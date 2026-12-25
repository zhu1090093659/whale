package dev.dsh.whale.platform

import android.util.Base64
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.ToolImageBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class RemoteImage(val bytes: ByteArray, val mediaType: String, val name: String?)

class RemoteImageStore(private val client: BridgeClient, scope: CoroutineScope) {
    private val semaphore = Semaphore(2)
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, RemoteImage>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RemoteImage>?): Boolean {
            return size > MAX_COUNT || entries.sumOf { it.value.bytes.size } > MAX_BYTES
        }
    }

    init {
        scope.launch { client.link.collect { if (it is LinkState.Connecting) clear() } }
    }

    suspend fun attachment(sessionId: String, attachmentId: String): RemoteImage = semaphore.withPermit {
        val key = "attachment:$sessionId:$attachmentId"
        cached(key)?.let { return@withPermit it }
        val answer = client.request(ProtocolV1.Method.SESSION_ATTACHMENT, buildJsonObject {
            put("sessionId", sessionId)
            put("attachmentId", attachmentId)
        })
        val metadata = answer.obj("attachment") ?: throw IllegalArgumentException("host sent no attachment metadata")
        if (metadata.string("attachmentId") != attachmentId) throw IllegalArgumentException("host returned a different attachment")
        val image = decode(answer.string("data"), metadata.string("mediaType"), metadata.string("name"))
        store(key, image)
        image
    }

    suspend fun path(sessionId: String, path: String): RemoteImage? = semaphore.withPermit {
        if (!ToolImageBook.isRequestable(path) || !client.hostCapabilities.value.contains(ProtocolV1.Capability.ATTACHMENT_PATH)) return@withPermit null
        val key = "path:$sessionId:$path"
        cached(key)?.let { return@withPermit it }
        val answer = client.request(ProtocolV1.Method.SESSION_ATTACHMENT_PATH, buildJsonObject {
            put("sessionId", sessionId)
            put("path", path)
        })
        val metadata = answer.obj("image") ?: throw IllegalArgumentException("host sent no image metadata")
        if (metadata.string("path") != path) throw IllegalArgumentException("host returned a different image path")
        val image = decode(answer.string("data"), metadata.string("mediaType"), metadata.string("name"))
        store(key, image)
        image
    }

    fun clear() = synchronized(lock) { cache.clear() }
    private fun cached(key: String): RemoteImage? = synchronized(lock) { cache[key] }
    private fun store(key: String, image: RemoteImage) {
        if (image.bytes.size > ProtocolV1.MAX_FRAME_BYTES) return
        synchronized(lock) { cache[key] = image; trim() }
    }

    private fun trim() {
        while (cache.isNotEmpty() && (cache.size > MAX_COUNT || cache.values.sumOf { it.bytes.size } > MAX_BYTES)) {
            val iterator = cache.entries.iterator()
            if (iterator.hasNext()) { iterator.next(); iterator.remove() }
        }
    }

    private fun decode(data: String?, mediaType: String?, name: String?): RemoteImage {
        if (mediaType != null && mediaType !in SUPPORTED) throw IllegalArgumentException("unsupported remote image media type")
        val encoded = data ?: throw IllegalArgumentException("host sent no image data")
        val bytes = try { Base64.decode(encoded, Base64.DEFAULT) }
            catch (error: IllegalArgumentException) { throw IllegalArgumentException("host image is not base64", error) }
        if (bytes.isEmpty() || bytes.size > ProtocolV1.MAX_FRAME_BYTES) throw IllegalArgumentException("remote image has an invalid size")
        val detected = sniff(bytes) ?: throw IllegalArgumentException("remote image bytes are not a supported image")
        if (mediaType != null && mediaType != detected) throw IllegalArgumentException("remote image media type does not match its bytes")
        return RemoteImage(bytes, detected, name)
    }

    private fun sniff(bytes: ByteArray): String? = when {
        bytes.size >= 8 && bytes.take(8).toByteArray().contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) -> "image/png"
        bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
        bytes.size >= 6 && bytes.take(6).toByteArray().decodeToString() in setOf("GIF87a", "GIF89a") -> "image/gif"
        bytes.size >= 12 && bytes.take(4).toByteArray().decodeToString() == "RIFF" && bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
        else -> null
    }

    companion object {
        private const val MAX_COUNT = 32
        private const val MAX_BYTES = 24 * 1024 * 1024
        private val SUPPORTED = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    }
}
