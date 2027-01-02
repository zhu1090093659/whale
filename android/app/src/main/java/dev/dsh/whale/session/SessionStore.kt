package dev.dsh.whale.session

import dev.dsh.whale.session.model.Roster
import android.content.Context
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.EnvelopeException
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.parse
import dev.dsh.whale.core.string
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.security.DeviceIdentity
import dev.dsh.whale.session.cache.CachedRoster
import dev.dsh.whale.session.cache.InMemoryKeyValueStore
import dev.dsh.whale.session.cache.KeyValueStore
import dev.dsh.whale.session.cache.RoomSessionCache
import dev.dsh.whale.session.cache.SessionCacheDatabase
import dev.dsh.whale.session.cache.SessionCacheStore
import dev.dsh.whale.session.cache.SharedPreferencesKeyValueStore
import dev.dsh.whale.session.model.AgentPresetRoster
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.AttachmentLimits
import dev.dsh.whale.session.model.AttachmentRejection
import dev.dsh.whale.session.model.BinaryData
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.CredentialState
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.FileReferenceItem
import dev.dsh.whale.session.model.FileStageLimits
import dev.dsh.whale.session.model.GlobalSearchPage
import dev.dsh.whale.session.model.QueueItem
import dev.dsh.whale.session.model.StagedFileAttachment
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobsAvailability
import dev.dsh.whale.session.model.JobsBox
import dev.dsh.whale.session.model.JobsReducer
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.ModelCatalog
import dev.dsh.whale.session.model.ModelSelection
import dev.dsh.whale.session.model.OutboxAttachment
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.PermissionCurrent
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.RosterQuery
import dev.dsh.whale.session.model.RosterScope
import dev.dsh.whale.session.model.RosterSection
import dev.dsh.whale.session.model.RowMerge
import dev.dsh.whale.session.model.SessionAdminOutcome
import dev.dsh.whale.session.model.SessionAttachment
import dev.dsh.whale.session.model.SessionCreateOutcome
import dev.dsh.whale.session.model.SessionForkEntry
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.model.SessionForkRefusal
import dev.dsh.whale.session.model.SessionPermissions
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.SessionTitles
import dev.dsh.whale.session.model.SlashCommandCatalog
import dev.dsh.whale.session.model.SlashCommandItem
import dev.dsh.whale.session.model.SlashCommandLine
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.TopicThread
import dev.dsh.whale.session.model.TopicThreadAnchors
import dev.dsh.whale.session.model.TopicThreadLedger
import dev.dsh.whale.session.model.TopicThreadPlacement
import dev.dsh.whale.session.model.ToolImageBook
import dev.dsh.whale.session.model.ToolImageFailureCode
import dev.dsh.whale.session.model.ToolImageMove
import dev.dsh.whale.session.model.ToolImageOutcome
import dev.dsh.whale.session.model.ToolImagePresentation
import dev.dsh.whale.session.model.ToolImageReply
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.UISurfaces
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.OfficialBalanceRoutes
import dev.dsh.whale.session.model.UsageCard
import dev.dsh.whale.session.model.UsageContext
import dev.dsh.whale.session.model.UsageReminderThreshold
import dev.dsh.whale.session.model.UsageStatsAnswer
import dev.dsh.whale.session.model.WireRows
import dev.dsh.whale.session.model.WorkspaceList
import dev.dsh.whale.session.model.KnownWorkspace
import dev.dsh.whale.session.model.decodeKnownWorkspaces
import dev.dsh.whale.session.model.encodeKnownWorkspaces
import dev.dsh.whale.session.model.mergeKnownWorkspaces
import dev.dsh.whale.session.store.CardsController
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.session.store.TranscriptController
import dev.dsh.whale.session.wire.BridgeClientSessionBridge
import dev.dsh.whale.session.wire.DeviceCredentialVault
import dev.dsh.whale.session.wire.DeviceIdentitySigner
import dev.dsh.whale.session.wire.RosterAnswer
import dev.dsh.whale.session.wire.SessionBridge
import dev.dsh.whale.session.wire.SessionDeviceSigner
import dev.dsh.whale.session.wire.SessionWireApi
import dev.dsh.whale.session.wire.actionError
import dev.dsh.whale.session.wire.bridgeCodeOrNull
import dev.dsh.whale.session.wire.bridgeFailureOrNull
import dev.dsh.whale.session.wire.failureDetail
import dev.dsh.whale.session.wire.isNotSentOutboxFailure
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Compose-ready session data domain facade over BridgeClient's existing WebSocket.
 *
 * - [state] is a single immutable StateFlow snapshot.
 * - [bridge] supplies link, hostCapabilities, signals and request/requestElement; no second WebSocket is opened.
 * - Baseline (session.snapshot) replaces the local window; snapshot lastSeq is the harness cursor and is NEVER
 *   compared with connection event seq (§5). Connection gaps (BridgeSignal.Gap) and reconnects pull a fresh baseline.
 */
class SessionStore(
    private val bridge: SessionBridge,
    private val scope: CoroutineScope,
    private val cache: SessionCacheStore? = null,
    private val kv: KeyValueStore = InMemoryKeyValueStore(),
    private val log: EventLog = EventLog(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    baselineRetryDelaysMillis: List<Long> = listOf(400L, 1200L),
    streamBatching: Boolean = true,
    private val outboxTransientBackoffMillis: Long = 2_000L,
    private val ownsBridgeLifecycle: Boolean = false,
    // Outer safety net: allow both bridge read budgets when an active socket is making progress.
    private val openSnapshotTimeoutMillis: Long = 32_000L,
) {
    constructor(
        client: BridgeClient,
        scope: CoroutineScope,
        cache: SessionCacheStore? = null,
        kv: KeyValueStore = InMemoryKeyValueStore(),
        log: EventLog = EventLog(),
        baselineRetryDelaysMillis: List<Long> = listOf(400L, 1200L),
        streamBatching: Boolean = true,
        outboxTransientBackoffMillis: Long = 2_000L,
        ownsBridgeLifecycle: Boolean = false,
    ) : this(
        bridge = BridgeClientSessionBridge(client),
        scope = scope,
        cache = cache,
        kv = kv,
        log = log,
        nowMillis = { System.currentTimeMillis() },
        baselineRetryDelaysMillis = baselineRetryDelaysMillis,
        streamBatching = streamBatching,
        outboxTransientBackoffMillis = outboxTransientBackoffMillis,
        ownsBridgeLifecycle = ownsBridgeLifecycle,
    )

    private val wire = SessionWireApi(bridge)
    private val initialLedger = TopicThreadLedger.decode(kv.getString(TOPIC_THREADS_KV_KEY))
    private val _state = MutableStateFlow(
        SessionState(
            topicThreads = initialLedger,
            lowBalanceThreshold = UsageReminderThreshold.load(kv.getDouble(UsageReminderThreshold.KEY)),
            knownWorkspaces = decodeKnownWorkspaces(kv.getString(KNOWN_WORKSPACES_KV_KEY)),
        ),
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()
    val uiState: StateFlow<SessionState> get() = state

    private val cards = CardsController(
        wire = wire, cache = cache, log = log, scope = scope,
        readState = { _state.value }, updateState = { f -> _state.update(f) },
        nowMillis = nowMillis, isLinkLive = { _state.value.isLive },
        reportError = { e, action -> reportFailure(e, action) },
    )

    private val transcript = TranscriptController(
        wire = wire, cache = cache, log = log, scope = scope,
        readState = { _state.value }, updateState = { f -> _state.update(f) },
        nowMillis = nowMillis, baselineRetryDelaysMillis = baselineRetryDelaysMillis,
        streamBatching = streamBatching,
        isLinkLive = { _state.value.let { it.isLiveAndPaired && bridge.link.value == it.link } },
        onReconciled = { launchOutboxPump() },
        onTurnEnded = { sid -> handleTurnEnded(sid) },
        onOutboxEntryClaimed = { entryId -> forgetClaimedOutboxEntry(entryId) },
    )

    private val lifecycleLock = Any()
    private val cardFlagLock = Any()
    private val openLock = Any()
    private val rosterLock = Any()
    private val workspaceLoadMutex = Mutex()
    private val presetLoadMutex = Mutex()
    private var workspaceEpoch = -1L
    private var presetEpoch = -1L
    private val titlesLock = Any()
    private val attachmentLock = Any()
    private val toolImageLock = Any()

    private var collectorJobs: List<Job> = emptyList()
    private var startupJob: Job? = null
    @Volatile private var started = false
    @Volatile private var stopped = false
    @Volatile private var lastLinkLive = false
    private var askedQuestionList = false
    private var askedUiList = false
    private var askedApprovalList = false
    private val queueRequestGen = AtomicLong()
    private val fileRefGen = AtomicLong()
    private val searchGen = AtomicLong()
    private val draftLock = Any()
    private val draftCache = HashMap<String, String>()
    private val draftJobs = HashMap<String, Job>()
    private var openInFlightSessionId: String? = null
    private var openJob: Deferred<Unit>? = null
    private var rosterDeferred: Deferred<Unit>? = null
    private var rosterToken: String? = null
    private var rosterBody: WireRows? = null
    private val titlesAsked = HashSet<String>()
    private val inFlightAttachments = HashSet<Pair<Long, String>>()
    @Volatile private var pendingBalanceSession: String? = null
    @Volatile private var usageDetailSession: String? = null
    private val outboxMutex = Mutex()
    private val outboxPumpLock = Any()
    private var outboxPumpJob: Job? = null
    private var outboxPumpPendingBypass = false
    @Volatile private var outboxCooldownUntilMs: Long = 0L
    private val outboxRemovedIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    init {
        startCollectors()
    }

    private fun startCollectors() {
        synchronized(lifecycleLock) {
            if (collectorJobs.any { it.isActive } || startupJob?.isActive == true) return
            stopped = false
            lastLinkLive = false
            startupJob = scope.launch {
                try {
                    cards.restorePendingCards()
                    restoreOutboxInternal()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    log.write("WARN", "initial restore failed: " + (e.message ?: ""))
                }
                if (stopped || !currentCoroutineContext().isActive) return@launch
                val linkJob = scope.launch {
                    // A slow snapshot or models request must not block the next disconnect.
                    bridge.link.collectLatest { linkState -> adoptLink(linkState) }
                }
                val capsJob = scope.launch {
                    bridge.hostCapabilities.collect { caps ->
                        _state.update { s ->
                            // The bridge publishes capabilities before Live and clears them while dialing.
                            if (s.isLive && bridge.link.value == s.link && caps == bridge.hostCapabilities.value) {
                                s.copy(hostCapabilities = caps)
                            } else s
                        }
                    }
                }
                val signalJob = scope.launch {
                    bridge.signals.collect { signal -> consumeSignal(signal) }
                }
                synchronized(lifecycleLock) {
                    if (!stopped) {
                        collectorJobs = listOf(linkJob, capsJob, signalJob)
                    } else {
                        linkJob.cancel()
                        capsJob.cancel()
                        signalJob.cancel()
                    }
                }
                if (started && !stopped) startPairedBridge()
            }
        }
    }

    // Collectors also run on the pairing screen. An address alone is not a reason to dial.
    private fun startPairedBridge() {
        if (_state.value.credentialState == CredentialState.PRESENT) bridge.start()
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (started && !stopped) return
            started = true
            stopped = false
        }
        startCollectors()
        if (collectorJobs.any { it.isActive }) startPairedBridge()
    }

    fun stop() {
        val jobs: List<Job>
        val startup: Job?
        val roster: Deferred<Unit>?
        val opening: Deferred<Unit>?
        synchronized(lifecycleLock) {
            stopped = true
            started = false
            lastLinkLive = false
            jobs = collectorJobs
            collectorJobs = emptyList()
            startup = startupJob
            startupJob = null
        }
        jobs.forEach { it.cancel() }
        startup?.cancel()
        synchronized(rosterLock) {
            roster = rosterDeferred
            rosterDeferred = null
        }
        roster?.cancel()
        synchronized(openLock) {
            opening = openJob
            openJob = null
            openInFlightSessionId = null
        }
        opening?.cancel()
        synchronized(outboxPumpLock) {
            outboxPumpJob?.cancel()
            outboxPumpJob = null
            outboxPumpPendingBypass = false
        }
        synchronized(cardFlagLock) {
            askedQuestionList = false
            askedUiList = false
        }
        transcript.cancelBackgroundJobs()
        transcript.onLinkDown()
        outboxCooldownUntilMs = 0L
        _state.update { s ->
            s.copy(
                link = LinkState.Closed,
                hostCapabilities = emptySet(),
                withdrawnCapabilities = emptySet(),
                workspaces = null,
                agentPresets = null,
                rosterLoading = false,
            )
        }
        if (ownsBridgeLifecycle) bridge.stop()
    }

    fun reconnect(reason: String = "user") {
        if (_state.value.credentialState != CredentialState.PRESENT) return
        log.write("LINK", "forced reconnect: " + reason)
        bridge.reconnectNow(reason)
    }

    // ---------- Link & signals ----------

    private suspend fun adoptLink(linkState: LinkState) {
        val nowLive = linkState is LinkState.Live
        val wasLive = synchronized(lifecycleLock) {
            val prev = lastLinkLive
            lastLinkLive = (linkState as? LinkState.Live)?.paired == true
            prev
        }
        if (!nowLive) {
            outboxCooldownUntilMs = 0L
            synchronized(cardFlagLock) {
                askedQuestionList = false
                askedUiList = false
                askedApprovalList = false
            }
            transcript.onLinkDown()
            queueRequestGen.incrementAndGet()
            _state.update { s ->
                val retain = s.paired && !s.authBroken && (linkState is LinkState.Retrying || linkState == LinkState.Connecting)
                s.copy(
                    link = linkState,
                    hostCapabilities = emptySet(),
                    queueItems = emptyList(), queueLoading = false, queueError = null,
                    withdrawnCapabilities = emptySet(),
                    workspaces = s.workspaces.takeIf { retain },
                    workspaceFailure = null,
                    agentPresets = s.agentPresets.takeIf { retain },
                    agentPresetFailure = null,
                    jobs = s.jobs.copy(loading = false, requested = emptySet(), errorMessage = null),
                )
            }
            return
        }

        val live = linkState as LinkState.Live
        val isPaired = live.paired
        val caps = bridge.hostCapabilities.value
        if (bridge.link.value != live) return
        val clearOldError = !wasLive && _state.value.errorMessage != null
        _state.update { s ->
            s.copy(
                link = linkState,
                liveEpoch = s.liveEpoch + 1,
                attachmentFailures = emptySet(),
                paired = isPaired,
                authBroken = !isPaired,
                credentialState = if (isPaired) CredentialState.PRESENT else CredentialState.ABSENT,
                hostCapabilities = caps,
                workspaces = s.workspaces.takeIf { isPaired && ProtocolV1.Capability.WORKSPACE in caps },
                agentPresets = s.agentPresets.takeIf { isPaired && ProtocolV1.Capability.AGENTS in caps },
                errorMessage = if (clearOldError) null else s.errorMessage,
            )
        }

        if (!isPaired) return

        val askQ = synchronized(cardFlagLock) {
            if (!askedQuestionList && ProtocolV1.Capability.QUESTION_LIST in caps) {
                askedQuestionList = true
                true
            } else false
        }
        if (askQ) scope.launch { cards.refreshPendingQuestions("new socket") }

        val askUi = synchronized(cardFlagLock) {
            if (!askedUiList && ProtocolV1.Capability.UI_LIST in caps) {
                askedUiList = true
                true
            } else false
        }
        if (askUi) scope.launch { cards.refreshUISurfaces("new socket") }

        val askA = synchronized(cardFlagLock) {
            if (!askedApprovalList && ProtocolV1.Capability.APPROVALS_QUERY in caps) {
                askedApprovalList = true
                true
            } else false
        }
        if (askA) scope.launch { cards.refreshPendingApprovals("new socket") }

        scope.launch { refreshSessions() }
        val jobs = _state.value.jobs
        if (jobs.wanted != null) scope.launch {
            if (_state.value.jobs.wanted == jobs.wanted) loadJobs(jobs.scope, jobs.sessionId)
        }
        if (!wasLive) {
            val selected = _state.value.selectedSessionId ?: return
            transcript.realign("reconnect")
            if (_state.value.selectedSessionId != selected) return
            scope.launch { loadComposerControls() }
            if (_state.value.queueSupported) scope.launch { refreshQueue(selected, quiet = true) }
        }
    }

    private suspend fun consumeSignal(signal: BridgeSignal) {
        when (signal) {
            is BridgeSignal.Event -> applyEvent(signal.seq, signal.topic, signal.payload)
            is BridgeSignal.Gap -> {
                log.write("SYNC", "event gap: expected seq=" + signal.expected + ", got " + signal.received + "; pulling baseline")
                transcript.realign("gap")
            }
            is BridgeSignal.Notice -> log.write("NOTE", signal.text)
        }
    }

    private fun applyEvent(seq: Long, topic: String, payload: JsonElement) {
        val obj = payload as? JsonObject ?: return
        when (topic) {
            ProtocolV1.Topic.SESSION_DELTA -> transcript.foldSessionDelta(seq, obj)
            ProtocolV1.Topic.APPROVAL_REQUEST -> cards.applyApprovalRequest(obj)
            ProtocolV1.Topic.QUESTION_REQUEST -> cards.applyQuestionRequest(obj)
            ProtocolV1.Topic.UI_REQUEST -> cards.applyUIRequest(obj)
            ProtocolV1.Topic.JOBS_CHANGED -> applyJobsEvent(obj)
            else -> log.write("EVENT", "unhandled topic " + topic + " seq=" + seq)
        }
    }

    fun clearError() { _state.update { it.copy(errorMessage = null) } }
    fun clearComposerError() { _state.update { it.copy(composerError = null) } }
    fun reportComposerFailure(text: String) {
        _state.update { it.copy(composerError = text) }
        log.write("ERROR", text)
    }

    private fun reportFailure(error: Throwable, action: String) {
        if (error is CancellationException) return
        val failure = error.bridgeFailureOrNull()
        val detail = failureDetail(error)
        _state.update { s ->
            if (failure != null && failure.requiresRepairing) {
                s.copy(
                    errorMessage = action + ": " + detail,
                    authBroken = true,
                    paired = false,
                    credentialState = CredentialState.ABSENT,
                )
            } else {
                s.copy(errorMessage = action + ": " + detail)
            }
        }
        log.write("ERROR", action + ": " + detail)
    }

    // ---------- Roster & titles (§9, §15, §16, §26) ----------

    suspend fun hydrateRosterFromCache(): Boolean {
        val store = cache ?: return false
        val cached = try { store.loadRosterCache() } catch (ce: CancellationException) { throw ce } catch (e: Exception) { null } ?: return false
        val rows = RemoteSession.list(cached.payload)
        if (rows.isEmpty()) return false
        synchronized(rosterLock) { if (rosterToken.isNullOrEmpty()) rosterToken = cached.token.ifEmpty { null } }
        if (_state.value.sessions.isEmpty()) {
            val rawRows = cached.payload.array("sessions")?.mapNotNull { it as? JsonObject } ?: emptyList()
            rosterBody = WireRows(rawRows)
            _state.update { it.copy(sessions = rows, rosterIsCached = true) }
            rememberWorkspacePaths(rows.map { it.workspacePath })
            log.write("CACHE", "roster painted from disk: " + rows.size + " row(s)")
            return true
        }
        return false
    }

    suspend fun hydrateRoster(): Boolean = hydrateRosterFromCache()

    fun forgetCachedRoster() {
        if (_state.value.rosterIsCached) _state.update { it.copy(sessions = emptyList(), rosterIsCached = false) }
    }

    suspend fun refreshSessions() {
        val mine: Deferred<Unit>
        val joinExisting: Boolean
        synchronized(rosterLock) {
            val running = rosterDeferred
            if (running != null && running.isActive) {
                mine = running
                joinExisting = true
            } else {
                mine = scope.async { readRosterInternal() }
                rosterDeferred = mine
                joinExisting = false
            }
        }
        try {
            mine.await()
        } finally {
            if (!joinExisting) synchronized(rosterLock) { if (rosterDeferred === mine) rosterDeferred = null }
        }
    }

    private suspend fun readRosterInternal() {
        val initial = _state.value
        if (!initial.isLiveAndPaired) return
        _state.update { it.copy(rosterLoading = true, rosterAsked = true) }
        try {
            var since = synchronized(rosterLock) { rosterToken }?.takeIf { it.isNotEmpty() }
            var reAsked = false
            while (true) {
                val answer = try {
                    wire.sessionList(since)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    // Terminating the socket also fails session.list. The link owns that single notice.
                    if (e is BridgeRequestFailure.Transport || e is BridgeRequestFailure.Disconnected ||
                        e == BridgeRequestFailure.NotConnected || _state.value.liveEpoch != initial.liveEpoch) return
                    reportFailure(e, "session.list")
                    return
                }
                if (_state.value.liveEpoch != initial.liveEpoch || !_state.value.isLiveAndPaired) return
                val parsed = RosterAnswer.parse(answer.payload)
                when (val body = parsed.body) {
                    is RosterAnswer.Body.Reset -> {
                        val merged = RowMerge.merge(_state.value.sessions, body.rows)
                        val rawRows = answer.payload.array("sessions")?.mapNotNull { it as? JsonObject } ?: emptyList()
                        rosterBody = WireRows(rawRows)
                        synchronized(rosterLock) { rosterToken = parsed.frame.token.ifEmpty { null } }
                        _state.update { s -> s.copy(sessions = merged.rows, rosterIsCached = false, errorMessage = null) }
                        rememberWorkspacePaths(body.rows.map { it.workspacePath })
                        persistRosterCache(parsed.frame.token, JsonArray(rawRows), answer.bytes)
                        log.write("ACTION", "session.list mode=reset rows=" + body.rows.size)
                        return
                    }
                    is RosterAnswer.Body.Delta -> {
                        val merged = RowMerge.applyDelta(_state.value.sessions, body.changed, body.removed)
                        if (merged.unknown.isNotEmpty()) {
                            if (!reAsked) {
                                log.write("WARN", "session.list delta named unknown ids; re-asking without base")
                                reAsked = true
                                since = null
                                synchronized(rosterLock) { rosterToken = null }
                                continue
                            }
                            _state.update { it.copy(errorMessage = SessionStrings.ROSTER_DELTA_UNAPPLIABLE) }
                            log.write("ERROR", "second session.list delta had unknown ids; nothing adopted")
                            return
                        }
                        val rawChanged = answer.payload.array("changed")?.mapNotNull { it as? JsonObject } ?: emptyList()
                        rosterBody?.fold(rawChanged, body.removed)
                        synchronized(rosterLock) { rosterToken = parsed.frame.token.ifEmpty { null } }
                        _state.update { s -> s.copy(sessions = merged.rows, rosterIsCached = false, errorMessage = null) }
                        rememberWorkspacePaths(merged.rows.map { it.workspacePath })
                        val orderedRaw = rosterBody?.array(merged.rows.map { it.id })
                        if (orderedRaw != null) persistRosterCache(parsed.frame.token, JsonArray(orderedRaw), answer.bytes)
                        log.write("ACTION", "session.list mode=delta changed=" + body.changed.size + " removed=" + body.removed.size)
                        return
                    }
                }
            }
        } finally {
            _state.update { it.copy(rosterLoading = false) }
        }
    }

    private suspend fun persistRosterCache(token: String, rowsJson: JsonArray, bytes: Int) {
        val store = cache ?: return
        try {
            store.saveRosterCache(
                CachedRoster(
                    payload = buildJsonObject { put("sessions", rowsJson) },
                    token = token,
                    savedAt = nowMillis().toDouble(),
                    bytes = bytes,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            log.write("WARN", "roster cache write failed: " + (e.message ?: ""))
        }
    }

    suspend fun pageTitles(displayed: List<String>, appearedAt: Int) {
        if (!_state.value.isLive) return
        val requested = synchronized(titlesLock) { titlesAsked.toSet() }
        val frontier = SessionTitles.frontier(displayed, requested)
        if (appearedAt < frontier - TITLE_PREFETCH_DISTANCE) return
        val batch = SessionTitles.nextBatch(displayed, requested, frontier)
        if (batch.isEmpty()) return
        synchronized(titlesLock) { titlesAsked.addAll(batch) }
        for (chunk in batch.chunked(SessionTitles.MAXIMUM_BATCH)) fetchTitlesChunk(chunk)
    }

    fun loadRosterScope(): RosterScope = RosterScope.decode(kv.getString(ROSTER_SCOPE_KV_KEY))

    fun saveRosterScope(scope: RosterScope) {
        kv.putString(ROSTER_SCOPE_KV_KEY, scope.encoded())
    }

    suspend fun loadTitles(ids: List<String>) {
        val clean = ids.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty() || !_state.value.isLive) return
        for (chunk in clean.chunked(SessionTitles.MAXIMUM_BATCH)) fetchTitlesChunk(chunk)
    }

    suspend fun askTitle(sessionId: String): Boolean {
        if (sessionId.isEmpty() || !_state.value.isLive) return false
        val answered = fetchTitlesChunk(listOf(sessionId))
        return (answered[sessionId]?.isNotEmpty()) == true
    }

    private suspend fun fetchTitlesChunk(chunk: List<String>): Map<String, String> {
        val epoch = _state.value.liveEpoch
        return try {
            val payload = wire.sessionTitles(chunk)
            if (_state.value.liveEpoch != epoch || !_state.value.isLive) return emptyMap()
            val answered = SessionTitles.parse(payload)
            val requested = chunk.toSet()
            val usable = answered.filter { (id, title) -> id in requested && title.isNotBlank() }
            if (usable.isNotEmpty()) _state.update { s -> s.copy(titles = s.titles + usable) }
            answered
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            log.write("WARN", "session.titles failed for " + chunk.size + " id(s): " + failureDetail(e))
            emptyMap()
        }
    }

    // ---------- Open & close sessions (§2, §5, §8, §18) ----------

    suspend fun open(sessionId: String) = openSession(sessionId)

    /** The router may have finished opening before the detail pane enters composition. */
    suspend fun ensureSessionOpen(sessionId: String) {
        if (_state.value.selectedSessionId != sessionId) return openSession(sessionId)
        val pending = synchronized(openLock) { openJob?.takeIf { openInFlightSessionId == sessionId } }
        pending?.await()
    }

    suspend fun openSession(sessionId: String) {
        if (sessionId.isBlank()) return
        var shouldStart = false
        val job = synchronized(openLock) {
            val active = openJob
            if (active?.isActive == true && openInFlightSessionId == sessionId) {
                active
            } else {
                active?.cancel()
                val next = scope.async(start = CoroutineStart.LAZY) { openSessionNow(sessionId) }
                openJob = next
                openInFlightSessionId = sessionId
                next.invokeOnCompletion {
                    synchronized(openLock) {
                        if (openJob === next) {
                            openJob = null
                            openInFlightSessionId = null
                        }
                    }
                }
                shouldStart = true
                next
            }
        }
        if (shouldStart) job.start()
        job.await()
    }

    private suspend fun openSessionNow(sessionId: String) {
        usageDetailSession = null
        pendingBalanceSession = null
        queueRequestGen.incrementAndGet()
        transcript.resetForNewSession(sessionId)
        _state.update { s ->
            s.copy(
                composerError = null,
                pendingAttachments = emptyList(),
                pendingFiles = emptyList(),
                fileReferences = emptyList(),
                fileReferencesQuery = null,
                fileReferencesError = null,
                queueItems = emptyList(),
                queueLoading = false,
                queueError = null,
                focusedApprovalId = null,
                focusedQuestionKey = null,
                usageContext = null,
                usageBalance = null,
                usageStats = null,
                remoteAttachments = emptyMap(),
                attachmentFailures = emptySet(),
                toolImages = ToolImageBook.reset(s.toolImages),
            )
        }
        val paintedFromCache = transcript.paintCachedTranscript(sessionId)
        transcript.repaintOutboxRows(_state.value.outbox)
        // Cached rows are already readable: reconcile quietly in the background instead of
        // replacing them with the full-screen history loading state. Bound snapshot wait so a slow
        // cold/archived/subagent host endpoint never stalls openSession forever.
        val epoch = _state.value.liveEpoch
        val landed = withTimeoutOrNull(openSnapshotTimeoutMillis) {
            transcript.loadSnapshot(sessionId, "open", quiet = paintedFromCache)
            true
        } ?: false
        if (!landed && _state.value.liveEpoch == epoch && _state.value.isLiveAndPaired) {
            transcript.noteBaselineTimeout(sessionId)
        }
        if (!_state.value.isLiveAndPaired || _state.value.selectedSessionId != sessionId) return
        launchOutboxPump()
        // Non-critical controls/titles/queue load concurrently and never block the detail surface.
        scope.launch { if (_state.value.selectedSessionId == sessionId) loadComposerControls() }
        scope.launch { if (_state.value.selectedSessionId == sessionId) askTitle(sessionId) }
        if (_state.value.queueSupported) scope.launch { refreshQueue(sessionId, quiet = true) }
        scope.launch { cards.refreshPendingApprovals("open") }
    }

    private fun cancelOpenSession(sessionId: String) {
        val job = synchronized(openLock) {
            if (openInFlightSessionId != sessionId) {
                null
            } else {
                val current = openJob
                openJob = null
                openInFlightSessionId = null
                current
            }
        }
        job?.cancel()
    }

    fun closeSession(sessionId: String) {
        val wasSelected = _state.value.selectedSessionId == sessionId
        if (wasSelected) cancelOpenSession(sessionId)
        transcript.closeSession(sessionId)
        if (wasSelected) {
            usageDetailSession = null
            pendingBalanceSession = null
            _state.update { s ->
                s.copy(
                    usageContext = null,
                    usageBalance = null,
                    usageStats = null,
                    pendingAttachments = emptyList(),
                    pendingFiles = emptyList(),
                    fileReferences = emptyList(),
                    queueItems = emptyList(),
                    queueError = null,
                    composerError = null,
                    remoteAttachments = emptyMap(),
                    attachmentFailures = emptySet(),
                    toolImages = ToolImageBook.reset(s.toolImages),
                    jobs = JobsReducer.forget(s.jobs),
                )
            }
        }
    }

    fun closeSelectedSession() {
        _state.value.selectedSessionId?.let { closeSession(it) }
    }

    suspend fun refreshTranscript() = transcript.refreshTranscript()
    suspend fun loadOlderHistory() = transcript.loadOlderHistory()
    suspend fun loadEntireHistory(maxPages: Int = 400) = transcript.loadEntireHistory(maxPages)
    fun flushStream() = transcript.flushStream("manual")
    fun pruneExpiredApprovals() = cards.pruneExpiredApprovals()
    suspend fun flushCacheWrites() {
        transcript.flushCacheWrites()
        cards.flushCardWrites()
    }

    // ---------- Subagent threads ----------

    fun toggleThread(childId: String) = transcript.toggleThread(childId)
    fun expandThread(childId: String) = transcript.expandThread(childId)
    fun collapseThread(childId: String) = transcript.collapseThread(childId)
    fun threadForCall(callId: String): SubagentThread? = transcript.threadForCall(callId)
    fun unanchoredThreads(): List<SubagentThread> = _state.value.unanchoredThreads
    fun threadNotice(forChildId: String): String? = _state.value.threadNotices[forChildId]

    // ---------- Send, interrupt & offline outbox (§2, §10, §23) ----------

    suspend fun send(text: String, requestId: String = UUID.randomUUID().toString()): Boolean {
        val trimmed = text.trim()
        val attachments = _state.value.pendingAttachments
        val stagedFiles = _state.value.pendingFiles
        if (trimmed.isEmpty() && attachments.isEmpty() && stagedFiles.isEmpty()) return false
        val sessionId = _state.value.selectedSessionId ?: return false
        if (stagedFiles.size > FileStageLimits.MAX_RECEIPTS) {
            _state.update { it.copy(composerError = "At most ${FileStageLimits.MAX_RECEIPTS} staged files fit in one message") }
            return false
        }
        val behindTurn = _state.value.turnRunning
        if (!_state.value.isLiveAndPaired) {
            return enqueueOutbox(trimmed, attachments, sessionId, requestId, stagedFiles)
        }
        if (_state.value.commandsAvailable && SlashCommandLine.isCandidate(trimmed)) {
            when (val run = runCommandLine(SlashCommandLine.wireLine(trimmed), sessionId)) {
                CommandRun.Ran -> {
                    _state.update { it.copy(composerError = null) }
                    updateDraft("", sessionId)
                    return true
                }
                CommandRun.NotACommand -> Unit
                is CommandRun.Refused -> {
                    _state.update { it.copy(composerError = run.report) }
                    log.write("ERROR", "session.prompt not sent: " + run.report)
                    return false
                }
            }
        }
        try {
            AttachmentLimits.validate(attachments, trimmed)
        } catch (e: AttachmentRejection) {
            _state.update { it.copy(composerError = e.message ?: SessionStrings.ATTACHMENT_FRAME_TOO_LARGE) }
            log.write("ERROR", "session.prompt not sent: " + (e.message ?: ""))
            return false
        }
        val row = transcript.beginOnlinePrompt(
            trimmed,
            attachments.map { MessageAttachment("", it.mediaType, it.name) },
            behindTurn,
            requestId = requestId,
            files = stagedFiles.map { MessageAttachment("", "application/octet-stream", it.name, it.bytes) },
        )
        return try {
            val reply = wire.prompt(sessionId, trimmed, requestId, attachments, stagedFiles.map { it.receiptId })
            log.write("ACTION", "session.prompt accepted=" + (reply.bool("accepted") ?: false) + " requestId=" + requestId + " attachments=" + attachments.size + " files=" + stagedFiles.size)
            _state.update { s ->
                s.copy(
                    pendingAttachments = emptyList(),
                    pendingFiles = emptyList(),
                    composerError = null,
                    errorMessage = null,
                )
            }
            updateDraft("", sessionId)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            transcript.rollbackOnlinePrompt(row, trimmed, behindTurn)
            if (attachments.isNotEmpty() && e.bridgeCodeOrNull() == ProtocolV1.Code.FRAME_TOO_LARGE) {
                _state.update { it.copy(composerError = SessionStrings.ATTACHMENT_FRAME_TOO_LARGE) }
                return false
            }
            _state.update { it.copy(composerError = actionError("session.prompt", e)) }
            reportFailure(e, "session.prompt")
            false
        }
    }

    private suspend fun runCommandLine(line: String, sessionId: String): CommandRun {
        return try {
            val reply = wire.command(sessionId, line)
            if (reply.bool("matched") == true) CommandRun.Ran else CommandRun.NotACommand
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.COMMANDS_UNAVAILABLE || code == ProtocolV1.Code.UNKNOWN_METHOD) {
                withdrawCommands()
                CommandRun.NotACommand
            } else {
                CommandRun.Refused(actionError("session.command", e))
            }
        }
    }

    private fun withdrawCommands() {
        _state.update { s ->
            s.copy(
                withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.COMMANDS,
                commands = null,
                commandFailure = null,
            )
        }
        log.write("WARN", "host serves no commands.v1 endpoint; slash entry withdrawn for this socket")
    }

    suspend fun loadCommands() {
        val sessionId = _state.value.selectedSessionId ?: return
        if (!_state.value.commandsAvailable || !_state.value.isLive) return
        try {
            val payload = wire.commands(sessionId)
            if (sessionId != _state.value.selectedSessionId) return
            val catalog = SlashCommandCatalog.parse(payload, sessionId)
            if (catalog == null) {
                _state.update { it.copy(commands = null, commandFailure = SessionStrings.COMMAND_CATALOG_UNREADABLE) }
            } else {
                _state.update { it.copy(commands = catalog, commandFailure = null) }
                log.write("ACTION", "session.commands -> " + catalog.items.size + " row(s)")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (sessionId != _state.value.selectedSessionId) return
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.COMMANDS_UNAVAILABLE || code == ProtocolV1.Code.UNKNOWN_METHOD) {
                withdrawCommands()
                return
            }
            _state.update { it.copy(commands = null, commandFailure = code?.let { c -> SessionStrings.commandCatalogRefused(c) } ?: SessionStrings.commandCatalogReadFailed(failureDetail(e))) }
        }
    }

    fun completeCommand(item: SlashCommandItem) {
        _state.update { it.copy(pendingDraft = item.line) }
    }

    fun consumePendingDraft(): String? = _state.getAndUpdate { it.copy(pendingDraft = null) }.pendingDraft
    fun consumeShareDraftId(): String? = _state.getAndUpdate { it.copy(pendingShareDraftId = null) }.pendingShareDraftId

    private suspend fun enqueueOutbox(
        text: String,
        attachments: List<DraftAttachment>,
        sessionId: String,
        requestId: String = UUID.randomUUID().toString(),
        stagedFiles: List<StagedFileAttachment> = emptyList(),
    ): Boolean {
        if (SlashCommandLine.isCandidate(text)) {
            _state.update { it.copy(composerError = SessionStrings.SLASH_NEEDS_CONNECTION) }
            log.write("ERROR", "offline queue refused a slash line")
            return false
        }
        try {
            AttachmentLimits.validate(attachments, text)
        } catch (e: AttachmentRejection) {
            _state.update { it.copy(composerError = e.message ?: SessionStrings.ATTACHMENT_FRAME_TOO_LARGE) }
            return false
        }
        val entry = OutboxEntry(
            sessionId = sessionId,
            text = text,
            attachments = attachments.map { OutboxAttachment(it.mediaType, it.data, it.name) },
            requestId = requestId.ifEmpty { UUID.randomUUID().toString() },
            queuedAt = nowMillis().toDouble(),
            failure = null,
            fileReceipts = stagedFiles.map { it.receiptId },
            fileNames = stagedFiles.map { it.name },
        )
        cache?.let { store ->
            try { store.savePendingOutbox(entry) } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
                log.write("WARN", "outbox persist failed: " + (e.message ?: ""))
            }
        }
        _state.update { s -> s.copy(outbox = s.outbox + entry, pendingAttachments = emptyList(), pendingFiles = emptyList(), composerError = null) }
        updateDraft("", sessionId)
        transcript.appendQueuedOutboxRow(entry)
        log.write("ACTION", "queued offline: " + entry.id.take(8) + " waiting")
        return true
    }

    private suspend fun restoreOutboxInternal() {
        val store = cache ?: return
        val stored = try { store.loadPendingOutbox() } catch (ce: CancellationException) { throw ce } catch (e: Exception) { null } ?: return
        var merged: List<OutboxEntry> = emptyList()
        outboxMutex.withLock {
            if (!currentCoroutineContext().isActive) return@restoreOutboxInternal
            val current = _state.value.outbox
            val currentById = current.associateBy { it.id }
            val seen = HashSet<String>()
            val list = ArrayList<OutboxEntry>()
            for (entry in stored) {
                if (entry.id in outboxRemovedIds) continue
                if (seen.add(entry.id)) list.add(currentById[entry.id] ?: entry)
            }
            for (entry in current) {
                if (entry.id in outboxRemovedIds) continue
                if (seen.add(entry.id)) list.add(entry)
            }
            merged = list
            _state.update { s -> s.copy(outbox = list) }
        }
        transcript.repaintOutboxRows(merged)
        log.write("CACHE", "offline queue restored: " + merged.size + " waiting (disk=" + stored.size + ")")
    }

    suspend fun restoreOutbox() = restoreOutboxInternal()

    internal fun launchOutboxPump(bypassCooldown: Boolean = false) {
        synchronized(outboxPumpLock) {
            if (bypassCooldown) outboxPumpPendingBypass = true
            val running = outboxPumpJob
            if (running != null && running.isActive) return
            outboxPumpJob = scope.launch {
                try {
                    val bypass = synchronized(outboxPumpLock) {
                        val b = outboxPumpPendingBypass
                        outboxPumpPendingBypass = false
                        b
                    }
                    pumpOutbox(bypass)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    log.write("WARN", "outbox pump failed: " + (e.message ?: ""))
                } finally {
                    synchronized(outboxPumpLock) { outboxPumpJob = null }
                }
            }
        }
    }

    fun retryOutbox() = launchOutboxPump(bypassCooldown = true)

    suspend fun retryOutboxEntry(id: String) {
        val entry = _state.value.outbox.firstOrNull { it.id == id } ?: return
        val updated = entry.copy(failure = null)
        _state.update { s -> s.copy(outbox = s.outbox.map { if (it.id == id) updated else it }) }
        cache?.let { store ->
            try { store.savePendingOutbox(updated) } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
                log.write("WARN", "outbox update failed: " + (e.message ?: ""))
            }
        }
        transcript.repaintOutboxRows(_state.value.outbox)
        pumpOutbox(bypassCooldown = true)
    }

    suspend fun flushOutbox() = pumpOutbox(bypassCooldown = true)

    private suspend fun pumpOutbox(bypassCooldown: Boolean = false) {
        outboxMutex.withLock {
            if (!bypassCooldown && nowMillis() < outboxCooldownUntilMs) {
                log.write("OUTBOX", "pump skipped during transient failure cooldown on this connection")
                return@withLock
            }
            while (_state.value.isLiveAndPaired) {
                if (!bypassCooldown && nowMillis() < outboxCooldownUntilMs) return@withLock
                val head = _state.value.outbox.firstOrNull() ?: return@withLock
                if (head.failure != null) return@withLock
                val selected = _state.value.selectedSessionId
                if (head.sessionId != selected) {
                    log.write("OUTBOX", "queue head waits for session " + head.sessionId.takeLast(8))
                    return@withLock
                }
                if (!deliverQueued(head)) return@withLock
            }
        }
    }

    private suspend fun deliverQueued(entry: OutboxEntry): Boolean {
        val behindTurn = transcript.beginOutboxDelivery(entry)
        var promptDispatched = false
        return try {
            currentCoroutineContext().ensureActive()
            promptDispatched = true
            wire.promptPayload(entry.payload)
            outboxCooldownUntilMs = 0L
            val sameSession = entry.sessionId == _state.value.selectedSessionId
            transcript.completeOutboxDelivery(entry, behindTurn, sameSession)
            if (sameSession) _state.update { it.copy(composerError = null, errorMessage = null) }
            dropOutboxEntry(entry.id)
            true
        } catch (ce: CancellationException) {
            if (promptDispatched) {
                withContext(NonCancellable) {
                    markOutboxFailed(
                        entry = entry,
                        behindTurn = behindTurn,
                        unknown = true,
                        reportError = BridgeRequestFailure.Disconnected("session.prompt"),
                    )
                }
            } else {
                val sameSession = entry.sessionId == _state.value.selectedSessionId
                transcript.handleOutboxFailureRow(entry, behindTurn, sameSession, true, null)
            }
            throw ce
        } catch (e: Throwable) {
            val sameSession = entry.sessionId == _state.value.selectedSessionId
            val notSent = !promptDispatched || isNotSentOutboxFailure(e)
            val reason = actionError("session.prompt", e)
            if (notSent) {
                transcript.handleOutboxFailureRow(entry, behindTurn, sameSession, true, reason)
                outboxCooldownUntilMs = nowMillis() + outboxTransientBackoffMillis
                log.write("OUTBOX", "prompt not sent for " + entry.id.take(8) + "; keeping queued as not_sent for backoff " + outboxTransientBackoffMillis + "ms")
                return false
            }
            markOutboxFailed(entry, behindTurn, unknown = e !is BridgeRequestFailure.Refused, reportError = e)
            return false
        }
    }

    private suspend fun markOutboxFailed(entry: OutboxEntry, behindTurn: Boolean, unknown: Boolean, reportError: Throwable) {
        val sameSession = entry.sessionId == _state.value.selectedSessionId
        val reason = actionError("session.prompt", reportError)
        transcript.handleOutboxFailureRow(entry, behindTurn, sameSession, false, reason)
        val failed = entry.copy(failure = reason)
        _state.update { s -> s.copy(outbox = s.outbox.map { if (it.id == entry.id) failed else it }) }
        cache?.let { store ->
            try { store.savePendingOutbox(failed) } catch (ce: CancellationException) { throw ce } catch (ex: Exception) {
                log.write("WARN", "outbox failure persist failed: " + (ex.message ?: ""))
            }
        }
        if (sameSession) {
            val message = if (unknown) SessionStrings.QUEUED_MESSAGE_UNKNOWN else SessionStrings.QUEUED_MESSAGE_NOT_SENT
            _state.update { it.copy(composerError = message) }
        }
        log.write("OUTBOX", "prompt settled as " + (if (unknown) "unknown" else "failed") + " for " + entry.id.take(8) + "; will not auto-resend")
        reportFailure(reportError, "session.prompt")
    }

    private suspend fun dropOutboxEntry(id: String) {
        outboxRemovedIds.add(id)
        _state.update { s -> s.copy(outbox = s.outbox.filterNot { it.id == id }) }
        cache?.let { store ->
            try { store.removePendingOutbox(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
    }

    suspend fun discardOutboxEntry(id: String) {
        val entry = _state.value.outbox.firstOrNull { it.id == id } ?: return
        outboxRemovedIds.add(id)
        _state.update { s -> s.copy(outbox = s.outbox.filterNot { it.id == id }) }
        transcript.discardOutboxRow(entry)
        cache?.let { store ->
            try { store.removePendingOutbox(id) } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
                log.write("WARN", "outbox discard persist failed: " + (e.message ?: ""))
            }
        }
        pumpOutbox(bypassCooldown = true)
    }

    suspend fun interrupt(): Boolean {
        val sid = _state.value.selectedSessionId ?: return false
        return interruptSession(sid)
    }

    suspend fun interruptSession(sessionId: String): Boolean {
        return try {
            wire.interrupt(sessionId)
            if (sessionId == _state.value.selectedSessionId) {
                transcript.flushStream("interrupt")
                transcript.markStreamingSettled()
                val nextTurnQueued = transcript.settleQueuedBehindTurnNow()
                _state.update { it.afterTurnEnd(sessionId, nextTurnQueued).copy(errorMessage = null) }
            }
            log.write("ACTION", "session.interrupt ok")
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            reportFailure(e, "session.interrupt")
            false
        }
    }

    private fun handleTurnEnded(sessionId: String) {
        scope.launch {
            if (_state.value.selectedSessionId == sessionId &&
                _state.value.titles[sessionId] == null &&
                transcript.canReaskTitleAtTurnEnd(sessionId)
            ) {
                askTitle(sessionId)
            }
            pumpOutbox()
        }
    }

    /** Only for idempotent catalog reads. A replacement connection owns its own refresh. */
    private suspend fun readCatalog(request: suspend () -> JsonObject): JsonObject? {
        val epoch = _state.value.liveEpoch
        fun current(): Boolean {
            val s = _state.value
            return s.liveEpoch == epoch && s.isLiveAndPaired && bridge.link.value == s.link
        }
        repeat(2) { attempt ->
            if (!current()) return null
            try {
                return request().takeIf { current() }
            } catch (e: BridgeRequestFailure) {
                if (!current()) return null
                if (attempt != 0 || e is BridgeRequestFailure.Refused || e is BridgeRequestFailure.NotSent) throw e
                delay(500)
            }
        }
        return null
    }

    // ---------- Permissions, models & effort (§10.3, §10.4, §10.5) ----------

    suspend fun loadComposerControls() {
        if (!_state.value.isLive) return
        val sid = _state.value.selectedSessionId ?: return
        loadPermissionsFor(sid)
        loadModelsFor(sid, judgingSupport = true)
    }

    suspend fun loadPermissions() {
        val sid = _state.value.selectedSessionId ?: return
        loadPermissionsFor(sid)
    }

    private suspend fun loadPermissionsFor(sessionId: String) {
        try {
            val payload = readCatalog { wire.permissions(sessionId) } ?: return
            if (sessionId != _state.value.selectedSessionId) return
            val parsed = SessionPermissions.parse(payload)
            if (parsed == null) {
                _state.update { it.copy(permissionSupport = ComposerSupport.Unsupported("malformed")) }
                log.write("WARN", "session.permissions answered without current block")
            } else {
                _state.update { it.copy(permissions = parsed, permissionSupport = ComposerSupport.Supported) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (sessionId != _state.value.selectedSessionId) return
            _state.update { s -> s.copy(permissionSupport = readFailureSupport(e, s.permissions != null)) }
            log.write("WARN", "session.permissions failed: " + failureDetail(e))
        }
    }

    private fun readFailureSupport(error: Throwable, hasCache: Boolean): ComposerSupport {
        error.bridgeCodeOrNull()?.let { return ComposerSupport.Unsupported(it) }
        return if (hasCache) ComposerSupport.Supported else ComposerSupport.Retryable
    }

    suspend fun loadModels() {
        val sid = _state.value.selectedSessionId ?: return
        loadModelsFor(sid, judgingSupport = true)
    }

    private suspend fun loadModelsFor(sessionId: String, judgingSupport: Boolean): Boolean {
        return try {
            val payload = readCatalog { wire.models(sessionId) } ?: return false
            if (sessionId != _state.value.selectedSessionId) return false
            val parsed = ModelCatalog.parse(payload)
            if (parsed == null) {
                if (judgingSupport) _state.update { it.copy(modelSupport = ComposerSupport.Unsupported("malformed")) }
                false
            } else {
                adoptModelCatalog(parsed, sessionId)
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (sessionId != _state.value.selectedSessionId) return false
            if (judgingSupport) {
                _state.update { s -> s.copy(modelSupport = readFailureSupport(e, s.models != null)) }
            } else {
                log.write("WARN", "session.models re-read after write failed: " + failureDetail(e))
            }
            false
        }
    }

    private suspend fun adoptModelCatalog(catalog: ModelCatalog, sessionId: String) {
        _state.update { it.copy(models = catalog, modelSupport = ComposerSupport.Supported) }
        val owed = synchronized(attachmentLock) {
            if (pendingBalanceSession == sessionId) { pendingBalanceSession = null; true } else false
        }
        val provider = catalog.current.provider
        if (!OfficialBalanceRoutes.supports(provider)) {
            _state.update { it.copy(usageBalance = null) }
            if (provider.isNotEmpty()) {
                log.write("ACTION", "usage.balance: non-DeepSeek provider $provider; not requested")
            } else if (owed) {
                log.write("ACTION", "usage.balance: the catalog names no route; the owed read is dropped")
            }
            return
        }
        if (owed && usageDetailSession == sessionId) {
            loadBalance(sessionId, provider)
        }
    }

    suspend fun setPermission(id: String): Boolean {
        val sessionId = _state.value.selectedSessionId ?: return false
        val existing = _state.value.permissions ?: return false
        if (!_state.value.isLive) {
            _state.update { it.copy(composerError = SessionStrings.PERMISSION_NEEDS_CONNECTION) }
            return false
        }
        val choice = existing.options.firstOrNull { it.id == id }
        _state.update { it.copy(permissions = SessionPermissions(PermissionCurrent(id, choice?.name ?: id), existing.options, false)) }
        return try {
            val reply = wire.setPermission(sessionId, id)
            val adopted = SessionPermissions.parseCurrent(reply)
            if (adopted == null) {
                _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(permissions = existing, composerError = SessionStrings.PERMISSION_UNCONFIRMED) else s }
                false
            } else {
                _state.update { s ->
                    if (s.selectedSessionId == sessionId) {
                        s.copy(permissions = SessionPermissions(adopted, existing.options, adopted.isCustom), composerError = null)
                    } else s
                }
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(permissions = existing, composerError = actionError("session.setPermission", e)) else s }
            false
        }
    }

    suspend fun setModel(provider: String, model: String, effort: String? = null): Boolean {
        val sessionId = _state.value.selectedSessionId ?: return false
        val existing = _state.value.models ?: return false
        if (!_state.value.isLive) {
            _state.update { it.copy(composerError = SessionStrings.MODEL_NEEDS_CONNECTION) }
            return false
        }
        val named = effort?.takeIf { it.isNotEmpty() } ?: existing.rememberedEffort(provider, model)
        _state.update { it.copy(models = existing.copy(current = ModelSelection(provider, model, named))) }
        return try {
            val reply = wire.setModel(sessionId, provider, model, named)
            val adopted = ModelSelection.parse(reply)
            if (adopted == null) {
                _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(models = existing, composerError = SessionStrings.MODEL_UNCONFIRMED) else s }
                false
            } else {
                _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(models = existing.copy(current = adopted), composerError = null) else s }
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(models = existing, composerError = actionError("session.setModel", e)) else s }
            false
        }
    }

    suspend fun setEffort(provider: String, model: String, effort: String): Boolean {
        val sessionId = _state.value.selectedSessionId ?: return false
        val existing = _state.value.models ?: return false
        if (_state.value.effortSaveSupport.isRefused) return false
        if (!_state.value.isLive) {
            _state.update { it.copy(composerError = SessionStrings.EFFORT_NEEDS_CONNECTION) }
            return false
        }
        _state.update { it.copy(models = existing.replacingPreferredEffort(provider, model, effort)) }
        return try {
            val reply = wire.setEffort(sessionId, provider, model, effort)
            val applied = ModelCatalog.applyingEffortAnswer(reply, existing)
            if (applied == null) {
                _state.update { it.copy(composerError = SessionStrings.EFFORT_UNCONFIRMED) }
                settleFailedEffortWrite(sessionId, existing)
                false
            } else {
                _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(models = applied, composerError = null) else s }
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.bridgeCodeOrNull() == ProtocolV1.Code.UNKNOWN_METHOD) {
                _state.update { s ->
                    s.copy(
                        models = if (s.selectedSessionId == sessionId) existing else s.models,
                        effortSaveSupport = ComposerSupport.Unsupported(ProtocolV1.Code.UNKNOWN_METHOD),
                        composerError = if (s.selectedSessionId == sessionId) SessionStrings.EFFORT_UNSUPPORTED_HOST else s.composerError,
                    )
                }
                log.write("WARN", "session.setEffort unknown-method; host keeps no effort preference table")
                return false
            }
            _state.update { s -> if (s.selectedSessionId == sessionId) s.copy(composerError = actionError("session.setEffort", e)) else s }
            settleFailedEffortWrite(sessionId, existing)
            false
        }
    }

    private suspend fun settleFailedEffortWrite(sessionId: String, existing: ModelCatalog) {
        if (loadModelsFor(sessionId, judgingSupport = false)) return
        if (sessionId != _state.value.selectedSessionId) return
        _state.update { s ->
            s.copy(
                models = existing,
                composerError = (s.composerError ?: "") + SessionStrings.EFFORT_REREAD_FAILED,
            )
        }
    }

    // ---------- Usage card (§10.1, §31, §33) ----------

    suspend fun loadUsageDetail(
        sessionId: String? = _state.value.selectedSessionId,
        provider: String? = null,
        statsDays: Int = 30,
    ) {
        val sid = sessionId
        val anyUsage = _state.value.usageServiced || _state.value.usageStatsServiced
        if (!_state.value.isLive || sid == null || !anyUsage) {
            if (sid == null || !anyUsage || !_state.value.isLive) {
                _state.update { it.copy(usageContext = null, usageBalance = null, usageStats = null, usageDetailLoading = false) }
            }
            if (!anyUsage) usageDetailSession = null
            return
        }
        usageDetailSession = sid
        _state.update { it.copy(usageDetailLoading = true) }
        try {
            if (_state.value.usageStatsServiced) loadUsageStats(sid, statsDays)
            if (!_state.value.usageServiced) return
            try {
                val body = wire.usageSession(sid)
                if (usageDetailSession != sid) return
                _state.update { it.copy(usageContext = UsageContext.parse(body)) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                if (usageDetailSession != sid) return
                _state.update { it.copy(usageContext = null) }
                log.write("WARN", "usage.session failed; card shows no window: " + failureDetail(e))
            }
            val route = provider?.takeIf { it.isNotEmpty() } ?: _state.value.models?.current?.provider?.takeIf { it.isNotEmpty() }
            if (route == null) {
                _state.update { it.copy(usageBalance = null) }
                if (provider == null && _state.value.models == null) {
                    synchronized(attachmentLock) { pendingBalanceSession = sid }
                    log.write("ACTION", "usage.balance read owed until route catalog lands")
                } else {
                    synchronized(attachmentLock) { pendingBalanceSession = null }
                }
                return
            }
            synchronized(attachmentLock) { pendingBalanceSession = null }
            if (!OfficialBalanceRoutes.supports(route)) {
                _state.update { it.copy(usageBalance = null) }
                log.write("ACTION", "usage.balance: non-DeepSeek provider $route; not requested")
                return
            }
            loadBalance(sid, route)
        } finally {
            if (usageDetailSession == sid) _state.update { it.copy(usageDetailLoading = false) }
        }
    }

    private suspend fun loadUsageStats(sessionId: String, days: Int) {
        try {
            val body = wire.usageStats(days)
            if (usageDetailSession != sessionId) return
            when (val answer = UsageStatsAnswer.parse(body)) {
                is UsageStatsAnswer.Stats -> _state.update { it.copy(usageStats = answer.value) }
                is UsageStatsAnswer.Unsupported -> {
                    _state.update { it.copy(usageStats = null) }
                    log.write("ACTION", "usage.stats unsupported " + answer.refusal.code)
                }
                null -> _state.update { it.copy(usageStats = null) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (usageDetailSession != sessionId) return
            _state.update { it.copy(usageStats = null) }
            log.write("WARN", "usage.stats failed; no trend block: " + failureDetail(e))
        }
    }

    private suspend fun loadBalance(sessionId: String, provider: String) {
        if (!_state.value.usageServiced) return
        try {
            val body = wire.usageBalance(provider)
            if (usageDetailSession != sessionId) return
            _state.update { it.copy(usageBalance = UsageBalance.parse(body)) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (usageDetailSession != sessionId) return
            _state.update { it.copy(usageBalance = null) }
            log.write("WARN", "usage.balance failed; no balance block: " + failureDetail(e))
        }
    }

    fun usageCard(): UsageCard {
        val s = _state.value
        val totals = if (s.transcriptUsage.isEmpty) s.usage else s.transcriptUsage
        return UsageCard.build(totals, s.usageContext, s.usageBalance, s.lowBalanceThreshold, s.usageStats)
    }

    fun setLowBalanceThreshold(value: Double) {
        val clean = UsageReminderThreshold.save(value)
        kv.putDouble(UsageReminderThreshold.KEY, clean)
        _state.update { it.copy(lowBalanceThreshold = clean) }
    }

    // ---------- Attachments by id and by host path (§10.2, §39) ----------

    fun addAttachment(attachment: DraftAttachment) {
        if (!AttachmentLimits.isSupported(attachment.mediaType)) {
            _state.update { it.copy(composerError = SessionStrings.attachmentUnsupported(attachment.name ?: "attachment")) }
            return
        }
        _state.update { s -> s.copy(pendingAttachments = s.pendingAttachments + attachment, composerError = null) }
    }

    fun removeAttachment(id: String) {
        _state.update { s -> s.copy(pendingAttachments = s.pendingAttachments.filterNot { it.id == id }) }
    }

    fun clearPendingAttachments() { _state.update { it.copy(pendingAttachments = emptyList()) } }

    fun attachmentBytes(attachmentId: String): ByteArray? = _state.value.attachmentBytes(attachmentId)

    suspend fun loadAttachment(attachment: MessageAttachment): ByteArray? = loadAttachmentById(attachment.attachmentId, false)

    suspend fun loadAttachment(attachmentId: String): ByteArray? = loadAttachmentById(attachmentId, false)

    suspend fun retryAttachment(attachmentId: String): ByteArray? = loadAttachmentById(attachmentId, true)

    private suspend fun loadAttachmentById(attachmentId: String, retryFailed: Boolean): ByteArray? {
        if (attachmentId.isEmpty()) return null
        val initial = _state.value
        val sessionId = initial.selectedSessionId ?: return null
        initial.attachmentBytes(attachmentId)?.let { return it }
        if (!initial.isLive || (!retryFailed && attachmentId in initial.attachmentFailures)) return null
        val host = currentHostKey()
        val epoch = initial.liveEpoch
        val generation = initial.toolImages.generation
        val key = generation to attachmentId
        fun current(s: SessionState) = s.isLive && s.liveEpoch == epoch && s.selectedSessionId == sessionId &&
            s.toolImages.generation == generation && currentHostKey() == host
        if (!synchronized(attachmentLock) { inFlightAttachments.add(key) }) return null
        try {
            if (retryFailed) _state.update { s ->
                if (current(s)) s.copy(attachmentFailures = s.attachmentFailures - attachmentId) else s
            }
            if (!current(_state.value)) return null
            val bytes = try {
                val reply = SessionAttachment.parse(wire.attachment(sessionId, attachmentId))
                reply?.takeIf { it.attachmentId == attachmentId }?.data?.takeIf { it.isNotEmpty() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                log.write("WARN", "session.attachment failed: ${e.javaClass.simpleName}")
                null
            }
            currentCoroutineContext().ensureActive()
            _state.update { s ->
                when {
                    !current(s) -> s
                    bytes == null -> s.copy(attachmentFailures = s.attachmentFailures + attachmentId)
                    else -> s.copy(
                        remoteAttachments = s.remoteAttachments + (attachmentId to BinaryData(bytes)),
                        attachmentFailures = s.attachmentFailures - attachmentId,
                    )
                }
            }
            return bytes?.takeIf { current(_state.value) }
        } finally {
            synchronized(attachmentLock) { inFlightAttachments.remove(key) }
        }
    }

    fun toolImagePresentation(path: String): ToolImagePresentation = _state.value.toolImagePresentation(path)

    fun requestToolImage(path: String, sessionId: String? = _state.value.selectedSessionId) {
        val sid = sessionId ?: return
        launchToolImageEnqueues(sid, listOf(path), retry = false)
    }

    fun retryToolImage(path: String, sessionId: String? = _state.value.selectedSessionId) {
        val sid = sessionId ?: return
        launchToolImageEnqueues(sid, listOf(path), retry = true)
    }

    private fun launchToolImageEnqueues(sessionId: String, paths: List<String>, retry: Boolean) {
        val startedPaths: List<String>
        val gen: Long
        synchronized(toolImageLock) {
            val s = _state.value
            if (!s.servesToolImages || !s.isLive) return
            var state = s.toolImages
            val toStart = ArrayList<String>()
            for (p in paths) {
                val move = if (retry) ToolImageBook.retry(state, p) else ToolImageBook.enqueue(state, p)
                state = move.state
                toStart.addAll(move.toStart)
            }
            gen = state.generation
            if (state !== s.toolImages) _state.update { current ->
                if (current.toolImages.generation == gen && current.isLive) current.copy(toolImages = state) else current
            }
            startedPaths = toStart
        }
        launchToolImageFetches(sessionId, startedPaths, gen)
    }

    private fun launchToolImageFetches(sessionId: String, paths: List<String>, generation: Long) {
        for (path in paths) {
            scope.launch {
                if (_state.value.toolImages.generation != generation || !_state.value.isLive) return@launch
                val outcome = fetchToolImageOutcome(sessionId, path)
                val nextPaths = synchronized(toolImageLock) {
                    val current = _state.value.toolImages
                    if (current.generation != generation) emptyList()
                    else {
                        val move = ToolImageBook.finish(current, path, outcome)
                        _state.update { if (it.toolImages.generation == generation) it.copy(toolImages = move.state) else it }
                        move.toStart
                    }
                }
                launchToolImageFetches(sessionId, nextPaths, generation)
            }
        }
    }

    private suspend fun fetchToolImageOutcome(sessionId: String, path: String): ToolImageOutcome {
        return try {
            val payload = wire.attachmentPath(sessionId, path)
            val reply = ToolImageReply.parse(payload)
            val bytes = reply?.data
            if (reply?.path == path && bytes != null && bytes.isNotEmpty()) ToolImageOutcome.Image(BinaryData(bytes))
            else ToolImageOutcome.Failed(ToolImageFailureCode.EMPTY_ANSWER)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val outcome = ToolImageOutcome.classify(e)
            log.write("WARN", "session.attachment.path failed: ${e.javaClass.simpleName}")
            outcome
        }
    }

    // ---------- Create, presets, workspaces & session admin (§17, §25, §26) ----------

    val createUnavailableDiagnostic: String?
        get() = _state.value.let { s ->
            if (s.isLiveAndPaired && !s.canCreateSession) SessionStrings.CREATE_CAPABILITY_MISSING else null
        }

    val sessionAdminUnavailableDiagnostic: String?
        get() = when {
            !_state.value.hasCapability(ProtocolV1.Capability.SESSION_ADMIN) -> SessionStrings.SESSION_ADMIN_CAPABILITY_MISSING
            !_state.value.isLive -> "link is " + SessionStrings.linkWord(_state.value.link) + "; no frame was sent"
            else -> null
        }

    suspend fun createSession(
        workspaceId: String? = null,
        cwd: String? = null,
        presetId: String? = null,
    ): SessionCreateOutcome {
        val state = _state.value
        if (!state.isLiveAndPaired || bridge.link.value != state.link) {
            return SessionCreateOutcome.NotCreated(SessionStrings.CREATE_NEEDS_CONNECTION)
        }
        if (!state.canCreateSession) {
            log.write("ACTION", "session.create withheld: no agents.v1 capability")
            return SessionCreateOutcome.NotCreated(SessionStrings.HOST_CANNOT_CREATE_SESSIONS)
        }
        return try {
            val body = try {
                wire.createSession(createRequest(workspaceId, cwd, presetId))
            } catch (ce: CancellationException) {
                throw ce
            } catch (firstError: Throwable) {
                val ws = workspaceId?.trim().orEmpty()
                val fallbackPath = cwd?.trim()?.takeIf { it.isNotEmpty() }
                    ?: _state.value.workspaces?.workspace(ws)?.path
                    ?: _state.value.knownWorkspaces.firstOrNull { it.id == ws }?.path
                if (ws.isEmpty() || fallbackPath.isNullOrBlank() || firstError.bridgeCodeOrNull() != WORKSPACE_NOT_FOUND_CODE) throw firstError
                log.write("WARN", "session.create workspaceId not found; retrying with cwd")
                wire.createSession(createRequest(null, fallbackPath, presetId))
            }
            val sessionId = createdSessionID(body)
            if (sessionId == null) {
                SessionCreateOutcome.NotCreated(SessionStrings.CREATE_NO_SESSION_ID + ": " + body.toString())
            } else {
                log.write("ACTION", "session.create -> " + sessionId)
                refreshSessions()
                SessionCreateOutcome.Created(sessionId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            log.write("ERROR", "session.create failed: " + failureDetail(e))
            // A lost reply is not proof that the host did not create the session. Never replay a write.
            val unknown = e is BridgeRequestFailure.Timeout || e is BridgeRequestFailure.Disconnected ||
                e is BridgeRequestFailure.Transport || e is java.io.IOException
            SessionCreateOutcome.NotCreated(failureDetail(e), resultUnknown = unknown)
        }
    }

    suspend fun loadAgentPresets(force: Boolean = false) = presetLoadMutex.withLock {
        val state = _state.value
        if (!state.isLiveAndPaired) return@withLock
        if (!state.hasCapability(ProtocolV1.Capability.AGENTS)) {
            _state.update { it.copy(agentPresetFailure = SessionStrings.PRESETS_CAPABILITY_MISSING) }
            return@withLock
        }
        if (!force && state.agentPresets != null && presetEpoch == state.liveEpoch) return@withLock
        try {
            val body = readCatalog { wire.presetsList() } ?: return@withLock
            val roster = AgentPresetRoster.parse(body)
            if (roster == null) {
                _state.update { it.copy(agentPresetFailure = SessionStrings.PRESETS_UNREADABLE) }
                return@withLock
            }
            presetEpoch = state.liveEpoch
            _state.update {
                it.copy(agentPresets = roster, agentPresetFailure = if (roster.isEmpty) SessionStrings.PRESETS_EMPTY else null)
            }
            log.write("ACTION", "presets.list -> " + roster.presets.size + " preset(s)")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            _state.update { it.copy(agentPresetFailure = failureDetail(e)) }
            log.write("ERROR", "presets.list failed: " + failureDetail(e))
        }
    }

    suspend fun refreshAgentPresets() = loadAgentPresets(force = true)

    suspend fun loadWorkspaces(force: Boolean = false) = workspaceLoadMutex.withLock {
        val state = _state.value
        if (!state.isLiveAndPaired) return@withLock
        if (!state.hasCapability(ProtocolV1.Capability.WORKSPACE)) {
            if (_state.value.workspaces == null) {
                _state.update { it.copy(workspaceFailure = SessionStrings.WORKSPACE_CAPABILITY_MISSING) }
            }
            return@withLock
        }
        if (!force && state.workspaces != null && workspaceEpoch == state.liveEpoch) return@withLock
        try {
            val body = readCatalog { wire.workspaceList() } ?: return@withLock
            val registry = WorkspaceList.parse(body)
            if (registry == null) {
                _state.update { it.copy(workspaceFailure = SessionStrings.WORKSPACE_UNREADABLE) }
                return@withLock
            }
            workspaceEpoch = state.liveEpoch
            _state.update {
                it.copy(workspaceFailure = if (registry.isEmpty) SessionStrings.WORKSPACE_EMPTY else null, workspaces = registry)
            }
            rememberKnownWorkspaces(registry.workspaces.map { KnownWorkspace(path = it.path, id = it.id, title = it.title) }, replace = true)
            log.write("ACTION", "workspace.list -> " + registry.workspaces.size + " workspace(s)")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            // A failed refresh never erases a previously known workspace registry from the picker.
            _state.update { it.copy(workspaceFailure = failureDetail(e)) }
            log.write("ERROR", "workspace.list failed: " + failureDetail(e))
        }
    }

    suspend fun refreshWorkspaces() = loadWorkspaces(force = true)

    private fun rememberWorkspacePaths(paths: List<String?>) {
        val entries = paths.mapNotNull { p -> p?.trim()?.takeIf { it.isNotEmpty() }?.let { KnownWorkspace(path = it) } }
        rememberKnownWorkspaces(entries)
    }

    private fun rememberKnownWorkspaces(entries: List<KnownWorkspace>, replace: Boolean = false) {
        synchronized(rosterLock) {
            if (!replace && (_state.value.workspaces != null || entries.isEmpty())) return
            val current = _state.value.knownWorkspaces
            val merged = mergeKnownWorkspaces(if (replace) emptyList() else current, entries, MAX_KNOWN_WORKSPACES)
            if (merged != current) {
                kv.putString(KNOWN_WORKSPACES_KV_KEY, encodeKnownWorkspaces(merged))
                _state.update { it.copy(knownWorkspaces = merged) }
            }
        }
    }

    private fun adminUnavailableReason(): String? = when {
        !_state.value.hasCapability(ProtocolV1.Capability.SESSION_ADMIN) -> SessionStrings.HOST_CANNOT_CHANGE_SESSIONS
        !_state.value.isLive -> SessionStrings.ADMIN_NEEDS_CONNECTION
        else -> null
    }

    private suspend fun runAdmin(verb: String, block: suspend () -> Unit): SessionAdminOutcome {
        val reason = adminUnavailableReason()
        if (reason != null) {
            log.write("ACTION", "session." + verb + " withheld: " + reason)
            return SessionAdminOutcome.Refused(reason)
        }
        return try {
            block()
            SessionAdminOutcome.Done
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val text = failureDetail(e)
            log.write("ERROR", "session." + verb + " failed: " + text)
            SessionAdminOutcome.Refused(text)
        }
    }

    suspend fun renameSession(sessionId: String, title: String): SessionAdminOutcome {
        val name = title.trim()
        if (name.isEmpty()) return SessionAdminOutcome.Refused(SessionStrings.A_SESSION_NEEDS_A_NAME)
        return runAdmin("rename") {
            val body = wire.rename(sessionId, name)
            val applied = body.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: name
            _state.update { s ->
                s.copy(
                    titles = s.titles + (sessionId to applied),
                    sessions = s.sessions.map { if (it.id == sessionId) it.copy(title = applied) else it },
                )
            }
            log.write("ACTION", "session.rename " + sessionId + " applied")
        }
    }

    suspend fun pinSession(sessionId: String): SessionAdminOutcome = setPinned(sessionId, true)
    suspend fun unpinSession(sessionId: String): SessionAdminOutcome = setPinned(sessionId, false)

    private suspend fun setPinned(sessionId: String, pinned: Boolean): SessionAdminOutcome = runAdmin(if (pinned) "pin" else "unpin") {
        if (pinned) wire.pin(sessionId) else wire.unpin(sessionId)
        refreshWorkspaces()
    }

    /** The bridge has one-session writes only. Never stop new, unconfirmed descendants or retry an ambiguous write. */
    suspend fun archiveSession(
        sessionId: String,
        stopActivity: Boolean = false,
        subagentIds: Set<String> = emptySet(),
    ): SessionAdminOutcome {
        val before = _state.value
        val children = if (before.rosterIsCached || subagentIds.isEmpty()) emptySet()
            else Roster.subagentDescendants(before.sessions, sessionId).intersect(subagentIds)
        val parent = runAdmin("archive") { wire.archive(sessionId, stopActivity) }
        if (!parent.isDone) return parent
        val archived = linkedSetOf(sessionId)
        for (id in children) {
            if (_state.value.liveEpoch != before.liveEpoch || !_state.value.isLive) break
            val outcome = runAdmin("archive") { wire.archive(id, stopActivity) }
            if (outcome.isDone) archived.add(id)
        }
        _state.update { s ->
            val reg = s.workspaces
            s.copy(
                sessions = s.sessions.filterNot { it.id in archived },
                workspaces = reg?.copy(
                    archivedSessionIDs = (reg.archivedSessionIDs + archived).distinct(),
                    pinnedSessionIDs = reg.pinnedSessionIDs.filterNot { it in archived },
                ),
            )
        }
        refreshSessions()
        refreshWorkspaces()
        val unconfirmed = subagentIds.size - (archived.size - 1)
        return if (unconfirmed == 0) SessionAdminOutcome.Done else SessionAdminOutcome.PartiallyArchived(unconfirmed)
    }

    suspend fun unarchiveSession(sessionId: String): SessionAdminOutcome =
        runAdmin("unarchive") {
            wire.unarchive(sessionId)
            refreshSessions()
            refreshWorkspaces()
        }

    // ---------- Fork & local topic thread lineage (§21) ----------

    val forkRefusal: SessionForkRefusal?
        get() = when {
            !_state.value.hasCapability(ProtocolV1.Capability.FORK) -> SessionForkRefusal.HostDoesNotServeFork
            !_state.value.isLive -> SessionForkRefusal.LinkNotLive(_state.value.link)
            else -> null
        }

    val forkUnavailableReason: String? get() = forkRefusal?.sentence

    suspend fun startTopicThread(
        atSeq: Long? = null,
        summary: String? = null,
        entry: SessionForkEntry = SessionForkEntry.SESSION_MENU,
        openChild: Boolean = false,
    ): SessionForkOutcome {
        val sessionId = _state.value.selectedSessionId ?: return SessionForkOutcome.NotForked(SessionForkRefusal.NoOpenSession)
        val refusal = forkRefusal
        if (refusal != null) return SessionForkOutcome.NotForked(refusal)
        return fork(sessionId, atSeq, summary, openChild)
    }

    suspend fun forkSession(
        sessionId: String,
        atSeq: Long? = null,
        summary: String? = null,
        entry: SessionForkEntry = SessionForkEntry.ROSTER_ROW,
        openChild: Boolean = false,
    ): SessionForkOutcome {
        val refusal = forkRefusal
        if (refusal != null) return SessionForkOutcome.NotForked(refusal)
        return fork(sessionId, atSeq, summary, openChild)
    }

    private suspend fun fork(sessionId: String, atSeq: Long?, summary: String?, openChild: Boolean): SessionForkOutcome {
        return try {
            val body = wire.forkSession(sessionId, atSeq)
            val childId = dev.dsh.whale.session.model.SessionFork.childSessionID(body)
                ?: return SessionForkOutcome.NotForked(SessionForkRefusal.HostAnsweredWithoutChildId(body.toString()))
            val thread = TopicThread(
                id = childId, parentSessionId = sessionId, atSeq = atSeq,
                title = TopicThread.summary(summary), createdAt = nowMillis().toDouble(),
            )
            val nextLedger = _state.value.topicThreads.record(thread)
                ?: return SessionForkOutcome.NotForked(SessionForkRefusal.HostAnsweredUnrecordableChildId(childId))
            // §21.5 order: persist local ledger before returning or opening the child.
            kv.putString(TOPIC_THREADS_KV_KEY, nextLedger.encoded())
            _state.update { it.copy(topicThreads = nextLedger) }
            log.write("ACTION", "session.fork " + sessionId + " -> " + childId + " recorded on this phone")
            if (_state.value.isLive) pageTitles(listOf(childId), appearedAt = 0)
            if (openChild) open(childId)
            SessionForkOutcome.Forked(thread)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            log.write("ERROR", "session.fork failed: " + failureDetail(e))
            SessionForkOutcome.NotForked(SessionForkRefusal.HostText(failureDetail(e)))
        }
    }

    fun topicThreadsFor(sessionId: String): List<TopicThread> = _state.value.topicThreads.forParent(sessionId)

    fun topicThreadPlacements(): List<TopicThreadPlacement> =
        TopicThreadAnchors.place(_state.value.topicThreads.forParent(_state.value.selectedSessionId ?: ""), _state.value.transcript)

    private fun forgetClaimedOutboxEntry(entryId: String) {
        outboxRemovedIds.add(entryId)
        _state.update { s -> s.copy(outbox = s.outbox.filterNot { it.id == entryId }) }
        val store = cache ?: return
        scope.launch {
            try { store.removePendingOutbox(entryId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
    }

    // ---------- Host session queue (queue.v1 / queue.edit.v1) ----------

    suspend fun refreshQueue(sessionId: String? = _state.value.selectedSessionId, quiet: Boolean = false): Boolean {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: return false
        if (!_state.value.hasCapability(ProtocolV1.Capability.QUEUE)) return false
        if (!_state.value.isLiveAndPaired) return false
        val gen = queueRequestGen.incrementAndGet()
        if (!quiet) _state.update { it.copy(queueLoading = true, queueError = null) }
        return try {
            val reply = wire.sessionQueue(sid)
            if (reply.string("sessionId")?.let { it != sid } == true) {
                if (gen == queueRequestGen.get()) _state.update { it.copy(queueLoading = false) }
                return false
            }
            val items = QueueItem.parseList(reply)
            if (gen == queueRequestGen.get() && _state.value.selectedSessionId == sid) {
                _state.update { s -> s.copy(queueItems = items, queueRunning = reply.bool("running") == true, queueLoading = false, queueError = null) }
                reconcileOutboxWithHostQueue(items, sid)
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.UNKNOWN_METHOD || code == ProtocolV1.Code.QUEUE_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.QUEUE) }
            }
            if (gen == queueRequestGen.get() && _state.value.selectedSessionId == sid) {
                _state.update { s -> s.copy(queueLoading = false, queueError = failureDetail(e)) }
            }
            false
        }
    }

    private suspend fun reconcileOutboxWithHostQueue(items: List<QueueItem>, sessionId: String) {
        // Match ONLY by exact requestId == rpcId: identical text (or missing rpcId on the host item)
        // never proves this specific prompt reached the host, so same-text pending items stay queued.
        val hostRpcIds = items.mapNotNullTo(HashSet()) { it.rpcId?.takeIf(String::isNotEmpty) }
        if (hostRpcIds.isEmpty()) return
        outboxMutex.withLock {
            val candidates = _state.value.outbox.filter {
                it.sessionId == sessionId && it.requestId.isNotEmpty() && it.requestId in hostRpcIds
            }
            for (entry in candidates) {
                log.write("OUTBOX", "outbox " + entry.id.take(8) + " matched host session.queue rpcId; accepting without resend")
                val behindTurn = transcript.beginOutboxDelivery(entry)
                val sameSession = entry.sessionId == _state.value.selectedSessionId
                transcript.completeOutboxDelivery(entry, behindTurn, sameSession)
                transcript.clearReconciledOutboxTracking(entry, sameSession)
                if (sameSession) _state.update { it.copy(composerError = null, errorMessage = null) }
                dropOutboxEntry(entry.id)
            }
            transcript.repaintOutboxRows(_state.value.outbox)
        }
    }

    suspend fun editQueueItem(itemId: String, text: String, sessionId: String? = _state.value.selectedSessionId): Boolean {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: return false
        if (!_state.value.queueEditable || itemId.isEmpty() || text.trim().isEmpty() || text.toByteArray(Charsets.UTF_8).size > 64 * 1024) return false
        return try {
            wire.sessionQueueUpdate(sid, itemId, "edit", text)
            refreshQueue(sid, quiet = true)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.bridgeCodeOrNull() == ProtocolV1.Code.UNKNOWN_METHOD || e.bridgeCodeOrNull() == ProtocolV1.Code.QUEUE_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.QUEUE_EDIT) }
            }
            _state.update { s -> if (s.selectedSessionId == sid) s.copy(queueError = actionError("session.queue.update", e)) else s }
            false
        }
    }

    suspend fun removeQueueItem(itemId: String, sessionId: String? = _state.value.selectedSessionId): Boolean {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: return false
        if (!_state.value.queueEditable || itemId.isEmpty()) return false
        return try {
            wire.sessionQueueUpdate(sid, itemId, "remove", null)
            refreshQueue(sid, quiet = true)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.bridgeCodeOrNull() == ProtocolV1.Code.UNKNOWN_METHOD || e.bridgeCodeOrNull() == ProtocolV1.Code.QUEUE_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.QUEUE_EDIT) }
            }
            _state.update { s -> if (s.selectedSessionId == sid) s.copy(queueError = actionError("session.queue.update", e)) else s }
            false
        }
    }

    suspend fun resumeQueue(sessionId: String? = _state.value.selectedSessionId): Boolean {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: return false
        if (!_state.value.queueEditable) return false
        return try {
            wire.sessionQueueResume(sid)
            refreshQueue(sid, quiet = true)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.bridgeCodeOrNull() == ProtocolV1.Code.UNKNOWN_METHOD || e.bridgeCodeOrNull() == ProtocolV1.Code.QUEUE_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.QUEUE_EDIT) }
            }
            _state.update { s -> if (s.selectedSessionId == sid) s.copy(queueError = actionError("session.queue.resume", e)) else s }
            false
        }
    }

    // ---------- Global session search (search.v1) ----------

    suspend fun searchGlobal(query: String, loadMore: Boolean = false, includeArchived: Boolean = false): Boolean {
        val q = query.trim()
        if (q.isEmpty() || !_state.value.searchSupported || !_state.value.isLive) {
            if (!_state.value.searchSupported) _state.update { it.copy(globalSearch = it.globalSearch.copy(error = "search-unavailable")) }
            return false
        }
        val prev = _state.value.globalSearch
        val cursor = if (loadMore) prev.nextCursor else null
        if (loadMore && cursor.isNullOrEmpty()) return false
        val gen = searchGen.incrementAndGet()
        _state.update { s ->
            s.copy(globalSearch = prev.copy(
                query = q, loading = !loadMore, loadingMore = loadMore, error = null,
                items = if (loadMore) prev.items else prev.items,
            ))
        }
        return try {
            val reply = wire.searchGlobal(q, cursor, limit = 50, includeArchived = includeArchived)
            val page = GlobalSearchPage.parse(reply) ?: throw IllegalStateException("unreadable search.global reply")
            if (gen != searchGen.get()) return false
            _state.update { s ->
                val merged = if (loadMore) {
                    val seenIds = s.globalSearch.items.mapTo(HashSet()) { it.sessionId }
                    s.globalSearch.items + page.items.filter { it.sessionId !in seenIds }
                } else page.items
                s.copy(globalSearch = s.globalSearch.copy(
                    query = q, items = merged, loading = false, loadingMore = false,
                    hasMore = page.hasMore && !page.nextCursor.isNullOrEmpty(), nextCursor = page.nextCursor,
                    available = page.available, complete = page.complete, searched = true, error = null,
                ))
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.bridgeCodeOrNull() == ProtocolV1.Code.UNKNOWN_METHOD || e.bridgeCodeOrNull() == ProtocolV1.Code.SEARCH_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.SEARCH) }
            }
            if (gen == searchGen.get()) {
                _state.update { s -> s.copy(globalSearch = s.globalSearch.copy(loading = false, loadingMore = false, error = failureDetail(e))) }
            }
            false
        }
    }

    // ---------- @ file references (session.file-references.v1) ----------

    suspend fun loadFileReferences(query: String, sessionId: String? = _state.value.selectedSessionId): Boolean {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: return false
        if (!_state.value.fileReferencesSupported) return false
        val gen = fileRefGen.incrementAndGet()
        _state.update { s -> if (s.selectedSessionId == sid) s.copy(fileReferencesLoading = true, fileReferencesError = null) else s }
        return try {
            val reply = wire.fileReferences(sid, query)
            val items = FileReferenceItem.parseList(reply) ?: emptyList()
            if (gen == fileRefGen.get() && _state.value.selectedSessionId == sid) {
                _state.update { s -> s.copy(fileReferences = items, fileReferencesQuery = query, fileReferencesLoading = false, fileReferencesError = null) }
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.UNKNOWN_METHOD || code == ProtocolV1.Code.FILE_REFERENCES_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.SESSION_FILE_REFERENCES) }
            }
            if (gen == fileRefGen.get() && _state.value.selectedSessionId == sid) {
                _state.update { s -> s.copy(fileReferences = emptyList(), fileReferencesLoading = false, fileReferencesError = failureDetail(e)) }
            }
            false
        }
    }

    fun clearFileReferences() {
        fileRefGen.incrementAndGet()
        _state.update { it.copy(fileReferences = emptyList(), fileReferencesQuery = null, fileReferencesLoading = false, fileReferencesError = null) }
    }

    // ---------- Non-image file staging (prompt.file.v1) ----------

    suspend fun stageFileAttachment(name: String, data: ByteArray, sessionId: String? = _state.value.selectedSessionId): StagedFileAttachment? {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: return null
        if (!_state.value.isLiveAndPaired || !_state.value.promptFilesSupported) {
            reportComposerFailure("File uploads need a live host with prompt.file.v1")
            return null
        }
        if (data.isEmpty() || data.size > FileStageLimits.MAX_RAW_BYTES) {
            reportComposerFailure("File $name exceeds the ${FileStageLimits.MAX_RAW_BYTES} byte upload limit")
            return null
        }
        val safeName = FileStageLimits.sanitizeDisplayName(name)
        _state.update { it.copy(fileStagingInProgress = true, composerError = null) }
        try {
            val encoded = Base64.getEncoder().encodeToString(data)
            val reply = wire.fileStage(sid, encoded, safeName)
            val staged = StagedFileAttachment.fromReply(reply, safeName, data.size.toLong())
            if (staged == null) {
                _state.update { it.copy(composerError = "File upload returned no receipt") }
                return null
            }
            if (_state.value.selectedSessionId == sid) {
                _state.update { s -> s.copy(pendingFiles = s.pendingFiles.filterNot { it.receiptId == staged.receiptId } + staged) }
            } else {
                log.write("WARN", "fileStage finished after session switch; receipt discarded for session safety")
            }
            return staged
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.UNKNOWN_METHOD || code == ProtocolV1.Code.FILE_STAGE_UNAVAILABLE) {
                _state.update { s -> s.copy(withdrawnCapabilities = s.withdrawnCapabilities + ProtocolV1.Capability.PROMPT_FILE) }
            }
            _state.update { it.copy(composerError = actionError("session.fileStage", e)) }
            reportFailure(e, ProtocolV1.Method.SESSION_FILE_STAGE)
            return null
        } finally {
            _state.update { it.copy(fileStagingInProgress = false) }
        }
    }

    fun removeStagedFile(receiptId: String) {
        _state.update { s -> s.copy(pendingFiles = s.pendingFiles.filterNot { it.receiptId == receiptId }) }
    }

    // ---------- Per-host, per-session drafts (Room + SharedPreferences mirror) ----------

    fun currentHostKey(): String = (bridge.hostKey ?: _state.value.deviceId ?: "default").trim().ifEmpty { "default" }

    private fun draftMapKey(hostKey: String, sessionId: String): String = "${hostKey.length}:$hostKey$sessionId"

    private fun draftKvKey(hostKey: String, sessionId: String): String {
        val raw = draftMapKey(hostKey, sessionId).toByteArray(Charsets.UTF_8)
        return "draft." + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    fun draftSnapshot(sessionId: String, hostKey: String = currentHostKey()): String? = synchronized(draftLock) {
        draftCache[draftMapKey(hostKey, sessionId)]
    }

    suspend fun loadDraft(sessionId: String, hostKey: String = currentHostKey()): String {
        val mapKey = draftMapKey(hostKey, sessionId)
        synchronized(draftLock) { if (draftCache.containsKey(mapKey)) return draftCache[mapKey].orEmpty() }
        val cached = cache?.let { store ->
            try { store.loadDraft(hostKey, sessionId)?.text } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        }
        val value = cached ?: kv.getString(draftKvKey(hostKey, sessionId)) ?: ""
        synchronized(draftLock) { if (!draftCache.containsKey(mapKey)) draftCache[mapKey] = value }
        return synchronized(draftLock) { draftCache[mapKey].orEmpty() }
    }

    fun updateDraft(text: String, sessionId: String? = _state.value.selectedSessionId, hostKey: String = currentHostKey()) {
        val sid = sessionId ?: return
        val mapKey = draftMapKey(hostKey, sid)
        synchronized(draftLock) {
            draftCache[mapKey] = text
            draftJobs.remove(mapKey)?.cancel()
            draftJobs[mapKey] = scope.launch {
                delay(DRAFT_PERSIST_DEBOUNCE_MS)
                persistDraft(hostKey, sessionId, text)
            }
        }
    }

    suspend fun saveDraft(text: String, sessionId: String, hostKey: String = currentHostKey()) {
        val mapKey = draftMapKey(hostKey, sessionId)
        synchronized(draftLock) {
            draftCache[mapKey] = text
            draftJobs.remove(mapKey)?.cancel()
        }
        persistDraft(hostKey, sessionId, text)
    }

    private suspend fun persistDraft(hostKey: String, sessionId: String, text: String) {
        val kvKey = draftKvKey(hostKey, sessionId)
        try {
            if (text.isEmpty()) kv.remove(kvKey) else kv.putString(kvKey, text)
        } catch (e: Exception) {
            log.write("WARN", "draft kv write failed: " + (e.message ?: ""))
        }
        val store = cache ?: return
        try {
            store.saveDraft(hostKey, sessionId, dev.dsh.whale.session.cache.CachedDraft(text, nowMillis().toDouble()))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            log.write("WARN", "draft cache write failed: " + (e.message ?: ""))
        }
    }

    suspend fun flushDrafts() {
        val jobs = synchronized(draftLock) { draftJobs.values.toList() }
        jobs.forEach { it.join() }
    }

    // ---------- Approvals, questions & interactive replies (delegating to CardsController) ----------

    suspend fun resolveApproval(decision: String): Boolean {
        val prompt = _state.value.approval ?: return false
        return cards.resolveApprovalById(prompt.id, decision)
    }

    suspend fun resolveApproval(id: String, decision: String): Boolean =
        cards.resolveApprovalById(id, decision)

    suspend fun answerQuestion(request: QuestionRequest, answers: List<QuestionAnswer>): Boolean =
        cards.answerQuestion(request.sessionID, request.callID, answers)

    suspend fun answerQuestion(sessionId: String, callId: String, answers: List<QuestionAnswer>): Boolean =
        cards.answerQuestion(sessionId, callId, answers)

    fun hideQuestion(request: QuestionRequest): Boolean = cards.hideQuestion(request.key)
    fun hideQuestion(key: String): Boolean = cards.hideQuestion(key)
    fun isQuestionHidden(request: QuestionRequest): Boolean = cards.isQuestionHidden(request.key)
    fun hiddenQuestions(sessionId: String): List<QuestionRequest> = cards.hiddenQuestions(sessionId)
    fun reopenHiddenQuestions(sessionId: String, callId: String = ""): Int = cards.reopenHiddenQuestions(sessionId, callId)
    suspend fun refreshPendingQuestions(reason: String = "manual"): List<String> = cards.refreshPendingQuestions(reason)
    suspend fun refreshPendingApprovals(reason: String = "manual"): List<String> = cards.refreshPendingApprovals(reason)
    fun clearFocusedApproval() { _state.update { it.copy(focusedApprovalId = null) } }

    fun uiSurface(sessionId: String, callId: String): UISurface? = _state.value.uiSurfaces[sessionId + "/" + callId]
    suspend fun refreshUISurfaces(reason: String = "manual"): List<String> = cards.refreshUISurfaces(reason)
    suspend fun sendUIEvent(sessionId: String, callId: String, type: String, payload: JsonElement? = null): Boolean =
        cards.sendUIEvent(sessionId, callId, type, payload)

    // ---------- Jobs (§14) ----------

    suspend fun loadJobs(scope: JobScope = JobScope.SESSION, sessionId: String? = null) {
        val targetSession = if (scope == JobScope.SESSION) sessionId ?: _state.value.selectedSessionId else null
        if (scope == JobScope.SESSION && targetSession.isNullOrEmpty()) {
            log.write("WARN", "jobs.list asked for session scope with no session; not sent")
            _state.update { s -> s.copy(jobs = s.jobs.copy(errorMessage = SessionStrings.jobsSessionScopeMissingSession())) }
            return
        }
        if (!_state.value.isLiveAndPaired) {
            // Remember the requested tab, not a spurious refusal. The next paired hello loads it.
            _state.update { s -> s.copy(jobs = JobsReducer.beginLoad(s.jobs, scope, targetSession).copy(loading = false)) }
            return
        }
        if (!_state.value.hasCapability(ProtocolV1.Capability.JOBS)) {
            log.write("ACTION", "jobs.list withheld: host announced no jobs.v1; capability is not zero jobs")
            _state.update { s ->
                s.copy(
                    jobs = s.jobs.copy(
                        availability = JobsAvailability.Unavailable(ProtocolV1.Capability.JOBS),
                        jobs = emptyList(), loading = false, errorMessage = null,
                    ),
                )
            }
            return
        }
        val key = JobsBox.key(scope, targetSession)
        _state.update { s -> s.copy(jobs = JobsReducer.beginLoad(s.jobs, scope, targetSession)) }
        try {
            val body = readCatalog { wire.jobsList(scope, targetSession) } ?: return
            val box = JobsBox.parse(body)
            if (box == null) {
                _state.update { s ->
                    if (s.jobs.wanted == key) s.copy(jobs = s.jobs.copy(loading = false, errorMessage = SessionStrings.jobsReplyNotBox())) else s
                }
                return
            }
            var note: String? = null
            _state.update { s ->
                val t = JobsReducer.applyAnswer(s.jobs, key, box)
                note = t.note
                s.copy(jobs = t.state)
            }
            note?.let { log.write("SYNC", it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            var note: String? = null
            _state.update { s ->
                val t = JobsReducer.applyFailure(s.jobs, key, e.bridgeCodeOrNull(), failureDetail(e))
                note = t.note
                s.copy(jobs = t.state)
            }
            note?.let { log.write("SYNC", it) }
        }
    }

    private fun applyJobsEvent(payload: JsonObject) {
        val box = JobsBox.parse(payload)
        if (box == null) {
            log.write("WARN", "jobs.changed with a payload that is not a jobs box")
            return
        }
        var note: String? = null
        _state.update { s ->
            val t = JobsReducer.applyEvent(s.jobs, box)
            note = t.note
            s.copy(jobs = t.state)
        }
        note?.let { log.write("EVENT", it) }
    }

    // ---------- Deep links ----------

    suspend fun handleDeepLink(raw: String): Boolean {
        val link = DeepLinkParser.parseOrNull(raw)
        if (link == null) {
            log.write("WARN", "ignored unparseable deep link")
            return false
        }
        handleDeepLink(link)
        return true
    }

    suspend fun handleDeepLink(link: DeepLink) {
        log.write("DEEP", "landing whale link route=" + link.routeName)
        _state.update { it.copy(pendingDeepLink = link) }
        when (link) {
            DeepLink.Root -> {
                _state.update { it.copy(focusedQuestionKey = null) }
                closeSelectedSession()
            }
            is DeepLink.Session -> {
                openSession(link.id)
                if (link.approvalId != null) _state.update { it.copy(focusedApprovalId = link.approvalId) }
                cards.refreshPendingQuestions("deep-link")
                cards.refreshPendingApprovals("deep-link")
            }
            is DeepLink.New -> {
                log.write("DEEP", "new link seeds UI create form from pendingDeepLink; no session created")
            }
            is DeepLink.Answer -> {
                openSession(link.sessionId)
                // openSession resets transient focus; restore it after opening an answer link.
                _state.update { it.copy(focusedQuestionKey = link.key) }
                cards.refreshPendingQuestions("deep-link")
            }
            is DeepLink.Send -> _state.update { it.copy(pendingShareDraftId = link.draft) }
            is DeepLink.Running -> {
                if (link.focus != null && _state.value.isLive) refreshSessions()
            }
        }
    }

    fun consumeDeepLink(): DeepLink? = _state.getAndUpdate { it.copy(pendingDeepLink = null) }.pendingDeepLink
    fun clearFocusedQuestion() { _state.update { it.copy(focusedQuestionKey = null) } }

    // ---------- Pairing & credentials (§4) ----------

    suspend fun pair(bootstrapToken: String, vault: DeviceCredentialVault, identity: DeviceIdentity): Boolean =
        pair(bootstrapToken, vault, DeviceIdentitySigner(identity))

    suspend fun pair(bootstrapToken: String, vault: DeviceCredentialVault, signer: SessionDeviceSigner): Boolean {
        val parsed = BootstrapToken.parse(bootstrapToken)
        if (parsed == null) {
            _state.update { it.copy(errorMessage = SessionStrings.INVALID_PAIRING_CODE) }
            return false
        }
        if (!_state.value.isLive) {
            _state.update { it.copy(errorMessage = SessionStrings.PAIRING_NEEDS_CONNECTION) }
            return false
        }
        return try {
            bridge.setPairingBootstrapToken(parsed.token)
            val begin = wire.pairBegin(parsed.token)
            val nonce = begin.string("nonce")?.takeIf { it.isNotEmpty() }
                ?: throw EnvelopeException.Malformed("pair.begin answered without a nonce")
            val nonceBytes = try {
                Base64.getUrlDecoder().decode(nonce)
            } catch (e: IllegalArgumentException) {
                throw EnvelopeException.Malformed("pair.begin nonce is not base64url")
            }
            val signature = signer.sign(nonceBytes)
            val urlEncoder = Base64.getUrlEncoder().withoutPadding()
            val devicePubKey = urlEncoder.encodeToString(signer.publicKeySPKI())
            val signatureB64 = urlEncoder.encodeToString(signature)
            val finish = wire.pairFinish(devicePubKey, signatureB64)
            val deviceToken = finish.string("deviceToken")?.takeIf { it.isNotEmpty() }
                ?: throw EnvelopeException.Malformed("pair.finish answered without a device token")
            val deviceId = finish.string("deviceId") ?: "unknown"
            try {
                vault.save(DeviceCredential(deviceToken, deviceId, signer.kindName))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                log.write("ERROR", "paired as " + deviceId + " but token was NOT persisted: " + (e.message ?: ""))
                _state.update { s -> s.copy(errorMessage = SessionStrings.PAIR_TOKEN_NOT_SAVED) }
                return false
            }
            _state.update { s ->
                s.copy(
                    paired = true, authBroken = false, credentialState = CredentialState.PRESENT,
                    deviceId = deviceId, signerKind = signer.kindName, errorMessage = null,
                )
            }
            log.write("PAIR", "pair.finish ok deviceId=" + deviceId + " signer=" + signer.kindName)
            // BridgeClient reads tokenProvider on next socket upgrade.
            bridge.setPairingBootstrapToken(null)
            bridge.reconnectNow("paired")
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            reportFailure(e, ProtocolV1.Method.PAIR_FINISH)
            false
        } finally {
            bridge.setPairingBootstrapToken(null)
        }
    }

    fun adoptStoredCredential(vault: DeviceCredentialVault, reconnect: Boolean = false) {
        val credential = try { vault.load()?.takeIf { it.deviceToken.isNotBlank() } } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
            log.write("ERROR", "credential read failed: " + (e.message ?: ""))
            null
        }
        _state.update { s ->
            s.copy(
                credentialState = if (credential == null) CredentialState.ABSENT else CredentialState.PRESENT,
                deviceId = credential?.deviceId,
                signerKind = credential?.signerKind,
                paired = if (credential == null) false else s.paired,
                authBroken = credential == null,
            )
        }
        if (reconnect) {
            if (credential == null) bridge.stop() else bridge.reconnectNow("credential-adopted")
        }
    }

    suspend fun unpair(vault: DeviceCredentialVault) {
        try { vault.clear() } catch (ce: CancellationException) { throw ce } catch (e: Exception) { log.write("WARN", "credential clear failed: " + (e.message ?: "")) }
        cards.clearAllCards()
        cards.flushCardWrites()
        cache?.let { store ->
            try { store.clearPendingOutbox() } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
                log.write("WARN", "outbox clear on unpair failed: " + (e.message ?: ""))
            }
        }
        outboxRemovedIds.clear()
        synchronized(rosterLock) { rosterToken = null }
        _state.update { s ->
            s.copy(
                paired = false, authBroken = true, credentialState = CredentialState.ABSENT,
                deviceId = null, signerKind = null, outbox = emptyList(),
            )
        }
        transcript.repaintOutboxRows(emptyList())
        bridge.stop()
        log.write("PAIR", "device token removed")
    }

    private sealed interface CommandRun {
        data object Ran : CommandRun
        data object NotACommand : CommandRun
        data class Refused(val report: String) : CommandRun
    }

    companion object {
        const val TOPIC_THREADS_KV_KEY = "WhaleTopicThreads"
        private const val ROSTER_SCOPE_KV_KEY = "WhaleRosterScope.v1"
        private const val KNOWN_WORKSPACES_KV_KEY = "WhaleKnownWorkspaces.v1"
        private const val WORKSPACE_NOT_FOUND_CODE = "workspace/not-found"
        private const val MAX_KNOWN_WORKSPACES = 120
        const val TITLE_PREFETCH_DISTANCE = 10
        private const val DRAFT_PERSIST_DEBOUNCE_MS = 200L

        fun createRequest(workspaceId: String?, cwd: String?, presetId: String?): JsonObject =
            createRequest(workspaceId, cwd, presetId, null)

        fun createRequest(workspaceId: String?, cwd: String?, presetId: String?, sessionId: String?): JsonObject =
            buildJsonObject {
                val ws = workspaceId?.trim().orEmpty()
                val path = cwd?.trim().orEmpty()
                val preset = presetId?.trim().orEmpty()
                val sid = sessionId?.trim().orEmpty()
                if (ws.isNotEmpty()) put("workspaceId", ws) else if (path.isNotEmpty()) put("cwd", path)
                if (preset.isNotEmpty()) put("agentPreset", preset)
                if (sid.isNotEmpty()) put("sessionId", sid)
            }

        fun createdSessionID(body: JsonObject): String? = body.string("sessionId")?.takeIf { it.isNotEmpty() }

        fun create(
            context: Context,
            client: BridgeClient,
            scope: CoroutineScope,
            log: EventLog = EventLog(),
            outboxTransientBackoffMillis: Long = 2_000L,
            ownsBridgeLifecycle: Boolean = false,
            storageNamespace: String? = null,
        ): SessionStore = create(
            context,
            BridgeClientSessionBridge(client),
            scope,
            log,
            outboxTransientBackoffMillis = outboxTransientBackoffMillis,
            ownsBridgeLifecycle = ownsBridgeLifecycle,
            storageNamespace = storageNamespace,
        )

        fun create(
            context: Context,
            bridge: SessionBridge,
            scope: CoroutineScope,
            log: EventLog = EventLog(),
            outboxTransientBackoffMillis: Long = 2_000L,
            ownsBridgeLifecycle: Boolean = false,
            storageNamespace: String? = null,
        ): SessionStore = SessionStore(
            bridge = bridge,
            scope = scope,
            cache = RoomSessionCache(SessionCacheDatabase.create(context, storageNamespace)),
            kv = SharedPreferencesKeyValueStore(context, storageNamespace?.let { "whale.session.kv.$it" } ?: "whale.session.kv"),
            log = log,
            outboxTransientBackoffMillis = outboxTransientBackoffMillis,
            ownsBridgeLifecycle = ownsBridgeLifecycle,
        )
    }
}
