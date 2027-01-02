package dev.dsh.whale.ui.session

import android.app.Application
import android.widget.Magnifier
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.session.FakeSessionBridge
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.TaskMessage
import dev.dsh.whale.session.model.ToolCallInput
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolPresenters
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.ops.jobSummary
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation

@Implements(Magnifier::class)
class ShadowMagnifier {
    @Implementation fun show(x: Float, y: Float) = Unit
    @Implementation fun show(x: Float, y: Float, zoom: Float, elevation: Float) = Unit
    @Implementation fun dismiss() = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
class TranscriptTimelineTest {
    @get:Rule val rule = createComposeRule()
    private val store = SessionStore(bridge = FakeSessionBridge(), scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

    private fun reply(lines: Int, end: String) = SessionState(
        link = LinkState.Live(true),
        paired = true,
        historyStatus = HistoryStatus.entries.first { it != HistoryStatus.LOADING },
        transcript = listOf(
            TranscriptItem(id = "a", kind = TranscriptItem.Kind.ASSISTANT, text = (1..lines).joinToString("\n\n") { "line $it" } + "\n\n" + end, streaming = true),
        ),
    )

    private fun awaitText(text: String) {
        rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
    }

    private class RecordingToolbar : TextToolbar {
        override var status: TextToolbarStatus = TextToolbarStatus.Hidden
            private set

        override fun showMenu(
            rect: Rect,
            onCopy: (() -> Unit)?,
            onCut: (() -> Unit)?,
            onPaste: (() -> Unit)?,
            onSelectAll: (() -> Unit)?,
        ) {
            status = TextToolbarStatus.Shown
        }

        override fun hide() {
            status = TextToolbarStatus.Hidden
        }
    }

    @Config(shadows = [ShadowMagnifier::class])
    @Test fun tappingBlankTranscriptSpaceDismissesTextSelectionAndItsToolbar() {
        val toolbar = RecordingToolbar()
        rule.setContent {
            CompositionLocalProvider(LocalTextToolbar provides toolbar) {
                Box(Modifier.size(360.dp, 400.dp).testTag("reader")) {
                    TranscriptTimeline(store, reply(1, "end"), "s", ContextBlockMode.FOLDED, {}, {}, {})
                }
            }
        }
        rule.onNodeWithText("line 1").performTouchInput { longClick() }
        rule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Shown }
        rule.onNodeWithTag("reader").performTouchInput { click(Offset(width / 2f, height - 24f)) }
        rule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Hidden }
    }

    @Test fun suspendedPageSurvivesRecompositionAndAFailureWaitsForExplicitRetry() {
        val bridge = FakeSessionBridge()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val localStore = SessionStore(bridge = bridge, scope = scope)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        val release = CompletableDeferred<Unit>()
        try {
            bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, historyPage(100, "latest", hasMore = true))
            bridge.enqueueError(deep, IllegalStateException("temporarily unavailable"))
            bridge.enqueue(deep, historyPage(90, "retried page", hasMore = false))
            bridge.beforeRespond = { method, _ -> if (method == deep) release.await() }
            bridge.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            runBlocking { localStore.open("s") }
            rule.setContent {
                val state by localStore.state.collectAsState()
                TranscriptTimeline(localStore, state, "s", ContextBlockMode.FOLDED, {}, {}, {})
            }
            rule.waitUntil(5_000) { bridge.callsTo(deep).isNotEmpty() }
            rule.waitForIdle()
            assertEquals(1, bridge.callsTo(deep).size)
            assertTrue(localStore.state.value.loadingOlderHistory)
            rule.runOnIdle { release.complete(Unit) }
            rule.waitUntil(5_000) { localStore.state.value.olderHistoryFailed }
            rule.waitForIdle()
            assertEquals(1, bridge.callsTo(deep).size)
            rule.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.session_try_again)).performClick()
            awaitText("retried page")
            assertEquals(2, bridge.callsTo(deep).size)
            assertFalse(localStore.state.value.canLoadOlderHistory)
        } finally {
            release.cancel()
            localStore.stop()
            scope.cancel()
        }
    }

    @Test fun emptyHistoryPagesContinuePastTheOldFivePageLimit() {
        val bridge = FakeSessionBridge()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val localStore = SessionStore(bridge = bridge, scope = scope)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        try {
            bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, historyPage(100, "latest", hasMore = true))
            repeat(6) { index ->
                bridge.enqueue(deep, historyPage(90L - index * 10, null, hasMore = true, nextBefore = 80L - index * 10))
            }
            bridge.enqueue(deep, historyPage(20, null, hasMore = false))
            bridge.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            runBlocking { localStore.open("s") }
            rule.setContent {
                val state by localStore.state.collectAsState()
                Box(Modifier.size(360.dp, 400.dp)) {
                    TranscriptTimeline(localStore, state, "s", ContextBlockMode.FOLDED, {}, {}, {})
                }
            }
            try {
                rule.waitUntil(5_000) { bridge.callsTo(deep).size == 7 }
            } catch (error: Throwable) {
                throw AssertionError(
                    "deep history calls=" + bridge.callsTo(deep).size + ", transcript=" + localStore.state.value.transcript.size +
                        ", canLoad=" + localStore.state.value.canLoadOlderHistory + ", loading=" + localStore.state.value.loadingOlderHistory,
                    error,
                )
            }
            assertEquals(7, bridge.callsTo(deep).size)
            assertFalse(localStore.state.value.canLoadOlderHistory)
        } finally {
            localStore.stop()
            scope.cancel()
        }
    }

    private fun historyPage(seq: Long, text: String?, hasMore: Boolean, nextBefore: Long? = null): JsonObject = buildJsonObject {
        val entries = if (text == null) emptyList() else listOf(buildJsonObject {
            put("seq", seq)
            put("type", "user/message")
            put("actor", buildJsonObject { put("kind", "human"); put("sourceKind", "user") })
            put("data", buildJsonObject { put("text", text); put("id", "message-$seq") })
        })
        put("turns", if (entries.isEmpty()) JsonArray(emptyList()) else JsonArray(listOf(buildJsonObject {
            put("seq", seq)
            put("entries", JsonArray(entries))
        })))
        put("lastSeq", seq)
        put("hasMore", hasMore)
        nextBefore?.let { put("nextBefore", it) }
    }

    @Test fun aGrowingReplyStaysInViewUntilTheReaderScrollsUp() {
        var state by mutableStateOf(reply(3, "short end"))
        rule.setContent {
            Box(Modifier.size(360.dp, 400.dp).testTag("list")) {
                TranscriptTimeline(store, state, "s", ContextBlockMode.FOLDED, {}, {}, {})
            }
        }
        rule.runOnIdle { state = reply(60, "long end") }
        awaitText("long end")
        rule.onNodeWithText("long end").assertIsDisplayed()

        rule.onNodeWithTag("list").performTouchInput { swipeDown() }
        rule.runOnIdle { state = reply(90, "later end") }
        awaitText("later end")
        rule.onNodeWithText("later end").assertIsNotDisplayed()
    }

    private fun row(id: String, kind: TranscriptItem.Kind, source: String? = null, tool: String? = null) = TimelineItem.Row(
        TranscriptItem(
            id = id, kind = kind, text = "text of $id", sourceKind = source,
            card = tool?.let { ToolPresenters.card(ToolCallInput(it, "{}", "ok", false, true, null)) },
        ),
    )

    @Config(qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
    @Test fun oversizedImageBannerIsLocalized() {
        rule.setContent { WhaleTheme { SessionBanner(SessionStrings.ATTACHMENT_FRAME_TOO_LARGE, isError = true) } }
        rule.onNodeWithText("这些图片一起发送太大，请减少图片数量或选择更小的图片。").assertIsDisplayed()
    }

    @Test fun anchoredRunOwnsItsToolAndLoadedBodyTapClosesTheWholeCard() {
        val bridge = FakeSessionBridge()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val localStore = SessionStore(bridge = bridge, scope = scope)
        try {
            val call = buildJsonObject {
                put("seq", 1); put("type", "tool/call")
                put("data", buildJsonObject {
                    put("callId", "spawn"); put("name", "subagent")
                    put("arguments", buildJsonObject { put("description", "child work") }.toString())
                })
            }
            val catalog = buildJsonObject {
                put("seq", 2); put("type", "subagent/catalog")
                put("data", buildJsonObject { put("callId", "spawn"); put("childId", "child"); put("label", "Worker") })
            }
            bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, buildJsonObject {
                put("lastSeq", 2); put("hasMore", false)
                put("turns", JsonArray(listOf(buildJsonObject { put("seq", 1); put("entries", JsonArray(listOf(call, catalog))) })))
            })
            bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, historyPage(3, "child output", hasMore = false))
            bridge.goLive(true)
            runBlocking { localStore.open("parent") }
            rule.setContent {
                val state by localStore.state.collectAsState()
                TranscriptTimeline(localStore, state, "parent", ContextBlockMode.FOLDED, {}, {}, {})
            }
            rule.onNodeWithText("child work").assertDoesNotExist()
            rule.onNodeWithText("child output").assertDoesNotExist()
            rule.onNodeWithText("Worker").performClick()
            awaitText("child output")
            rule.onNodeWithText("child work").assertIsDisplayed()
            rule.onNodeWithText("child output").performTouchInput { click() }
            rule.onNodeWithText("child output").assertDoesNotExist()
            rule.onNodeWithText("child work").assertDoesNotExist()
            assertFalse(localStore.state.value.threads.isExpanded("child"))
        } finally {
            localStore.stop()
            scope.cancel()
        }
    }

    @Test fun planStartsClosedAndPreservesManualChoiceAcrossUpdates() {
        var steps by mutableStateOf(listOf(PlanStep("first", "completed"), PlanStep("working", "in_progress")))
        var session by mutableStateOf("one")
        rule.setContent { SessionChecklist(steps, session) }
        rule.onNodeWithText("1/2").assertIsDisplayed()
        rule.onNodeWithText("first").assertDoesNotExist()
        rule.runOnIdle { steps = steps + PlanStep("later", "pending") }
        rule.onNodeWithText("later").assertDoesNotExist()
        rule.onNodeWithText("1/3").performClick()
        rule.onNodeWithText("later").assertIsDisplayed()
        rule.runOnIdle { steps = steps + PlanStep("next", "pending") }
        rule.onNodeWithText("next").assertIsDisplayed()
        rule.onNodeWithText("1/4").performClick()
        rule.runOnIdle { steps = steps.dropLast(1) }
        rule.onNodeWithText("later").assertDoesNotExist()
        rule.onNodeWithText("1/3").performClick()
        rule.runOnIdle { session = "two" }
        rule.onNodeWithText("first").assertDoesNotExist()
    }

    @Test fun jobSummaryExpandsToTheVerbatimCommandAndCollapses() {
        val command = "bash -c    echo\n" + "a ".repeat(100) + "RAW_END"
        val job = JobView("job", "command", command, JobStatus.Running)
        val summary = jobSummary(command)
        assertTrue(summary.startsWith("bash -c echo a ") && summary.endsWith("…"))
        rule.setContent { WhaleTheme { JobSummaryRow(job, 1000) } }
        rule.onNodeWithText("RAW_END", substring = true).assertDoesNotExist()
        rule.onNodeWithText(summary).performClick()
        rule.onNodeWithText(command).assertIsDisplayed()
        rule.onNodeWithText(summary).performClick()
        rule.onNodeWithText(command).assertDoesNotExist()
    }

    @Test fun onlyStructuredAgentMessagesFoldAndBodyAndPaddingDismissThem() {
        val peer = "child-42"
        val body = "Agent host sent a message: relay payload"
        val relay = TranscriptItem(TranscriptItem.Kind.USER, body, task = TaskMessage(TaskMessage.Kind.RELAY, peer))
        val normal = TranscriptItem(TranscriptItem.Kind.USER, "Agent host sent a message: literal", fromPerson = true)
        val answer = TranscriptItem(TranscriptItem.Kind.ASSISTANT, "normal answer")
        val sent = TranscriptItem(TranscriptItem.Kind.TOOL_CALL, "outgoing payload", task = TaskMessage(TaskMessage.Kind.SENT, peer))
        val state = reply(1, "").copy(transcript = listOf(normal, relay, sent, answer))
        var opened: String? = null
        rule.setContent { WhaleTheme { TranscriptTimeline(store, state, "s", ContextBlockMode.FOLDED, { opened = it }, {}, {}) } }
        val context = RuntimeEnvironment.getApplication()
        val header = rule.onNodeWithText(context.getString(R.string.session_task_from_subagent))
        rule.onAllNodesWithText(context.getString(R.string.session_subagent_short_title, peer.takeLast(8))).assertCountEquals(2)
        rule.onNodeWithText(normal.text).assertIsDisplayed()
        rule.onNodeWithText(answer.text).assertIsDisplayed()
        rule.onNodeWithText(body).assertDoesNotExist()
        rule.onNodeWithText(sent.text).assertDoesNotExist()
        header.performClick()
        rule.onNodeWithText(body).assertIsDisplayed().performTouchInput { click() }
        rule.onNodeWithText(body).assertDoesNotExist()
        header.performClick()
        rule.onNodeWithText(body).performTouchInput { click(Offset(width - 2f, height - 2f)) }
        rule.onNodeWithText(body).assertDoesNotExist()
        rule.onNodeWithText(context.getString(R.string.session_task_to_subagent)).performClick()
        rule.onNodeWithText(sent.text).assertIsDisplayed()
        assertEquals(null, opened)
    }

    @Test fun historyActionsDisappearTogetherWhenThereIsNoCursor() {
        val context = RuntimeEnvironment.getApplication()
        val all = context.getString(R.string.session_load_all)
        val earlier = context.getString(R.string.session_load_earlier)
        var state by mutableStateOf(reply(1, "end"))
        rule.setContent { TranscriptTimeline(store, state, "s", ContextBlockMode.FOLDED, {}, {}, {}) }
        rule.onNodeWithText(all).assertDoesNotExist()
        rule.onNodeWithText(earlier).assertDoesNotExist()
        rule.runOnIdle { state = state.copy(canLoadOlderHistory = true) }
        rule.onNodeWithText(all).assertIsDisplayed()
        rule.onNodeWithText(earlier).assertIsDisplayed()
        rule.runOnIdle { state = state.copy(canLoadOlderHistory = false) }
        rule.onNodeWithText(all).assertDoesNotExist()
        rule.onNodeWithText(earlier).assertDoesNotExist()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun activityFollowsWorkUntilTheReaderOverridesIt() {
        fun tool(id: String, running: Boolean = false) = TranscriptItem(
            TranscriptItem.Kind.TOOL_CALL, "", id = id, callId = id,
            card = ToolCard("bash", id, status = if (running) ToolCard.Status.RUNNING else ToolCard.Status.OK),
        )
        val context = RuntimeEnvironment.getApplication()
        fun header(count: Int) = rule.onNodeWithText(context.getString(R.string.session_activity_more, context.getString(R.string.session_tool_kind_command), count))
        val start = listOf(row("a", TranscriptItem.Kind.ASSISTANT).item, tool("one"), row("thought", TranscriptItem.Kind.REASONING).item)
        var state by mutableStateOf(reply(1, "").copy(selectedSessionId = "s", turnRunning = true, transcript = start + tool("two", running = true)))
        rule.setContent { TranscriptTimeline(store, state, "s", ContextBlockMode.FOLDED, {}, {}, {}) }
        fun thought() = rule.onNodeWithText("text of thought")
        thought().assertIsDisplayed()
        rule.runOnIdle { state = state.copy(transcript = start + tool("two")) }
        thought().assertDoesNotExist()
        rule.runOnIdle { state = state.copy(transcript = start + tool("two", running = true)) }
        thought().assertIsDisplayed()
        header(2).performClick()
        thought().assertDoesNotExist()
        header(2).performClick()
        thought().assertIsDisplayed()
        rule.runOnIdle { state = state.copy(transcript = start + tool("two")) }
        thought().assertIsDisplayed()
        // A manually opened group follows the same call when the host replaces all local row IDs.
        val firstTwo = (start + tool("two")).map { it.copy(id = "snapshot-${it.id}") }
        rule.runOnIdle { state = state.copy(turnRunning = true, transcript = firstTwo + tool("three", running = true)) }
        rule.onNodeWithText("three").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(transcript = firstTwo + tool("three") + row("next", TranscriptItem.Kind.ASSISTANT).item) }
        thought().assertIsDisplayed()
        header(3).performClick()
        thought().assertDoesNotExist()
        header(3).assertIsDisplayed()
        rule.onNodeWithText("text of next").assertIsDisplayed()
        // More tools in the same turn must not absorb an assistant message into folded process content.
        rule.runOnIdle { state = state.copy(transcript = state.transcript + tool("four") + tool("five")) }
        thought().assertDoesNotExist()
        rule.onNodeWithText("text of next").assertIsDisplayed()
        header(3).assertIsDisplayed()
        header(2).assertIsDisplayed()
        header(3).performClick()
        thought().assertIsDisplayed()
        rule.onNodeWithText("text of next").assertIsDisplayed()
        header(3).performClick()
        val prompt = row("new", TranscriptItem.Kind.USER, source = "user").item
        rule.runOnIdle { state = state.copy(transcript = state.transcript + prompt + tool("six") + tool("seven")) }
        header(3).assertIsDisplayed()
        rule.onAllNodesWithText(context.getString(R.string.session_activity_more, context.getString(R.string.session_tool_kind_command), 2))
            .assertCountEquals(2)
        rule.onNodeWithText("text of new").assertIsDisplayed()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun scrollingToOlderActivityPausesUpdatesUntilTheReaderReturnsToTheTop() {
        fun steps(count: Int) = reply(1, "").copy(
            selectedSessionId = "s", turnRunning = true,
            transcript = (1..count).map { number ->
                TranscriptItem(TranscriptItem.Kind.TOOL_CALL, "", id = "t$number", callId = "c$number",
                    card = ToolCard("bash", "step $number", status = if (number == count) ToolCard.Status.RUNNING else ToolCard.Status.OK))
            },
        )
        var state by mutableStateOf(steps(8))
        rule.setContent { TranscriptTimeline(store, state, "s", ContextBlockMode.FOLDED, {}, {}, {}) }
        val window = rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasScrollToIndexAction()))
        rule.onNodeWithText("step 8").assertIsDisplayed()
        window.performTouchInput { swipeUp() }
        rule.onNodeWithText("step 1").assertIsDisplayed()
        rule.runOnIdle { state = steps(9) }
        rule.onNodeWithText("step 1").assertIsDisplayed()
        rule.onNodeWithText("step 9").assertIsNotDisplayed()
        window.performTouchInput { swipeDown() }
        rule.onNodeWithText("step 9").assertIsDisplayed()
        rule.runOnIdle { state = steps(10) }
        rule.onNodeWithText("step 10").assertIsDisplayed()
    }

    @Test fun activitySheetStartsWithNewestAndKeepsNewStepsAtTop() {
        fun group(size: Int) = ToolRunGroup("first", (1..size).map { row("step$it", TranscriptItem.Kind.REASONING) }, true)
        var current by mutableStateOf(group(18))
        rule.setContent {
            TurnActivitySheet(current, onDismiss = {}) { row, edge ->
                Text("${row.item.id} $edge", modifier = Modifier.size(100.dp, 60.dp))
            }
        }
        rule.onNodeWithText("step18 FIRST").assertIsDisplayed()
        rule.onNodeWithText("step1 LAST").assertIsNotDisplayed()
        rule.runOnIdle { current = group(19) }
        rule.onNodeWithText("step19 FIRST").assertIsDisplayed()
        rule.onNodeWithText("step18 MIDDLE").assertIsDisplayed()
        assertEquals("step1", current.members.first().item.id)
    }

    @Test fun openingALiveThoughtByHandOutlivesCompletionButNotChangingSession() {
        val thought = TranscriptItem(TranscriptItem.Kind.REASONING, "live thought", id = "r", streaming = true)
        var state by mutableStateOf(reply(1, "").copy(selectedSessionId = "s", turnRunning = true, transcript = listOf(thought)))
        rule.setContent { TranscriptTimeline(store, state, state.selectedSessionId!!, ContextBlockMode.FOLDED, {}, {}, {}) }
        val label = RuntimeEnvironment.getApplication().getString(R.string.session_reasoning_label)
        rule.onNodeWithText("live thought").assertIsDisplayed()
        rule.onNodeWithText(label).performClick()
        rule.onNodeWithText("live thought").assertDoesNotExist()
        rule.onNodeWithText(label).performClick()
        rule.runOnIdle { state = state.copy(turnRunning = false, transcript = listOf(thought.copy(streaming = false))) }
        rule.onNodeWithText("live thought").assertIsDisplayed()
        // The first call arrives after the choice; the host can replace the thought and call IDs on settlement.
        val tool = TranscriptItem(TranscriptItem.Kind.TOOL_CALL, "", id = "c", callId = "first",
            card = ToolCard("bash", "list source", status = ToolCard.Status.RUNNING))
        rule.runOnIdle { state = state.copy(turnRunning = true, transcript = state.transcript + tool) }
        rule.onNodeWithText("list source").assertIsDisplayed()
        rule.runOnIdle {
            state = state.copy(turnRunning = false, transcript = listOf(
                thought.copy(id = "host-r", streaming = false),
                tool.copy(id = "host-c", card = ToolCard("bash", "list source")),
            ))
        }
        rule.onNodeWithText("list source").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(selectedSessionId = "other") }
        rule.onNodeWithText("live thought").assertDoesNotExist()
        rule.onNodeWithText("list source").assertDoesNotExist()
    }

    @Test fun neighbouringWorkSharesOneBlockAndSpeechBreaksIt() {
        val entries = listOf(
            row("you", TranscriptItem.Kind.USER, source = "user"),
            row("anchor", TranscriptItem.Kind.USER, source = "plugin"),
            row("thought", TranscriptItem.Kind.REASONING),
            row("call", TranscriptItem.Kind.TOOL_CALL, tool = "bash"),
            row("reply", TranscriptItem.Kind.ASSISTANT),
            row("last", TranscriptItem.Kind.REASONING),
        )
        assertEquals(listOf(null, RunEdge.FIRST, RunEdge.MIDDLE, RunEdge.LAST, null, RunEdge.SINGLE), runEdges(entries))
    }
}
