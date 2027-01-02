package dev.dsh.whale.host

import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.ops.BridgeClientOpsTransport
import dev.dsh.whale.ops.HostReadiness
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.session.model.ApprovalListAnswer
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.Questions
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.RemoteSession
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject

/** A controllable foreground link for one non-active host. */
interface HostPoolLink {
    val transport: OpsTransport
    val credentialStamp: String get() = ""
    val hasPendingWrites: Boolean get() = false
    fun start()
    fun stop()
}

class BridgeClientPoolLink(
    val client: BridgeClient,
    override val credentialStamp: String = "",
) : HostPoolLink {
    override val transport: OpsTransport = BridgeClientOpsTransport(client)
    override val hasPendingWrites: Boolean get() = client.hasPendingWrites()
    override fun start() = client.start()
    override fun stop() = client.stop()
}

/**
 * Foreground-only pool for non-active paired hosts.
 * - Active host is never given a pool socket: main BridgeClient + main SessionStore stay authoritative.
 * - Entering background pauses auto-refresh only; pool sockets stay open on a best-effort basis (we never claim permanent
 *   background keepalive, and deliberately severing a last paired socket would trigger bridge approval abandonment).
 * - Every host has at most one pool link, bound to its own origin/token/candidates.
 */
class HostAggregationStore(
    private val scope: CoroutineScope,
    private val linkFactory: (PairedHost) -> HostPoolLink,
    private val policy: HostRefreshPolicy = HostRefreshPolicy(),
    private val onHostTag: (String, String) -> Unit = { _, _ -> },
    private val onLinksBecameLive: (String) -> Unit = {},
    private val onPoolEvent: (String, BridgeSignal.Event) -> Unit = { _, _ -> },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val loopTickMs: Long = 5_000L,
) {
    private class Entry(
        val host: PairedHost,
        val link: HostPoolLink,
        val credentialStamp: String,
    ) {
        var signalJob: Job? = null
        var linkJob: Job? = null
        var debounceJob: Job? = null
        var lastAttemptAtMs: Long? = null
        var lastEventRefreshAtMs: Long? = null
        var tagRead: Boolean = false
        var started: Boolean = false
        var wasLive: Boolean = false
        val refreshMutex = Mutex()

        fun cancelJobs() {
            signalJob?.cancel(); signalJob = null
            linkJob?.cancel(); linkJob = null
            debounceJob?.cancel(); debounceJob = null
        }
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val _summaries = MutableStateFlow<Map<String, HostAggregateSummary>>(emptyMap())
    val summaries: StateFlow<Map<String, HostAggregateSummary>> = _summaries.asStateFlow()

    @Volatile private var foreground: Boolean = true
    @Volatile private var closed: Boolean = false
    private var loopJob: Job? = null

    fun summaryFor(hostId: String): HostAggregateSummary? = _summaries.value[hostId]
    fun poolTransport(hostId: String): OpsTransport? = synchronized(lock) { entries[hostId]?.link?.transport }
    fun isForeground(): Boolean = foreground

    fun start() {
        synchronized(lock) {
            if (closed || loopJob?.isActive == true) return
            for (entry in entries.values) if (!entry.started && foreground) startEntryLocked(entry)
            loopJob = scope.launch {
                while (isActive) {
                    delay(loopTickMs)
                    if (!isActive || closed) break
                    if (foreground) refreshAll(manual = false)
                }
            }
        }
    }

    fun setForeground(value: Boolean) {
        synchronized(lock) {
            if (closed || foreground == value) return
            foreground = value
            if (!value) {
                // Pause periodic and debounced refresh; keep pool sockets open best-effort so the bridge
                // does not see pairedClients drop to 0 (which would abandon open approvals).
                loopJob?.cancel(); loopJob = null
                for (entry in entries.values) entry.debounceJob?.cancel()
            } else {
                for (entry in entries.values) if (!entry.started) startEntryLocked(entry)
            }
        }
        if (value) {
            start()
            scope.launch { refreshAll(manual = true) }
        }
    }

    /** Aligns pool entries with saved hosts minus activeHostId. Retires removed/re-credentialed links synchronously. */
    fun sync(
        hosts: List<PairedHost>,
        activeHostId: String?,
        credentialStamps: Map<String, String> = emptyMap(),
    ) {
        val desired = hosts.filter { it.id != activeHostId }.associateBy { it.id }
        val toRetire = mutableListOf<Entry>()
        val toCreate = mutableListOf<PairedHost>()
        synchronized(lock) {
            if (closed) return
            val existingIds = entries.keys.toList()
            for (id in existingIds) {
                val entry = entries[id] ?: continue
                val target = desired[id]
                val stampMismatch = target != null && entry.credentialStamp != (credentialStamps[id] ?: "")
                if (target == null || stampMismatch) {
                    entries.remove(id)
                    toRetire += entry
                }
            }
            for ((id, host) in desired) if (id !in entries) toCreate += host
        }
        for (entry in toRetire) retireEntry(entry)
        if (toRetire.isNotEmpty()) {
            val removedIds = toRetire.map { it.host.id }.toSet()
            _summaries.value = _summaries.value.filterKeys { it !in removedIds }
        }
        for (host in toCreate.sortedBy { it.id }) {
            val link = try {
                linkFactory(host)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateSummary(host.id) {
                    (it ?: HostAggregateSummary(host.id, false, "unavailable"))
                        .copy(isLive = false, linkWord = "unavailable", failureText = "Link creation failed", lastUpdatedAtMs = nowMs())
                }
                continue
            }
            val entry = Entry(host, link, credentialStamps[host.id] ?: "")
            val shouldStart = synchronized(lock) {
                if (closed || host.id == activeHostId || host.id in entries) false
                else { entries[host.id] = entry; true }
            }
            if (!shouldStart) {
                runCatching { link.stop() }
                continue
            }
            _summaries.value = _summaries.value + (host.id to HostAggregateSummary(
                hostId = host.id, isLive = false, linkWord = if (foreground) "connecting" else "paused",
                lastUpdatedAtMs = nowMs(),
            ))
            if (foreground) {
                synchronized(lock) { startEntryLocked(entry) }
            }
        }
        start()
    }

    fun removeHost(hostId: String) {
        val entry = synchronized(lock) { entries.remove(hostId) }
        if (entry != null) retireEntry(entry)
        _summaries.value = _summaries.value - hostId
    }

    fun hasPendingWritesFor(hostId: String): Boolean = synchronized(lock) {
        entries[hostId]?.link?.hasPendingWrites == true
    }

    /** Retires target pool socket before main socket connects so there is never two sockets to one host. */
    fun retirePoolForHost(hostId: String) = removeHost(hostId)

    private fun startEntryLocked(entry: Entry) {
        if (entry.started || closed || !foreground) return
        entry.started = true
        runCatching { entry.link.start() }
        entry.linkJob = scope.launch {
            entry.link.transport.link.collect { state -> onLinkState(entry, state) }
        }
        entry.signalJob = scope.launch {
            entry.link.transport.signals.collect { signal -> onSignal(entry, signal) }
        }
        val linkNow = entry.link.transport.link.value
        if (linkNow is LinkState.Live && linkNow.paired) {
            scope.launch { refreshEntry(entry, manual = true) }
        }
    }

    private fun retireEntry(entry: Entry) {
        entry.cancelJobs()
        runCatching { entry.link.stop() }
        entry.started = false
        entry.wasLive = false
    }

    private fun onLinkState(entry: Entry, state: LinkState) {
        val live = state is LinkState.Live && state.paired
        val becameLive = synchronized(lock) {
            val was = entry.wasLive
            entry.wasLive = live
            !was && live && foreground && !closed
        }
        updateSummary(entry.host.id) { previous ->
            val base = previous ?: HostAggregateSummary(entry.host.id, live, linkWord(state))
            base.copy(
                isLive = live,
                linkWord = linkWord(state),
                approvals = if (live) base.approvals else emptyList(),
                questions = if (live) base.questions else emptyList(),
                failureText = if (live) null else base.failureText,
            )
        }
        if (becameLive) {
            onLinksBecameLive(entry.host.id)
            scope.launch { refreshEntry(entry, manual = true) }
        }
    }

    private fun onSignal(entry: Entry, signal: BridgeSignal) {
        if (signal !is BridgeSignal.Event) {
            if (signal is BridgeSignal.Gap) scheduleEventRefresh(entry)
            return
        }
        if (!closed) onPoolEvent(entry.host.id, signal)
        if (signal.topic == ProtocolV1.Topic.APPROVAL_REQUEST) {
            val obj = signal.payload as? JsonObject
            val id = obj?.string("id")
            if (obj?.string("state") == "settled" && id != null) {
                updateSummary(entry.host.id) { previous -> previous?.copy(approvals = previous.approvals.filterNot { it.approvalId == id }) }
            }
        }
        if (signal.topic in REFRESH_TOPICS || signal.topic == OpsMethod.JOBS_LIST) scheduleEventRefresh(entry)
    }

    private fun scheduleEventRefresh(entry: Entry) {
        synchronized(lock) {
            if (closed || entry.debounceJob?.isActive == true) return
            entry.debounceJob = scope.launch {
                delay(EVENT_DEBOUNCE_MS)
                val now = nowMs()
                if (!shouldRefreshEvent(entry.host.id, now)) return@launch
                refreshEntry(entry, manual = true)
            }
        }
    }

    private fun shouldRefreshEvent(hostId: String, now: Long): Boolean {
        val entry = synchronized(lock) { entries[hostId] } ?: return false
        if (!policy.shouldRefreshForEvent(now, entry.lastEventRefreshAtMs)) return false
        entry.lastEventRefreshAtMs = now
        return !closed
    }

    suspend fun refresh(hostId: String, manual: Boolean = true) {
        val entry = synchronized(lock) { entries[hostId] } ?: return
        refreshEntry(entry, manual)
    }

    suspend fun refreshAll(manual: Boolean) {
        val ids = synchronized(lock) { entries.keys.sorted() }
        for (id in ids) {
            if (!currentCoroutineContext().isActive) return
            refresh(id, manual)
        }
    }

    private suspend fun refreshEntry(entry: Entry, manual: Boolean) {
        if (closed || (!foreground && !manual)) return
        if (!entry.refreshMutex.tryLock()) return
        try {
            val lastAttempt = entry.lastAttemptAtMs
            if (!manual && !policy.shouldAutoRefresh(nowMs(), lastAttempt)) return
            entry.lastAttemptAtMs = nowMs()
            performRefresh(entry)
        } catch (e: CancellationException) {
            throw e
        } finally {
            entry.refreshMutex.unlock()
        }
    }

    private suspend fun performRefresh(entry: Entry) {
        val transport = entry.link.transport
        val linkNow = transport.link.value
        val live = linkNow is LinkState.Live && linkNow.paired
        if (!live) {
            onLinkState(entry, linkNow)
            return
        }
        val hostId = entry.host.id
        val caps = transport.capabilities.value
        fun capOk(cap: String): Boolean = caps.isEmpty() || cap in caps

        val sessions: List<RemoteSession>? = try {
            RemoteSession.list(transport.request(ProtocolV1.Method.SESSION_LIST, emptyPayload()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val code = OpsErrorInfo.from(e).code
            updateSummary(hostId) { previous ->
                (previous ?: HostAggregateSummary(hostId, true, "live")).copy(
                    isLive = true, linkWord = "live",
                    failureText = "session.list failed (${code ?: "error"})", lastUpdatedAtMs = nowMs(),
                )
            }
            null
        }
        if (sessions == null) return

        var approvals: List<ApprovalPrompt>? = null
        if (capOk(ProtocolV1.Capability.APPROVALS_QUERY)) {
            try {
                val page = ApprovalListAnswer.parse(transport.request(ProtocolV1.Method.APPROVAL_LIST, emptyPayload()))
                if (page != null && page.isUsableForReconciliation) approvals = page.rows
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                approvals = null
            }
        } else approvals = emptyList()

        var questions: List<QuestionRequest>? = null
        if (capOk(ProtocolV1.Capability.QUESTION_LIST)) {
            try {
                val list = Questions.parseList(transport.request(ProtocolV1.Method.QUESTION_LIST, Questions.listRequest))
                if (list != null && list.complete) questions = list.rows.map { it.request }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                questions = null
            }
        } else questions = emptyList()

        var jobs: List<JobView>? = null
        if (capOk(ProtocolV1.Capability.JOBS)) {
            try {
                val body = transport.request(ProtocolV1.Method.JOBS_LIST, emptyPayload())
                jobs = body.array("jobs")?.mapNotNull { (it as? JsonObject)?.let(JobView::parse) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                jobs = null
            }
        } else jobs = emptyList()

        var discoveredTag: String? = null
        if (!entry.tagRead && capOk(OpsCapability.HOST_OPS)) {
            try {
                val body = transport.request(OpsMethod.HOST_READINESS, JsonObject(emptyMap()))
                if (body.obj("domains") != null || body.string("hostTag") != null) {
                    val readiness = HostReadiness.parse(body)
                    entry.tagRead = true
                    discoveredTag = readiness.hostTag?.takeIf { it.isNotBlank() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Old host without readiness or transient failure: keep other summary fields.
            }
        }
        if (discoveredTag != null) onHostTag(hostId, discoveredTag)

        val previous = summaryFor(hostId)
        val finalTag = discoveredTag ?: previous?.hostTag
        updateSummary(hostId) {
            HostAggregateSummary.build(
                hostId = hostId,
                isLive = true,
                linkWord = "live",
                rawSessions = sessions,
                rawApprovals = approvals ?: previousApprovals(previous),
                rawQuestions = questions ?: previousQuestions(previous),
                rawJobs = jobs ?: previousFailedJobs(previous),
                hostTag = finalTag,
                lastUpdatedAtMs = nowMs(),
                failureText = null,
            )
        }
    }

    suspend fun liveTransportFor(hostId: String, timeoutMs: Long = 0L): OpsTransport? {
        val transport = synchronized(lock) { entries[hostId]?.link?.transport } ?: return null
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            val link = transport.link.value
            if (link is LinkState.Live && link.paired) return transport
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L || closed) return null
            delay(minOf(120L, remaining))
        }
    }

    fun close() {
        val held = synchronized(lock) {
            if (closed) return
            closed = true
            loopJob?.cancel(); loopJob = null
            val list = entries.values.toList()
            entries.clear()
            list
        }
        for (entry in held) retireEntry(entry)
        _summaries.value = emptyMap()
    }

    private fun updateSummary(hostId: String, transform: (HostAggregateSummary?) -> HostAggregateSummary?) {
        synchronized(lock) {
            val current = _summaries.value
            val next = transform(current[hostId]) ?: current[hostId]
            if (next != null) _summaries.value = current + (hostId to next)
        }
    }

    private fun linkWord(state: LinkState): String = when (state) {
        LinkState.Idle -> "idle"
        LinkState.Connecting -> "connecting"
        is LinkState.Live -> if (state.paired) "live" else "unpaired"
        is LinkState.Retrying -> "retrying"
        is LinkState.Failed -> "failed"
        LinkState.Closed -> "closed"
    }

    private fun previousApprovals(summary: HostAggregateSummary?): List<ApprovalPrompt> =
        summary?.approvals.orEmpty().map {
            ApprovalPrompt(it.approvalId, it.sessionId, it.summary, it.toolName, createdAt = it.createdAt)
        }

    private fun previousQuestions(summary: HostAggregateSummary?): List<QuestionRequest> =
        summary?.questions.orEmpty().map {
            val callId = it.key.substringAfter('/', "")
            QuestionRequest(
                sessionID = it.sessionId, callID = callId, state = QuestionRequest.STATE_OPEN,
                questions = listOf(RemoteQuestion(id = it.questionId, question = it.title)),
            )
        }

    private fun previousFailedJobs(summary: HostAggregateSummary?): List<JobView> =
        summary?.failedJobs.orEmpty().map {
            JobView(id = it.jobId, kind = "job", label = it.label, status = JobStatus.Failed, ownerSessionID = it.sessionId, finishedAt = it.finishedAt)
        }

    companion object {
        const val EVENT_DEBOUNCE_MS = 1_500L
        private val REFRESH_TOPICS = setOf(
            ProtocolV1.Topic.SESSION_DELTA,
            ProtocolV1.Topic.APPROVAL_REQUEST,
            ProtocolV1.Topic.QUESTION_REQUEST,
            ProtocolV1.Topic.JOBS_CHANGED,
        )
    }
}
