package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

interface BoardTransport {
    suspend fun boardSnapshot(): JsonObject

    suspend fun boardSnapshot(since: String?): WireAnswer {
        val payload = boardSnapshot()
        return WireAnswer(payload = payload, bytes = utf8Bytes(payload))
    }

    suspend fun boardOptions(): JsonObject
    suspend fun applyBoard(command: BoardCommand): JsonObject
}

class BridgeBoardTransport(private val client: BridgeClient) : BoardTransport {
    override suspend fun boardSnapshot(): JsonObject =
        client.request(ProtocolV1.Method.BOARD_SNAPSHOT, emptyPayload())

    override suspend fun boardSnapshot(since: String?): WireAnswer {
        val payload = client.request(
            ProtocolV1.Method.BOARD_SNAPSHOT,
            sincePayload(since),
        )
        return WireAnswer(payload, utf8Bytes(payload))
    }

    override suspend fun boardOptions(): JsonObject =
        client.request(ProtocolV1.Method.BOARD_OPTIONS, emptyPayload())

    override suspend fun applyBoard(command: BoardCommand): JsonObject =
        client.request(ProtocolV1.Method.BOARD_APPLY, command.payload)

    private fun sincePayload(token: String?): JsonObject = buildJsonObject {
        if (!token.isNullOrEmpty()) put("since", token)
    }
}

sealed interface BoardWriteOutcome {
    val errorMessage: String?
    val hostFailure: BridgeFailure?
    val isSuccess: Boolean get() = this is Applied

    data class Applied(
        val revision: Long,
        val requestId: String,
        val adopted: Boolean,
    ) : BoardWriteOutcome {
        override val errorMessage: String? get() = null
        override val hostFailure: BridgeFailure? get() = null
    }

    data class Refused(
        val failure: BridgeFailure,
        val text: String,
    ) : BoardWriteOutcome {
        override val errorMessage: String get() = text
        override val hostFailure: BridgeFailure get() = failure
    }

    data class Failed(val text: String) : BoardWriteOutcome {
        override val errorMessage: String get() = text
        override val hostFailure: BridgeFailure? get() = null
    }
}

data class BoardState(
    val snapshot: BoardSnapshot? = null,
    val options: BoardOptions? = null,
    val availability: BoardAvailability = StoreAvailability.Unknown,
    val loading: Boolean = false,
    val loadingOptions: Boolean = false,
    val applying: Boolean = false,
    val errorMessage: String? = null,
    val query: BoardQuery = BoardQuery(),
    val lastHostFailure: BridgeFailure? = null,
    val latestEventRevision: Long = 0L,
    val cacheRestored: Boolean = false,
) {
    val isLoaded: Boolean get() = snapshot != null
    val revision: Long? get() = snapshot?.revision
    val groups: List<BoardGroup> get() = snapshot?.groups(query).orEmpty()
    val onBoardCount: Int get() = snapshot?.onBoardTasks?.size ?: 0
    val archivedCount: Int get() = snapshot?.archivedTasks?.size ?: 0
    val power: BoardPower? get() = snapshot?.power
    val scheduler: BoardScheduler? get() = snapshot?.scheduler
    val sessionDefaultPermission: String?
        get() = options?.sessionDefaultPermission ?: snapshot?.sessionDefaultPermission
    val cardDefaults: BoardCardDefaults?
        get() = options?.cardDefaults ?: snapshot?.cardDefaults
    val maxSubtaskDepth: Int? get() = options?.maxSubtaskDepth ?: snapshot?.maxSubtaskDepth
    val teamRunAvailable: Boolean? get() = options?.teamRunAvailable ?: snapshot?.teamRunAvailable
    val goalRunEnabled: Boolean? get() = options?.goalRunEnabled ?: snapshot?.goalRunEnabled
    val catalog: BoardModelCatalog? get() = options?.catalog
    val permissionChoices: List<BoardPermissionChoice>
        get() = BoardRules.permissionChoices(sessionDefaultPermission)
    val modelOptions: List<BoardModelOption> get() = BoardRules.modelOptions(catalog)

    fun effortOptions(provider: String, model: String): List<BoardEffortOption> =
        BoardRules.effortOptions(catalog, provider, model)

    fun task(id: String): BoardTask? = snapshot?.task(id)
}

/**
 * Board domain store (protocol v1 §12, §15). Writes go only through board.apply; optimistic UI
 * projections are rolled back on failure unless a newer host revision has already landed.
 *
 * All published snapshots are immutable data classes exposed via StateFlow. Multiple BoardStore
 * instances can observe the same BridgeClient.signals SharedFlow without competing for events.
 */
class BoardStore(
    private val transport: BoardTransport,
    private val capabilities: () -> Set<String> = { emptySet() },
    private val log: EventLog = EventLog(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val signals: Flow<BridgeSignal>? = null,
    private val linkFlow: StateFlow<LinkState>? = null,
    private val cache: BoardSnapshotCache? = null,
) {
    constructor(
        client: BridgeClient,
        log: EventLog = EventLog(),
        scope: CoroutineScope? = null,
        clock: () -> Long = { System.currentTimeMillis() },
        cache: BoardSnapshotCache? = null,
    ) : this(
        transport = BridgeBoardTransport(client),
        capabilities = { client.hostCapabilities.value },
        log = log,
        clock = clock,
        signals = client.signals,
        linkFlow = client.link,
        cache = cache,
    ) {
        if (scope != null) start(scope)
    }

    private val _state = MutableStateFlow(BoardState())
    val state: StateFlow<BoardState> = _state.asStateFlow()

    private val stateLock = Any()
    private val refreshMutex = Mutex()
    private val loadingOptionsFlag = AtomicBoolean(false)
    private val applyingFlag = AtomicBoolean(false)
    private val latestEventRevision = AtomicLong(0L)
    @Volatile private var adoptedToken: String? = null
    @Volatile private var observingJob: Job? = null

    val snapshot: BoardSnapshot? get() = _state.value.snapshot
    val options: BoardOptions? get() = _state.value.options
    val availability: BoardAvailability get() = _state.value.availability
    val loading: Boolean get() = _state.value.loading
    val loadingOptions: Boolean get() = _state.value.loadingOptions
    val applying: Boolean get() = _state.value.applying
    val errorMessage: String? get() = _state.value.errorMessage
    val isLoaded: Boolean get() = _state.value.isLoaded
    val revision: Long? get() = _state.value.revision
    val groups: List<BoardGroup> get() = _state.value.groups
    val onBoardCount: Int get() = _state.value.onBoardCount
    val archivedCount: Int get() = _state.value.archivedCount
    val power: BoardPower? get() = _state.value.power
    val scheduler: BoardScheduler? get() = _state.value.scheduler
    val sessionDefaultPermission: String? get() = _state.value.sessionDefaultPermission
    val cardDefaults: BoardCardDefaults? get() = _state.value.cardDefaults
    val maxSubtaskDepth: Int? get() = _state.value.maxSubtaskDepth
    val teamRunAvailable: Boolean? get() = _state.value.teamRunAvailable
    val goalRunEnabled: Boolean? get() = _state.value.goalRunEnabled
    val catalog: BoardModelCatalog? get() = _state.value.catalog
    val permissionChoices: List<BoardPermissionChoice> get() = _state.value.permissionChoices
    val modelOptions: List<BoardModelOption> get() = _state.value.modelOptions
    val isCapable: Boolean get() = capabilities().contains(ProtocolV1.Capability.BOARD)

    fun effortOptions(provider: String, model: String): List<BoardEffortOption> =
        _state.value.effortOptions(provider, model)

    fun task(id: String): BoardTask? = _state.value.task(id)

    fun setQuery(query: BoardQuery) {
        edit { it.copy(query = query) }
    }

    fun updateQuery(transform: (BoardQuery) -> BoardQuery) {
        edit { it.copy(query = transform(it.query)) }
    }

    fun clearError() {
        edit { it.copy(errorMessage = null, lastHostFailure = null) }
    }

    suspend fun hydrateFromCache() {
        if (_state.value.snapshot != null) return
        val cached = try { cache?.load() } catch (error: Exception) {
            log.write("WARN", "board launch cache unreadable: ${error.javaClass.simpleName}")
            null
        } ?: return
        synchronized(stateLock) {
            if (_state.value.snapshot == null) {
                _state.value = _state.value.copy(snapshot = cached.snapshot, cacheRestored = true)
                adoptedToken = cached.token?.takeIf { it.isNotEmpty() }
            }
        }
    }

    suspend fun load() {
        refresh("load")
    }

    suspend fun refresh(reason: String = "refresh") {
        refreshMutex.withLock {
            edit { it.copy(loading = true) }
            try {
                read(reason)
                catchUp()
            } finally {
                edit { it.copy(loading = false) }
            }
        }
    }

    suspend fun loadOptions(): Boolean {
        if (!loadingOptionsFlag.compareAndSet(false, true)) return false
        edit { it.copy(loadingOptions = true) }
        try {
            val payload = try {
                transport.boardOptions()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                noteReadFailure(error, ProtocolV1.Method.BOARD_OPTIONS)
                return false
            }
            val parsed = BoardOptions.parse(payload)
            if (parsed == null) {
                edit { it.copy(errorMessage = OrchestrationText.BOARD_OPTIONS_UNUSABLE) }
                log.write("WARN", "board.options body had no object shape")
                return false
            }
            edit {
                it.copy(
                    options = parsed,
                    availability = StoreAvailability.Available,
                    errorMessage = null,
                    lastHostFailure = null,
                )
            }
            val models = parsed.catalog?.groups?.sumOf { it.models.size } ?: 0
            val groupsCount = parsed.catalog?.groups?.size ?: 0
            log.write("ACTION", "board.options -> $groupsCount group(s), $models model(s)")
            return true
        } finally {
            loadingOptionsFlag.set(false)
            edit { it.copy(loadingOptions = false) }
        }
    }

    private suspend fun read(reason: String): Boolean {
        var since: String? = adoptedToken?.takeIf { it.isNotEmpty() }
        var reAsked = false
        while (true) {
            val answer = try {
                transport.boardSnapshot(since)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                noteReadFailure(error, ProtocolV1.Method.BOARD_SNAPSHOT)
                return false
            }
            val parsed = BoardAnswer.parse(answer.payload)
            if (parsed == null) {
                edit { it.copy(errorMessage = OrchestrationText.BOARD_SNAPSHOT_UNUSABLE) }
                log.write("WARN", "board.snapshot body had no usable snapshot")
                return false
            }
            when (val body = parsed.body) {
                is BoardAnswer.Body.Reset -> {
                    val adopted = adopt(
                        body.snapshot,
                        parsed.frame.token.takeIf { it.isNotEmpty() },
                        clearMissingToken = true,
                    )
                    edit {
                        it.copy(
                            availability = StoreAvailability.Available,
                            errorMessage = null,
                            lastHostFailure = null,
                        )
                    }
                    val baseWord = if (since.isNullOrEmpty()) "no base" else "since"
                    if (adopted) persistCache()
                    val tail = if (adopted) "" else " [kept the newer local snapshot]"
                    log.write(
                        "ACTION",
                        "board.snapshot ($baseWord) -> mode=reset rows=${body.snapshot.tasks.size} ($reason), revision ${body.snapshot.revision}$tail",
                    )
                    return adopted
                }
                is BoardAnswer.Body.Delta -> {
                    val delta = body.delta
                    val revision = delta.revision
                    if (revision == null) {
                        if (reAsked) {
                            edit { it.copy(errorMessage = OrchestrationText.BOARD_DELTA_NO_REVISION) }
                            log.write("ERROR", OrchestrationText.BOARD_DELTA_NO_REVISION)
                            return false
                        }
                        log.write("WARN", "board delta carried no revision; re-asking for a whole body")
                        reAsked = true
                        since = null
                        continue
                    }
                    when (foldDelta(revision, delta, parsed.frame.token, reason)) {
                        DeltaFold.Adopted -> {
                            persistCache()
                            return true
                        }
                        DeltaFold.OlderOrIgnored -> return false
                        DeltaFold.NeedsReset -> {
                            if (reAsked) {
                                val message = if (_state.value.snapshot == null) {
                                    OrchestrationText.BOARD_DELTA_NO_BASE
                                } else {
                                    OrchestrationText.BOARD_DELTA_UNAPPLIABLE
                                }
                                edit { it.copy(errorMessage = message) }
                                log.write("ERROR", message)
                                return false
                            }
                            log.write("WARN", "board delta could not be applied; re-asking without a base")
                            reAsked = true
                            since = null
                        }
                    }
                }
            }
        }
    }

    private enum class DeltaFold { Adopted, OlderOrIgnored, NeedsReset }

    private fun foldDelta(
        revision: Long,
        delta: BoardDelta,
        token: String,
        reason: String,
    ): DeltaFold {
        synchronized(stateLock) {
            val current = _state.value.snapshot
            if (revision < (current?.revision ?: 0L)) {
                log.write("WARN", "board delta revision $revision older than ${current?.revision}; kept newer")
                return DeltaFold.OlderOrIgnored
            }
            if (current == null) {
                log.write("WARN", "board delta with no board held")
                return DeltaFold.NeedsReset
            }
            val merged = RowMerge.applyDelta(current.tasks, delta.changed, delta.removed)
            if (merged.unknown.isNotEmpty()) {
                log.write("WARN", "board delta named ${merged.unknown.size} unknown id(s)")
                return DeltaFold.NeedsReset
            }
            _state.value = _state.value.copy(
                snapshot = current.replacing(merged.rows, revision),
                cacheRestored = false,
                availability = StoreAvailability.Available,
                errorMessage = null,
                lastHostFailure = null,
            )
            adoptedToken = token.takeIf { it.isNotEmpty() }
            log.write("SYNC", "board delta applied at revision $revision ($reason)")
            return DeltaFold.Adopted
        }
    }

    private suspend fun catchUp() {
        while (true) {
            val target = latestEventRevision.get()
            val before = _state.value.snapshot?.revision ?: 0L
            if (target <= before) return
            val ok = read("catch-up @$target")
            val after = _state.value.snapshot?.revision ?: 0L
            if (!ok || after <= before) return
            log.write("SYNC", "board was behind revision $target; refetched to $after")
        }
    }

    private fun adopt(incoming: BoardSnapshot, token: String?, clearMissingToken: Boolean = false): Boolean {
        synchronized(stateLock) {
            val current = _state.value.snapshot
            if (current == null) {
                _state.value = _state.value.copy(snapshot = incoming, cacheRestored = false)
                if (token != null || clearMissingToken) adoptedToken = token
                return true
            }
            if (incoming.revision < current.revision) {
                log.write("WARN", "board snapshot revision ${incoming.revision} is older than ${current.revision}; kept the newer one")
                return false
            }
            _state.value = _state.value.copy(snapshot = current.merging(incoming), cacheRestored = false)
            // board.apply answers normally carry no sync token: keep the token belonging to our
            // last adopted read instead of regressing it to null.
            if (token != null || clearMissingToken) adoptedToken = token
            return true
        }
    }

    suspend fun noteEvent(topic: String, payload: JsonElement) {
        if (!offerEvent(topic, payload)) return
        refresh("board.changed")
    }

    /**
     * Non-suspending event intake for broadcast collectors. Updates lag tracking immediately and
     * returns true when a refetch is needed, without blocking BridgeClient.signals delivery.
     */
    fun offerEvent(topic: String, payload: JsonElement): Boolean {
        if (topic != ProtocolV1.Topic.BOARD_CHANGED) return false
        val body = payload as? JsonObject
        val eventRevision = body?.wireLong("revision")
        if (eventRevision == null) {
            log.write("WARN", "board.changed without a revision; ignored")
            return false
        }
        latestEventRevision.updateAndGet { previous -> maxOf(previous, eventRevision) }
        edit { it.copy(latestEventRevision = maxOf(it.latestEventRevision, eventRevision)) }
        val current = _state.value.snapshot ?: return false
        if (eventRevision <= current.revision) {
            log.write("WARN", "board.changed revision $eventRevision is not ahead of ${current.revision}; no refetch")
            return false
        }
        return true
    }

    fun start(scope: CoroutineScope) {
        if (observingJob?.isActive == true) return
        val parentJob = scope.coroutineContext[Job]
        val child = SupervisorJob(parentJob)
        observingJob = child
        val observerScope = CoroutineScope(scope.coroutineContext + child)
        signals?.let { flow ->
            observerScope.launch {
                flow.collect { signal ->
                    when (signal) {
                        is BridgeSignal.Event -> {
                            if (offerEvent(signal.topic, signal.payload)) {
                                observerScope.launch { refresh("signal board.changed") }
                            }
                        }
                        is BridgeSignal.Gap -> {
                            log.write("SYNC", "event gap ${signal.expected}..${signal.received}; refreshing board")
                            observerScope.launch { load() }
                        }
                        is BridgeSignal.Notice -> Unit
                    }
                }
            }
        }
        linkFlow?.let { flow ->
            observerScope.launch {
                var wasLive = flow.value is LinkState.Live
                flow.collect { linkState ->
                    val isLive = linkState is LinkState.Live
                    if (!isLive) {
                        adoptedToken = null
                    } else if (!wasLive) {
                        adoptedToken = null
                        // A cold launch asks before the socket is live. That first refusal must not
                        // poison the board forever: every new live connection refreshes both read
                        // surfaces, including when no launch cache has painted a snapshot yet.
                        observerScope.launch {
                            loadOptions()
                            load()
                        }
                    }
                    wasLive = isLive
                }
            }
            if (flow.value is LinkState.Live) {
                observerScope.launch {
                    loadOptions()
                    load()
                }
            }
        }
    }

    fun stop() {
        observingJob?.cancel()
        observingJob = null
    }

    suspend fun apply(action: BoardAction): Boolean =
        applyDetailed(action) is BoardWriteOutcome.Applied

    suspend fun applyDetailed(action: BoardAction): BoardWriteOutcome =
        runApply(BoardCommand(action = action))

    /**
     * Applies an explicit command. Use this overload only when intentionally retrying the same
     * idempotency key after an unknown outcome; normal UI writes call apply(action), which always
     * mints a fresh requestId (protocol v1 §12.3).
     */
    suspend fun applyCommand(command: BoardCommand): BoardWriteOutcome = runApply(command)

    private suspend fun runApply(command: BoardCommand): BoardWriteOutcome {
        val action = command.action
        if (!applyingFlag.compareAndSet(false, true)) {
            edit { it.copy(errorMessage = OrchestrationText.BOARD_BUSY) }
            return BoardWriteOutcome.Failed(OrchestrationText.BOARD_BUSY)
        }
        val projectionPair: Pair<BoardSnapshot?, BoardSnapshot?> = synchronized(stateLock) {
            val previous = _state.value.snapshot
            val projected = previous?.projecting(action, clock())
            _state.value = _state.value.copy(
                snapshot = projected ?: previous,
                applying = true,
            )
            previous to projected
        }
        val previous = projectionPair.first
        val projectedSnapshot = projectionPair.second
        val expectedSnapshot = projectedSnapshot ?: previous
        val projectedRevision = previous?.revision
        try {
            val payload = try {
                transport.applyBoard(command)
            } catch (cancel: CancellationException) {
                rollback(previous, expectedSnapshot, projectedRevision)
                throw cancel
            } catch (error: Exception) {
                rollback(previous, expectedSnapshot, projectedRevision)
                if (latestEventRevision.get() > (_state.value.snapshot?.revision ?: 0L)) {
                    refreshMutex.withLock { catchUp() }
                }
                val text = OrchestrationText.boardApplyFailed(action.kind, error.hostFailureText())
                val refusal = error.hostBridgeFailure()
                edit { it.copy(errorMessage = text, lastHostFailure = refusal) }
                log.write("ERROR", text)
                return if (refusal != null) {
                    BoardWriteOutcome.Refused(refusal, text)
                } else {
                    BoardWriteOutcome.Failed(text)
                }
            }
            val parsed = BoardSnapshot.parseResponse(payload)
            if (parsed == null) {
                rollback(previous, expectedSnapshot, projectedRevision)
                val text = OrchestrationText.boardApplyMissingSnapshot(action.kind)
                edit { it.copy(errorMessage = text, lastHostFailure = null) }
                log.write("WARN", "board.apply ${action.kind} answered without a snapshot; rolled back")
                return BoardWriteOutcome.Failed(text)
            }
            val adopted = adopt(parsed, payload.wireString("token")?.takeIf { it.isNotEmpty() })
            edit {
                it.copy(
                    availability = StoreAvailability.Available,
                    errorMessage = null,
                    lastHostFailure = null,
                )
            }
            if (adopted) persistCache()
            log.write("ACTION", "board.apply ${action.kind} requestId=${command.requestId} -> revision ${parsed.revision}")
            // Serialize with refresh() so a slow read using an older base token cannot land
            // after this apply and roll adoptedToken (or an equal-revision snapshot) back.
            refreshMutex.withLock { catchUp() }
            return BoardWriteOutcome.Applied(
                revision = parsed.revision,
                requestId = command.requestId,
                adopted = adopted,
            )
        } finally {
            applyingFlag.set(false)
            edit { it.copy(applying = false) }
        }
    }

    private fun persistCache() {
        val writer = cache ?: return
        val pair = synchronized(stateLock) { _state.value.snapshot to adoptedToken }
        val snapshot = pair.first ?: return
        try { writer.save(CachedBoardSnapshot(snapshot, pair.second)) }
        catch (error: Exception) { log.write("WARN", "board launch cache write failed: ${error.javaClass.simpleName}") }
    }

    private fun rollback(previous: BoardSnapshot?, expected: BoardSnapshot?, ifRevisionIs: Long?) {
        synchronized(stateLock) {
            // Identity check prevents rolling back over a concurrent host read that landed at
            // the same ledger revision while this write was in flight.
            if (_state.value.snapshot === expected && _state.value.snapshot?.revision == ifRevisionIs) {
                _state.value = _state.value.copy(snapshot = previous)
            }
        }
    }

    private fun noteReadFailure(error: Throwable, action: String) {
        val failure = error.hostBridgeFailure()
        if (failure != null && failure.code == ProtocolV1.Code.UNKNOWN_METHOD) {
            edit {
                it.copy(
                    availability = StoreAvailability.Unavailable(failure.code),
                    errorMessage = null,
                    lastHostFailure = null,
                )
            }
            log.write("WARN", "$action -> unknown-method; this host serves no board.v1")
            return
        }
        val text = OrchestrationText.methodFailed(action, error.hostFailureText())
        edit { it.copy(errorMessage = text, lastHostFailure = failure) }
        log.write("ERROR", text)
    }

    private fun edit(transform: (BoardState) -> BoardState) {
        synchronized(stateLock) {
            _state.value = transform(_state.value)
        }
    }
}
