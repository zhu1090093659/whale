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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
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

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun toolGroupStaysOpenBetweenCallsAndFoldsOnlyWhenTheNextReplyArrives() {
        fun tool(id: String, running: Boolean = false) = TranscriptItem(
            TranscriptItem.Kind.TOOL_CALL, "", id = id, callId = id,
            card = ToolCard("bash", id, status = if (running) ToolCard.Status.RUNNING else ToolCard.Status.OK),
        )
        fun header(count: Int) = rule.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.session_tool_group_count, count))
        val start = listOf(row("a", TranscriptItem.Kind.ASSISTANT).item, tool("one"), row("thought", TranscriptItem.Kind.REASONING).item)
        var state by mutableStateOf(reply(1, "").copy(transcript = start + tool("two", running = true)))
        rule.setContent { TranscriptTimeline(store, state, "s", ContextBlockMode.FOLDED, {}, {}, {}) }
        fun thought() = rule.onNodeWithText("text of thought")
        thought().assertIsDisplayed()
        rule.runOnIdle { state = state.copy(transcript = start + tool("two")) }
        thought().assertIsDisplayed()
        header(2).performClick()
        rule.waitForIdle()
        thought().assertDoesNotExist()
        // A refreshed snapshot replaces local row IDs, not the first tool call ID.
        val firstTwo = (start + tool("two")).map { it.copy(id = "snapshot-${it.id}") }
        rule.runOnIdle { state = state.copy(turnRunning = true, transcript = firstTwo + tool("three", running = true)) }
        header(3).assertIsDisplayed()
        thought().assertDoesNotExist()
        header(3).performClick()
        thought().assertIsDisplayed()
        rule.runOnIdle { state = state.copy(transcript = firstTwo + tool("three")) }
        thought().assertIsDisplayed()
        rule.runOnIdle { state = state.copy(transcript = state.transcript + row("next", TranscriptItem.Kind.ASSISTANT).item.copy(streaming = true)) }
        thought().assertDoesNotExist()
        header(3).performClick()
        rule.runOnIdle { state = state.copy(transcript = state.transcript + tool("four") + tool("five")) }
        thought().assertIsDisplayed()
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
