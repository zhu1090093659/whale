package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeFailure
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

object SquadsRequest {
    fun runMember(squadId: String, memberId: String, firstMessage: String? = null): JsonObject =
        buildJsonObject {
            put("squadId", squadId)
            put("memberId", memberId)
            trimmed(firstMessage)?.let { put("firstMessage", it) }
        }

    fun runSquad(squadId: String, goal: String? = null): JsonObject = buildJsonObject {
        put("squadId", squadId)
        trimmed(goal)?.let { put("goal", it) }
    }

    private fun trimmed(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }
}

data class SquadMember(
    val id: String,
    val name: String,
    val preset: String? = null,
    val permission: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
    val brief: String? = null,
) {
    val title: String get() = name.trim().ifEmpty { id }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        preset?.let { put("preset", it) }
        permission?.let { put("permission", it) }
        model?.let { put("model", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
        brief?.let { put("brief", it) }
    }

    companion object {
        fun parse(value: JsonObject?): SquadMember? {
            if (value == null) return null
            val id = value.wireNonEmpty("id") ?: return null
            return SquadMember(
                id = id,
                name = value.wireString("name") ?: "",
                preset = value.wireTrimmed("preset"),
                permission = value.wireTrimmed("permission"),
                model = value.wireTrimmed("model"),
                reasoningEffort = value.wireTrimmed("reasoningEffort"),
                brief = value.wireTrimmed("brief"),
            )
        }
    }
}

data class Squad(
    val id: String,
    val name: String,
    val summary: String? = null,
    val workspaceId: String? = null,
    val leadPreset: String? = null,
    val order: Int? = null,
    val members: List<SquadMember> = emptyList(),
) {
    val title: String get() = name.trim().ifEmpty { id }
    val memberCount: Int get() = members.size

    fun member(id: String): SquadMember? = members.firstOrNull { it.id == id }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        summary?.let { put("description", it) }
        workspaceId?.let { put("workspaceId", it) }
        leadPreset?.let { put("leadPreset", it) }
        order?.let { put("order", it) }
        putJsonArray("members") { members.forEach { add(it.toJson()) } }
    }

    companion object {
        fun parse(value: JsonObject?): Squad? {
            if (value == null) return null
            val id = value.wireNonEmpty("id") ?: return null
            return Squad(
                id = id,
                name = value.wireString("name") ?: "",
                summary = value.wireTrimmed("description"),
                workspaceId = value.wireTrimmed("workspaceId"),
                leadPreset = value.wireTrimmed("leadPreset"),
                order = value.wireInt("order"),
                members = value.wireList("members").mapNotNull { el ->
                    SquadMember.parse(el as? JsonObject)
                },
            )
        }
    }
}

enum class SquadRunKind(val wire: String) {
    SQUAD("squad"),
    MEMBER("member"),
    ;

    val word: String get() = wire
    val rawValue: String get() = wire

    companion object {
        fun fromWire(raw: String?): SquadRunKind? = SquadRunKind.values().firstOrNull { it.wire == raw }
    }
}

sealed interface SquadRunStatus {
    val wireValue: String
    val word: String
    val isRunning: Boolean get() = this is Running

    data object Running : SquadRunStatus {
        override val wireValue: String get() = "running"
        override val word: String get() = "running"
    }

    data object Settled : SquadRunStatus {
        override val wireValue: String get() = "settled"
        override val word: String get() = "settled"
    }

    data object Failed : SquadRunStatus {
        override val wireValue: String get() = "failed"
        override val word: String get() = "failed"
    }

    data class Other(val raw: String) : SquadRunStatus {
        override val wireValue: String get() = raw
        override val word: String get() = raw.ifEmpty { OrchestrationText.UNKNOWN_WORD }
    }

    companion object {
        fun from(raw: String): SquadRunStatus = when (raw) {
            "running" -> Running
            "settled" -> Settled
            "failed" -> Failed
            else -> Other(raw)
        }

        operator fun invoke(raw: String): SquadRunStatus = from(raw)
    }
}

data class SquadRun(
    val id: String,
    val squadId: String,
    val kind: SquadRunKind,
    val memberId: String? = null,
    val sessionId: String? = null,
    val createdAt: Long,
    val status: SquadRunStatus,
    val failure: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("squadId", squadId)
        put("kind", kind.wire)
        memberId?.let { put("memberId", it) }
        sessionId?.let { put("sessionId", it) }
        put("createdAt", createdAt)
        put("status", status.wireValue)
        failure?.let { put("failure", it) }
    }

    companion object {
        fun parse(value: JsonObject?): SquadRun? {
            if (value == null) return null
            val id = value.wireNonEmpty("id") ?: return null
            val squadId = value.wireNonEmpty("squadId") ?: return null
            val kind = SquadRunKind.fromWire(value.wireString("kind")) ?: return null
            val createdAt = value.wireLong("createdAt") ?: return null
            return SquadRun(
                id = id,
                squadId = squadId,
                kind = kind,
                memberId = value.wireTrimmed("memberId"),
                sessionId = value.wireTrimmed("sessionId"),
                createdAt = createdAt,
                status = SquadRunStatus.from(value.wireString("status") ?: ""),
                failure = value.wireTrimmed("failure"),
            )
        }
    }
}

data class SquadsState(
    val squads: List<Squad>,
    val runs: List<SquadRun>,
    val presets: List<String>? = null,
    val ownerPid: Int? = null,
) {
    companion object {
        fun parse(json: JsonObject): SquadsState? {
            val rawSquads = json.wireArr("squads") ?: return null
            val rawRuns = json.wireArr("runs") ?: return null
            val presets = json.wireArr("presets")?.mapNotNull { element ->
                element.strictString?.takeIf { it.isNotEmpty() }
            }
            return SquadsState(
                squads = rawSquads.mapNotNull { Squad.parse(it as? JsonObject) },
                runs = rawRuns.mapNotNull { SquadRun.parse(it as? JsonObject) },
                presets = presets,
                ownerPid = json.wireObj("host")?.wireInt("ownerPid"),
            )
        }
    }
}

object SquadsHalf {
    fun squads(json: JsonObject): List<Squad>? =
        json.wireArr("squads")?.mapNotNull { Squad.parse(it as? JsonObject) }

    fun runs(json: JsonObject): List<SquadRun>? =
        json.wireArr("runs")?.mapNotNull { SquadRun.parse(it as? JsonObject) }
}

sealed interface SquadRunOutcome {
    val run: SquadRun?
        get() = (this as? Started)?.run

    val failure: String?
        get() = when (this) {
            is Started -> null
            is Refused -> OrchestrationText.codeAndMessage(bridgeFailure.code, bridgeFailure.message)
            is NotSent -> reason
            is Unreadable -> reason
            is Failed -> reason
        }

    val bridgeFailureOrNull: BridgeFailure?
        get() = (this as? Refused)?.bridgeFailure

    data class Started(override val run: SquadRun) : SquadRunOutcome

    data class Refused(val bridgeFailure: BridgeFailure) : SquadRunOutcome

    data class NotSent(val reason: String) : SquadRunOutcome

    data class Unreadable(val reason: String) : SquadRunOutcome

    data class Failed(val reason: String) : SquadRunOutcome
}
