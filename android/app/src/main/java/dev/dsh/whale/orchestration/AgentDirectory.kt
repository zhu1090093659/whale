package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** §17 Agent preset roster row from presets.list. */
data class AgentPreset(
    val id: String,
    val isDefault: Boolean = false,
    val name: String? = null,
    val description: String? = null,
    val broken: String? = null,
) {
    val title: String get() = name?.trim()?.takeIf { it.isNotEmpty() } ?: id
    val isUsable: Boolean get() = broken == null

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("isDefault", isDefault)
        name?.let { put("name", it) }
        description?.let { put("description", it) }
        broken?.let { put("broken", it) }
    }

    companion object {
        fun parse(value: JsonElement?): AgentPreset? {
            val obj = value as? JsonObject ?: return null
            val id = obj.wireNonEmpty("id") ?: return null
            return AgentPreset(
                id = id,
                isDefault = obj.wireBool("isDefault") ?: false,
                name = obj.wireString("name"),
                description = obj.wireString("description"),
                broken = obj.wireString("broken")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class AgentPresetRoster(val presets: List<AgentPreset>) {
    val isEmpty: Boolean get() = presets.isEmpty()

    fun preset(id: String): AgentPreset? = presets.firstOrNull { it.id == id }

    fun selection(cardDefaultMode: String? = null): String? {
        presets.firstOrNull { it.isDefault && it.isUsable }?.let { return it.id }
        val mode = cardDefaultMode?.trim().orEmpty()
        if (mode.isEmpty()) return null
        return preset(mode)?.takeIf { it.isUsable }?.id
    }

    companion object {
        fun parse(payload: JsonObject): AgentPresetRoster? {
            val rows = payload.wireArr("presets") ?: return null
            return AgentPresetRoster(presets = rows.mapNotNull(AgentPreset::parse))
        }
    }
}

object AgentChannelRequest {
    /**
     * §17.1: session.create p is SessionCreateRequest itself (strict codec on host: only
     * workspaceId / cwd / sessionId / agentPreset, never wrapped in an extra request key).
     */
    fun createSession(
        workspaceId: String? = null,
        cwd: String? = null,
        presetId: String? = null,
        sessionId: String? = null,
    ): JsonObject = buildJsonObject {
        val workspace = workspaceId?.trim().orEmpty()
        val path = cwd?.trim().orEmpty()
        val preset = presetId?.trim().orEmpty()
        val sid = sessionId?.trim().orEmpty()
        if (workspace.isNotEmpty()) {
            put("workspaceId", workspace)
        } else if (path.isNotEmpty()) {
            put("cwd", path)
        }
        if (preset.isNotEmpty()) put("agentPreset", preset)
        if (sid.isNotEmpty()) put("sessionId", sid)
    }

    fun createRequest(
        workspaceId: String? = null,
        cwd: String? = null,
        presetId: String? = null,
        sessionId: String? = null,
    ): JsonObject = createSession(workspaceId, cwd, presetId, sessionId)

    fun createdSessionId(body: JsonObject): String? =
        body.wireString("sessionId")?.takeIf { it.isNotEmpty() }
}

sealed interface SessionCreateOutcome {
    val sessionIdOrNull: String? get() = (this as? Created)?.sessionId

    data class Created(val sessionId: String) : SessionCreateOutcome

    data class NotCreated(
        val reason: String,
        val hostFailure: BridgeFailure? = null,
    ) : SessionCreateOutcome
}

interface AgentDirectoryTransport {
    suspend fun listPresets(): JsonObject
    suspend fun createSession(request: JsonObject): JsonObject
}

class BridgeAgentDirectoryTransport(private val client: BridgeClient) : AgentDirectoryTransport {
    override suspend fun listPresets(): JsonObject =
        client.request(ProtocolV1.Method.PRESETS_LIST, emptyPayload())

    override suspend fun createSession(request: JsonObject): JsonObject =
        client.request(ProtocolV1.Method.SESSION_CREATE, request)
}

data class AgentDirectoryState(
    val roster: AgentPresetRoster? = null,
    val waitingForHost: Boolean = false,
    val loading: Boolean = false,
    val creating: Boolean = false,
    val errorMessage: String? = null,
    val createErrorMessage: String? = null,
    val lastCreatedSessionId: String? = null,
    val lastHostFailure: BridgeFailure? = null,
) {
    val presets: List<AgentPreset> get() = roster?.presets.orEmpty()
    val usablePresets: List<AgentPreset> get() = presets.filter { it.isUsable }
    val isEmpty: Boolean get() = presets.isEmpty()

    fun preset(id: String): AgentPreset? = roster?.preset(id)
    fun selection(cardDefaultMode: String? = null): String? = roster?.selection(cardDefaultMode)
}

/**
 * §17 agent preset directory and session.create client (capability agents.v1).
 * Every session id comes from the host response; host refusals keep their code and message.
 */
class AgentDirectoryStore(
    private val transport: AgentDirectoryTransport,
    private val capabilities: () -> Set<String> = { emptySet() },
    private val log: EventLog = EventLog(),
    private val onSessionCreated: suspend (String) -> Unit = {},
) {
    constructor(
        client: BridgeClient,
        log: EventLog = EventLog(),
        onSessionCreated: suspend (String) -> Unit = {},
    ) : this(
        transport = BridgeAgentDirectoryTransport(client),
        capabilities = { client.hostCapabilities.value },
        log = log,
        onSessionCreated = onSessionCreated,
    )

    private val _state = MutableStateFlow(AgentDirectoryState())
    val state: StateFlow<AgentDirectoryState> = _state.asStateFlow()

    private val stateLock = Any()
    private val flightLock = Any()
    private var presetFlight: CompletableDeferred<Boolean>? = null
    private val creatingCount = AtomicInteger(0)
    @Volatile private var observingJob: Job? = null
    @Volatile private var observedLink: StateFlow<LinkState>? = null

    val isCapable: Boolean get() = capabilities().contains(ProtocolV1.Capability.AGENTS)

    /**
     * Presets and their capabilities belong to a connection. Reload on every fresh live socket so
     * a roster read that raced the first handshake is not left as a permanent empty screen.
     */
    fun start(scope: CoroutineScope, linkFlow: StateFlow<LinkState>) {
        if (observingJob?.isActive == true) return
        observedLink = linkFlow
        observingJob = scope.launch {
            linkFlow.collectLatest { link ->
                val ready = link is LinkState.Live && link.paired
                if (!ready) synchronized(flightLock) { presetFlight = null }
                edit { s ->
                    s.copy(
                        waitingForHost = !ready, loading = false, errorMessage = null,
                        roster = if (link is LinkState.Live && (!ready || !isCapable)) null else s.roster,
                    )
                }
                if (ready) loadPresets(force = true)
            }
        }
    }

    fun stop() {
        observingJob?.cancel()
        observingJob = null
    }

    fun clearError() = edit { it.copy(errorMessage = null, createErrorMessage = null, lastHostFailure = null) }

    suspend fun loadPresets(force: Boolean = false): Boolean {
        val link = observedLink?.value
        if (link != null && (link !is LinkState.Live || !link.paired)) return false
        if (!isCapable) {
            val message = OrchestrationText.agentCapabilityMissing(
                ProtocolV1.Capability.AGENTS,
                ProtocolV1.Method.PRESETS_LIST,
            )
            edit { it.copy(errorMessage = message) }
            log.write("WARN", "presets.list withheld: hello announced no agents.v1")
            return false
        }
        if (!force && _state.value.roster != null) return true

        var owner = false
        val flight: CompletableDeferred<Boolean> = synchronized(flightLock) {
            val running = presetFlight
            if (running != null) {
                running
            } else {
                owner = true
                CompletableDeferred<Boolean>().also { presetFlight = it }
            }
        }
        if (!owner) return flight.await()

        try {
            if (!force && _state.value.roster != null) {
                flight.complete(true)
                return true
            }
            edit { it.copy(loading = true) }
            val result = readPresets(link)
            flight.complete(result)
            return result
        } catch (cancel: CancellationException) {
            flight.complete(false)
            throw cancel
        } catch (error: Exception) {
            flight.complete(false)
            throw error
        } finally {
            synchronized(flightLock) {
                if (presetFlight === flight) {
                    presetFlight = null
                    edit { it.copy(loading = false) }
                }
            }
        }
    }

    private suspend fun readPresets(link: LinkState?): Boolean {
        return try {
            val body = transport.listPresets()
            if (observedLink?.value !== link) return false
            val roster = AgentPresetRoster.parse(body)
            if (roster == null) {
                edit { it.copy(errorMessage = OrchestrationText.AGENTS_PRESETS_UNUSABLE, lastHostFailure = null) }
                log.write("WARN", "presets.list body carried no presets array")
                false
            } else {
                edit {
                    it.copy(
                        roster = roster,
                        errorMessage = if (roster.isEmpty) OrchestrationText.AGENTS_PRESET_REGISTRY_EMPTY else null,
                        lastHostFailure = null,
                    )
                }
                log.write("ACTION", "presets.list -> ${roster.presets.size} preset(s)")
                true
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (observedLink?.value !== link) return false
            val failure = error.hostBridgeFailure()
            edit { it.copy(errorMessage = error.hostFailureText(), lastHostFailure = failure) }
            log.write("ERROR", "presets.list failed: ${error.hostFailureText()}")
            false
        }
    }

    suspend fun createSession(
        workspaceId: String? = null,
        cwd: String? = null,
        presetId: String? = null,
        sessionId: String? = null,
    ): SessionCreateOutcome {
        if (!isCapable) {
            val reason = OrchestrationText.AGENTS_HOST_UNSUPPORTED
            edit { it.copy(createErrorMessage = reason) }
            log.write("ACTION", "session.create withheld: " + reason)
            return SessionCreateOutcome.NotCreated(reason)
        }
        val count = creatingCount.incrementAndGet()
        edit { it.copy(creating = true) }
        try {
            val request = AgentChannelRequest.createSession(
                workspaceId = workspaceId,
                cwd = cwd,
                presetId = presetId,
                sessionId = sessionId,
            )
            val body = try {
                transport.createSession(request)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val failure = error.hostBridgeFailure()
                val detail = error.hostFailureText()
                edit { it.copy(createErrorMessage = detail, lastHostFailure = failure) }
                log.write("ERROR", "session.create failed: $detail")
                return SessionCreateOutcome.NotCreated(detail, failure)
            }
            val createdId = AgentChannelRequest.createdSessionId(body)
            if (createdId == null) {
                val reason = OrchestrationText.sessionCreateMissingId(body.toString())
                edit { it.copy(createErrorMessage = reason, lastHostFailure = null) }
                log.write("ERROR", "session.create answered without sessionId")
                return SessionCreateOutcome.NotCreated(reason)
            }
            edit {
                it.copy(
                    lastCreatedSessionId = createdId,
                    createErrorMessage = null,
                    lastHostFailure = null,
                )
            }
            log.write("ACTION", "session.create -> $createdId")
            try {
                onSessionCreated(createdId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                log.write("WARN", "session list refresh after create failed: ${error.plainMessage()}")
            }
            return SessionCreateOutcome.Created(createdId)
        } finally {
            val remaining = creatingCount.decrementAndGet()
            edit { it.copy(creating = remaining > 0) }
        }
    }

    private fun edit(transform: (AgentDirectoryState) -> AgentDirectoryState) {
        synchronized(stateLock) {
            _state.value = transform(_state.value)
        }
    }
}
