package dev.dsh.whale.session.store

import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.string
import dev.dsh.whale.session.cache.CachedTranscript
import dev.dsh.whale.session.cache.SessionCacheStore
import dev.dsh.whale.session.model.CachedPrefix
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.EarlierHistory
import dev.dsh.whale.session.model.HistoryExplanation
import dev.dsh.whale.session.model.HistoryMethod
import dev.dsh.whale.session.model.HistoryPager
import dev.dsh.whale.session.model.HistoryPagerStart
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.SessionDelta
import dev.dsh.whale.session.model.SessionHistory
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.SnapshotCursor
import dev.dsh.whale.session.model.SnapshotMerge
import dev.dsh.whale.session.model.SnapshotRenderer
import dev.dsh.whale.session.model.SubagentThreads
import dev.dsh.whale.session.model.TaskMessage
import dev.dsh.whale.session.model.TranscriptGap
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.TranscriptStream
import dev.dsh.whale.session.model.TurnCursor
import dev.dsh.whale.session.model.UsageTotals
import dev.dsh.whale.session.model.UserMessageDelta
import dev.dsh.whale.session.model.UserMessageLedger
import dev.dsh.whale.session.wire.SessionWireApi
import dev.dsh.whale.session.wire.bridgeCodeOrNull
import dev.dsh.whale.session.wire.bridgeFailureOrNull
import dev.dsh.whale.session.wire.failureDetail
import dev.dsh.whale.session.wire.isUnknownMethodFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Per-open-session transcript machine: streaming cadence buffer, turn cursor, echo ledger,
 * baseline replacement / snapshot.since, deep & legacy history pager, and subagent threads.
 * Never holds [lock] across a suspension point; all wire calls happen outside it.
 */
internal class TranscriptController(
    private val wire: SessionWireApi,
    private val cache: SessionCacheStore?,
    private val log: EventLog,
    private val scope: CoroutineScope,
    private val readState: () -> SessionState,
    private val updateState: ((SessionState) -> SessionState) -> Unit,
    private val nowMillis: () -> Long,
    private val baselineRetryDelaysMillis: List<Long> = listOf(400L, 1200L),
    private val streamBatching: Boolean = true,
    private val isLinkLive: () -> Boolean,
    private val onReconciled: suspend () -> Unit,
    private val onTurnEnded: (sessionId: String) -> Unit,
    private val onOutboxEntryClaimed: (String) -> Unit = {},
) {
    private val lock = Any()

    private data class HeldBaseline(val seq: Long, val marker: String?)

    private val turnCursor = TurnCursor()
    private val userMessages = UserMessageLedger()
    private val unconfirmedRequestIds = LinkedHashSet<String>()
    private val claimedOutboxIds = ArrayList<String>()
    private var streamBuffer = ArrayList<dev.dsh.whale.session.model.StreamIncrement>()
    private var streamJob: Job? = null

    private var pager = HistoryPager.initial(null, false)
    private var historyCheck: Job? = null
    private var historySessionId: String? = null
    private var historyRequest = 0L
    private var heldBaseline: HeldBaseline? = null
    private var paintedPrefix: List<TranscriptItem> = emptyList()
    private var lastCachedRowCount = -1
    private var lastCachedSeq = -1L
    private var titleReaskedAtTurnEnd: String? = null
    private val legacyHistorySessions = HashSet<String>()
    private var inFlightLoadCount = 0
    private var preparingOpen = false
    private var automaticLoadEpoch: Long? = null
    private var socketEpoch = 0L
    private var snapshotGenCounter = 0L
    private var latestSnapshotGen = 0L

    private val threadJobs = HashMap<String, Job>()
    private val cacheChainLock = Any()
    private var lastCacheWrite: Job? = null
    private val recentTranscriptLimit = 4
    private val recentTranscripts = object : LinkedHashMap<String, CachedTranscript>(recentTranscriptLimit, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedTranscript>?): Boolean =
            size > recentTranscriptLimit
    }

    private val continuableBaselineLocked: HeldBaseline?
        get() {
            val held = heldBaseline ?: return null
            val marker = held.marker ?: return null
            // Older caches could anchor on an uncommitted live row. Repair those with a whole snapshot.
            return held.takeIf { readState().transcript.any { it.id == marker && it.seq != null } }
        }

    fun cancelBackgroundJobs() {
        synchronized(lock) {
            socketEpoch += 1L
            inFlightLoadCount = 0
            latestSnapshotGen = snapshotGenCounter
            cancelHistoryCheckLocked()
            streamJob?.cancel()
            streamJob = null
            landStreamBufferLocked("store-stop")
            for ((_, job) in threadJobs) job.cancel()
            threadJobs.clear()
            updateState { it.copy(aligning = false) }
        }
    }

    fun onLinkDown() {
        synchronized(lock) {
            socketEpoch += 1L
            inFlightLoadCount = 0
            if (pager.inFlight) pager = pager.fail()
            cancelHistoryCheckLocked()
            streamJob?.cancel()
            streamJob = null
            landStreamBufferLocked("link-down")
            val settled = TranscriptStream.settleStreamingRows(readState().transcript)
            for ((_, job) in threadJobs) job.cancel()
            threadJobs.clear()
            updateState { s ->
                s.copy(
                    transcript = settled,
                    aligning = false,
                    loadingOlderHistory = false,
                    olderHistoryNote = null,
                    threads = s.threads,
                    toolImages = dev.dsh.whale.session.model.ToolImageBook.onLinkDown(s.toolImages),
                )
            }
        }
    }

    fun resetForNewSession(sessionId: String) {
        synchronized(lock) {
            preparingOpen = true
            automaticLoadEpoch = null
            for ((_, job) in threadJobs) job.cancel()
            threadJobs.clear()
            streamJob?.cancel()
            streamJob = null
            streamBuffer.clear()
            cancelHistoryCheckLocked()
            pager = HistoryPager.initial(null, false, HistoryMethod.DEEP)
            historyRequest++
            historySessionId = sessionId
            heldBaseline = null
            unconfirmedRequestIds.clear()
            claimedOutboxIds.clear()
            paintedPrefix = emptyList()
            lastCachedRowCount = -1
            lastCachedSeq = -1L
            titleReaskedAtTurnEnd = null
            turnCursor.turn = null
            turnCursor.insideTurn = false
            userMessages.reset()
            updateState { s ->
                s.copy(
                    selectedSessionId = sessionId,
                    transcript = emptyList(),
                    transcriptUsage = UsageTotals(),
                    usage = UsageTotals(),
                    queuedBehindTurn = emptyList(),
                    turnRunning = false,
                    busy = false,
                    aligning = false,
                    historyStatus = HistoryStatus.LOADING,
                    historyExplanation = null,
                    snapshotErrorCode = null,
                    transcriptGap = null,
                    emptyByDesign = false,
                    olderHistoryNote = null,
                    canLoadOlderHistory = false,
                    loadingOlderHistory = false,
                    loadingEntireHistory = false,
                    historyPrepend = 0L,
                    historyAnchorId = null,
                    threads = SubagentThreads(),
                    threadNotices = emptyMap(),
                    lastAlignedSeq = 0L,
                    permissions = null,
                    permissionSupport = ComposerSupport.Unknown,
                    models = null,
                    modelSupport = ComposerSupport.Unknown,
                    effortSaveSupport = ComposerSupport.Unknown,
                    usageContext = null,
                    usageBalance = null,
                    usageStats = null,
                    usageDetailLoading = false,
                    commands = null,
                    commandFailure = null,
                )
            }
        }
    }

    fun closeSession(sessionId: String) {
        synchronized(lock) {
            if (readState().selectedSessionId != sessionId) return
            // Keep the newest in-memory rows across a back-to-roster navigation, and make sure the
            // disk copy includes tokens that were still waiting in the stream cadence buffer.
            landStreamBufferLocked("close")
            persistCacheLocked(sessionId, readState().lastAlignedSeq, heldBaseline?.marker, force = true)
            for ((_, job) in threadJobs) job.cancel()
            threadJobs.clear()
            streamJob?.cancel()
            streamJob = null
            streamBuffer.clear()
            cancelHistoryCheckLocked()
            pager = HistoryPager.initial(null, false)
            historySessionId = null
            heldBaseline = null
            paintedPrefix = emptyList()
            turnCursor.turn = null
            turnCursor.insideTurn = false
            userMessages.reset()
            updateState { s ->
                s.copy(
                    selectedSessionId = null,
                    transcript = emptyList(),
                    transcriptUsage = UsageTotals(),
                    usage = UsageTotals(),
                    queuedBehindTurn = emptyList(),
                    turnRunning = false,
                    busy = false,
                    aligning = false,
                    historyStatus = HistoryStatus.LOADING,
                    historyExplanation = null,
                    snapshotErrorCode = null,
                    transcriptGap = null,
                    emptyByDesign = false,
                    olderHistoryNote = null,
                    canLoadOlderHistory = false,
                    loadingOlderHistory = false,
                    loadingEntireHistory = false,
                    threads = SubagentThreads(),
                    threadNotices = emptyMap(),
                    permissions = null,
                    permissionSupport = ComposerSupport.Unknown,
                    models = null,
                    modelSupport = ComposerSupport.Unknown,
                    effortSaveSupport = ComposerSupport.Unknown,
                    usageContext = null,
                    usageBalance = null,
                    usageStats = null,
                    commands = null,
                    commandFailure = null,
                )
            }
        }
    }

    fun canReaskTitleAtTurnEnd(sessionId: String): Boolean = synchronized(lock) {
        if (titleReaskedAtTurnEnd == sessionId) false else {
            titleReaskedAtTurnEnd = sessionId
            true
        }
    }

    fun resetTitleReasked() { synchronized(lock) { titleReaskedAtTurnEnd = null } }

    suspend fun paintCachedTranscript(sessionId: String): Boolean {
        val cached = synchronized(lock) { recentTranscripts[sessionId] } ?: run {
            val store = cache ?: return false
            try { store.loadTranscript(sessionId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
        if (cached == null || cached.items.isEmpty()) return false
        var painted = false
        synchronized(lock) {
            if (readState().selectedSessionId != sessionId) return false
            // A disk read may have raced with a newer snapshot write; never paint the stale copy
            // over the already retained one.
            val newest = recentTranscripts[sessionId] ?: cached
            recentTranscripts[sessionId] = newest
            paintedPrefix = newest.items
            heldBaseline = HeldBaseline(newest.lastSeq, newest.marker)
            turnCursor.rebase(newest.items.mapNotNull { it.turn }.maxOrNull())
            updateState { s ->
                s.copy(
                    transcript = newest.items,
                    transcriptUsage = UsageTotals.foldedFrom(newest.items),
                    lastAlignedSeq = newest.lastSeq,
                    historyStatus = HistoryStatus.READY,
                )
            }
            painted = true
            log.write("CACHE", "painted " + newest.items.size + " rows seq=" + newest.lastSeq)
        }
        return painted
    }

    fun foldSessionDelta(seq: Long, payload: JsonObject) {
        val sessionId = payload.string("sessionId")
        val state = readState()
        if (sessionId == null || sessionId != state.selectedSessionId) {
            // High-volume foreign session deltas are routine when subscribed to lineage siblings; never log-flood them.
            return
        }
        val kind = payload.string("kind") ?: ""
        val delta = SessionDelta.parse(kind, payload)
        if (delta !is SessionDelta.Text && delta !is SessionDelta.Reasoning) flushStream("delta-" + kind)
        var turnEndedSession: String? = null
        synchronized(lock) {
            val current = readState()
            if (sessionId != current.selectedSessionId) return
            var rows = current.transcript
            when (delta) {
                is SessionDelta.Text -> {
                    turnCursor.liveActivity()
                    if (delta.text.isNotEmpty()) {
                        if (streamBatching) {
                            bufferStreamingLocked(TranscriptItem.Kind.ASSISTANT, delta.text, turnCursor.turn)
                        } else {
                            rows = TranscriptStream.appendStreaming(rows, TranscriptItem.Kind.ASSISTANT, delta.text, turnCursor.turn)
                            updateState { s -> s.copy(transcript = rows) }
                        }
                    }
                }
                is SessionDelta.Reasoning -> {
                    turnCursor.liveActivity()
                    if (delta.text.isNotEmpty()) {
                        if (streamBatching) {
                            bufferStreamingLocked(TranscriptItem.Kind.REASONING, delta.text, turnCursor.turn)
                        } else {
                            rows = TranscriptStream.appendStreaming(rows, TranscriptItem.Kind.REASONING, delta.text, turnCursor.turn)
                            updateState { s -> s.copy(transcript = rows) }
                        }
                    }
                }
                is SessionDelta.ToolCall -> {
                    turnCursor.liveActivity()
                    rows = TranscriptStream.applyToolCallDelta(rows, delta.callId, delta.name, delta.argumentsDelta, turnCursor.turn)
                    updateState { s -> s.copy(transcript = rows) }
                }
                is SessionDelta.ToolResult -> {
                    turnCursor.liveActivity()
                    rows = TranscriptStream.applyToolResultDelta(rows, delta.callId, delta.output, delta.isError, delta.meta, turnCursor.turn)
                    val nextThreads = if (delta.isError) current.threads.failed(delta.callId) else current.threads
                    updateState { s -> s.copy(transcript = rows, threads = nextThreads) }
                }
                is SessionDelta.UserMessage -> applyUserMessageLocked(seq, delta.message)
                is SessionDelta.Subagent -> {
                    val next = current.threads.catalog(delta.spawn.childId, delta.spawn.callId, delta.spawn.label, delta.spawn.mode, seq = seq)
                    updateState { s -> s.copy(threads = next) }
                }
                is SessionDelta.Usage -> {
                    turnCursor.fold(delta.update.turn)
                    updateState { s -> s.copy(usage = s.usage.fold(delta.update)) }
                }
                is SessionDelta.TurnEnd -> {
                    turnCursor.turnEnded()
                    val queued = current.queuedBehindTurn
                    val settled = rows + queued
                    rows = TranscriptStream.settleStreamingRows(settled)
                    updateState { s ->
                        s.afterTurnEnd(sessionId, queued.isNotEmpty()).copy(transcript = rows, queuedBehindTurn = emptyList())
                    }
                    persistCacheLocked(sessionId, readState().lastAlignedSeq, heldBaseline?.marker)
                    turnEndedSession = sessionId
                    log.write("EVENT", "turn-end seq=" + seq + " reason=" + delta.reason)
                }
                is SessionDelta.Unhandled -> log.write("EVENT", "ignored session.delta kind=" + delta.kind + " at seq=" + seq)
            }
        }
        val claimed = synchronized(lock) {
            val copy = claimedOutboxIds.toList()
            claimedOutboxIds.clear()
            copy
        }
        claimed.forEach(onOutboxEntryClaimed)
        turnEndedSession?.let { onTurnEnded(it) }
    }

    private fun applyUserMessageLocked(eventSeq: Long, message: UserMessageDelta) {
        val current = readState()
        if (current.queueItems.isNotEmpty()) {
            updateState { s ->
                s.copy(queueItems = s.queueItems.filterNot { item ->
                    item.itemId == message.messageId || (!item.rpcId.isNullOrEmpty() && item.rpcId == message.optimisticId)
                })
            }
        }
        var threads = current.threads
        val actor = message.actor
        if (actor != null && actor.sessionId != null && actor.kind == dev.dsh.whale.session.model.MessageActor.Kind.AGENT) {
            threads = if (actor.isSettleNotice) threads.settle(actor.sessionId, eventSeq, message.text)
            else threads.reply(actor.sessionId, eventSeq, message.text, actor)
        }
        if (actor != null && actor.kind == dev.dsh.whale.session.model.MessageActor.Kind.AGENT && actor.sessionId == null && actor.isSettleNotice) {
            threads = threads.settleUnattributed(eventSeq, message.text)
        }
        val task = TaskMessage.inbound(message.actor, null, message.text)
        if (task != null) {
            val updated = TranscriptStream.appendTaskMessage(current.transcript, task, message.text, turn = turnCursor.turn).first
            updateState { s -> s.copy(transcript = updated, threads = threads) }
            return
        }
        if (message.isEmpty) {
            if (threads != current.threads) updateState { s -> s.copy(threads = threads) }
            return
        }
        // Prefer exact requestId == optimisticId claiming over text heuristics: identical repeated
        // prompts and accepted-before-echo reconnects must not attach the echo to the wrong bubble.
        if (!message.optimisticId.isNullOrEmpty()) {
            val tIdx = current.transcript.indexOfFirst { it.kind == TranscriptItem.Kind.USER && it.requestId == message.optimisticId }
            val qIdx = current.queuedBehindTurn.indexOfFirst { it.kind == TranscriptItem.Kind.USER && it.requestId == message.optimisticId }
            if (tIdx >= 0 || qIdx >= 0) {
                userMessages.recordMessageId(message.messageId)
                val baseRow = if (tIdx >= 0) current.transcript[tIdx] else current.queuedBehindTurn[qIdx]
                userMessages.cancelEcho(baseRow.text)
                unconfirmedRequestIds.remove(baseRow.requestId)
                baseRow.outboxEntryId?.let { if (it !in claimedOutboxIds) claimedOutboxIds.add(it) }
                val landed = baseRow.copy(
                    attachments = message.attachments.ifEmpty { baseRow.attachments },
                    fileAttachments = message.files.ifEmpty { baseRow.fileAttachments },
                    delivery = null,
                    deliveryFailure = null,
                    isError = false,
                    outboxEntryId = null,
                    messageId = message.messageId ?: baseRow.messageId,
                    turn = if (baseRow.turn != null) baseRow.turn else turnCursor.liveUserMessage(),
                    sourceKind = message.actor?.sourceKind ?: baseRow.sourceKind ?: "user",
                )
                val rows = current.transcript.toMutableList()
                if (tIdx >= 0) rows[tIdx] = landed else rows.add(landed)
                val q = if (qIdx >= 0) current.queuedBehindTurn.filterIndexed { i, _ -> i != qIdx } else current.queuedBehindTurn
                updateState { s -> s.copy(transcript = TranscriptStream.settleStreamingRows(rows), queuedBehindTurn = q, threads = threads) }
                return
            }
        }
        val verdict = userMessages.decide(message.messageId, message.text)
        if (verdict != UserMessageLedger.Verdict.DUPLICATE) {
            val qIdx = current.queuedBehindTurn.indexOfLast { it.kind == TranscriptItem.Kind.USER && it.text == message.text }
            if (qIdx >= 0) {
                val q = current.queuedBehindTurn.toMutableList()
                val waiting = q.removeAt(qIdx)
                waiting.outboxEntryId?.let { if (it !in claimedOutboxIds) claimedOutboxIds.add(it) }
                unconfirmedRequestIds.remove(waiting.requestId)
                val landed = waiting.copy(
                    attachments = message.attachments.ifEmpty { waiting.attachments },
                    fileAttachments = message.files.ifEmpty { waiting.fileAttachments },
                    delivery = null,
                    deliveryFailure = null,
                    isError = false,
                    outboxEntryId = null,
                    messageId = message.messageId ?: waiting.messageId,
                    turn = turnCursor.liveUserMessage(),
                    sourceKind = message.actor?.sourceKind ?: waiting.sourceKind ?: "user",
                )
                val rows = TranscriptStream.settleStreamingRows(current.transcript) + landed
                updateState { s -> s.copy(transcript = rows, queuedBehindTurn = q, threads = threads) }
                return
            }
            val idx = current.transcript.indexOfFirst { isQueuedRow(it, message.text) }
            if (idx >= 0) {
                val rows = current.transcript.toMutableList()
                unconfirmedRequestIds.remove(rows[idx].requestId)
                rows[idx].outboxEntryId?.let { if (it !in claimedOutboxIds) claimedOutboxIds.add(it) }
                rows[idx] = rows[idx].copy(
                    attachments = message.attachments.ifEmpty { null },
                    fileAttachments = message.files.ifEmpty { rows[idx].fileAttachments },
                    messageId = message.messageId ?: rows[idx].messageId,
                    delivery = null, deliveryFailure = null, isError = false, outboxEntryId = null,
                )
                updateState { s -> s.copy(transcript = rows, threads = threads) }
                return
            }
        }
        when (verdict) {
            UserMessageLedger.Verdict.DUPLICATE -> {
                updateState { s -> if (threads != s.threads) s.copy(threads = threads) else s }
            }
            UserMessageLedger.Verdict.ECHO -> {
                val idx = current.transcript.indexOfLast { it.kind == TranscriptItem.Kind.USER && it.text == message.text }
                if (idx >= 0) {
                    val rows = current.transcript.toMutableList()
                    unconfirmedRequestIds.remove(rows[idx].requestId)
                    rows[idx] = rows[idx].copy(
                        attachments = message.attachments.ifEmpty { null },
                        fileAttachments = message.files.ifEmpty { rows[idx].fileAttachments },
                        messageId = message.messageId ?: rows[idx].messageId,
                    )
                    updateState { s -> s.copy(transcript = rows, threads = threads) }
                } else {
                    val rows = TranscriptStream.appendUserMessage(
                        current.transcript, message.text, message.attachments,
                        fromPerson = message.actor == null || message.actor.kind == dev.dsh.whale.session.model.MessageActor.Kind.HUMAN,
                        sourceKind = message.actor?.sourceKind ?: "user",
                        turn = turnCursor.liveUserMessage(),
                        messageId = message.messageId,
                        files = message.files,
                    )
                    updateState { s -> s.copy(transcript = rows, threads = threads) }
                }
            }
            UserMessageLedger.Verdict.APPEND -> {
                val turn = turnCursor.liveUserMessage()
                val rows = TranscriptStream.appendUserMessage(
                    current.transcript, message.text, message.attachments,
                    fromPerson = message.actor == null || message.actor.kind == dev.dsh.whale.session.model.MessageActor.Kind.HUMAN,
                    sourceKind = message.actor?.sourceKind ?: "user",
                    turn = turn,
                    messageId = message.messageId,
                    files = message.files,
                )
                updateState { s -> s.copy(transcript = rows, threads = threads) }
            }
        }
    }

    private fun bufferStreamingLocked(kind: TranscriptItem.Kind, text: String, turn: Int?) {
        streamBuffer.add(dev.dsh.whale.session.model.StreamIncrement(kind, text, turn))
        if (streamJob?.isActive == true) return
        val chars = streamBuffer.sumOf { it.text.length }
        val ms = when {
            chars <= 2_000L -> 16L
            chars <= 20_000L -> 33L
            else -> 50L
        }
        streamJob = scope.launch {
            delay(ms)
            flushStream("tick")
        }
    }

    fun flushStream(reason: String) {
        val job: Job?
        synchronized(lock) {
            job = streamJob
            streamJob = null
            landStreamBufferLocked(reason)
        }
        job?.cancel()
    }

    private fun landStreamBufferLocked(reason: String) {
        if (streamBuffer.isEmpty()) return
        val batch = ArrayList(streamBuffer)
        streamBuffer.clear()
        val rows = TranscriptStream.applyStreamBatch(readState().transcript, batch)
        updateState { s -> s.copy(transcript = rows) }
    }

    fun markStreamingSettled() {
        synchronized(lock) {
            val rows = TranscriptStream.settleStreamingRows(readState().transcript)
            updateState { s -> s.copy(transcript = rows) }
        }
    }

    fun settleQueuedBehindTurnNow(): Boolean {
        synchronized(lock) {
            val s = readState()
            if (s.queuedBehindTurn.isEmpty()) return false
            updateState { cur -> cur.copy(transcript = cur.transcript + s.queuedBehindTurn, queuedBehindTurn = emptyList()) }
            return true
        }
    }

    private suspend fun fetchBaselineWithRetry(
        sessionId: String,
        sinceSeq: Long?,
        reason: String,
        maxBytes: Int,
        current: () -> Boolean,
    ): JsonObject {
        var attempt = 0
        while (true) {
            try {
                return wire.sessionSnapshot(sessionId, maxBytes, sinceSeq)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val code = e.bridgeCodeOrNull()
                // A replacement socket owns its own follow subscription. Only retry a read on this one.
                val interrupted = e is BridgeRequestFailure.Timeout || e is BridgeRequestFailure.Transport
                val canRetry = attempt < baselineRetryDelaysMillis.size && current() &&
                    (SessionHistory.isTransientBaselineRefusal(e) || (interrupted && attempt == 0))
                if (!canRetry) throw e
                val waitMs = baselineRetryDelaysMillis[attempt]
                attempt += 1
                log.write("SYNC", "snapshot(" + reason + ") refused with " + (code ?: "no code") + "; retry " + attempt + " in " + waitMs + "ms")
                delay(waitMs)
                if (!current()) throw e
            }
        }
    }

    suspend fun refreshTranscript() {
        loadSnapshot(readState().selectedSessionId ?: return, "retry")
    }

    suspend fun realign(reason: String) {
        val sessionId = readState().selectedSessionId ?: return
        loadSnapshot(sessionId, reason)
    }

    suspend fun loadSnapshot(sessionId: String, reason: String, quiet: Boolean = false) {
        val startSocketEpoch: Long
        val myGen: Long
        val wasAligning: Boolean
        synchronized(lock) {
            val state = readState()
            if (state.selectedSessionId != sessionId) return
            if (reason == "open") preparingOpen = false
            if (preparingOpen || !isLinkLive()) return
            if (reason == "open" || reason == "reconnect") {
                // A Live notification may race the cache paint. Only one establishes follow.
                if (automaticLoadEpoch == state.liveEpoch) return
                automaticLoadEpoch = state.liveEpoch
            }
            startSocketEpoch = socketEpoch
            wasAligning = inFlightLoadCount > 0
            inFlightLoadCount += 1
            snapshotGenCounter += 1L
            myGen = snapshotGenCounter
            latestSnapshotGen = myGen
            updateState { s ->
                s.copy(aligning = !quiet || s.aligning, snapshotErrorCode = null,
                    historyStatus = if (s.transcript.isEmpty()) HistoryStatus.LOADING else s.historyStatus)
            }
        }
        fun current() = synchronized(lock) {
            myGen == latestSnapshotGen && socketEpoch == startSocketEpoch &&
                readState().selectedSessionId == sessionId && isLinkLive()
        }
        var landed = false
        try {
            var sinceSeq: Long?
            val held = synchronized(lock) { continuableBaselineLocked }
            val preMarker: String? = held?.marker
            val caps = readState().effectiveCapabilities
            val maxBytes = if (wire.viaRelay && ProtocolV1.Capability.SNAPSHOT_PAGE in caps) {
                SessionHistory.RELAY_PAGE_BYTES
            } else SessionHistory.BASELINE_PAGE_BYTES
            when (val cursor = SnapshotCursor.decide(wasAligning, ProtocolV1.Capability.SNAPSHOT_SINCE in caps, held?.seq)) {
                is SnapshotCursor.Decision.Since -> sinceSeq = cursor.seq
                is SnapshotCursor.Decision.Whole -> {
                    sinceSeq = null
                    if (cursor.withheld != SnapshotCursor.Withheld.NO_BASELINE_HELD) {
                        log.write("SYNC", "snapshot(" + reason + ") asks for whole window: " + cursor.withheld.wire)
                    }
                }
            }
            val beforeFetch = readState().transcript
            val beforeTail = if (sinceSeq != null) beforeFetch.drop(beforeFetch.indexOfFirst { it.id == preMarker } + 1) else emptyList()
            var payload = fetchBaselineWithRetry(sessionId, sinceSeq, reason, maxBytes, ::current)
            if (!current()) return
            if (sinceSeq != null && SessionHistory.incrementCannotContinue(sinceSeq, payload)) {
                log.write("SYNC", "snapshot(" + reason + ") since " + sinceSeq + " cannot continue; re-reading whole window")
                sinceSeq = null
                synchronized(lock) {
                    paintedPrefix = emptyList()
                    heldBaseline = null
                }
                payload = fetchBaselineWithRetry(sessionId, null, reason, maxBytes, ::current)
            }
            val increment = sinceSeq != null && SessionHistory.mode(payload) == SessionHistory.SnapshotMode.SINCE
            val preRenderPrefix: List<TranscriptItem> = synchronized(lock) {
                val rows = readState().transcript
                val m = preMarker
                if (m == null) emptyList() else {
                    val i = rows.indexOfFirst { it.id == m }
                    if (i >= 0) rows.subList(0, i + 1).toList() else emptyList()
                }
            }
            val carried = SnapshotMerge.carriedCalls(preRenderPrefix)
            val rendered = SnapshotRenderer.render(payload, carried)
            if (!current()) {
                log.write("SYNC", "snapshot(" + reason + ") answer for closed session or dead socket; dropped")
                return
            }

            if (increment) {
                val targetSince: Long? = sinceSeq
                var applied = false
                synchronized(lock) {
                    val current = readState()
                    if (targetSince != null && current.selectedSessionId == sessionId && socketEpoch == startSocketEpoch && myGen == latestSnapshotGen) {
                        streamJob?.cancel()
                        streamJob = null
                        landStreamBufferLocked("snapshot-since")
                        val latest = readState()
                        val marker = preMarker
                        val markerIdx = if (marker != null) latest.transcript.indexOfFirst { it.id == marker } else -1
                        if (marker != null && markerIdx >= 0 && heldBaseline != null && heldBaseline?.seq == targetSince) {
                            val durable = latest.transcript.subList(0, markerIdx + 1).toList()
                            val live = latest.transcript.subList(markerIdx + 1, latest.transcript.size)
                            val mergedBase = SnapshotMerge.merged(durable, rendered, live)
                            val liveExtra = SnapshotMerge.liveTail(beforeTail, live, rendered)
                            val mergedAll = mergedBase + liveExtra
                            pruneConfirmedRequestsLocked(mergedBase)
                            val mergedClean = SnapshotMerge.dedupeBySeqAndMessage(mergedAll)
                            val withOutbox = appendOutboxRows(mergedClean, latest.outbox, sessionId)
                            heldBaseline = HeldBaseline(rendered.lastSeq, mergedBase.lastOrNull()?.id)
                            updateState { cur ->
                                cur.copy(
                                    transcript = withOutbox,
                                    transcriptUsage = UsageTotals.foldedFrom(mergedAll),
                                    threads = cur.threads.merge(rendered.threads.threads),
                                    lastAlignedSeq = rendered.lastSeq,
                                    lastSnapshotAt = nowMillis(),
                                    errorMessage = null,
                                    snapshotErrorCode = null,
                                    historyStatus = HistoryStatus.READY,
                                    historyExplanation = null,
                                    olderHistoryNote = null,
                                    emptyByDesign = false,
                                    transcriptGap = if (cur.transcriptGap == TranscriptGap.ANSWER_DID_NOT_ARRIVE) null else cur.transcriptGap,
                                    canLoadOlderHistory = pager.hasMore && !pager.unsupported,
                                )
                            }
                            // Reconciliation is not a turn-end. Do not make the next steer start a new turn.
                            val insideTurn = turnCursor.insideTurn
                            rebaseTurnLocked()
                            turnCursor.insideTurn = insideTurn
                            persistCacheLocked(sessionId, rendered.lastSeq, heldBaseline?.marker)
                            landed = true
                            applied = true
                        }
                    }
                }
                if (!applied) {
                    log.write("SYNC", "snapshot(" + reason + ") since answer could not be placed against current marker; kept live rows")
                    if (current() && readState().transcript.isNotEmpty()) {
                        updateState { it.copy(transcriptGap = TranscriptGap.ANSWER_DID_NOT_ARRIVE) }
                    }
                    return
                }
                log.write("SYNC", "snapshot(" + reason + ") since seq=" + sinceSeq + " merged; rows=" + readState().transcript.size)
                onReconciled()
                return
            }

            val hostHasMore = SessionHistory.hasMore(payload)
            val budgetLimited = hostHasMore == false && SessionHistory.pageWasBudgetLimited(
                payload.toString().toByteArray(Charsets.UTF_8).size, maxBytes, hostHasMore = false,
            )
            synchronized(lock) {
                val currentAtEntry = readState()
                // Re-check selection, generation and socket watermark under the lock: a slower whole
                // snapshot must never overwrite a newer open or snapshot that landed meanwhile.
                if (currentAtEntry.selectedSessionId != sessionId || socketEpoch != startSocketEpoch || myGen != latestSnapshotGen) {
                    log.write("SYNC", "snapshot(" + reason + ") whole landing superseded; dropped")
                    return
                }
                streamJob?.cancel()
                streamJob = null
                landStreamBufferLocked("snapshot-whole")
                val current = readState()
                val outboxSnapshot = current.outbox
                val localSeq = current.lastAlignedSeq
                val landing = CachedPrefix.landing(rendered.items, rendered.lastSeq, paintedPrefix, localSeq)
                val cursorForPager = landing.prefix.firstOrNull()?.seq?.let { JsonPrimitive(it) } ?: SessionHistory.oldestCursor(payload)
                paintedPrefix = emptyList()
                pruneConfirmedRequestsLocked(landing.rows)
                val keptUnconfirmed = unconfirmedRows(current.transcript, landing.rows)
                val mergedBase = SnapshotMerge.dedupeBySeqAndMessage(landing.rows + keptUnconfirmed)
                val finalTranscript = appendOutboxRows(mergedBase, outboxSnapshot, sessionId)
                heldBaseline = HeldBaseline(landing.seq, landing.rows.lastOrNull()?.id)
                val servesDeep = current.hasCapability(ProtocolV1.Capability.DEEP_HISTORY) && sessionId !in legacyHistorySessions
                val start = HistoryPagerStart.initial(servesDeep, hostHasMore, budgetLimited)
                val method = if (sessionId in legacyHistorySessions) HistoryMethod.LEGACY else HistoryMethod.DEEP
                if (!(current.loadingOlderHistory && historySessionId == sessionId)) {
                    cancelHistoryCheckLocked()
                    pager = HistoryPager.initial(cursorForPager, start.hasMore, method, checkDeep = start.basis == HistoryPagerStart.Basis.DEEP_CHECK)
                    historySessionId = sessionId
                }
                val newGap = when {
                    sinceSeq != null && SessionHistory.wholeAnswerBeginsAfter(sinceSeq, rendered.items.firstOrNull()?.seq) ->
                        TranscriptGap.HOST_WINDOW_MOVED_PAST_ROWS
                    else -> null
                }
                updateState { s ->
                    s.copy(
                        transcript = finalTranscript,
                        transcriptUsage = UsageTotals.foldedFrom(landing.rows),
                        threads = s.threads.merge(rendered.threads.threads),
                        lastAlignedSeq = landing.seq,
                        lastSnapshotAt = nowMillis(),
                        turnRunning = false,
                        busy = false,
                        errorMessage = null,
                        snapshotErrorCode = null,
                        historyStatus = HistoryStatus.READY,
                        emptyByDesign = rendered.emptyByDesign == true,
                        historyExplanation = null,
                        olderHistoryNote = null,
                        transcriptGap = newGap,
                        canLoadOlderHistory = pager.hasMore && !pager.unsupported,
                    )
                }
                turnCursor.rebase(landing.rows.mapNotNull { it.turn }.maxOrNull())
                turnCursor.insideTurn = false
                rebaseTurnLocked()
                landed = true
                persistCacheLocked(sessionId, landing.seq, heldBaseline?.marker)
            }
            log.write("SYNC", "snapshot(" + reason + ") -> " + readState().transcript.size + " row(s), lastSeq=" + readState().lastAlignedSeq + ", basis hasMore=" + (pager.hasMore))
            onReconciled()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (!current()) return
                val failure = e.bridgeFailureOrNull()
                val code = failure?.code ?: if (e is BridgeRequestFailure.Timeout) "timeout" else "transport"
                val repairing = failure?.requiresRepairing == true
                val row = readState().sessions.firstOrNull { it.id == sessionId }
                val unavailable = code == ProtocolV1.Code.SESSION_NOT_FOLLOWABLE || (failure != null && row?.isSubagent == true)
                // One local failure surface. A transport interruption is not evidence of a gap in the log.
                updateState { s ->
                    s.copy(
                        emptyByDesign = false, snapshotErrorCode = code,
                        historyStatus = if (unavailable) HistoryStatus.UNAVAILABLE else HistoryStatus.FAILED,
                        historyExplanation = if (unavailable) HistoryExplanation.text(row, s.titles) else null,
                        authBroken = repairing || s.authBroken, paired = !repairing && s.paired,
                        credentialState = if (repairing) dev.dsh.whale.session.model.CredentialState.ABSENT else s.credentialState,
                    )
                }
                log.write("SYNC", "snapshot($reason) failed: $code")
            }
        } finally {
            synchronized(lock) {
                if (socketEpoch == startSocketEpoch) {
                    inFlightLoadCount = maxOf(0, inFlightLoadCount - 1)
                    if (landed && current()) checkHistoryLocked(sessionId)
                    updateState { it.copy(aligning = inFlightLoadCount > 0) }
                }
            }
        }
    }

    private fun rebaseTurnLocked() {
        val maxTurn = readState().transcript.mapNotNull { it.turn }.maxOrNull()
        turnCursor.rebase(maxTurn)
    }

    private fun cancelHistoryCheckLocked() {
        historyCheck?.cancel()
        historyCheck = null
    }

    private suspend fun hasEarlierMessages(sessionId: String, before: JsonElement): Boolean {
        var cursor = before
        val seen = mutableSetOf(before)
        repeat(EarlierHistory.MAXIMUM_AUTOMATIC_PAGES) {
            currentCoroutineContext().ensureActive()
            val response = wire.sessionHistory(sessionId, cursor, SessionHistory.CHECK_BYTES, deep = true)
            val page = SessionHistory.page(response)
            if (page.items.isNotEmpty()) return true
            // Deep pages also contain bookkeeping. Only a terminal page proves there is nothing earlier.
            val next = page.nextBefore ?: return false
            if (next == JsonPrimitive(0) || !seen.add(next)) return false
            cursor = next
        }
        return true
    }

    // Snapshot hasMore only covers the follow window. A deep-capable host may still have
    // older messages outside that window, or just non-rendered session setup records.
    private fun checkHistoryLocked(sessionId: String) {
        val owner = pager
        val cursor = owner.oldestCursor ?: return
        if (!owner.needsCheck || historyCheck?.isActive == true) return
        val epoch = socketEpoch
        historyCheck = scope.launch {
            val available = try {
                hasEarlierMessages(sessionId, cursor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A transient failure cannot prove that history ended. Keep a manual retry.
                if (SessionHistory.isUnsupported(e)) false else null
            }
            synchronized(lock) {
                if (pager !== owner || epoch != socketEpoch || readState().selectedSessionId != sessionId) return@synchronized
                pager = owner.copy(hasMore = available != false, needsCheck = false)
                updateState { it.copy(
                    canLoadOlderHistory = pager.hasMore,
                    olderHistoryNote = if (available == null) SessionStrings.OLDER_HISTORY_FAILED else null,
                ) }
            }
        }
    }

    suspend fun loadOlderHistory() {
        if (!isLinkLive()) return
        val sessionId = readState().selectedSessionId ?: return
        var cursor: JsonElement? = null
        val epoch: Long
        val request: Long
        synchronized(lock) {
            epoch = socketEpoch
            if (readState().loadingOlderHistory || readState().selectedSessionId != sessionId) return
            val (nextPager, nextCursor) = pager.beginNextPage()
            pager = nextPager
            cursor = nextCursor
            historySessionId = sessionId
            updateState { it.copy(loadingOlderHistory = cursor != null, canLoadOlderHistory = pager.hasMore && !pager.unsupported) }
            if (cursor == null) return
            request = ++historyRequest
        }
        fun current() = epoch == socketEpoch && request == historyRequest && readState().selectedSessionId == sessionId && historySessionId == sessionId
        try {
            while (true) {
                val method = synchronized(lock) {
                    if (!current()) return
                    pager.method
                }
                val isDeep = method == HistoryMethod.DEEP
                val currentCursor = cursor
                try {
                    val maxBytes = if (wire.viaRelay) SessionHistory.RELAY_PAGE_BYTES else SessionHistory.HISTORY_PAGE_BYTES
                    val payload = wire.sessionHistory(sessionId, currentCursor, maxBytes, isDeep)
                    val page = SessionHistory.page(payload)
                    val olderRows: List<TranscriptItem>
                    synchronized(lock) {
                        if (!current()) return
                        val (nextPager, items) = pager.accept(page)
                        pager = nextPager
                        val existingIds = readState().transcript.map { it.id }.toHashSet()
                        olderRows = items.filterNot { it.id in existingIds }
                        if (olderRows.isNotEmpty()) {
                            val s = readState()
                            val anchor = s.transcript.firstOrNull()?.id
                            val combined = olderRows + s.transcript
                            updateState { cur ->
                                cur.copy(
                                    transcript = combined,
                                    transcriptUsage = UsageTotals.foldedFrom(combined),
                                    historyAnchorId = anchor,
                                    historyPrepend = cur.historyPrepend + 1L,
                                )
                            }
                            rebaseTurnLocked()
                            persistCacheLocked(sessionId, readState().lastAlignedSeq, heldBaseline?.marker)
                        }
                        updateState { s ->
                            s.copy(
                                threads = s.threads.merge(page.threads),
                                olderHistoryNote = null,
                                historyPageEpoch = s.historyPageEpoch + 1,
                                canLoadOlderHistory = pager.hasMore && !pager.unsupported,
                            )
                        }
                    }
                    log.write("SYNC", "history(" + method.method + ") -> " + olderRows.size + " older row(s), hasMore=" + page.hasMore)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val unsupported = SessionHistory.isUnsupported(e)
                    var retryCursor: JsonElement? = null
                    var switchedToLegacy = false
                    synchronized(lock) {
                        if (!current()) return
                        pager = pager.fail(unsupported)
                        if (unsupported && method == HistoryMethod.DEEP) {
                            legacyHistorySessions.add(sessionId)
                            val (nextPager, nextCursor) = pager.beginNextPage()
                            pager = nextPager
                            retryCursor = nextCursor
                            switchedToLegacy = true
                        }
                        val note = when {
                            switchedToLegacy -> null
                            unsupported -> SessionStrings.OLDER_HISTORY_UNAVAILABLE
                            else -> SessionStrings.OLDER_HISTORY_FAILED
                        }
                        updateState { s ->
                            s.copy(
                                olderHistoryNote = note,
                                canLoadOlderHistory = pager.hasMore && !pager.unsupported,
                            )
                        }
                    }
                    if (switchedToLegacy) {
                        log.write("WARN", "session.history.deep -> unknown-method; falling back to session.history")
                        cursor = retryCursor
                        if (cursor == null) return
                        continue
                    }
                    log.write("WARN", method.method + " failed: " + failureDetail(e))
                    return
                }
            }
        } finally {
            synchronized(lock) {
                if (current()) {
                    // Cancellation can leave the same page visible. Release both the in-flight flag and cursor reservation.
                    if (pager.inFlight) pager = pager.fail()
                    updateState { it.copy(loadingOlderHistory = false, canLoadOlderHistory = pager.hasMore && !pager.unsupported) }
                }
            }
        }
    }

    suspend fun loadEntireHistory(maxPages: Int = 400) {
        val sessionId = readState().selectedSessionId ?: return
        synchronized(lock) { historyCheck }?.join()
        synchronized(lock) {
            if (!isLinkLive() || readState().selectedSessionId != sessionId || !pager.hasMore || readState().loadingEntireHistory) return
            updateState { it.copy(loadingEntireHistory = true) }
        }
        try {
            var pages = 0
            while (pages < maxPages && readState().selectedSessionId == sessionId) {
                val (canMore, beforeCount, beforeCursor) = synchronized(lock) {
                    Triple(pager.hasMore && !pager.unsupported, readState().transcript.size, pager.oldestCursor)
                }
                if (!canMore) break
                loadOlderHistory()
                pages += 1
                val after = synchronized(lock) { readState().transcript.size to pager.oldestCursor }
                if (after.first == beforeCount && after.second == beforeCursor) break
            }
            log.write("SYNC", "history walk: " + pages + " page(s), " + readState().transcript.size + " row(s)")
        } finally {
            updateState { it.copy(loadingEntireHistory = false) }
        }
    }

    // ---------- Subagent threads ----------

    fun threadForCall(callId: String) = readState().threads.threadForCall(callId)

    fun toggleThread(childId: String) {
        if (readState().threads.isExpanded(childId)) collapseThread(childId) else expandThread(childId)
    }

    fun expandThread(childId: String) {
        val closedList: List<String>
        synchronized(lock) {
            val s = readState()
            if (s.threads.thread(childId) == null || s.threads.isExpanded(childId)) return
            val result = s.threads.expand(childId)
            closedList = result.closed
            val notices = s.threadNotices - closedList.toSet()
            updateState { it.copy(threads = result.state, threadNotices = notices) }
            for (closed in closedList) threadJobs.remove(closed)?.cancel()
        }
        launchThreadLoad(childId)
    }

    fun collapseThread(childId: String) {
        synchronized(lock) {
            threadJobs.remove(childId)?.cancel()
            updateState { it.copy(threads = it.threads.collapse(childId)) }
        }
    }

    private fun launchThreadLoad(childId: String) {
        val job: Job = scope.launch {
            try {
                val payload = wire.sessionSnapshot(childId, SessionHistory.BASELINE_PAGE_BYTES)
                val rendered = SnapshotRenderer.render(payload)
                updateState { s ->
                    if (s.threads.thread(childId) != null && s.threads.isExpanded(childId)) {
                        s.copy(threads = s.threads.attach(rendered.items, childId), threadNotices = s.threadNotices - childId)
                    } else s
                }
                log.write("SYNC", "thread " + childId + " loaded: " + rendered.items.size + " child row(s)")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                updateState { s ->
                    val row = s.sessions.firstOrNull { it.id == childId }
                    val notice = if (e.bridgeCodeOrNull() == ProtocolV1.Code.SESSION_NOT_FOLLOWABLE) {
                        HistoryExplanation.text(row, s.titles)
                    } else {
                        SessionStrings.threadOpenFailed(e.bridgeCodeOrNull() ?: failureDetail(e))
                    }
                    s.copy(threads = s.threads.collapse(childId), threadNotices = s.threadNotices + (childId to notice))
                }
            } finally {
                synchronized(lock) { threadJobs.remove(childId) }
            }
        }
        synchronized(lock) {
            if (readState().threads.isExpanded(childId)) threadJobs[childId] = job else job.cancel()
        }
    }

    // ---------- Outbox & optimistic prompt row hooks (state machine owned here, pump in SessionStore) ----------

    fun transcriptWithOutboxApplied(outbox: List<OutboxEntry>): List<TranscriptItem> = synchronized(lock) {
        val s = readState()
        appendOutboxRows(s.transcript.filter { it.delivery == null }, outbox, s.selectedSessionId)
    }

    private fun pruneConfirmedRequestsLocked(rows: List<TranscriptItem>) {
        val durableRequestIds = rows.mapNotNullTo(HashSet()) { it.requestId?.takeIf(String::isNotEmpty) }
        if (durableRequestIds.isNotEmpty()) unconfirmedRequestIds.retainAll { it !in durableRequestIds }
    }

    private fun unconfirmedRows(latestRows: List<TranscriptItem>, baselineRows: List<TranscriptItem>): List<TranscriptItem> {
        if (unconfirmedRequestIds.isEmpty()) return emptyList()
        val baselineRequestIds = baselineRows.mapNotNullTo(HashSet()) { it.requestId }
        return latestRows.filter { row ->
            row.kind == TranscriptItem.Kind.USER && row.delivery != TranscriptItem.Delivery.FAILED &&
                row.requestId != null && row.requestId in unconfirmedRequestIds && row.requestId !in baselineRequestIds
        }
    }

    fun noteBaselineTimeout(sessionId: String) {
        synchronized(lock) {
            if (readState().selectedSessionId != sessionId) return
            updateState { s ->
                s.copy(aligning = false, snapshotErrorCode = "timeout",
                    historyStatus = if (s.transcript.isEmpty()) HistoryStatus.FAILED else s.historyStatus)
            }
        }
    }

    private fun appendOutboxRows(base: List<TranscriptItem>, outbox: List<OutboxEntry>, sessionId: String?): List<TranscriptItem> {
        if (sessionId == null) return base
        val baseRequestIds = base.mapNotNullTo(HashSet()) { it.requestId }
        val additions = outbox.filter { it.sessionId == sessionId && it.requestId !in baseRequestIds }.map { entry ->
            TranscriptItem(
                kind = TranscriptItem.Kind.USER,
                text = entry.text,
                isError = entry.failure != null,
                attachments = entry.rowAttachments,
                fileAttachments = entry.rowFileAttachments,
                fromPerson = true,
                delivery = if (entry.failure == null) TranscriptItem.Delivery.QUEUED else TranscriptItem.Delivery.FAILED,
                deliveryFailure = entry.failure,
                outboxEntryId = entry.id,
                requestId = entry.requestId,
            )
        }
        return if (additions.isEmpty()) base else base + additions
    }

    fun repaintOutboxRows(outbox: List<OutboxEntry>) {
        synchronized(lock) {
            val next = transcriptWithOutboxApplied(outbox)
            updateState { s -> s.copy(transcript = next) }
        }
    }

    fun appendQueuedOutboxRow(entry: OutboxEntry) {
        synchronized(lock) {
            landStreamBufferLocked("queued-prompt")
            val row = TranscriptItem(
                kind = TranscriptItem.Kind.USER, text = entry.text, attachments = entry.rowAttachments,
                fileAttachments = entry.rowFileAttachments,
                fromPerson = true, delivery = TranscriptItem.Delivery.QUEUED, outboxEntryId = entry.id,
                requestId = entry.requestId,
            )
            updateState { s -> s.copy(transcript = s.transcript + row) }
        }
    }

    fun beginOnlinePrompt(
        text: String,
        attachments: List<MessageAttachment>,
        behindTurn: Boolean,
        requestId: String = java.util.UUID.randomUUID().toString(),
        files: List<MessageAttachment> = emptyList(),
    ): TranscriptItem = synchronized(lock) {
        landStreamBufferLocked("prompt")
        val turn = if (behindTurn) null else turnCursor.openedTurn()
        val row = TranscriptItem(
            kind = TranscriptItem.Kind.USER, text = text, attachments = attachments.ifEmpty { null },
            fileAttachments = files,
            fromPerson = true, turn = turn, requestId = requestId,
        )
        updateState { s ->
            s.copy(
                queuedBehindTurn = if (behindTurn) s.queuedBehindTurn + row else s.queuedBehindTurn,
                transcript = if (behindTurn) s.transcript else s.transcript + row,
                busy = true,
                turnRunning = if (behindTurn) s.turnRunning else true,
            )
        }
        userMessages.expectEcho(text)
        unconfirmedRequestIds.add(requestId)
        row
    }

    fun rollbackOnlinePrompt(row: TranscriptItem, text: String, behindTurn: Boolean) {
        synchronized(lock) {
            userMessages.cancelEcho(text)
            row.requestId?.let { unconfirmedRequestIds.remove(it) }
            updateState { s ->
                if (behindTurn) {
                    s.copy(queuedBehindTurn = s.queuedBehindTurn.filterNot { it.id == row.id })
                } else {
                    val idx = s.transcript.indexOfLast { it.id == row.id }
                        .let { if (it >= 0) it else s.transcript.indexOfLast { r -> r.kind == TranscriptItem.Kind.USER && r.text == text } }
                    val nextRows = if (idx >= 0) s.transcript.toMutableList().also { it.removeAt(idx) } else s.transcript
                    s.copy(transcript = nextRows, turnRunning = false, busy = false)
                }
            }
            if (!behindTurn) rebaseTurnLocked()
        }
    }

    fun expectEcho(text: String) = synchronized(lock) { userMessages.expectEcho(text) }
    fun cancelEcho(text: String) = synchronized(lock) { userMessages.cancelEcho(text) }

    fun beginOutboxDelivery(entry: OutboxEntry): Boolean = synchronized(lock) {
        val behindTurn = readState().turnRunning
        updateState { s ->
            var rows = s.transcript
            var waiting = s.queuedBehindTurn
            if (behindTurn) {
                rows = rows.filterNot { isQueuedRow(it, entry) }
                val row = TranscriptItem(
                    kind = TranscriptItem.Kind.USER, text = entry.text, attachments = entry.rowAttachments,
                    fileAttachments = entry.rowFileAttachments,
                    fromPerson = true, outboxEntryId = entry.id, requestId = entry.requestId,
                )
                waiting = waiting + row
            } else {
                val idx = rows.indexOfFirst { isQueuedRow(it, entry) }
                if (idx >= 0) {
                    val m = rows.toMutableList()
                    m[idx] = m[idx].copy(turn = turnCursor.openedTurn())
                    rows = m
                } else {
                    val opened = TranscriptItem(
                        kind = TranscriptItem.Kind.USER, text = entry.text, attachments = entry.rowAttachments,
                        fileAttachments = entry.rowFileAttachments,
                        fromPerson = true, turn = turnCursor.openedTurn(), outboxEntryId = entry.id,
                        requestId = entry.requestId,
                    )
                    rows = rows + opened
                }
            }
            s.copy(transcript = rows, queuedBehindTurn = waiting, busy = true, turnRunning = true)
        }
        userMessages.expectEcho(entry.text)
        unconfirmedRequestIds.add(entry.requestId)
        behindTurn
    }

    fun completeOutboxDelivery(entry: OutboxEntry, behindTurn: Boolean, sameSession: Boolean) {
        synchronized(lock) {
            if (!sameSession || behindTurn) return
            updateState { s ->
                val idx = s.transcript.indexOfFirst { isQueuedRow(it, entry) }
                if (idx < 0) s else {
                    val m = s.transcript.toMutableList()
                    m[idx] = m[idx].copy(delivery = null, deliveryFailure = null, isError = false, outboxEntryId = null)
                    s.copy(transcript = m)
                }
            }
        }
    }

    /**
     * Host session.queue rpcId reconciliation accepted an Outbox entry without us sending prompt:
     * clear delivery/outboxEntryId on transcript and queuedBehindTurn rows so no dangling outbox link remains.
     */
    fun clearReconciledOutboxTracking(entry: OutboxEntry, sameSession: Boolean) {
        synchronized(lock) {
            if (!sameSession) return
            updateState { s ->
                val rows = s.transcript.map { row ->
                    if (row.outboxEntryId == entry.id) row.copy(delivery = null, deliveryFailure = null, isError = false, outboxEntryId = null) else row
                }
                val waiting = s.queuedBehindTurn.map { row ->
                    if (row.outboxEntryId == entry.id) row.copy(delivery = null, deliveryFailure = null, isError = false, outboxEntryId = null) else row
                }
                if (rows == s.transcript && waiting == s.queuedBehindTurn) s else s.copy(transcript = rows, queuedBehindTurn = waiting)
            }
        }
    }

    fun handleOutboxFailureRow(
        entry: OutboxEntry,
        behindTurn: Boolean,
        sameSession: Boolean,
        transient: Boolean,
        reason: String?,
    ) {
        synchronized(lock) {
            if (transient) {
                updateState { s ->
                    var rows = s.transcript
                    var waiting = s.queuedBehindTurn
                    if (sameSession) {
                        if (behindTurn) {
                            val idx = waiting.indexOfFirst { it.outboxEntryId == entry.id || (it.outboxEntryId == null && it.text == entry.text) }
                            if (idx >= 0) {
                                val row = waiting[idx].copy(delivery = TranscriptItem.Delivery.QUEUED, deliveryFailure = null, isError = false, outboxEntryId = entry.id)
                                waiting = waiting.toMutableList().also { it.removeAt(idx) }
                                rows = rows + row
                            }
                        }
                    }
                    s.copy(
                        transcript = rows, queuedBehindTurn = waiting,
                        turnRunning = if (sameSession && !behindTurn) false else s.turnRunning,
                        busy = if (sameSession && !behindTurn) false else s.busy,
                    )
                }
                if (sameSession) userMessages.cancelEcho(entry.text)
                return
            }
            if (sameSession) userMessages.cancelEcho(entry.text)
            updateState { s ->
                var rows = s.transcript
                var waiting = s.queuedBehindTurn
                var movedFromWaiting = false
                if (sameSession && behindTurn) {
                    val idx = waiting.indexOfFirst { it.outboxEntryId == entry.id || (it.outboxEntryId == null && it.kind == TranscriptItem.Kind.USER && it.text == entry.text) }
                    if (idx >= 0) {
                        val row = waiting[idx].copy(
                            delivery = TranscriptItem.Delivery.FAILED, deliveryFailure = reason,
                            isError = true, outboxEntryId = entry.id,
                        )
                        waiting = waiting.toMutableList().also { it.removeAt(idx) }
                        rows = rows + row
                        movedFromWaiting = true
                    }
                }
                if (!movedFromWaiting && sameSession) {
                    val idx = rows.indexOfFirst { isQueuedRow(it, entry) }
                    if (idx >= 0) {
                        val m = rows.toMutableList()
                        m[idx] = m[idx].copy(delivery = TranscriptItem.Delivery.FAILED, deliveryFailure = reason, isError = true)
                        rows = m
                    }
                }
                s.copy(
                    transcript = rows, queuedBehindTurn = waiting,
                    turnRunning = if (sameSession && !behindTurn) false else s.turnRunning,
                    busy = if (sameSession && !behindTurn) false else s.busy,
                )
            }
        }
    }

    fun discardOutboxRow(entry: OutboxEntry) {
        synchronized(lock) {
            unconfirmedRequestIds.remove(entry.requestId)
            updateState { s ->
                s.copy(
                    transcript = s.transcript.filterNot { isQueuedRow(it, entry) },
                    queuedBehindTurn = s.queuedBehindTurn.filterNot { it.outboxEntryId == entry.id },
                )
            }
        }
    }

    private fun isQueuedRow(row: TranscriptItem, entry: OutboxEntry): Boolean {
        if (row.kind != TranscriptItem.Kind.USER || row.delivery == null) return false
        val rowEntry = row.outboxEntryId
        return if (rowEntry != null) rowEntry == entry.id else row.text == entry.text
    }

    private fun isQueuedRow(row: TranscriptItem, text: String): Boolean =
        row.kind == TranscriptItem.Kind.USER && row.text == text && row.delivery != null

    // ---------- Serialized transcript cache persistence ----------

    private fun persistCacheLocked(sessionId: String?, lastSeq: Long, marker: String?, force: Boolean = false) {
        if (sessionId == null || sessionId != readState().selectedSessionId) return
        val rows = readState().transcript.filter { it.delivery == null }
        if (rows.isEmpty()) return
        val hostUpdated = readState().sessions.firstOrNull { it.id == sessionId }?.updatedAt ?: 0.0
        val cached = CachedTranscript(
            sessionID = sessionId, lastSeq = lastSeq, marker = marker,
            hostUpdatedAt = hostUpdated, savedAt = nowMillis().toDouble(), items = rows,
        )
        // Reopening from the roster is an in-process navigation. Keep the parsed rows so it does
        // not pay a Room read plus JSON decode before showing what the user just left.
        recentTranscripts[sessionId] = cached
        if (!force && rows.size == lastCachedRowCount && lastSeq == lastCachedSeq) return
        lastCachedRowCount = rows.size
        lastCachedSeq = lastSeq
        val store = cache ?: return
        enqueueCacheWrite { store.saveTranscript(cached) }
    }

    fun persistCacheNow(sessionId: String?, lastSeq: Long, marker: String? = heldBaseline?.marker) {
        synchronized(lock) { persistCacheLocked(sessionId, lastSeq, marker) }
    }

    private fun enqueueCacheWrite(block: suspend () -> Unit) {
        synchronized(cacheChainLock) {
            val prev = lastCacheWrite
            lastCacheWrite = scope.launch {
                prev?.join()
                try { block() } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
                    log.write("WARN", "transcript cache write failed: " + (e.message ?: ""))
                }
            }
        }
    }

    suspend fun flushCacheWrites() {
        while (true) {
            val job = synchronized(cacheChainLock) { lastCacheWrite } ?: return
            job.join()
            val done = synchronized(cacheChainLock) { lastCacheWrite === job }
            if (done) return
        }
    }
}
