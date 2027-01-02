package dev.dsh.whale.session

import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.QueueItem
import dev.dsh.whale.session.model.TranscriptItem
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxRpcReconcileTest {
    private fun queueItem(itemId: String, text: String, rpcId: String? = null): JsonObject = buildJsonObject {
        put("itemId", itemId)
        put("placement", "queued")
        put("text", text)
        if (rpcId != null) put("rpcId", rpcId)
    }

    private fun queueReply(items: List<JsonObject>): JsonObject = buildJsonObject {
        put("sessionId", "s1")
        put("running", false)
        put("cursor", 1)
        put("items", JsonArray(items))
    }

    private fun OutboxEntry.assertNotInOutbox(stateOutbox: List<OutboxEntry>) {
        assertTrue(stateOutbox.none { it.id == id })
    }

    @Test fun contextDoesNotBecomeAUserPromptAndAnEchoOnlyRemovesItsOwnQueueItem() = runTest {
        val h = StoreHarness(this)
        val same = "background job demo finished"
        try {
            h.goLive(caps = setOf(ProtocolV1.Capability.QUEUE))
            h.store.openSession("s1")
            h.settle()
            h.bridge.enqueue(ProtocolV1.Method.SESSION_QUEUE, queueReply(listOf(
                buildJsonObject { put("itemId", "system"); put("placement", "context"); put("text", same) },
                queueItem("q1", same), queueItem("q2", same, "r2"),
                buildJsonObject { put("itemId", "steer"); put("placement", "steering"); put("text", same) },
            )))
            assertTrue(h.store.refreshQueue())
            assertEquals(listOf("q1", "q2", "steer"), h.store.state.value.queueItems.map { it.itemId })
            h.bridge.emitEvent(1, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("messageId", "actual"); put("optimisticId", "r2"); put("text", same)
            })
            h.settle()
            assertEquals(listOf("q1", "steer"), h.store.state.value.queueItems.map { it.itemId })
            assertTrue(h.bridge.callsTo(ProtocolV1.Method.SESSION_QUEUE_UPDATE).isEmpty())
        } finally { h.close() }
    }

    @Test fun queueItemParsesOptionalNonEmptyRpcId() {
        val items = QueueItem.parseList(buildJsonObject {
            put("items", buildJsonArray {
                add(buildJsonObject { put("itemId", "q1"); put("text", "a"); put("rpcId", "rpc-1") })
                add(buildJsonObject { put("itemId", "q2"); put("text", "b"); put("rpcId", "") })
                add(buildJsonObject { put("itemId", "q3"); put("text", "c") })
            })
        })
        assertEquals(listOf("rpc-1", null, null), items.map { it.rpcId })
        assertEquals(listOf("q1", "q2", "q3"), items.map { it.itemId })
    }

    @Test fun reconcileOnlyDropsExactRpcIdMatchAndMigratesBubbleWithoutResend() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("same prompt", requestId = "req-one"))
            assertTrue(h.store.send("same prompt", requestId = "req-two"))
            assertTrue(h.store.send("third prompt", requestId = "req-three"))
            assertEquals(3, h.store.state.value.outbox.size)
            val entryOne = h.store.state.value.outbox.first { it.requestId == "req-one" }
            val entryTwo = h.store.state.value.outbox.first { it.requestId == "req-two" }
            val entryThree = h.store.state.value.outbox.first { it.requestId == "req-three" }

            var hostQueueItems = emptyList<JsonObject>()
            h.bridge.defaultResponder = { method, _ ->
                when (method) {
                    ProtocolV1.Method.SESSION_PROMPT -> throw BridgeRequestFailure.NotSent("session.prompt", "writer gate closed")
                    ProtocolV1.Method.SESSION_QUEUE -> queueReply(hostQueueItems)
                    else -> null
                }
            }
            h.goLive(caps = setOf(ProtocolV1.Capability.QUEUE))
            h.settle()
            // Pump hit NotSent on head; all three remain unsent in outbox.
            assertEquals(3, h.store.state.value.outbox.size)
            assertTrue(h.store.state.value.outbox.all { it.failure == null })

            hostQueueItems = listOf(
                queueItem("i1", "same prompt", rpcId = "req-one"),
                // Same text as req-two, but different rpcId: must NOT match req-two.
                queueItem("i2", "same prompt", rpcId = "req-other-sender"),
                // Same text as req-three, but rpcId missing: must NOT match req-three.
                queueItem("i3", "third prompt", rpcId = null),
            )
            h.bridge.clearCalls()
            assertTrue(h.store.refreshQueue("s1"))
            h.settle()

            val remaining = h.store.state.value.outbox
            assertEquals(setOf("req-two", "req-three"), remaining.map { it.requestId }.toSet())
            entryOne.assertNotInOutbox(remaining)
            assertEquals(setOf("req-two", "req-three"), h.cache.loadPendingOutbox().map { it.requestId }.toSet())

            // Reconciled entry's bubble is migrated like an accepted delivery: no delivery/outboxEntryId.
            val migrated = h.store.state.value.transcript.filter { it.requestId == "req-one" }
            assertEquals(1, migrated.size)
            assertNull(migrated.single().delivery)
            assertNull(migrated.single().deliveryFailure)
            assertNull(migrated.single().outboxEntryId)
            assertFalse(migrated.single().isError)
            assertEquals(true, migrated.single().fromPerson)

            // Unmatched same-text items keep their QUEUED bubbles with valid outboxEntryId.
            for (kept in listOf(entryTwo, entryThree)) {
                val bubbles = h.store.state.value.transcript.filter { it.requestId == kept.requestId }
                assertEquals(1, bubbles.size)
                assertEquals(TranscriptItem.Delivery.QUEUED, bubbles.single().delivery)
                assertEquals(kept.id, bubbles.single().outboxEntryId)
            }

            // Never re-sent the reconciled prompt after reconcile, and repeated refresh does not duplicate rows.
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).count { it.payload.string("requestId") == "req-one" })
            assertTrue(h.store.refreshQueue("s1"))
            h.settle()
            assertEquals(1, h.store.state.value.transcript.count { it.requestId == "req-one" })
            assertEquals(2, h.store.state.value.outbox.size)
        } finally {
            h.close()
        }
    }

    @Test fun reconcileWithoutRpcIdOrMatchingRpcIdNeverDropsByTextAlone() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("repeat me", requestId = "req-a"))
            h.bridge.defaultResponder = { method, _ ->
                when (method) {
                    ProtocolV1.Method.SESSION_PROMPT -> throw BridgeRequestFailure.NotSent("session.prompt", "gate")
                    ProtocolV1.Method.SESSION_QUEUE -> queueReply(listOf(queueItem("q1", "repeat me", rpcId = null)))
                    else -> null
                }
            }
            h.goLive(caps = setOf(ProtocolV1.Capability.QUEUE))
            h.settle()
            assertEquals(1, h.store.state.value.outbox.size)

            assertTrue(h.store.refreshQueue("s1"))
            h.settle()
            assertEquals(listOf("req-a"), h.store.state.value.outbox.map { it.requestId })
            assertEquals(1, h.cache.loadPendingOutbox().size)
            assertEquals(TranscriptItem.Delivery.QUEUED, h.store.state.value.transcript.single { it.text == "repeat me" }.delivery)
        } finally {
            h.close()
        }
    }

    @Test fun reconcileWhileTurnRunningClearsOutboxTrackingInQueuedBehindTurn() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(caps = setOf(ProtocolV1.Capability.QUEUE))
            h.store.open("s1")
            h.settle()
            // Start an online turn that stays running (no turn-end delta emitted).
            assertTrue(h.store.send("turn starter", requestId = "req-starter"))
            h.settle()
            assertTrue(h.store.state.value.turnRunning)

            h.bridge.linkFlow.value = LinkState.Retrying(1, 1L, "drop")
            h.settle()
            assertTrue(h.store.send("behind turn prompt", requestId = "req-behind"))
            val behindEntry = h.store.state.value.outbox.single { it.requestId == "req-behind" }

            var hostQueueItems = emptyList<JsonObject>()
            h.bridge.defaultResponder = { method, payload ->
                when (method) {
                    ProtocolV1.Method.SESSION_PROMPT -> {
                        if (payload.string("requestId") == "req-starter-2") buildJsonObject { put("accepted", true) }
                        else throw BridgeRequestFailure.NotSent("session.prompt", "gate")
                    }
                    ProtocolV1.Method.SESSION_QUEUE -> queueReply(hostQueueItems)
                    else -> null
                }
            }
            h.goLive(caps = setOf(ProtocolV1.Capability.QUEUE))
            h.settle()
            assertEquals(1, h.store.state.value.outbox.size)
            // Reopen running turn without touching the outbox (prompt pump is in NotSent cooldown).
            assertTrue(h.store.send("turn starter 2", requestId = "req-starter-2"))
            h.settle()
            assertTrue(h.store.state.value.turnRunning)
            assertEquals(1, h.store.state.value.outbox.size)

            hostQueueItems = listOf(queueItem("qb", "behind turn prompt", rpcId = "req-behind"))
            assertTrue(h.store.refreshQueue("s1"))
            h.settle()

            assertTrue(h.store.state.value.outbox.isEmpty())
            assertTrue(h.cache.loadPendingOutbox().isEmpty())
            val allRows = h.store.state.value.transcript + h.store.state.value.queuedBehindTurn
            assertTrue(allRows.none { it.outboxEntryId == behindEntry.id })
            assertTrue(allRows.none { it.delivery != null && it.requestId == "req-behind" })
            val landed = allRows.filter { it.requestId == "req-behind" }
            assertEquals(1, landed.size)
            assertNull(landed.single().delivery)
            assertNull(landed.single().outboxEntryId)
        } finally {
            h.close()
        }
    }

    @Test fun reconcileClearsUnknownOutcomeWhenHostQueueConfirmsRpcId() = runTest {
        val h = StoreHarness(this)
        try {
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.send("uncertain prompt", requestId = "req-unknown"))
            var hostQueueItems = emptyList<JsonObject>()
            h.bridge.defaultResponder = { method, _ ->
                when (method) {
                    ProtocolV1.Method.SESSION_PROMPT -> throw BridgeRequestFailure.Timeout("session.prompt")
                    ProtocolV1.Method.SESSION_QUEUE -> queueReply(hostQueueItems)
                    else -> null
                }
            }
            h.goLive(caps = setOf(ProtocolV1.Capability.QUEUE))
            h.store.flushOutbox()
            h.settle()
            val uncertain = h.store.state.value.outbox.single { it.requestId == "req-unknown" }
            assertNotNull(uncertain.failure)

            hostQueueItems = listOf(queueItem("q-unknown", "uncertain prompt", rpcId = "req-unknown"))
            h.bridge.clearCalls()
            assertTrue(h.store.refreshQueue("s1"))
            h.settle()

            assertTrue(h.store.state.value.outbox.isEmpty())
            assertTrue(h.cache.loadPendingOutbox().isEmpty())
            val landed = h.store.state.value.transcript.single { it.requestId == "req-unknown" }
            assertNull(landed.delivery)
            assertNull(landed.deliveryFailure)
            assertNull(landed.outboxEntryId)
            assertFalse(landed.isError)
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).count { it.payload.string("requestId") == "req-unknown" })
        } finally {
            h.close()
        }
    }
}
