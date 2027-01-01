package dev.dsh.whale.session.model

import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val WINDOWS_PATH = Regex("^(?:[A-Za-z]:|\\\\\\\\).*")

/** Host paths arrive as the host spells them. A backslash separates only on a Windows path; on POSIX it is a legal name character. */
internal fun pathSegments(path: String): List<String> {
    val separators = if (WINDOWS_PATH.matches(path)) charArrayOf('/', '\\') else charArrayOf('/')
    return path.split(*separators).filter { it.isNotEmpty() }
}

data class RemoteSession(
    val id: String,
    val title: String,
    val updatedAt: Double,
    val agentRunning: Boolean,
    val cwd: String? = null,
    val parentSessionId: String? = null,
    val origin: String? = null,
    val blank: Boolean? = null,
    val archived: Boolean? = null,
) {
    val workspacePath: String?
        get() {
            val raw = cwd ?: return null
            if (raw.isEmpty()) return null
            val trimmed = raw.trim()
            return trimmed.ifEmpty { null }
        }

    val parentID: String? get() = parentSessionId?.takeIf { it.isNotEmpty() }
    // Forks and rewinds can also name a parent. Only the host origin identifies background work.
    val isSubagent: Boolean get() = origin == SUBAGENT_ORIGIN

    fun provenanceLine(names: Map<String, String>): String? {
        if (!isSubagent) return null
        val parent = parentID ?: return SessionStrings.SUBAGENT_SESSION
        val name = names[parent]?.takeIf { it.isNotEmpty() } ?: parent
        return SessionStrings.provenanceSubagent(name)
    }

    companion object {
        const val SUBAGENT_ORIGIN = "subagent"

        fun parse(row: JsonObject): RemoteSession? {
            val id = row.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            return RemoteSession(
                id = id,
                title = row.string("title") ?: "",
                updatedAt = row["updatedAt"].doubleOrNull ?: 0.0,
                agentRunning = row.bool("agentRunning") ?: false,
                cwd = row.string("cwd"),
                parentSessionId = row.string("parentSessionId"),
                origin = row.string("origin"),
                blank = row.bool("blank"),
                archived = row.bool("archived"),
            )
        }

        fun rows(value: JsonArray?): List<RemoteSession> =
            value?.mapNotNull { (it as? JsonObject)?.let(::parse) }.orEmpty()

        fun list(payload: JsonObject): List<RemoteSession> = rows(payload.array("sessions"))
    }
}

enum class RosterGrouping { SINGLE, WORKSPACE, WORKSPACE_TREE }
enum class RosterOrdering { RECENT, MANUAL }

data class RosterFilters(val hideBlank: Boolean = false, val hideSubagent: Boolean = false)

/** Stable, per-host presentation choices. Search and transient running/waiting filters deliberately stay outside this record. */
data class RosterScope(
    val grouping: RosterGrouping = RosterGrouping.WORKSPACE_TREE,
    val ordering: RosterOrdering = RosterOrdering.RECENT,
    val hideBlank: Boolean = false,
    val hideSubagent: Boolean = true,
    val manualOrder: List<String> = emptyList(),
    val collapsedSections: Set<String> = emptySet(),
    val collapsedParents: Set<String> = emptySet(),
) {
    fun encoded(): String = buildJsonObject {
        put("grouping", grouping.name)
        put("ordering", ordering.name)
        put("hideBlank", hideBlank)
        put("hideSubagent", hideSubagent)
        put("manualOrder", JsonArray(manualOrder.map(::JsonPrimitive)))
        put("collapsedSections", JsonArray(collapsedSections.map(::JsonPrimitive)))
        put("collapsedParents", JsonArray(collapsedParents.map(::JsonPrimitive)))
    }.toString()

    companion object {
        fun decode(raw: String?): RosterScope {
            val fallback = RosterScope()
            val obj = raw?.let {
                runCatching { WireJson.parseToJsonElement(it) as? JsonObject }.getOrNull()
            } ?: return fallback
            fun strings(key: String): List<String> =
                obj.array(key)?.mapNotNull { it.stringOrNull }?.filter { it.isNotEmpty() }?.distinct().orEmpty()
            return RosterScope(
                grouping = obj.string("grouping")?.let { runCatching { RosterGrouping.valueOf(it) }.getOrNull() } ?: fallback.grouping,
                ordering = obj.string("ordering")?.let { runCatching { RosterOrdering.valueOf(it) }.getOrNull() } ?: fallback.ordering,
                hideBlank = obj.bool("hideBlank") ?: fallback.hideBlank,
                hideSubagent = obj.bool("hideSubagent") ?: fallback.hideSubagent,
                manualOrder = strings("manualOrder"),
                collapsedSections = strings("collapsedSections").toSet(),
                collapsedParents = strings("collapsedParents").toSet(),
            )
        }
    }
}

data class RosterQuery(
    val needle: String = "",
    val runningOnly: Boolean = false,
    val filters: RosterFilters = RosterFilters(),
    val grouping: RosterGrouping = RosterGrouping.SINGLE,
    val ordering: RosterOrdering = RosterOrdering.RECENT,
    val manualOrder: List<String> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val pinned: List<String>? = null,
)

data class RosterRow(
    val id: String,
    val label: String,
    val hasName: Boolean,
    val workspaceShort: String?,
    val updatedAt: Double,
    val agentRunning: Boolean,
    val subagentRunning: Boolean = false,
    val connectionRunning: Boolean = false,
    val waitingOnYou: Boolean = false,
    val depth: Int,
    val isSubagent: Boolean = false,
) {
    val isRunning: Boolean get() = agentRunning || subagentRunning || connectionRunning
    val runningWord: String?
        get() = when {
            agentRunning || connectionRunning -> "running"
            subagentRunning -> "running a subagent"
            else -> null
        }
}

sealed interface RosterSectionHeader {
    val title: String?

    data object None : RosterSectionHeader {
        override val title: String? get() = null
    }

    data class Workspace(val name: String) : RosterSectionHeader {
        override val title: String get() = name
    }

    data object UnlabeledWorkspace : RosterSectionHeader {
        override val title: String get() = SessionStrings.UNLABELED_WORKSPACE
    }
}

data class RosterSection(
    val id: String,
    val header: RosterSectionHeader,
    val rows: List<RosterRow>,
)

object SessionHeader {
    val untitled: String get() = SessionStrings.UNTITLED_SESSION
    fun name(hostName: String?): String = hostName?.trim()?.takeIf { it.isNotEmpty() } ?: untitled
}

object Roster {
    const val MAXIMUM_DEPTH = 4

    /** Only follow host-confirmed subagent edges. A missing parent never promotes a run into the home list. */
    fun subagentDescendants(sessions: List<RemoteSession>, parentId: String): Set<String> {
        val children = sessions.filter { it.isSubagent && it.archived != true }.groupBy { it.parentID }
        val found = linkedSetOf<String>()
        val pending = ArrayDeque<String>()
        pending.add(parentId)
        while (pending.isNotEmpty()) {
            for (child in children[pending.removeFirst()].orEmpty()) {
                if (child.id != parentId && found.add(child.id)) pending.add(child.id)
            }
        }
        return found
    }

    fun runningIDs(sessions: List<RemoteSession>): Set<String> =
        SessionRun(sessions, null, emptySet(), emptyList()).runningIDs

    fun sections(
        sessions: List<RemoteSession>,
        query: RosterQuery,
        run: SessionRun? = null,
        extraRunningIds: Set<String> = emptySet(),
        waitingSessionIds: Set<String> = emptySet(),
    ): List<RosterSection> {
        val running = (run?.runningIDs ?: runningIDs(sessions)) + extraRunningIds
        val needle = nonEmpty(query.needle) ?: ""
        val kept = filtered(sessions, query, needle, running)
        val ordered = ordered(kept, query.ordering, query.manualOrder, query.pinned.orEmpty())
        return when (query.grouping) {
            RosterGrouping.SINGLE -> {
                val rows = ordered.map { row(it, query, running, run, waitingSessionIds, 0) }
                if (rows.isEmpty()) emptyList() else listOf(RosterSection("all", RosterSectionHeader.None, rows))
            }
            RosterGrouping.WORKSPACE, RosterGrouping.WORKSPACE_TREE ->
                workspaceSections(ordered, query, running, run, waitingSessionIds)
        }
    }

    fun label(forSession: RemoteSession, names: Map<String, String>): String {
        nonEmpty(names[forSession.id])?.let { return it }
        nonEmpty(forSession.title)?.let { return it }
        workspaceShortName(forSession.workspacePath)?.let { return it }
        return SessionStrings.UNTITLED_SESSION
    }

    fun hasName(forSession: RemoteSession, names: Map<String, String>): Boolean =
        nonEmpty(names[forSession.id]) != null || nonEmpty(forSession.title) != null

    /** Number of root rows a roster draws; child subagent rows never inflate the header count. */
    fun topLevelRowCount(sections: List<RosterSection>): Int =
        sections.sumOf { section -> section.rows.count { it.depth == 0 } }

    fun topLevelSessionCount(sessions: List<RemoteSession>): Int {
        val present = sessions.mapTo(HashSet()) { it.id }
        return sessions.count { it.parentID == null || it.parentID !in present }
    }

    internal fun nonEmpty(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        return text.trim().ifEmpty { null }
    }

    fun workspaceShortName(cwd: String?): String? {
        val raw = cwd?.trim() ?: return null
        if (raw.isEmpty()) return null
        return pathSegments(raw).lastOrNull() ?: raw.take(1)
    }

    private fun qualifiedName(path: String, short: String): String {
        val parts = pathSegments(path.trim())
        return if (parts.size < 2) short else parts.takeLast(2).joinToString("/")
    }

    fun ordered(
        sessions: List<RemoteSession>,
        ordering: RosterOrdering,
        manualOrder: List<String>,
        pinned: List<String> = emptyList(),
    ): List<RemoteSession> {
        val base = when (ordering) {
            RosterOrdering.RECENT -> sessions.sortedWith(recencyComparator)
            RosterOrdering.MANUAL -> {
                val rank = HashMap<String, Int>()
                manualOrder.forEachIndexed { index, id -> if (!rank.containsKey(id)) rank[id] = index }
                sessions.sortedWith(Comparator<RemoteSession> { lhs, rhs ->
                    val left = rank[lhs.id] ?: Int.MAX_VALUE
                    val right = rank[rhs.id] ?: Int.MAX_VALUE
                    if (left != right) left.compareTo(right) else recencyComparator.compare(lhs, rhs)
                })
            }
        }
        if (pinned.isEmpty()) return base
        val position = HashMap<String, Int>()
        pinned.forEachIndexed { index, id -> if (!position.containsKey(id)) position[id] = index }
        val promoted = base.filter { position.containsKey(it.id) }
            .sortedBy { position[it.id] ?: 0 }
        val rest = base.filter { !position.containsKey(it.id) }
        return promoted + rest
    }

    private val recencyComparator = Comparator<RemoteSession> { lhs, rhs ->
        if (lhs.updatedAt != rhs.updatedAt) rhs.updatedAt.compareTo(lhs.updatedAt)
        else lhs.id.compareTo(rhs.id)
    }

    fun spliced(order: List<String>, visible: List<String>): List<String> {
        val onScreen = visible.toSet()
        val out = ArrayList<String>()
        var inserted = false
        for (id in order) {
            if (id in onScreen) {
                if (!inserted) {
                    out.addAll(visible)
                    inserted = true
                }
            } else {
                out.add(id)
            }
        }
        if (!inserted) out.addAll(visible)
        return out
    }

    private fun baseEligible(session: RemoteSession, filters: RosterFilters): Boolean {
        if (session.archived == true) return false
        if (filters.hideBlank && session.blank == true) return false
        if (filters.hideSubagent && session.isSubagent) return false
        return true
    }

    private fun filtered(
        sessions: List<RemoteSession>,
        query: RosterQuery,
        needle: String,
        running: Set<String>,
    ): List<RemoteSession> {
        val eligible = sessions.filter { baseEligible(it, query.filters) }
        if (!query.runningOnly && needle.isEmpty()) return eligible
        val byId = LinkedHashMap<String, RemoteSession>()
        for (s in sessions) if (!byId.containsKey(s.id)) byId[s.id] = s
        val eligibleIds = eligible.mapTo(HashSet()) { it.id }
        val keep = HashSet<String>()
        val matched = ArrayList<String>()
        for (session in eligible) {
            if (query.runningOnly && session.id !in running) continue
            if (needle.isNotEmpty()) {
                val workspace = workspaceShortName(session.workspacePath) ?: ""
                val haystack = session.id + "\n" + label(session, query.names) + "\n" + workspace
                if (!haystack.contains(needle, ignoreCase = true)) continue
            }
            keep.add(session.id)
            matched.add(session.id)
        }
        // Keep the ancestor chain so a matching subagent stays grouped under its parent
        // rather than being promoted into a second top-level row.
        for (id in matched) {
            val seen = HashSet<String>().apply { add(id) }
            var cursor = byId[id]?.parentID
            while (cursor != null && seen.add(cursor)) {
                if (cursor in eligibleIds) keep.add(cursor)
                cursor = byId[cursor]?.parentID
            }
        }
        // A matching parent's subagent subtree remains available for search drill-down.
        if (needle.isNotEmpty()) {
            val children = HashMap<String, MutableList<String>>()
            for (s in eligible) {
                val parent = s.parentID
                if (s.isSubagent && !parent.isNullOrEmpty()) children.getOrPut(parent) { ArrayList() }.add(s.id)
            }
            var frontier = matched
            while (frontier.isNotEmpty()) {
                val next = ArrayList<String>()
                for (parent in frontier) {
                    for (child in children[parent].orEmpty()) if (keep.add(child)) next.add(child)
                }
                frontier = next
            }
        }
        return sessions.filter { it.id in keep }
    }

    private fun row(
        session: RemoteSession,
        query: RosterQuery,
        running: Set<String>,
        run: SessionRun?,
        waitingSessionIds: Set<String>,
        depth: Int,
        precomputedWorkspaceShort: String? = null,
        workspaceShortProvided: Boolean = false,
    ): RosterRow {
        val lit = !session.agentRunning && session.id in running
        val childReason = run?.isChildOnly(session.id) ?: true
        val wsShort = if (workspaceShortProvided) precomputedWorkspaceShort else workspaceShortName(session.workspacePath)
        val resolvedName = nonEmpty(query.names[session.id]) ?: nonEmpty(session.title)
        return RosterRow(
            id = session.id,
            label = resolvedName ?: wsShort ?: SessionStrings.UNTITLED_SESSION,
            hasName = resolvedName != null,
            workspaceShort = wsShort,
            updatedAt = session.updatedAt,
            agentRunning = session.agentRunning,
            subagentRunning = lit && childReason,
            connectionRunning = lit && !childReason,
            waitingOnYou = session.id in waitingSessionIds,
            depth = depth.coerceAtMost(MAXIMUM_DEPTH),
            isSubagent = session.isSubagent,
        )
    }

    private fun sectionID(path: String?): String = path?.let { "cwd:$it" } ?: "cwd:<unlabeled>"

    private fun workspaceSections(
        sessions: List<RemoteSession>,
        query: RosterQuery,
        running: Set<String>,
        run: SessionRun?,
        waitingSessionIds: Set<String>,
    ): List<RosterSection> {
        val order = ArrayList<String>()
        val groups = LinkedHashMap<String, MutableList<RemoteSession>>()
        for (session in sessions) {
            val id = sectionID(session.workspacePath)
            if (id !in groups) order.add(id)
            groups.getOrPut(id) { ArrayList() }.add(session)
        }
        val uses = HashMap<String, Int>()
        for (id in order) {
            val short = workspaceShortName(groups[id]?.firstOrNull()?.workspacePath) ?: ""
            uses[short] = (uses[short] ?: 0) + 1
        }
        return order.mapNotNull { id ->
            val members = groups[id] ?: return@mapNotNull null
            val first = members.firstOrNull() ?: return@mapNotNull null
            val path = first.workspacePath
            val groupShort = path?.let { workspaceShortName(it) }
            val header: RosterSectionHeader = if (path != null && groupShort != null) {
                RosterSectionHeader.Workspace(if (uses[groupShort] == 1) groupShort else qualifiedName(path, groupShort))
            } else {
                RosterSectionHeader.UnlabeledWorkspace
            }
            val flattened: List<Pair<RemoteSession, Int>> = if (query.grouping == RosterGrouping.WORKSPACE_TREE) {
                tree(members)
            } else {
                members.map { it to 0 }
            }
            val rows = flattened.map { (s, depth) ->
                row(s, query, running, run, waitingSessionIds, depth, groupShort, true)
            }
            RosterSection(id, header, rows)
        }
    }

    private fun tree(sessions: List<RemoteSession>): List<Pair<RemoteSession, Int>> {
        val present = sessions.map { it.id }.toSet()
        val children = HashMap<String, MutableList<RemoteSession>>()
        val roots = ArrayList<RemoteSession>()
        for (session in sessions) {
            val parent = session.parentID
            if (parent != null && parent in present) {
                children.getOrPut(parent) { ArrayList() }.add(session)
            } else {
                roots.add(session)
            }
        }
        val out = ArrayList<Pair<RemoteSession, Int>>()
        val seen = HashSet<String>()
        fun walk(session: RemoteSession, depth: Int) {
            if (!seen.add(session.id)) return
            out.add(session to depth)
            for (child in children[session.id].orEmpty()) walk(child, depth + 1)
        }
        for (root in roots) walk(root, 0)
        for (session in sessions) if (session.id !in seen) walk(session, 0)
        return out
    }
}

sealed interface RosterEmpty {
    data object NotConnected : RosterEmpty
    data object Listing : RosterEmpty
    data object NoSessions : RosterEmpty
    data object NoMatches : RosterEmpty
}

object RosterRender {
    fun empty(sessionsEmpty: Boolean, isLive: Boolean, rosterAsked: Boolean): RosterEmpty = when {
        sessionsEmpty && !isLive -> RosterEmpty.NotConnected
        sessionsEmpty && !rosterAsked -> RosterEmpty.Listing
        sessionsEmpty -> RosterEmpty.NoSessions
        else -> RosterEmpty.NoMatches
    }

    fun showsControls(rowCount: Int, isLive: Boolean): Boolean = isLive || rowCount > 0
}

enum class RosterRowAction { PIN, UNPIN, RENAME, FORK, ARCHIVE, COPY_SESSION_ID }

data class RosterRowMenuItem(val action: RosterRowAction, val title: String) {
    val id: String get() = action.name.lowercase()
}

object RosterRowMenu {
    fun items(
        capabilities: Set<String>,
        pinnedSessionIds: List<String>?,
        sessionId: String,
        isRunning: Boolean,
        sessionAdminCapability: String = "session.admin.v1",
        forkCapability: String = "session.fork.v1",
    ): List<RosterRowMenuItem> {
        val admin = sessionAdminCapability in capabilities
        val items = ArrayList<RosterRowMenuItem>()
        if (admin && pinnedSessionIds != null) {
            val isPinned = sessionId in pinnedSessionIds
            items.add(RosterRowMenuItem(if (isPinned) RosterRowAction.UNPIN else RosterRowAction.PIN, if (isPinned) SessionStrings.UNPIN else SessionStrings.PIN))
        }
        if (admin) items.add(RosterRowMenuItem(RosterRowAction.RENAME, SessionStrings.RENAME))
        if (forkCapability in capabilities) items.add(RosterRowMenuItem(RosterRowAction.FORK, SessionStrings.FORK_SESSION))
        if (admin) {
            items.add(
                RosterRowMenuItem(
                    RosterRowAction.ARCHIVE,
                    if (isRunning) SessionStrings.ARCHIVE_RUNNING else SessionStrings.ARCHIVE,
                ),
            )
        }
        items.add(RosterRowMenuItem(RosterRowAction.COPY_SESSION_ID, SessionStrings.COPY_SESSION_ID))
        return items
    }
}

data class Workspace(
    val id: String,
    val path: String,
    val title: String,
    val createdAt: Double? = null,
    val updatedAt: Double? = null,
) {
    companion object {
        fun parse(value: JsonObject): Workspace? {
            val id = value.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val path = value.string("path")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val stated = value.string("title")?.trim()?.takeIf { it.isNotEmpty() }
            return Workspace(
                id = id,
                path = path,
                title = stated ?: (Roster.workspaceShortName(path) ?: path),
                createdAt = value["createdAt"].doubleOrNull,
                updatedAt = value["updatedAt"].doubleOrNull,
            )
        }
    }
}

data class WorkspaceList(
    val workspaces: List<Workspace> = emptyList(),
    val archivedSessionIDs: List<String> = emptyList(),
    val pinnedSessionIDs: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = workspaces.isEmpty()
    fun workspace(id: String): Workspace? = workspaces.firstOrNull { it.id == id }

    companion object {
        fun parse(payload: JsonObject): WorkspaceList? {
            val rows = payload.array("workspaces") ?: return null
            fun ids(key: String): List<String> =
                payload.array(key)?.mapNotNull { it.stringOrNull } ?: emptyList()
            return WorkspaceList(
                workspaces = rows.mapNotNull { (it as? JsonObject)?.let(Workspace::parse) },
                archivedSessionIDs = ids("archivedSessionIds"),
                pinnedSessionIDs = ids("pinnedSessionIds"),
            )
        }
    }
}

object SessionTitles {
    const val MAXIMUM_BATCH = 100
    const val PAGE_SIZE = 50

    fun request(ids: List<String>): JsonObject = buildJsonObject {
        put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
    }

    fun parse(payload: JsonObject): Map<String, String> {
        val titles = payload.obj("titles") ?: return emptyMap()
        return titles.entries.associate { (k, v) -> k to (v.stringOrNull ?: "") }
    }

    fun frontier(displayed: List<String>, requested: Set<String>): Int {
        var index = 0
        while (index < displayed.size && displayed[index] in requested) index += 1
        return index
    }

    fun nextBatch(
        displayed: List<String>,
        requested: Set<String>,
        startingAt: Int,
        limit: Int = PAGE_SIZE,
    ): List<String> {
        if (startingAt < 0 || startingAt >= displayed.size || limit <= 0) return emptyList()
        val cap = minOf(limit, MAXIMUM_BATCH)
        val batch = ArrayList<String>()
        val seen = HashSet<String>()
        var cursor = startingAt
        while (cursor < displayed.size && batch.size < cap) {
            val id = displayed[cursor]
            if (id !in requested && seen.add(id)) batch.add(id)
            cursor += 1
        }
        return batch
    }
}

data class RowMergeResult(
    val rows: List<RemoteSession>,
    val changed: Set<String>,
    val added: Set<String>,
    val dropped: Set<String>,
) {
    val isUnchanged: Boolean get() = changed.isEmpty() && added.isEmpty() && dropped.isEmpty()
}

data class RowDeltaResult(
    val rows: List<RemoteSession>,
    val changed: Set<String> = emptySet(),
    val added: Set<String> = emptySet(),
    val removed: Set<String> = emptySet(),
    val unknown: List<String> = emptyList(),
)

object RowMerge {
    fun merge(cached: List<RemoteSession>, incoming: List<RemoteSession>): RowMergeResult {
        val previous = LinkedHashMap<String, RemoteSession>()
        for (row in cached) if (!previous.containsKey(row.id)) previous[row.id] = row
        val rows = ArrayList<RemoteSession>(incoming.size)
        val changed = LinkedHashSet<String>()
        val added = LinkedHashSet<String>()
        val seen = HashSet<String>()
        for (row in incoming) {
            seen.add(row.id)
            val old = previous[row.id]
            when {
                old == null -> {
                    rows.add(row)
                    added.add(row.id)
                }
                old == row -> rows.add(old)
                else -> {
                    rows.add(row)
                    changed.add(row.id)
                }
            }
        }
        return RowMergeResult(rows, changed, added, previous.keys - seen)
    }

    // CE-17 / RK-11: removed wins over changed; unknown ids surface so caller can re-read without base.
    fun applyDelta(
        cached: List<RemoteSession>,
        changed: List<RemoteSession>,
        removed: List<String>,
    ): RowDeltaResult {
        val index = HashMap<String, Int>()
        cached.forEachIndexed { offset, row -> if (!index.containsKey(row.id)) index[row.id] = offset }
        val removedSet = removed.toSet()
        val replacements = HashMap<String, RemoteSession>()
        val arrivals = ArrayList<RemoteSession>()
        val seenArrivals = HashSet<String>()
        val unknown = ArrayList<String>()
        val seenUnknown = HashSet<String>()
        for (row in changed) {
            if (row.id in removedSet) {
                if (!index.containsKey(row.id) && seenUnknown.add(row.id)) unknown.add(row.id)
                continue
            }
            if (!index.containsKey(row.id)) {
                if (seenArrivals.add(row.id)) arrivals.add(row)
                if (seenUnknown.add(row.id)) unknown.add(row.id)
                continue
            }
            if (!replacements.containsKey(row.id)) replacements[row.id] = row
        }
        for (id in removed) {
            if (!index.containsKey(id) && seenUnknown.add(id)) unknown.add(id)
        }
        val rows = ArrayList<RemoteSession>(cached.size + arrivals.size)
        val moved = LinkedHashSet<String>()
        val gone = LinkedHashSet<String>()
        val seen = HashSet<String>()
        for (row in cached) {
            if (!seen.add(row.id)) continue
            if (row.id in removedSet) {
                gone.add(row.id)
                continue
            }
            val replacement = replacements[row.id]
            if (replacement == null) {
                rows.add(row)
            } else if (replacement == row) {
                rows.add(row)
            } else {
                rows.add(replacement)
                moved.add(row.id)
            }
        }
        for (row in arrivals) {
            rows.add(row)
            moved.add(row.id)
        }
        return RowDeltaResult(rows, moved, arrivals.map { it.id }.toSet(), gone, unknown)
    }
}

// Raw wire rows kept alongside RemoteSession so a delta merge never drops unknown host fields on disk.
class WireRows(rows: List<JsonObject>) {
    private val byId = LinkedHashMap<String, JsonObject>()

    init {
        for (row in rows) {
            val id = row.string("id")
            if (!id.isNullOrEmpty() && !byId.containsKey(id)) byId[id] = row
        }
    }

    fun fold(changed: List<JsonObject>, removed: List<String>) {
        val seenChanged = HashSet<String>()
        for (row in changed) {
            val id = row.string("id")
            if (!id.isNullOrEmpty() && seenChanged.add(id)) byId[id] = row
        }
        for (id in removed) byId.remove(id)
    }

    fun array(orderedIds: List<String>): List<JsonObject>? {
        val out = ArrayList<JsonObject>(orderedIds.size)
        for (id in orderedIds) out.add(byId[id] ?: return null)
        return out
    }
}

class SessionRun(
    sessions: List<RemoteSession>,
    liveTurnSessionId: String?,
    subagentRunningChildIds: Set<String>,
    jobs: List<JobView> = emptyList(),
) {
    private val running: Set<String>
    private val extra: Set<String>
    private val childOnly: Set<String>
    private val workingUnder: Map<String, Set<String>>

    init {
        val lineage = Lineage(sessions)
        val ownAgent = HashSet<String>()
        val rosterSubagents = HashSet<String>()
        for (session in sessions) {
            if (session.agentRunning) {
                ownAgent.add(session.id)
                if (session.origin == RemoteSession.SUBAGENT_ORIGIN) rosterSubagents.add(session.id)
            }
        }
        val childSeeds = subagentRunningChildIds.filter { it.isNotEmpty() }.toSet()
        val seeds = HashSet(childSeeds)
        if (!liveTurnSessionId.isNullOrEmpty()) seeds.add(liveTurnSessionId)
        for (job in jobs) {
            if (job.isActive && !job.ownerSessionID.isNullOrEmpty()) seeds.add(job.ownerSessionID)
        }
        val roster = HashSet<String>()
        for (id in ownAgent) lineage.light(id, roster)
        val extraSet = HashSet<String>()
        val child = HashSet<String>()
        for (id in seeds) {
            lineage.light(id, extraSet)
            if (id in childSeeds) lineage.lightAbove(id, child)
        }
        val ownTurn = HashSet(ownAgent)
        if (!liveTurnSessionId.isNullOrEmpty()) ownTurn.add(liveTurnSessionId)
        val rosterChild = HashSet<String>()
        for (id in rosterSubagents) lineage.lightAbove(id, rosterChild)
        val under = HashMap<String, MutableSet<String>>()
        for (id in rosterSubagents) lineage.fileUnderAncestors(id, under)
        for (id in childSeeds) lineage.fileUnderAncestors(id, under)
        running = roster + extraSet
        extra = extraSet
        childOnly = (child + rosterChild) - ownTurn
        workingUnder = under.mapValues { it.value.toSet() }
    }

    val runningIDs: Set<String> get() = running
    val extraRunningIDs: Set<String> get() = extra
    fun runningSubagentIDs(of: String): Set<String> = workingUnder[of].orEmpty()
    fun isRunning(sessionId: String): Boolean = sessionId in running
    fun isChildOnly(sessionId: String): Boolean = sessionId in childOnly
    fun word(sessionId: String): String? =
        if (sessionId !in running) null else if (sessionId in childOnly) "running a subagent" else "running"

    private class Lineage(sessions: List<RemoteSession>) {
        private val parent = HashMap<String, String>()
        private val known = HashSet<String>()

        init {
            for (session in sessions) {
                known.add(session.id)
                session.parentID?.let { parent[session.id] = it }
            }
        }

        fun light(seed: String, lit: MutableSet<String>) {
            if (!lit.add(seed)) return
            walk(seed, lit)
        }

        fun lightAbove(seed: String, lit: MutableSet<String>) = walk(seed, lit)

        fun fileUnderAncestors(seed: String, filed: MutableMap<String, MutableSet<String>>) {
            var cursor: String? = seed
            val seen = HashSet<String>()
            while (cursor != null && cursor in known) {
                val up = parent[cursor] ?: break
                if (up !in known || !seen.add(up)) break
                filed.getOrPut(up) { HashSet() }.add(seed)
                cursor = up
            }
        }

        private fun walk(seed: String, lit: MutableSet<String>) {
            var cursor: String? = seed
            while (cursor != null && cursor in known) {
                val up = parent[cursor] ?: break
                if (up !in known || !lit.add(up)) break
                cursor = up
            }
        }
    }
}

data class AgentPreset(
    val id: String,
    val isDefault: Boolean = false,
    val name: String? = null,
    val description: String? = null,
    val broken: String? = null,
) {
    val title: String get() = name?.trim()?.takeIf { it.isNotEmpty() } ?: id
    val isUsable: Boolean get() = broken == null

    companion object {
        fun parse(value: JsonObject): AgentPreset? {
            val id = value.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val broken = value.string("broken")?.takeIf { it.isNotEmpty() }
            return AgentPreset(id, value.bool("isDefault") ?: false, value.string("name"), value.string("description"), broken)
        }
    }
}

data class AgentPresetRoster(val presets: List<AgentPreset>) {
    val isEmpty: Boolean get() = presets.isEmpty()
    fun preset(id: String): AgentPreset? = presets.firstOrNull { it.id == id }

    fun selection(cardDefaultMode: String?): String? {
        presets.firstOrNull { it.isDefault && it.isUsable }?.let { return it.id }
        val mode = cardDefaultMode?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return preset(mode)?.takeIf { it.isUsable }?.id
    }

    companion object {
        fun parse(payload: JsonObject): AgentPresetRoster? {
            val rows = payload.array("presets") ?: return null
            return AgentPresetRoster(rows.mapNotNull { (it as? JsonObject)?.let(AgentPreset::parse) })
        }
    }
}

enum class CredentialState { UNKNOWN, PRESENT, ABSENT }

data class TopicThread(
    val id: String,
    val parentSessionId: String,
    val atSeq: Long? = null,
    val title: String? = null,
    val createdAt: Double, // epoch milliseconds, local phone clock per §21.5
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("parentSessionId", parentSessionId)
        if (atSeq != null) put("atSeq", atSeq)
        if (title != null) put("title", title)
        put("createdAt", createdAt)
    }

    companion object {
        const val SUMMARY_LIMIT = 80

        fun summary(from: String?): String? {
            val collapsed = from?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }?.joinToString(" ")
                ?: return null
            if (collapsed.isEmpty()) return null
            return if (collapsed.length <= SUMMARY_LIMIT) collapsed else collapsed.take(SUMMARY_LIMIT) + "…"
        }

        fun fromJson(obj: JsonObject): TopicThread? {
            val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val parent = obj.string("parentSessionId")?.takeIf { it.isNotEmpty() } ?: return null
            val created = obj["createdAt"].doubleOrNull ?: return null
            return TopicThread(id, parent, obj["atSeq"].longOrNull, obj.string("title"), created)
        }
    }
}

data class TopicThreadLedger(val threads: List<TopicThread> = emptyList()) {
    fun forParent(parentSessionId: String): List<TopicThread> = threads.filter { it.parentSessionId == parentSessionId }
    fun thread(id: String): TopicThread? = threads.firstOrNull { it.id == id }

    fun record(thread: TopicThread): TopicThreadLedger? {
        if (thread.id.isEmpty()) return null
        val next = (threads.filter { it.id != thread.id } + thread)
            .sortedWith(compareByDescending<TopicThread> { it.createdAt }.thenBy { it.id })
            .take(CAPACITY)
        return TopicThreadLedger(next)
    }

    fun encoded(): String = buildJsonObject {
        put("threads", JsonArray(threads.map { it.toJson() }))
    }.toString()

    companion object {
        const val CAPACITY = 200

        fun decode(text: String?): TopicThreadLedger {
            if (text.isNullOrEmpty()) return TopicThreadLedger()
            val root = runCatching {
                dev.dsh.whale.core.WireJson.parseToJsonElement(text) as? JsonObject
            }.getOrNull() ?: return TopicThreadLedger()
            val rows = root.array("threads") ?: return TopicThreadLedger()
            val list = rows.mapNotNull { (it as? JsonObject)?.let(TopicThread::fromJson) }
            return TopicThreadLedger(list).let { ledger ->
                TopicThreadLedger(ledger.threads.sortedWith(compareByDescending<TopicThread> { it.createdAt }.thenBy { it.id }).take(CAPACITY))
            }
        }
    }
}

data class TopicThreadPlacement(
    val thread: TopicThread,
    val afterRowIndex: Int?,
    val anchorMissing: Boolean,
) {
    val id: String get() = thread.id
}

object TopicThreadAnchors {
    fun place(threads: List<TopicThread>, rows: List<TranscriptItem>): List<TopicThreadPlacement> {
        if (threads.isEmpty()) return emptyList()
        val targetSeqs = threads.mapNotNull { it.atSeq }.toSet()
        val rowBySeq = HashMap<Long, Int>()
        if (targetSeqs.isNotEmpty()) {
            rows.forEachIndexed { index, row ->
                val seq = row.seq
                if (seq != null && seq in targetSeqs) rowBySeq[seq] = index
            }
        }
        return threads.map { thread ->
            val atSeq = thread.atSeq
            when {
                atSeq == null -> TopicThreadPlacement(thread, null, false)
                rowBySeq.containsKey(atSeq) -> TopicThreadPlacement(thread, rowBySeq[atSeq], false)
                else -> TopicThreadPlacement(thread, null, true)
            }
        }.sortedWith(compareBy<TopicThreadPlacement>({ it.afterRowIndex ?: Int.MAX_VALUE }, { it.thread.createdAt }, { it.thread.id }))
    }

    fun under(index: Int, inPlacements: List<TopicThreadPlacement>): List<TopicThreadPlacement> =
        inPlacements.filter { it.afterRowIndex == index }

    fun trailing(inPlacements: List<TopicThreadPlacement>): List<TopicThreadPlacement> =
        inPlacements.filter { it.afterRowIndex == null }
}

object SessionFork {
    fun payload(sessionId: String, atSeq: Long?): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        if (atSeq != null) put("atSeq", atSeq)
    }

    fun childSessionID(body: JsonObject): String? = body.string("sessionId")?.takeIf { it.isNotEmpty() }
}

sealed interface SessionForkRefusal {
    val sentence: String

    data object HostDoesNotServeFork : SessionForkRefusal {
        override val sentence: String get() = SessionStrings.FORK_HOST_SILENT
    }

    data class LinkNotLive(val link: dev.dsh.whale.core.LinkState) : SessionForkRefusal {
        override val sentence: String get() = SessionStrings.forkLinkNotLive(SessionStrings.linkWord(link))
    }

    data object NoOpenSession : SessionForkRefusal {
        override val sentence: String get() = SessionStrings.FORK_NO_OPEN_SESSION
    }

    data class HostAnsweredWithoutChildId(val body: String) : SessionForkRefusal {
        override val sentence: String get() = SessionStrings.forkMissingChildId(body)
    }

    data class HostAnsweredUnrecordableChildId(val id: String) : SessionForkRefusal {
        override val sentence: String get() = SessionStrings.forkUnrecordableChildId(id)
    }

    data class HostText(val text: String) : SessionForkRefusal {
        override val sentence: String get() = text
    }
}

sealed interface SessionForkOutcome {
    val thread: TopicThread? get() = (this as? Forked)?.value
    val report: String? get() = (this as? NotForked)?.refusal?.sentence

    data class Forked(val value: TopicThread) : SessionForkOutcome
    data class NotForked(val refusal: SessionForkRefusal) : SessionForkOutcome
}

enum class SessionForkEntry { SESSION_MENU, MESSAGE_ROW, ROSTER_ROW, PROSE_QUOTE, AUTOMATION }

sealed interface SessionCreateOutcome {
    val sessionId: String? get() = (this as? Created)?.id
    val report: String? get() = (this as? NotCreated)?.text

    data class Created(val id: String) : SessionCreateOutcome
    data class NotCreated(val text: String, val resultUnknown: Boolean = false) : SessionCreateOutcome
}

sealed interface SessionAdminOutcome {
    val report: String? get() = (this as? Refused)?.text
    val isDone: Boolean get() = this is Done

    data object Done : SessionAdminOutcome
    data class PartiallyArchived(val unconfirmed: Int) : SessionAdminOutcome
    data class Refused(val text: String) : SessionAdminOutcome
}
