package dev.dsh.whale.orchestration

import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

enum class BoardExternalResult(val wire: String) {
    SUCCEEDED("succeeded"),
    FAILED("failed");

    val rawValue: String get() = wire
}

sealed interface BoardTagUpdate {
    data object Unchanged : BoardTagUpdate
    data object Clear : BoardTagUpdate
    data class Set(val tags: List<BoardTag>) : BoardTagUpdate
}

data class BoardTaskPatch(
    val title: String? = null,
    val description: String? = null,
    val prompt: String? = null,
    val workspaceId: String? = null,
    val mode: String? = null,
    val permission: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
    val reuseSession: Boolean? = null,
    val teamRun: Boolean? = null,
    val goalRun: Boolean? = null,
    val skipVerification: Boolean? = null,
    val tags: BoardTagUpdate = BoardTagUpdate.Unchanged,
) {
    val isEmpty: Boolean
        get() = tags == BoardTagUpdate.Unchanged &&
            title == null && description == null && prompt == null && workspaceId == null &&
            mode == null && permission == null && model == null && reasoningEffort == null &&
            reuseSession == null && teamRun == null && goalRun == null && skipVerification == null

    fun toJson(): JsonObject = buildJsonObject {
        title?.let { put("title", it) }
        description?.let { put("description", it) }
        prompt?.let { put("prompt", it) }
        workspaceId?.let { put("workspaceId", it) }
        mode?.let { put("mode", it) }
        permission?.let { put("permission", it) }
        model?.let { put("model", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
        reuseSession?.let { put("reuseSession", it) }
        teamRun?.let { put("teamRun", it) }
        goalRun?.let { put("goalRun", it) }
        skipVerification?.let { put("skipVerification", it) }
        when (val update = tags) {
            BoardTagUpdate.Unchanged -> Unit
            BoardTagUpdate.Clear -> put("tags", JsonNull)
            is BoardTagUpdate.Set -> {
                if (update.tags.isEmpty()) {
                    put("tags", JsonNull)
                } else {
                    putJsonArray("tags") { update.tags.forEach { tag -> add(tag.toJson()) } }
                }
            }
        }
    }

    val json: JsonObject get() = toJson()
}

data class BoardNewTaskInput(
    val title: String,
    val description: String = "",
    val prompt: String = "",
    val parentId: String? = null,
    val workspaceId: String? = null,
    val mode: String? = null,
    val permission: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
    val applyCardDefaults: Boolean? = null,
    val reuseSession: Boolean? = null,
    val teamRun: Boolean? = null,
    val goalRun: Boolean? = null,
    val skipVerification: Boolean? = null,
    val tags: List<BoardTag>? = null,
    val schedule: BoardScheduleRule? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("title", title)
        put("description", description)
        put("prompt", prompt)
        if (!parentId.isNullOrEmpty()) put("parentId", parentId)
        workspaceId?.let { put("workspaceId", it) }
        mode?.let { put("mode", it) }
        permission?.let { put("permission", it) }
        model?.let { put("model", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
        applyCardDefaults?.let { put("applyCardDefaults", it) }
        reuseSession?.let { put("reuseSession", it) }
        teamRun?.let { put("teamRun", it) }
        goalRun?.let { put("goalRun", it) }
        skipVerification?.let { put("skipVerification", it) }
        if (!tags.isNullOrEmpty()) {
            putJsonArray("tags") { tags.forEach { tag -> add(tag.toJson()) } }
        }
        schedule?.let { put("schedule", it.toJson()) }
    }

    val json: JsonObject get() = toJson()
}

sealed interface BoardAction {
    val kind: String
    fun toJson(): JsonObject
    val json: JsonObject get() = toJson()

    data class Create(val id: String, val input: BoardNewTaskInput) : BoardAction {
        override val kind: String get() = "create"
        override fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind)
            put("id", id)
            put("input", input.toJson())
        }
    }

    data class Update(val taskId: String, val patch: BoardTaskPatch) : BoardAction {
        override val kind: String get() = "update"
        override fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind)
            put("taskId", taskId)
            put("patch", patch.toJson())
        }
    }

    data class Move(val taskId: String, val status: BoardColumn) : BoardAction {
        override val kind: String get() = "move"
        override fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind)
            put("taskId", taskId)
            put("status", status.wire)
        }
    }

    data class Archive(val taskId: String) : BoardAction {
        override val kind: String get() = "archive"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class Restore(val taskId: String) : BoardAction {
        override val kind: String get() = "restore"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class Delete(val taskId: String) : BoardAction {
        override val kind: String get() = "delete"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class Settle(val taskId: String) : BoardAction {
        override val kind: String get() = "settle"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class RecordExternalOutcome(
        val taskId: String,
        val result: BoardExternalResult,
        val initiatedBy: String,
        val summary: String? = null,
    ) : BoardAction {
        override val kind: String get() = "record-external-outcome"
        override fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind)
            put("taskId", taskId)
            put("result", result.wire)
            put("initiatedBy", initiatedBy)
            if (!summary.isNullOrBlank()) put("summary", summary)
        }
    }

    data class ResetVerification(val taskId: String) : BoardAction {
        override val kind: String get() = "reset-verification"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class Run(val taskId: String) : BoardAction {
        override val kind: String get() = "run"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class Rerun(val taskId: String) : BoardAction {
        override val kind: String get() = "rerun"
        override fun toJson(): JsonObject = simpleTaskJson(kind, taskId)
    }

    data class SetSchedule(val taskId: String, val patch: BoardSchedulePatch) : BoardAction {
        override val kind: String get() = "set-schedule"
        override fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind)
            put("taskId", taskId)
            put("patch", patch.toJson())
        }
    }

    companion object {
        fun createTask(input: BoardNewTaskInput, id: String = makeId()): BoardAction.Create =
            Create(id = id, input = input)

        fun makeId(): String = UUID.randomUUID().toString().lowercase(java.util.Locale.ROOT)
    }
}

private fun simpleTaskJson(kind: String, taskId: String): JsonObject = buildJsonObject {
    put("kind", kind)
    put("taskId", taskId)
}

data class BoardCommand(
    val action: BoardAction,
    val requestId: String = BoardCommand.makeRequestId(),
) {
    val id: String get() = requestId

    val payload: JsonObject
        get() = toJson()

    fun toJson(): JsonObject = buildJsonObject {
        put("requestId", requestId)
        put("action", action.toJson())
    }

    companion object {
        fun makeRequestId(): String =
            UUID.randomUUID().toString().lowercase(java.util.Locale.ROOT)
    }
}
