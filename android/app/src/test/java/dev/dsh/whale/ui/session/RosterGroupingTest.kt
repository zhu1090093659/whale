package dev.dsh.whale.ui.session

import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.SubagentThreads
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.session.model.RosterGrouping
import dev.dsh.whale.session.model.RosterQuery
import dev.dsh.whale.session.store.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RosterGroupingTest {
    @Test fun homeShowsParentActivityButNeverPromotesOrphanedRunsOrHidesForks() {
        val root = session("root")
        val child = session("child", parentId = "root", origin = "subagent")
        val nested = session("nested", parentId = "child", origin = "subagent", running = true)
        val fork = session("fork", parentId = "root")
        val orphan = session("orphan", parentId = "deleted", origin = "subagent", running = true)
        val state = SessionState(sessions = listOf(root, child, nested, fork, orphan))
        for (grouping in RosterGrouping.entries) {
            val filter = SessionRosterFilter(grouping = grouping)
            val home = buildRosterSnapshot(state, filter)
            assertEquals(setOf("root", "fork"), home.displayedIds.toSet())
            assertEquals(1, home.inbox.runningCount)
            assertEquals(listOf("root"), buildRosterSnapshot(state, filter.copy(runningOnly = true)).displayedIds)
            assertTrue(buildRosterSnapshot(state, filter.copy(needle = "child")).displayedIds.isEmpty())
            val removed = state.copy(sessions = listOf(child, nested, orphan))
            assertTrue(buildRosterSnapshot(removed, filter).displayedIds.isEmpty())
            assertTrue(buildRosterSnapshot(removed.copy(sessions = removed.sessions + root.copy(archived = true)), filter).displayedIds.isEmpty())
        }
        assertEquals(setOf("child", "nested"), Roster.subagentDescendants(state.sessions, "root"))
        assertEquals(setOf("nested"), Roster.subagentDescendants(listOf(child.copy(parentSessionId = "nested"), nested), "child"))
    }

    @Test fun runListRecoversMissingCatalogWithoutOverwritingLiveOrSettledRuns() {
        val state = SessionState(selectedSessionId = "root", sessions = listOf(
            session("run", title = "Worker", parentId = "root", origin = "subagent", running = true),
            session("idle", parentId = "root", origin = "subagent"),
            session("done", title = "", parentId = "root", origin = "subagent", running = true),
            session("live", parentId = "root", origin = "subagent"),
            session("nested", parentId = "run", origin = "subagent"),
            session("branch", parentId = "root"),
        ), threads = SubagentThreads().catalog("done", "call", label = "Original").settle("done", 7, "ok").catalog("live"))
        val runs = state.subagentRuns("root")
        assertEquals(4, runs.size)
        assertEquals(setOf("run", "live"), runs.take(2).map { it.childId }.toSet())
        assertEquals("Worker", runs.single { it.childId == "run" }.title)
        assertEquals(SubagentThread.State.RESTORED, runs.single { it.childId == "idle" }.state)
        assertEquals(state.threads.thread("done"), runs.single { it.childId == "done" })
        val named = state.copy(sessions = state.sessions.map { if (it.id == "done") it.copy(title = "Renamed") else it })
        assertEquals(state.threads.thread("done")?.copy(label = "Renamed"), named.subagentRuns("root").single { it.childId == "done" })
        val fetched = named.copy(titles = mapOf("done" to "Fetched", "idle" to "Specific"))
        assertEquals("Fetched", fetched.subagentRuns("root").single { it.childId == "done" }.title)
        assertEquals("Specific", fetched.subagentRuns("root").single { it.childId == "idle" }.title)
        assertEquals("Fetched", fetched.copy(sessions = emptyList()).subagentRuns("root").single { it.childId == "done" }.title)
        assertEquals(listOf("nested"), state.subagentRuns("run").map { it.childId })
        assertTrue(state.subagentRuns("other").isEmpty())
    }


    private fun session(
        id: String,
        cwd: String = "/work/alpha",
        title: String = "Title " + id,
        running: Boolean = false,
        parentId: String? = null,
        origin: String? = null,
        updatedAt: Double = 1000.0,
    ) = RemoteSession(
        id = id,
        title = title,
        updatedAt = updatedAt,
        agentRunning = running,
        cwd = cwd,
        parentSessionId = parentId,
        origin = origin,
    )

    @Test
    fun explicitTreeIncludesChildrenWithoutDuplicatingTopLevelOrHeaderCount() {
        val root = session("root", title = "Root")
        val child = session("child", title = "Child", parentId = "root", origin = RemoteSession.SUBAGENT_ORIGIN)
        val sibling = session("sibling", title = "Sibling")
        val state = SessionState(
            link = LinkState.Live(paired = true),
            paired = true,
            sessions = listOf(root, child, sibling),
        )
        val filter = SessionRosterFilter(hideSubagent = false)
        val snapshot = buildRosterSnapshot(state, filter)
        assertEquals(RosterGrouping.WORKSPACE_TREE, filter.grouping)
        val rows = snapshot.groups.single().rows
        assertEquals(setOf("root", "child", "sibling"), rows.map { it.id }.toSet())
        val rootIndex = rows.indexOfFirst { it.id == "root" }
        assertEquals("child", rows[rootIndex + 1].id)
        assertEquals(0, rows[rootIndex].depth)
        assertEquals(1, rows[rootIndex + 1].depth)
        assertTrue("root" in snapshot.groups.single().parentIds)
        assertEquals(2, snapshot.groups.single().totalRows)
        assertEquals(2, snapshot.totalMatchingRows)

        val folded = buildRosterSnapshot(state, filter.copy(collapsedParents = setOf("root")))
        assertFalse("child" in folded.displayedIds)
        assertTrue("root" in folded.displayedIds)
        assertEquals(2, folded.groups.single().totalRows)

        val explicitFlat = buildRosterSnapshot(state, filter.copy(grouping = RosterGrouping.WORKSPACE))
        assertEquals(3, explicitFlat.groups.single().totalRows)

        val treeSections = Roster.sections(listOf(root, child), RosterQuery(grouping = RosterGrouping.WORKSPACE_TREE))
        assertEquals(1, Roster.topLevelRowCount(treeSections))
        assertEquals(1, Roster.topLevelSessionCount(listOf(root, child)))
        assertTrue(treeSections.single().rows.last().isSubagent)
    }

    @Test
    fun searchAndRunningFiltersKeepMatchingSubagentUnderParentAndHideFilterHidesIt() {
        val root = session("root", title = "Root session", running = false)
        val child = session("child", title = "Needle child", parentId = "root", origin = RemoteSession.SUBAGENT_ORIGIN, running = true)
        val other = session("other", title = "Other", origin = RemoteSession.SUBAGENT_ORIGIN)
        val state = SessionState(
            link = LinkState.Live(paired = true),
            paired = true,
            sessions = listOf(root, child, other),
        )

        val searched = buildRosterSnapshot(state, SessionRosterFilter(needle = "needle child", hideSubagent = false))
        assertEquals(listOf("root", "child"), searched.displayedIds)
        assertEquals(listOf(0, 1), searched.groups.single().rows.map { it.depth })
        assertEquals(1, searched.groups.single().totalRows)

        val running = buildRosterSnapshot(state, SessionRosterFilter(runningOnly = true, hideSubagent = false))
        assertTrue("child" in running.displayedIds)
        val childIndex = running.displayedIds.indexOf("child")
        assertTrue(running.groups.single().rows[childIndex].depth == 1 || "root" !in running.displayedIds)

        val hidden = buildRosterSnapshot(state, SessionRosterFilter(hideSubagent = true))
        assertEquals(listOf("root"), hidden.displayedIds)
        assertEquals(1, hidden.groups.single().totalRows)
    }

    @Test
    fun multiGenerationTreeReportsRootCountOnly() {
        val root = session("root")
        val child = session("child", parentId = "root", origin = RemoteSession.SUBAGENT_ORIGIN)
        val grand = session("grand", parentId = "child", origin = RemoteSession.SUBAGENT_ORIGIN)
        val sections = Roster.sections(listOf(root, child, grand), RosterQuery(grouping = RosterGrouping.WORKSPACE_TREE))
        val rows = sections.single().rows
        assertEquals(listOf(0, 1, 2), rows.map { it.depth })
        assertFalse(rows[0].isSubagent)
        assertTrue(rows[1].isSubagent)
        assertEquals(1, Roster.topLevelRowCount(sections))
    }
}
