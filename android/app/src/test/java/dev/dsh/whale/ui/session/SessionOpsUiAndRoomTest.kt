package dev.dsh.whale.ui.session

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import dev.dsh.whale.R
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.session.FakeSessionBridge
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.cache.CachedDraft
import dev.dsh.whale.session.cache.CachedPendingApproval
import dev.dsh.whale.session.cache.RoomSessionCache
import dev.dsh.whale.session.cache.SessionCacheDatabase
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomSessionDraftTest {
    @Test fun roomDraftAndApprovalContextPersistAndClearIndependently() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SessionCacheDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val store = RoomSessionCache(db)
            store.saveDraft("hostA", "s1", CachedDraft("draft A/s1", 11.0))
            store.saveDraft("hostB", "s1", CachedDraft("draft B/s1", 12.0))
            assertEquals("draft A/s1", store.loadDraft("hostA", "s1")?.text)
            assertEquals("draft B/s1", store.loadDraft("hostB", "s1")?.text)

            store.savePendingApproval(CachedPendingApproval("ap-1", "s1", "sum", "bash", 10.0, "call-1", "why", 1234L))
            store.savePendingApproval(CachedPendingApproval("ap-2", "s1", "sum2", "write", 10.0))
            val loaded = store.loadPendingApprovals().associateBy { it.id }
            assertEquals(2, loaded.size)
            assertEquals("why", loaded["ap-1"]?.reason)
            assertEquals("call-1", loaded["ap-1"]?.callId)
            assertEquals(1234L, loaded["ap-1"]?.createdAt)
            assertEquals("why", loaded["ap-1"]?.toPrompt()?.reason)

            store.removeAllPendingCards()
            assertTrue(store.loadPendingApprovals().isEmpty())
            assertEquals("draft A/s1", store.loadDraft("hostA", "s1")?.text)

            store.saveDraft("hostA", "s1", CachedDraft("", 13.0))
            assertEquals(null, store.loadDraft("hostA", "s1"))
        } finally { db.close() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w400dp-h860dp-xhdpi")
class SessionOpsUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun subagentStoppedCardFoldsLongMarkdownAndExpandsOnTap() {
        val longTail = "UNIQUE_TAIL_SENTINEL"
        val longMarkdown = "# Subagent report\n\n" + ("**bold** [link](https://example.com) paragraph. ".repeat(40)) + "\n\n" + longTail
        var openedSession: String? = null
        rule.setContent {
            WhaleTheme {
                SubagentStoppedCard(
                    fullText = longMarkdown,
                    time = 1700000000000.0,
                    peerSessionId = "child-42",
                    onOpenSession = { openedSession = it },
                )
            }
        }
        rule.onNodeWithTag("subagent-closing-preview").assertIsDisplayed()
        rule.onNodeWithTag("subagent-closing-expanded").assertDoesNotExist()
        val previewText = rule.onNodeWithTag("subagent-closing-preview").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()
        val onlyBody = previewText.removeSuffix("Tap to expand").trim()
        assertTrue("preview should be bounded, got " + onlyBody.length, onlyBody.isNotEmpty() && onlyBody.length <= 160)
        assertFalse(previewText.contains(longTail))
        assertFalse(previewText.contains("**"))
        assertTrue(rule.onAllNodes(hasText(longTail, substring = true)).fetchSemanticsNodes().isEmpty())

        val openLabel = rule.activity.getString(R.string.session_open_peer_session)
        rule.onNodeWithText(openLabel).assertIsDisplayed().performClick()
        assertEquals("child-42", openedSession)

        rule.onNodeWithTag("subagent-closing-preview").performClick()
        rule.onNodeWithTag("subagent-closing-expanded").assertIsDisplayed()
        rule.onNodeWithTag("subagent-closing-preview").assertDoesNotExist()
        rule.waitUntil(timeoutMillis = 3_000) { rule.onAllNodes(hasText(longTail, substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // Collapse again via header click: full Markdown disappears from semantics.
        rule.onNodeWithText(rule.activity.getString(R.string.session_task_subagent_stopped)).performClick()
        rule.onNodeWithTag("subagent-closing-preview").assertIsDisplayed()
        rule.onNodeWithTag("subagent-closing-expanded").assertDoesNotExist()
    }

    @Test fun approvalCardsRenderAllWithContextAndResolveExactClickedId() {
        val bridge = FakeSessionBridge()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = SessionStore(bridge = bridge, scope = scope)
        try {
            val prompts = listOf(
                ApprovalPrompt("ap-first", "s1", "Run first command", "bash", reason = "First reason detail", callId = "call-alpha-1"),
                ApprovalPrompt("ap-second", "s1", "Run second command", "bash", reason = "Second reason detail", callId = "call-beta-2"),
            )
            rule.setContent {
                WhaleTheme {
                    Column {
                        prompts.forEach { ApprovalWithContextCard(it, store, highlighted = false) }
                    }
                }
            }
            rule.onNodeWithTag("approval-card-ap-first").assertIsDisplayed()
            rule.onNodeWithTag("approval-card-ap-second").assertIsDisplayed()
            rule.onNodeWithText("First reason detail").assertIsDisplayed()
            rule.onNodeWithText("Second reason detail").assertIsDisplayed()

            val allowLabel = rule.activity.getString(R.string.session_allow_once)
            rule.onAllNodesWithText(allowLabel)[1].performClick()
            rule.waitUntil(timeoutMillis = 3_000) { bridge.callsTo(ProtocolV1.Method.APPROVAL_RESOLVE).isNotEmpty() }
            val req = bridge.callsTo(ProtocolV1.Method.APPROVAL_RESOLVE).single().payload
            assertEquals("ap-second", req["id"]?.toString()?.trim('\"'))
            assertEquals("allowed-once", req["decision"]?.toString()?.trim('\"'))
        } finally { scope.cancel() }
    }

    @Test fun fileAttachmentEchoShowsNameAndSizeWithoutImageLoader() {
        rule.setContent {
            WhaleTheme {
                FileAttachmentEchoRow(listOf(MessageAttachment("", "application/octet-stream", "architecture.pdf", 2048L)))
            }
        }
        rule.onNodeWithText("architecture.pdf").assertIsDisplayed()
        rule.onNodeWithText(WireSize.text(2048L)).assertIsDisplayed()
    }
}