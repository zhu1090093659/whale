package dev.dsh.whale.session

import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.stringOrNull
import dev.dsh.whale.session.cache.InMemoryKeyValueStore
import dev.dsh.whale.session.cache.InMemorySessionCache
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.MentionGrammar
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.SnapshotMerge
import dev.dsh.whale.session.model.TranscriptItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionOpsFeatureTest {
    private fun caps(vararg values: String): Set<String> = values.toSet()

    @Test fun mentionGrammarTracksCursorAndFormatsDshMentions() {
        assertNull(MentionGrammar.detect("mail me at user@example.com", 23))
        val draft = "check @fo and @later"
        val caret = draft.indexOf(" and")
        val token = MentionGrammar.detect(draft, caret)!!
        assertEquals("fo", token.query)
        assertFalse(token.quoted)
        assertEquals(draft.indexOf("@fo"), token.start)

        val drill = MentionGrammar.drillText("src/my dir", token)!!
        assertEquals("@\"src/my dir/", drill)
        val (afterDrillText, drillCaret) = MentionGrammar.replaceToken(draft, token, drill)
        val afterDrill = MentionGrammar.detect(afterDrillText, drillCaret)!!
        assertTrue(afterDrill.quoted)
        assertEquals("src/my dir/", afterDrill.query)
        assertEquals(" and @later", afterDrillText.substring(drillCaret))

        val finalText = MentionGrammar.finalMentionText("src/my dir/file name.txt", false, afterDrill, "/work/proj")!!
        assertEquals("@\"/work/proj/src/my dir/file name.txt\"", finalText)
        val (settledText, settledCaret) = MentionGrammar.replaceTokenAddingSpace(afterDrillText, afterDrill, finalText)
        assertNull("menu closes once a space follows the mention", MentionGrammar.detect(settledText, settledCaret))
        assertEquals("@\"/work/proj/src/my dir/file name.txt\" and @later", settledText.substring(afterDrill.start))

        val dirFinal = MentionGrammar.finalMentionText("pkg", true, token, "/work/proj")!!
        assertEquals("@/work/proj/pkg/", dirFinal)
        assertEquals("@\"quoted\"", MentionGrammar.formatMention("quoted", false, preserveQuote = true))
        assertNull(MentionGrammar.formatMention("bad\"path", false))
    }

    @Test fun approvalListReconcilesByIdWithArrivalProtectionAndContext() = runTest {
        val h = StoreHarness(this)
        try {
            val a1 = buildJsonObject { put("id", "a1"); put("sessionId", "s1"); put("summary", "one"); put("toolName", "bash"); put("callId", "call-1"); put("reason", "reason-1"); put("createdAt", 1700000000000L) }
            val answer1 = buildJsonObject { put("approvals", JsonArray(listOf(a1))); put("complete", true) }
            h.bridge.enqueue(ProtocolV1.Method.APPROVAL_LIST, answer1)
            h.goLive(caps = caps(ProtocolV1.Capability.APPROVALS_QUERY))
            h.settle()
            assertEquals(listOf("a1"), h.store.state.value.approvals.map { it.id })
            assertEquals("reason-1", h.store.state.value.approvals[0].reason)
            assertEquals("call-1", h.store.state.value.approvals[0].callId)

            h.bridge.emitEvent(2, ProtocolV1.Topic.APPROVAL_REQUEST, buildJsonObject { put("id", "a2"); put("sessionId", "s1"); put("summary", "two"); put("toolName", "write") })
            h.bridge.emitEvent(3, ProtocolV1.Topic.APPROVAL_REQUEST, buildJsonObject { put("id", "a3"); put("sessionId", "s2"); put("summary", "three"); put("toolName", "bash") })
            h.settle()
            assertEquals(2, h.store.state.value.approvalsForSession("s1").size)

            val answer2 = buildJsonObject {
                put("approvals", JsonArray(listOf(buildJsonObject { put("id", "a3"); put("sessionId", "s2"); put("summary", "three-v2"); put("toolName", "bash") })))
                put("complete", true)
            }
            h.bridge.enqueue(ProtocolV1.Method.APPROVAL_LIST, answer2)
            var injected = false
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.APPROVAL_LIST && !injected) {
                    injected = true
                    h.bridge.emitEvent(4, ProtocolV1.Topic.APPROVAL_REQUEST, buildJsonObject { put("id", "a4"); put("sessionId", "s1"); put("summary", "live-mid-flight") })
                }
            }
            h.store.refreshPendingApprovals("race-test")
            h.settle()
            assertEquals(setOf("a3", "a4"), h.store.state.value.approvals.map { it.id }.toSet())

            assertTrue(h.store.resolveApproval("a4", ApprovalPrompt.REJECTED))
            assertEquals(setOf("a3"), h.store.state.value.approvals.map { it.id }.toSet())
            assertEquals("a4", h.bridge.callsTo(ProtocolV1.Method.APPROVAL_RESOLVE).last().payload.stringOrNull("id"))

            h.store.flushCacheWrites()
            val cached = h.cache.loadPendingApprovals()
            assertEquals(1, cached.size)
            assertEquals("a3", cached[0].id)
        } finally { h.close() }
    }

    private fun JsonObject.stringOrNull(key: String): String? = this[key]?.let { if (it is kotlinx.serialization.json.JsonPrimitive) it.content else null }

    @Test fun deepLinkAidParsesAndFocusesApproval() = runTest {
        val url = DeepLink.sessionUrl("s1", "aid/1")
        assertEquals("whale://session/s1?aid=aid%2F1", url)
        assertEquals(DeepLink.Session("s1", "aid/1"), DeepLink.parse(url))
        assertNull(DeepLink.parseOrNull("whale://session/s1?aid=x&aid=y"))
        assertNull(DeepLink.parseOrNull("whale://session/s1?aid=bad%20space"))
        assertEquals(DeepLink.Session("s1"), DeepLink.parse("whale://session/s1"))

        val h = StoreHarness(this)
        try {
            assertTrue(h.store.handleDeepLink(url))
            assertEquals("s1", h.store.state.value.selectedSessionId)
            assertEquals("aid/1", h.store.state.value.focusedApprovalId)
        } finally { h.close() }
    }

    @Test fun queueEditRemoveAndResumeSendExactWireActions() = runTest {
        val h = StoreHarness(this)
        val hostItems = JsonArray(listOf(buildJsonObject { put("itemId", "q1"); put("placement", "queued"); put("text", "original") }))
        try {
            h.goLive(caps = caps(ProtocolV1.Capability.QUEUE, ProtocolV1.Capability.QUEUE_EDIT))
            h.bridge.defaultResponder = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_QUEUE) buildJsonObject {
                    put("sessionId", "s1"); put("running", true); put("cursor", 3); put("items", hostItems)
                } else null
            }
            h.store.openSession("s1")
            h.settle()
            assertTrue(h.store.refreshQueue("s1"))
            assertEquals("original", h.store.state.value.queueItems.single().text)

            assertTrue(h.store.editQueueItem("q1", "edited text"))
            val editCall = h.bridge.callsTo(ProtocolV1.Method.SESSION_QUEUE_UPDATE).last().payload
            assertEquals("q1", editCall.stringOrNull("itemId"))
            assertEquals("edit", editCall.stringOrNull("action"))
            assertEquals("edited text", editCall.stringOrNull("text"))

            assertTrue(h.store.removeQueueItem("q1"))
            val removeCall = h.bridge.callsTo(ProtocolV1.Method.SESSION_QUEUE_UPDATE).last().payload
            assertEquals("remove", removeCall.stringOrNull("action"))
            assertNull(removeCall["text"])

            assertTrue(h.store.resumeQueue())
            assertEquals("s1", h.bridge.callsTo(ProtocolV1.Method.SESSION_QUEUE_RESUME).last().payload.stringOrNull("sessionId"))

            h.bridge.refuse(ProtocolV1.Method.SESSION_QUEUE_UPDATE, ProtocolV1.Code.UNKNOWN_METHOD)
            assertFalse(h.store.editQueueItem("q1", "x"))
            assertFalse(h.store.state.value.queueEditable)
            assertTrue(ProtocolV1.Capability.QUEUE_EDIT in h.store.state.value.withdrawnCapabilities)
        } finally { h.close() }
    }

    @Test fun globalSearchPagesWithOpaqueCursorAndFileReferencesScopeByAgent() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(caps = caps(ProtocolV1.Capability.SEARCH, ProtocolV1.Capability.SESSION_FILE_REFERENCES))
            h.bridge.enqueue(ProtocolV1.Method.SEARCH_GLOBAL, buildJsonObject {
                put("items", JsonArray(listOf(buildJsonObject { put("sessionId", "s1"); put("title", "First"); put("field", "title"); put("snippet", "hello") })))
                put("hasMore", true); put("available", true); put("complete", true); put("nextCursor", "cursor-1")
            })
            assertTrue(h.store.searchGlobal("hello"))
            assertTrue(h.store.state.value.globalSearch.hasMore)
            h.bridge.enqueue(ProtocolV1.Method.SEARCH_GLOBAL, buildJsonObject {
                put("items", JsonArray(listOf(buildJsonObject { put("sessionId", "s2"); put("title", "Second"); put("field", "message"); put("snippet", "hello again") })))
                put("hasMore", false); put("available", true); put("complete", true)
            })
            assertTrue(h.store.searchGlobal("hello", loadMore = true))
            assertEquals(listOf("s1", "s2"), h.store.state.value.globalSearch.items.map { it.sessionId })
            assertFalse(h.store.state.value.globalSearch.hasMore)
            assertEquals("cursor-1", h.bridge.callsTo(ProtocolV1.Method.SEARCH_GLOBAL)[1].payload.stringOrNull("cursor"))

            h.bridge.enqueue(ProtocolV1.Method.SESSION_FILE_REFERENCES, buildJsonObject {
                put("agentId", "s1")
                put("items", buildJsonArray {
                    add(buildJsonObject { put("path", "src/dir"); put("kind", "directory") })
                    add(buildJsonObject { put("path", "src/a.kt"); put("kind", "file") })
                })
            })
            h.store.openSession("s1")
            h.settle()
            assertTrue(h.store.loadFileReferences("src/", "s1"))
            assertEquals(2, h.store.state.value.fileReferences.size)
            assertTrue(h.store.state.value.fileReferences[0].isDirectory)
            val refReq = h.bridge.callsTo(ProtocolV1.Method.SESSION_FILE_REFERENCES).last().payload
            assertEquals("s1", refReq.stringOrNull("agentId"))
            assertEquals("src/", refReq.stringOrNull("query"))
        } finally { h.close() }
    }

    @Test fun fileStagePromptReceiptSurvivesPreEchoSnapshotAndClaimsByOptimisticId() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(caps = caps(ProtocolV1.Capability.PROMPT_FILE))
            h.store.openSession("s1")
            h.settle()
            h.bridge.enqueue(ProtocolV1.Method.SESSION_FILE_STAGE, buildJsonObject {
                put("receiptId", "rcpt-1"); put("file", buildJsonObject { put("name", "report.pdf"); put("bytes", 10) })
            })
            val staged = h.store.stageFileAttachment("report.pdf", byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
            assertNotNull(staged)
            assertEquals(1, h.store.state.value.pendingFiles.size)

            assertTrue(h.store.send("review this", requestId = "req-fixed-1"))
            assertTrue(h.store.state.value.pendingFiles.isEmpty())
            val promptPayload = h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).last().payload
            assertEquals("req-fixed-1", promptPayload.stringOrNull("requestId"))
            assertEquals(listOf("rcpt-1"), promptPayload.array("files")?.mapNotNull { it.stringOrNull })

            h.store.refreshTranscript()
            h.settle()
            assertTrue(h.store.state.value.transcript.any { it.text == "review this" && it.requestId == "req-fixed-1" })

            h.bridge.emitEvent(50, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("text", "review this"); put("messageId", "m-99"); put("optimisticId", "req-fixed-1")
                put("files", JsonArray(listOf(buildJsonObject { put("attachmentId", "fa-1"); put("name", "report.pdf"); put("bytes", 10) })))
            })
            h.settle()
            val userRows = h.store.state.value.transcript.filter { it.kind == TranscriptItem.Kind.USER && it.text == "review this" }
            assertEquals(1, userRows.size)
            assertEquals("m-99", userRows[0].messageId)
            assertEquals("req-fixed-1", userRows[0].requestId)
            assertEquals("report.pdf", userRows[0].fileAttachments.single().name)
            assertNull(userRows[0].delivery)

            h.bridge.emitEvent(51, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("text", "review this"); put("messageId", "m-99")
            })
            h.settle()
            assertEquals(1, h.store.state.value.transcript.count { it.kind == TranscriptItem.Kind.USER && it.text == "review this" })
        } finally { h.close() }
    }

    @Test fun optimisticIdWinsOverTextWhenTwoPromptsShareText() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive()
            h.store.openSession("s1")
            h.settle()
            assertTrue(h.store.send("identical", requestId = "r1"))
            assertTrue(h.store.send("identical", requestId = "r2"))
            h.bridge.emitEvent(10, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("text", "identical"); put("messageId", "m-second"); put("optimisticId", "r2")
            })
            h.settle()
            val rows = h.store.state.value.transcript.filter { it.kind == TranscriptItem.Kind.USER && it.text == "identical" }
            assertEquals(2, rows.size)
            assertNotNull(rows.first { it.requestId == "r2" }.messageId)
            assertNull(rows.first { it.requestId == "r1" }.messageId)
        } finally { h.close() }
    }

    @Test fun optimisticIdClaimConsumesOneEchoExpectationBeforeOtherSourceSameText() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive()
            h.store.openSession("s1")
            h.settle()
            assertTrue(h.store.send("identical", requestId = "r1"))
            h.bridge.emitEvent(10, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("text", "identical"); put("messageId", "m-first"); put("optimisticId", "r1")
            })
            h.settle()
            val claimedRows = h.store.state.value.transcript.filter { it.kind == TranscriptItem.Kind.USER && it.text == "identical" }
            assertEquals(1, claimedRows.size)
            assertEquals("m-first", claimedRows.single().messageId)

            // Another sender's same-text message has no optimisticId and is not our leftover echo.
            h.bridge.emitEvent(11, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("text", "identical"); put("messageId", "m-other")
            })
            h.settle()
            val rows = h.store.state.value.transcript.filter { it.kind == TranscriptItem.Kind.USER && it.text == "identical" }
            assertEquals(2, rows.size)
            assertEquals("m-first", rows.single { it.requestId == "r1" }.messageId)
            assertEquals("m-other", rows.single { it.requestId != "r1" }.messageId)
        } finally { h.close() }
    }

    @Test fun staleWholeSnapshotDroppedAndForeignSessionDeltaIgnored() = runTest {
        val h = StoreHarness(this)
        val releaseFirst = CompletableDeferred<Unit>()
        try {
            h.goLive()
            h.store.openSession("s1")
            h.settle()
            var count = 0
            var firstEntered = false
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT) {
                    count += 1
                    if (count == 1) {
                        firstEntered = true
                        releaseFirst.await()
                    }
                }
            }
            var pop = 0
            h.bridge.defaultResponder = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT) {
                    pop += 1
                    val tag = if (pop == 1) "new" else "stale"
                    val seq = if (pop == 1) 20L else 10L
                    buildJsonObject {
                        put("lastSeq", seq); put("hasMore", false)
                        put("turns", JsonArray(listOf(buildJsonObject {
                            put("entries", JsonArray(listOf(buildJsonObject {
                                put("type", "user/message"); put("seq", seq)
                                put("data", buildJsonObject { put("id", "mid-" + tag); put("text", tag) })
                            })))
                        })))
                    }
                } else null
            }
            launch { h.store.refreshTranscript() }
            runCurrent()
            assertTrue(firstEntered)
            launch { h.store.refreshTranscript() }
            runCurrent()
            releaseFirst.complete(Unit)
            h.settle()
            val texts = h.store.state.value.transcript.map { it.text }
            assertTrue("newer snapshot must win: " + texts, texts.contains("new"))
            assertFalse("stale whole snapshot must be dropped: " + texts, texts.contains("stale"))

            h.bridge.emitEvent(99, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s-other"); put("kind", "text"); put("text", "FOREIGN_DELTA")
            })
            h.settle()
            assertFalse(h.store.state.value.transcript.any { it.text.contains("FOREIGN_DELTA") })
        } finally { releaseFirst.complete(Unit); h.close() }
    }

    @Test fun dedupeBySeqAndMessageMergesOnlyUserRows() {
        val a = TranscriptItem(kind = TranscriptItem.Kind.USER, text = "hi", id = "local", messageId = "m1", seq = 5, requestId = "req")
        val b = TranscriptItem(kind = TranscriptItem.Kind.USER, text = "hi", id = "host", messageId = "m1", seq = 5)
        val reasoning = TranscriptItem(kind = TranscriptItem.Kind.REASONING, text = "think", seq = 6)
        val answer = TranscriptItem(kind = TranscriptItem.Kind.ASSISTANT, text = "answer", seq = 6)
        val out = SnapshotMerge.dedupeBySeqAndMessage(listOf(a, reasoning, answer, b))
        assertEquals(3, out.size)
        assertEquals("local", out[0].id)
        assertEquals("req", out[0].requestId)
    }

    @Test fun slowSubagentSnapshotTimesOutWithoutStallingOpenSession() = runTest {
        val bridge = FakeSessionBridge()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        bridge.beforeRespond = { method, _ -> if (method == ProtocolV1.Method.SESSION_SNAPSHOT) gate.await() }
        val store = SessionStore(bridge = bridge, scope = scope, openSnapshotTimeoutMillis = 500L, baselineRetryDelaysMillis = emptyList())
        try {
            store.start()
            bridge.goLive(true)
            runCurrent()
            launch { store.openSession("child-subagent") }
            runCurrent()
            assertTrue("snapshot request should have started", bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).isNotEmpty())
            testScheduler.advanceTimeBy(2_000L)
            runCurrent()
            assertEquals("child-subagent", store.state.value.selectedSessionId)
            assertEquals("timeout", store.state.value.snapshotErrorCode)
            assertFalse(store.state.value.aligning)
        } finally {
            gate.complete(Unit)
            store.stop()
            scope.cancel()
        }
    }
    @Test fun draftsAreScopedByHostAndSessionWithPersistence() = runTest {
        val cache = InMemorySessionCache()
        val kv = InMemoryKeyValueStore()
        val first = SessionStore(bridge = FakeSessionBridge(), scope = backgroundScope, cache = cache, kv = kv)
        first.saveDraft("alpha", "s1", hostKey = "hostA")
        first.saveDraft("beta", "s1", hostKey = "hostB")
        first.saveDraft("gamma", "s2", hostKey = "hostA")

        val restarted = SessionStore(bridge = FakeSessionBridge(), scope = backgroundScope, cache = cache, kv = kv)
        assertEquals("alpha", restarted.loadDraft("s1", hostKey = "hostA"))
        assertEquals("beta", restarted.loadDraft("s1", hostKey = "hostB"))
        assertEquals("gamma", restarted.loadDraft("s2", hostKey = "hostA"))
        assertEquals("", restarted.loadDraft("s3", hostKey = "hostA"))

        // Debounced updateDraft path persists too.
        restarted.updateDraft("typed", "s1", hostKey = "hostC")
        kotlinx.coroutines.delay(300)
        val kvOnly = SessionStore(bridge = FakeSessionBridge(), scope = backgroundScope, cache = null, kv = kv)
        assertEquals("typed", kvOnly.loadDraft("s1", hostKey = "hostC"))
    }
}