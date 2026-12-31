package dev.dsh.whale.ui.session

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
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
import dev.dsh.whale.session.FakeSessionBridge
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.ToolCallInput
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolPresenters
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.store.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
    @Test fun scrollingUpPausesTheActivityWindowUntilTheReaderReturnsToItsTail() {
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
        window.performTouchInput { swipeDown() }
        rule.onNodeWithText("step 1").assertIsDisplayed()
        rule.runOnIdle { state = steps(9) }
        rule.onNodeWithText("step 1").assertIsDisplayed()
        rule.onNodeWithText("step 9").assertIsNotDisplayed()
        window.performTouchInput { swipeUp() }
        rule.onNodeWithText("step 9").assertIsDisplayed()
        rule.runOnIdle { state = steps(10) }
        rule.onNodeWithText("step 10").assertIsDisplayed()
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
