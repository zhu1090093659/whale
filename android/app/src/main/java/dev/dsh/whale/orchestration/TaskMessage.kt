package dev.dsh.whale.orchestration

import dev.dsh.whale.core.WireJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class MessageActor(
    val kind: Kind,
    val sourceKind: String,
    val sessionId: String? = null,
    val label: String? = null,
) {
    enum class Kind(val wire: String) {
        HUMAN("human"),
        AGENT("agent"),
        SYSTEM("system");

        val rawValue: String get() = wire
    }

    val isSettleNotice: Boolean get() = sourceKind == SETTLED_SOURCE_KIND
    val speaksForAChild: Boolean get() = kind == Kind.AGENT && sessionId != null

    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind.wire)
        put("sourceKind", sourceKind)
        sessionId?.let { put("sessionId", it) }
        label?.let { put("label", it) }
    }

    companion object {
        const val SETTLED_SOURCE_KIND = "subagent-settled"

        fun derived(fromSource: JsonObject?): MessageActor? {
            val sourceKind = fromSource?.wireNonEmpty("kind") ?: return null
            val sender = fromSource.wireString("senderSessionId")?.takeIf { it.isNotEmpty() }
            return when (sourceKind) {
                "user", "user-approval" -> MessageActor(Kind.HUMAN, sourceKind)
                "agent-message" -> MessageActor(Kind.AGENT, sourceKind, sessionId = sender)
                SETTLED_SOURCE_KIND -> MessageActor(Kind.AGENT, sourceKind, sessionId = sender)
                else -> MessageActor(Kind.SYSTEM, sourceKind)
            }
        }

        fun parse(json: JsonElement?): MessageActor? {
            val obj = json as? JsonObject ?: return null
            val rawKind = obj.wireString("kind") ?: return null
            val kind = Kind.values().firstOrNull { it.wire == rawKind } ?: return null
            return MessageActor(
                kind = kind,
                sourceKind = obj.wireString("sourceKind") ?: "",
                sessionId = obj.wireString("sessionId")?.takeIf { it.isNotEmpty() },
                label = obj.wireString("label")?.takeIf { it.isNotEmpty() },
            )
        }

        fun from(entry: JsonObject?, data: JsonObject?): MessageActor? {
            val explicit = entry?.wireObj("actor") ?: data?.wireObj("actor")
            parse(explicit)?.let { return it }
            return derived(data?.wireObj("source") ?: entry?.wireObj("source"))
        }
    }
}

data class TaskMessage(
    val kind: Kind,
    val peerSessionId: String? = null,
    val form: String? = null,
    val sourceKind: String? = null,
    val toolName: String? = null,
    val callId: String? = null,
    val count: Int = 1,
    val seqs: List<Int> = emptyList(),
) {
    enum class Kind(val wire: String) {
        RELAY("relay"),
        NOTICE("notice"),
        SENT("sent");

        val rawValue: String get() = wire
    }

    enum class Direction(val wire: String) {
        INBOUND("inbound"),
        OUTBOUND("outbound"),
    }

    val direction: Direction get() = if (kind == Kind.SENT) Direction.OUTBOUND else Direction.INBOUND
    val isNotice: Boolean get() = kind == Kind.NOTICE
    val isMerged: Boolean get() = count > 1

    fun covers(seq: Int?): Boolean = seq != null && seqs.contains(seq)

    fun merging(seq: Int?): TaskMessage = copy(
        count = count + 1,
        seqs = if (seq != null) seqs + seq else seqs,
    )

    fun recording(seq: Int?): TaskMessage = copy(
        seqs = if (seq != null) seqs + seq else seqs,
    )

    fun canMerge(next: TaskMessage): Boolean {
        if (kind != Kind.RELAY || next.kind != Kind.RELAY || direction != next.direction) return false
        val peer = peerSessionId ?: return false
        return peer == next.peerSessionId
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind.wire)
        peerSessionId?.let { put("peerSessionId", it) }
        form?.let { put("form", it) }
        sourceKind?.let { put("sourceKind", it) }
        toolName?.let { put("toolName", it) }
        callId?.let { put("callId", it) }
        put("count", count)
        putJsonArray("seqs") { seqs.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    }

    data class Sent(
        val message: TaskMessage,
        val text: String,
    )

    companion object {
        const val OUTBOUND_TOOL_NAME = "send_message"
        val outboundToolName: String get() = OUTBOUND_TOOL_NAME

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
            val obj = arguments(arguments) as? JsonObject
            return Sent(
                message = TaskMessage(
                    kind = Kind.SENT,
                    peerSessionId = obj?.wireString("agent_id")?.takeIf { it.isNotEmpty() },
                    sourceKind = "tool",
                    toolName = name,
                    callId = callId?.takeIf { it.isNotEmpty() },
                ),
                text = obj?.wireString("message") ?: "",
            )
        }

        /** Accepts already-parsed objects or a JSON-encoded arguments string (PTC / tool calls). */
        fun arguments(value: JsonElement?): JsonElement? {
            if (value == null) return null
            if (value is JsonObject) return value
            val raw = value.strictString?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching { WireJson.parseToJsonElement(raw) }.getOrNull()
        }

        fun parse(value: JsonElement?): TaskMessage? {
            val obj = value as? JsonObject ?: return null
            val kindWire = obj.wireString("kind") ?: return null
            val kind = Kind.values().firstOrNull { it.wire == kindWire } ?: return null
            return TaskMessage(
                kind = kind,
                peerSessionId = obj.wireString("peerSessionId"),
                form = obj.wireString("form"),
                sourceKind = obj.wireString("sourceKind"),
                toolName = obj.wireString("toolName"),
                callId = obj.wireString("callId"),
                count = obj.wireInt("count") ?: 1,
                seqs = obj.wireList("seqs").mapNotNull { it.strictInt },
            )
        }
    }
}
