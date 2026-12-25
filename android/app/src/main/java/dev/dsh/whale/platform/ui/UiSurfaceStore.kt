package dev.dsh.whale.platform.ui

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class UiSurface(
    val sessionId: String,
    val callId: String,
    val state: String,
    val title: String?,
    val html: String,
    val suggestedHeight: Double?,
    val expiresAt: Long?,
) {
    val key: String get() = "$sessionId/$callId"
}

class UiSurfaceStore(
    private val client: BridgeClient,
    private val scope: CoroutineScope,
    private val log: dev.dsh.whale.core.EventLog,
) {
    private val _surfaces = MutableStateFlow<Map<String, UiSurface>>(emptyMap())
    val surfaces: StateFlow<Map<String, UiSurface>> = _surfaces
    private val arrival = mutableMapOf<String, Long>()
    private val generation = AtomicLong()
    private val reconcileMutex = Mutex()
    private val stateMutex = Mutex()

    init {
        scope.launch {
            client.signals.collect { signal ->
                if (signal is BridgeSignal.Event && signal.topic == ProtocolV1.Topic.UI_REQUEST) {
                    val payload = signal.payload as? JsonObject ?: return@collect
                    parse(payload)?.let { fold(it) }
                }
            }
        }
        scope.launch {
            client.link.collect { state ->
                if (state is LinkState.Live && state.paired && client.hostCapabilities.value.contains(ProtocolV1.Capability.UI_LIST)) reconcile()
            }
        }
    }

    suspend fun reconcile() = reconcileMutex.withLock {
        if (!client.hostCapabilities.value.contains(ProtocolV1.Capability.UI_LIST)) return@withLock
        val started = generation.get()
        val answer = try { client.request(ProtocolV1.Method.UI_LIST) } catch (error: Exception) {
            log.write("UI", "ui.list failed: ${error.message}")
            return@withLock
        }
        if (answer.bool("complete") != true) return@withLock
        val rows = answer.array("cards") ?: return@withLock
        val parsed = mutableListOf<UiSurface>()
        val seen = mutableSetOf<String>()
        for (row in rows) {
            val item = row as? JsonObject ?: return@withLock
            val surface = parse(item.obj("payload") ?: return@withLock) ?: return@withLock
            if (item.string("key") != surface.key || item.string("sessionId") != surface.sessionId) return@withLock
            if (surface.state != "open" || !seen.add(surface.key)) return@withLock
            parsed += surface
        }
        stateMutex.withLock {
            parsed.forEach { if (!_surfaces.value.containsKey(it.key)) foldLocked(it) }
            val listed = parsed.map { it.key }.toSet()
            _surfaces.value.keys.filter { it !in listed && (arrival[it] ?: 0) <= started }.forEach(::retireLocked)
        }
    }

    suspend fun send(surface: UiSurface, type: String, payload: JsonElement?) {
        if (surface.state != "open" || !client.hostCapabilities.value.contains(ProtocolV1.Capability.UI)) return
        if (payload != null && payload.toString().toByteArray().size > PAYLOAD_BYTES) throw IllegalArgumentException("ui.event payload exceeds 8 KiB")
        try {
            client.request(ProtocolV1.Method.UI_EVENT, buildJsonObject {
                put("sessionId", surface.sessionId)
                put("callId", surface.callId)
                put("event", buildJsonObject {
                    put("type", type)
                    payload?.let { put("payload", it) }
                })
            })
        } catch (error: BridgeRequestFailure.Refused) {
            if (error.failure.code == ProtocolV1.Code.UI_UNKNOWN) retire(surface.key)
            throw error
        }
    }

    private suspend fun fold(surface: UiSurface) = stateMutex.withLock { foldLocked(surface) }

    private fun foldLocked(surface: UiSurface) {
        if (surface.state == "settled") {
            retireLocked(surface.key)
            return
        }
        if (surface.html.toByteArray().size > DOCUMENT_BYTES) {
            log.write("UI", "refused an oversized HTML document for ${surface.key}")
            return
        }
        arrival[surface.key] = generation.incrementAndGet()
        _surfaces.value = _surfaces.value + (surface.key to surface)
    }

    private suspend fun retire(key: String) = stateMutex.withLock { retireLocked(key) }
    private fun retireLocked(key: String) {
        arrival.remove(key)
        _surfaces.value = _surfaces.value - key
    }

    private fun parse(payload: JsonObject): UiSurface? {
        val session = payload.string("sessionId")?.takeIf { it.isNotBlank() } ?: return null
        val call = payload.string("callId")?.takeIf { it.isNotBlank() } ?: return null
        val state = payload.string("state")?.takeIf { it == "open" || it == "settled" } ?: return null
        return UiSurface(session, call, state, payload.string("title"), payload.string("html").orEmpty(), payload["height"].doubleOrNull, payload["expiresAt"].doubleOrNull?.toLong())
    }

    companion object {
        const val DOCUMENT_BYTES = 256 * 1024
        const val PAYLOAD_BYTES = 8 * 1024
    }
}
