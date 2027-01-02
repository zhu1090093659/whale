package dev.dsh.whale.session.model

import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.int
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class HistoryStatus { LOADING, READY, UNAVAILABLE, FAILED }
enum class TranscriptGap { ANSWER_DID_NOT_ARRIVE, HOST_WINDOW_MOVED_PAST_ROWS }

data class SubagentSpawn(
    val childId: String,
    val label: String? = null,
    val mode: String? = null,
    val callId: String? = null,
) {
    companion object {
        fun parse(payload: JsonObject): SubagentSpawn? {
            val childId = payload.string("childId")?.takeIf { it.isNotEmpty() } ?: return null
            return SubagentSpawn(
                childId,
                payload.string("label")?.takeIf { it.isNotEmpty() },
                payload.string("mode")?.takeIf { it.isNotEmpty() },
                payload.string("callId")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

sealed interface SessionDelta {
    data class Text(val text: String) : SessionDelta
    data class Reasoning(val text: String) : SessionDelta
    data class ToolCall(val callId: String, val name: String, val argumentsDelta: String) : SessionDelta
    data class ToolResult(val callId: String, val output: String, val isError: Boolean, val meta: JsonObject?) : SessionDelta
    data class UserMessage(val message: UserMessageDelta) : SessionDelta
    data class Usage(val update: UsageUpdate) : SessionDelta
    data class TurnEnd(val reason: String) : SessionDelta
    data class Subagent(val spawn: SubagentSpawn) : SessionDelta
    data class Unhandled(val kind: String) : SessionDelta

    companion object {
        fun parse(kind: String, payload: JsonObject): SessionDelta = when (kind) {
            "text" -> Text(payload.string("text") ?: "")
            "reasoning" -> Reasoning(payload.string("text") ?: "")
            "tool-call" -> ToolCall(
                payload.string("callId") ?: "",
                payload.string("name") ?: "",
                payload.string("argumentsDelta") ?: "",
            )
            "tool-result" -> ToolResult(
                payload.string("callId") ?: "",
                payload.string("output") ?: "",
                payload.bool("isError") ?: false,
                payload.obj("meta"),
            )
            "user-message" -> UserMessage(UserMessageDelta.parse(payload))
            "usage" -> UsageUpdate.parse(payload)?.let { Usage(it) } ?: Unhandled(kind)
            "turn-end" -> TurnEnd(payload.string("reason") ?: "unknown")
            "subagent" -> SubagentSpawn.parse(payload)?.let { Subagent(it) } ?: Unhandled(kind)
            else -> Unhandled(kind)
        }
    }
}

data class StreamIncrement(val kind: TranscriptItem.Kind, val text: String, val turn: Int? = null)

object StreamingJSON {
    // Byte-level completeness scan matching iOS TranscriptItem.StreamingJSONState (never guesses partial JSON as complete).
    fun isPotentiallyComplete(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        var started = false
        var failed = false
        var depth = 0
        var inString = false
        var escaped = false
        var firstByte = 0
        var lastNonWS = 0
        var nonWSCount = 0
        var closedAtZero = false
        for (raw in bytes) {
            val b = raw.toInt() and 0xff
            val isWS = b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D
            if (!started) {
                if (isWS) continue
                started = true
                firstByte = b
                lastNonWS = b
                nonWSCount = 1
                when {
                    b == 0x7B || b == 0x5B -> depth = 1
                    b == 0x22 -> inString = true
                    !(b == 0x74 || b == 0x66 || b == 0x6E || b == 0x2D || b in 0x30..0x39) -> failed = true
                }
                continue
            }
            if (!isWS) {
                lastNonWS = b
                nonWSCount += 1
            }
            if (firstByte == 0x7B || firstByte == 0x5B) {
                if (closedAtZero) {
                    if (!isWS) failed = true
                    continue
                }
                if (inString) {
                    when {
                        escaped -> escaped = false
                        b == 0x5C -> escaped = true
                        b == 0x22 -> inString = false
                    }
                } else {
                    when (b) {
                        0x22 -> inString = true
                        0x7B, 0x5B -> depth += 1
                        0x7D, 0x5D -> {
                            depth -= 1
                            if (depth < 0) failed = true
                            if (depth == 0) closedAtZero = true
                        }
                    }
                }
            }
        }
        if (!started || failed) return false
        return when (firstByte) {
            0x7B -> closedAtZero && !inString && depth == 0 && lastNonWS == 0x7D
            0x5B -> closedAtZero && !inString && depth == 0 && lastNonWS == 0x5D
            0x22 -> nonWSCount >= 2 && lastNonWS == 0x22
            else -> true
        }
    }
}

object TranscriptStream {
    fun settleStreamingRows(rows: List<TranscriptItem>): List<TranscriptItem> {
        if (rows.none { it.streaming }) return rows
        return rows.map { if (it.streaming) it.copy(streaming = false) else it }
    }

    fun appendStreaming(
        rows: List<TranscriptItem>,
        kind: TranscriptItem.Kind,
        text: String,
        turn: Int? = null,
    ): List<TranscriptItem> {
        if (text.isEmpty()) return rows
        val last = rows.lastOrNull()
        if (last != null && last.kind == kind && last.streaming) {
            val next = rows.toMutableList()
            next[next.size - 1] = last.copy(text = last.text + text, turn = last.turn ?: turn)
            return next
        }
        val settled = settleStreamingRows(rows).toMutableList()
        settled.add(TranscriptItem(kind = kind, text = text, streaming = true, turn = turn))
        return settled
    }

    fun applyStreamBatch(rows: List<TranscriptItem>, increments: List<StreamIncrement>): List<TranscriptItem> {
        if (increments.isEmpty()) return rows
        var current = rows
        var runKind = increments[0].kind
        var runText = increments[0].text
        var runTurn = increments[0].turn
        for (increment in increments.drop(1)) {
            if (increment.kind == runKind) {
                runText += increment.text
                if (runTurn == null) runTurn = increment.turn
                continue
            }
            if (runText.isNotEmpty()) current = appendStreaming(current, runKind, runText, runTurn)
            runKind = increment.kind
            runText = increment.text
            runTurn = increment.turn
        }
        if (runText.isNotEmpty()) current = appendStreaming(current, runKind, runText, runTurn)
        return current
    }

    fun appendUserMessage(
        rows: List<TranscriptItem>,
        text: String,
        attachments: List<MessageAttachment> = emptyList(),
        fromPerson: Boolean = true,
        sourceKind: String? = "user",
        turn: Int? = null,
        messageId: String? = null,
        requestId: String? = null,
        files: List<MessageAttachment> = emptyList(),
    ): List<TranscriptItem> {
        if (text.isEmpty() && attachments.isEmpty() && files.isEmpty()) return rows
        val next = settleStreamingRows(rows).toMutableList()
        next.add(
            TranscriptItem(
                kind = TranscriptItem.Kind.USER,
                text = text,
                attachments = if (attachments.isEmpty()) null else attachments,
                fromPerson = fromPerson,
                turn = turn,
                sourceKind = sourceKind,
                jobNotice = JobNotice.matching(sourceKind, text),
                messageId = messageId,
                requestId = requestId,
                fileAttachments = files,
            ),
        )
        return next
    }

    fun appendTaskMessage(
        rows: List<TranscriptItem>,
        task: TaskMessage,
        text: String,
        time: Double? = null,
        turn: Int? = null,
        seq: Long? = null,
    ): Pair<List<TranscriptItem>, Boolean> {
        val mutable = rows.toMutableList()
        val placed = appendTaskMessageInPlace(mutable, task, text, time, turn, seq)
        return (if (placed) mutable.toList() else rows) to placed
    }

    internal fun appendTaskMessageInPlace(
        rows: MutableList<TranscriptItem>,
        task: TaskMessage,
        text: String,
        time: Double? = null,
        turn: Int? = null,
        seq: Long? = null,
    ): Boolean {
        val callID = task.callId
        if (!callID.isNullOrEmpty() && rows.any { it.task?.callId == callID }) return false
        if (seq != null && rows.any { it.task?.covers(seq) == true }) return false
        val last = rows.lastOrNull()
        if (task.kind == TaskMessage.Kind.RELAY && last?.task != null && last.task.canMerge(with = task)) {
            val next = rows.toMutableList()
            rows[rows.size - 1] = last.copy(
                text = last.text + "\n\n" + text,
                task = last.task.merging(seq),
                time = time ?: last.time,
                seq = seq ?: last.seq,
            )
            return true
        }
        val settled = rows.map { if (it.streaming) it.copy(streaming = false) else it }
        rows.clear()
        rows.addAll(settled)
        rows.add(
            TranscriptItem(
                kind = if (task.direction == TaskMessage.Direction.OUTBOUND) TranscriptItem.Kind.TOOL_CALL else TranscriptItem.Kind.USER,
                text = text,
                callId = task.callId ?: "",
                toolName = task.toolName ?: "",
                time = time,
                fromPerson = if (task.kind == TaskMessage.Kind.SENT) null else false,
                turn = turn,
                sourceKind = task.sourceKind ?: "tool",
                seq = seq,
                task = task.recording(seq),
            ),
        )
        return true
    }

    fun findLastToolCall(rows: List<TranscriptItem>, callId: String): Int {
        if (callId.isEmpty()) return -1
        return rows.indexOfLast { it.kind == TranscriptItem.Kind.TOOL_CALL && it.callId == callId }
    }

    private fun callCard(name: String, arguments: String, decoded: JsonElement? = null): ToolCard =
        ToolPresenters.card(ToolCallInput.withPredecoded(name = name, arguments = arguments, predecodedArgs = decoded))

    fun applyToolCallDelta(
        rows: List<TranscriptItem>,
        callId: String,
        name: String,
        argumentsDelta: String,
        turn: Int? = null,
    ): List<TranscriptItem> {
        val existing = findLastToolCall(rows, callId)
        if (existing >= 0) {
            val next = rows.toMutableList()
            val row = next[existing]
            val resolvedName = row.toolName.ifEmpty { name }
            if (TaskMessage.isOutboundTool(resolvedName)) {
                var updated = row
                if (row.task == null) {
                    val newText = row.text + argumentsDelta
                    updated = row.copy(text = newText)
                    if (StreamingJSON.isPotentiallyComplete(newText)) {
                        val argsObj = runCatching {
                            dev.dsh.whale.core.WireJson.parseToJsonElement(newText)
                        }.getOrNull()
                        val sent = TaskMessage.outbound(resolvedName, argsObj, callId)
                        if (sent != null) updated = updated.copy(text = sent.text, task = sent.message)
                    }
                }
                if (updated.turn == null) updated = updated.copy(turn = turn)
                next[existing] = updated
                return next
            }
            val newText = row.text + argumentsDelta
            val previousName = row.toolName
            val toolName = if (previousName.isEmpty()) name else previousName
            val complete = StreamingJSON.isPotentiallyComplete(newText)
            var updated = row.copy(text = newText, toolName = toolName)
            val decoded = if (complete) runCatching {
                dev.dsh.whale.core.WireJson.parseToJsonElement(newText)
            }.getOrNull() else null
            when {
                complete && decoded != null -> updated = updated.copy(card = callCard(updated.toolName, updated.text, decoded))
                updated.card == null || previousName != updated.toolName ->
                    updated = updated.copy(card = callCard(updated.toolName, "{}", buildJsonObject {}))
            }
            if (updated.turn == null) updated = updated.copy(turn = turn)
            next[existing] = updated
            return next
        }
        val settled = settleStreamingRows(rows).toMutableList()
        if (TaskMessage.isOutboundTool(name)) {
            settled.add(outboundRow(callId, name, argumentsDelta, turn))
        } else {
            val complete = StreamingJSON.isPotentiallyComplete(argumentsDelta)
            val decoded = if (complete) runCatching {
                dev.dsh.whale.core.WireJson.parseToJsonElement(argumentsDelta)
            }.getOrNull() else null
            val card = if (complete && decoded != null) callCard(name, argumentsDelta, decoded)
            else callCard(name, "{}", buildJsonObject {})
            settled.add(TranscriptItem(kind = TranscriptItem.Kind.TOOL_CALL, text = argumentsDelta, callId = callId, toolName = name, card = card, turn = turn))
        }
        return settled
    }

    private fun outboundRow(callId: String, name: String, arguments: String, turn: Int?): TranscriptItem {
        if (StreamingJSON.isPotentiallyComplete(arguments)) {
            val parsed = runCatching { dev.dsh.whale.core.WireJson.parseToJsonElement(arguments) }.getOrNull()
            val sent = TaskMessage.outbound(name, parsed, callId)
            if (sent != null) {
                return TranscriptItem(
                    kind = TranscriptItem.Kind.TOOL_CALL, text = sent.text, callId = callId,
                    toolName = name, turn = turn, sourceKind = "tool", task = sent.message,
                )
            }
        }
        return TranscriptItem(
            kind = TranscriptItem.Kind.TOOL_CALL, text = arguments, callId = callId,
            toolName = name, turn = turn, sourceKind = "tool",
        )
    }

    fun applyToolResultDelta(
        rows: List<TranscriptItem>,
        callId: String,
        output: String,
        isError: Boolean,
        meta: JsonObject?,
        turn: Int? = null,
    ): List<TranscriptItem> {
        val settled = settleStreamingRows(rows).toMutableList()
        val index = findLastToolCall(settled, callId)
        if (index >= 0) {
            var updated = settled[index].attaching(output, isError, meta)
            if (updated.turn == null) updated = updated.copy(turn = turn)
            settled[index] = updated
            return settled
        }
        val name = if (index >= 0) settled[index].toolName else ""
        settled.add(
            TranscriptItem(
                kind = TranscriptItem.Kind.TOOL_RESULT,
                text = output,
                callId = callId,
                toolName = name,
                card = ToolPresenters.card(ToolCallInput(name, "", output, isError, true, meta)),
                isError = isError,
                turn = turn,
            ),
        )
        return settled
    }
}

object SnapshotRenderer {
    data class FoldedResult(val callId: String, val text: String, val isError: Boolean, val meta: JsonObject?)

    data class Result(
        val items: List<TranscriptItem>,
        val lastSeq: Long,
        val unknownTypes: List<String>,
        val emptyByDesign: Boolean?,
        val threads: SubagentThreads,
        val foldedResults: List<FoldedResult>,
    )

    fun render(payload: JsonObject, carriedCalls: Set<String> = emptySet()): Result {
        val items = ArrayList<TranscriptItem>()
        val unknown = LinkedHashSet<String>()
        val toolNames = HashMap<String, String>()
        val callRows = HashMap<String, Int>()
        val openCards = ArrayList<Int>()
        var threads = SubagentThreads()
        val foldedResults = ArrayList<FoldedResult>()
        val lastSeq = payload["lastSeq"].longOrNull ?: 0L
        val turns = payload.array("turns").orEmpty()
        entryLoop@ for (turnEl in turns) {
            val turnObj = turnEl as? JsonObject ?: continue@entryLoop
            val entries = turnObj.array("entries").orEmpty()
            for (entryEl in entries) {
                val entry = entryEl as? JsonObject ?: continue
                val type = entry.string("type") ?: continue
                val data = entry.obj("data") ?: buildJsonObject {}
                val time = entry["time"].doubleOrNull
                val entrySeq = entry["seq"].longOrNull
                val turnNum = data.int("turn")
                when (type) {
                    "user/message" -> {
                        val text = messageText(data)
                        val actor = MessageActor.from(entry, data)
                        if (actor != null && actor.sessionId != null && actor.kind == MessageActor.Kind.AGENT) {
                            val child = actor.sessionId
                            if (actor.isSettleNotice) threads = threads.settle(child, entrySeq ?: 0L, text, time)
                            else threads = threads.reply(child, entrySeq ?: 0L, text, actor, time)
                        }
                        val task = TaskMessage.inbound(actor, data.obj("source")?.string("form"), text)
                        if (task != null) {
                            TranscriptStream.appendTaskMessageInPlace(items, task, text, time, turnNum, entrySeq)
                        } else {
                            val images = messageAttachments(data)
                            val files = messageFileAttachments(data)
                            if (text.isNotEmpty() || images.isNotEmpty() || files.isNotEmpty()) {
                                val sourceKind = actor?.sourceKind ?: data.obj("source")?.string("kind")
                                items.add(
                                    TranscriptItem(
                                        kind = TranscriptItem.Kind.USER,
                                        text = text,
                                        time = time,
                                        fromPerson = actor?.kind == MessageActor.Kind.HUMAN,
                                        turn = turnNum,
                                        sourceKind = sourceKind,
                                        seq = entrySeq,
                                        jobNotice = JobNotice.matching(sourceKind, text),
                                        attachments = images.ifEmpty { null },
                                        fileAttachments = files,
                                        messageId = data.string("id")?.takeIf { it.isNotEmpty() },
                                        requestId = data.obj("source")?.string("rpcId")?.takeIf { it.isNotEmpty() },
                                    ),
                                )
                            }
                        }
                    }
                    "subagent/catalog" -> {
                        threads = threads.catalog(
                            childId = data.string("childId") ?: "",
                            callId = data.string("callId") ?: entry.string("callId"),
                            label = data.string("label"),
                            mode = data.string("mode"),
                            seq = entrySeq ?: 0L,
                            createdAt = data["childCreatedAt"].doubleOrNull,
                            restored = true,
                        )
                    }
                    "assistant/message" -> items.addAll(assistantRows(data, time, entrySeq))
                    "tool/call" -> {
                        val callID = data.string("callId") ?: ""
                        val name = data.string("name") ?: ""
                        val arguments = data.string("arguments") ?: ""
                        if (callID.isNotEmpty()) toolNames[callID] = name
                        val sent = TaskMessage.outbound(name, TaskMessage.arguments(data["arguments"]), callID)
                        if (sent != null) {
                            if (callID.isNotEmpty()) callRows[callID] = items.size
                            TranscriptStream.appendTaskMessageInPlace(items, sent.message, sent.text, time, turnNum, entrySeq)
                            continue
                        }
                        if (callID.isNotEmpty()) {
                            callRows[callID] = items.size
                            openCards.add(items.size)
                        }
                        items.add(
                            TranscriptItem(
                                kind = TranscriptItem.Kind.TOOL_CALL,
                                text = arguments,
                                callId = callID,
                                toolName = name,
                                card = if (callID.isEmpty()) ToolPresenters.card(ToolCallInput(name, arguments)) else null,
                                time = time,
                                turn = turnNum,
                                sourceKind = "tool",
                                seq = entrySeq,
                            ),
                        )
                    }
                    "tool/result" -> {
                        val message = data.obj("message") ?: buildJsonObject {}
                        val callID = message.string("toolCallId") ?: ""
                        val text = messageText(data)
                        val isError = message.bool("isError") ?: data.bool("isError") ?: false
                        val meta = data.obj("meta")
                        if (callID.isNotEmpty() && callRows.containsKey(callID)) {
                            val idx = callRows[callID] ?: -1
                            if (idx >= 0) {
                                val current = items[idx]
                                items[idx] = current.attaching(text, isError, meta).copy(seq = entrySeq ?: current.seq)
                            }
                        } else if (callID.isNotEmpty() && callID in carriedCalls) {
                            foldedResults.add(FoldedResult(callID, text, isError, meta))
                        } else {
                            val name = toolNames[callID] ?: ""
                            items.add(
                                TranscriptItem(
                                    kind = TranscriptItem.Kind.TOOL_RESULT,
                                    text = text,
                                    callId = callID,
                                    toolName = name,
                                    card = ToolPresenters.card(ToolCallInput(name, "", text, isError, true, meta)),
                                    isError = isError,
                                    time = time,
                                    turn = turnNum,
                                    sourceKind = "tool",
                                    seq = entrySeq,
                                ),
                            )
                        }
                    }
                    "tool/ptc-dispatch-start", "tool/ptc-dispatch" -> {
                        val name = data.string("name")
                        if (name == null || !TaskMessage.isOutboundTool(name)) {
                            unknown.add(type)
                            continue
                        }
                        val callID = data.string("subCallId") ?: ""
                        val sent = TaskMessage.outbound(name, TaskMessage.arguments(data["arguments"]), callID)
                        if (sent == null) continue
                        val placed = TranscriptStream.appendTaskMessageInPlace(items, sent.message, sent.text, time, turnNum, entrySeq)
                        if (!placed) {
                            val isErr = data.bool("isError")
                            val idx = items.indexOfLast { it.task?.callId == callID }
                            if (isErr != null && idx >= 0) items[idx] = items[idx].copy(isError = isErr)
                        }
                    }
                    "turn/start", "turn/end", "session/title" -> Unit
                    else -> unknown.add(type)
                }
            }
        }
        for (index in openCards) {
            if (items[index].card == null) {
                items[index] = items[index].copy(card = ToolPresenters.card(ToolCallInput(items[index].toolName, items[index].text)))
            }
        }
        return Result(
            items = items.toList(),
            lastSeq = lastSeq,
            unknownTypes = unknown.sorted(),
            emptyByDesign = payload.bool("empty"),
            threads = threads,
            foldedResults = foldedResults.toList(),
        )
    }

    private fun assistantRows(data: JsonObject, time: Double?, seq: Long?): List<TranscriptItem> {
        val turn = data.int("turn")
        val step = data.int("step")
        val message = data.obj("message") ?: data
        val usage = TokenUsage.parse(data.obj("usage") ?: buildJsonObject {})
        val tokens = usage.countedTotal
        var reading: TokenUsage? = if (usage.isEmpty) null else usage
        var stamps: StepTiming? = stepTiming(data)
        fun row(kind: TranscriptItem.Kind, text: String): TranscriptItem {
            val item = TranscriptItem(
                kind = kind, text = text, time = time, totalTokens = tokens, usage = reading,
                step = step, timing = stamps, turn = turn, seq = seq,
            )
            reading = null
            stamps = null
            return item
        }
        val blocks = message.array("content")
            ?: return messageText(data).let { if (it.isEmpty()) emptyList() else listOf(row(TranscriptItem.Kind.ASSISTANT, it)) }
        val rows = ArrayList<TranscriptItem>()
        for (b in blocks) {
            val block = b as? JsonObject ?: continue
            val text = block.string("text") ?: continue
            if (text.isEmpty()) continue
            when (block.string("type")) {
                "reasoning" -> rows.add(row(TranscriptItem.Kind.REASONING, text))
                "text" -> rows.add(row(TranscriptItem.Kind.ASSISTANT, text))
                else -> Unit
            }
        }
        return rows
    }

    private fun stepTiming(data: JsonObject): StepTiming? {
        val stream = data.array("stream") ?: return null
        if (stream.isEmpty()) return null
        var startedAt: Double? = null
        var firstTokenAt: Double? = null
        var completedAt: Double? = null
        for (e in stream) {
            val event = e as? JsonObject ?: continue
            event["time"].doubleOrNull?.let { stamp ->
                startedAt = minOf(startedAt ?: stamp, stamp)
                completedAt = maxOf(completedAt ?: stamp, stamp)
            }
            val first = event["time0"].doubleOrNull ?: continue
            when (event.string("type")) {
                "text-chunks", "reasoning-chunks", "tool-call-chunks" -> {
                    firstTokenAt = minOf(firstTokenAt ?: first, first)
                    val spans = event.array("dt")?.mapNotNull { it.doubleOrNull } ?: emptyList()
                    val end = first + spans.sum()
                    completedAt = maxOf(completedAt ?: end, end)
                }
                else -> Unit
            }
        }
        val s = startedAt ?: return null
        val f = firstTokenAt ?: return null
        val c = completedAt ?: return null
        return StepTiming(s, f, c)
    }

    /** Snapshot entries keep image references in content blocks; live deltas use the same ids. */
    fun messageAttachments(data: JsonObject): List<MessageAttachment> {
        val message = data.obj("message") ?: data
        val fromBlocks = message.array("content").orEmpty().mapNotNull { row ->
            val block = row as? JsonObject ?: return@mapNotNull null
            if (block.string("type") != "image") return@mapNotNull null
            val ref = block.obj("attachment") ?: return@mapNotNull null
            val id = ref.string("attachmentId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MessageAttachment(id, ref.string("mediaType") ?: "", ref.string("name"))
        }
        if (fromBlocks.isNotEmpty()) return fromBlocks
        return message.array("attachments").orEmpty().mapNotNull { row ->
            val obj = row as? JsonObject ?: return@mapNotNull null
            if (obj.string("type") == "file") return@mapNotNull null
            MessageAttachment.fromJson(obj)
        }
    }

    fun messageFileAttachments(data: JsonObject): List<MessageAttachment> {
        val message = data.obj("message") ?: data
        val out = LinkedHashMap<String, MessageAttachment>()
        for (row in message.array("content").orEmpty()) {
            val block = row as? JsonObject ?: continue
            if (block.string("type") != "file") continue
            val ref = block.obj("attachment") ?: block
            val id = ref.string("attachmentId")?.takeIf { it.isNotEmpty() } ?: continue
            out[id] = MessageAttachment(id, ref.string("mediaType") ?: "application/octet-stream", ref.string("name"), ref["bytes"].longOrNull)
        }
        for (row in data.array("files").orEmpty()) {
            val obj = row as? JsonObject ?: continue
            val id = obj.string("attachmentId")?.takeIf { it.isNotEmpty() } ?: continue
            out[id] = MessageAttachment(id, obj.string("mediaType") ?: "application/octet-stream", obj.string("name"), obj["bytes"].longOrNull)
        }
        return out.values.toList()
    }

    fun messageText(data: JsonObject): String {
        data.string("text")?.takeIf { it.isNotEmpty() }?.let { return it }
        val message = data.obj("message") ?: data
        message.string("text")?.takeIf { it.isNotEmpty() }?.let { return it }
        val blocks = message.array("content") ?: return ""
        return blocks.mapNotNull { row ->
            val block = row as? JsonObject ?: return@mapNotNull null
            if (block.string("type") != "text") null else block.string("text")
        }.joinToString("\n")
    }
}

object SnapshotMerge {
    /** Only the rendered prefix is a cursor. A delta received during the read can still be ahead of it. */
    fun liveTail(
        before: List<TranscriptItem>,
        latest: List<TranscriptItem>,
        increment: SnapshotRenderer.Result,
    ): List<TranscriptItem> {
        val live = latest.filter { it.delivery == null }
        if (live.isEmpty() || increment.items.isEmpty()) return live

        // The host now owns the pre-request rows. Never compare a socket event number (or a
        // missing number) with a journal seq. Only check overlap for still-changing / new rows,
        // and only against this increment, not against identical text in earlier turns.
        val atRequest = before.associateBy { it.id }
        val calls = increment.items.mapNotNullTo(hashSetOf()) { it.callId.takeIf(String::isNotEmpty) }
        val messages = increment.items.filter { it.callId.isEmpty() }.groupingBy { it.kind to it.text }.eachCount().toMutableMap()
        return live.filter { row ->
            val prior = atRequest[row.id]
            if (row.seq != null) return@filter row.seq > increment.lastSeq
            if (row.callId.isNotEmpty()) {
                // Identical arguments do not make two different calls the same tool.
                if (row.callId in calls) return@filter false
            } else {
                val key = row.kind to row.text
                val count = messages[key] ?: 0
                if (count > 0) {
                    messages[key] = count - 1
                    return@filter false
                }
                val last = increment.items.last()
                if (row.streaming && row.kind == last.kind && last.text.startsWith(row.text)) return@filter false
            }
            row.streaming || row.card?.status == ToolCard.Status.RUNNING || prior == null || prior.text != row.text || prior.card != row.card
        }
    }

    fun merged(
        prefix: List<TranscriptItem>,
        appending: SnapshotRenderer.Result,
        live: List<TranscriptItem> = emptyList(),
    ): List<TranscriptItem> {
        val rows = prefix.toMutableList()
        for (folded in appending.foldedResults) {
            val index = rows.indexOfLast { it.kind == TranscriptItem.Kind.TOOL_CALL && it.callId == folded.callId }
            if (index >= 0) rows[index] = rows[index].attaching(folded.text, folded.isError, folded.meta)
        }
        val placed = prefix.mapNotNull { it.task }
        val completed = live.filter { it.callId.isNotEmpty() && it.card != null && it.card.status != ToolCard.Status.RUNNING }
            .associateBy { it.callId }
        for (row in appending.items) {
            val task = row.task
            if (task != null && task.seqs.any { seq -> placed.any { it.covers(seq) } }) continue
            // A result can arrive while the host snapshot still only contains its call.
            val result = completed[row.callId]?.takeIf { row.card?.status == ToolCard.Status.RUNNING }
            rows.add(if (result == null) row else row.copy(card = result.card, isError = result.isError))
        }
        return rows
    }

    fun carriedCalls(rows: List<TranscriptItem>): Set<String> =
        rows.mapNotNull { if (it.kind == TranscriptItem.Kind.TOOL_CALL && it.callId.isNotEmpty()) it.callId else null }.toSet()

    /** Merge duplicate user/host rows by durable journal entry.seq or host message.id without losing optimistic ids. */
    fun dedupeBySeqAndMessage(rows: List<TranscriptItem>): List<TranscriptItem> {
        val result = ArrayList<TranscriptItem>()
        val indexByKey = HashMap<String, Int>()
        for (row in rows) {
            // One assistant/message entry seq can expand into reasoning + text rows; identity dedupe
            // is for user-message echoes (optimistic / live delta vs durable snapshot overlap).
            val keys = if (row.kind != TranscriptItem.Kind.USER) emptyList() else buildList {
                row.seq?.let { add("seq:$it") }
                row.messageId?.takeIf { it.isNotEmpty() }?.let { add("mid:$it") }
            }
            val hit = keys.firstNotNullOfOrNull { indexByKey[it] }
            if (hit == null) {
                val idx = result.size
                result.add(row)
                keys.forEach { indexByKey[it] = idx }
            } else {
                val existing = result[hit]
                val merged = row.copy(
                    id = existing.id,
                    attachments = if (!row.attachments.isNullOrEmpty()) row.attachments else existing.attachments,
                    fileAttachments = row.fileAttachments.ifEmpty { existing.fileAttachments },
                    messageId = row.messageId ?: existing.messageId,
                    requestId = existing.requestId ?: row.requestId,
                    delivery = if (row.delivery == null) null else existing.delivery,
                    deliveryFailure = if (row.delivery == null) null else existing.deliveryFailure,
                    outboxEntryId = if (row.delivery == null) null else existing.outboxEntryId,
                )
                result[hit] = merged
                keys.forEach { indexByKey[it] = hit }
            }
        }
        return result
    }
}

object SessionHistory {
    const val BASELINE_PAGE_BYTES = 1536 * 1024
    const val HISTORY_PAGE_BYTES = 2 * 1024 * 1024
    // Leave room for the sealed envelope and other responses ahead of the receipt deadline.
    const val RELAY_PAGE_BYTES = 256 * 1024
    const val CHECK_BYTES = 64 * 1024
    const val BUDGET_LIMIT_RATIO = 0.9

    enum class SnapshotMode { FULL, SINCE }

    fun request(sessionId: String, before: JsonElement? = null, maxBytes: Int = HISTORY_PAGE_BYTES): JsonObject =
        buildJsonObject {
            put("sessionId", sessionId)
            put("includeWork", true)
            put("maxBytes", maxBytes)
            if (before != null && before != JsonNull) put("before", before)
        }

    fun snapshotRequest(sessionId: String, maxBytes: Int = BASELINE_PAGE_BYTES, sinceSeq: Long? = null): JsonObject =
        buildJsonObject {
            put("sessionId", sessionId)
            put("includeWork", true)
            put("maxBytes", maxBytes)
            if (sinceSeq != null) put("sinceSeq", sinceSeq)
        }

    fun mode(inSnapshot: JsonObject): SnapshotMode =
        if (inSnapshot.string("mode") == "since" && inSnapshot.bool("reset") != true) SnapshotMode.SINCE else SnapshotMode.FULL

    fun lastSeq(inSnapshot: JsonObject): Long? = inSnapshot["lastSeq"].longOrNull

    fun incrementCannotContinue(sinceSeq: Long, inSnapshot: JsonObject): Boolean {
        if (mode(inSnapshot) != SnapshotMode.SINCE) return false
        val answered = lastSeq(inSnapshot) ?: return true
        return answered < sinceSeq
    }

    fun wholeAnswerBeginsAfter(sinceSeq: Long, oldestRowSeq: Long?): Boolean {
        if (oldestRowSeq == null || sinceSeq == Long.MAX_VALUE) return false
        return oldestRowSeq > sinceSeq + 1
    }

    fun hasMore(inSnapshot: JsonObject): Boolean? = inSnapshot.bool("hasMore")

    fun pageWasBudgetLimited(responseBytes: Int, maxBytes: Int, hostHasMore: Boolean): Boolean {
        if (hostHasMore || maxBytes <= 0 || responseBytes <= 0) return false
        return responseBytes >= maxBytes * BUDGET_LIMIT_RATIO
    }

    data class Page(
        val items: List<TranscriptItem>,
        val nextBefore: JsonElement?,
        val hasMore: Boolean,
        val unknownTypes: List<String>,
        val threads: List<SubagentThread> = emptyList(),
    )

    fun page(payload: JsonObject): Page {
        val rendered = SnapshotRenderer.render(payload)
        val cursor = payload["nextBefore"]?.takeIf { it != JsonNull }
        val hostHasMore = payload.bool("hasMore") ?: false
        val usable = hostHasMore && cursor != null
        // An isolated reply on an older page does not establish that the child is still running.
        val threads = rendered.threads.threads.map { thread ->
            if (thread.state == SubagentThread.State.RUNNING) thread.copy(state = SubagentThread.State.RESTORED) else thread
        }
        return Page(rendered.items, if (usable) cursor else null, usable, rendered.unknownTypes, threads)
    }

    fun isUnsupported(error: Throwable): Boolean = when (bridgeCode(error)) {
        ProtocolV1.Code.UNKNOWN_METHOD, "invocation-unavailable", "gateway/invocation-unavailable" -> true
        else -> false
    }
    fun isTransientBaselineRefusal(error: Throwable): Boolean = bridgeCode(error) == ProtocolV1.Code.SNAPSHOT_TOO_LARGE

    private fun bridgeCode(error: Throwable): String? = (error as? dev.dsh.whale.core.BridgeRequestFailure.Refused)?.failure?.code

    fun oldestCursor(inSnapshot: JsonObject): JsonElement? {
        val sent = inSnapshot["nextBefore"] ?: inSnapshot["oldestBefore"]
        if (sent != null && sent != JsonNull) return sent
        var oldest: Long? = null
        for (turnEl in inSnapshot.array("turns").orEmpty()) {
            val turn = turnEl as? JsonObject ?: continue
            for (entryEl in turn.array("entries").orEmpty()) {
                val entry = entryEl as? JsonObject ?: continue
                val seq = entry["seq"].longOrNull ?: continue
                oldest = minOf(oldest ?: seq, seq)
            }
        }
        return oldest?.let { JsonPrimitive(it) }
    }
}

enum class HistoryMethod(val method: String) {
    DEEP(ProtocolV1.Method.SESSION_HISTORY_DEEP),
    LEGACY(ProtocolV1.Method.SESSION_HISTORY),
}

data class HistoryPager(
    val oldestCursor: JsonElement?,
    val hasMore: Boolean,
    val method: HistoryMethod = HistoryMethod.LEGACY,
    val unsupported: Boolean = false,
    val inFlight: Boolean = false,
    val asked: Set<JsonElement> = emptySet(),
    val needsCheck: Boolean = false,
) {
    fun beginNextPage(): Pair<HistoryPager, JsonElement?> {
        val cursor = oldestCursor
        if (unsupported || inFlight || !hasMore || cursor == null) return this to null
        if (cursor in asked) return copy(hasMore = false) to null
        return copy(inFlight = true, asked = asked + cursor) to cursor
    }

    fun accept(page: SessionHistory.Page): Pair<HistoryPager, List<TranscriptItem>> {
        var nextCursor = oldestCursor
        var nextHasMore = hasMore
        if (page.nextBefore != null && page.nextBefore != oldestCursor) nextCursor = page.nextBefore else nextHasMore = false
        if (!page.hasMore) nextHasMore = false
        return copy(oldestCursor = nextCursor, hasMore = nextHasMore, inFlight = false) to page.items
    }

    fun fail(unsupported: Boolean = false): HistoryPager {
        val nextAsked = if (oldestCursor != null) asked - oldestCursor else asked
        if (unsupported) {
            if (method == HistoryMethod.DEEP) return copy(inFlight = false, asked = nextAsked, method = HistoryMethod.LEGACY)
            return copy(inFlight = false, asked = nextAsked, unsupported = true, hasMore = false)
        }
        return copy(inFlight = false, asked = nextAsked)
    }

    companion object {
        fun initial(
            oldestCursor: JsonElement?, hasMore: Boolean, method: HistoryMethod = HistoryMethod.LEGACY,
            checkDeep: Boolean = false,
        ): HistoryPager {
            val canPage = oldestCursor != null && oldestCursor != JsonPrimitive(0)
            return HistoryPager(oldestCursor, hasMore && canPage, method, needsCheck = checkDeep && canPage)
        }
    }
}

object SnapshotCursor {
    enum class Withheld(val wire: String) {
        OVERLAPPING_LOAD("overlapping load"),
        HOST_DOES_NOT_ANNOUNCE("host does not announce increment"),
        NO_BASELINE_HELD("no baseline held"),
    }

    sealed interface Decision {
        data class Since(val seq: Long) : Decision
        data class Whole(val withheld: Withheld) : Decision
    }

    fun decide(overlappingLoad: Boolean, hostAnnouncesIncrement: Boolean, heldSeq: Long?): Decision {
        if (overlappingLoad) return Decision.Whole(Withheld.OVERLAPPING_LOAD)
        if (!hostAnnouncesIncrement) return Decision.Whole(Withheld.HOST_DOES_NOT_ANNOUNCE)
        if (heldSeq == null) return Decision.Whole(Withheld.NO_BASELINE_HELD)
        return Decision.Since(heldSeq)
    }
}

object HistoryPagerStart {
    enum class Basis(val wire: String) {
        DEEP_CHECK("deep-check"),
        HOST_MORE("host-more"),
        LEGACY_UNKNOWN("legacy-unknown"),
        LEGACY_BUDGET("legacy-budget"),
        LEGACY_ENDED("legacy-ended"),
    }

    data class Start(val hasMore: Boolean, val basis: Basis)

    fun initial(hostServesDeep: Boolean, hostHasMore: Boolean?, budgetLimited: Boolean): Start = when {
        hostHasMore == true -> Start(true, Basis.HOST_MORE)
        hostServesDeep -> Start(false, Basis.DEEP_CHECK)
        hostHasMore == null -> Start(true, Basis.LEGACY_UNKNOWN)
        budgetLimited -> Start(true, Basis.LEGACY_BUDGET)
        else -> Start(false, Basis.LEGACY_ENDED)
    }
}

object HistoryExplanation {
    fun text(forSession: RemoteSession?, names: Map<String, String> = emptyMap()): String {
        if (forSession == null || !forSession.isSubagent) return SessionStrings.HISTORY_NOT_READABLE_YET
        val parent = forSession.parentID ?: return SessionStrings.SUBAGENT_HISTORY_NOT_READABLE
        val name = names[parent]?.takeIf { it.isNotEmpty() } ?: parent
        return SessionStrings.subagentHistoryInParent(name)
    }
}

object EarlierHistory {
    const val MAXIMUM_AUTOMATIC_PAGES = 5

    enum class Entry { NOTHING_TO_LOAD, LOAD_EARLIER, LOADING }

    fun entry(canLoadOlder: Boolean, isLoading: Boolean): Entry = when {
        !canLoadOlder -> Entry.NOTHING_TO_LOAD
        isLoading -> Entry.LOADING
        else -> Entry.LOAD_EARLIER
    }

    fun shouldAutoLoad(canLoadOlder: Boolean, isLoading: Boolean, canScrollBackward: Boolean): Boolean =
        canLoadOlder && !isLoading && !canScrollBackward
}

object CachedPrefix {
    data class Landing(val rows: List<TranscriptItem>, val prefix: List<TranscriptItem>, val seq: Long, val keptOverEmptyBaseline: Boolean)

    fun older(than: List<TranscriptItem>, cached: List<TranscriptItem>): List<TranscriptItem> {
        val oldestBaseline = than.mapNotNull { it.seq }.minOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        return cached.filter { item ->
            val seq = item.seq
            seq != null && seq < oldestBaseline && seen.add(item.id)
        }
    }

    fun landing(baseline: List<TranscriptItem>, baselineSeq: Long, cached: List<TranscriptItem>, localSeq: Long): Landing {
        val prefix = older(than = baseline, cached = cached)
        if (baseline.isEmpty() && cached.isNotEmpty() && localSeq > baselineSeq) {
            return Landing(cached, prefix, localSeq, true)
        }
        return Landing(prefix + baseline, prefix, baselineSeq, false)
    }
}

object TranscriptRender {
    sealed interface Empty {
        data object Loading : Empty
        data object NothingYet : Empty
        data object EmptyByDesign : Empty
        data class Unreadable(val explanation: String) : Empty
        data object DidNotArrive : Empty
    }

    sealed interface Body {
        data object Rows : Body
        data class EmptyBody(val value: Empty) : Body
    }

    fun body(rowCount: Int, status: HistoryStatus, explanation: String?, emptyByDesign: Boolean): Body =
        if (rowCount > 0) Body.Rows else Body.EmptyBody(empty(status, explanation, emptyByDesign))

    fun empty(status: HistoryStatus, explanation: String?, emptyByDesign: Boolean): Empty = when (status) {
        HistoryStatus.LOADING -> Empty.Loading
        HistoryStatus.READY -> if (emptyByDesign) Empty.EmptyByDesign else Empty.NothingYet
        HistoryStatus.UNAVAILABLE -> explanation?.let { Empty.Unreadable(it) } ?: Empty.DidNotArrive
        HistoryStatus.FAILED -> Empty.DidNotArrive
    }

    data class GapText(val title: String, val detail: String, val action: String?)

    fun gap(gap: TranscriptGap): GapText = GapText(SessionStrings.gapTitle(gap), SessionStrings.gapDetail(gap), SessionStrings.gapAction(gap))
}
