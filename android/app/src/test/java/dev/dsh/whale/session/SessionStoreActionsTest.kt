package dev.dsh.whale.session

import dev.dsh.whale.session.model.SessionAdminOutcome
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.CredentialState
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobsAvailability
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.Questions
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.model.SessionForkRefusal
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.ToolImagePresentation
import dev.dsh.whale.session.model.TopicThreadLedger
import dev.dsh.whale.session.model.TranscriptItem
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun permBody(id: String): JsonObject = buildJsonObject {
    put("current", buildJsonObject { put("id", id); put("name", id) })
    put("options", JsonArray(listOf(
        buildJsonObject { put("id", "read-only"); put("name", "Read only") },
        buildJsonObject { put("id", "full-access"); put("name", "Full access") },
    )))
    put("custom", id == "custom")
}

private fun modelBody(effort: String = "low", preferredM1: String? = null, provider: String = "p1"): JsonObject = buildJsonObject {
    put("current", buildJsonObject { put("provider", provider); put("model", "m1"); put("reasoningEffort", effort) })
    put("default", buildJsonObject { put("provider", provider); put("model", "m1") })
    put("groups", JsonArray(listOf(
        buildJsonObject {
            put("id", provider); put("name", "Provider One")
            put("models", JsonArray(listOf(
                buildJsonObject {
                    put("id", "m1"); put("name", "Model One")
                    preferredM1?.let { put("preferredEffort", it) }
                    put("reasoning", buildJsonObject {
                        put("efforts", JsonArray(listOf(
                            buildJsonObject { put("id", "low"); put("name", "Low") },
                            buildJsonObject { put("id", "high"); put("name", "High") },
                            buildJsonObject { put("id", "max"); put("name", "Max") },
                        )))
                        put("defaultEffort", "low")
                    })
                },
                buildJsonObject {
                    put("id", "m2"); put("name", "Model Two"); put("preferredEffort", "high")
                    put("reasoning", buildJsonObject {
                        put("efforts", JsonArray(listOf(
                            buildJsonObject { put("id", "low"); put("name", "Low") },
                            buildJsonObject { put("id", "high"); put("name", "High") },
                        )))
                    })
                },
            )))
        },
    )))
    put("failures", JsonArray(emptyList()))
}

class SessionStoreActionsTest {
    @Test fun archiveOnlyConfirmedDescendantsAfterParentSucceedsAndDoNotRetry() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.SESSION_ADMIN))
            fun row(id: String, parent: String? = null, origin: String? = null) = buildJsonObject {
                put("id", id); put("title", id); put("updatedAt", 10); put("agentRunning", false)
                parent?.let { put("parentSessionId", it) }
                origin?.let { put("origin", it) }
            }
            h.bridge.enqueue(ProtocolV1.Method.SESSION_LIST, buildJsonObject {
                put("mode", "reset"); put("token", "")
                put("sessions", JsonArray(listOf(row("root"), row("run", "root", "subagent"),
                    row("nested", "run", "subagent"), row("fork", "root"), row("other", "root", "subagent"))))
            })
            h.store.refreshSessions()
            val method = ProtocolV1.Method.SESSION_ARCHIVE
            val confirmed = setOf("run", "nested")
            h.bridge.refuse(method, "workspace/session-active", "active")
            assertFalse(h.store.archiveSession("root", subagentIds = confirmed).isDone)
            assertEquals(listOf("root"), h.bridge.callsTo(method).map { it.payload.string("sessionId") })
            h.bridge.clearCalls()
            h.bridge.enqueue(method, buildJsonObject { put("ok", true) })
            h.bridge.enqueue(method, buildJsonObject { put("ok", true) })
            h.bridge.refuse(method, "workspace/session-active", "active")
            val result = h.store.archiveSession("root", subagentIds = confirmed)
            assertEquals(SessionAdminOutcome.PartiallyArchived(1), result)
            assertEquals(listOf("root", "run", "nested"), h.bridge.callsTo(method).map { it.payload.string("sessionId") })
            assertTrue(h.bridge.callsTo(method).all { it.payload["stopActivity"] == null })
        } finally { h.close() }
    }


    @Test fun capabilityGatesSendZeroFramesWhenHostDoesNotAnnounce() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()
            h.bridge.clearCalls()

            val fork = h.store.forkSession("s1")
            assertTrue(fork is SessionForkOutcome.NotForked && fork.refusal is SessionForkRefusal.HostDoesNotServeFork)
            assertNull(h.store.createSession(workspaceId = "w").sessionId)
            h.store.loadAgentPresets()
            h.store.loadWorkspaces()
            h.store.renameSession("s1", "New")
            h.store.pinSession("s1")
            h.store.archiveSession("s1")
            h.store.loadCommands()
            h.store.refreshPendingQuestions()
            h.store.refreshUISurfaces()
            assertFalse(h.store.sendUIEvent("s1", "ui1", "submit"))
            h.store.loadUsageDetail("s1")
            h.store.loadJobs(JobScope.UNOWNED)
            h.store.requestToolImage("/tmp/image.png")
            h.settle()

            assertTrue("expected zero gated wire calls, got " + h.bridge.calls.map { it.method }, h.bridge.calls.isEmpty())
            assertTrue(h.store.state.value.jobs.availability.isUnavailable)

            assertTrue(h.store.send("/compact"))
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.SESSION_COMMAND).size)
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
        } finally {
            h.close()
        }
    }

    @Test fun attachmentPathCapabilityIsAnnounceOnlyAndNonAbsolutePathsNeverRequested() = runTest {
        assertFalse(ProtocolV1.Capability.ATTACHMENT_PATH in ProtocolV1.clientCapabilities)
        for (cap in listOf(
            ProtocolV1.Capability.FORK, ProtocolV1.Capability.COMMANDS, ProtocolV1.Capability.QUESTIONS,
            ProtocolV1.Capability.QUESTION_LIST, ProtocolV1.Capability.USAGE, ProtocolV1.Capability.USAGE_STATS,
            ProtocolV1.Capability.UI, ProtocolV1.Capability.UI_LIST, ProtocolV1.Capability.AGENTS,
            ProtocolV1.Capability.WORKSPACE, ProtocolV1.Capability.SESSION_ADMIN, ProtocolV1.Capability.JOBS,
        )) {
            assertTrue("client declares " + cap, cap in ProtocolV1.clientCapabilities)
        }

        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.ATTACHMENT_PATH))
            h.store.open("s1")
            h.settle()
            h.bridge.clearCalls()

            h.store.requestToolImage("browser-view:screenshot/abc.png")
            h.settle()
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.SESSION_ATTACHMENT_PATH).size)
            assertTrue(h.store.toolImagePresentation("browser-view:screenshot/abc.png") is ToolImagePresentation.Chip)
        } finally {
            h.close()
        }
    }

    @Test fun slashCommandRoutingMatchedUnmatchedUnavailableAndFailure() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.COMMANDS))
            h.store.open("s1")
            h.settle()
            h.bridge.clearCalls()

            h.bridge.enqueue(ProtocolV1.Method.SESSION_COMMAND, buildJsonObject { put("matched", true) })
            assertTrue(h.store.send("/compact "))
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_COMMAND).size)
            assertEquals("/compact", h.bridge.callsTo(ProtocolV1.Method.SESSION_COMMAND).single().payload.string("line"))
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)

            h.bridge.enqueue(ProtocolV1.Method.SESSION_COMMAND, buildJsonObject { put("matched", false) })
            assertTrue(h.store.send("/my-skill explain"))
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            val skillPrompt = h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).single().payload
            assertEquals("/my-skill explain", skillPrompt.string("text"))
            assertNotNull(skillPrompt.string("requestId"))
            assertNull(skillPrompt["attachments"])

            h.bridge.refuse(ProtocolV1.Method.SESSION_COMMAND, ProtocolV1.Code.COMMANDS_UNAVAILABLE, "no commands endpoint")
            assertTrue(h.store.send("/custom"))
            assertFalse(h.store.state.value.commandsAvailable)
            assertEquals(3, h.bridge.callsTo(ProtocolV1.Method.SESSION_COMMAND).size)
            assertEquals(2, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)

            assertTrue(h.store.send("/another"))
            assertEquals(3, h.bridge.callsTo(ProtocolV1.Method.SESSION_COMMAND).size)
            assertEquals(3, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
        } finally {
            h.close()
        }

        val h2 = StoreHarness(this)
        try {
            h2.goLive(true, setOf(ProtocolV1.Capability.COMMANDS))
            h2.store.open("s1")
            h2.settle()
            h2.bridge.refuse(ProtocolV1.Method.SESSION_COMMAND, "internal", "command crashed")
            assertFalse(h2.store.send("/broken"))
            assertEquals(1, h2.bridge.callsTo(ProtocolV1.Method.SESSION_COMMAND).size)
            assertEquals(0, h2.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertTrue(h2.store.state.value.composerError!!.contains("session.command"))
            assertTrue(h2.store.state.value.composerError!!.contains("internal"))
        } finally {
            h2.close()
        }
    }

    @Test fun oversizedSealedPromptKeepsImagesAndReportsOnceWithoutBreakingPairing() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()
            h.store.addAttachment(DraftAttachment(mediaType = "image/png", data = byteArrayOf(1, 2, 3)))
            h.bridge.refuse(ProtocolV1.Method.SESSION_PROMPT, ProtocolV1.Code.FRAME_TOO_LARGE)
            assertFalse(h.store.send("review"))
            val state = h.store.state.value
            assertTrue(state.isLiveAndPaired)
            assertEquals(1, state.pendingAttachments.size)
            assertTrue(state.transcript.none { it.text == "review" })
            assertEquals(SessionStrings.ATTACHMENT_FRAME_TOO_LARGE, state.composerError)
            assertNull(state.errorMessage)
        } finally { h.close() }
    }

    @Test fun promptFailureRollsBackOptimisticRowCancelsEchoAndKeepsDraftAttachments() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()

            val png = byteArrayOf(1, 2, 3, 4)
            h.store.addAttachment(DraftAttachment(mediaType = "image/png", data = png, name = "pixel.png"))
            assertEquals(1, h.store.state.value.pendingAttachments.size)

            h.bridge.refuse(ProtocolV1.Method.SESSION_PROMPT, ProtocolV1.Code.INVALID_ARGS, "bad attachment")
            assertFalse(h.store.send("please look"))
            h.settle()

            assertTrue(h.store.state.value.transcript.none { it.kind == TranscriptItem.Kind.USER && it.text == "please look" })
            assertEquals(1, h.store.state.value.pendingAttachments.size)
            assertTrue(h.store.state.value.composerError!!.contains("invalid-args"))
            assertTrue(h.store.state.value.errorMessage!!.contains("session.prompt"))
            val req = h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).single().payload
            assertNotNull(req.string("requestId"))
            val att = req.array("attachments")!!.single() as JsonObject
            assertEquals("image/png", att.string("mediaType"))
            val b64 = att.string("data")!!
            assertFalse(b64.startsWith("data:"))
            assertTrue(png.contentEquals(Base64.getDecoder().decode(b64)))

            h.bridge.emitEvent(9L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("messageId", "m-late"); put("text", "please look")
            })
            h.settle()
            assertEquals(1, h.store.state.value.transcript.count { it.text == "please look" })
        } finally {
            h.close()
        }
    }

    @Test fun turnEndClearsOnlyTheOwningRunEvenWhenTheRosterStillSaysRunning() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()
            h.bridge.enqueue(ProtocolV1.Method.SESSION_LIST, buildJsonObject {
                put("mode", "reset"); put("token", "")
                put("sessions", JsonArray(listOf("s1", "other").map { id -> buildJsonObject {
                    put("id", id); put("title", id); put("updatedAt", 10); put("agentRunning", true)
                } }))
            })
            h.store.refreshSessions()
            assertTrue(h.store.state.value.sessionRun().isRunning("s1"))
            h.bridge.emitEvent(1, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "text"); put("text", "final")
            })
            h.bridge.emitEvent(2, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "turn-end"); put("reason", "end_turn")
            })
            h.settle()
            val state = h.store.state.value
            assertEquals("final", state.transcript.last().text)
            assertFalse(state.transcript.last().streaming)
            assertFalse(state.sessionRun().isRunning("s1"))
            assertTrue(state.sessionRun().isRunning("other"))
        } finally {
            h.close()
        }
    }

    @Test fun midTurnSteerLandsBetweenAnswerParts() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("start"))
            h.settle()

            suspend fun assistantText(seq: Long, text: String) {
                h.bridge.emitEvent(seq, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                    put("sessionId", "s1"); put("kind", "text"); put("text", text)
                })
            }
            assistantText(1L, "before steer.")
            h.settle()
            assertTrue(h.store.send("change course"))
            h.settle()
            assertEquals(listOf("change course"), h.store.state.value.queuedBehindTurn.map { it.text })

            h.bridge.emitEvent(2L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("messageId", "m-steer"); put("text", "change course")
            })
            h.settle()
            assertTrue(h.store.state.value.queuedBehindTurn.isEmpty())
            assertEquals(
                listOf("start", "before steer.", "change course"),
                h.store.state.value.transcript.filter { it.text.isNotEmpty() }.map { it.text },
            )

            assistantText(3L, "after steer.")
            h.settle()
            assertEquals(
                listOf("start", "before steer.", "change course", "after steer."),
                h.store.state.value.transcript.filter { it.text.isNotEmpty() }.map { it.text },
            )
            assertTrue(h.store.send("later"))
            h.settle()
            assertEquals(listOf("later"), h.store.state.value.queuedBehindTurn.map { it.text })
            h.bridge.emitEvent(4L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "turn-end"); put("reason", "end_turn")
            })
            h.settle()
            assertEquals(1, h.store.state.value.transcript.count { it.text == "change course" })
            assertTrue(h.store.state.value.queuedBehindTurn.isEmpty())
            assertEquals(
                listOf("start", "before steer.", "change course", "after steer.", "later"),
                h.store.state.value.transcript.filter { it.text.isNotEmpty() }.map { it.text },
            )
            assertTrue(h.store.state.value.turnRunning)
        } finally {
            h.close()
        }
    }

    @Test fun offlineOutboxPersistsRetriesWithSameRequestIdAndSurvivesRestart() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.bridge.calls.isEmpty())

            assertTrue(h.store.send("first offline"))
            assertTrue(h.store.send("second offline"))
            assertEquals(2, h.store.state.value.outbox.size)
            val first = h.store.state.value.outbox[0]
            val second = h.store.state.value.outbox[1]
            assertNotEquals(first.requestId, second.requestId)
            assertNull(first.failure)
            assertEquals(2, h.cache.loadPendingOutbox().size)
            assertTrue(h.store.state.value.transcript.any { it.text == "first offline" && it.delivery == TranscriptItem.Delivery.QUEUED })

            val restarted = StoreHarness(this, cache = h.cache, kv = h.kv)
            try {
                restarted.store.open("s1")
                restarted.settle()
                assertEquals(2, restarted.store.state.value.outbox.size)
                assertEquals(first.requestId, restarted.store.state.value.outbox[0].requestId)
                assertTrue(restarted.store.state.value.transcript.any { it.text == "second offline" && it.delivery == TranscriptItem.Delivery.QUEUED })
            } finally {
                restarted.close()
            }

            h.bridge.enqueueError(ProtocolV1.Method.SESSION_PROMPT, BridgeRequestFailure.NotConnected)
            h.goLive(true, emptySet())
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertEquals(2, h.store.state.value.outbox.size)
            assertNull(h.store.state.value.outbox[0].failure)

            // Automatic pump kick inside not_sent cooldown must not immediately retry the head.
            h.store.launchOutboxPump()
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertEquals(2, h.store.state.value.outbox.size)

            // Once not_sent backoff expires, queued prompts pump with the original requestIds.
            h.clockMs += 2_001L
            h.store.launchOutboxPump()
            h.settle()
            assertTrue(h.store.state.value.outbox.isEmpty())
            assertTrue(h.cache.loadPendingOutbox().isEmpty())
            val rids = h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).map { it.payload.string("requestId") }
            assertEquals(listOf(first.requestId, first.requestId, second.requestId), rids)
            assertFalse(h.store.state.value.transcript.any { it.delivery != null })
        } finally {
            h.close()
        }
    }

    @Test fun outboxNotSentGateRejectionStaysQueuedAndSurvivesReconnect() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("retry me once transport accepts"))
            h.bridge.enqueueError(ProtocolV1.Method.SESSION_PROMPT, BridgeRequestFailure.NotSent("session.prompt", "writer gate closed"))
            h.goLive(true, emptySet())
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertEquals(1, h.store.state.value.outbox.size)
            assertNull(h.store.state.value.outbox[0].failure)
            assertTrue(h.store.state.value.transcript.any { it.text == "retry me once transport accepts" && it.delivery == TranscriptItem.Delivery.QUEUED })

            h.bridge.linkFlow.value = LinkState.Retrying(1, 10L, "drop")
            h.settle()
            h.clockMs += 2_001L
            h.goLive(true, emptySet())
            h.store.launchOutboxPump()
            h.settle()
            assertTrue(h.store.state.value.outbox.isEmpty())
            val calls = h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT)
            assertEquals(2, calls.size)
            assertEquals(1, calls.map { it.payload.string("requestId") }.distinct().size)
        } finally {
            h.close()
        }
    }

    @Test fun outboxPostSendTimeoutDisconnectedAndIoFailureSettleUnknownAndNeverAutoResend() = runTest {
        val failures = listOf(
            BridgeRequestFailure.Timeout("session.prompt"),
            BridgeRequestFailure.Disconnected("session.prompt"),
            java.io.IOException("connection reset while writing"),
        )
        for (failure in failures) {
            val h = StoreHarness(this)
            try {
                h.store.open("s1")
                h.settle()
                val text = "unknown outcome " + failure.javaClass.simpleName
                assertTrue(h.store.send(text))
                val entryId = h.store.state.value.outbox.single().id
                h.bridge.enqueueError(ProtocolV1.Method.SESSION_PROMPT, failure)
                h.goLive(true, emptySet())
                h.settle()

                assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
                val settled = h.store.state.value.outbox.single()
                assertNotNull(settled.failure)
                assertEquals(SessionStrings.QUEUED_MESSAGE_UNKNOWN, h.store.state.value.composerError)
                assertEquals(entryId, settled.id)
                assertEquals(1, h.cache.loadPendingOutbox().size)
                assertNotNull(h.cache.loadPendingOutbox().single().failure)
                assertTrue(h.store.state.value.transcript.any { it.text == text && it.delivery == TranscriptItem.Delivery.FAILED })

                h.bridge.linkFlow.value = LinkState.Retrying(1, 10L, "dropped")
                h.settle()
                h.goLive(true, emptySet())
                h.store.launchOutboxPump(bypassCooldown = true)
                h.store.flushOutbox()
                h.settle()
                assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
                assertEquals(1, h.store.state.value.outbox.size)

                // Only an explicit per-entry user retry may resend after an unknown outcome.
                h.store.retryOutboxEntry(entryId)
                h.settle()
                assertTrue(h.store.state.value.outbox.isEmpty())
                assertEquals(2, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            } finally {
                h.close()
            }
        }
    }

    @Test fun outboxPromptCancelledAfterDispatchSettlesUnknownAndNeverAutoResends() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("cancel during prompt"))
            val entryId = h.store.state.value.outbox.single().id
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_PROMPT) {
                    h.bridge.linkFlow.value = LinkState.Closed
                    throw kotlinx.coroutines.CancellationException("link closed")
                }
            }
            h.goLive(true, emptySet())
            h.settle()

            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertNotNull(h.store.state.value.outbox.singleOrNull()?.failure)
            assertNotNull(h.cache.loadPendingOutbox().singleOrNull()?.failure)

            h.bridge.beforeRespond = null
            h.goLive(true, emptySet())
            h.store.flushOutbox()
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertEquals(1, h.store.state.value.outbox.size)
            assertEquals(entryId, h.store.state.value.outbox.single().id)
        } finally {
            h.close()
        }
    }

    @Test fun offlineSlashRefusedAndPermanentOutboxFailureStopsQueueUntilDiscard() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertFalse(h.store.send("/compact"))
            assertTrue(h.store.state.value.outbox.isEmpty())
            assertEquals(SessionStrings.SLASH_NEEDS_CONNECTION, h.store.state.value.composerError)

            assertTrue(h.store.send("good offline"))
            assertTrue(h.store.send("blocked behind head"))
            h.bridge.refuse(ProtocolV1.Method.SESSION_PROMPT, ProtocolV1.Code.INVALID_ARGS, "rejected permanently")
            h.goLive(true, emptySet())
            h.settle()

            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertEquals(2, h.store.state.value.outbox.size)
            val failedHead = h.store.state.value.outbox[0]
            assertNotNull(failedHead.failure)
            assertNotNull(h.cache.loadPendingOutbox().firstOrNull { it.id == failedHead.id && it.failure != null })
            assertTrue(h.store.state.value.transcript.any { it.text == "good offline" && it.delivery == TranscriptItem.Delivery.FAILED })

            h.store.discardOutboxEntry(failedHead.id)
            h.settle()
            assertTrue(h.store.state.value.outbox.isEmpty())
            assertEquals(2, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
            assertEquals("blocked behind head", h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT)[1].payload.string("text"))
        } finally {
            h.close()
        }
    }

    @Test fun approvalResolveRetiresOnSuccessAndUnknownOnlyKeepsOnOtherErrors() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()

            fun approval(id: String) = buildJsonObject {
                put("sessionId", "s1"); put("id", id); put("summary", "Run tool?"); put("toolName", "bash")
            }
            h.bridge.emitEvent(1L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a-ok"))
            h.settle()
            assertTrue(h.store.resolveApproval(ApprovalPrompt.ALLOWED_ONCE))
            h.store.flushCacheWrites()
            assertTrue(h.store.state.value.approvals.isEmpty())
            assertTrue(h.cache.loadPendingApprovals().isEmpty())
            val okCall = h.bridge.callsTo(ProtocolV1.Method.APPROVAL_RESOLVE).last().payload
            assertEquals("a-ok", okCall.string("id"))
            assertEquals("allowed-once", okCall.string("decision"))

            h.bridge.emitEvent(2L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a-gone"))
            h.bridge.refuse(ProtocolV1.Method.APPROVAL_RESOLVE, ProtocolV1.Code.APPROVAL_UNKNOWN, "unknown")
            h.settle()
            assertFalse(h.store.resolveApproval("a-gone", ApprovalPrompt.REJECTED))
            h.store.flushCacheWrites()
            assertTrue(h.store.state.value.approvals.none { it.id == "a-gone" })
            assertTrue(h.cache.loadPendingApprovals().none { it.id == "a-gone" })

            h.bridge.emitEvent(3L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a-keep"))
            h.bridge.enqueueError(ProtocolV1.Method.APPROVAL_RESOLVE, BridgeRequestFailure.Timeout("approval.resolve"))
            h.settle()
            assertFalse(h.store.resolveApproval("a-keep", ApprovalPrompt.REJECTED))
            assertTrue(h.store.state.value.approvals.any { it.id == "a-keep" })

            h.bridge.refuse(ProtocolV1.Method.APPROVAL_RESOLVE, ProtocolV1.Code.INVALID_ARGS, "bad decision")
            assertFalse(h.store.resolveApproval("a-keep", "bogus-decision"))
            assertTrue(h.store.state.value.approvals.any { it.id == "a-keep" })
            h.store.flushCacheWrites()
            assertTrue(h.cache.loadPendingApprovals().any { it.id == "a-keep" })
        } finally {
            h.close()
        }
    }

    @Test fun questionAnswerHideAndReopenSemantics() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.QUESTIONS))
            h.store.open("s1")
            h.settle()

            val q = dev.dsh.whale.session.model.QuestionRequest("s1", "call-q1", "open", listOf(dev.dsh.whale.session.model.RemoteQuestion("q1", "Choose")))
            val payload = buildJsonObject {
                put("sessionId", "s1"); put("callId", "call-q1"); put("state", "open")
                put("questions", JsonArray(listOf(buildJsonObject { put("id", "q1"); put("question", "Choose") })))
            }
            h.bridge.emitEvent(1L, ProtocolV1.Topic.QUESTION_REQUEST, payload)
            h.settle()
            assertEquals(1, h.store.state.value.questions.size)

            h.bridge.enqueueError(ProtocolV1.Method.QUESTION_ANSWER, BridgeRequestFailure.Timeout("question.answer"))
            assertFalse(h.store.answerQuestion(q, listOf(QuestionAnswer("q1", listOf("A")))))
            assertEquals(1, h.store.state.value.questions.size)

            h.bridge.refuse(ProtocolV1.Method.QUESTION_ANSWER, ProtocolV1.Code.QUESTION_UNKNOWN, "gone")
            assertFalse(h.store.answerQuestion(q, listOf(QuestionAnswer("q1", selected = emptyList(), custom = "other"))))
            assertEquals(0, h.store.state.value.questions.size)
            h.store.flushCacheWrites()
            assertTrue(h.cache.loadPendingQuestions().isEmpty())

            val wire = Questions.answerRequest("s1", "c", listOf(QuestionAnswer("q1", emptyList(), "custom text"), QuestionAnswer("q2")))
            val arr = wire.array("answers")!!
            assertEquals("custom text", (arr[0] as JsonObject).string("custom"))
            assertNull((arr[1] as JsonObject)["custom"])
            assertEquals(0, (arr[1] as JsonObject).array("selected")!!.size)

            h.bridge.emitEvent(2L, ProtocolV1.Topic.QUESTION_REQUEST, payload)
            h.settle()
            h.bridge.clearCalls()
            assertTrue(h.store.hideQuestion("s1/call-q1"))
            assertTrue(h.bridge.calls.isEmpty())
            assertEquals(1, h.store.reopenHiddenQuestions("s1", callId = "call-q1"))
            assertFalse(h.store.isQuestionHidden(q))
            assertTrue(h.store.answerQuestion("s1", "call-q1", listOf(QuestionAnswer("q1", listOf("Yes")))))
            assertEquals(0, h.store.state.value.questions.size)
            h.store.flushCacheWrites()
            assertTrue(h.cache.loadPendingQuestions().isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun uiEventPayloadLimitAndSettledRefusals() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.UI))
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.sendUIEvent("s1", "ui-card-1", "choose", buildJsonObject { put("id", "a") }))
            val req = h.bridge.callsTo(ProtocolV1.Method.UI_EVENT).single().payload
            assertEquals("s1", req.string("sessionId"))
            assertEquals("ui-card-1", req.string("callId"))
            assertEquals("choose", req.obj("event")!!.string("type"))

            val huge = JsonPrimitive("x".repeat(9_000))
            assertFalse(h.store.sendUIEvent("s1", "ui-card-1", "choose", huge))
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.UI_EVENT).size)
            assertEquals(SessionStrings.UI_EVENT_PAYLOAD_TOO_LARGE, h.store.state.value.composerError)

            val openCard = buildJsonObject {
                put("sessionId", "s1"); put("callId", "ui-card-1"); put("state", "open"); put("html", "<!doctype html><p>x</p>")
            }
            h.bridge.emitEvent(5L, ProtocolV1.Topic.UI_REQUEST, openCard)
            h.settle()
            assertNotNull(h.store.uiSurface("s1", "ui-card-1"))
            h.bridge.refuse(ProtocolV1.Method.UI_EVENT, ProtocolV1.Code.UI_SETTLED, "already settled")
            assertFalse(h.store.sendUIEvent("s1", "ui-card-1", "choose"))
            assertNull(h.store.uiSurface("s1", "ui-card-1"))
        } finally {
            h.close()
        }
    }

    @Test fun temporaryReadErrorsAreNotUnsupportedAndJobsResubscribeAfterReconnection() = runTest {
        val h = StoreHarness(this)
        val permissions = ProtocolV1.Method.SESSION_PERMISSIONS
        val models = ProtocolV1.Method.SESSION_MODELS
        val jobs = ProtocolV1.Method.JOBS_LIST
        val caps = setOf(ProtocolV1.Capability.JOBS)
        try {
            h.bridge.defaultResponder = { method, _ -> when (method) {
                permissions -> permBody("read-only")
                models -> modelBody()
                jobs -> buildJsonObject { put("scope", "unowned"); put("jobs", JsonArray(emptyList())) }
                else -> null
            } }
            h.goLive(caps = caps)
            h.store.open("s1")
            h.store.loadJobs(JobScope.UNOWNED)
            repeat(2) {
                h.bridge.enqueueError(permissions, BridgeRequestFailure.Timeout(permissions))
                h.bridge.enqueueError(models, BridgeRequestFailure.Transport("temporary network failure"))
            }
            h.store.loadComposerControls()
            assertEquals(ComposerSupport.Supported, h.store.state.value.permissionSupport)
            assertEquals(ComposerSupport.Supported, h.store.state.value.modelSupport)
            assertNotNull(h.store.state.value.models)
            h.bridge.linkFlow.value = LinkState.Connecting
            h.bridge.capsFlow.value = emptySet()
            h.settle()
            h.bridge.clearCalls()
            h.store.loadPermissions()
            h.store.loadModels()
            h.store.loadJobs(JobScope.UNOWNED)
            assertTrue(h.bridge.calls.isEmpty())
            assertFalse(h.store.state.value.jobs.availability.isUnavailable)
            h.goLive(caps = caps)
            assertEquals(1, h.bridge.callsTo(jobs).size)
            assertEquals(JobScope.UNOWNED, h.store.state.value.jobs.scope)
            assertEquals(JobsAvailability.Available, h.store.state.value.jobs.availability)
            assertEquals(1, h.bridge.callsTo(permissions).size)
            assertEquals(1, h.bridge.callsTo(models).size)
            h.bridge.refuse(models, ProtocolV1.Code.UNKNOWN_METHOD)
            h.store.loadModels()
            assertTrue(h.store.state.value.modelSupport.isRefused)
            assertEquals(2, h.bridge.callsTo(models).size)
        } finally { h.close() }
    }

    @Test fun permissionsModelsEffortOptimismRollbackAndIndependentEffortLatch() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_PERMISSIONS, permBody("read-only"))
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low"))
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()
            assertEquals(ComposerSupport.Supported, h.store.state.value.permissionSupport)
            assertEquals(ComposerSupport.Supported, h.store.state.value.modelSupport)

            var sawOptimistic = false
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SET_PERMISSION) {
                    sawOptimistic = h.store.state.value.permissions?.current?.id == "full-access"
                }
            }
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SET_PERMISSION, buildJsonObject {
                put("ok", true); put("current", buildJsonObject { put("id", "full-access"); put("name", "Full access") })
            })
            assertTrue(h.store.setPermission("full-access"))
            assertTrue(sawOptimistic)
            assertEquals("full-access", h.store.state.value.permissions!!.current.id)
            h.bridge.beforeRespond = null

            h.bridge.refuse(ProtocolV1.Method.SESSION_SET_PERMISSION, ProtocolV1.Code.INVALID_ARGS, "not in options")
            assertFalse(h.store.setPermission("read-only"))
            assertEquals("full-access", h.store.state.value.permissions!!.current.id)
            assertNotNull(h.store.state.value.composerError)

            h.bridge.enqueue(ProtocolV1.Method.SESSION_SET_MODEL, buildJsonObject {
                put("ok", true)
                put("current", buildJsonObject { put("provider", "p1"); put("model", "m2"); put("reasoningEffort", "high") })
            })
            assertTrue(h.store.setModel("p1", "m2", null))
            val setModelPayload = h.bridge.callsTo(ProtocolV1.Method.SESSION_SET_MODEL).last().payload
            assertEquals("high", setModelPayload.string("effort"))
            assertEquals("m2", h.store.state.value.models!!.current.model)

            h.bridge.refuse("session.setEffort", ProtocolV1.Code.UNKNOWN_METHOD, "no effort table")
            assertFalse(h.store.setEffort("p1", "m2", "low"))
            assertTrue(h.store.state.value.effortSaveSupport.isRefused)
            assertEquals(ComposerSupport.Supported, h.store.state.value.modelSupport)
            assertFalse(h.store.setEffort("p1", "m2", "low"))
            assertEquals(1, h.bridge.callsTo("session.setEffort").size)

            h.bridge.enqueue(ProtocolV1.Method.SESSION_SET_MODEL, buildJsonObject {
                put("ok", true)
                put("current", buildJsonObject { put("provider", "p1"); put("model", "m1"); put("reasoningEffort", "low") })
            })
            assertTrue(h.store.setModel("p1", "m1", "low"))
        } finally {
            h.close()
        }
    }

    @Test fun setEffortNonUnknownFailureReReadsHostTableBecausePreferenceMayAlreadyBeSaved() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low", preferredM1 = null))
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()
            assertNull(h.store.state.value.models!!.choice("p1", "m1")!!.preferredEffort)

            h.bridge.refuse("session.setEffort", "session/model-unavailable", "selectModel failed")
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low", preferredM1 = "max"))
            assertFalse(h.store.setEffort("p1", "m1", "max"))
            assertEquals("max", h.store.state.value.models!!.choice("p1", "m1")!!.preferredEffort)
            assertTrue(h.store.state.value.composerError!!.contains("session.setEffort"))
            assertEquals(2, h.bridge.callsTo(ProtocolV1.Method.SESSION_MODELS).size)
        } finally {
            h.close()
        }
    }

    @Test fun usageReadsAreCapabilityGatedDeferOwedBalanceAndNeverMixWindowKinds() = runTest {
        val h = StoreHarness(this)
        try {
            // Malformed models answer on open leaves models == null so balance provider is unknown at first.
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, buildJsonObject {})
            h.bridge.enqueue(ProtocolV1.Method.USAGE_SESSION, buildJsonObject { put("modelContextWindow", 1_000_000) })
            h.bridge.enqueue(ProtocolV1.Method.USAGE_BALANCE, buildJsonObject {
                put("provider", "deepseek"); put("currency", "CNY"); put("total", 3.5); put("toppedUp", 3.0); put("granted", 0.5)
            })
            h.goLive(true, setOf(ProtocolV1.Capability.USAGE))
            h.store.open("s1")
            h.settle()
            assertNull(h.store.state.value.models)

            h.store.loadUsageDetail("s1")
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.USAGE_SESSION).size)
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.USAGE_BALANCE).size) // owed, not guessed
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.USAGE_STATS).size)

            // Fold a usage delta so card has context tokens, then land models -> owed balance read paid with route id.
            h.bridge.emitEvent(5L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "usage")
                put("usage", buildJsonObject { put("inputTokens", 100); put("outputTokens", 40) })
                put("turn", 1); put("step", 1)
            })
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low", provider = "deepseek"))
            h.store.loadModels()
            h.settle()
            assertNotNull(h.store.state.value.models)
            h.settle()
            assertEquals("deepseek", h.bridge.callsTo(ProtocolV1.Method.USAGE_BALANCE).single().payload.string("provider"))
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.USAGE_STATS).size)
            val card = h.store.usageCard()
            assertNotNull(card.context)
            assertTrue(card.context!!.windowIsDeclared)
            assertTrue(card.context!!.percentText!!.endsWith("(model)"))
            assertEquals("¥3.50", card.balance!!.totalText)
            assertNull(card.trend)

            // Measured contextWindow always wins over declared modelContextWindow.
            h.bridge.enqueue(ProtocolV1.Method.USAGE_SESSION, buildJsonObject {
                put("contextWindow", 200_000); put("modelContextWindow", 1_000_000)
            })
            h.store.loadUsageDetail("s1")
            h.settle()
            assertFalse(h.store.usageCard().context!!.windowIsDeclared)
        } finally {
            h.close()
        }

        val h2 = StoreHarness(this)
        try {
            h2.bridge.enqueue(ProtocolV1.Method.USAGE_STATS, buildJsonObject { put("unsupported", "no-usage-plugin") })
            h2.goLive(true, setOf(ProtocolV1.Capability.USAGE_STATS))
            h2.store.open("s1")
            h2.settle()
            h2.store.loadUsageDetail("s1")
            h2.settle()
            assertNull(h2.store.state.value.usageStats)
            assertNull(h2.store.state.value.errorMessage)
            assertEquals(0, h2.bridge.callsTo(ProtocolV1.Method.USAGE_SESSION).size)
            assertEquals(0, h2.bridge.callsTo(ProtocolV1.Method.USAGE_BALANCE).size)
        } finally {
            h2.close()
        }
    }

    @Test fun nonOfficialProviderNeverRequestsBalance() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low"))
            h.goLive(true, setOf(ProtocolV1.Capability.USAGE))
            h.store.open("s1")
            h.settle()
            assertEquals("p1", h.store.state.value.models!!.current.provider)
            h.bridge.clearCalls()

            h.bridge.enqueue(ProtocolV1.Method.USAGE_SESSION, buildJsonObject { put("modelContextWindow", 200_000) })
            h.store.loadUsageDetail("s1")
            h.settle()

            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.USAGE_SESSION).size)
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.USAGE_BALANCE).size)
            assertNull(h.store.state.value.usageBalance)
            assertNotNull(h.store.state.value.usageContext)
        } finally {
            h.close()
        }
    }

    @Test fun nonOfficialOwedBalanceIsDroppedWhenCatalogLands() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, buildJsonObject {})
            h.goLive(true, setOf(ProtocolV1.Capability.USAGE))
            h.store.open("s1")
            h.settle()
            assertNull(h.store.state.value.models)

            h.bridge.enqueue(ProtocolV1.Method.USAGE_SESSION, buildJsonObject { put("modelContextWindow", 200_000) })
            h.store.loadUsageDetail("s1")
            h.settle()
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.USAGE_BALANCE).size)
            h.bridge.clearCalls()

            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low"))
            h.store.loadModels()
            h.settle()

            assertEquals("p1", h.store.state.value.models!!.current.provider)
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.USAGE_BALANCE).size)
            assertNull(h.store.state.value.usageBalance)
        } finally {
            h.close()
        }
    }

    @Test fun adminCreateAndWorkspaceWritesFollowSpec255Refreshes() = runTest {
        val h = StoreHarness(this)
        try {
            val caps = setOf(
                ProtocolV1.Capability.AGENTS, ProtocolV1.Capability.WORKSPACE,
                ProtocolV1.Capability.SESSION_ADMIN, ProtocolV1.Capability.FORK,
            )
            h.bridge.enqueue(ProtocolV1.Method.SESSION_CREATE, buildJsonObject { put("sessionId", "new-sess-1") })
            h.goLive(true, caps)
            h.store.open("s1")
            h.settle()

            val created = h.store.createSession(workspaceId = "w1", cwd = "/should/not/win", presetId = "liangshen")
            assertEquals("new-sess-1", created.sessionId)
            val createPayload = h.bridge.callsTo(ProtocolV1.Method.SESSION_CREATE).single().payload
            assertEquals("w1", createPayload.string("workspaceId"))
            assertNull(createPayload["cwd"])
            assertNull(createPayload["request"])
            assertEquals("liangshen", createPayload.string("agentPreset"))

            h.bridge.enqueue(ProtocolV1.Method.SESSION_CREATE, buildJsonObject { put("sessionId", "new-sess-2") })
            assertEquals("new-sess-2", h.store.createSession(cwd = "/code/other").sessionId)
            assertEquals("/code/other", h.bridge.callsTo(ProtocolV1.Method.SESSION_CREATE)[1].payload.string("cwd"))

            h.bridge.enqueue(ProtocolV1.Method.SESSION_RENAME, buildJsonObject { put("title", "Renamed title"); put("seq", 5) })
            assertTrue(h.store.renameSession("s1", "  Renamed title  ").isDone)
            assertEquals("Renamed title", h.store.state.value.titles["s1"])

            h.bridge.clearCalls()
            h.bridge.enqueue(ProtocolV1.Method.WORKSPACE_LIST, buildJsonObject {
                put("workspaces", JsonArray(emptyList()))
                put("archivedSessionIds", JsonArray(emptyList()))
                put("pinnedSessionIds", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("s1"), kotlinx.serialization.json.JsonPrimitive("s2"))))
            })
            assertTrue(h.store.pinSession("s2").isDone)
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_PIN).size)
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.WORKSPACE_LIST).size)
            assertEquals(listOf("s1", "s2"), h.store.state.value.workspaces!!.pinnedSessionIDs)

            h.bridge.refuse(ProtocolV1.Method.SESSION_ARCHIVE, "workspace/session-active", "session is running")
            val refused = h.store.archiveSession("s1", stopActivity = false)
            assertNotNull(refused.report)
            assertTrue(refused.report!!.contains("workspace/session-active"))
            val archP = h.bridge.callsTo(ProtocolV1.Method.SESSION_ARCHIVE).single().payload
            assertNull(archP["stopActivity"])

            h.bridge.clearCalls()
            assertTrue(h.store.archiveSession("s1", stopActivity = true).isDone)
            assertEquals(true, h.bridge.callsTo(ProtocolV1.Method.SESSION_ARCHIVE).single().payload.bool("stopActivity"))
            assertTrue(h.store.state.value.sessions.none { it.id == "s1" })

            assertTrue(h.store.unarchiveSession("s1").isDone)
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_UNARCHIVE).size)
        } finally {
            h.close()
        }
    }

    @Test fun forkWritesLocalLedgerBeforeOpeningChildAndOmitsNullAtSeq() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.FORK))
            h.store.open("parent-1")
            h.settle()
            h.bridge.clearCalls()

            var ledgerPersistedBeforeChildSnapshot = false
            h.bridge.beforeRespond = { method, payload ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT && payload.string("sessionId") == "child-1") {
                    val stored = TopicThreadLedger.decode(h.kv.getString(SessionStore.TOPIC_THREADS_KV_KEY))
                    ledgerPersistedBeforeChildSnapshot = stored.thread("child-1") != null
                }
            }
            h.bridge.enqueue(ProtocolV1.Method.SESSION_FORK, buildJsonObject { put("sessionId", "child-1") })
            val outcome = h.store.forkSession("parent-1", atSeq = null, summary = "Topic thread", openChild = true)
            assertTrue(outcome is SessionForkOutcome.Forked)
            h.settle()
            assertTrue(ledgerPersistedBeforeChildSnapshot)
            val forkReq = h.bridge.callsTo(ProtocolV1.Method.SESSION_FORK).single().payload
            assertEquals("parent-1", forkReq.string("sessionId"))
            assertFalse("atSeq key must be omitted when null", "atSeq" in forkReq)
            assertEquals("parent-1", h.store.state.value.topicThreads.thread("child-1")!!.parentSessionId)
            assertEquals("child-1", h.store.state.value.selectedSessionId)

            h.bridge.beforeRespond = null
            h.bridge.enqueue(ProtocolV1.Method.SESSION_FORK, buildJsonObject { put("sessionId", "child-2") })
            h.store.forkSession("parent-1", atSeq = 42L)
            val atSeqVal = (h.bridge.callsTo(ProtocolV1.Method.SESSION_FORK).last().payload["atSeq"] as JsonPrimitive).content.toLong()
            assertEquals(42L, atSeqVal)

            val before = h.store.state.value.topicThreads.threads.size
            h.bridge.refuse(ProtocolV1.Method.SESSION_FORK, "session/fork-denied", "host says cannot fork")
            val failed = h.store.forkSession("parent-1")
            assertTrue(failed is SessionForkOutcome.NotForked)
            assertNotNull(failed.report)
            assertTrue(failed.report!!.contains("session/fork-denied") && failed.report!!.contains("host says cannot fork"))
            assertEquals(before, h.store.state.value.topicThreads.threads.size)
        } finally {
            h.close()
        }
    }

    @Test fun jobsScopesSubscribeAndChangedOnlyAppliesToRequestedScopes() = runTest {
        val h = StoreHarness(this)
        try {
            fun box(session: String?, jobsJson: JsonArray): JsonObject = buildJsonObject {
                session?.let { put("sessionId", it) }
                put("scope", if (session != null) "session" else "unowned")
                put("jobs", jobsJson)
            }
            fun job(id: String, status: String) = buildJsonObject {
                put("id", id); put("kind", "bash"); put("status", status); put("label", "job " + id)
            }

            h.goLive(true, setOf(ProtocolV1.Capability.JOBS))
            h.store.open("s1")
            h.settle()

            h.bridge.enqueue(ProtocolV1.Method.JOBS_LIST, box("s1", JsonArray(listOf(job("j1", "running")))))
            h.store.loadJobs(JobScope.SESSION, "s1")
            h.settle()
            assertEquals("running", h.store.state.value.jobs.jobs.single().status.word)
            assertEquals(1, h.store.state.value.jobs.activeCount)

            h.bridge.emitEvent(5L, ProtocolV1.Topic.JOBS_CHANGED, box("unrelated-session", JsonArray(listOf(job("jX", "running")))))
            h.settle()
            assertEquals(listOf("j1"), h.store.state.value.jobs.jobs.map { it.id })

            h.bridge.enqueue(ProtocolV1.Method.JOBS_LIST, box(null, JsonArray(listOf(job("jU", "completed")))))
            h.store.loadJobs(JobScope.UNOWNED)
            h.settle()
            assertEquals("unowned", h.store.state.value.jobs.scope.wire)
            assertEquals(listOf("jU"), h.store.state.value.jobs.jobs.map { it.id })
            h.bridge.emitEvent(6L, ProtocolV1.Topic.JOBS_CHANGED, box("s1", JsonArray(listOf(job("j2", "running")))))
            h.settle()
            assertEquals(listOf("jU"), h.store.state.value.jobs.jobs.map { it.id })

            h.bridge.refuse(ProtocolV1.Method.JOBS_LIST, ProtocolV1.Code.JOBS_UNAVAILABLE, "no jobs plugin")
            h.store.loadJobs(JobScope.UNOWNED)
            assertEquals(JobsAvailability.Unavailable(ProtocolV1.Code.JOBS_UNAVAILABLE), h.store.state.value.jobs.availability)
            assertNull(h.store.state.value.jobs.errorMessage)
        } finally {
            h.close()
        }
    }

    @Test fun oldSessionAndWrongIdCannotPopulateOrPoisonCurrentAttachmentCache() = runTest {
        val h = StoreHarness(this)
        val gate = CompletableDeferred<Unit>()
        val method = ProtocolV1.Method.SESSION_ATTACHMENT
        fun reply(id: String) = buildJsonObject {
            put("attachment", buildJsonObject { put("attachmentId", id); put("mediaType", "image/png") })
            put("data", "AQID")
        }
        try {
            h.goLive()
            h.store.open("s1")
            h.bridge.beforeRespond = { m, _ -> if (m == method) gate.await() }
            h.bridge.enqueue(method, reply("photo"))
            val late = async { h.store.loadAttachment("photo") }
            h.settle()
            assertEquals(1, h.bridge.callsTo(method).size)
            h.store.open("s2")
            gate.complete(Unit)
            assertNull(late.await())
            assertNull(h.store.attachmentBytes("photo"))
            assertFalse("photo" in h.store.state.value.attachmentFailures)
            h.bridge.enqueue(method, reply("different"))
            assertNull(h.store.loadAttachment("photo"))
            assertNull(h.store.attachmentBytes("photo"))
            assertTrue("photo" in h.store.state.value.attachmentFailures)
            h.bridge.enqueue(method, reply("photo"))
            assertNotNull(h.store.retryAttachment("photo"))
        } finally {
            gate.complete(Unit)
            h.close()
        }
    }

    @Test fun attachmentsAndToolImagesFetchBase64AndMapExplicitFailures() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.ATTACHMENT_PATH))
            h.store.open("s1")
            h.settle()

            val raw = byteArrayOf(10, 20, 30)
            val b64 = Base64.getEncoder().encodeToString(raw)
            val attBlock = buildJsonObject { put("attachmentId", "att-1"); put("mediaType", "image/png"); put("bytes", 3) }
            h.bridge.enqueue(ProtocolV1.Method.SESSION_ATTACHMENT, buildJsonObject {
                put("attachment", attBlock)
                put("data", b64)
            })
            val fetched = h.store.loadAttachment("att-1")
            assertTrue(raw.contentEquals(fetched!!))
            assertTrue(raw.contentEquals(h.store.attachmentBytes("att-1")))
            val parsedReply = dev.dsh.whale.session.model.SessionAttachment.parse(
                buildJsonObject { put("attachment", attBlock); put("data", b64) },
            )!!
            assertEquals(3L, parsedReply.byteSize!!)

            h.store.loadAttachment("att-1")
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_ATTACHMENT).size)

            h.bridge.refuse(ProtocolV1.Method.SESSION_ATTACHMENT, ProtocolV1.Code.FRAME_TOO_LARGE, "too large")
            assertNull(h.store.loadAttachment("att-big"))
            assertTrue("att-big" in h.store.state.value.attachmentFailures)
            h.bridge.enqueue(ProtocolV1.Method.SESSION_ATTACHMENT, buildJsonObject {
                put("attachment", buildJsonObject { put("attachmentId", "att-big"); put("mediaType", "image/png"); put("bytes", 3) })
                put("data", b64)
            })
            assertNotNull(h.store.retryAttachment("att-big"))
            assertFalse("att-big" in h.store.state.value.attachmentFailures)

            val path = "/tmp/tool-shot.png"
            h.bridge.enqueue(ProtocolV1.Method.SESSION_ATTACHMENT_PATH, buildJsonObject {
                put("image", buildJsonObject { put("path", path); put("mediaType", "image/png"); put("bytes", 3) })
                put("data", b64)
            })
            h.store.requestToolImage(path)
            h.settle()
            assertTrue(h.store.toolImagePresentation(path) is ToolImagePresentation.Image)

            val missing = "/tmp/missing.png"
            h.bridge.refuse(ProtocolV1.Method.SESSION_ATTACHMENT_PATH, "not-found", "gone")
            h.store.requestToolImage(missing)
            h.settle()
            val failedPres = h.store.toolImagePresentation(missing)
            assertTrue(failedPres is ToolImagePresentation.Failed && failedPres.code == "not-found")
            assertEquals("The file is gone from the host", failedPres.sentence)

            val oldHost = "/tmp/old.png"
            h.bridge.refuse(ProtocolV1.Method.SESSION_ATTACHMENT_PATH, ProtocolV1.Code.UNKNOWN_METHOD, "no method")
            h.store.requestToolImage(oldHost)
            h.settle()
            assertTrue(h.store.state.value.toolImages.hostRefusedMethod)
            assertTrue(h.store.toolImagePresentation(oldHost) is ToolImagePresentation.Chip)
            val sentCount = h.bridge.callsTo(ProtocolV1.Method.SESSION_ATTACHMENT_PATH).size
            h.store.requestToolImage("/tmp/another.png")
            h.settle()
            assertEquals(sentCount, h.bridge.callsTo(ProtocolV1.Method.SESSION_ATTACHMENT_PATH).size)
        } finally {
            h.close()
        }
    }

    @Test fun pairSignsRawNonceSavesVaultAndReconnectsThenUnpairWipesCards() = runTest {
        val h = StoreHarness(this)
        try {
            val nonceRaw = ByteArray(16) { (it * 3 + 1).toByte() }
            val nonceB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceRaw)
            h.bridge.enqueue(ProtocolV1.Method.PAIR_BEGIN, buildJsonObject {
                put("nonce", nonceB64); put("expiresAt", 1_700_000_060_000L)
            })
            h.bridge.enqueue(ProtocolV1.Method.PAIR_FINISH, buildJsonObject {
                put("deviceToken", "device-secret-token"); put("deviceId", "dev-42")
            })
            h.goLive(false, emptySet())
            val vault = FakeCredentialVault()
            val signer = FakeSigner()

            assertTrue(h.store.pair("bootstrap-token-abc", vault, signer))
            assertEquals("bootstrap-token-abc", h.bridge.callsTo(ProtocolV1.Method.PAIR_BEGIN).single().payload.string("token"))
            assertTrue(nonceRaw.contentEquals(signer.lastSigned!!))
            assertNotNull(h.bridge.callsTo(ProtocolV1.Method.PAIR_FINISH).single().payload.string("signature"))
            assertEquals("device-secret-token", vault.credential!!.deviceToken)
            assertEquals("dev-42", h.store.state.value.deviceId)
            assertEquals(CredentialState.PRESENT, h.store.state.value.credentialState)
            assertTrue(h.bridge.lifecycleCalls.contains("reconnect:paired"))
            // Bridge reconnect brings a new socket whose hello now carries the device token (paired=true).
            h.bridge.linkFlow.value = dev.dsh.whale.core.LinkState.Live(true)
            h.settle()
            assertFalse(h.store.state.value.unpaired)

            h.store.unpair(vault)
            h.settle()
            assertNull(vault.credential)
            assertTrue(h.store.state.value.unpaired)
            assertEquals(CredentialState.ABSENT, h.store.state.value.credentialState)
            assertEquals("stop", h.bridge.lifecycleCalls.last())
            assertFalse(h.bridge.lifecycleCalls.contains("reconnect:unpaired"))
            assertTrue(h.store.state.value.questions.isEmpty() && h.store.state.value.approvals.isEmpty())

            h.bridge.clearCalls()
            assertFalse(h.store.pair("   ", vault, signer))
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.PAIR_BEGIN).size)
            assertEquals(SessionStrings.INVALID_PAIRING_CODE, h.store.state.value.errorMessage)
        } finally {
            h.close()
        }
    }

    @Test fun cachedTranscriptPaintsOfflineAndPersistsAcrossRestart() = runTest {
        val sharedCache = dev.dsh.whale.session.cache.InMemorySessionCache()
        val h = StoreHarness(this, cache = sharedCache)
        try {
            val snap = ProtocolV1.Method.SESSION_SNAPSHOT
            h.bridge.enqueue(snap, buildJsonObject {
                put("turns", JsonArray(listOf(buildJsonObject {
                    put("seq", 1)
                    put("entries", JsonArray(listOf(buildJsonObject {
                        put("seq", 1); put("type", "user/message"); put("time", 1_700_000_000_001L)
                        put("data", buildJsonObject { put("text", "persisted prompt") })
                    })))
                })))
                put("lastSeq", 77L); put("hasMore", false)
            })
            h.goLive(true, emptySet())
            h.store.open("cached-sess")
            h.settle()
            h.store.flushCacheWrites()
            assertEquals(1, h.store.state.value.transcript.size)
        } finally {
            h.close()
        }

        val offlineStore = StoreHarness(this, cache = sharedCache)
        try {
            offlineStore.store.open("cached-sess")
            offlineStore.settle()
            assertEquals(1, offlineStore.store.state.value.transcript.size)
            assertEquals("persisted prompt", offlineStore.store.state.value.transcript.single().text)
            assertTrue(offlineStore.bridge.calls.isEmpty())
        } finally {
            offlineStore.close()
        }
    }

    @Test fun deepLinkRoutesDriveStoreStateAndConsumeOnce() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.QUESTION_LIST))
            h.store.open("initial")
            h.settle()
            assertTrue(h.store.handleDeepLink("whale://new?workspace=w1&preset=liangshen"))
            h.settle()
            assertEquals(DeepLink.New("w1", "liangshen"), h.store.state.value.pendingDeepLink)
            assertEquals("new", h.store.consumeDeepLink()?.routeName)
            assertNull(h.store.consumeDeepLink())

            assertTrue(h.store.handleDeepLink("whale://send?draft=draft-123"))
            h.settle()
            assertEquals("draft-123", h.store.consumeShareDraftId())
            assertEquals("draft-123", (h.store.state.value.pendingDeepLink as DeepLink.Send).draft)

            assertTrue(h.store.handleDeepLink("whale://running?focus=s9"))
            h.settle()
            assertEquals(DeepLink.Running("s9"), h.store.state.value.pendingDeepLink)

            h.store.handleDeepLink(DeepLink.Session("target-sess"))
            h.settle()
            assertEquals("target-sess", h.store.state.value.selectedSessionId)

            h.store.handleDeepLink(DeepLink.Root)
            h.settle()
            assertNull(h.store.state.value.selectedSessionId)
            assertFalse(h.store.handleDeepLink("https://example.com/not-whale"))
        } finally {
            h.close()
        }
    }

    @Test fun stopResetsLinkAndCapsWithoutStoppingSharedBridgeAndBlocksOnlineSend() = runTest {
        val h = StoreHarness(this) // ownsBridgeLifecycle defaults false
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.QUESTION_LIST))
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.state.value.isLiveAndPaired)
            h.bridge.clearCalls()

            h.store.stop()
            assertEquals(dev.dsh.whale.core.LinkState.Closed, h.store.state.value.link)
            assertTrue(h.store.state.value.hostCapabilities.isEmpty())
            assertTrue(h.store.state.value.withdrawnCapabilities.isEmpty())
            assertFalse(h.store.state.value.isLiveAndPaired)
            assertFalse("stop" in h.bridge.lifecycleCalls)

            assertTrue(h.store.send("offline after session store stopped"))
            assertEquals(1, h.store.state.value.outbox.size)
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).size)
        } finally {
            h.close()
        }
    }

    @Test fun stopOwnedBridgeStopsClientAndRestartReattachesCollectors() = runTest {
        val h = StoreHarness(this, ownsBridgeLifecycle = true)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.QUESTION_LIST))
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)

            h.store.stop()
            assertTrue("stop" in h.bridge.lifecycleCalls)
            assertEquals(dev.dsh.whale.core.LinkState.Closed, h.store.state.value.link)

            h.store.start()
            h.settle()
            assertTrue("question.list re-asked after restart (" + h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size + ")",
                h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size >= 2)
        } finally {
            h.close()
        }
    }

    @Test fun pairVaultSaveFailureDoesNotMarkPairedOrReconnect() = runTest {
        val h = StoreHarness(this)
        try {
            val nonceRaw = ByteArray(16) { it.toByte() }
            h.bridge.enqueue(ProtocolV1.Method.PAIR_BEGIN, buildJsonObject {
                put("nonce", Base64.getUrlEncoder().withoutPadding().encodeToString(nonceRaw))
            })
            h.bridge.enqueue(ProtocolV1.Method.PAIR_FINISH, buildJsonObject {
                put("deviceToken", "tok-will-not-save"); put("deviceId", "dev-x")
            })
            h.goLive(false, emptySet())
            val failingVault = object : dev.dsh.whale.session.wire.DeviceCredentialVault {
                override fun load(): dev.dsh.whale.security.DeviceCredential? = null
                override fun save(credential: dev.dsh.whale.security.DeviceCredential) {
                    throw IllegalStateException("keystore unavailable")
                }
                override fun clear() {}
            }
            assertFalse(h.store.pair("bootstrap-token-xyz", failingVault, FakeSigner()))
            assertEquals(SessionStrings.PAIR_TOKEN_NOT_SAVED, h.store.state.value.errorMessage)
            assertFalse(h.store.state.value.paired)
            assertTrue(h.store.state.value.credentialState != CredentialState.PRESENT)
            assertFalse("reconnect:paired" in h.bridge.lifecycleCalls)
        } finally {
            h.close()
        }
    }

    @Test fun cacheRemoveAllPendingCardsOnlyDeletesCardsAndUnpairClearsOutboxExplicitly() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("offline message one"))
            val qPayload = buildJsonObject {
                put("sessionId", "s1"); put("callId", "c-ui"); put("state", "open")
                put("questions", JsonArray(listOf(buildJsonObject { put("id", "q1"); put("question", "Q?") })))
            }
            h.bridge.emitEvent(1L, ProtocolV1.Topic.QUESTION_REQUEST, qPayload)
            h.settle()
            h.store.flushCacheWrites()
            assertEquals(1, h.cache.loadPendingQuestions().size)
            assertEquals(1, h.cache.loadPendingOutbox().size)

            h.cache.removeAllPendingCards()
            assertEquals(0, h.cache.loadPendingQuestions().size)
            assertEquals(1, h.cache.loadPendingOutbox().size)

            // Re-add a card and verify unpair explicitly wipes both cards and outbox.
            h.bridge.emitEvent(2L, ProtocolV1.Topic.QUESTION_REQUEST, qPayload)
            h.settle()
            h.store.flushCacheWrites()
            assertEquals(1, h.cache.loadPendingQuestions().size)
            h.store.unpair(FakeCredentialVault())
            h.store.flushCacheWrites()
            assertEquals(0, h.cache.loadPendingQuestions().size)
            assertEquals(0, h.cache.loadPendingOutbox().size)
            assertTrue(h.store.state.value.outbox.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun lateUsageBalanceAndToolImagesInvalidatedAfterSessionSwitch() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_MODELS, modelBody("low", provider = "deepseek"))
            h.goLive(true, setOf(ProtocolV1.Capability.ATTACHMENT_PATH, ProtocolV1.Capability.USAGE))
            h.store.open("s1")
            h.settle()
            assertNotNull(h.store.state.value.models)
            assertEquals("deepseek", h.store.state.value.models!!.current.provider)

            val genBefore = h.store.state.value.toolImages.generation
            h.bridge.enqueue(ProtocolV1.Method.USAGE_SESSION, buildJsonObject { put("modelContextWindow", 200_000) })
            h.bridge.enqueue(ProtocolV1.Method.USAGE_BALANCE, buildJsonObject {
                put("provider", "deepseek"); put("currency", "USD"); put("total", 5.0); put("toppedUp", 5.0); put("granted", 0.0)
            })
            var switched = false
            h.bridge.beforeRespond = { method, _ ->
                if (!switched && method == ProtocolV1.Method.USAGE_BALANCE) {
                    switched = true
                    h.store.openSession("s2")
                }
            }
            h.store.loadUsageDetail("s1")
            h.settle()
            h.bridge.beforeRespond = null
            assertTrue(switched)
            assertEquals("s2", h.store.state.value.selectedSessionId)
            assertNull(h.store.state.value.usageBalance) // late s1 balance must not land after switch
            assertTrue(h.store.state.value.toolImages.generation > genBefore)
        } finally {
            h.close()
        }
    }
}
