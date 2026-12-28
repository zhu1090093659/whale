package dev.dsh.whale.orchestration

enum class BoardFilter(val id: String, val title: String, val column: BoardColumn?) {
    ALL("all", OrchestrationText.FILTER_ALL, null),
    TODO("todo", OrchestrationText.FILTER_TODO, BoardColumn.TODO),
    RUNNING("running", OrchestrationText.COL_RUNNING, BoardColumn.RUNNING),
    DONE("done", OrchestrationText.COL_DONE, BoardColumn.DONE),
    FAILED("failed", OrchestrationText.COL_FAILED, BoardColumn.FAILED),
    ARCHIVED("archived", OrchestrationText.FILTER_ARCHIVED, null),
    ;

    val includesArchive: Boolean get() = this == ARCHIVED
}

object BoardRules {
    val permissionLadder: List<String> = listOf("read-only", "workspace-write", "danger-full-access")

    data class PermissionChoice(
        val id: String,
        val name: String,
        val isSelectable: Boolean,
        val reason: String? = null,
    ) {
        val label: String get() = name
    }

    data class ModelOption(
        val provider: String,
        val providerName: String,
        val model: String,
        val name: String,
        val efforts: List<EffortOption> = emptyList(),
        val defaultEffort: String? = null,
    ) {
        val id: String get() = "$provider/$model"
        val route: BoardModelRoute get() = BoardModelRoute(provider, model)
    }

    data class EffortOption(
        val id: String,
        val name: String,
    )

    enum class EmptyReason {
        UNAVAILABLE,
        NOT_CONNECTED,
        NOT_PAIRED,
        READING,
        HIDDEN_SUBTASKS,
        NO_CARDS,
        EMPTY_SLICE,
    }

    fun permissionRank(id: String): Int? = permissionLadder.indexOf(id).takeIf { it >= 0 }

    fun permissionReason(id: String, sessionDefault: String?): String? {
        val rank = permissionRank(id) ?: return null
        if (sessionDefault == null) return null
        val cap = permissionRank(sessionDefault) ?: return null
        if (rank <= cap) return null
        return OrchestrationText.permissionAboveSessionDefault(id, sessionDefault)
    }

    fun isPermissionSelectable(id: String, sessionDefault: String?): Boolean =
        permissionReason(id, sessionDefault) == null

    fun permissionChoices(sessionDefault: String?): List<PermissionChoice> =
        permissionLadder.map { id ->
            val reason = permissionReason(id, sessionDefault)
            PermissionChoice(
                id = id,
                name = permissionName(id),
                isSelectable = reason == null,
                reason = reason,
            )
        }

    fun permissionName(id: String): String = when (id) {
        "read-only" -> OrchestrationText.PERMISSION_READ_ONLY
        "workspace-write" -> OrchestrationText.PERMISSION_WORKSPACE_WRITE
        "danger-full-access" -> OrchestrationText.PERMISSION_FULL_ACCESS
        else -> id
    }

    fun modelOptions(catalog: BoardModelCatalog?): List<ModelOption> {
        if (catalog == null) return emptyList()
        return catalog.groups.flatMap { group ->
            group.models.map { choice ->
                ModelOption(
                    provider = group.id,
                    providerName = group.name,
                    model = choice.id,
                    name = choice.name,
                    efforts = choice.reasoning?.efforts.orEmpty().map { EffortOption(it.id, it.name) },
                    defaultEffort = choice.reasoning?.defaultEffort,
                )
            }
        }
    }

    fun effortOptions(catalog: BoardModelCatalog?, provider: String, model: String): List<EffortOption> =
        catalog?.efforts(provider, model).orEmpty().map { EffortOption(it.id, it.name) }

    /**
     * Model ids for board execution come from board.options top-level catalog (with legacy
     * verification.catalog fallback). There is intentionally no free-text model input constructor.
     */
    fun isCatalogModel(catalog: BoardModelCatalog?, provider: String, model: String): Boolean =
        catalog?.model(provider, model) != null

    fun isCatalogModel(catalog: BoardModelCatalog?, qualifiedModel: String): Boolean {
        if (qualifiedModel.isBlank()) return false
        return catalog?.groups.orEmpty().any { group ->
            group.models.any { choice ->
                qualifiedModel == "${group.id}/${choice.id}"
            }
        }
    }

    fun isCatalogEffort(
        catalog: BoardModelCatalog?,
        provider: String,
        model: String,
        effort: String?,
    ): Boolean {
        if (effort.isNullOrEmpty()) return true
        val choice = catalog?.model(provider, model) ?: return false
        return choice.reasoning?.efforts.orEmpty().any { it.id == effort }
    }

    fun isCatalogSelection(
        catalog: BoardModelCatalog?,
        qualifiedModel: String?,
        reasoningEffort: String?,
    ): Boolean {
        if (qualifiedModel.isNullOrEmpty()) return reasoningEffort.isNullOrEmpty()
        // A null or empty catalog means the host could not publish models right now, not an
        // empty whitelist; the host remains authoritative for model/effort acceptance.
        if (catalog == null || catalog.groups.isEmpty()) return true
        val pair = resolveCatalogPair(catalog, qualifiedModel) ?: return false
        return isCatalogEffort(catalog, pair.first, pair.second, reasoningEffort)
    }

    /** Model-only patch: omitting reasoningEffort preserves the card's stored effort on the host. */
    fun modelPatch(provider: String, model: String): BoardTaskPatch =
        BoardTaskPatch(model = "$provider/$model")

    fun resolveCatalogPair(catalog: BoardModelCatalog?, qualifiedModel: String): Pair<String, String>? {
        if (catalog == null) return null
        for (group in catalog.groups) {
            for (choice in group.models) {
                if (qualifiedModel == "${group.id}/${choice.id}") return group.id to choice.id
            }
        }
        return null
    }

    fun defaultEffortFor(catalog: BoardModelCatalog?, provider: String, model: String): String? =
        catalog?.defaultEffort(provider, model)

    fun emptyReason(
        unavailable: Boolean,
        canReach: Boolean,
        linkLive: Boolean,
        hasSnapshot: Boolean,
        hiddenSubtasks: Int,
        totalCards: Int,
    ): EmptyReason {
        if (unavailable) return EmptyReason.UNAVAILABLE
        if (!hasSnapshot) {
            if (canReach) return EmptyReason.READING
            return if (linkLive) EmptyReason.NOT_PAIRED else EmptyReason.NOT_CONNECTED
        }
        if (hiddenSubtasks > 0) return EmptyReason.HIDDEN_SUBTASKS
        if (totalCards == 0) return EmptyReason.NO_CARDS
        return EmptyReason.EMPTY_SLICE
    }

    // MARK: Hierarchy / subtasks

    fun isSubtask(task: BoardTask): Boolean = !task.parentId.isNullOrEmpty()

    fun children(snapshot: BoardSnapshot?, parentId: String): List<BoardTask> =
        snapshot?.children(parentId).orEmpty()

    fun childCounts(snapshot: BoardSnapshot?): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (task in snapshot?.tasks.orEmpty()) {
            val parent = task.parentId
            if (!parent.isNullOrEmpty()) counts[parent] = (counts[parent] ?: 0) + 1
        }
        return counts
    }

    /** Level 0 = top-level card, 1 = direct subtask; cycle-safe and resilient to missing parents. */
    fun levelOf(tasks: List<BoardTask>, task: BoardTask): Int {
        val byId = HashMap<String, BoardTask>()
        for (row in tasks) if (!byId.containsKey(row.id)) byId[row.id] = row
        val visited = HashSet<String>()
        var current: BoardTask? = task
        var level = 0
        while (current != null) {
            val parentId = current.parentId
            if (parentId.isNullOrEmpty()) return level
            if (!visited.add(current.id)) return level
            val parent = byId[parentId]
            level += 1
            current = parent
        }
        return level
    }

    fun subtaskRefusal(
        task: BoardTask,
        maxSubtaskDepth: Int?,
        allTasks: List<BoardTask>? = null,
    ): String? {
        val depth = maxSubtaskDepth ?: 1
        if (allTasks == null) {
            if (task.parentId == null) return null
            return if (depth <= 1) OrchestrationText.subtaskDepthLimit(depth) else null
        }
        val childLevel = levelOf(allTasks, task) + 1
        return if (childLevel > depth) OrchestrationText.subtaskDepthLimit(depth) else null
    }

    fun canAddSubtask(task: BoardTask, maxSubtaskDepth: Int?, allTasks: List<BoardTask>? = null): Boolean =
        subtaskRefusal(task, maxSubtaskDepth, allTasks) == null

    // MARK: Board slices and launch rules

    fun cards(groups: List<BoardGroup>, filter: BoardFilter, showsSubtasks: Boolean): List<BoardTask> =
        slice(groups, filter).filter { showsSubtasks || !isSubtask(it) }

    fun hiddenSubtaskCount(groups: List<BoardGroup>, filter: BoardFilter): Int =
        slice(groups, filter).count { isSubtask(it) }

    fun counts(snapshot: BoardSnapshot?, showsSubtasks: Boolean): Map<BoardFilter, Int> {
        val tasks = snapshot?.tasks.orEmpty()
        val counted = if (showsSubtasks) tasks else tasks.filterNot { isSubtask(it) }
        val onBoard = counted.filter { it.isOnBoard }
        val result = LinkedHashMap<BoardFilter, Int>()
        result[BoardFilter.ALL] = onBoard.size
        for (filter in BoardFilter.values()) {
            val column = filter.column ?: continue
            result[filter] = onBoard.count { it.column == column }
        }
        result[BoardFilter.ARCHIVED] = counted.count { it.isArchived }
        return result
    }

    fun launch(task: BoardTask): BoardAction? {
        if (task.isArchived || task.hasOpenExecution) return null
        return if (task.executions.isEmpty()) BoardAction.Run(task.id) else BoardAction.Rerun(task.id)
    }

    fun launchTitle(task: BoardTask): String =
        if (task.executions.isEmpty()) OrchestrationText.ACTION_RUN else OrchestrationText.ACTION_RERUN

    fun launchRefusal(task: BoardTask): String? {
        if (task.isArchived) return OrchestrationText.LAUNCH_ARCHIVED
        if (task.hasOpenExecution) return OrchestrationText.LAUNCH_OPEN_EXECUTION
        return null
    }

    fun tagCandidates(snapshot: BoardSnapshot?): List<String> =
        snapshot?.tasks.orEmpty().flatMap { task -> task.tags.map { it.name } }
            .distinct()
            .sortedWith(String.CASE_INSENSITIVE_ORDER)

    private fun slice(groups: List<BoardGroup>, filter: BoardFilter): List<BoardTask> = when (filter) {
        BoardFilter.ARCHIVED -> groups.flatMap { it.tasks }.filter { it.isArchived }
        BoardFilter.ALL -> groups.flatMap { it.tasks }.filter { it.isOnBoard }
        else -> filter.column?.let { col ->
            groups.firstOrNull { it.column == col }?.tasks.orEmpty()
        }.orEmpty()
    }
}

typealias BoardPermissionChoice = BoardRules.PermissionChoice
typealias BoardModelOption = BoardRules.ModelOption
typealias BoardEffortOption = BoardRules.EffortOption
