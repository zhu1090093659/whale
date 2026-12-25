package dev.dsh.whale.ui.team

import dev.dsh.whale.team.TeamActivity
import dev.dsh.whale.team.TeamAssigneeType
import dev.dsh.whale.team.TeamHubProtocol
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamUiLogicTest {
    @Test
    fun reconnectBackoffMatchesExponentialCap() {
        assertEquals(1L, TeamUiLogic.reconnectDelaySeconds(1))
        assertEquals(2L, TeamUiLogic.reconnectDelaySeconds(2))
        assertEquals(4L, TeamUiLogic.reconnectDelaySeconds(3))
        assertEquals(8L, TeamUiLogic.reconnectDelaySeconds(4))
        assertEquals(16L, TeamUiLogic.reconnectDelaySeconds(5))
        assertEquals(30L, TeamUiLogic.reconnectDelaySeconds(6))
        assertEquals(30L, TeamUiLogic.reconnectDelaySeconds(40))
    }

    @Test
    fun questionSelectionSupportsSingleMultiAndCustom() {
        assertEquals(setOf("b"), TeamUiLogic.toggleQuestionOption(false, setOf("a"), "b"))
        assertEquals(emptySet<String>(), TeamUiLogic.toggleQuestionOption(false, setOf("a"), "a"))
        assertEquals(setOf("a", "b"), TeamUiLogic.toggleQuestionOption(true, setOf("a"), "b"))
        assertEquals(setOf("b"), TeamUiLogic.toggleQuestionOption(true, setOf("a", "b"), "a"))
        assertFalse(TeamUiLogic.canSubmitAnswer(emptySet(), "   "))
        assertTrue(TeamUiLogic.canSubmitAnswer(emptySet(), "custom"))
        assertTrue(TeamUiLogic.canSubmitAnswer(setOf("a"), ""))
        assertEquals(listOf("a", "c"), TeamUiLogic.orderedSelectedOptions(listOf("a", "b", "c"), setOf("c", "a")))
    }

    @Test
    fun mentionInsertionHandlesCursorAndSelection() {
        val first = TeamUiLogic.insertMention("", 0, 0, "alice")
        assertEquals("@alice ", first.text)
        assertEquals(7, first.cursor)
        val mid = TeamUiLogic.insertMention("hello world", 5, 5, "@bob")
        assertEquals("hello @bob  world", mid.text)
        assertEquals(11, mid.cursor)
        val replaced = TeamUiLogic.insertMention("ping @old now", 5, 9, "new")
        assertEquals("ping @new now", replaced.text)
    }

    @Test
    fun hubCallbackParserValidatesTargetStateAndCode() {
        val redirect = TeamHubProtocol.AUTH_CALLBACK_URL
        val q = TeamUiLogic.parseHubOAuthCallback("$redirect?code=abc&state=st", "st")
        assertEquals(TeamUiLogic.HubOAuthCallback.Code("abc"), q)
        val f = TeamUiLogic.parseHubOAuthCallback("$redirect#code=frag&state=st", "st")
        assertEquals(TeamUiLogic.HubOAuthCallback.Code("frag"), f)
        val body = TeamUiLogic.parseHubOAuthCallback("code=bodycode&state=st", "st")
        assertEquals(TeamUiLogic.HubOAuthCallback.Code("bodycode"), body)
        assertEquals(TeamUiLogic.HubOAuthCallback.Mismatch, TeamUiLogic.parseHubOAuthCallback("$redirect?code=abc&state=other", "st"))
        assertEquals(TeamUiLogic.HubOAuthCallback.Mismatch, TeamUiLogic.parseHubOAuthCallback("whale://auth/github?code=abc&state=st", "st"))
        val denied = TeamUiLogic.parseHubOAuthCallback("$redirect?error=access_denied&state=st", "st")
        assertTrue(denied is TeamUiLogic.HubOAuthCallback.Failure)
    }

    @Test
    fun activityWordsAndIssueFiltersMatchDomainSemantics() {
        val approved = TeamActivity(
            id = "a1", issueId = "i1", actorType = "member", actorId = "m1",
            activityType = "issue.approved", createdAtEpochMs = 1_000L,
        )
        assertEquals("Ada approved this", TeamUiLogic.activitySentence(approved, mapOf("m1" to "Ada"), emptyMap()))
        val offline = TeamActivity(
            id = "a2", issueId = "i1", actorType = "host", actorId = null,
            activityType = "issue.host_offline", createdAtEpochMs = 2_000L,
        )
        assertEquals("The execution host went offline", TeamUiLogic.activitySentence(offline, emptyMap(), emptyMap()))

        val mine = TeamIssue(
            id = "i1", teamId = "t1", issueNumber = 1, title = "One", status = "assigned",
            creatorMemberId = "m2", assigneeType = TeamAssigneeType.MEMBER, assigneeMemberId = "m1",
            createdAtEpochMs = 1L, updatedAtEpochMs = 2L,
        )
        val other = TeamIssue(
            id = "i2", teamId = "t1", issueNumber = 2, title = "Two", status = "done",
            creatorMemberId = "m1", createdAtEpochMs = 1L, updatedAtEpochMs = 3L,
        )
        assertEquals(listOf("i1"), TeamUiLogic.filterIssues(listOf(mine, other), TeamIssueStatus.ASSIGNED, "m1").map { it.id })
        assertEquals(2, TeamUiLogic.filterIssues(listOf(mine, other), null, null).size)
    }
}
