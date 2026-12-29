package dev.dsh.whale.platform

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.host.PushPreferencesWire
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

class NotificationCoordinator(
    private val client: BridgeClient,
    private val notifications: NotificationController,
    private val scope: CoroutineScope,
    private val sync: HostPreferenceSync,
) {
    private val visibleSessions = MutableStateFlow<Set<String>>(emptySet())
    @Volatile private var appInForeground = true
    private val lock = Any()
    private val turnJobs = mutableMapOf<String, Job>()
    private val shownApprovals = mutableSetOf<String>()
    private val shownQuestions = mutableSetOf<String>()
    private val questionVersions = mutableMapOf<String, Long>()
    private var questionStamp = 0L
    private var waitingEpoch = 0L
    private val reconcileMutex = Mutex()

    init {
        scope.launch {
            client.signals.collect { signal ->
                if (signal !is BridgeSignal.Event) return@collect
                val payload = signal.payload as? JsonObject ?: return@collect
                when (signal.topic) {
                    ProtocolV1.Topic.APPROVAL_REQUEST -> approval(payload)
                    ProtocolV1.Topic.QUESTION_REQUEST -> questions(payload)
                    ProtocolV1.Topic.SESSION_DELTA -> delta(payload)
                }
            }
        }
        scope.launch {
            client.link.collect { link ->
                when (link) {
                    LinkState.Connecting -> clearWaitingNotifications()
                    is LinkState.Live -> if (link.paired) reconcileQuestions()
                    else -> Unit
                }
            }
        }
    }

    fun setVisible(sessionId: String, visible: Boolean) {
        visibleSessions.update { if (visible) it + sessionId else it - sessionId }
        if (visible) {
            synchronized(lock) { turnJobs.remove(sessionId) }?.cancel()
            notifications.cancel(NotificationController.turnKey(sessionId, sync.activeHostId))
        }
    }

    fun setAppForeground(foreground: Boolean) {
        appInForeground = foreground
        if (!foreground) synchronized(lock) {
            turnJobs.values.forEach { it.cancel() }
            turnJobs.clear()
        }
    }

    internal fun isVisible(sessionId: String): Boolean = appInForeground && sessionId in visibleSessions.value

    private fun shouldNotify(event: String, session: String): Boolean =
        PushPreferencesWire.shouldDeliverLocally(sync.preferences.value, event, session)

    private fun approval(payload: JsonObject) {
        val session = payload.string("sessionId") ?: return
        val id = payload.string("id") ?: return
        val hostId = sync.activeHostId
        val key = NotificationController.approvalKey(id, hostId)
        if (payload.string("state") == "settled") {
            synchronized(lock) { shownApprovals.remove(key) }
            notifications.cancel(key)
            return
        }
        if (isVisible(session) || !shouldNotify("approval", session)) return
        synchronized(lock) { shownApprovals += key }
        notifications.showApproval(session, id, payload.string("summary") ?: "A tool needs approval", payload.string("toolName") ?: "DSH", hostId = hostId)
    }

    private fun questions(payload: JsonObject) {
        val session = payload.string("sessionId") ?: return
        val call = payload.string("callId") ?: return
        val hostId = sync.activeHostId
        val prefix = NotificationController.questionNotificationKey(session, call, "", hostId)
        val stamp = synchronized(lock) { ++questionStamp }
        val rows = payload.array("questions")?.mapNotNull { it as? JsonObject }.orEmpty()
        if (payload.string("state") == "settled") {
            synchronized(lock) {
                val affected = (shownQuestions.filter { it.startsWith(prefix) } + rows.mapNotNull { it.string("id") }.map { prefix + it }).toSet()
                affected.forEach { key ->
                    questionVersions[key] = stamp
                    shownQuestions.remove(key)
                    notifications.cancel(key)
                }
            }
            return
        }
        rows.forEach { question ->
            val id = question.string("id") ?: return@forEach
            val key = prefix + id
            val options = question.array("options")?.mapNotNull { (it as? JsonObject)?.string("label") }.orEmpty()
            val quickActions = rows.size == 1 && question.bool("multiSelect") != true && options.size <= 2
            synchronized(lock) {
                questionVersions[key] = stamp
                if (!isVisible(session) && shouldNotify("question", session)) {
                    shownQuestions += key
                    notifications.showQuestion(session, call, id, question.string("question").orEmpty(), options, quickActions, hostId = hostId)
                }
            }
        }
    }

    private suspend fun reconcileQuestions() = reconcileMutex.withLock {
        if (!client.hostCapabilities.value.contains(ProtocolV1.Capability.QUESTION_LIST)) return@withLock
        val hostId = sync.activeHostId
        val started = synchronized(lock) { questionStamp to waitingEpoch }
        val answer = try {
            client.request(ProtocolV1.Method.QUESTION_LIST)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return@withLock
        }
        if (answer.bool("complete") != true) return@withLock
        val rows = answer.array("questions") ?: return@withLock
        val listed = mutableSetOf<String>()
        val payloads = mutableListOf<JsonObject>()
        for (value in rows) {
            val row = value as? JsonObject ?: return@withLock
            val payload = row.obj("payload") ?: return@withLock
            val session = payload.string("sessionId") ?: return@withLock
            val call = payload.string("callId") ?: return@withLock
            if (payload.string("state") == "settled") return@withLock
            if (row.string("key") != "$session/$call" || row.string("sessionId") != session) return@withLock
            val questions = payload.array("questions") ?: return@withLock
            for (item in questions) {
                val question = item as? JsonObject ?: return@withLock
                val id = question.string("id") ?: return@withLock
                if (!listed.add(NotificationController.questionNotificationKey(session, call, id, hostId))) return@withLock
            }
            payloads += payload
        }
        if (hostId != sync.activeHostId) return@withLock
        payloads.forEach { replayQuestions(it, started.first, started.second, hostId) }
        synchronized(lock) {
            if (started.second == waitingEpoch) {
                val stale = shownQuestions.filter { it !in listed && (questionVersions[it] ?: 0L) <= started.first }
                stale.forEach { key ->
                    shownQuestions.remove(key)
                    notifications.cancel(key)
                }
            }
        }
    }

    private fun replayQuestions(payload: JsonObject, started: Long, epoch: Long, hostId: String?) {
        val session = payload.string("sessionId") ?: return
        val call = payload.string("callId") ?: return
        val rows = payload.array("questions")?.mapNotNull { it as? JsonObject }.orEmpty()
        rows.forEach { question ->
            val id = question.string("id") ?: return@forEach
            val key = NotificationController.questionNotificationKey(session, call, id, hostId)
            val options = question.array("options")?.mapNotNull { (it as? JsonObject)?.string("label") }.orEmpty()
            val quickActions = rows.size == 1 && question.bool("multiSelect") != true && options.size <= 2
            synchronized(lock) {
                val freshLiveEventWon = (questionVersions[key] ?: 0L) > started
                if (epoch == waitingEpoch && !freshLiveEventWon && !isVisible(session) && shouldNotify("question", session)) {
                    shownQuestions += key
                    notifications.showQuestion(session, call, id, question.string("question").orEmpty(), options, quickActions, hostId = hostId)
                }
            }
        }
    }

    private fun clearWaitingNotifications() {
        synchronized(lock) {
            waitingEpoch += 1
            questionVersions.clear()
            (shownApprovals + shownQuestions).forEach(notifications::cancel)
            shownApprovals.clear()
            shownQuestions.clear()
        }
    }

    private fun delta(payload: JsonObject) {
        val session = payload.string("sessionId") ?: return
        synchronized(lock) { turnJobs.remove(session) }?.cancel()
        if (payload.string("kind") != "turn-end" || isVisible(session)) return
        val hostId = sync.activeHostId
        val failed = payload.string("reason") != "completed"
        lateinit var job: Job
        job = scope.launch {
            delay(1_500)
            if (hostId == sync.activeHostId && !isVisible(session) && shouldNotify("turn", session)) {
                if (failed) notifications.showTurn(session, "Session ended with an error", "Open Whale to inspect the host state", hostId)
                else notifications.showTurn(session, "Session finished", "A DSH session is ready for your review", hostId)
            }
            synchronized(lock) { if (turnJobs[session] === job) turnJobs.remove(session) }
        }
        synchronized(lock) { turnJobs[session] = job }
    }
}
