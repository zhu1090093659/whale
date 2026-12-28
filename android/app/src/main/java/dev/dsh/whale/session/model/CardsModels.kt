package dev.dsh.whale.session.model

import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class QuestionOption(val label: String, val description: String? = null)

data class RemoteQuestion(
    val id: String,
    val question: String,
    val header: String? = null,
    val detail: String? = null,
    val options: List<QuestionOption> = emptyList(),
    val multiSelect: Boolean = false,
)

data class QuestionRequest(
    val sessionID: String,
    val callID: String,
    val state: String,
    val questions: List<RemoteQuestion>,
    val expiresAt: Double? = null, // epoch milliseconds when present
) {
    val isContinued: Boolean get() = state == STATE_CONTINUED
    val key: String get() = "$sessionID/$callID"

    companion object {
        const val STATE_OPEN = "open"
        const val STATE_CONTINUED = "continued"
        const val STATE_SETTLED = "settled"
    }
}

data class QuestionAnswer(
    val id: String,
    val selected: List<String> = emptyList(),
    val custom: String? = null,
)

object Questions {
    val listRequest: JsonObject = buildJsonObject {}

    fun parseRequest(payload: JsonObject): QuestionRequest? {
        val sessionID = payload.string("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
        val callID = payload.string("callId")?.takeIf { it.isNotEmpty() } ?: return null
        val questions = payload.array("questions")?.mapNotNull { question(it) } ?: emptyList()
        return QuestionRequest(
            sessionID = sessionID,
            callID = callID,
            state = payload.string("state") ?: QuestionRequest.STATE_OPEN,
            questions = questions,
            expiresAt = payload["expiresAt"].doubleOrNull,
        )
    }

    data class PendingRow(val request: QuestionRequest, val payload: JsonObject)

    data class PendingList(val rows: List<PendingRow>, val complete: Boolean, val unreadable: Int) {
        val isUsableForReconciliation: Boolean get() = complete && unreadable == 0
        val keys: Set<String> get() = rows.map { it.request.key }.toSet()
    }

    fun parseList(answer: JsonObject): PendingList? {
        val array = answer.array("questions") ?: return null
        val rows = ArrayList<PendingRow>()
        var unreadable = 0
        val seen = HashSet<String>()
        for (value in array) {
            val obj = value as? JsonObject
            val payload = obj?.obj("payload")
            val request = payload?.let { parseRequest(it) }
            if (obj == null || payload == null || request == null ||
                request.state == QuestionRequest.STATE_SETTLED || !seen.add(request.key)
            ) {
                unreadable += 1
                continue
            }
            val key = obj.string("key")?.takeIf { it.isNotEmpty() }
            if (key != null && key != request.key) {
                unreadable += 1
                continue
            }
            val session = obj.string("sessionId")?.takeIf { it.isNotEmpty() }
            if (session != null && session != request.sessionID) {
                unreadable += 1
                continue
            }
            rows.add(PendingRow(request, payload))
        }
        return PendingList(rows, answer.bool("complete") ?: false, unreadable)
    }

    fun answerRequest(sessionID: String, callID: String, answers: List<QuestionAnswer>): JsonObject = buildJsonObject {
        put("sessionId", sessionID)
        put("callId", callID)
        put("answers", JsonArray(answers.map { answer ->
            buildJsonObject {
                put("id", answer.id)
                put("selected", JsonArray(answer.selected.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                if (!answer.custom.isNullOrEmpty()) put("custom", answer.custom)
            }
        }))
    }

    private fun question(value: JsonElement): RemoteQuestion? {
        val obj = value as? JsonObject ?: return null
        val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return null
        val options = obj.array("options")?.mapNotNull { o ->
            (o as? JsonObject)?.let { opt ->
                val label = opt.string("label")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                QuestionOption(label, opt.string("description"))
            }
        }.orEmpty()
        return RemoteQuestion(
            id = id,
            question = obj.string("question") ?: "",
            header = obj.string("header"),
            detail = obj.string("detail"),
            options = options,
            multiSelect = obj.bool("multiSelect") ?: false,
        )
    }

    fun isNoLongerAnswerable(error: Throwable): Boolean =
        error.bridgeCodeOrNull() == ProtocolV1.Code.QUESTION_UNKNOWN

    private fun Throwable.bridgeCodeOrNull(): String? =
        (this as? dev.dsh.whale.core.BridgeRequestFailure.Refused)?.failure?.code
}

data class ApprovalPrompt(
    val id: String,
    val sessionID: String,
    val summary: String,
    val toolName: String,
    val state: String = OPEN_STATE,
    val callId: String? = null,
    val reason: String? = null,
    val createdAt: Long? = null,
) {
    val isSettled: Boolean get() = state == SETTLED_STATE

    companion object {
        const val OPEN_STATE = "open"
        const val SETTLED_STATE = "settled"
        const val TIMEOUT_MS = 120_000L
        const val ALLOWED_ONCE = "allowed-once"
        const val REJECTED = "rejected"
        val DECISIONS = setOf(ALLOWED_ONCE, REJECTED)

        fun parse(payload: JsonObject): ApprovalPrompt = ApprovalPrompt(
            id = payload.string("id") ?: "",
            sessionID = payload.string("sessionId") ?: "",
            summary = payload.string("summary") ?: SessionStrings.APPROVAL_FALLBACK_SUMMARY,
            toolName = payload.string("toolName") ?: "",
            state = payload.string("state") ?: OPEN_STATE,
            callId = payload.string("callId")?.takeIf { it.isNotEmpty() },
            reason = payload.string("reason")?.takeIf { it.isNotEmpty() },
            createdAt = payload["createdAt"].doubleOrNull?.toLong(),
        )
    }
}

object ApprovalListAnswer {
    data class Pending(val rows: List<ApprovalPrompt>, val complete: Boolean) {
        val isUsableForReconciliation: Boolean get() = complete
        val ids: Set<String> get() = rows.mapTo(HashSet()) { it.id }
    }

    fun request(): JsonObject = buildJsonObject {}

    fun parse(payload: JsonObject): Pending? {
        val array = payload.array("approvals") ?: return null
        val rows = array.mapNotNull { (it as? JsonObject)?.let(ApprovalPrompt::parse) }
            .filter { it.id.isNotEmpty() && it.sessionID.isNotEmpty() && !it.isSettled }
        return Pending(rows, complete = payload.bool("complete") == true)
    }
}

data class UISurface(
    val sessionId: String,
    val callId: String,
    val state: State,
    val title: String? = null,
    val html: String,
    val height: Double? = null,
    val expiresAt: Double? = null, // epoch milliseconds
) {
    enum class State(val wire: String) {
        OPEN("open"), SETTLED("settled");

        companion object {
            fun fromWire(raw: String?): State? = entries.firstOrNull { it.wire == raw }
        }
    }

    val key: String get() = "$sessionId/$callId"
}

object UISurfaces {
    val listRequest: JsonObject = buildJsonObject {}
    const val MAX_HTML_BYTES = 256 * 1024
    const val MAX_EVENT_PAYLOAD_BYTES = 8 * 1024

    fun parseRequest(payload: JsonObject): UISurface? {
        val sessionId = payload.string("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
        val callId = payload.string("callId")?.takeIf { it.isNotEmpty() } ?: return null
        val state = UISurface.State.fromWire(payload.string("state")) ?: return null
        return UISurface(
            sessionId = sessionId,
            callId = callId,
            state = state,
            title = payload.string("title")?.takeIf { it.isNotEmpty() },
            html = payload.string("html") ?: "",
            height = payload["height"].doubleOrNull,
            expiresAt = payload["expiresAt"].doubleOrNull,
        )
    }

    data class PendingRow(val surface: UISurface, val payload: JsonObject)

    data class PendingList(val rows: List<PendingRow>, val complete: Boolean, val unreadable: Int) {
        val isUsableForReconciliation: Boolean get() = complete && unreadable == 0
        val keys: Set<String> get() = rows.map { it.surface.key }.toSet()
    }

    fun parseList(answer: JsonObject): PendingList? {
        val array = answer.array("cards") ?: return null
        val rows = ArrayList<PendingRow>()
        var unreadable = 0
        val seen = HashSet<String>()
        for (value in array) {
            val obj = value as? JsonObject
            val payload = obj?.obj("payload")
            val surface = payload?.let { parseRequest(it) }
            if (obj == null || payload == null || surface == null ||
                surface.state == UISurface.State.SETTLED || !seen.add(surface.key)
            ) {
                unreadable += 1
                continue
            }
            val key = obj.string("key")?.takeIf { it.isNotEmpty() }
            if (key != null && key != surface.key) {
                unreadable += 1
                continue
            }
            val session = obj.string("sessionId")?.takeIf { it.isNotEmpty() }
            if (session != null && session != surface.sessionId) {
                unreadable += 1
                continue
            }
            rows.add(PendingRow(surface, payload))
        }
        return PendingList(rows, answer.bool("complete") ?: false, unreadable)
    }

    fun eventRequest(sessionId: String, callId: String, type: String, payload: JsonElement?): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("callId", callId)
        put("event", buildJsonObject {
            put("type", type)
            if (payload != null) put("payload", payload)
        })
    }

    fun eventPayloadBytes(payload: JsonElement?): Int =
        payload?.toString()?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0

    fun isNoLongerLive(error: Throwable): Boolean {
        val code = (error as? dev.dsh.whale.core.BridgeRequestFailure.Refused)?.failure?.code ?: return false
        return code == ProtocolV1.Code.UI_UNKNOWN || code == ProtocolV1.Code.UI_SETTLED
    }
}

data class PendingInbox(
    val questions: List<Item>,
    val approvals: List<Item>,
    val waitingSessionIDs: Set<String>,
    val runningCount: Int,
) {
    enum class Kind(val raw: String) { QUESTION("question"), APPROVAL("approval") }

    data class Item(
        val kind: Kind,
        val key: String,
        val sessionID: String,
        val sessionLabel: String,
        val headline: String,
        val detail: String? = null,
    ) {
        val id: String get() = "${kind.raw}/$key"
    }

    val waitingCount: Int get() = waitingSessionIDs.size
    val isEmpty: Boolean get() = questions.isEmpty() && approvals.isEmpty()
    fun isWaiting(sessionID: String): Boolean = sessionID in waitingSessionIDs
    val items: List<Item> get() = questions + approvals

    companion object {
        fun build(
            sessions: List<RemoteSession>,
            questions: List<QuestionRequest>,
            approvals: List<ApprovalPrompt>,
            names: Map<String, String>,
            run: SessionRun,
        ): PendingInbox {
            val byID = sessions.associateBy { it.id }
            val waiting = LinkedHashSet<String>()
            fun label(sessionID: String): String {
                byID[sessionID]?.let { return Roster.label(it, names) }
                return names[sessionID]?.trim()?.takeIf { it.isNotEmpty() } ?: SessionStrings.UNTITLED_SESSION
            }
            val questionItems = questions.map { request ->
                waiting.add(request.sessionID)
                val count = request.questions.size
                Item(
                    Kind.QUESTION, request.key, request.sessionID, label(request.sessionID),
                    headline(of = request), if (count > 1) "Question 1 of $count" else null,
                )
            }
            val newest = LinkedHashMap<String, ApprovalPrompt>()
            for (approval in approvals) {
                waiting.add(approval.sessionID)
                newest[approval.sessionID] = approval
            }
            val approvalItems = newest.values.map { approval ->
                val tool = approval.toolName.trim()
                Item(
                    Kind.APPROVAL, approval.id, approval.sessionID, label(approval.sessionID),
                    approval.summary.trim().ifEmpty { SessionStrings.APPROVAL_FALLBACK_SUMMARY },
                    tool.ifEmpty { null },
                )
            }
            val running = sessions.count { it.archived != true && run.isRunning(it.id) }
            return PendingInbox(questionItems, approvalItems, waiting, running)
        }

        private fun headline(of: QuestionRequest): String {
            for (question in of.questions) {
                val text = question.question.trim()
                if (text.isNotEmpty()) return text
            }
            return of.questions.firstOrNull()?.header?.trim()?.takeIf { it.isNotEmpty() } ?: "A question is waiting"
        }
    }
}
