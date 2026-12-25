package dev.dsh.whale.orchestration

import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class HubIssueStatus(val wire: String, val label: String) {
    TODO("todo", OrchestrationText.ISSUE_STATUS_TODO),
    ASSIGNED("assigned", OrchestrationText.ISSUE_STATUS_ASSIGNED),
    WAITING_HOST("waiting_host", OrchestrationText.ISSUE_STATUS_WAITING_HOST),
    RUNNING("running", OrchestrationText.ISSUE_STATUS_RUNNING),
    IN_REVIEW("in_review", OrchestrationText.ISSUE_STATUS_IN_REVIEW),
    DONE("done", OrchestrationText.ISSUE_STATUS_DONE),
    CANCELED("canceled", OrchestrationText.ISSUE_STATUS_CANCELED),
    FAILED("failed", OrchestrationText.ISSUE_STATUS_FAILED),
    ;

    val rawValue: String get() = wire
    val isTerminal: Boolean get() = this == DONE || this == CANCELED || this == FAILED

    companion object {
        fun fromWire(raw: String?): HubIssueStatus? = HubIssueStatus.values().firstOrNull { it.wire == raw }
    }
}

enum class HubAssigneeType(val wire: String) {
    MEMBER("member"),
    AGENT("agent"),
    ;

    companion object {
        fun fromWire(raw: String?): HubAssigneeType? = HubAssigneeType.values().firstOrNull { it.wire == raw }
    }
}

/**
 * Generic hub issue snapshot owned by the orchestration domain. Team module types are never
 * referenced here; callers adapt their hub issue rows to HubIssue (or HubIssue.fromJson) to join.
 */
data class HubIssue(
    val id: String,
    val issueNumber: Int,
    val title: String,
    val status: String,
    val assigneeType: HubAssigneeType? = null,
    val assigneeMemberId: String? = null,
    val assigneeAgentId: String? = null,
    val executingHostId: String? = null,
    val updatedAtMillis: Long,
    val teamId: String? = null,
    val createdAtMillis: Long? = null,
) {
    constructor(
        id: String,
        issueNumber: Int,
        title: String,
        status: String,
        assigneeType: HubAssigneeType?,
        assigneeMemberId: String?,
        assigneeAgentId: String?,
        executingHostId: String?,
        updatedAt: Instant,
        teamId: String? = null,
        createdAt: Instant? = null,
    ) : this(
        id = id,
        issueNumber = issueNumber,
        title = title,
        status = status,
        assigneeType = assigneeType,
        assigneeMemberId = assigneeMemberId,
        assigneeAgentId = assigneeAgentId,
        executingHostId = executingHostId,
        updatedAtMillis = updatedAt.toEpochMilli(),
        teamId = teamId,
        createdAtMillis = createdAt?.toEpochMilli(),
    )

    val statusKind: HubIssueStatus? get() = HubIssueStatus.fromWire(status)
    val statusLabel: String get() = statusKind?.label ?: status
    val reference: String get() = "#$issueNumber"
    val updatedAt: Instant get() = Instant.ofEpochMilli(updatedAtMillis)

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("issue_number", issueNumber)
        put("title", title)
        put("status", status)
        assigneeType?.let { put("assignee_type", it.wire) }
        assigneeMemberId?.let { put("assignee_member_id", it) }
        assigneeAgentId?.let { put("assignee_agent_id", it) }
        executingHostId?.let { put("executing_host_id", it) }
        put("updated_at", updatedAt.toString())
        teamId?.let { put("team_id", it) }
        createdAtMillis?.let { put("created_at", Instant.ofEpochMilli(it).toString()) }
    }

    companion object {
        fun fromJson(json: JsonObject): HubIssue? {
            val id = json.wireNonEmpty("id") ?: return null
            val number = (json["issue_number"] ?: json["issueNumber"]).strictInt ?: return null
            val title = json.wireString("title") ?: return null
            return HubIssue(
                id = id,
                issueNumber = number,
                title = title,
                status = json.wireString("status") ?: "",
                assigneeType = HubAssigneeType.fromWire(json.wireString("assignee_type") ?: json.wireString("assigneeType")),
                assigneeMemberId = json.wireString("assignee_member_id") ?: json.wireString("assigneeMemberId"),
                assigneeAgentId = json.wireString("assignee_agent_id") ?: json.wireString("assigneeAgentId"),
                executingHostId = json.wireString("executing_host_id") ?: json.wireString("executingHostId"),
                updatedAtMillis = timestampMillis(json["updated_at"] ?: json["updatedAtMillis"] ?: json["updatedAt"]) ?: 0L,
                teamId = json.wireString("team_id") ?: json.wireString("teamId"),
                createdAtMillis = timestampMillis(json["created_at"] ?: json["createdAtMillis"] ?: json["createdAt"]),
            )
        }

        private fun timestampMillis(element: JsonElement?): Long? {
            wireMillis(element)?.let { return it }
            val text = element.strictString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            text.toLongOrNull()?.let { return it }
            return runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        }
    }
}

data class HubMember(
    val id: String,
    val displayName: String,
    val avatarUrl: String? = null,
) {
    companion object {
        fun fromJson(json: JsonObject): HubMember? {
            val id = json.wireNonEmpty("id") ?: return null
            return HubMember(
                id = id,
                displayName = json.wireString("display_name") ?: json.wireString("displayName") ?: "",
                avatarUrl = json.wireString("avatar_url") ?: json.wireString("avatarUrl"),
            )
        }
    }
}

data class HubAgent(
    val id: String,
    val name: String,
    val hostId: String = "",
    val ownerMemberId: String = "",
    val hostStatus: String = "",
) {
    val isHostOnline: Boolean get() = hostStatus == "online"

    companion object {
        fun fromJson(json: JsonObject): HubAgent? {
            val id = json.wireNonEmpty("id") ?: return null
            return HubAgent(
                id = id,
                name = json.wireString("name") ?: "",
                hostId = json.wireString("host_id") ?: json.wireString("hostId") ?: "",
                ownerMemberId = json.wireString("owner_member_id") ?: json.wireString("ownerMemberId") ?: "",
                hostStatus = json.wireString("host_status") ?: json.wireString("hostStatus") ?: "",
            )
        }
    }
}

data class TeamMirrorLink(
    val issueId: String,
    val issueNumber: Int,
    val agentName: String? = null,
    val agentId: String? = null,
    val leaseExpiresAt: Long? = null,
) {
    val reference: String get() = "#$issueNumber"

    fun leaseWord(nowMillis: Long = System.currentTimeMillis()): String? {
        val expires = leaseExpiresAt ?: return null
        val secondsFromNow = (expires - nowMillis) / 1000L
        val relative = OrchestrationText.relativeFromNow(secondsFromNow)
        return if (expires > nowMillis) {
            OrchestrationText.leaseEnds(relative)
        } else {
            OrchestrationText.leaseEnded(relative)
        }
    }

    companion object {
        private val lineOpening = "Team issue "
        private val pattern = Regex("^Team issue (\\S+) \\(issue #(\\d+)\\) claimed for agent (.+)\\.")

        fun fromPayload(payload: BoardTeamPayload): TeamMirrorLink? {
            val number = payload.issueNumber ?: return null
            if (payload.issueId.isEmpty()) return null
            return TeamMirrorLink(
                issueId = payload.issueId,
                issueNumber = number,
                agentId = payload.agentId,
                leaseExpiresAt = payload.leaseExpiresAt,
            )
        }

        fun parse(prompt: String): TeamMirrorLink? {
            if (!prompt.startsWith(lineOpening)) return null
            val firstLine = prompt.substringBefore('\n')
            val match = pattern.find(firstLine) ?: return null
            if (match.range.first != 0 || match.range.last != firstLine.length - 1) return null
            val id = match.groupValues[1]
            val number = match.groupValues[2].toIntOrNull() ?: return null
            val agent = match.groupValues[3]
            return TeamMirrorLink(issueId = id, issueNumber = number, agentName = agent)
        }

        fun of(card: BoardTask): TeamMirrorLink? {
            card.team?.let { payload -> fromPayload(payload)?.let { return it } }
            return parse(card.prompt)
        }
    }
}

sealed interface WorkExecution {
    data class ThisHost(val running: Boolean) : WorkExecution
    data class AnotherHost(val hostId: String) : WorkExecution
    data class HostUnconfirmed(val hostId: String) : WorkExecution
    data object NoHost : WorkExecution
    data object Person : WorkExecution
    data object Unassigned : WorkExecution
}

sealed interface WorkAssignee {
    data class Member(val name: String, val avatarUrl: String? = null) : WorkAssignee
    data class Agent(val name: String, val hostOnline: Boolean? = null) : WorkAssignee
    data object Unassigned : WorkAssignee
    data object None : WorkAssignee
}

data class WorkItem(
    val source: Source,
    val card: BoardTask?,
    val issue: HubIssue?,
    val link: TeamMirrorLink?,
    val assignee: WorkAssignee,
    val execution: WorkExecution,
) {
    enum class Source { LOCAL, TEAM, UNRESOLVED_MIRROR }

    val id: String get() = issue?.let { "issue:" + it.id } ?: ("card:" + (card?.id ?: ""))
    val isTeam: Boolean get() = source != Source.LOCAL
    val issueId: String? get() = issue?.id ?: link?.issueId
    val teamReference: String? get() = issue?.reference ?: link?.reference
    val hubStatus: HubIssueStatus? get() = issue?.statusKind

    val title: String
        get() {
            issue?.let { return it.title }
            val card = card ?: return ""
            val link = link
            if (link != null && card.title.startsWith(link.reference + " ")) {
                return card.title.drop(link.reference.length + 1)
            }
            return card.title
        }

    val updatedAtMillis: Long? get() = issue?.updatedAtMillis ?: card?.updatedAt
    val updatedAt: Instant? get() = updatedAtMillis?.let(Instant::ofEpochMilli)
}

data class AgentLens(
    val agent: HubAgent,
    val ownerName: String?,
    val current: HubIssue?,
    val runsOnThisHost: Boolean,
    val waiting: Int,
) {
    val id: String get() = agent.id
}

/**
 * One-to-one join between board mirror cards and hub issues, decoupled from the Team module.
 * A mirror card links to an issue via integrations["task-board-team"] (preferred) or the first
 * prompt line. One issue is placed at most once; duplicate mirror cards remain visible as
 * UNRESOLVED_MIRROR rows and unmirrored issues are appended newest-first.
 */
object WorkItems {
    fun build(
        cards: List<BoardTask>,
        issues: List<HubIssue>,
        members: List<HubMember> = emptyList(),
        agents: List<HubAgent> = emptyList(),
        boardKnown: Boolean = true,
    ): List<WorkItem> {
        val byIssue = mirrors(cards)
        val issueById = LinkedHashMap<String, HubIssue>()
        for (issue in issues) if (!issueById.containsKey(issue.id)) issueById[issue.id] = issue
        val result = ArrayList<WorkItem>()
        val placedIssues = HashSet<String>()

        for (card in cards) {
            val link = TeamMirrorLink.of(card)
            if (link == null) {
                result.add(
                    WorkItem(
                        source = WorkItem.Source.LOCAL,
                        card = card,
                        issue = null,
                        link = null,
                        assignee = WorkAssignee.None,
                        execution = WorkExecution.ThisHost(card.hasOpenExecution),
                    ),
                )
                continue
            }
            val issue = issueById[link.issueId]
            if (issue != null && byIssue[link.issueId]?.id == card.id && !placedIssues.contains(issue.id)) {
                placedIssues.add(issue.id)
                result.add(item(issue, card, members, agents, boardKnown))
            } else {
                result.add(
                    WorkItem(
                        source = WorkItem.Source.UNRESOLVED_MIRROR,
                        card = card,
                        issue = null,
                        link = link,
                        assignee = mirrorAssignee(link, agents),
                        execution = WorkExecution.ThisHost(card.hasOpenExecution),
                    ),
                )
            }
        }

        val teamOnly = issues
            .filter { !placedIssues.contains(it.id) }
            .sortedByDescending { it.updatedAtMillis }
        for (issue in teamOnly) {
            result.add(item(issue, null, members, agents, boardKnown))
        }
        return result
    }

    fun item(
        issue: HubIssue,
        mirror: BoardTask?,
        members: List<HubMember> = emptyList(),
        agents: List<HubAgent> = emptyList(),
        boardKnown: Boolean = true,
    ): WorkItem = WorkItem(
        source = WorkItem.Source.TEAM,
        card = mirror,
        issue = issue,
        link = mirror?.let(TeamMirrorLink::of),
        assignee = assignee(issue, members, agents),
        execution = execution(issue, mirror, boardKnown),
    )

    fun mirrorAssignee(link: TeamMirrorLink, agents: List<HubAgent>): WorkAssignee {
        val byId = link.agentId?.let { id -> agents.firstOrNull { it.id == id } }
        val known = byId ?: link.agentName?.let { name -> agents.firstOrNull { it.name == name } }
        val name = known?.name ?: link.agentName ?: return WorkAssignee.Unassigned
        return WorkAssignee.Agent(name = name, hostOnline = known?.isHostOnline)
    }

    fun mirrors(cards: List<BoardTask>): Map<String, BoardTask> {
        val chosen = LinkedHashMap<String, BoardTask>()
        for (card in cards) {
            val link = TeamMirrorLink.of(card) ?: continue
            val current = chosen[link.issueId]
            if (current != null && !prefers(card, current)) continue
            chosen[link.issueId] = card
        }
        return chosen
    }

    private fun prefers(card: BoardTask, other: BoardTask): Boolean {
        if (card.hasOpenExecution != other.hasOpenExecution) return card.hasOpenExecution
        return (card.updatedAt ?: 0L) > (other.updatedAt ?: 0L)
    }

    fun assignee(
        issue: HubIssue,
        members: List<HubMember>,
        agents: List<HubAgent>,
    ): WorkAssignee = when (issue.assigneeType) {
        HubAssigneeType.MEMBER -> {
            val memberId = issue.assigneeMemberId ?: return WorkAssignee.Unassigned
            val member = members.firstOrNull { it.id == memberId }
            WorkAssignee.Member(
                name = member?.displayName ?: OrchestrationText.MEMBER_FALLBACK_NAME,
                avatarUrl = member?.avatarUrl,
            )
        }
        HubAssigneeType.AGENT -> {
            val agentId = issue.assigneeAgentId ?: return WorkAssignee.Unassigned
            val agent = agents.firstOrNull { it.id == agentId }
            WorkAssignee.Agent(
                name = agent?.name ?: OrchestrationText.AGENT_FALLBACK_NAME,
                hostOnline = agent?.isHostOnline,
            )
        }
        null -> WorkAssignee.Unassigned
    }

    fun execution(
        issue: HubIssue,
        mirror: BoardTask?,
        boardKnown: Boolean = true,
    ): WorkExecution {
        if (mirror != null) return WorkExecution.ThisHost(mirror.hasOpenExecution)
        val host = issue.executingHostId
        if (!host.isNullOrEmpty()) {
            return if (boardKnown) WorkExecution.AnotherHost(host) else WorkExecution.HostUnconfirmed(host)
        }
        return when (issue.assigneeType) {
            HubAssigneeType.AGENT -> WorkExecution.NoHost
            HubAssigneeType.MEMBER -> WorkExecution.Person
            null -> WorkExecution.Unassigned
        }
    }

    fun column(status: HubIssueStatus?): BoardColumn? = when (status) {
        HubIssueStatus.TODO, HubIssueStatus.ASSIGNED, HubIssueStatus.WAITING_HOST -> BoardColumn.TODO
        HubIssueStatus.RUNNING, HubIssueStatus.IN_REVIEW -> BoardColumn.RUNNING
        HubIssueStatus.DONE -> BoardColumn.DONE
        HubIssueStatus.FAILED, HubIssueStatus.CANCELED -> BoardColumn.FAILED
        null -> null
    }

    fun columnForWire(status: String?): BoardColumn? = column(HubIssueStatus.fromWire(status))

    fun agents(
        agents: List<HubAgent>,
        members: List<HubMember>,
        issues: List<HubIssue>,
        cards: List<BoardTask>,
    ): List<AgentLens> {
        val mirrorsByIssue = mirrors(cards)
        return agents.map { agent ->
            val assigned = issues.filter {
                it.assigneeType == HubAssigneeType.AGENT && it.assigneeAgentId == agent.id
            }
            val current = assigned.filter { it.statusKind == HubIssueStatus.RUNNING }
                .maxByOrNull { it.updatedAtMillis }
            AgentLens(
                agent = agent,
                ownerName = members.firstOrNull { it.id == agent.ownerMemberId }?.displayName,
                current = current,
                runsOnThisHost = current?.let { mirrorsByIssue[it.id] }?.hasOpenExecution ?: false,
                waiting = assigned.count { it.statusKind == HubIssueStatus.WAITING_HOST },
            )
        }.sortedWith(
            compareByDescending<AgentLens> { it.agent.isHostOnline }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.agent.name },
        )
    }

    fun recent(issues: List<HubIssue>, limit: Int = 8): List<HubIssue> =
        issues.sortedByDescending { it.updatedAtMillis }.take(limit.coerceAtLeast(0))
}
