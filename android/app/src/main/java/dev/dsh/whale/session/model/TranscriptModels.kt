package dev.dsh.whale.session.model

import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.int
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class StepTiming(val startedAt: Double, val firstTokenAt: Double, val completedAt: Double) {
    val decodeMilliseconds: Double get() = maxOf(0.0, completedAt - firstTokenAt)
    val firstTokenDelayMilliseconds: Double get() = maxOf(0.0, firstTokenAt - startedAt)

    fun toJson(): JsonObject = buildJsonObject {
        put("startedAt", startedAt)
        put("firstTokenAt", firstTokenAt)
        put("completedAt", completedAt)
    }

    companion object {
        fun fromJson(obj: JsonObject): StepTiming? {
            val s = obj["startedAt"].doubleOrNull ?: return null
            val f = obj["firstTokenAt"].doubleOrNull ?: return null
            val c = obj["completedAt"].doubleOrNull ?: return null
            return StepTiming(s, f, c)
        }
    }
}

data class MessageAttachment(
    val attachmentId: String,
    val mediaType: String,
    val name: String? = null,
    val byteSize: Long? = null,
) {
    val id: String get() = attachmentId
    val isFetchable: Boolean get() = attachmentId.isNotEmpty()

    fun toJson(): JsonObject = buildJsonObject {
        put("attachmentId", attachmentId)
        put("mediaType", mediaType)
        if (name != null) put("name", name)
        byteSize?.let { put("bytes", it) }
    }

    companion object {
        fun fromJson(obj: JsonObject): MessageAttachment? {
            val id = obj.string("attachmentId") ?: return null
            return MessageAttachment(id, obj.string("mediaType") ?: "", obj.string("name"), obj["bytes"].longOrNull)
        }
    }
}

data class TokenUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val cacheReadTokens: Int? = null,
    val cacheWriteTokens: Int? = null,
    val reasoningTokens: Int? = null,
) {
    val isEmpty: Boolean
        get() = inputTokens == null && outputTokens == null && totalTokens == null &&
            cacheReadTokens == null && cacheWriteTokens == null && reasoningTokens == null

    val countedTotal: Int?
        get() = totalTokens ?: if (inputTokens != null && outputTokens != null) inputTokens + outputTokens else null

    val promptSide: Int?
        get() {
            val parts = listOfNotNull(inputTokens, cacheReadTokens, cacheWriteTokens)
            return if (parts.isEmpty()) null else parts.sum()
        }

    fun toJson(): JsonObject = buildJsonObject {
        inputTokens?.let { put("inputTokens", it) }
        outputTokens?.let { put("outputTokens", it) }
        totalTokens?.let { put("totalTokens", it) }
        cacheReadTokens?.let { put("cacheReadTokens", it) }
        cacheWriteTokens?.let { put("cacheWriteTokens", it) }
        reasoningTokens?.let { put("reasoningTokens", it) }
    }

    companion object {
        fun parse(p: JsonObject): TokenUsage = TokenUsage(
            inputTokens = p.int("inputTokens"),
            outputTokens = p.int("outputTokens"),
            totalTokens = p.int("totalTokens"),
            cacheReadTokens = p.int("cacheReadTokens"),
            cacheWriteTokens = p.int("cacheWriteTokens"),
            reasoningTokens = p.int("reasoningTokens"),
        )
    }
}

data class UsageUpdate(
    val usage: TokenUsage,
    val turn: Int? = null,
    val step: Int? = null,
    val timing: StepTiming? = null,
) {
    companion object {
        fun parse(payload: JsonObject): UsageUpdate? {
            val block = payload.obj("usage") ?: return null
            val usage = TokenUsage.parse(block)
            if (usage.isEmpty) return null
            return UsageUpdate(usage, payload.int("turn"), payload.int("step"))
        }
    }
}

data class UsageTotals(
    val turn: Int? = null,
    val step: Int? = null,
    val cumulativeTokens: Int? = null,
    val cacheReadTokens: Int? = null,
    val promptTokens: Int? = null,
    val outputTokens: Int? = null,
    val contextTokens: Int? = null,
    val lastTotal: Int? = null,
    val turnCount: Int = 0,
    val stepCount: Int = 0,
    val decodeTokens: Int = 0,
    val decodeMilliseconds: Double = 0.0,
    val seenTurns: Set<Int> = emptySet(),
) {
    val isEmpty: Boolean get() = cumulativeTokens == null && contextTokens == null && turn == null && step == null

    val cacheShare: Double?
        get() {
            val cr = cacheReadTokens ?: return null
            val prompt = promptTokens ?: return null
            if (prompt <= 0) return null
            return (cr.toDouble() / prompt.toDouble()).coerceIn(0.0, 1.0)
        }

    val tokensPerSecond: Double?
        get() = if (decodeMilliseconds > 0 && decodeTokens > 0) decodeTokens / (decodeMilliseconds / 1_000.0) else null

    fun fold(update: UsageUpdate): UsageTotals {
        var nextTurn = turn
        var nextTurnCount = turnCount
        var nextSeen = seenTurns
        update.turn?.let { t ->
            nextTurn = t
            if (t !in seenTurns) {
                nextSeen = seenTurns + t
                nextTurnCount = nextSeen.size
            }
        }
        val nextStep = update.step ?: step
        val nextStepCount = if (update.step != null) stepCount + 1 else stepCount
        val timing = update.timing
        val written = update.usage.outputTokens
        val nextDecodeMs = if (timing != null && written != null) decodeMilliseconds + timing.decodeMilliseconds else decodeMilliseconds
        val nextDecodeTokens = if (timing != null && written != null) decodeTokens + written else decodeTokens
        val counted = update.usage.countedTotal
        val nextCumulative = if (counted != null) (cumulativeTokens ?: 0) + counted else cumulativeTokens
        val nextLastTotal = counted ?: lastTotal
        val nextCache = update.usage.cacheReadTokens?.let { (cacheReadTokens ?: 0) + it } ?: cacheReadTokens
        val prompt = update.usage.promptSide
        val nextContext = prompt ?: contextTokens
        val nextPrompt = if (prompt != null) (promptTokens ?: 0) + prompt else promptTokens
        val nextOutput = if (written != null) (outputTokens ?: 0) + written else outputTokens
        return copy(
            turn = nextTurn, step = nextStep, cumulativeTokens = nextCumulative,
            cacheReadTokens = nextCache, promptTokens = nextPrompt, outputTokens = nextOutput,
            contextTokens = nextContext, lastTotal = nextLastTotal, turnCount = nextTurnCount,
            stepCount = nextStepCount, decodeTokens = nextDecodeTokens, decodeMilliseconds = nextDecodeMs,
            seenTurns = nextSeen,
        )
    }

    companion object {
        fun foldedFrom(rows: List<TranscriptItem>): UsageTotals {
            var totals = UsageTotals()
            for (row in rows) {
                row.usage?.let { totals = totals.fold(UsageUpdate(it, row.turn, row.step, row.timing)) }
            }
            return totals
        }
    }
}

class TurnCursor(
    var turn: Int? = null,
    var insideTurn: Boolean = false,
) {
    fun rebase(maxTurn: Int?) {
        if (maxTurn != null) turn = maxTurn
        insideTurn = false
    }

    fun fold(usageTurn: Int?) {
        if (usageTurn == null) return
        turn = usageTurn
        insideTurn = true
    }

    fun liveActivity() {
        insideTurn = true
    }

    fun liveUserMessage(): Int? = if (!insideTurn) openedTurn() else turn
    fun turnEnded() { insideTurn = false }

    fun openedTurn(): Int? {
        val next = (turn ?: -1) + 1
        turn = next
        insideTurn = true
        return next
    }

    fun copy(): TurnCursor = TurnCursor(turn, insideTurn)
}

data class TaskMessage(
    val kind: Kind,
    val peerSessionId: String? = null,
    val form: String? = null,
    val sourceKind: String? = null,
    val toolName: String? = null,
    val callId: String? = null,
    val count: Int = 1,
    val seqs: List<Long> = emptyList(),
) {
    enum class Kind { RELAY, NOTICE, SENT }
    enum class Direction { INBOUND, OUTBOUND }

    val direction: Direction get() = if (kind == Kind.SENT) Direction.OUTBOUND else Direction.INBOUND
    val isNotice: Boolean get() = kind == Kind.NOTICE
    val isMerged: Boolean get() = count > 1

    fun covers(seq: Long?): Boolean = seq != null && seq in seqs

    fun merging(seq: Long?): TaskMessage = copy(count = count + 1, seqs = if (seq != null) seqs + seq else seqs)
    fun recording(seq: Long?): TaskMessage = copy(seqs = if (seq != null) seqs + seq else seqs)

    fun canMerge(with: TaskMessage): Boolean {
        if (kind != Kind.RELAY || with.kind != Kind.RELAY || direction != with.direction) return false
        return peerSessionId != null && peerSessionId == with.peerSessionId
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind.name.lowercase())
        peerSessionId?.let { put("peerSessionId", it) }
        form?.let { put("form", it) }
        sourceKind?.let { put("sourceKind", it) }
        toolName?.let { put("toolName", it) }
        callId?.let { put("callId", it) }
        put("count", count)
        put("seqs", JsonArray(seqs.map { JsonPrimitive(it) }))
    }

    data class Sent(val message: TaskMessage, val text: String)

    companion object {
        const val OUTBOUND_TOOL_NAME = "send_message"
        fun isOutboundTool(name: String): Boolean = name == OUTBOUND_TOOL_NAME

        fun inbound(actor: MessageActor?, form: String?, text: String): TaskMessage? {
            if (actor == null || actor.kind != MessageActor.Kind.AGENT || text.isEmpty()) return null
            return TaskMessage(
                kind = if (actor.isSettleNotice) Kind.NOTICE else Kind.RELAY,
                peerSessionId = actor.sessionId,
                form = form?.takeIf { it.isNotEmpty() },
                sourceKind = actor.sourceKind,
            )
        }

        fun outbound(name: String, arguments: JsonElement?, callId: String?): Sent? {
            if (!isOutboundTool(name)) return null
            val args = arguments.objectOrNullSafe()
            return Sent(
                TaskMessage(
                    kind = Kind.SENT,
                    peerSessionId = args?.string("agent_id")?.takeIf { it.isNotEmpty() },
                    sourceKind = "tool",
                    toolName = name,
                    callId = callId?.takeIf { it.isNotEmpty() },
                ),
                text = args?.string("message") ?: "",
            )
        }

        fun arguments(value: JsonElement?): JsonObject? {
            if (value == null) return null
            (value as? JsonObject)?.let { return it }
            val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (raw.isEmpty()) return null
            return runCatching { WireJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }

        private fun JsonElement?.objectOrNullSafe(): JsonObject? = this as? JsonObject

        fun fromJson(obj: JsonObject): TaskMessage? {
            val kind = when (obj.string("kind")) {
                "relay" -> Kind.RELAY
                "notice" -> Kind.NOTICE
                "sent" -> Kind.SENT
                else -> return null
            }
            return TaskMessage(
                kind = kind,
                peerSessionId = obj.string("peerSessionId"),
                form = obj.string("form"),
                sourceKind = obj.string("sourceKind"),
                toolName = obj.string("toolName"),
                callId = obj.string("callId"),
                count = obj.int("count") ?: 1,
                seqs = obj.array("seqs")?.mapNotNull { it.longOrNull } ?: emptyList(),
            )
        }
    }
}

data class JobNotice(
    val id: String,
    val kind: String = "",
    val label: String = "",
    val status: JobStatus? = null,
    val detail: String? = null,
) {
    val subject: String get() = label.ifEmpty { id }
    val isTruncated: Boolean get() = label.isEmpty() && status == null

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("kind", kind)
        put("label", label)
        status?.let { put("status", it.word) }
        detail?.let { put("detail", it) }
    }

    companion object {
        const val SOURCE_KIND = "tool-jobs"
        private const val PREFIX = "background job "
        private const val STATUS_MARK = "[status: "
        private const val INSTRUCTION = "Read its output with job_output."
        private const val TRUNCATION_MARK = "[notice truncated]"
        private const val TRUNCATED_INSTRUCTION = "Done; job_output."
        private const val FINISHED_MARK = " finished"

        fun matching(sourceKind: String?, text: String): JobNotice? =
            if (sourceKind == SOURCE_KIND) parse(text) else null

        fun parse(text: String): JobNotice? {
            val trimmed = text.trim()
            if (!trimmed.startsWith(PREFIX)) return null
            var rest = trimmed.removePrefix(PREFIX)
            val idEnd = rest.indexOfFirst { it == ' ' || it == '\n' }
            if (idEnd <= 0) return null
            val id = rest.substring(0, idEnd)
            rest = rest.substring(idEnd).trimStart()
            if (rest.startsWith(TRUNCATION_MARK)) {
                if (!rest.endsWith(TRUNCATED_INSTRUCTION)) return null
                return JobNotice(id = id)
            }
            var core = (if (rest.endsWith(INSTRUCTION)) rest.dropLast(INSTRUCTION.length) else rest).trim()
            if (core.endsWith(".")) core = core.dropLast(1)
            val mark = core.lastIndexOf(STATUS_MARK)
            if (!core.endsWith("]") || mark < 0) return null
            val state = core.substring(mark + STATUS_MARK.length, core.length - 1)
            var summary = core.substring(0, mark).trimEnd()
            if (!summary.endsWith(FINISHED_MARK)) return null
            summary = summary.dropLast(FINISHED_MARK.length).trimEnd(' ')
            if (!summary.startsWith("(") || !summary.endsWith(")")) return null
            val (kind, label) = parts(summary.substring(1, summary.length - 1), ": ")
            val (word, detail) = parts(state, ", ")
            if (word.isEmpty()) return null
            return JobNotice(id, kind, label, JobStatus.fromRaw(word), detail.ifEmpty { null })
        }

        private fun parts(group: String, separator: String): Pair<String, String> {
            val trimmed = group.trim()
            val idx = trimmed.indexOf(separator)
            if (idx < 0) return trimmed to ""
            return trimmed.substring(0, idx).trim() to trimmed.substring(idx + separator.length).trim()
        }

        fun fromJson(obj: JsonObject): JobNotice? {
            val id = obj.string("id") ?: return null
            val status = obj.string("status")?.let { JobStatus.fromRaw(it) }
            return JobNotice(id, obj.string("kind") ?: "", obj.string("label") ?: "", status, obj.string("detail"))
        }
    }
}

data class MessageActor(
    val kind: Kind,
    val sourceKind: String,
    val sessionId: String? = null,
    val label: String? = null,
) {
    enum class Kind(val wire: String) {
        HUMAN("human"), AGENT("agent"), SYSTEM("system");

        companion object {
            fun fromWire(raw: String?): Kind? = entries.firstOrNull { it.wire == raw }
        }
    }

    val isSettleNotice: Boolean get() = sourceKind == SETTLED_SOURCE_KIND
    val speaksForAChild: Boolean get() = kind == Kind.AGENT && sessionId != null

    companion object {
        const val SETTLED_SOURCE_KIND = "subagent-settled"

        fun derivedFromSource(source: JsonObject?): MessageActor? {
            val sourceKind = source?.string("kind")?.takeIf { it.isNotEmpty() } ?: return null
            val sender = source.string("senderSessionId")?.takeIf { it.isNotEmpty() }
            return when (sourceKind) {
                "user", "user-approval" -> MessageActor(Kind.HUMAN, sourceKind)
                "agent-message" -> MessageActor(Kind.AGENT, sourceKind, sender)
                SETTLED_SOURCE_KIND -> MessageActor(Kind.AGENT, sourceKind, sender)
                else -> MessageActor(Kind.SYSTEM, sourceKind)
            }
        }

        fun parse(json: JsonObject): MessageActor? {
            val kind = Kind.fromWire(json.string("kind")) ?: return null
            return MessageActor(
                kind,
                json.string("sourceKind") ?: "",
                json.string("sessionId")?.takeIf { it.isNotEmpty() },
                json.string("label")?.takeIf { it.isNotEmpty() },
            )
        }

        fun from(entry: JsonObject, data: JsonObject): MessageActor? {
            val explicit = entry.obj("actor") ?: data.obj("actor")
            if (explicit != null) parse(explicit)?.let { return it }
            return derivedFromSource(data.obj("source") ?: entry.obj("source"))
        }
    }
}

/**
 * Parses the envelope rendered by dsh-im for source.kind == "im" user rows:
 * an optional <im-chat ... /> header followed by <im-message ...>escaped body</im-message> elements.
 * Pure JVM parser mirroring iOS IMMessageEnvelope.
 */
class ImMessageEnvelope private constructor(
    val parts: List<Part>,
) {
    data class Part(val sender: String?, val time: String?, val isSelf: Boolean, val body: String)

    companion object {
        fun parse(text: String): ImMessageEnvelope? {
            val parts = ArrayList<Part>()
            var cursor = 0
            while (true) {
                val open = text.indexOf("<im-message", cursor)
                if (open < 0) break
                val afterName = open + "<im-message".length
                val boundary = text.getOrNull(afterName)
                if (boundary == null || (boundary != '>' && !boundary.isWhitespace())) {
                    cursor = afterName
                    continue
                }
                val tagEnd = text.indexOf('>', afterName)
                if (tagEnd < 0) break
                val attrs = text.substring(afterName, tagEnd)
                val bodyStart = tagEnd + 1
                val close = text.indexOf("</im-message>", bodyStart)
                if (close < 0) break
                parts += Part(
                    sender = attribute("from", attrs)?.let(::unescape),
                    time = attribute("time", attrs),
                    isSelf = attribute("self", attrs) == "true",
                    body = unescape(text.substring(bodyStart, close)).trim(),
                )
                cursor = close + "</im-message>".length
            }
            return if (parts.isEmpty()) null else ImMessageEnvelope(parts)
        }

        fun isHumanUser(text: String): Boolean {
            val env = parse(text) ?: return true
            return env.parts.any { !it.isSelf }
        }

        fun displayBody(text: String): String {
            val env = parse(text) ?: return text
            val bodies = env.parts.map { it.body }.filter { it.isNotEmpty() }
            return if (bodies.isEmpty()) text else bodies.joinToString("\n")
        }

        private fun attribute(name: String, attributes: String): String? {
            var i = 0
            val n = attributes.length
            while (i < n) {
                while (i < n && attributes[i].isWhitespace()) i++
                val eq = attributes.indexOf('=', i)
                if (eq < 0 || eq == i) return null
                val key = attributes.substring(i, eq)
                if (key.any { it.isWhitespace() }) return null
                val quoteIdx = eq + 1
                if (quoteIdx >= n || attributes[quoteIdx] != '"') return null
                val valueStart = quoteIdx + 1
                val closeQuote = attributes.indexOf('"', valueStart)
                if (closeQuote < 0) return null
                if (key == name) return attributes.substring(valueStart, closeQuote)
                i = closeQuote + 1
            }
            return null
        }

        private fun unescape(value: String): String =
            if (!value.contains('&')) value else value
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&amp;", "&")
    }
}

data class TranscriptItem(
    val kind: Kind,
    val text: String,
    val id: String = UUID.randomUUID().toString(),
    val callId: String = "",
    val toolName: String = "",
    val isError: Boolean = false,
    val streaming: Boolean = false,
    val fromPerson: Boolean? = null,
    val seq: Long? = null,
    val turn: Int? = null,
    val delivery: Delivery? = null,
    val card: ToolCard? = null,
    val attachments: List<MessageAttachment>? = null,
    val time: Double? = null,
    val totalTokens: Int? = null,
    val usage: TokenUsage? = null,
    val step: Int? = null,
    val timing: StepTiming? = null,
    val sourceKind: String? = null,
    val task: TaskMessage? = null,
    val jobNotice: JobNotice? = null,
    val deliveryFailure: String? = null,
    val outboxEntryId: String? = null,
    val messageId: String? = null,
    val requestId: String? = null,
    val fileAttachments: List<MessageAttachment> = emptyList(),
) {
    enum class Kind(val wire: String) {
        USER("user"), ASSISTANT("assistant"), REASONING("reasoning"),
        TOOL_CALL("tool-call"), TOOL_RESULT("tool-result"), NOTICE("notice");

        companion object {
            fun fromWire(w: String): Kind? = entries.firstOrNull { it.wire == w }
        }
    }

    enum class Delivery { QUEUED, FAILED }

    enum class Author(val label: String) {
        PERSON("You"), AGENT("Agent"), TOOL("Tool"), HOST("Host");
    }

    val isFromPerson: Boolean get() = fromPerson == true
    val displayText: String get() = if (sourceKind == "im") ImMessageEnvelope.displayBody(text) else text
    val isLiveThought: Boolean get() = kind == Kind.REASONING && streaming
    val attachmentList: List<MessageAttachment> get() = attachments ?: emptyList()
    val header: String get() = listOf(toolName, callId).filter { it.isNotEmpty() }.joinToString(" ")

    fun isExpanded(byOperator: Boolean?): Boolean = kind != Kind.REASONING || (byOperator ?: streaming)

    val author: Author
        get() {
            if (task != null) return Author.AGENT
            return when (sourceKind) {
                "user", "user-approval" ->
                    if (InjectedContext.isInjected(text, sourceKind)) Author.HOST else Author.PERSON
                "ptc-mode", "tool", "tool-result", "tool-jobs" -> Author.TOOL
                "im" -> if (kind == Kind.USER && ImMessageEnvelope.isHumanUser(text)) Author.PERSON else Author.HOST
                "model", "agent-message", "subagent-settled" -> Author.AGENT
                null -> when (kind) {
                    Kind.USER -> if (isFromPerson) Author.PERSON else Author.HOST
                    Kind.ASSISTANT, Kind.REASONING -> Author.AGENT
                    Kind.TOOL_CALL, Kind.TOOL_RESULT -> Author.TOOL
                    Kind.NOTICE -> Author.HOST
                }
                else -> Author.HOST
            }
        }

    fun attaching(result: String, isError: Boolean, meta: JsonObject?): TranscriptItem {
        val newCard = if (task == null && !TaskMessage.isOutboundTool(toolName)) {
            ToolPresenters.card(ToolCallInput(toolName, text, result, isError, true, meta))
        } else {
            card
        }
        return copy(isError = isError, streaming = false, card = newCard)
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("kind", kind.wire)
        put("text", text)
        put("callId", callId)
        put("toolName", toolName)
        put("isError", isError)
        put("streaming", streaming)
        fromPerson?.let { put("fromPerson", it) }
        seq?.let { put("seq", it) }
        turn?.let { put("turn", it) }
        delivery?.let { put("delivery", it.name.lowercase()) }
        card?.let { put("card", ToolCardCodec.toJson(it)) }
        attachments?.let { put("attachments", JsonArray(it.map { a -> a.toJson() })) }
        time?.let { put("time", it) }
        totalTokens?.let { put("totalTokens", it) }
        usage?.let { put("usage", it.toJson()) }
        step?.let { put("step", it) }
        timing?.let { put("timing", it.toJson()) }
        sourceKind?.let { put("sourceKind", it) }
        task?.let { put("task", it.toJson()) }
        jobNotice?.let { put("jobNotice", it.toJson()) }
        deliveryFailure?.let { put("deliveryFailure", it) }
        outboxEntryId?.let { put("outboxEntryId", it) }
        messageId?.let { put("messageId", it) }
        requestId?.let { put("requestId", it) }
        if (fileAttachments.isNotEmpty()) put("fileAttachments", JsonArray(fileAttachments.map { it.toJson() }))
    }

    companion object {
        fun fromJson(obj: JsonObject): TranscriptItem? {
            val kind = Kind.fromWire(obj.string("kind") ?: "") ?: return null
            val delivery = when (obj.string("delivery")) {
                "queued" -> Delivery.QUEUED
                "failed" -> Delivery.FAILED
                else -> null
            }
            return TranscriptItem(
                kind = kind,
                text = obj.string("text") ?: "",
                id = obj.string("id") ?: UUID.randomUUID().toString(),
                callId = obj.string("callId") ?: "",
                toolName = obj.string("toolName") ?: "",
                isError = obj.bool("isError") ?: false,
                streaming = obj.bool("streaming") ?: false,
                fromPerson = obj.bool("fromPerson"),
                seq = obj["seq"].longOrNull,
                turn = obj.int("turn"),
                delivery = delivery,
                card = obj.obj("card")?.let { ToolCardCodec.fromJson(it) },
                attachments = obj.array("attachments")?.mapNotNull { (it as? JsonObject)?.let(MessageAttachment::fromJson) },
                time = obj["time"].doubleOrNull,
                totalTokens = obj.int("totalTokens"),
                usage = obj.obj("usage")?.let { TokenUsage.parse(it) },
                step = obj.int("step"),
                timing = obj.obj("timing")?.let { StepTiming.fromJson(it) },
                sourceKind = obj.string("sourceKind"),
                task = obj.obj("task")?.let { TaskMessage.fromJson(it) },
                jobNotice = obj.obj("jobNotice")?.let { JobNotice.fromJson(it) },
                deliveryFailure = obj.string("deliveryFailure"),
                outboxEntryId = obj.string("outboxEntryId"),
                messageId = obj.string("messageId"),
                requestId = obj.string("requestId"),
                fileAttachments = obj.array("fileAttachments")?.mapNotNull { (it as? JsonObject)?.let(MessageAttachment::fromJson) }.orEmpty(),
            )
        }
    }
}

data class SubagentThreadRow(
    val seq: Long,
    val kind: Kind,
    val text: String,
    val actor: MessageActor? = null,
    val time: Double? = null,
) {
    enum class Kind { REPLY, NOTICE }
}

data class SubagentThread(
    val childId: String,
    val callId: String? = null,
    val label: String? = null,
    val mode: String? = null,
    val state: State = State.RESTORED,
    val anchorSeq: Long = 0,
    val createdAt: Double? = null,
    val replies: List<SubagentThreadRow> = emptyList(),
    val process: List<TranscriptItem> = emptyList(),
) {
    enum class State(val wire: String) {
        RESTORED("restored"), RUNNING("running"), SETTLED("settled"), FAILED("failed");
    }

    val id: String get() = childId
    val title: String get() = label?.takeIf { it.isNotEmpty() } ?: childId.takeLast(8)
    val eventCount: Int get() = if (process.isEmpty()) replies.size else process.size
    val isLoaded: Boolean get() = process.isNotEmpty()
    val tokens: Int? get() = process.mapNotNull { it.totalTokens }.maxOrNull()

    fun elapsedMillis(nowMillis: Long): Long? {
        val created = createdAt ?: return null
        if (created <= 0) return null
        val end = if (state != State.RUNNING) {
            replies.lastOrNull { it.kind == SubagentThreadRow.Kind.NOTICE && (it.time ?: 0.0) > 0.0 }?.time
        } else {
            null
        }
        return maxOf(0L, ((end ?: nowMillis.toDouble()) - created).toLong())
    }
}

data class ThreadExpandResult(val state: SubagentThreads, val closed: List<String>)

data class SubagentThreads(
    val threads: List<SubagentThread> = emptyList(),
    val expanded: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = threads.isEmpty()

    fun threadForCall(callId: String): SubagentThread? =
        if (callId.isEmpty()) null else threads.firstOrNull { it.callId == callId }

    fun thread(childId: String): SubagentThread? =
        if (childId.isEmpty()) null else threads.firstOrNull { it.childId == childId }

    fun isExpanded(childId: String): Boolean = childId in expanded

    fun catalog(
        childId: String,
        callId: String? = null,
        label: String? = null,
        mode: String? = null,
        seq: Long = 0,
        createdAt: Double? = null,
        restored: Boolean = false,
    ): SubagentThreads {
        if (childId.isEmpty()) return this
        val index = threads.indexOfFirst { it.childId == childId }
        if (index >= 0) {
            val updated = threads.mapIndexed { i, t ->
                if (i != index) t else t.copy(
                    callId = t.callId ?: callId,
                    label = label ?: t.label,
                    mode = mode ?: t.mode,
                    createdAt = createdAt ?: t.createdAt,
                    state = if (t.state == SubagentThread.State.RESTORED && !restored) SubagentThread.State.RUNNING else t.state,
                )
            }
            return copy(threads = updated)
        }
        val added = SubagentThread(
            childId = childId, callId = callId, label = label, mode = mode,
            state = if (restored) SubagentThread.State.RESTORED else SubagentThread.State.RUNNING,
            anchorSeq = seq, createdAt = createdAt,
        )
        return copy(threads = threads + added)
    }

    fun reply(childId: String, seq: Long, text: String, actor: MessageActor? = null, time: Double? = null): SubagentThreads {
        if (childId.isEmpty() || text.isEmpty()) return this
        val index = threads.indexOfFirst { it.childId == childId }
        if (index < 0) {
            val created = SubagentThread(
                childId = childId, state = SubagentThread.State.RUNNING, anchorSeq = seq,
                replies = listOf(SubagentThreadRow(seq, SubagentThreadRow.Kind.REPLY, text, actor, time)),
            )
            return copy(threads = threads + created)
        }
        if (threads[index].replies.any { it.seq == seq }) return this
        return copy(
            threads = threads.mapIndexed { i, t ->
                if (i == index) t.copy(replies = t.replies + SubagentThreadRow(seq, SubagentThreadRow.Kind.REPLY, text, actor, time)) else t
            },
        )
    }

    fun settle(childId: String, seq: Long, text: String, time: Double? = null): SubagentThreads {
        if (childId.isEmpty()) return this
        val index = threads.indexOfFirst { it.childId == childId }
        if (index < 0) return this
        return copy(
            threads = threads.mapIndexed { i, t ->
                if (i != index) t else t.copy(
                    replies = if (t.replies.none { it.seq == seq }) {
                        t.replies + SubagentThreadRow(seq, SubagentThreadRow.Kind.NOTICE, text, time = time)
                    } else t.replies,
                    state = if (t.state != SubagentThread.State.FAILED) SubagentThread.State.SETTLED else t.state,
                )
            },
        )
    }

    fun settleUnattributed(seq: Long, text: String): SubagentThreads {
        val running = threads.filter { it.state == SubagentThread.State.RUNNING }
        if (running.size != 1) return this
        return settle(running.first().childId, seq, text)
    }

    fun failed(callId: String): SubagentThreads {
        val index = threads.indexOfFirst { it.callId == callId }
        if (index < 0) return this
        return copy(threads = threads.mapIndexed { i, t -> if (i == index) t.copy(state = SubagentThread.State.FAILED) else t })
    }

    fun attach(process: List<TranscriptItem>, childId: String): SubagentThreads {
        if (thread(childId) == null) return this
        return copy(threads = threads.map { if (it.childId == childId) it.copy(process = process) else it })
    }

    fun expand(childId: String): ThreadExpandResult {
        if (thread(childId) == null || childId in expanded) return ThreadExpandResult(this, emptyList())
        val nextExpanded = (expanded + childId).toMutableList()
        val closed = ArrayList<String>()
        while (nextExpanded.size > CONCURRENT_LIMIT) closed.add(nextExpanded.removeAt(0))
        return ThreadExpandResult(copy(expanded = nextExpanded), closed)
    }

    fun collapse(childId: String): SubagentThreads = copy(expanded = expanded.filterNot { it == childId })

    fun merge(incoming: List<SubagentThread>): SubagentThreads {
        var current = threads
        for (thread in incoming) {
            val index = current.indexOfFirst { it.childId == thread.childId }
            if (index < 0) {
                current = current + thread
                continue
            }
            current = current.mapIndexed { i, existing ->
                if (i != index) existing else existing.copy(
                    callId = existing.callId ?: thread.callId,
                    label = existing.label ?: thread.label,
                    mode = existing.mode ?: thread.mode,
                    createdAt = existing.createdAt ?: thread.createdAt,
                    replies = if (existing.replies.isEmpty()) thread.replies else existing.replies,
                    state = if (existing.state == SubagentThread.State.RESTORED && thread.state != SubagentThread.State.RESTORED) {
                        thread.state
                    } else existing.state,
                )
            }
        }
        return copy(threads = current)
    }

    companion object {
        const val CONCURRENT_LIMIT = 3
    }
}

data class InjectedContext(
    val kind: Kind,
    val body: String,
    val skill: LoadedSkill? = null,
) {
    enum class Kind(val rawValue: String, val label: String) {
        WORKSPACE_INSTRUCTIONS("workspace-instructions", "Workspace instructions"),
        RUNTIME_CONTEXT("runtime-context", "Runtime context"),
        SKILLS_CATALOG("skills-catalog", "Skills"),
        SKILL_CONTENT("skill-content", "Skill"),
        TOOL_LIST("tool-list", "Tools"),
        WORKING_CONTEXT("working-context", "Working context"),
        COMPACTION_CHECKPOINT("compact-checkpoint", "Checkpoint"),
        WORKING_DIRECTORY("working-directory", "Working directory"),
        MODEL_SELECTION("model-selection", "Model change"),
        REPEAT_TOOL_REMINDER("repeat-tool-reminder", "Repeated tool call"),
        PLAN_MODE("plan-mode", "Plan mode"),
        SYSTEM_REMINDER("system-reminder", "System reminder");
    }

    data class LoadedSkill(val name: String, val description: String)

    val title: String get() = skill?.name ?: kind.label
    val summary: String
        get() {
            if (body.isEmpty()) return "Empty"
            val lines = body.count { it == '\n' } + 1
            val size = if (body.length == 1) "1 character" else "${body.length} characters"
            return if (lines > 1) "$size · $lines lines" else size
        }

    companion object {
        private const val FRAME_OPEN = "<system-reminder>"
        private const val FRAME_CLOSE = "</system-reminder>"
        private const val ESCAPED_CLOSE = "<\\/system-reminder>"
        private const val SKILL_OPEN = "<skill_content"
        private const val SKILL_CLOSE = "</skill_content>"
        private const val INSTRUCTIONS_OPEN = "<skill_instructions>"
        private const val INSTRUCTIONS_CLOSE = "</skill_instructions>"
        private const val EXCERPT_LIMIT = 240

        private val SOURCE_KINDS: Map<String, Kind> = mapOf(
            "runtime-context" to Kind.RUNTIME_CONTEXT,
            "agent-instructions" to Kind.WORKSPACE_INSTRUCTIONS,
            "skill-catalog" to Kind.SKILLS_CATALOG,
            "skill-invocation" to Kind.SKILL_CONTENT,
            "liangshen-tool-catalog" to Kind.TOOL_LIST,
            "liangshen-working-context" to Kind.WORKING_CONTEXT,
            "compact-checkpoint" to Kind.COMPACTION_CHECKPOINT,
            "working-directory" to Kind.WORKING_DIRECTORY,
            "model-selection" to Kind.MODEL_SELECTION,
            "repeat-tool-reminder" to Kind.REPEAT_TOOL_REMINDER,
            "plan-mode" to Kind.PLAN_MODE,
        )

        fun parse(text: String, sourceKind: String? = null): InjectedContext? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            loadedSkill(trimmed)?.let { return it }
            frameBody(trimmed)?.let { inner ->
                val kind = classify(inner) ?: sourceKind?.let { SOURCE_KINDS[it] } ?: Kind.SYSTEM_REMINDER
                return InjectedContext(kind, unescaped(inner))
            }
            val kind = sourceKind?.let { SOURCE_KINDS[it] } ?: classify(trimmed) ?: return null
            return InjectedContext(kind, unescaped(trimmed))
        }

        fun isInjected(text: String, sourceKind: String? = null): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            if (skillBlock(trimmed) != null) return true
            if (frameBody(trimmed) != null) return true
            return (sourceKind != null && SOURCE_KINDS.containsKey(sourceKind)) || classify(trimmed) != null
        }

        private fun classify(body: String): Kind? = when {
            body.startsWith("The following workspace instructions") -> Kind.WORKSPACE_INSTRUCTIONS
            body.startsWith("Current runtime context.") -> Kind.RUNTIME_CONTEXT
            body.startsWith("A skill is a reusable set of task-specific instructions") ||
                body.startsWith("The available skill catalog changed") -> Kind.SKILLS_CATALOG
            body.startsWith("The following tools are available in this session") -> Kind.TOOL_LIST
            body.startsWith("[Working Context:") -> Kind.WORKING_CONTEXT
            else -> null
        }

        private fun unescaped(body: String): String = body.replace(ESCAPED_CLOSE, FRAME_CLOSE)

        private fun frameBody(text: String): String? {
            if (!text.startsWith(FRAME_OPEN) || !text.endsWith(FRAME_CLOSE)) return null
            if (text.length < FRAME_OPEN.length + FRAME_CLOSE.length) return null
            return text.substring(FRAME_OPEN.length, text.length - FRAME_CLOSE.length).trim()
        }

        private fun skillBlock(text: String): Pair<String, String>? {
            if (!text.startsWith(SKILL_OPEN) || !text.endsWith(SKILL_CLOSE)) return null
            if (text.length <= SKILL_OPEN.length + SKILL_CLOSE.length) return null
            val rest = text.substring(SKILL_OPEN.length)
            val boundary = rest.firstOrNull() ?: return null
            if (boundary != '>' && !boundary.isWhitespace()) return null
            val openEnd = rest.indexOf('>')
            if (openEnd < 0) return null
            val attrs = rest.substring(0, openEnd)
            val nameKey = attrs.indexOf("name=\"")
            if (nameKey < 0) return null
            val nameStart = nameKey + "name=\"".length
            val nameEnd = attrs.indexOf('"', nameStart)
            if (nameEnd < 0 || nameEnd == nameStart) return null
            val name = attrs.substring(nameStart, nameEnd)
            val bodyWithClose = rest.substring(openEnd + 1)
            if (!bodyWithClose.endsWith(SKILL_CLOSE)) return null
            val inner = bodyWithClose.dropLast(SKILL_CLOSE.length).trim()
            return name to inner
        }

        private fun loadedSkill(text: String): InjectedContext? {
            val (name, inner) = skillBlock(text) ?: return null
            return InjectedContext(Kind.SKILL_CONTENT, unescaped(inner), LoadedSkill(name, excerpt(inner)))
        }

        private fun excerpt(body: String): String {
            val open = body.indexOf(INSTRUCTIONS_OPEN)
            val close = body.lastIndexOf(INSTRUCTIONS_CLOSE)
            val instructions = if (open >= 0 && close > open) {
                body.substring(open + INSTRUCTIONS_OPEN.length, close)
            } else body
            val paragraph = ArrayList<String>()
            for (raw in instructions.split('\n')) {
                val line = raw.trim()
                if (line.isEmpty()) {
                    if (paragraph.isEmpty()) continue
                    break
                }
                if (paragraph.isEmpty() && line.startsWith("#")) continue
                paragraph.add(line)
            }
            val joined = StringBuilder()
            for (line in paragraph) {
                if (joined.isNotEmpty() && joined.last().isLetterOrDigit() && line.first().isLetterOrDigit()) joined.append(' ')
                joined.append(line)
            }
            val text = joined.toString()
            if (text.length <= EXCERPT_LIMIT) return text
            var cut = text.take(EXCERPT_LIMIT)
            val space = cut.lastIndexOf(' ')
            if (space > EXCERPT_LIMIT / 2) cut = cut.substring(0, space)
            return cut + "…"
        }
    }
}

data class OffloadedImage(
    val path: String,
    val mediaType: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val byteCount: Long? = null,
) {
    val fileName: String get() = path.substringAfterLast('/')
    val dimensionText: String? get() = if (width != null && height != null) "${width} x $height" else null
    val sizeText: String?
        get() {
            val b = byteCount ?: return null
            return when {
                b < 1_000L -> "${b} B"
                b < 1_000_000L -> "${Math.round(b / 1_000.0)} KB"
                else -> String.format(Locale.US, "%.1f MB", b / 1_000_000.0)
            }
        }
    val detailText: String get() = listOfNotNull(dimensionText, sizeText).joinToString(" · ")
}

sealed interface MessageSegment {
    data class Text(val value: String) : MessageSegment
    data class Image(val image: OffloadedImage) : MessageSegment
}

object OffloadedImages {
    private val pattern = Regex("""<path>([^<]*)</path>[ \t\n\r]*<type>image</type>[ \t\n\r]*<content>[ \t\n\r]*([^<]*?)[ \t\n\r]*</content>""")

    /** Image placeholders are visual content, not a host note to fold away. */
    fun hasImages(body: String): Boolean = body.contains("<type>image</type>") && pattern.containsMatchIn(body)

    /**
     * Attached image blocks and offload placeholders describe the same picture. Render the placeholder by path,
     * and ask by attachment id only for genuinely extra attachments. Matching is by file name, then by position
     * when a transport omits names.
     */
    fun attachmentsOutsideInline(body: String, attachments: List<MessageAttachment>): List<MessageAttachment> {
        if (attachments.isEmpty()) return attachments
        val inline = segments(body).filterIsInstance<MessageSegment.Image>().map { it.image.fileName }
        if (inline.isEmpty()) return attachments
        val pending = inline.groupingBy { it }.eachCount().toMutableMap()
        val outside = ArrayList<MessageAttachment>()
        var matched = false
        for (attachment in attachments) {
            val name = attachment.name
            val left = if (name == null) 0 else pending[name] ?: 0
            if (left > 0) {
                matched = true
                if (left == 1) pending.remove(name) else pending[name!!] = left - 1
            } else outside += attachment
        }
        if (!matched) return attachments.drop(minOf(inline.size, attachments.size))
        return outside
    }

    fun segments(body: String): List<MessageSegment> {
        if (!body.contains("<type>image</type>")) return listOf(MessageSegment.Text(body))
        val segments = ArrayList<MessageSegment>()
        var cursor = 0
        for (match in pattern.findAll(body)) {
            val range = match.range
            if (cursor < range.first) appendText(body.substring(cursor, range.first), segments)
            val groups = match.groupValues
            segments.add(MessageSegment.Image(image(groups[1], groups[2])))
            cursor = range.last + 1
        }
        if (cursor < body.length) appendText(body.substring(cursor), segments)
        return segments.ifEmpty { listOf(MessageSegment.Text(body)) }
    }

    private fun appendText(text: String, into: MutableList<MessageSegment>) {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) into.add(MessageSegment.Text(trimmed))
    }

    private fun image(path: String, detail: String): OffloadedImage {
        val parts = detail.split(',').map { it.trim() }
        var mediaType: String? = null
        var width: Int? = null
        var height: Int? = null
        var byteCount: Long? = null
        for (part in parts) {
            when {
                part.startsWith("image/") -> mediaType = part.split(' ').firstOrNull()
                part.endsWith("px") -> {
                    val head = part.split(' ').firstOrNull() ?: ""
                    val sides = head.split('x')
                    if (sides.size == 2) {
                        width = sides[0].toIntOrNull()
                        height = sides[1].toIntOrNull()
                    }
                }
                part.endsWith("bytes") -> byteCount = part.split(' ').firstOrNull()?.toLongOrNull()
            }
        }
        return OffloadedImage(path, mediaType, width, height, byteCount)
    }
}
