package dev.dsh.whale.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RelayUplinkSchedulerTest {

    private fun bigPrompt(n: Int, payloadChars: Int): String = Envelope.request(
        n.toLong(),
        ProtocolV1.Method.SESSION_PROMPT,
        buildJsonObject {
            put("sessionId", "s-$n")
            put("text", "line-$n-🐋-" + "x".repeat(payloadChars))
        },
    )

    @Test fun uplinkFragmentsAreRawOnlyWithExactPrefixAndReassembleThroughRealAssembler() {
        val text = bigPrompt(7, 180_000)
        val pieces = FramePacketEncoder.fragmentRawUplink(text)
        assertTrue("expected multi-chunk packet frame, got ${pieces.size}", pieces.size in 3..20)
        pieces.forEachIndexed { index, p ->
            assertTrue("prefix must start with exact pkt header", p.startsWith("{\"t\":\"pkt\",\"v\":1,"))
            val obj = WireJson.parseToJsonElement(p) as JsonObject
            assertEquals("pkt", obj.string("t"))
            assertEquals(1L, obj.long("v"))
            assertEquals("raw", obj.string("e"))
            assertTrue(Regex("^[A-Za-z0-9_-]{8,32}$").matches(obj.string("id")!!))
            assertEquals(index.toLong(), obj.long("i"))
            assertEquals(pieces.size.toLong(), obj.long("n"))
            assertFalse(obj.string("d").isNullOrEmpty())
        }
        val assembler = FramePacketAssembler()
        val complete = ArrayList<String>()
        for (p in pieces) assembler.accept(p)?.let(complete::add)
        assertEquals(listOf(text), complete)

        // Reject nested packets and non-JSON before scheduling.
        for (bad in listOf("{\"t\":\"pkt\",\"v\":1,\"e\":\"raw\"}", "plain text", "")) {
            try {
                FramePacketEncoder.fragmentRawUplink(bad)
                fail("expected FramePacketException for $bad")
            } catch (_: FramePacketException) {
            }
        }
    }

    @Test fun singleActiveLargeKeepsPeerIdsAndRetainedBudgetBoundedWhileShortTasksInterleave() {
        val scheduler = RelayUplinkScheduler()
        val bigFrames = (0 until 6).map { i ->
            Envelope.request(100L + i, "bulk.$i", buildJsonObject { put("d", "B$i-" + "x".repeat(1_850_000)) })
        }
        bigFrames.forEach { scheduler.submit(it, RelayScheduleLane.HISTORY_ATTACHMENTS) }

        val assembler = FramePacketAssembler()
        val completed = ArrayList<String>()
        val openIds = HashSet<String>()
        val retainedById = HashMap<String, Int>()
        var retainedChars = 0
        var maxOpenIds = 0
        var maxRetained = 0
        var heartbeatsCompletedBeforeFirstBig = 0
        var firstBigDoneSeen = false
        val heartbeats = ArrayList<String>()
        var emittedUnits = 0

        while (scheduler.hasWork()) {
            if (emittedUnits == 5) {
                repeat(12) {
                    val hb = Envelope.ping(2000.0 + it)
                    heartbeats.add(hb)
                    scheduler.submitHeartbeat(hb)
                }
                val smallRead = Envelope.request(555L, ProtocolV1.Method.SESSION_LIST, buildJsonObject {})
                scheduler.submitRpc(555L, ProtocolV1.Method.SESSION_LIST, smallRead, false)
            }
            val batch = scheduler.pollBatch(1)
            emittedUnits += batch.size
            for (piece in batch) {
                if (piece.text.startsWith("{\"t\":\"pkt\",\"v\":1,")) {
                    val obj = WireJson.parseToJsonElement(piece.text) as JsonObject
                    val id = obj.string("id")!!
                    val dLen = obj.string("d")!!.length
                    openIds.add(id)
                    val prev = retainedById[id] ?: 0
                    retainedById[id] = prev + dLen
                    retainedChars += dLen
                    if (openIds.size > maxOpenIds) maxOpenIds = openIds.size
                    if (retainedChars > maxRetained) maxRetained = retainedChars
                    assertTrue("peer open pkt ids must be <= 1, was ${openIds.size}", openIds.size <= 1)
                    assertTrue("peer retained chars $retainedChars exceeded single frame budget", retainedChars <= ProtocolV1.MAX_FRAME_BYTES)
                    val complete = assembler.accept(piece.text)
                    if (complete != null) {
                        val total = retainedById.remove(id)!!
                        retainedChars -= total
                        assertTrue(openIds.remove(id))
                        completed.add(complete)
                        if (!firstBigDoneSeen) {
                            firstBigDoneSeen = true
                            heartbeatsCompletedBeforeFirstBig = heartbeats.count { completed.contains(it) }
                        }
                    }
                } else {
                    completed.add(piece.text)
                }
            }
        }
        assertEquals(0, retainedChars)
        assertTrue(openIds.isEmpty())
        assertEquals(1, maxOpenIds)
        assertTrue(maxRetained <= ProtocolV1.MAX_FRAME_BYTES)
        assertTrue("short heartbeats must insert while large frame is fragmenting (got $heartbeatsCompletedBeforeFirstBig)", heartbeatsCompletedBeforeFirstBig > 0)
        assertEquals(bigFrames.size + 13, completed.size)
        assertTrue(completed.containsAll(bigFrames))
        assertTrue(completed.containsAll(heartbeats))
    }

    @Test fun lowPrioritySmallAndHeartbeatHaveBoundedInterleavingWaitDuringLargeFrame() {
        val scheduler = RelayUplinkScheduler()
        val huge = Envelope.request(1L, ProtocolV1.Method.SESSION_ATTACHMENT, buildJsonObject { put("d", "z".repeat(800_000)) })
        scheduler.submitRpc(1L, ProtocolV1.Method.SESSION_ATTACHMENT, huge, false)
        val first = scheduler.pollBatch(1).single()
        assertTrue(first.firstOfItem && !first.lastOfItem)

        val lowPrioSmall = "{\"t\":\"req\",\"id\":99,\"m\":\"usage.stats\",\"p\":{}}"
        scheduler.submit(lowPrioSmall, RelayScheduleLane.BACKGROUND_SYNC)
        val hb = Envelope.ping(42.0)
        scheduler.submitHeartbeat(hb)

        var lowPrioWaitUnits = -1
        var hbWaitUnits = -1
        var largeLastChunkSeenAtUnit = -1
        for (step in 1..30) {
            if (!scheduler.hasWork()) break
            val p = scheduler.pollBatch(1).single()
            if (p.text == lowPrioSmall && lowPrioWaitUnits < 0) lowPrioWaitUnits = step
            if (p.text == hb && hbWaitUnits < 0) hbWaitUnits = step
            if (p.text.startsWith("{\"t\":\"pkt\"")) {
                val obj = WireJson.parseToJsonElement(p.text) as JsonObject
                if (obj.long("i") == obj.long("n")!! - 1L) largeLastChunkSeenAtUnit = step
            }
        }
        assertTrue("low-priority small lane must be served within one bounded cycle (<=12), got $lowPrioWaitUnits", lowPrioWaitUnits in 1..12)
        assertTrue("heartbeat must be served promptly (<=4), got $hbWaitUnits", hbWaitUnits in 1..4)
    }
    @Test fun businessWritesNeverOvertakeEachOtherUnderBulkAndHeartbeatInterleaving() {
        val scheduler = RelayUplinkScheduler()
        val writeIds = (1L..30L).toList()
        val expectedWritePayloads = HashMap<Long, String>()
        for (id in writeIds) {
            val payload = if (id % 2 == 0L) "W-large-$id-" + "p".repeat(140_000) else "W-small-$id"
            expectedWritePayloads[id] = payload
            val method = if (id % 3 == 0L) ProtocolV1.Method.SESSION_PROMPT else ProtocolV1.Method.BOARD_APPLY
            val text = Envelope.request(id, method, buildJsonObject { put("v", payload) })
            scheduler.submitRpc(id, method, text, isBusinessWrite = true)
            val readText = Envelope.request(1000L + id, ProtocolV1.Method.SESSION_HISTORY, buildJsonObject { put("d", "r".repeat(150_000)) })
            scheduler.submitRpc(1000L + id, ProtocolV1.Method.SESSION_HISTORY, readText, isBusinessWrite = false)
            scheduler.submitHeartbeat(Envelope.ping(id.toDouble()))
        }
        val assembler = FramePacketAssembler()
        val deliveredWriteIds = ArrayList<Long>()
        val deliveredWritePayloads = HashMap<Long, String>()
        val firstPieceOrder = ArrayList<Long>()
        while (scheduler.hasWork()) {
            for (piece in scheduler.pollBatch(3)) {
                if (piece.firstOfItem && piece.requestId in writeIds) piece.requestId?.let(firstPieceOrder::add)
                val complete = assembler.accept(piece.text) ?: continue
                val obj = WireJson.parseToJsonElement(complete) as JsonObject
                val rid = obj.long("id")
                if (rid in writeIds) {
                    deliveredWriteIds += rid!!
                    deliveredWritePayloads[rid] = obj.obj("p")!!.string("v")!!
                }
            }
        }
        assertEquals("mixed small/large business writes must complete in exact FIFO order", writeIds, deliveredWriteIds)
        assertEquals("first chunks of writes must preserve FIFO order", writeIds, firstPieceOrder)
        assertEquals(expectedWritePayloads, deliveredWritePayloads)
    }
    @Test fun boundedRoundRobinPreventsStarvationAndGuaranteesMinimumShare() {
        val scheduler = RelayUplinkScheduler(fragmentThresholdChars = 100_000)
        val lanes = RelayScheduleLane.entries
        val laneBacklog = lanes.associateWith { 0 }.toMutableMap()
        var nextSeq = 0
        fun topUp() {
            for (lane in lanes) {
                while (laneBacklog[lane]!! < 30) {
                    scheduler.submit("{\"lane\":\"${lane.name}\",\"seq\":${nextSeq++}}", lane)
                    laneBacklog[lane] = laneBacklog[lane]!! + 1
                }
            }
        }
        topUp()
        val counts = lanes.associateWith { 0 }.toMutableMap()
        val lastSeenIndex = HashMap<RelayScheduleLane, Int>()
        var maxGap = 0
        for (tick in 0 until 2400) {
            val batch = scheduler.pollBatch(1)
            assertEquals(1, batch.size)
            val text = batch.first().text
            val m = Regex("\"lane\":\"([A-Z_]+)\"").find(text)!!
            val lane = RelayScheduleLane.valueOf(m.groupValues[1])
            laneBacklog[lane] = laneBacklog[lane]!! - 1
            counts[lane] = counts[lane]!! + 1
            val last = lastSeenIndex[lane]
            if (last != null && tick - last > maxGap) maxGap = tick - last
            lastSeenIndex[lane] = tick
            topUp()
        }
        for (lane in lanes) {
            assertTrue("lane $lane starved: count=${counts[lane]}", counts[lane]!! >= 199)
        }
        assertTrue("maximum inter-service gap $maxGap must stay bounded (<=12)", maxGap in 1..12)
    }
    @Test fun overflowRejectsAtomicallyWithoutDroppingAlreadyQueuedFrames() {
        val scheduler = RelayUplinkScheduler(fragmentThresholdChars = 100_000)
        val accepted = ArrayList<String>()
        var threwOverflow = false
        for (round in 0 until 400) {
            val text = "{\"seq\":$round,\"pad\":\"" + "p".repeat(60_000) + "\"}"
            val beforeCount = scheduler.pendingPieceCount
            try {
                scheduler.submit(text, RelayScheduleLane.INTERACTIVE)
                accepted.add(text)
                assertEquals(beforeCount + 1, scheduler.pendingPieceCount)
            } catch (_: RelayUplinkScheduler.QueueOverflowException) {
                assertEquals("rejected submit must not alter queued pieces", beforeCount, scheduler.pendingPieceCount)
                threwOverflow = true
                break
            }
        }
        assertTrue("expected overflow within 400 large queued items", threwOverflow)
        assertTrue(accepted.size in 10..300)
        val drained = ArrayList<String>()
        while (scheduler.hasWork()) drained += scheduler.pollBatch(16).map { it.text }
        assertEquals(accepted, drained)
    }
    @Test fun laneClassificationKeepsWritesCausalAndSeparatesReads() {
        assertEquals(RelayScheduleLane.BUSINESS_WRITES, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.SESSION_PROMPT, true))
        assertEquals(RelayScheduleLane.BUSINESS_WRITES, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.SESSION_INTERRUPT, true))
        assertEquals(RelayScheduleLane.HEARTBEAT_CONTROL, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.TRANSPORT_BOND, false))
        assertEquals(RelayScheduleLane.HISTORY_ATTACHMENTS, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.SESSION_HISTORY, false))
        assertEquals(RelayScheduleLane.HISTORY_ATTACHMENTS, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.SESSION_ATTACHMENT, false))
        assertEquals(RelayScheduleLane.BACKGROUND_SYNC, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.HOST_READINESS, false))
        assertEquals(RelayScheduleLane.INTERACTIVE, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.SESSION_LIST, false))
        assertEquals(RelayScheduleLane.INTERACTIVE, RelayUplinkScheduler.classifyRpc(ProtocolV1.Method.BOARD_SNAPSHOT, false))
    }
}