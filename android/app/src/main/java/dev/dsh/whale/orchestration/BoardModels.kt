package dev.dsh.whale.orchestration

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

enum class BoardColumn(val wire: String, val title: String) {
    BACKLOG("backlog", OrchestrationText.COL_BACKLOG),
    TODO("todo", OrchestrationText.COL_TODO),
    RUNNING("running", OrchestrationText.COL_RUNNING),
    DONE("done", OrchestrationText.COL_DONE),
    FAILED("failed", OrchestrationText.COL_FAILED),
    ;

    val rawValue: String get() = wire

    companion object {
        val displayOrder: List<BoardColumn> = listOf(BACKLOG, TODO, RUNNING, DONE, FAILED)

        fun fromWire(raw: String): BoardColumn? = BoardColumn.values().firstOrNull { it.wire == raw }
    }
}

data class BoardTag(
    val name: String,
    val promptPrefix: String? = null,
) {
    val json: JsonObject get() = toJson()

    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        if (!promptPrefix.isNullOrEmpty()) put("promptPrefix", promptPrefix)
    }

    companion object {
        fun parse(value: JsonElement?): BoardTag? {
            val obj = value as? JsonObject ?: return null
            val name = obj.wireNonEmpty("name") ?: return null
            return BoardTag(name = name, promptPrefix = obj.wireNonEmpty("promptPrefix"))
        }
    }
}

data class BoardTeamPayload(
    val issueId: String,
    val issueNumber: Int? = null,
    val leaseExpiresAt: Long? = null,
    val agentId: String? = null,
) {
    companion object {
        fun parse(integrations: JsonObject?): BoardTeamPayload? {
            val payload = integrations?.wireObj("task-board-team") ?: return null
            val issueId = payload.wireNonEmpty("issueId") ?: return null
            return BoardTeamPayload(
                issueId = issueId,
                issueNumber = wireMillis(payload["issueNumber"])?.let {
                    if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null
                },
                leaseExpiresAt = wireMillis(payload["leaseExpiresAt"]),
                agentId = payload.wireNonEmpty("agentId"),
            )
        }
    }
}

data class BoardSchedule(
    val enabled: Boolean,
    val mode: String = "cron",
    val cron: String? = null,
    val at: Long? = null,
    val timeZone: String? = null,
    val nextRunAt: Long? = null,
    val lastTriggeredAt: Long? = null,
    val runCount: Int = 0,
    val maxRuns: Int? = null,
    val endedAt: Long? = null,
    val endedReason: String? = null,
    val skippedAt: Long? = null,
    val skippedReason: String? = null,
) {
    val isOnce: Boolean get() = mode == "once"
    val plannedAt: Long? get() = if (isOnce) at else nextRunAt
    val runBudget: Int? get() = if (isOnce) 1 else maxRuns
    val isExhausted: Boolean get() = runBudget?.let { runCount >= it } ?: false

    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("mode", mode)
        cron?.let { put("cron", it) }
        at?.let { put("at", it) }
        timeZone?.let { put("timeZone", it) }
        nextRunAt?.let { put("nextRunAt", it) }
        lastTriggeredAt?.let { put("lastTriggeredAt", it) }
        put("runCount", runCount)
        maxRuns?.let { put("maxRuns", it) }
        endedAt?.let { put("endedAt", it) }
        endedReason?.let { put("endedReason", it) }
        skippedAt?.let { put("skippedAt", it) }
        skippedReason?.let { put("skippedReason", it) }
    }

    val json: JsonObject get() = toJson()

    companion object {
        fun parse(value: JsonElement?): BoardSchedule? {
            val obj = value as? JsonObject ?: return null
            return BoardSchedule(
                enabled = obj.wireBool("enabled") ?: false,
                mode = obj.wireString("mode") ?: "cron",
                cron = obj.wireString("cron"),
                at = wireMillis(obj["at"]),
                timeZone = obj.wireString("timeZone"),
                nextRunAt = wireMillis(obj["nextRunAt"]),
                lastTriggeredAt = wireMillis(obj["lastTriggeredAt"]),
                runCount = obj.wireInt("runCount") ?: 0,
                maxRuns = obj.wireInt("maxRuns"),
                endedAt = wireMillis(obj["endedAt"]),
                endedReason = obj.wireString("endedReason"),
                skippedAt = wireMillis(obj["skippedAt"]),
                skippedReason = obj.wireString("skippedReason"),
            )
        }
    }
}

data class BoardExecutionSummary(
    val text: String,
    val seq: Int,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("text", text)
        put("seq", seq)
    }

    companion object {
        fun parse(value: JsonElement?): BoardExecutionSummary? {
            val obj = value as? JsonObject ?: return null
            val text = obj.wireString("text") ?: return null
            val seq = obj.wireInt("seq") ?: return null
            return BoardExecutionSummary(text, seq)
        }
    }
}

data class BoardModelRoute(
    val provider: String,
    val model: String,
    val reasoningEffort: String? = null,
) {
    val qualifiedModel: String get() = "$provider/$model"

    fun toJson(): JsonObject = buildJsonObject {
        put("provider", provider)
        put("model", model)
        if (!reasoningEffort.isNullOrEmpty()) put("reasoningEffort", reasoningEffort)
    }

    companion object {
        fun parse(value: JsonElement?): BoardModelRoute? {
            val obj = value as? JsonObject ?: return null
            val provider = obj.wireNonEmpty("provider") ?: return null
            val model = obj.wireNonEmpty("model") ?: return null
            return BoardModelRoute(provider, model, obj.wireNonEmpty("reasoningEffort"))
        }
    }
}

data class BoardReasoningEffort(
    val id: String,
    val name: String,
    val description: String? = null,
) {
    companion object {
        fun parse(value: JsonElement?): BoardReasoningEffort? {
            val obj = value as? JsonObject ?: return null
            val id = obj.wireNonEmpty("id") ?: return null
            return BoardReasoningEffort(id, obj.wireString("name") ?: id, obj.wireString("description"))
        }
    }
}

data class BoardModelReasoning(
    val efforts: List<BoardReasoningEffort>,
    val defaultEffort: String? = null,
) {
    fun nameOf(id: String): String? = efforts.firstOrNull { it.id == id }?.name
}

data class BoardModelChoice(
    val id: String,
    val name: String,
    val description: String? = null,
    val reasoning: BoardModelReasoning? = null,
) {
    val shortName: String get() = id.substringAfterLast('/')
}

data class BoardModelProviderGroup(
    val id: String,
    val name: String,
    val models: List<BoardModelChoice>,
) {
    companion object {
        fun parseList(raw: List<JsonElement>): List<BoardModelProviderGroup> = raw.mapNotNull { element ->
            val group = element as? JsonObject ?: return@mapNotNull null
            val groupId = group.wireString("id") ?: group.wireString("name") ?: ""
            val models = group.wireList("models").mapNotNull { rowElement ->
                val row = rowElement as? JsonObject ?: return@mapNotNull null
                val id = row.wireNonEmpty("id") ?: return@mapNotNull null
                val reasoningObj = row.wireObj("reasoning")
                val reasoning = reasoningObj?.let { block ->
                    BoardModelReasoning(
                        efforts = block.wireList("efforts").mapNotNull(BoardReasoningEffort::parse),
                        defaultEffort = block.wireString("defaultEffort"),
                    )
                }
                BoardModelChoice(
                    id = id,
                    name = row.wireString("name") ?: id,
                    description = row.wireString("description"),
                    reasoning = reasoning,
                )
            }
            BoardModelProviderGroup(groupId, group.wireString("name") ?: groupId, models)
        }
    }
}

data class BoardModelCatalog(
    val defaultRoute: BoardModelRoute? = null,
    val groups: List<BoardModelProviderGroup> = emptyList(),
) {
    fun model(provider: String, model: String): BoardModelChoice? =
        groups.firstOrNull { it.id == provider }?.models?.firstOrNull { it.id == model }

    fun efforts(provider: String, model: String): List<BoardReasoningEffort> =
        model(provider, model)?.reasoning?.efforts.orEmpty()

    fun defaultEffort(provider: String, model: String): String? =
        model(provider, model)?.reasoning?.defaultEffort

    fun toJson(): JsonObject = buildJsonObject {
        defaultRoute?.let { put("default", it.toJson()) }
        putJsonArray("groups") {
            groups.forEach { group ->
                add(
                    buildJsonObject {
                        put("id", group.id)
                        put("name", group.name)
                        putJsonArray("models") {
                            group.models.forEach { choice ->
                                add(
                                    buildJsonObject {
                                        put("id", choice.id)
                                        put("name", choice.name)
                                        choice.description?.let { put("description", it) }
                                        choice.reasoning?.let { reasoning ->
                                            putJsonObject("reasoning") {
                                                putJsonArray("efforts") {
                                                    reasoning.efforts.forEach { effort ->
                                                        add(
                                                            buildJsonObject {
                                                                put("id", effort.id)
                                                                put("name", effort.name)
                                                            },
                                                        )
                                                    }
                                                }
                                                reasoning.defaultEffort?.let { put("defaultEffort", it) }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    companion object {
        fun parse(value: JsonElement?): BoardModelCatalog {
            val obj = value as? JsonObject ?: return BoardModelCatalog()
            return BoardModelCatalog(
                defaultRoute = BoardModelRoute.parse(obj["default"]),
                groups = BoardModelProviderGroup.parseList(obj.wireList("groups")),
            )
        }
    }
}

data class BoardVerificationContract(
    val enabled: Boolean,
    val modelSource: String? = null,
    val route: BoardModelRoute? = null,
    val requestedEffort: String? = null,
    val preset: String? = null,
    val threshold: Double? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        modelSource?.let { put("modelSource", it) }
        route?.let { put("route", it.toJson()) }
        requestedEffort?.let { put("requestedEffort", it) }
        preset?.let { put("preset", it) }
        threshold?.let { put("threshold", it) }
    }

    companion object {
        fun parse(value: JsonElement?): BoardVerificationContract? {
            val obj = value as? JsonObject ?: return null
            return BoardVerificationContract(
                enabled = obj.wireBool("enabled") ?: false,
                modelSource = obj.wireString("modelSource"),
                route = BoardModelRoute.parse(obj["route"]),
                requestedEffort = obj.wireString("requestedEffort"),
                preset = obj.wireString("preset"),
                threshold = obj.wireDouble("threshold"),
            )
        }
    }
}

data class BoardVerificationAttempt(
    val index: Int = 0,
    val at: Long? = null,
    val stage: String,
    val passed: Boolean = false,
    val score: Double = 0.0,
    val baseline: Double = 0.0,
    val error: String? = null,
    val invalidReason: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("index", index)
        at?.let { put("at", it) }
        put("stage", stage)
        put("passed", passed)
        put("score", score)
        put("baseline", baseline)
        error?.let { put("error", it) }
        invalidReason?.let { put("invalidReason", it) }
    }

    companion object {
        fun parse(value: JsonElement?): BoardVerificationAttempt? {
            val obj = value as? JsonObject ?: return null
            return BoardVerificationAttempt(
                index = obj.wireInt("index") ?: 0,
                at = wireMillis(obj["at"]),
                stage = obj.wireString("stage") ?: "",
                passed = obj.wireBool("passed") ?: false,
                score = obj.wireDouble("score") ?: 0.0,
                baseline = obj.wireDouble("baseline") ?: 0.0,
                error = obj.wireString("error"),
                invalidReason = obj.wireString("invalidReason"),
            )
        }
    }
}

data class BoardVerification(
    val contract: BoardVerificationContract? = null,
    val attempts: List<BoardVerificationAttempt> = emptyList(),
    val inFlight: Boolean = false,
    val applicability: String? = null,
    val failedReason: String? = null,
    val failedAt: Long? = null,
) {
    val isInFlight: Boolean get() = inFlight
    val latestAttempt: BoardVerificationAttempt? get() = attempts.lastOrNull()
    val hasPassingQualityAttempt: Boolean get() = attempts.any { it.stage == "quality" && it.passed }

    fun toJson(): JsonObject = buildJsonObject {
        contract?.let { put("contract", it.toJson()) }
        putJsonArray("attempts") { attempts.forEach { add(it.toJson()) } }
        put("inFlight", inFlight)
        applicability?.let { put("applicability", it) }
        failedReason?.let { put("failedReason", it) }
        failedAt?.let { put("failedAt", it) }
    }

    companion object {
        fun parse(value: JsonElement?): BoardVerification? {
            val obj = value as? JsonObject ?: return null
            return BoardVerification(
                contract = BoardVerificationContract.parse(obj["contract"]),
                attempts = obj.wireList("attempts").mapNotNull(BoardVerificationAttempt::parse),
                inFlight = obj.wireBool("inFlight") ?: false,
                applicability = obj.wireString("applicability"),
                failedReason = obj.wireString("failedReason"),
                failedAt = wireMillis(obj["failedAt"]),
            )
        }
    }
}

data class BoardExecution(
    val id: String,
    val sessionId: String? = null,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    val result: String? = null,
    val error: String? = null,
    val initiatedBy: String? = null,
    val external: Boolean = false,
    val verification: BoardVerification? = null,
    val summary: BoardExecutionSummary? = null,
) {
    val isOpen: Boolean get() = endedAt == null
    val isExternal: Boolean get() = external

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        sessionId?.let { put("sessionId", it) }
        startedAt?.let { put("startedAt", it) }
        endedAt?.let { put("endedAt", it) }
        result?.let { put("result", it) }
        error?.let { put("error", it) }
        initiatedBy?.let { put("initiatedBy", it) }
        put("external", external)
        verification?.let { put("verification", it.toJson()) }
        summary?.let { put("summary", it.toJson()) }
    }

    companion object {
        fun parse(value: JsonElement?): BoardExecution? {
            val obj = value as? JsonObject ?: return null
            val id = obj.wireNonEmpty("id") ?: return null
            return BoardExecution(
                id = id,
                sessionId = obj.wireString("sessionId"),
                startedAt = wireMillis(obj["startedAt"]),
                endedAt = wireMillis(obj["endedAt"]),
                result = obj.wireString("result"),
                error = obj.wireString("error"),
                initiatedBy = obj.wireString("initiatedBy"),
                external = obj.wireBool("external") ?: false,
                verification = BoardVerification.parse(obj["verification"]),
                summary = BoardExecutionSummary.parse(obj["summary"]),
            )
        }
    }
}

data class BoardTask(
    val id: String,
    val title: String,
    val description: String = "",
    val prompt: String = "",
    val status: String,
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
    val parentId: String? = null,
    val tags: List<BoardTag> = emptyList(),
    val schedule: BoardSchedule? = null,
    val executions: List<BoardExecution> = emptyList(),
    val workspaceId: String? = null,
    val mode: String? = null,
    val permission: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
    val reuseSession: Boolean = false,
    val teamRun: Boolean = false,
    val goalRun: Boolean = false,
    val skipVerification: Boolean? = null,
    val archivedAt: Long? = null,
    val hidden: Boolean = false,
    val team: BoardTeamPayload? = null,
) {
    fun applying(patch: BoardTaskPatch, nowMillis: Long): BoardTask {
        fun target(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }
        val nextTags = when (val update = patch.tags) {
            BoardTagUpdate.Unchanged -> tags
            BoardTagUpdate.Clear -> emptyList()
            is BoardTagUpdate.Set -> update.tags
        }
        return copy(
            title = patch.title?.trim() ?: title,
            description = patch.description?.trim() ?: description,
            prompt = patch.prompt?.trim() ?: prompt,
            updatedAt = nowMillis,
            tags = nextTags,
            workspaceId = if (patch.workspaceId != null) target(patch.workspaceId) else workspaceId,
            mode = if (patch.mode != null) target(patch.mode) else mode,
            permission = if (patch.permission != null) target(patch.permission) else permission,
            model = if (patch.model != null) target(patch.model) else model,
            reasoningEffort = if (patch.reasoningEffort != null) target(patch.reasoningEffort) else reasoningEffort,
            reuseSession = patch.reuseSession ?: reuseSession,
            teamRun = patch.teamRun ?: teamRun,
            goalRun = patch.goalRun ?: goalRun,
            skipVerification = patch.skipVerification ?: skipVerification,
        )
    }

    val column: BoardColumn? get() = BoardColumn.fromWire(status)
    val isArchived: Boolean get() = archivedAt != null
    val isOnBoard: Boolean get() = !isArchived && !hidden
    val isSubtask: Boolean get() = !parentId.isNullOrEmpty()
    val latestExecution: BoardExecution? get() = executions.lastOrNull()
    val hasOpenExecution: Boolean get() = executions.any { it.isOpen }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("title", title)
        put("description", description)
        put("prompt", prompt)
        put("status", status)
        createdAt?.let { put("createdAt", it) }
        updatedAt?.let { put("updatedAt", it) }
        parentId?.let { put("parentId", it) }
        putJsonArray("tags") { tags.forEach { add(it.toJson()) } }
        schedule?.let { put("schedule", it.toJson()) }
        putJsonArray("executions") { executions.forEach { add(it.toJson()) } }
        workspaceId?.let { put("workspaceId", it) }
        mode?.let { put("mode", it) }
        permission?.let { put("permission", it) }
        model?.let { put("model", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
        put("reuseSession", reuseSession)
        put("teamRun", teamRun)
        put("goalRun", goalRun)
        skipVerification?.let { put("skipVerification", it) }
        archivedAt?.let { put("archivedAt", it) }
        put("hidden", hidden)
        team?.let { payload ->
            putJsonObject("integrations") {
                putJsonObject("task-board-team") {
                    put("issueId", payload.issueId)
                    payload.issueNumber?.let { put("issueNumber", it) }
                    payload.leaseExpiresAt?.let { put("leaseExpiresAt", it) }
                    payload.agentId?.let { put("agentId", it) }
                }
            }
        }
    }

    val json: JsonObject get() = toJson()

    companion object {
        fun parse(value: JsonElement?): BoardTask? {
            val obj = value as? JsonObject ?: return null
            val id = obj.wireNonEmpty("id") ?: return null
            return BoardTask(
                id = id,
                title = obj.wireString("title") ?: "",
                description = obj.wireString("description") ?: "",
                prompt = obj.wireString("prompt") ?: "",
                status = obj.wireString("status") ?: "",
                createdAt = wireMillis(obj["createdAt"]),
                updatedAt = wireMillis(obj["updatedAt"]),
                parentId = obj.wireString("parentId"),
                tags = obj.wireList("tags").mapNotNull(BoardTag::parse),
                schedule = BoardSchedule.parse(obj["schedule"]),
                executions = obj.wireList("executions").mapNotNull(BoardExecution::parse),
                workspaceId = obj.wireString("workspaceId"),
                mode = obj.wireString("mode"),
                permission = obj.wireString("permission"),
                model = obj.wireString("model"),
                reasoningEffort = obj.wireString("reasoningEffort"),
                reuseSession = obj.wireBool("reuseSession") ?: false,
                teamRun = obj.wireBool("teamRun") ?: false,
                goalRun = obj.wireBool("goalRun") ?: false,
                skipVerification = obj.wireBool("skipVerification"),
                archivedAt = wireMillis(obj["archivedAt"]),
                hidden = obj.wireBool("hidden") ?: false,
                team = BoardTeamPayload.parse(obj.wireObj("integrations")),
            )
        }
    }
}

data class BoardVerificationSettings(
    val enabled: Boolean,
    val model: String = "",
    val reasoningEffort: String = "",
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("model", model)
        put("reasoningEffort", reasoningEffort)
    }

    companion object {
        fun parse(value: JsonElement?): BoardVerificationSettings? {
            val obj = value as? JsonObject ?: return null
            return BoardVerificationSettings(
                enabled = obj.wireBool("enabled") ?: false,
                model = obj.wireString("model") ?: "",
                reasoningEffort = obj.wireString("reasoningEffort") ?: "",
            )
        }
    }
}

data class BoardAcceptanceOptions(
    val settings: BoardVerificationSettings? = null,
    val contract: BoardVerificationContract? = null,
    val catalog: BoardModelCatalog = BoardModelCatalog(),
) {
    companion object {
        fun parse(value: JsonElement?): BoardAcceptanceOptions? {
            val obj = value as? JsonObject ?: return null
            return BoardAcceptanceOptions(
                settings = BoardVerificationSettings.parse(obj["settings"]),
                contract = BoardVerificationContract.parse(obj["contract"]),
                catalog = obj["catalog"]?.let(BoardModelCatalog::parse) ?: BoardModelCatalog(),
            )
        }
    }
}

data class BoardCardDefaults(
    val mode: String? = null,
    val permission: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        mode?.let { put("mode", it) }
        permission?.let { put("permission", it) }
        model?.let { put("model", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
    }

    companion object {
        fun parse(value: JsonElement?): BoardCardDefaults? {
            val obj = value as? JsonObject ?: return null
            return BoardCardDefaults(
                mode = obj.wireString("mode"),
                permission = obj.wireString("permission"),
                model = obj.wireString("model"),
                reasoningEffort = obj.wireString("reasoningEffort"),
            )
        }
    }
}

data class BoardPower(
    val phase: String,
    val enabled: Boolean,
    val runningSessions: Int = 0,
    val armedSchedules: Int = 0,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("phase", phase)
        put("enabled", enabled)
        put("runningSessions", runningSessions)
        put("armedSchedules", armedSchedules)
    }

    companion object {
        fun parse(value: JsonElement?): BoardPower? {
            val obj = value as? JsonObject ?: return null
            return BoardPower(
                phase = obj.wireString("phase") ?: "",
                enabled = obj.wireBool("enabled") ?: false,
                runningSessions = obj.wireInt("runningSessions") ?: 0,
                armedSchedules = obj.wireInt("armedSchedules") ?: 0,
            )
        }
    }
}

data class BoardScheduler(
    val timeZone: String = "",
    val lastTickAt: Long? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("timeZone", timeZone)
        lastTickAt?.let { put("lastTickAt", it) }
    }

    companion object {
        fun parse(value: JsonElement?): BoardScheduler? {
            val obj = value as? JsonObject ?: return null
            return BoardScheduler(
                timeZone = obj.wireString("timeZone") ?: "",
                lastTickAt = wireMillis(obj["lastTickAt"]),
            )
        }
    }
}

data class BoardGroup(
    val column: BoardColumn,
    val tasks: List<BoardTask> = emptyList(),
) {
    val id: String get() = column.wire
    val title: String get() = column.title
    val isEmpty: Boolean get() = tasks.isEmpty()
}

data class BoardQuery(
    val tag: String? = null,
    val needle: String = "",
    val includeArchived: Boolean = false,
) {
    val isDefault: Boolean get() = tag == null && needle.trim().isEmpty() && !includeArchived

    fun matches(task: BoardTask): Boolean {
        if (task.hidden || (task.isArchived && !includeArchived)) return false
        if (!tag.isNullOrEmpty() && task.tags.none { it.name == tag }) return false
        val trimmed = needle.trim()
        if (trimmed.isEmpty()) return true
        return task.title.contains(trimmed, ignoreCase = true) ||
            task.description.contains(trimmed, ignoreCase = true) ||
            task.prompt.contains(trimmed, ignoreCase = true) ||
            task.tags.any { it.name.contains(trimmed, ignoreCase = true) }
    }
}

data class BoardSnapshot(
    val revision: Long,
    val tasks: List<BoardTask> = emptyList(),
    val schemaVersion: Int? = null,
    val scheduler: BoardScheduler? = null,
    val power: BoardPower? = null,
    val sessionDefaultPermission: String? = null,
    val maxSubtaskDepth: Int? = null,
    val teamRunAvailable: Boolean? = null,
    val goalRunEnabled: Boolean? = null,
    val cardDefaults: BoardCardDefaults? = null,
    val extensions: JsonObject? = null,
) {
    fun task(id: String): BoardTask? = tasks.firstOrNull { it.id == id }
    val onBoardTasks: List<BoardTask> get() = tasks.filter { it.isOnBoard }
    val archivedTasks: List<BoardTask> get() = tasks.filter { it.isArchived }

    fun groups(query: BoardQuery = BoardQuery()): List<BoardGroup> =
        BoardColumn.displayOrder.map { col ->
            BoardGroup(col, tasks.filter { it.column == col && query.matches(it) })
        }

    fun children(parentId: String, includeArchived: Boolean = false): List<BoardTask> =
        tasks.filter { it.parentId == parentId && (includeArchived || !it.isArchived) }

    fun merging(incoming: BoardSnapshot): BoardSnapshot = BoardSnapshot(
        revision = incoming.revision,
        tasks = RowMerge.merge(tasks, incoming.tasks).rows,
        schemaVersion = incoming.schemaVersion ?: schemaVersion,
        scheduler = incoming.scheduler ?: scheduler,
        power = incoming.power ?: power,
        sessionDefaultPermission = incoming.sessionDefaultPermission ?: sessionDefaultPermission,
        maxSubtaskDepth = incoming.maxSubtaskDepth ?: maxSubtaskDepth,
        teamRunAvailable = incoming.teamRunAvailable ?: teamRunAvailable,
        goalRunEnabled = incoming.goalRunEnabled ?: goalRunEnabled,
        cardDefaults = incoming.cardDefaults ?: cardDefaults,
        extensions = incoming.extensions ?: extensions,
    )

    fun replacing(rows: List<BoardTask>, revision: Long): BoardSnapshot = copy(
        revision = revision,
        tasks = rows,
    )

    /**
     * Optimistic local projection for reversible card field edits. Actions that create executions
     * or change schedules never fake a local result and return null.
     */
    fun projecting(action: BoardAction, nowMillis: Long = System.currentTimeMillis()): BoardSnapshot? {
        return when (action) {
            is BoardAction.Move -> {
                val index = tasks.indexOfFirst { it.id == action.taskId }
                if (index < 0) return null
                copy(tasks = tasks.toMutableList().also { list ->
                    list[index] = list[index].copy(status = action.status.wire)
                })
            }
            is BoardAction.Archive -> {
                val index = tasks.indexOfFirst { it.id == action.taskId }
                if (index < 0 || tasks[index].archivedAt != null) return null
                copy(tasks = tasks.toMutableList().also { list ->
                    list[index] = list[index].copy(archivedAt = nowMillis)
                })
            }
            is BoardAction.Restore -> {
                val index = tasks.indexOfFirst { it.id == action.taskId }
                if (index < 0 || tasks[index].archivedAt == null) return null
                copy(tasks = tasks.toMutableList().also { list ->
                    list[index] = list[index].copy(archivedAt = null)
                })
            }
            is BoardAction.Delete -> {
                if (tasks.none { it.id == action.taskId }) return null
                copy(tasks = tasks.filterNot { it.id == action.taskId })
            }
            is BoardAction.Update -> {
                val index = tasks.indexOfFirst { it.id == action.taskId }
                if (index < 0) return null
                copy(tasks = tasks.toMutableList().also { list ->
                    list[index] = list[index].applying(action.patch, nowMillis)
                })
            }
            is BoardAction.Create,
            is BoardAction.Settle,
            is BoardAction.ResetVerification,
            is BoardAction.RecordExternalOutcome,
            is BoardAction.Run,
            is BoardAction.Rerun,
            is BoardAction.SetSchedule,
            -> null
        }
    }

    fun toJson(): JsonObject = buildJsonObject {
        schemaVersion?.let { put("schemaVersion", it) }
        put("revision", revision)
        putJsonArray("tasks") { tasks.forEach { add(it.toJson()) } }
        scheduler?.let { put("scheduler", it.toJson()) }
        power?.let { put("power", it.toJson()) }
        sessionDefaultPermission?.let { put("sessionDefaultPermission", it) }
        maxSubtaskDepth?.let { put("maxSubtaskDepth", it) }
        teamRunAvailable?.let { put("teamRunAvailable", it) }
        goalRunEnabled?.let { put("goalRunEnabled", it) }
        cardDefaults?.let { put("cardDefaults", it.toJson()) }
        extensions?.let { put("extensions", it) }
    }

    val json: JsonObject get() = toJson()

    companion object {
        fun parseResponse(payload: JsonElement?): BoardSnapshot? {
            val obj = payload as? JsonObject ?: return null
            return obj["snapshot"]?.let { parse(it, fallbackRevision = obj.wireLong("revision")) }
        }

        fun parse(value: JsonElement?, fallbackRevision: Long? = null): BoardSnapshot? {
            val obj = value as? JsonObject ?: return null
            val revision = obj.wireLong("revision") ?: fallbackRevision ?: return null
            return BoardSnapshot(
                revision = revision,
                tasks = obj.wireList("tasks").mapNotNull(BoardTask::parse),
                schemaVersion = obj.wireInt("schemaVersion"),
                scheduler = BoardScheduler.parse(obj["scheduler"]),
                power = BoardPower.parse(obj["power"]),
                sessionDefaultPermission = obj.wireString("sessionDefaultPermission"),
                maxSubtaskDepth = obj.wireInt("maxSubtaskDepth"),
                teamRunAvailable = obj.wireBool("teamRunAvailable"),
                goalRunEnabled = obj.wireBool("goalRunEnabled"),
                cardDefaults = BoardCardDefaults.parse(obj["cardDefaults"]),
                extensions = obj.wireObj("extensions"),
            )
        }

        fun revisionOf(payload: JsonElement?): Long? =
            (payload as? JsonObject)?.wireLong("revision")
    }
}

data class BoardOptions(
    val acceptance: BoardAcceptanceOptions? = null,
    val directCatalog: BoardModelCatalog? = null,
    val legacyCatalog: BoardModelCatalog? = null,
    val sessionDefaultPermission: String? = null,
    val cardDefaults: BoardCardDefaults? = null,
    val maxSubtaskDepth: Int? = null,
    val teamRunAvailable: Boolean? = null,
    val goalRunEnabled: Boolean? = null,
) {
    val catalog: BoardModelCatalog?
        get() = directCatalog ?: legacyCatalog
            ?: acceptance?.catalog?.takeIf { it.defaultRoute != null || it.groups.isNotEmpty() }

    companion object {
        fun parse(value: JsonElement?): BoardOptions? {
            val obj = value as? JsonObject ?: return null
            val meta = obj.wireObj("meta")
            val acceptance = BoardAcceptanceOptions.parse(obj["verification"])
            val directCatalog = (obj["catalog"] as? JsonObject)?.let(BoardModelCatalog::parse)
                ?.takeIf { it.defaultRoute != null || it.groups.isNotEmpty() }
            val legacyCatalog = (obj.wireObj("verification")?.get("catalog") as? JsonObject)
                ?.let(BoardModelCatalog::parse)
            return BoardOptions(
                acceptance = acceptance,
                directCatalog = directCatalog,
                legacyCatalog = legacyCatalog,
                sessionDefaultPermission = meta?.wireString("sessionDefaultPermission")
                    ?: obj.wireString("sessionDefaultPermission"),
                cardDefaults = BoardCardDefaults.parse(meta?.get("cardDefaults"))
                    ?: BoardCardDefaults.parse(obj["cardDefaults"]),
                maxSubtaskDepth = meta?.wireInt("maxSubtaskDepth") ?: obj.wireInt("maxSubtaskDepth"),
                teamRunAvailable = meta?.wireBool("teamRunAvailable") ?: obj.wireBool("teamRunAvailable"),
                goalRunEnabled = meta?.wireBool("goalRunEnabled") ?: obj.wireBool("goalRunEnabled"),
            )
        }
    }
}
