package dev.dsh.whale.ui.session

import dev.dsh.whale.core.LinkState
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.model.AgentPreset
import dev.dsh.whale.session.model.AgentPresetRoster
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.AttachmentLimits
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.ModelCatalog
import dev.dsh.whale.session.model.ModelChoice
import dev.dsh.whale.session.model.ModelProviderGroup
import dev.dsh.whale.session.model.ModelReasoning
import dev.dsh.whale.session.model.ModelSelection
import dev.dsh.whale.session.model.PermissionCurrent
import dev.dsh.whale.session.model.PermissionPreset
import dev.dsh.whale.session.model.ImMessageEnvelope
import dev.dsh.whale.session.model.QuestionOption
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.Questions
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.RosterEmpty
import dev.dsh.whale.session.model.RosterGrouping
import dev.dsh.whale.session.model.RosterOrdering
import dev.dsh.whale.session.model.RosterScope
import dev.dsh.whale.session.model.SlashCommandCatalog
import dev.dsh.whale.session.model.SlashCommandItem
import dev.dsh.whale.session.model.StepTiming
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.TokenUsage
import dev.dsh.whale.session.model.TranscriptGap
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.UsageTotals
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.UsageBalanceRefusal
import dev.dsh.whale.session.model.UsageBalanceRefusalCode
import dev.dsh.whale.session.model.Workspace
import dev.dsh.whale.session.model.WorkspaceList
import dev.dsh.whale.session.store.SessionState
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionUiLogicTest {
    @Test fun rosterScopeRestoresStableChoicesWithoutTransientSearchOrFilters() {
        val original = SessionRosterFilter(
            needle = "do not persist", runningOnly = true, waitingOnly = true,
            grouping = RosterGrouping.WORKSPACE, ordering = RosterOrdering.MANUAL,
            hideBlank = true, hideSubagent = false,
            manualOrder = listOf("b", "a"), collapsedSections = setOf("cwd:/work/a"),
            collapsedParents = setOf("parent"),
        )
        val restored = SessionRosterFilter.fromScope(RosterScope.decode(original.scope.encoded()))
        assertEquals(original.scope, restored.scope)
        assertEquals("", restored.needle)
        assertFalse(restored.runningOnly)
        assertFalse(restored.waitingOnly)
        assertEquals(RosterScope(), RosterScope.decode("not json"))
        assertEquals(RosterGrouping.WORKSPACE_TREE, RosterScope.decode("{\"grouping\":\"future\"}").grouping)
    }

    @Test fun enteringWorkspaceTreeRevealsTheChildRowsThatMakeItDistinct() {
        val flat = SessionRosterFilter(grouping = RosterGrouping.WORKSPACE, hideSubagent = true)
        val tree = flat.withGrouping(RosterGrouping.WORKSPACE_TREE)
        assertEquals(RosterGrouping.WORKSPACE_TREE, tree.grouping)
        assertFalse(tree.hideSubagent)
        assertFalse(tree.withGrouping(RosterGrouping.SINGLE).hideSubagent)
        assertTrue(flat.withGrouping(RosterGrouping.SINGLE).hideSubagent)
    }

    @Test fun waitingOnSubagentHighlightsParentAndKeepsInboxTarget() {
        val request = question(sessionId = "run", items = listOf(RemoteQuestion("1", "Proceed?")))
        val state = SessionState(sessions = listOf(session("p"), session("run", parentId = "p", origin = "subagent")),
            questions = listOf(request))
        val snapshot = buildRosterSnapshot(state, SessionRosterFilter(waitingOnly = true))
        assertEquals(listOf("p"), snapshot.displayedIds)
        assertEquals("run", snapshot.inbox.questions.single().sessionID)
    }



    private fun session(
        id: String,
        cwd: String = "/work/alpha",
        running: Boolean = false,
        parentId: String? = null,
        origin: String? = null,
        blank: Boolean = false,
        archived: Boolean? = null,
        updatedAt: Double = 1000.0,
    ) = RemoteSession(
        id = id,
        title = "",
        updatedAt = updatedAt,
        agentRunning = running,
        cwd = cwd,
        parentSessionId = parentId,
        origin = origin,
        blank = blank,
        archived = archived,
    )

    private fun question(
        sessionId: String = "s1",
        callId: String = "c1",
        items: List<RemoteQuestion>,
        state: String = QuestionRequest.STATE_OPEN,
    ) = QuestionRequest(
        sessionID = sessionId,
        callID = callId,
        state = state,
        questions = items,
    )

    @Test
    fun adaptiveLayoutUsesExpandedBreakpoint() {
        assertEquals(SessionAdaptiveLayout.NARROW, SessionAdaptiveLayout.forWidth(412f))
        assertEquals(SessionAdaptiveLayout.NARROW, SessionAdaptiveLayout.forWidth(839.9f))
        assertEquals(SessionAdaptiveLayout.WIDE, SessionAdaptiveLayout.forWidth(840f))
        assertEquals(SessionAdaptiveLayout.WIDE, SessionAdaptiveLayout.forWidth(1280f))
    }

    @Test
    fun contextBlockModesMatchDisplayContract() {
        val ctx = dev.dsh.whale.session.model.InjectedContext(
            dev.dsh.whale.session.model.InjectedContext.Kind.RUNTIME_CONTEXT,
            "First line\nsecond line",
        )
        assertTrue(ContextBlockMode.FOLDED.drawsSurface)
        assertTrue(ContextBlockMode.FOLDED.allowsBody)
        assertEquals("First line", ContextBlockMode.SUMMARY_ONLY.secondaryLine(ctx))
        assertFalse(ContextBlockMode.HIDDEN.drawsSurface)
        assertNull(ContextBlockMode.HIDDEN.secondaryLine(ctx))
        assertEquals(ContextBlockMode.FOLDED, ContextBlockMode.fromLabel(null))
    }

    @Test
    fun registrySuppressesDeletedWorkspacePlaceholdersButNotHistoryOrActiveSessions() {
        val old = "/work/gone"
        val pending = question(sessionId = "waiting", items = listOf(RemoteQuestion("1", "Proceed?")))
        val state = SessionState(
            sessions = listOf(
                session("placeholder", old, blank = true),
                session("current", "C:\\Work\\Current\\", blank = true),
                session("named", old, blank = true),
                session("running", old, running = true, blank = true),
                session("pinned", old, blank = true),
                session("waiting", old, blank = true),
                session("history", old),
                session("legacy", old).copy(blank = null),
                session("parent", old, blank = true),
                session("fork", old, parentId = "parent", blank = true),
            ),
            workspaces = WorkspaceList(listOf(Workspace("live", "c:/work/current", "Current")), pinnedSessionIDs = listOf("pinned")),
            titles = mapOf("named" to "Keep me"),
            questions = listOf(pending),
        )
        for (grouping in RosterGrouping.entries) {
            val snapshot = buildRosterSnapshot(state, SessionRosterFilter(grouping = grouping))
            assertEquals(state.sessions.map { it.id }.toSet() - "placeholder", snapshot.displayedIds.toSet())
            assertFalse(snapshot.groups.any { it.header.title == "gone" })
            val rows = snapshot.groups.flatMap { it.rows }.associateBy { it.id }
            assertEquals("Keep me", rows.getValue("named").label)
            assertEquals("Current", rows.getValue("current").workspaceShort)
            assertNull(rows.getValue("history").workspaceShort)
            assertTrue(rows.getValue("waiting").waitingOnYou)
        }
        assertEquals(old, state.sessions.first { it.id == "history" }.cwd)
    }

    @Test
    fun missingRegistryAllowsLegacyCwdButAnEmptyRegistryRemovesTheLastPhantomGroup() {
        val state = SessionState(
            link = LinkState.Live(paired = true), paired = true, rosterAsked = true,
            sessions = listOf(session("empty", "/deleted", blank = true)),
        )
        val filter = SessionRosterFilter()
        assertEquals("deleted", buildRosterSnapshot(state, filter).groups.single().header.title)
        val cleared = buildRosterSnapshot(state.copy(workspaces = WorkspaceList()), filter)
        assertEquals(RosterEmpty.NoSessions, cleared.empty)
        assertTrue(cleared.groups.isEmpty())
    }

    @Test
    fun rosterRunningWaitingAndFlagFilters() {
        val parent = session("p", running = false)
        val child = session("child", running = true, parentId = "p", origin = RemoteSession.SUBAGENT_ORIGIN, blank = true)
        val waiting = session("w", updatedAt = 3000.0)
        val plain = session("plain", cwd = "/work/beta", updatedAt = 2000.0)
        val q = question(sessionId = "w", callId = "qw", items = listOf(RemoteQuestion("1", "Proceed?")))
        val state = SessionState(
            link = LinkState.Live(paired = true),
            paired = true,
            sessions = listOf(parent, child, waiting, plain),
            titles = mapOf("w" to "Deploy gate"),
            questions = listOf(q),
        )

        val runningSnap = buildRosterSnapshot(state, SessionRosterFilter(runningOnly = true, hideSubagent = false))
        assertTrue("p" in runningSnap.displayedIds)
        assertTrue("child" in runningSnap.displayedIds)
        assertFalse("w" in runningSnap.displayedIds)
        assertEquals(2, runningSnap.inbox.runningCount)

        val waitingSnap = buildRosterSnapshot(state, SessionRosterFilter(waitingOnly = true))
        assertEquals(listOf("w"), waitingSnap.displayedIds)
        assertEquals(1, waitingSnap.inbox.waitingCount)

        val hideSubAndBlank = buildRosterSnapshot(
            state,
            SessionRosterFilter(hideSubagent = true, hideBlank = true, grouping = RosterGrouping.SINGLE),
        )
        assertFalse("child" in hideSubAndBlank.displayedIds)

        val search = buildRosterSnapshot(state, SessionRosterFilter(needle = "deploy GATE", grouping = RosterGrouping.SINGLE))
        assertEquals(listOf("w"), search.displayedIds)
    }

    @Test
    fun treeParentFoldAndSectionFoldPreserveHeaders() {
        val state = SessionState(
            link = LinkState.Live(paired = true),
            paired = true,
            sessions = listOf(
                session("root", running = true),
                session("kid", parentId = "root", origin = RemoteSession.SUBAGENT_ORIGIN),
                session("other", cwd = "/work/beta"),
            ),
        )
        val foldedParents = buildRosterSnapshot(
            state,
            SessionRosterFilter(grouping = RosterGrouping.WORKSPACE_TREE, hideSubagent = false, collapsedParents = setOf("root")),
        )
        assertTrue("root" in foldedParents.displayedIds)
        assertFalse("kid" in foldedParents.displayedIds)
        assertTrue("other" in foldedParents.displayedIds)

        val foldedSections = buildRosterSnapshot(
            state,
            SessionRosterFilter(
                grouping = RosterGrouping.WORKSPACE,
                hideSubagent = false,
                collapsedSections = setOf("cwd:/work/alpha"),
            ),
        )
        assertEquals(2, foldedSections.groups.size)
        val closed = foldedSections.groups.first { it.id == "cwd:/work/alpha" }
        assertFalse(closed.isOpen)
        assertTrue(closed.rows.isEmpty())
        assertEquals(2, closed.totalRows)
        assertNull(foldedSections.empty)
    }

    @Test
    fun rosterEmptyReasonsUseDomainRules() {
        assertEquals(
            RosterEmpty.NotConnected,
            buildRosterSnapshot(SessionState(link = LinkState.Idle), SessionRosterFilter()).empty,
        )
        assertEquals(
            RosterEmpty.Listing,
            buildRosterSnapshot(
                SessionState(link = LinkState.Live(paired = true), rosterAsked = false),
                SessionRosterFilter(),
            ).empty,
        )
        assertEquals(
            RosterEmpty.NoSessions,
            buildRosterSnapshot(
                SessionState(link = LinkState.Live(paired = true), rosterAsked = true),
                SessionRosterFilter(),
            ).empty,
        )
        val nonEmpty = SessionState(
            link = LinkState.Live(paired = true),
            sessions = listOf(session("a")),
        )
        assertEquals(RosterEmpty.NoMatches, buildRosterSnapshot(nonEmpty, SessionRosterFilter(needle = "zzz")).empty)
        val archivedOnly = nonEmpty.copy(sessions = listOf(session("a", archived = true)))
        assertEquals(RosterEmpty.NoMatches, buildRosterSnapshot(archivedOnly, SessionRosterFilter()).empty)
        assertEquals(1, archivedSessions(archivedOnly).size)
    }

    @Test
    fun manualReorderSplicesAndKeepsHiddenIds() {
        val manual = listOf("a", "hidden", "b", "c")
        val visible = listOf("a", "b", "c")
        val moved = moveRosterRow(manual, visible, fromIndex = 2, toIndex = 0)
        assertEquals(setOf("a", "hidden", "b", "c"), moved.toSet())
        assertEquals(4, moved.size)
        assertEquals(listOf("c", "a", "b"), moved.filter { it in visible })
        assertEquals(manual, moveRosterRow(manual, visible, 1, 1))
        assertTrue(canReorderRoster(SessionRosterFilter(grouping = RosterGrouping.SINGLE, ordering = RosterOrdering.MANUAL)))
        assertFalse(canReorderRoster(SessionRosterFilter(grouping = RosterGrouping.WORKSPACE, ordering = RosterOrdering.MANUAL)))
        assertFalse(canReorderRoster(SessionRosterFilter(grouping = RosterGrouping.SINGLE, ordering = RosterOrdering.MANUAL, needle = "x")))
    }

    @Test
    fun slashQueryGroupsAndCompletion() {
        assertEquals("", slashQuery("/", true))
        assertEquals("re", slashQuery("/re", true))
        assertNull(slashQuery("/re foo", true))
        assertNull(slashQuery("/re\n", true))
        assertNull(slashQuery("hello", true))
        assertNull(slashQuery("/re", false))

        val cmd = SlashCommandItem("review", "Review code", SlashCommandItem.Kind.Command, "/review")
        val skill = SlashCommandItem("pdf", "PDF tools", SlashCommandItem.Kind.Skill, "/skill pdf")
        val other = SlashCommandItem("compact", "Compact context", SlashCommandItem.Kind.Other("Automation"), "/compact")
        val catalog = SlashCommandCatalog("s1", listOf(cmd, skill, other))
        val all = allSlashGroups(catalog)
        assertEquals(listOf("Commands", "Skills", "Automation"), all.map { it.heading })
        val filtered = slashGroups(catalog, "PDF")
        assertEquals(1, filtered.size)
        assertEquals("pdf", filtered.single().items.single().name)

        assertEquals("/review ", completeSlashText("/rev", cmd, "rev"))
        assertEquals("say hi /review", completeSlashText("say hi", cmd, null))
        assertEquals("say /review", completeSlashText("say ", cmd, null))
        assertEquals("/review ", applyPendingDraftLine("/rev", "/review", true))
        assertEquals("note /review", applyPendingDraftLine("note", "/review", true))
        assertEquals("note /review", applyPendingDraftLine("note ", "/review", true))
    }

    @Test
    fun singleSelectCustomAndSkipSemantics() {
        val q = RemoteQuestion("q1", "Pick one", options = listOf(QuestionOption("A", "first"), QuestionOption("B")), multiSelect = false)
        var form = QuestionFormState()
        assertNull(form.answer(q))
        form = form.toggleOption(q, "A")
        assertEquals(listOf("A"), form.answer(q)!!.selected)
        form = form.toggleOption(q, "B")
        assertEquals(listOf("B"), form.answer(q)!!.selected)

        form = form.setTyped(q, "  my custom  ")
        val customAnswer = form.answer(q)!!
        assertEquals(emptyList<String>(), customAnswer.selected)
        assertEquals("my custom", customAnswer.custom)

        form = form.toggleOption(q, "A")
        assertNull(form.typed["q1"])
        assertEquals(listOf("A"), form.answer(q)!!.selected)

        form = form.skip(q)
        assertTrue(q.id in form.skipped)
        assertEquals(QuestionAnswer(q.id, emptyList(), null), form.answer(q))
        form = form.setTyped(q, "reopened")
        assertFalse(q.id in form.skipped)
        form = form.skip(q)
        form = form.toggleOption(q, "B")
        assertFalse(q.id in form.skipped)
        assertEquals(listOf("B"), form.answer(q)!!.selected)
    }

    @Test
    fun multiSelectPreservesOptionOrderAndCustom() {
        val q = RemoteQuestion(
            id = "m1",
            question = "Pick many",
            options = listOf(QuestionOption("A"), QuestionOption("B"), QuestionOption("C")),
            multiSelect = true,
        )
        var form = QuestionFormState()
        form = form.toggleOption(q, "C")
        form = form.toggleOption(q, "A")
        form = form.setTyped(q, "extra")
        val ans = form.answer(q)!!
        assertEquals(listOf("A", "C"), ans.selected)
        assertEquals("extra", ans.custom)

        form = form.toggleOption(q, "A")
        assertEquals(listOf("C"), form.answer(q)!!.selected)

        val customOnly = QuestionFormState().setTyped(q, "only custom")
        assertEquals(emptyList<String>(), customOnly.answer(q)!!.selected)
        assertEquals("only custom", customOnly.answer(q)!!.custom)
        assertNull(QuestionFormState().answer(q))
    }

    @Test
    fun multiQuestionCompletenessSkipAndWirePayload() {
        val q1 = RemoteQuestion("q1", "One?", options = listOf(QuestionOption("yes")))
        val q2 = RemoteQuestion("q2", "Many?", options = listOf(QuestionOption("x"), QuestionOption("y")), multiSelect = true)
        val q3 = RemoteQuestion("q3", "Free text?")
        val req = question(callId = "multi", items = listOf(q1, q2, q3))

        var form = QuestionFormState()
        assertFalse(form.isComplete(req))
        assertNull(form.buildAnswers(req))

        form = form.toggleOption(q1, "yes").moveTo(1, req)
        assertFalse(form.isComplete(req))
        val afterSkip2 = form.skip(q2).moveTo(form.step + 1, req)
        assertEquals(2, afterSkip2.step)
        assertFalse(afterSkip2.isComplete(req))
        val finalForm = afterSkip2.skip(q3)
        assertTrue(finalForm.isComplete(req))
        val answers = finalForm.buildAnswers(req)!!
        assertEquals(3, answers.size)
        assertEquals("q1", answers[0].id)
        assertEquals(listOf("yes"), answers[0].selected)
        assertEquals(emptyList<String>(), answers[1].selected)
        assertEquals(emptyList<String>(), answers[2].selected)

        val wire = Questions.answerRequest(req.sessionID, req.callID, answers)
        val arr = wire["answers"]!!.jsonArray
        assertEquals(3, arr.size)
        assertFalse(arr[2].toString().contains("custom"))
        assertFalse(arr[1].toString().contains("custom"))
        assertTrue(arr[0].toString().contains("yes"))

        assertEquals(2, finalForm.moveTo(99, req).step)
        assertEquals(0, finalForm.moveTo(-10, req).step)
    }

    @Test
    fun questionIndexLookupMatchesKeyOrCallId() {
        val qs = listOf(
            question(sessionId = "s1", callId = "a", items = listOf(RemoteQuestion("1", "A"))),
            question(sessionId = "s1", callId = "b", items = listOf(RemoteQuestion("1", "B"))),
        )
        assertEquals(1, findQuestionRequestIndex(qs, "s1/b"))
        assertEquals(1, findQuestionRequestIndex(qs, "b"))
        assertEquals(-1, findQuestionRequestIndex(qs, "missing"))
    }

    @Test
    fun deepLinkPlansCoverEveryRoute() {
        assertEquals(DeepLinkLanding.ShowRoster, planDeepLink(DeepLink.Root))
        assertEquals(DeepLinkLanding.OpenSession("abc"), planDeepLink(DeepLink.Session("abc")))
        assertEquals(
            DeepLinkLanding.OpenCreate("/tmp/ws", "code"),
            planDeepLink(DeepLink.New(workspace = "/tmp/ws", preset = "code")),
        )
        assertEquals(
            DeepLinkLanding.OpenSession("s1", "s1/c1"),
            planDeepLink(DeepLink.Answer("s1", "s1/c1")),
        )
        assertEquals(DeepLinkLanding.OpenShareDraft("d-1"), planDeepLink(DeepLink.Send("d-1")))
        assertEquals(DeepLinkLanding.ShowRunning("focus-1"), planDeepLink(DeepLink.Running("focus-1")))
    }

    @Test
    fun shareAttachmentPlanIsAtomicAndEnforcesLimits() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        val ok = planShareAttachments(listOf(ShareFileInput("a.png", "image/png", png)), "hello")
        assertTrue(ok.isUsable)
        assertEquals(1, ok.attachments.size)
        assertEquals("a.png", ok.attachments[0].name)

        val partial = planShareAttachments(
            listOf(
                ShareFileInput("a.png", "image/png", png),
                ShareFileInput("missing.png", "image/png", null),
            ),
        )
        assertFalse(partial.isUsable)
        assertTrue(partial.attachments.isEmpty())
        assertEquals(1, partial.failures.size)

        val badType = planShareAttachments(listOf(ShareFileInput("doc.pdf", "application/pdf", byteArrayOf(1))))
        assertFalse(badType.isUsable)

        val empty = planShareAttachments(listOf(ShareFileInput("empty.png", "image/png", ByteArray(0))))
        assertFalse(empty.isUsable)

        val tooBigSingle = ByteArray((AttachmentLimits.MAX_BASE64_BYTES * 3 / 4) + 8)
        val bigPlan = planShareAttachments(listOf(ShareFileInput("big.jpg", "image/jpeg", tooBigSingle)))
        assertFalse(bigPlan.isUsable)

        val chunk = ByteArray(3_980_000) // ~5.31 MB base64 each; two ~10.61 MB exceed the 10 MiB frame limit
        val combo = planShareAttachments(
            listOf(
                ShareFileInput("one.png", "image/png", chunk),
                ShareFileInput("two.png", "image/png", chunk),
            ),
        )
        assertFalse(combo.isUsable)
        assertTrue(combo.attachments.isEmpty())
        assertTrue(combo.failures.isNotEmpty())
    }

    @Test
    fun sniffImageMediaTypeUsesMagicBytesOverHint() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertEquals("image/png", sniffImageMediaType(png, "image/jpeg"))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)
        assertEquals("image/jpeg", sniffImageMediaType(jpeg, null))
        val gif = "GIF89a".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        assertEquals("image/gif", sniffImageMediaType(gif, null))
        val webp = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
        )
        assertEquals("image/webp", sniffImageMediaType(webp, null))
        assertNull(sniffImageMediaType(byteArrayOf(0, 1, 2, 3), "image/heic"))
        assertEquals("image/jpeg", sniffImageMediaType(byteArrayOf(1, 2, 3), "IMAGE/JPEG"))
    }

    @Test
    fun timelineAssemblyCoversAnchorsQueuesThreadsSurfacesAndGap() {
        val toolCall = TranscriptItem(
            kind = TranscriptItem.Kind.TOOL_CALL,
            text = "{}",
            id = "row-tool",
            callId = "call-1",
            toolName = "subagent",
            seq = 10L,
        )
        val uiRow = TranscriptItem(
            kind = TranscriptItem.Kind.TOOL_CALL,
            text = "",
            id = "row-ui",
            callId = "ui-1",
            toolName = "ui.present",
            card = dev.dsh.whale.session.model.ToolCard(name = "ui.present", summary = "card"),
        )
        val thread = SubagentThread(childId = "child-1", callId = "call-1", label = "helper")
        val unanchored = SubagentThread(childId = "child-orphan", label = "loose")
        val orphanSurface = UISurface("s1", "ui-orphan", UISurface.State.OPEN, "Extra", "<html></html>", null, null)
        val settledSurface = UISurface("s1", "ui-settled", UISurface.State.SETTLED, "Done", "<html></html>", null, null)
        val placementTopic = dev.dsh.whale.session.model.TopicThread(
            id = "topic-child",
            parentSessionId = "s1",
            atSeq = 10L,
            title = "Branch",
            createdAt = 1234.0,
        )
        val missingAnchorTopic = dev.dsh.whale.session.model.TopicThread(
            id = "topic-missing",
            parentSessionId = "s1",
            atSeq = 9999L,
            title = "Missing anchor",
            createdAt = 1235.0,
        )
        val state = SessionState(
            selectedSessionId = "s1",
            transcript = listOf(toolCall, uiRow),
            queuedBehindTurn = listOf(TranscriptItem(kind = TranscriptItem.Kind.USER, text = "later", id = "q-row")),
            threads = dev.dsh.whale.session.model.SubagentThreads(
                threads = listOf(thread, unanchored),
                expanded = listOf("child-1"),
            ),
            uiSurfaces = mapOf(orphanSurface.key to orphanSurface, settledSurface.key to settledSurface),
            topicThreads = dev.dsh.whale.session.model.TopicThreadLedger(listOf(placementTopic, missingAnchorTopic)),
            transcriptGap = TranscriptGap.ANSWER_DID_NOT_ARRIVE,
        )

        val items = buildTimelineItems(state, "s1")
        val keys = items.map { it.key }
        val toolIdx = keys.indexOf("row/row-tool")
        assertTrue(toolIdx >= 0)
        assertEquals("topic/topic-child", keys[toolIdx + 1])
        val toolRow = items[toolIdx] as TimelineItem.Row
        assertEquals("child-1", toolRow.thread?.childId)
        assertTrue(toolRow.threadExpanded)

        assertTrue(keys.contains("queued/q-row"))
        val queuedRow = items.first { it.key == "queued/q-row" } as TimelineItem.Row
        assertTrue(queuedRow.waitsForTurn)
        assertTrue(keys.contains("topic/topic-missing"))
        assertTrue(keys.contains("subagent/child-orphan"))
        assertTrue(keys.contains("ui/s1/ui-orphan"))
        assertFalse(keys.contains("ui/s1/ui-settled"))
        assertEquals("transcript-gap", keys.last())

        val orphans = orphanUiSurfaces(
            "s1",
            listOf(
                orphanSurface,
                UISurface("s1", "ui-1", UISurface.State.OPEN, null, "h", null, null),
                UISurface("s2", "ui-other", UISurface.State.OPEN, null, "h", null, null),
            ),
            listOf(uiRow),
        )
        assertEquals(listOf("ui-orphan"), orphans.map { it.callId })
    }

    @Test
    fun turnAnchorsAndExcerptsResolveTurnKeys() {
        val rows = listOf(
            TranscriptItem(kind = TranscriptItem.Kind.USER, text = "first prompt", id = "r1", turn = null, fromPerson = true),
            TranscriptItem(kind = TranscriptItem.Kind.ASSISTANT, text = "answer 1", id = "r2", turn = 1),
            TranscriptItem(kind = TranscriptItem.Kind.TOOL_CALL, text = "{}", id = "r3", turn = null),
            TranscriptItem(kind = TranscriptItem.Kind.ASSISTANT, text = "more answer 1", id = "r4", turn = null),
            TranscriptItem(kind = TranscriptItem.Kind.ASSISTANT, text = "turn 2 answer", id = "r5", turn = 2),
        )
        val keys = resolvedTurnKeys(rows)
        assertEquals(listOf(1, 1, 2, 2, 2), keys)
        val anchors = buildTurnAnchors(rows)
        assertEquals(2, anchors.size)
        assertEquals("r1", anchors[0].rowId)
        assertEquals(2, anchors[1].rowIndex)
        assertEquals("r3", anchors[1].rowId)
        val excerpts = turnExcerpts(rows, anchors)
        assertEquals("first prompt", excerpts["r1"])

        val noTurns = listOf(
            TranscriptItem(kind = TranscriptItem.Kind.ASSISTANT, text = "hello", id = "n1"),
        )
        assertEquals(listOf(0), resolvedTurnKeys(noTurns))
        assertEquals(1, buildTurnAnchors(noTurns).size)
        assertTrue(buildTurnAnchors(emptyList()).isEmpty())
    }

    @Test
    fun formattingHelpersProduceReadableOutput() {
        assertEquals("0s", formatElapsed(0))
        assertEquals("59s", formatElapsed(59_000))
        assertEquals("1m 5s", formatElapsed(65_000))
        assertEquals("2m", formatElapsed(120_000))
        assertEquals("1h 2m", formatElapsed(3_720_000))
        assertNull(formatElapsed(null))

        val now = System.currentTimeMillis()
        assertEquals("just now", formatRelativeTime(now.toDouble(), now))
        assertEquals("5m ago", formatRelativeTime((now - 300_000L).toDouble(), now))
        assertNull(formatRelativeTime(0.0))

        val totals = UsageTotals(
            cumulativeTokens = 12_500,
            contextTokens = 4_000,
            promptTokens = 10_000,
            cacheReadTokens = 4_000,
            turnCount = 3,
            stepCount = 5,
        )
        val line = usageLineText(totals)
        assertTrue(line.contains("3 turns"))
        assertTrue(line.contains("40% cached"))
        assertTrue(line.contains("ctx 4.0k"))
        assertEquals("—", usageLineText(UsageTotals()))

        val usageText = rowUsageText(
            usage = TokenUsage(inputTokens = 1000, outputTokens = 200),
            totalTokens = 1200,
            timing = StepTiming(startedAt = 1000.0, firstTokenAt = 1500.0, completedAt = 3500.0),
            step = 4,
        )
        assertNotNull(usageText)
        assertTrue(usageText!!.contains("1.2k tok"))
        assertTrue(usageText.contains("100 tok/s"))
        assertTrue(usageText.contains("step 4"))
    }

    @Test
    fun composerControlRulesMatchConnectionAndTurnState() {
        val base = SessionState(
            link = LinkState.Live(paired = true),
            paired = true,
            selectedSessionId = "s1",
            permissions = dev.dsh.whale.session.model.SessionPermissions(
                current = PermissionCurrent("default", "Default"),
                options = listOf(PermissionPreset("default", "Default")),
                custom = false,
            ),
            permissionSupport = ComposerSupport.Supported,
            models = ModelCatalog(
                current = ModelSelection("deepseek", "deepseek-chat", "high"),
                groups = listOf(
                    ModelProviderGroup(
                        "deepseek", "DeepSeek",
                        listOf(
                            ModelChoice(
                                "deepseek-chat", "DeepSeek Chat",
                                reasoning = ModelReasoning(
                                    efforts = listOf(
                                        dev.dsh.whale.session.model.ReasoningEffort("low", "Low"),
                                        dev.dsh.whale.session.model.ReasoningEffort("high", "High"),
                                    ),
                                    defaultEffort = "low",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            modelSupport = ComposerSupport.Supported,
        )
        assertTrue(ComposerControlRules.permissionWritable(base, saving = false))
        assertTrue(ComposerControlRules.modelWritable(base, saving = false))
        assertEquals("Default", ComposerControlRules.permissionChipLabel(base))
        assertEquals("deepseek-chat · High", ComposerControlRules.modelChipLabel(base))
        assertEquals("high", selectedEffortId(base.models!!))

        val running = base.copy(turnRunning = true)
        assertFalse(ComposerControlRules.permissionWritable(running, saving = false))
        assertTrue(ComposerControlRules.modelWritable(running, saving = false))
        assertFalse(ComposerControlRules.attachmentsEnabled(running, sending = false))

        val offline = base.copy(link = LinkState.Closed, paired = false)
        assertFalse(ComposerControlRules.permissionWritable(offline, saving = false))
        assertFalse(ComposerControlRules.modelWritable(offline, saving = false))

        assertTrue(ComposerControlRules.canSend(base, "s1", "hi", hasAttachments = false, sending = false))
        assertFalse(ComposerControlRules.canSend(base, "s1", "   ", hasAttachments = false, sending = false))
        assertTrue(ComposerControlRules.canSend(base, "s1", "", hasAttachments = true, sending = false))
        assertFalse(ComposerControlRules.canSend(base, "s1", "hi", hasAttachments = false, sending = true))
    }

    @Test
    fun createSeedWorkspaceAndPresetResolution() {
        val ws1 = Workspace("w1", "/work/one", "One")
        val ws2 = Workspace("w2", "/work/two", "Two")
        val opts = createChoices(listOf(ws1, ws2), listOf(session("s", cwd = "/work/fallback")))
        assertEquals(listOf("w1", "w2"), opts.map { it.workspaceId })

        // A workspace whose sessions are all archived stays in the registry and in persisted known paths.
        val archivedOnly = Workspace("w-arch", "/work/archived-only", "Archived")
        val known = listOf(
            dev.dsh.whale.session.model.KnownWorkspace("/work/known-cwd", "w-known"),
            dev.dsh.whale.session.model.KnownWorkspace(archivedOnly.path, archivedOnly.id, archivedOnly.title),
        )
        val merged = createChoices(listOf(archivedOnly), emptyList(), known, registryLoaded = true)
        assertEquals("w-arch", merged.single().workspaceId)
        assertTrue(createChoices(emptyList(), listOf(session("old")), known, registryLoaded = true).isEmpty())
        val offlineMerge = createChoices(emptyList(), emptyList(), known, registryLoaded = false)
        assertEquals("w-known", offlineMerge.first { it.path == "/work/known-cwd" }.workspaceId)

        val presetsForEffective = AgentPresetRoster(listOf(
            AgentPreset("default-p", isDefault = true, name = "Default"),
            AgentPreset("broken", broken = "missing"),
            AgentPreset("code", name = "Code"),
        ))
        assertEquals("default-p", effectivePresetForCreate(presetsForEffective, "broken")?.id)
        assertEquals("code", effectivePresetForCreate(presetsForEffective, "code")?.id)
        assertEquals("default-p", effectivePresetForCreate(presetsForEffective, null)?.id)

        val pathOpts = createChoices(emptyList(), listOf(session("s", cwd = "/work/fallback")))
        assertEquals(1, pathOpts.size)
        assertNull(pathOpts[0].workspaceId)
        assertEquals("/work/fallback", pathOpts[0].path)

        assertEquals("w2", resolveSeedWorkspace(opts, "/work/two", "/work/one")?.workspaceId)
        assertEquals("/custom/dir", resolveSeedWorkspace(opts, "/custom/dir", null)?.path)
        assertEquals("w2", resolveSeedWorkspace(opts, null, "/work/two")?.workspaceId)

        val presets = AgentPresetRoster(
            listOf(
                AgentPreset("default-p", isDefault = true, name = "Default"),
                AgentPreset("broken", broken = "missing file"),
                AgentPreset("code", name = "Code"),
            ),
        )
        assertEquals("code", resolveSeedPreset(presets, "code"))
        assertEquals("default-p", resolveSeedPreset(presets, "broken"))
        assertEquals("default-p", resolveSeedPreset(presets, null))
    }

    @Test
    fun forkAndApprovalHelpers() {
        val noCap = SessionState(link = LinkState.Live(paired = true), paired = true, hostCapabilities = emptySet())
        assertNotNull(forkUnavailableReason(noCap))
        val offlineWithCap = SessionState(
            link = LinkState.Closed,
            hostCapabilities = setOf(dev.dsh.whale.core.ProtocolV1.Capability.FORK),
        )
        assertNotNull(forkUnavailableReason(offlineWithCap))
        val liveWithCap = offlineWithCap.copy(link = LinkState.Live(paired = true), paired = true)
        assertNull(forkUnavailableReason(liveWithCap))

        assertTrue(approvalDecisionAllowed(ApprovalPrompt.ALLOWED_ONCE))
        assertTrue(approvalDecisionAllowed(ApprovalPrompt.REJECTED))
        assertFalse(approvalDecisionAllowed("always"))

        assertEquals("An approval is waiting", approvalHeadline(listOf(ApprovalPrompt("1", "s", "sum", "bash"))))
        val twoApprovals = listOf(ApprovalPrompt("1", "s", "a", "bash"), ApprovalPrompt("2", "s", "b", "read"))
        assertEquals("2 approvals are waiting", approvalHeadline(twoApprovals))
    }

    @Test fun activityExpansionFollowsRunningUntilOverriddenEvenAsAThoughtGainsACall() {
        val thought = TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.REASONING, "thinking", id = "thought", streaming = true))
        val call = TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.TOOL_CALL, "{}", id = "t", callId = "c"))
        val choices = mutableMapOf<String, Boolean>()
        val live = ToolRunGroup(thought.key, listOf(thought), running = true)
        assertTrue(live.isExpanded(choices))
        assertFalse(live.copy(running = false).isExpanded(choices))
        live.setExpanded(choices, false)
        val extended = live.copy(members = listOf(thought, call))
        assertFalse(extended.isExpanded(choices))
        extended.setExpanded(choices, true)
        assertTrue(extended.copy(key = "snapshot", running = false).isExpanded(choices))
        assertFalse(ToolRunGroup("other", listOf(thought), running = false).isExpanded(choices))
    }

    @Test
    fun activityFoldsOnlyProcessRowsButOnlyTheCurrentUnfinishedPhaseAnimates() {
        fun tool(id: String, running: Boolean = false) = TimelineItem.Row(
            TranscriptItem(
                TranscriptItem.Kind.TOOL_CALL, "", id = id,
                card = dev.dsh.whale.session.model.ToolCard(
                    "bash", "ls", status = if (running) dev.dsh.whale.session.model.ToolCard.Status.RUNNING else dev.dsh.whale.session.model.ToolCard.Status.OK,
                ),
            ),
        )
        val assistant = { id: String -> TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.ASSISTANT, "reply", id = id)) }
        val thought = { id: String -> TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.REASONING, "thinking", id = id)) }
        val entries = listOf(assistant("a1"), tool("t1", running = true), thought("r1"), tool("t2"), assistant("final"))
        val layout = activityLayout(entries, turnActive = true)
        val group = layout.groups.single()
        assertEquals("row/t1", group.key)
        assertEquals(listOf("row/t1", "row/r1", "row/t2"), group.members.map { it.key })
        assertTrue(layout.groups.none { group -> group.members.any { it.item.kind == TranscriptItem.Kind.ASSISTANT } })
        assertEquals(2, group.toolCount)
        assertFalse(group.running)
        assertEquals(1, activityLayout(listOf(thought("r2"), tool("solo")), false).groups.single().toolCount)
        for (single in listOf(tool("solo"), thought("thinking"))) {
            assertEquals(listOf(single), activityLayout(listOf(single), false).groups.single().members)
        }
        val first = TimelineItem.Row(tool("prior", true).item.copy(turn = 1))
        val next = TimelineItem.Row(tool("next", true).item.copy(turn = 2))
        val split = activityLayout(listOf(first, thought("unknown"), next), true)
        assertEquals(listOf(false, true), split.groups.map { it.running })
        assertEquals(setOf(next.key), split.liveKeys)
        assertEquals(1, activityLayout(listOf(tool("a"), tool("b")), false).groups.size)

        val thinking = TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.REASONING, "next", streaming = true))
        val pending = TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.USER, "later", fromPerson = true, delivery = TranscriptItem.Delivery.QUEUED))
        val stage = listOf(tool("x"), tool("y"), thinking, pending)
        assertTrue(activityLayout(stage, true).groups.single().running)
        assertFalse(activityLayout(stage + assistant("next"), true).groups.single().running)
        assertFalse(activityLayout(listOf(tool("done")), true).groups.single().running)
        val ended = activityLayout(listOf(tool("orphan", true), thinking), false)
        assertFalse(ended.groups.single().running)
        assertFalse(ended.displayItem(thinking).streaming)
        assertTrue(thinking.item.streaming)
        val ask = TimelineItem.Row(tool("ask").item.copy(callId = "q", card = dev.dsh.whale.session.model.ToolCard("ask_user_question", "?")))
        assertTrue(activityLayout(listOf(ask), true, setOf("q")).groups.isEmpty())
        assertEquals(listOf(ask), activityLayout(listOf(ask), false).groups.single().members)
        val prompt = TimelineItem.Row(TranscriptItem(TranscriptItem.Kind.USER, "next", fromPerson = true))
        val boundary = activityLayout(listOf(assistant("final"), prompt, tool("next")), true)
        assertEquals(listOf("row/next"), boundary.groups.single().members.map { it.key })
    }

    @Test
    fun imDeliveredUserPromptIsPersonSpeechNotMachineNote() {
        val imText = """
            <im-chat key="lark:cli_x|oc_y" source="im-connector:bot-1" type="direct" />
            <im-message seq="1" from="ou_user" time="16:43">整理一下Agent决策记录 &amp; 协作记录</im-message>
        """.trimIndent()
        val imRow = TranscriptItem(TranscriptItem.Kind.USER, imText, id = "im1", fromPerson = false, sourceKind = "im")
        assertEquals(TranscriptItem.Author.PERSON, imRow.author)
        assertFalse(isMachineNote(imRow))
        assertEquals("整理一下Agent决策记录 & 协作记录", imRow.displayText)

        fun tool(id: String) = TimelineItem.Row(
            TranscriptItem(
                TranscriptItem.Kind.TOOL_CALL, "{}", id = id,
                card = dev.dsh.whale.session.model.ToolCard(
                    "read", id, status = dev.dsh.whale.session.model.ToolCard.Status.OK,
                ),
            ),
        )
        val entries: List<TimelineItem> = listOf(tool("t1"), tool("t2"), TimelineItem.Row(imRow), tool("t3"))
        val layout = activityLayout(entries, true)
        assertEquals(2, layout.groups.size)
        assertEquals(listOf("row/t1", "row/t2"), layout.groups[0].members.map { it.key })
        assertEquals(listOf("row/t3"), layout.groups[1].members.map { it.key })

        val selfRow = TranscriptItem(TranscriptItem.Kind.USER, "<im-message self=\"true\">bot</im-message>", sourceKind = "im")
        assertEquals(TranscriptItem.Author.HOST, selfRow.author)
        val meterRow = TranscriptItem(TranscriptItem.Kind.USER, "[METER | ctx=1k]", sourceKind = "runtime-meter")
        assertTrue(isMachineNote(meterRow))
        val multi = "<im-message seq=\"1\" from=\"A\">&lt;a&gt;</im-message>\n<im-message seq=\"2\" from=\"B\">&amp;lt;</im-message>"
        assertEquals("<a>\n&lt;", ImMessageEnvelope.displayBody(multi))
    }

    @Test
    fun nonDeepSeekBalanceRefusalIsNotAnError() {
        fun refusal(code: String) = UsageBalance.Unsupported(UsageBalanceRefusal("p1", code))
        assertFalse(showsUsageBalanceError(refusal(UsageBalanceRefusalCode.NOT_DEEPSEEK_ROUTE)))
        assertTrue(showsUsageBalanceError(refusal(UsageBalanceRefusalCode.NO_CREDENTIAL)))
        assertTrue(showsUsageBalanceError(refusal(UsageBalanceRefusalCode.PROBE_FAILED)))
        assertFalse(showsUsageBalanceError(null))
    }
}
