package dev.dsh.whale.orchestration

import dev.dsh.whale.core.WireJson
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkItemsAndTaskMessageTest {
    private fun j(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject

    private val agents = listOf(
        HubAgent(id = "agent_qa", name = "qa-bot", hostId = "host_a", ownerMemberId = "mem_ren", hostStatus = "online"),
        HubAgent(id = "agent_rel", name = "release-bot", hostId = "host_b", ownerMemberId = "mem_mei", hostStatus = "offline"),
    )

    private fun issue(
        id: String,
        number: Int,
        status: String,
        agent: String? = null,
        member: String? = null,
        host: String? = null,
        updated: Long = 0L,
    ) = HubIssue(
        id = id,
        issueNumber = number,
        title = "Issue " + number,
        status = status,
        assigneeType = if (agent != null) HubAssigneeType.AGENT else if (member != null) HubAssigneeType.MEMBER else null,
        assigneeMemberId = member,
        assigneeAgentId = agent,
        executingHostId = host,
        updatedAtMillis = updated,
    )

    private fun mirror(
        cardId: String,
        issueId: String,
        number: Int,
        agent: String = "qa-bot",
        open: Boolean = false,
        updated: Long = 0L,
    ) = BoardTask(
        id = cardId,
        title = "#" + number + " Issue " + number,
        prompt = "Team issue " + issueId + " (issue #" + number + ") claimed for agent " + agent + ".\n\nIssue " + number,
        status = if (open) "running" else "done",
        updatedAt = updated,
        executions = listOf(BoardExecution(id = cardId + "-x", startedAt = 1, endedAt = if (open) null else 2)),
    )

    @Test fun mirrorPromptAndPayloadRules() {
        assertEquals(
            TeamMirrorLink(issueId = "issue_01j7", issueNumber = 11, agentName = "qa-bot"),
            TeamMirrorLink.parse("Team issue issue_01j7 (issue #11) claimed for agent qa-bot.\n\nBody"),
        )
        assertNull(TeamMirrorLink.parse("Fix the Team issue issue_01j7 (issue #11) bug"))
        assertNull(TeamMirrorLink.parse(" Team issue issue_01j7 (issue #11) claimed for agent qa-bot."))
        assertNull(TeamMirrorLink.parse("\nTeam issue issue_01j7 (issue #11) claimed for agent qa-bot."))
        assertNull(TeamMirrorLink.parse("Rework.\n\nTeam issue issue_01j7 (issue #11) claimed for agent qa-bot."))
        assertNull(TeamMirrorLink.parse("Team issue issue_01j7 (issue #11) claimed for agent qa-bot. trailing"))
        assertNull(TeamMirrorLink.parse(""))

        val card = BoardTask(
            id = "task-m",
            title = "#11 Mirror",
            status = "running",
            prompt = "Team issue issue_prompt (issue #11) claimed for agent qa-bot.\n\nBody",
            team = BoardTeamPayload(issueId = "issue_payload", issueNumber = 11, agentId = "agent_qa"),
        )
        val link = TeamMirrorLink.of(card)!!
        assertEquals("issue_payload", link.issueId)
        assertEquals("agent_qa", link.agentId)
        assertNull(link.agentName)

        val noNumber = card.copy(team = BoardTeamPayload(issueId = "issue_payload", issueNumber = null))
        assertEquals("issue_prompt", TeamMirrorLink.of(noNumber)?.issueId)
        assertEquals("issue_01j7", mirror("c", "issue_01j7", 11).let { TeamMirrorLink.of(it)?.issueId })

        val parsedViaJson = BoardTask.parse(j("""{"id":"task-m","title":"#11 Confirm","status":"running","prompt":"rewritten","integrations":{"task-board-team":{"issueId":"issue_01j7","issueNumber":11,"leaseExpiresAt":1793321214072,"agentId":"agent_qa","leaseToken":"secret"}}}"""))!!
        val fromWire = TeamMirrorLink.of(parsedViaJson)!!
        assertEquals("issue_01j7", fromWire.issueId)
        assertEquals(11, fromWire.issueNumber)
        assertEquals(1793321214072L, fromWire.leaseExpiresAt)
        assertEquals("agent_qa", fromWire.agentId)

        val now = 1_800_000_000_000L
        assertTrue(TeamMirrorLink(issueId = "i", issueNumber = 1, leaseExpiresAt = now + 1_200_000L).leaseWord(now)!!.startsWith("lease ends"))
        assertTrue(TeamMirrorLink(issueId = "i", issueNumber = 1, leaseExpiresAt = now - 1_200_000L).leaseWord(now)!!.startsWith("lease ended"))
        assertNull(TeamMirrorLink(issueId = "i", issueNumber = 1).leaseWord(now))
    }

    @Test fun oneToOneJoinBetweenMirrorAndIssue() {
        val card = mirror("task-m", "issue_11", 11, open = true)
        val local = BoardTask(id = "task-l", title = "Local", status = "todo")
        val items = WorkItems.build(
            cards = listOf(local, card),
            issues = listOf(issue("issue_11", 11, "running", agent = "agent_qa", host = "host_a")),
            members = emptyList(),
            agents = agents,
        )
        assertEquals(2, items.size)
        assertEquals(listOf("card:task-l", "issue:issue_11"), items.map { it.id })
        val merged = items[1]
        assertEquals(WorkItem.Source.TEAM, merged.source)
        assertEquals("task-m", merged.card?.id)
        assertEquals("issue_11", merged.issue?.id)
        assertEquals(WorkExecution.ThisHost(running = true), merged.execution)
        assertEquals(WorkAssignee.Agent(name = "qa-bot", hostOnline = true), merged.assignee)
        assertEquals("Issue 11", merged.title)
        assertEquals("#11", merged.teamReference)
        assertEquals(WorkItem.Source.LOCAL, items[0].source)
        assertEquals(WorkAssignee.None, items[0].assignee)

        val old = mirror("task-old", "issue_11", 11, updated = 50)
        val live = mirror("task-live", "issue_11", 11, open = true, updated = 10)
        val dup = WorkItems.build(
            cards = listOf(old, live),
            issues = listOf(issue("issue_11", 11, "running", agent = "agent_qa")),
            agents = agents,
        )
        assertEquals(2, dup.size)
        assertEquals(1, dup.count { it.source == WorkItem.Source.TEAM && it.issue?.id == "issue_11" })
        assertEquals(1, dup.count { it.source == WorkItem.Source.UNRESOLVED_MIRROR })
        assertEquals("task-live", dup.first { it.source == WorkItem.Source.TEAM }.card?.id)
        assertEquals("task-old", dup.first { it.source == WorkItem.Source.UNRESOLVED_MIRROR }.card?.id)

        val olderDone = mirror("task-a", "issue_11", 11, open = false, updated = 10)
        val newerDone = mirror("task-b", "issue_11", 11, open = false, updated = 50)
        assertEquals("task-b", WorkItems.mirrors(listOf(olderDone, newerDone))["issue_11"]?.id)
    }

    @Test fun unresolvedMirrorsUnmirroredIssuesAndColumns() {
        val ghostCard = BoardTask(
            id = "task-m",
            title = "#12 Confirm the hello capability name",
            prompt = "",
            status = "done",
            team = BoardTeamPayload(issueId = "issue_12", issueNumber = 12, agentId = "agent_rel"),
        )
        val ghostItems = WorkItems.build(cards = listOf(ghostCard), issues = emptyList(), agents = agents)
        assertEquals(1, ghostItems.size)
        assertEquals(WorkItem.Source.UNRESOLVED_MIRROR, ghostItems[0].source)
        assertEquals("#12", ghostItems[0].teamReference)
        assertEquals("Confirm the hello capability name", ghostItems[0].title)
        assertEquals(WorkAssignee.Agent(name = "release-bot", hostOnline = false), ghostItems[0].assignee)
        assertNull(ghostItems[0].hubStatus)

        val noAgentCard = BoardTask(
            id = "c99",
            title = "#99 Issue 99",
            status = "todo",
            prompt = "Team issue issue_99 (issue #99) claimed for agent ghost-bot.",
        )
        val noAgentItem = WorkItems.build(cards = listOf(noAgentCard), issues = emptyList(), agents = agents)[0]
        assertEquals("Issue 99", noAgentItem.title)
        assertEquals(WorkAssignee.Agent(name = "ghost-bot", hostOnline = null), noAgentItem.assignee)

        val hubIssues = listOf(
            issue("issue_15", 15, "waiting_host", agent = "agent_rel", updated = 30),
            issue("issue_13", 13, "running", agent = "agent_qa", host = "host_z", updated = 20),
            issue("issue_12", 12, "assigned", member = "mem_mei", updated = 10),
        )
        val items = WorkItems.build(cards = emptyList(), issues = hubIssues, members = emptyList(), agents = agents)
        assertEquals(listOf("#15", "#13", "#12"), items.map { it.teamReference })
        assertEquals(WorkExecution.NoHost, items[0].execution)
        assertEquals(WorkAssignee.Agent(name = "release-bot", hostOnline = false), items[0].assignee)
        assertEquals(WorkExecution.AnotherHost("host_z"), items[1].execution)
        assertEquals(WorkExecution.Person, items[2].execution)
        assertEquals(WorkAssignee.Member(name = "A member", avatarUrl = null), items[2].assignee)

        val unread = WorkItems.build(cards = emptyList(), issues = hubIssues, boardKnown = false)
        assertEquals(WorkExecution.HostUnconfirmed("host_z"), unread[1].execution)

        assertEquals(BoardColumn.TODO, WorkItems.column(HubIssueStatus.WAITING_HOST))
        assertEquals(BoardColumn.TODO, WorkItems.column(HubIssueStatus.ASSIGNED))
        assertEquals(BoardColumn.RUNNING, WorkItems.column(HubIssueStatus.IN_REVIEW))
        assertEquals(BoardColumn.FAILED, WorkItems.column(HubIssueStatus.CANCELED))
        assertEquals(BoardColumn.DONE, WorkItems.column(HubIssueStatus.DONE))
        assertNull(WorkItems.column(null))
        assertTrue(HubIssueStatus.DONE.isTerminal)
        assertFalse(HubIssueStatus.RUNNING.isTerminal)
    }

    @Test fun genericHubIssueJsonDecouplingAndAgentLenses() {
        val wireIssue = HubIssue.fromJson(j("""{"id":"iss-1","issue_number":42,"title":"Hub title","status":"in_review","assignee_type":"agent","assignee_agent_id":"agent_qa","team_id":"team_1","updated_at":"2026-10-20T12:00:00Z"}"""))!!
        assertEquals("iss-1", wireIssue.id)
        assertEquals(42, wireIssue.issueNumber)
        assertEquals(HubIssueStatus.IN_REVIEW, wireIssue.statusKind)
        assertEquals("In review", wireIssue.statusLabel)
        assertEquals(Instant.parse("2026-10-20T12:00:00Z").toEpochMilli(), wireIssue.updatedAtMillis)
        assertEquals("#42", wireIssue.reference)
        assertEquals(wireIssue.id, HubIssue.fromJson(wireIssue.toJson())?.id)

        val issues = listOf(
            issue("issue_11", 11, "running", agent = "agent_qa", host = "host_a", updated = 10),
            issue("issue_15", 15, "waiting_host", agent = "agent_rel", updated = 20),
        )
        val lenses = WorkItems.agents(
            agents = agents,
            members = listOf(HubMember(id = "mem_ren", displayName = "Ren")),
            issues = issues,
            cards = listOf(mirror("task-m", "issue_11", 11, open = true)),
        )
        assertEquals(listOf("qa-bot", "release-bot"), lenses.map { it.agent.name })
        assertEquals("#11", lenses[0].current?.reference)
        assertTrue(lenses[0].runsOnThisHost)
        assertEquals("Ren", lenses[0].ownerName)
        assertNull(lenses[1].current)
        assertEquals(1, lenses[1].waiting)
        assertNull(lenses[1].ownerName)
        assertEquals(listOf("issue_15", "issue_11"), WorkItems.recent(issues, limit = 2).map { it.id })
        assertEquals(1, WorkItems.recent(issues, limit = 1).size)
    }

    @Test fun messageActorParsingAndDerivation() {
        val fromUser = MessageActor.derived(j("""{"kind":"user","senderSessionId":"u1"}"""))!!
        assertEquals(MessageActor.Kind.HUMAN, fromUser.kind)
        assertNull(fromUser.sessionId)

        val fromAgent = MessageActor.derived(j("""{"kind":"agent-message","senderSessionId":"child-a"}"""))!!
        assertEquals(MessageActor.Kind.AGENT, fromAgent.kind)
        assertEquals("child-a", fromAgent.sessionId)
        assertFalse(fromAgent.isSettleNotice)
        assertTrue(fromAgent.speaksForAChild)
        assertEquals(fromAgent, MessageActor.parse(fromAgent.toJson()))

        val settled = MessageActor.derived(j("""{"kind":"subagent-settled","senderSessionId":"child-a"}"""))!!
        assertTrue(settled.isSettleNotice)
        val other = MessageActor.derived(j("""{"kind":"system-note"}"""))!!
        assertEquals(MessageActor.Kind.SYSTEM, other.kind)
        assertNull(MessageActor.derived(j("""{}""")))

        val entry = j("""{"actor":{"kind":"agent","sourceKind":"agent-message","sessionId":"explicit"}}""")
        val data = j("""{"source":{"kind":"agent-message","senderSessionId":"from-source"}}""")
        assertEquals("explicit", MessageActor.from(entry, data)?.sessionId)
    }

    @Test fun taskMessageInboundOutboundMergeAndCodec() {
        val agent = MessageActor(MessageActor.Kind.AGENT, "agent-message", "child-a")
        val noticeActor = MessageActor(MessageActor.Kind.AGENT, "subagent-settled", "child-a")
        assertNull(TaskMessage.inbound(null, "relay", "text"))
        assertNull(TaskMessage.inbound(MessageActor(MessageActor.Kind.HUMAN, "user"), "relay", "text"))
        assertNull(TaskMessage.inbound(agent, "relay", ""))

        val relay = TaskMessage.inbound(agent, "relay", "probe result")!!
        assertEquals(TaskMessage.Kind.RELAY, relay.kind)
        assertEquals(TaskMessage.Direction.INBOUND, relay.direction)
        assertEquals("child-a", relay.peerSessionId)
        assertEquals("relay", relay.form)
        assertEquals("agent-message", relay.sourceKind)
        assertFalse(relay.isNotice)
        assertFalse(relay.isMerged)

        val notice = TaskMessage.inbound(noticeActor, "notice", "done")!!
        assertTrue(notice.isNotice)
        assertEquals(TaskMessage.Kind.NOTICE, notice.kind)

        assertNull(TaskMessage.outbound("bash", j("""{"command":"ls"}"""), "call_1"))
        val sent = TaskMessage.outbound("send_message", JsonPrimitive("{\"agent_id\":\"session-child\",\"message\":\"go and check\"}"), "call_1")!!
        assertEquals(TaskMessage.Kind.SENT, sent.message.kind)
        assertEquals(TaskMessage.Direction.OUTBOUND, sent.message.direction)
        assertEquals("session-child", sent.message.peerSessionId)
        assertEquals("tool", sent.message.sourceKind)
        assertEquals("send_message", sent.message.toolName)
        assertEquals("call_1", sent.message.callId)
        assertEquals("go and check", sent.text)
        assertEquals(sent.message, TaskMessage.parse(sent.message.toJson()))
        assertTrue(TaskMessage.isOutboundTool("send_message"))
        assertEquals("send_message", TaskMessage.outboundToolName)
        assertEquals(j("""{"agent_id":"x"}"""), TaskMessage.arguments(JsonPrimitive("""{"agent_id":"x"}""")))
        assertNull(TaskMessage.arguments(JsonPrimitive("not json")))

        val base = TaskMessage(kind = TaskMessage.Kind.RELAY, peerSessionId = "child-a")
        val m1 = base.merging(10)
        assertEquals(2, m1.count)
        assertEquals(listOf(10), m1.seqs)
        assertTrue(m1.isMerged)
        assertTrue(m1.covers(10))
        assertFalse(m1.covers(11))
        assertFalse(m1.covers(null))
        val r1 = m1.recording(11)
        assertEquals(2, r1.count)
        assertTrue(r1.covers(11))

        assertTrue(base.canMerge(TaskMessage(kind = TaskMessage.Kind.RELAY, peerSessionId = "child-a")))
        assertFalse(base.canMerge(TaskMessage(kind = TaskMessage.Kind.RELAY, peerSessionId = "child-b")))
        assertFalse(base.canMerge(TaskMessage(kind = TaskMessage.Kind.RELAY, peerSessionId = null)))
        assertFalse(base.canMerge(notice))
        val sentA = TaskMessage(kind = TaskMessage.Kind.SENT, peerSessionId = "child-a")
        assertFalse(sentA.canMerge(sentA.copy()))
    }
}
