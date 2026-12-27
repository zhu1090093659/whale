package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

interface SquadsTransport {
    suspend fun squadsState(): JsonObject
    suspend fun squadsList(): JsonObject
    suspend fun squadsRuns(): JsonObject
    suspend fun squadsRunMember(squadId: String, memberId: String, firstMessage: String?): JsonObject
    suspend fun squadsRunSquad(squadId: String, goal: String?): JsonObject
}

class BridgeSquadsTransport(private val client: BridgeClient) : SquadsTransport {
    override suspend fun squadsState(): JsonObject =
        client.request(ProtocolV1.Method.SQUADS_STATE, emptyPayload())

    override suspend fun squadsList(): JsonObject =
        client.request(ProtocolV1.Method.SQUADS_LIST, emptyPayload())

    override suspend fun squadsRuns(): JsonObject =
        client.request(ProtocolV1.Method.SQUADS_RUNS, emptyPayload())

    override suspend fun squadsRunMember(
        squadId: String,
        memberId: String,
        firstMessage: String?,
    ): JsonObject = client.request(
        ProtocolV1.Method.SQUADS_RUN_MEMBER,
        SquadsRequest.runMember(squadId, memberId, firstMessage),
    )

    override suspend fun squadsRunSquad(squadId: String, goal: String?): JsonObject =
        client.request(ProtocolV1.Method.SQUADS_RUN_SQUAD, SquadsRequest.runSquad(squadId, goal))
}

data class SquadMemberDirectoryEntry(
    val squadId: String,
    val squadName: String,
    val member: SquadMember,
) {
    val key: String get() = "$squadId:${member.id}"
    val memberId: String get() = member.id
    val title: String get() = member.title
}

data class SquadsUiState(
    val availability: SquadsAvailability = StoreAvailability.Unknown,
    val squads: List<Squad> = emptyList(),
    val runs: List<SquadRun> = emptyList(),
    val presets: List<String>? = null,
    val ownerPid: Int? = null,
    val loading: Boolean = false,
    val loadingList: Boolean = false,
    val loadingRuns: Boolean = false,
    val errorMessage: String? = null,
    val lastRun: SquadRun? = null,
    val runningMemberId: String? = null,
    val runningSquadId: String? = null,
    val lastHostFailure: BridgeFailure? = null,
) {
    val isUnavailable: Boolean get() = availability.isUnavailable
    val hasRunInFlight: Boolean get() = runningMemberId != null || runningSquadId != null

    fun squad(id: String): Squad? = squads.firstOrNull { it.id == id }

    /** Runs whose squad still exists on the host; stale host rows are not phantom squads. */
    val attachedRuns: List<SquadRun> get() = runs.filter { squad(it.squadId) != null }

    fun runsFor(squadId: String): List<SquadRun> =
        runs.filter { it.squadId == squadId }.sortedByDescending { it.createdAt }

    fun member(squadId: String, memberId: String): SquadMember? =
        squad(squadId)?.member(memberId)

    val memberDirectory: List<SquadMemberDirectoryEntry>
        get() = squads.flatMap { squad ->
            squad.members.map { member ->
                SquadMemberDirectoryEntry(squadId = squad.id, squadName = squad.title, member = member)
            }
        }

    fun membersByPreset(presetId: String): List<SquadMemberDirectoryEntry> =
        memberDirectory.filter { it.member.preset == presetId }
}

/**
 * Squads domain store (protocol v1 §27). Capability squads.v1 gates every method so an unsupported
 * host is never sent a frame. Run writes call only squads.runMember / squads.runSquad and keep
 * host plugin error codes and messages verbatim.
 */
class SquadsStore(
    private val transport: SquadsTransport,
    private val capabilities: () -> Set<String> = { emptySet() },
    private val log: EventLog = EventLog(),
    private val signals: Flow<BridgeSignal>? = null,
    private val linkFlow: StateFlow<LinkState>? = null,
) {
    constructor(
        client: BridgeClient,
        log: EventLog = EventLog(),
        scope: CoroutineScope? = null,
    ) : this(
        transport = BridgeSquadsTransport(client),
        capabilities = { client.hostCapabilities.value },
        log = log,
        signals = client.signals,
        linkFlow = client.link,
    ) {
        if (scope != null) start(scope)
    }

    private val _state = MutableStateFlow(SquadsUiState())
    val state: StateFlow<SquadsUiState> = _state.asStateFlow()

    private val stateLock = Any()
    private val loadingFlag = AtomicBoolean(false)
    private val loadingListFlag = AtomicBoolean(false)
    private val loadingRunsFlag = AtomicBoolean(false)
    @Volatile private var observingJob: Job? = null

    val availability: SquadsAvailability get() = _state.value.availability
    val squads: List<Squad> get() = _state.value.squads
    val runs: List<SquadRun> get() = _state.value.runs
    val presets: List<String>? get() = _state.value.presets
    val ownerPid: Int? get() = _state.value.ownerPid
    val loading: Boolean get() = _state.value.loading
    val loadingList: Boolean get() = _state.value.loadingList
    val loadingRuns: Boolean get() = _state.value.loadingRuns
    val errorMessage: String? get() = _state.value.errorMessage
    val lastRun: SquadRun? get() = _state.value.lastRun
    val runningMemberId: String? get() = _state.value.runningMemberId
    val runningSquadId: String? get() = _state.value.runningSquadId
    val lastHostFailure: BridgeFailure? get() = _state.value.lastHostFailure
    val isCapable: Boolean get() = capabilities().contains(ProtocolV1.Capability.SQUADS)
    val hasRunInFlight: Boolean get() = _state.value.hasRunInFlight
    val memberDirectory: List<SquadMemberDirectoryEntry> get() = _state.value.memberDirectory

    fun squad(id: String): Squad? = _state.value.squad(id)
    fun runsFor(squadId: String): List<SquadRun> = _state.value.runsFor(squadId)
    fun member(squadId: String, memberId: String): SquadMember? = _state.value.member(squadId, memberId)
    fun membersByPreset(presetId: String): List<SquadMemberDirectoryEntry> = _state.value.membersByPreset(presetId)
    fun clearError() = edit { it.copy(errorMessage = null, lastHostFailure = null) }

    suspend fun refresh() {
        if (!loadingFlag.compareAndSet(false, true)) {
            log.write("SYNC", "squads.state already in flight; the second ask was dropped")
            return
        }
        edit { it.copy(loading = true) }
        try {
            if (!isCapable) {
                if (_state.value.availability != StoreAvailability.Unavailable(ProtocolV1.Capability.SQUADS)) {
                    log.write("SYNC", "squads.state not sent: hello announced no squads.v1")
                }
                clearUnavailable(ProtocolV1.Capability.SQUADS)
                return
            }
            val body = try {
                transport.squadsState()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                settleReadError(ProtocolV1.Method.SQUADS_STATE, error)
                return
            }
            val parsed = SquadsState.parse(body)
            if (parsed == null) {
                edit { it.copy(errorMessage = OrchestrationText.SQUADS_STATE_UNUSABLE) }
                log.write("ERROR", "squads.state: unparseable body")
                return
            }
            edit {
                it.copy(
                    availability = StoreAvailability.Available,
                    errorMessage = null,
                    lastHostFailure = null,
                    squads = parsed.squads,
                    runs = parsed.runs,
                    presets = parsed.presets,
                    ownerPid = parsed.ownerPid,
                )
            }
            log.write("SYNC", "squads.state -> ${parsed.squads.size} squad(s), ${parsed.runs.size} run(s)")
            val rawSquads = body.wireArr("squads")?.size ?: parsed.squads.size
            val rawRuns = body.wireArr("runs")?.size ?: parsed.runs.size
            val droppedSquads = rawSquads - parsed.squads.size
            val droppedRuns = rawRuns - parsed.runs.size
            if (droppedSquads > 0 || droppedRuns > 0) {
                log.write("WARN", "squads.state: dropped $droppedSquads squad row(s) and $droppedRuns run row(s)")
            }
        } finally {
            loadingFlag.set(false)
            edit { it.copy(loading = false) }
        }
    }

    /** Reads squads.list (definition half only; runs remain untouched). */
    suspend fun loadList(): Boolean {
        if (!loadingListFlag.compareAndSet(false, true)) return false
        edit { it.copy(loadingList = true) }
        try {
            if (!isCapable) {
                clearUnavailable(ProtocolV1.Capability.SQUADS)
                return false
            }
            val body = try {
                transport.squadsList()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                settleReadError(ProtocolV1.Method.SQUADS_LIST, error)
                return false
            }
            val rows = SquadsHalf.squads(body)
            if (rows == null) {
                edit { it.copy(errorMessage = OrchestrationText.SQUADS_LIST_UNUSABLE) }
                log.write("WARN", "squads.list: reply carried no squads array")
                return false
            }
            edit {
                it.copy(
                    squads = rows,
                    availability = StoreAvailability.Available,
                    errorMessage = null,
                    lastHostFailure = null,
                )
            }
            log.write("SYNC", "squads.list -> ${rows.size} squad(s)")
            return true
        } finally {
            loadingListFlag.set(false)
            edit { it.copy(loadingList = false) }
        }
    }

    /** Reads squads.runs (run half only; squad definitions remain untouched). */
    suspend fun loadRuns(): Boolean {
        if (!loadingRunsFlag.compareAndSet(false, true)) return false
        edit { it.copy(loadingRuns = true) }
        try {
            if (!isCapable) {
                clearUnavailable(ProtocolV1.Capability.SQUADS)
                return false
            }
            val body = try {
                transport.squadsRuns()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                settleReadError(ProtocolV1.Method.SQUADS_RUNS, error)
                return false
            }
            val rows = SquadsHalf.runs(body)
            if (rows == null) {
                edit { it.copy(errorMessage = OrchestrationText.SQUADS_RUNS_UNUSABLE) }
                log.write("WARN", "squads.runs: reply carried no runs array")
                return false
            }
            edit { it.copy(runs = rows, availability = StoreAvailability.Available, errorMessage = null, lastHostFailure = null) }
            log.write("SYNC", "squads.runs -> ${rows.size} run(s)")
            return true
        } finally {
            loadingRunsFlag.set(false)
            edit { it.copy(loadingRuns = false) }
        }
    }

    suspend fun runMember(
        squadId: String,
        memberId: String,
        firstMessage: String? = null,
    ): SquadRunOutcome {
        val missing = ArrayList<String>()
        if (squadId.trim().isEmpty()) missing.add("squadId")
        if (memberId.trim().isEmpty()) missing.add("memberId")
        edit { it.copy(runningMemberId = memberId.ifEmpty { null }) }
        try {
            return startRun(ProtocolV1.Method.SQUADS_RUN_MEMBER, missing) {
                transport.squadsRunMember(squadId, memberId, firstMessage)
            }
        } finally {
            edit { it.copy(runningMemberId = null) }
        }
    }

    suspend fun runSquad(squadId: String, goal: String? = null): SquadRunOutcome {
        val missing = if (squadId.trim().isEmpty()) listOf("squadId") else emptyList()
        edit { it.copy(runningSquadId = squadId.ifEmpty { null }) }
        try {
            return startRun(ProtocolV1.Method.SQUADS_RUN_SQUAD, missing) {
                transport.squadsRunSquad(squadId, goal)
            }
        } finally {
            edit { it.copy(runningSquadId = null) }
        }
    }

    private suspend fun startRun(
        method: String,
        missing: List<String>,
        send: suspend () -> JsonObject,
    ): SquadRunOutcome {
        if (!isCapable) {
            log.write("WARN", "$method not sent: hello announced no squads.v1")
            return SquadRunOutcome.NotSent(OrchestrationText.SQUADS_HOST_UNSUPPORTED)
        }
        if (missing.isNotEmpty()) {
            log.write("WARN", "$method not sent: ${missing.joinToString(", ")} empty")
            return SquadRunOutcome.NotSent(OrchestrationText.SQUADS_MISSING_TARGET)
        }
        return try {
            val body = send()
            val run = SquadRun.parse(body.wireObj("run"))
            if (run == null) {
                val reason = OrchestrationText.SQUADS_RUN_MISSING
                edit { it.copy(errorMessage = reason) }
                log.write("ERROR", "$method: the reply carried no readable run")
                SquadRunOutcome.Unreadable(reason)
            } else {
                edit {
                    it.copy(
                        availability = StoreAvailability.Available,
                        errorMessage = null,
                        lastHostFailure = null,
                        lastRun = run,
                        runs = upsertRun(it.runs, run),
                    )
                }
                log.write("ACTION", "$method -> ${run.id} ${run.kind.word} ${run.status.word}, session ${run.sessionId ?: "-"}")
                readRunsAfterStart()
                SquadRunOutcome.Started(run)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val failure = error.hostBridgeFailure()
            if (failure != null && failure.code == ProtocolV1.Code.UNKNOWN_METHOD) {
                edit { it.copy(availability = StoreAvailability.Unavailable(failure.code)) }
            }
            val detail = error.hostFailureText()
            val text = OrchestrationText.methodFailed(method, detail)
            edit { it.copy(errorMessage = text, lastHostFailure = failure) }
            log.write("ERROR", text)
            if (failure != null) SquadRunOutcome.Refused(failure) else SquadRunOutcome.Failed(detail)
        }
    }

    private suspend fun readRunsAfterStart() {
        try {
            val body = transport.squadsRuns()
            val rows = SquadsHalf.runs(body)
            if (rows == null) {
                log.write("WARN", "squads.runs: the reply carried no runs array")
                return
            }
            edit { it.copy(runs = rows) }
            log.write("SYNC", "squads.runs -> ${rows.size} run(s)")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            log.write("WARN", "squads.runs after a run: ${error.plainMessage()}")
        }
    }

    private fun upsertRun(existing: List<SquadRun>, run: SquadRun): List<SquadRun> {
        val list = existing.toMutableList()
        val index = list.indexOfFirst { it.id == run.id }
        if (index >= 0) list[index] = run else list.add(run)
        return list.toList()
    }

    private fun clearUnavailable(code: String) {
        edit {
            it.copy(
                availability = StoreAvailability.Unavailable(code),
                squads = emptyList(),
                runs = emptyList(),
                presets = null,
                ownerPid = null,
                errorMessage = null,
                lastHostFailure = null,
            )
        }
    }

    private fun settleReadError(method: String, error: Throwable) {
        val failure = error.hostBridgeFailure()
        if (failure != null &&
            (failure.code == ProtocolV1.Code.UNKNOWN_METHOD || failure.code == ProtocolV1.Code.SQUADS_UNAVAILABLE)
        ) {
            clearUnavailable(failure.code)
            log.write("SYNC", "$method: ${failure.code}; this host serves no squads")
            return
        }
        val text = OrchestrationText.methodFailed(method, error.hostFailureText())
        edit { it.copy(errorMessage = text, lastHostFailure = failure) }
        log.write("ERROR", text)
    }

    fun start(scope: CoroutineScope) {
        if (observingJob?.isActive == true) return
        val child = SupervisorJob(scope.coroutineContext[Job])
        observingJob = child
        val observerScope = CoroutineScope(scope.coroutineContext + child)
        signals?.let { flow ->
            observerScope.launch {
                flow.collect { signal ->
                    // §27.7 defines no squads push topic; only sequence gaps trigger a resync.
                    if (signal is BridgeSignal.Gap && isCapable && _state.value.availability == StoreAvailability.Available) {
                        observerScope.launch { refresh() }
                    }
                }
            }
        }
        linkFlow?.let { flow ->
            observerScope.launch {
                var wasLive = flow.value is LinkState.Live
                flow.collect { linkState ->
                    val isLive = linkState is LinkState.Live
                    if (isLive && !wasLive && isCapable) {
                        observerScope.launch { refresh() }
                    }
                    wasLive = isLive
                }
            }
        }
    }

    fun stop() {
        observingJob?.cancel()
        observingJob = null
    }

    private fun edit(transform: (SquadsUiState) -> SquadsUiState) {
        synchronized(stateLock) {
            _state.value = transform(_state.value)
        }
    }
}
