package dev.dsh.whale.session.store

import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.session.cache.CachedPendingApproval
import dev.dsh.whale.session.cache.CachedPendingQuestion
import dev.dsh.whale.session.cache.CachedUISurface
import dev.dsh.whale.session.cache.SessionCacheStore
import dev.dsh.whale.session.model.ApprovalListAnswer
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.Questions
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.UISurfaces
import dev.dsh.whale.session.wire.SessionWireApi
import dev.dsh.whale.session.wire.bridgeCodeOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Global pending cards (§3/§19 approvals, §11/§24 questions, §35 interactive surfaces).
 * Cards span sessions (§19.3a); settled broadcasts and local answer success retire memory AND disk rows.
 */
internal class CardsController(
    private val wire: SessionWireApi,
    private val cache: SessionCacheStore?,
    private val log: EventLog,
    private val scope: CoroutineScope,
    private val readState: () -> SessionState,
    private val updateState: ((SessionState) -> SessionState) -> Unit,
    private val nowMillis: () -> Long,
    private val isLinkLive: () -> Boolean,
    private val reportError: (Throwable, String) -> Unit,
) {
    private val lock = Any()
    private var cardArrivalGen = 0L
    private val questionArrivalGen = HashMap<String, Long>()
    private val uiArrivalGen = HashMap<String, Long>()
    private val approvalArrivedAt = HashMap<String, Double>()
    private val approvalArrivalGen = HashMap<String, Long>()
    private val questionSortAt = HashMap<String, Double>()
    private val uiSortAt = HashMap<String, Double>()
    private val questionRetiredGen = HashMap<String, Long>()
    private val uiRetiredGen = HashMap<String, Long>()
    private val approvalRetiredGen = HashMap<String, Long>()
    private var clearGeneration = 0L

    private val writeLock = Any()

    private fun nextGenLocked(): Long {
        cardArrivalGen += 1L
        return cardArrivalGen
    }
    private var lastWrite: Job? = null

    private fun enqueueWrite(block: suspend () -> Unit) {
        synchronized(writeLock) {
            val prev = lastWrite
            lastWrite = scope.launch {
                prev?.join()
                try { block() } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
                    log.write("WARN", "pending card cache write failed: " + (e.message ?: ""))
                }
            }
        }
    }

    suspend fun flushCardWrites() {
        while (true) {
            val job = synchronized(writeLock) { lastWrite } ?: return
            job.join()
            if (synchronized(writeLock) { lastWrite === job }) return
        }
    }

    // ---------- Approvals (§3, §19) ----------

    private fun isExpiredLocked(id: String, nowMs: Long): Boolean {
        val arrived = approvalArrivedAt[id] ?: return false
        return nowMs - arrived >= ApprovalPrompt.TIMEOUT_MS
    }

    fun pruneExpiredApprovals() {
        val expired: List<String>
        synchronized(lock) {
            val nowMs = nowMillis()
            expired = readState().approvals.map { it.id }.filter { isExpiredLocked(it, nowMs) }
            if (expired.isEmpty()) return
            val expiredSet = expired.toSet()
            for (id in expired) {
                approvalArrivedAt.remove(id)
                approvalArrivalGen.remove(id)
                approvalRetiredGen[id] = nextGenLocked()
            }
            updateState { s -> s.copy(approvals = s.approvals.filterNot { it.id in expiredSet }) }
            val store = cache
            if (store != null) {
                for (id in expired) enqueueWrite { store.removePendingApproval(id) }
            }
        }
    }

    fun applyApprovalRequest(payload: JsonObject) {
        val prompt = ApprovalPrompt.parse(payload)
        if (prompt.isSettled) {
            val held = readState().approvals.any { it.id == prompt.id }
            retireApproval(prompt.id)
            if (held) log.write("EVENT", "approval.request id=" + prompt.id + " settled; card removed")
            return
        }
        if (prompt.id.isEmpty()) {
            log.write("WARN", "approval.request without id ignored")
            return
        }
        synchronized(lock) {
            pruneExpiredApprovals()
            approvalRetiredGen.remove(prompt.id)
            approvalArrivalGen[prompt.id] = nextGenLocked()
            val nowMs = nowMillis()
            val arrivedAt = approvalArrivedAt[prompt.id] ?: (nowMs.toDouble()).also { approvalArrivedAt[prompt.id] = it }
            val existing = readState().approvals.firstOrNull { it.id == prompt.id }
            val merged = prompt.copy(
                callId = prompt.callId ?: existing?.callId,
                reason = prompt.reason ?: existing?.reason,
                createdAt = prompt.createdAt ?: existing?.createdAt,
            )
            val exists = existing != null
            updateState { s ->
                val next = if (exists) s.approvals.map { if (it.id == merged.id) merged else it } else s.approvals + merged
                s.copy(approvals = next)
            }
            cache?.let { store ->
                val card = CachedPendingApproval(merged.id, merged.sessionID, merged.summary, merged.toolName, arrivedAt, merged.callId, merged.reason, merged.createdAt)
                enqueueWrite { store.savePendingApproval(card) }
            }
            log.write("EVENT", "approval.request id=" + prompt.id + " state=" + prompt.state)
        }
    }

    private fun retireApproval(id: String) {
        synchronized(lock) {
            approvalArrivedAt.remove(id)
            approvalArrivalGen.remove(id)
            approvalRetiredGen[id] = nextGenLocked()
            updateState { s -> s.copy(approvals = s.approvals.filterNot { it.id == id }) }
            cache?.let { store -> enqueueWrite { store.removePendingApproval(id) } }
        }
    }

    suspend fun resolveApprovalById(id: String, decision: String): Boolean {
        if (id.isEmpty()) return false
        try {
            wire.approvalResolve(id, decision)
            retireApproval(id)
            updateState { it.copy(errorMessage = null) }
            log.write("ACTION", "approval.resolve id=" + id + " decision=" + decision)
            return true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.bridgeCodeOrNull() == ProtocolV1.Code.APPROVAL_UNKNOWN) {
                retireApproval(id)
                log.write("EVENT", "approval.resolve id=" + id + " refused with approval-unknown; card removed")
            }
            reportError(e, "approval.resolve")
            return false
        }
    }

    suspend fun refreshPendingApprovals(reason: String): List<String> {
        if (!isLinkLive()) {
            log.write("CACHE", "approval.list not asked (" + reason + "): link not live")
            return emptyList()
        }
        if (!readState().hasCapability(ProtocolV1.Capability.APPROVALS_QUERY)) return emptyList()
        val startedGen = synchronized(lock) { cardArrivalGen }
        val answer = try {
            wire.approvalList()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.UNKNOWN_METHOD || code == ProtocolV1.Code.APPROVAL_LIST_UNAVAILABLE) {
                updateState { it.copy(withdrawnCapabilities = it.withdrawnCapabilities + ProtocolV1.Capability.APPROVALS_QUERY) }
            }
            log.write("WARN", "approval.list failed (" + reason + "): " + (code ?: e.message) + "; approval cards left untouched")
            return emptyList()
        }
        val list = ApprovalListAnswer.parse(answer)
        if (list == null) {
            log.write("WARN", "approval.list answered without approvals array; cards left untouched")
            return emptyList()
        }
        var adopted = 0
        val retired = ArrayList<String>()
        synchronized(lock) {
            for (row in list.rows) {
                if ((approvalRetiredGen[row.id] ?: 0L) > startedGen) continue
                val existing = readState().approvals.firstOrNull { it.id == row.id }
                if (existing == null) {
                    approvalArrivalGen.putIfAbsent(row.id, startedGen)
                    approvalArrivedAt.putIfAbsent(row.id, nowMillis().toDouble())
                    updateState { s -> s.copy(approvals = s.approvals + row) }
                    adopted += 1
                    cache?.let { store ->
                        val arrived = approvalArrivedAt[row.id] ?: nowMillis().toDouble()
                        enqueueWrite {
                            store.savePendingApproval(CachedPendingApproval(row.id, row.sessionID, row.summary, row.toolName, arrived, row.callId, row.reason, row.createdAt))
                        }
                    }
                } else {
                    val merged = row.copy(
                        callId = row.callId ?: existing.callId,
                        reason = row.reason ?: existing.reason,
                        createdAt = row.createdAt ?: existing.createdAt,
                    )
                    updateState { s -> s.copy(approvals = s.approvals.map { if (it.id == row.id) merged else it }) }
                }
            }
            if (list.isUsableForReconciliation) {
                val listed = list.ids
                val heldIds = readState().approvals.map { it.id }
                for (id in heldIds.filter { it !in listed }.sorted()) {
                    if ((approvalArrivalGen[id] ?: 0L) > startedGen) continue
                    if ((approvalRetiredGen[id] ?: 0L) > startedGen) continue
                    retireApproval(id)
                    retired.add(id)
                }
            }
        }
        log.write("CACHE", "approval.list (" + reason + "): adopted=" + adopted + " retired=" + retired.size + " complete=" + list.complete)
        return retired
    }

    // ---------- Questions (§11, §24) ----------

    private fun foldQuestionLocked(request: QuestionRequest, clearTombstone: Boolean = false) {
        if (clearTombstone) questionRetiredGen.remove(request.key)
        questionArrivalGen[request.key] = nextGenLocked()
        questionSortAt.putIfAbsent(request.key, nowMillis().toDouble())
        updateState { s ->
            val next = if (s.questions.any { it.key == request.key }) {
                s.questions.map { if (it.key == request.key) request else it }
            } else s.questions + request
            s.copy(questions = next)
        }
    }

    private fun foldUISurfaceLocked(surface: UISurface, clearTombstone: Boolean = false) {
        if (clearTombstone) uiRetiredGen.remove(surface.key)
        uiArrivalGen[surface.key] = nextGenLocked()
        uiSortAt.putIfAbsent(surface.key, nowMillis().toDouble())
        updateState { s -> s.copy(uiSurfaces = s.uiSurfaces + (surface.key to surface)) }
    }

    fun applyQuestionRequest(payload: JsonObject) {
        val request = Questions.parseRequest(payload)
        if (request == null) {
            log.write("WARN", "question.request without session/call id ignored")
            return
        }
        if (request.state == QuestionRequest.STATE_SETTLED) {
            retireQuestion(request.key)
            return
        }
        synchronized(lock) {
            foldQuestionLocked(request, clearTombstone = true)
            val sortAt = questionSortAt[request.key] ?: nowMillis().toDouble()
            cache?.let { store ->
                val card = CachedPendingQuestion(request.key, payload, sortAt)
                enqueueWrite { store.savePendingQuestion(card) }
            }
        }
        log.write("EVENT", "question.request " + request.key + " state=" + request.state)
    }

    fun retireQuestion(key: String) {
        synchronized(lock) {
            questionArrivalGen.remove(key)
            questionSortAt.remove(key)
            questionRetiredGen[key] = nextGenLocked()
            updateState { s ->
                s.copy(
                    questions = s.questions.filterNot { it.key == key },
                    hiddenQuestionKeys = s.hiddenQuestionKeys - key,
                )
            }
            cache?.let { store -> enqueueWrite { store.removePendingQuestion(key) } }
        }
    }

    fun hideQuestion(key: String): Boolean = synchronized(lock) {
        if (readState().questions.none { it.key == key }) return false
        updateState { s -> if (key in s.hiddenQuestionKeys) s else s.copy(hiddenQuestionKeys = s.hiddenQuestionKeys + key) }
        true
    }

    fun isQuestionHidden(key: String): Boolean = key in readState().hiddenQuestionKeys

    fun hiddenQuestions(sessionId: String): List<QuestionRequest> {
        val hidden = readState().hiddenQuestionKeys
        return readState().questions.filter { it.sessionID == sessionId && it.key in hidden }
    }

    fun reopenHiddenQuestions(sessionId: String, callId: String = ""): Int = synchronized(lock) {
        val closed = hiddenQuestions(sessionId)
        if (closed.isEmpty()) return 0
        val named = if (callId.isEmpty()) emptyList() else closed.filter { it.callID == callId }
        val reopening = if (named.isEmpty()) closed else named
        val keys = reopening.map { it.key }.toSet()
        updateState { s -> s.copy(hiddenQuestionKeys = s.hiddenQuestionKeys - keys) }
        reopening.size
    }

    suspend fun refreshPendingQuestions(reason: String): List<String> {
        if (!isLinkLive()) {
            log.write("CACHE", "question.list not asked (" + reason + "): link not live")
            return emptyList()
        }
        if (!readState().hasCapability(ProtocolV1.Capability.QUESTION_LIST)) {
            log.write("CACHE", "question.list not asked (" + reason + "): host announced no questions.list.v1")
            return emptyList()
        }
        val startedGen = synchronized(lock) { cardArrivalGen }
        val answer = try {
            wire.questionList()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.UNKNOWN_METHOD || code == ProtocolV1.Code.QUESTION_LIST_UNAVAILABLE) {
                updateState { it.copy(withdrawnCapabilities = it.withdrawnCapabilities + ProtocolV1.Capability.QUESTION_LIST) }
            }
            log.write("WARN", "question.list failed (" + reason + "): " + (code ?: e.message) + "; all cards left untouched")
            return emptyList()
        }
        val list = Questions.parseList(answer)
        if (list == null) {
            log.write("WARN", "question.list answered without questions array (" + reason + "); all cards left untouched")
            return emptyList()
        }
        return applyPendingQuestions(list, reason, startedGen)
    }

    private fun applyPendingQuestions(list: Questions.PendingList, reason: String, startedGen: Long): List<String> {
        var adopted = 0
        val retired = ArrayList<String>()
        synchronized(lock) {
            for (row in list.rows) {
                val key = row.request.key
                if ((questionRetiredGen[key] ?: 0L) > startedGen) continue
                val held = readState().questions.any { it.key == key }
                if (!held && key !in readState().hiddenQuestionKeys) {
                    foldQuestionLocked(row.request)
                    adopted += 1
                    val sortAt = questionSortAt[key] ?: nowMillis().toDouble()
                    cache?.let { store ->
                        enqueueWrite { store.savePendingQuestion(CachedPendingQuestion(key, row.payload, sortAt)) }
                    }
                }
            }
            if (list.isUsableForReconciliation) {
                val listed = list.keys
                val heldKeys = readState().questions.map { it.key }.toSet() + readState().hiddenQuestionKeys
                for (key in (heldKeys - listed).sorted()) {
                    if ((questionArrivalGen[key] ?: 0L) > startedGen) continue
                    retireQuestion(key)
                    retired.add(key)
                }
            }
        }
        log.write("CACHE", "question.list (" + reason + "): adopted=" + adopted + " retired=" + retired.size + " complete=" + list.isUsableForReconciliation)
        return retired
    }

    suspend fun answerQuestion(sessionId: String, callId: String, answers: List<dev.dsh.whale.session.model.QuestionAnswer>): Boolean {
        val key = sessionId + "/" + callId
        return try {
            wire.questionAnswer(sessionId, callId, answers)
            retireQuestion(key)
            updateState { it.copy(errorMessage = null) }
            log.write("ACTION", "question.answer " + key + " " + answers.size + " answer(s)")
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (Questions.isNoLongerAnswerable(e)) {
                retireQuestion(key)
                log.write("EVENT", "question.answer " + key + " refused with question-unknown; host settled elsewhere")
            }
            reportError(e, "question.answer")
            false
        }
    }

    // ---------- Interactive surfaces (§35) ----------

    fun applyUIRequest(payload: JsonObject) {
        val surface = UISurfaces.parseRequest(payload)
        if (surface == null) {
            log.write("WARN", "ui.request without session/call id or with unreadable state ignored")
            return
        }
        if (surface.state == UISurface.State.SETTLED) {
            retireUISurface(surface.key)
            return
        }
        if (surface.html.toByteArray(Charsets.UTF_8).size > UISurfaces.MAX_HTML_BYTES) {
            log.write("WARN", "ui.request " + surface.key + " exceeds 256 KiB html limit; ignored")
            return
        }
        synchronized(lock) {
            foldUISurfaceLocked(surface, clearTombstone = true)
            val sortAt = uiSortAt[surface.key] ?: nowMillis().toDouble()
            cache?.let { store ->
                val card = CachedUISurface(surface.key, payload, sortAt)
                enqueueWrite { store.saveUISurface(card) }
            }
        }
    }

    private fun retireUISurface(key: String) {
        synchronized(lock) {
            uiArrivalGen.remove(key)
            uiSortAt.remove(key)
            uiRetiredGen[key] = nextGenLocked()
            updateState { s -> s.copy(uiSurfaces = s.uiSurfaces - key) }
            cache?.let { store -> enqueueWrite { store.removeUISurface(key) } }
        }
    }

    suspend fun refreshUISurfaces(reason: String): List<String> {
        if (!isLinkLive()) return emptyList()
        if (!readState().hasCapability(ProtocolV1.Capability.UI_LIST)) return emptyList()
        val startedGen = synchronized(lock) { cardArrivalGen }
        val answer = try {
            wire.uiList()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val code = e.bridgeCodeOrNull()
            if (code == ProtocolV1.Code.UNKNOWN_METHOD || code == ProtocolV1.Code.UI_LIST_UNAVAILABLE) {
                updateState { it.copy(withdrawnCapabilities = it.withdrawnCapabilities + ProtocolV1.Capability.UI_LIST) }
            }
            log.write("WARN", "ui.list failed (" + reason + "): " + (code ?: e.message) + "; cards left untouched")
            return emptyList()
        }
        val list = UISurfaces.parseList(answer) ?: run {
            log.write("WARN", "ui.list answered without cards array (" + reason + ")")
            return emptyList()
        }
        var adopted = 0
        val retired = ArrayList<String>()
        synchronized(lock) {
            for (row in list.rows) {
                val key = row.surface.key
                if ((uiRetiredGen[key] ?: 0L) > startedGen) continue
                if (!readState().uiSurfaces.containsKey(key)) {
                    foldUISurfaceLocked(row.surface)
                    adopted += 1
                    val card = CachedUISurface(key, row.payload, uiSortAt[key] ?: nowMillis().toDouble())
                    cache?.let { store -> enqueueWrite { store.saveUISurface(card) } }
                }
            }
            if (list.isUsableForReconciliation) {
                val listed = list.keys
                for (key in (readState().uiSurfaces.keys - listed).sorted()) {
                    if ((uiArrivalGen[key] ?: 0L) > startedGen) continue
                    retireUISurface(key)
                    retired.add(key)
                }
            }
        }
        log.write("CACHE", "ui.list (" + reason + "): adopted=" + adopted + " retired=" + retired.size)
        return retired
    }

    suspend fun sendUIEvent(sessionId: String, callId: String, type: String, payload: JsonElement?): Boolean {
        if (!readState().hasCapability(ProtocolV1.Capability.UI)) {
            log.write("CACHE", "ui.event not sent: host announced no ui.v1")
            return false
        }
        if (type.isEmpty()) {
            updateState { it.copy(composerError = SessionStrings.UI_EVENT_TYPE_MISSING) }
            return false
        }
        if (UISurfaces.eventPayloadBytes(payload) > UISurfaces.MAX_EVENT_PAYLOAD_BYTES) {
            updateState { it.copy(composerError = SessionStrings.UI_EVENT_PAYLOAD_TOO_LARGE) }
            return false
        }
        val key = sessionId + "/" + callId
        return try {
            wire.uiEvent(UISurfaces.eventRequest(sessionId, callId, type, payload))
            updateState { it.copy(errorMessage = null) }
            log.write("ACTION", "ui.event " + key + " type=" + type)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (UISurfaces.isNoLongerLive(e)) {
                retireUISurface(key)
                log.write("EVENT", "ui.event " + key + " card is no longer live; removed")
            }
            reportError(e, "ui.event")
            false
        }
    }

    // ---------- Disk restore & clearing ----------

    suspend fun restorePendingCards() {
        val store = cache ?: return
        val startGen = synchronized(lock) { cardArrivalGen }
        val startClearGen = synchronized(lock) { clearGeneration }
        val questions = try { store.loadPendingQuestions() } catch (ce: CancellationException) { throw ce } catch (e: Exception) { emptyList() }
        val surfaces = try { store.loadUISurfaces() } catch (ce: CancellationException) { throw ce } catch (e: Exception) { emptyList() }
        val approvals = try { store.loadPendingApprovals() } catch (ce: CancellationException) { throw ce } catch (e: Exception) { emptyList() }
        if (!currentCoroutineContext().isActive) return
        synchronized(lock) {
            if (clearGeneration != startClearGen) return
            for (card in questions) {
                val request = Questions.parseRequest(card.payload)
                if (request == null || request.state == QuestionRequest.STATE_SETTLED || request.key != card.key) continue
                if (request.key in questionRetiredGen) continue
                if ((questionArrivalGen[request.key] ?: 0L) > startGen) continue
                foldQuestionLocked(request)
                questionSortAt[request.key] = card.sortAt
            }
            for (card in surfaces) {
                val surface = UISurfaces.parseRequest(card.payload)
                if (surface == null || surface.state == UISurface.State.SETTLED || surface.key != card.key) continue
                if (surface.key in uiRetiredGen) continue
                if ((uiArrivalGen[surface.key] ?: 0L) > startGen) continue
                foldUISurfaceLocked(surface)
                uiSortAt[surface.key] = card.sortAt
            }
            val nowMs = nowMillis()
            for (card in approvals) {
                if (nowMs - card.arrivedAt >= ApprovalPrompt.TIMEOUT_MS) {
                    approvalRetiredGen[card.id] = nextGenLocked()
                    enqueueWrite { store.removePendingApproval(card.id) }
                    continue
                }
                if (card.id in approvalRetiredGen) continue
                if (readState().approvals.any { it.id == card.id }) continue
                approvalArrivedAt[card.id] = card.arrivedAt
                updateState { s -> s.copy(approvals = s.approvals + card.toPrompt()) }
            }
        }
        log.write("CACHE", "pending cards restored: q=" + questions.size + " a=" + approvals.size + " ui=" + surfaces.size)
    }

    fun clearAllCards() {
        synchronized(lock) {
            clearGeneration += 1L
            questionArrivalGen.clear()
            uiArrivalGen.clear()
            questionRetiredGen.clear()
            uiRetiredGen.clear()
            approvalRetiredGen.clear()
            approvalArrivedAt.clear()
            approvalArrivalGen.clear()
            questionSortAt.clear()
            uiSortAt.clear()
            updateState { it.copy(approvals = emptyList(), questions = emptyList(), hiddenQuestionKeys = emptySet(), uiSurfaces = emptyMap()) }
            cache?.let { store -> enqueueWrite { store.removeAllPendingCards() } }
        }
    }
}
