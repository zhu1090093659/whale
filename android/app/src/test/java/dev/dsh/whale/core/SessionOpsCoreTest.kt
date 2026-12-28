package dev.dsh.whale.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionOpsCoreTest {
    @Test fun newCapabilitiesDeclaredAndReadOnlyMethodsClassified() {
        val expectedCaps = listOf(
            ProtocolV1.Capability.APPROVALS_QUERY,
            ProtocolV1.Capability.QUEUE,
            ProtocolV1.Capability.QUEUE_EDIT,
            ProtocolV1.Capability.SEARCH,
            ProtocolV1.Capability.SESSION_FILE_REFERENCES,
            ProtocolV1.Capability.PROMPT_FILE,
        )
        for (cap in expectedCaps) assertTrue(cap, cap in ProtocolV1.clientCapabilities)
        val helloCap = ProtocolV1.helloPayload.getValue("cap").toString()
        for (cap in expectedCaps) assertTrue(helloCap.contains(cap))
        assertEquals(1, ProtocolV1.PROTO)

        val readOnly = listOf(
            ProtocolV1.Method.APPROVAL_LIST, ProtocolV1.Method.SESSION_QUEUE, ProtocolV1.Method.SEARCH_GLOBAL,
            ProtocolV1.Method.SESSION_FILE_REFERENCES, ProtocolV1.Method.FILES_LIST, ProtocolV1.Method.FILES_READ,
            ProtocolV1.Method.FILES_STAT, ProtocolV1.Method.FILES_READ_BYTES, ProtocolV1.Method.FILES_SEARCH,
        )
        for (m in readOnly) assertFalse(m, BridgeClient.isBusinessWriteMethod(m))
        val writes = listOf(
            ProtocolV1.Method.SESSION_QUEUE_UPDATE, ProtocolV1.Method.SESSION_QUEUE_RESUME,
            ProtocolV1.Method.SESSION_FILE_STAGE, ProtocolV1.Method.APPROVAL_RESOLVE,
        )
        for (m in writes) assertTrue(m, BridgeClient.isBusinessWriteMethod(m))
    }

    @Test fun eventLogSuppressesTerminalFileJobOutputAndUploadBodies() {
        val log = EventLog(capacity = 50)
        log.received("""{"t":"ev","seq":1,"m":"terminal.output","p":{"text":"TERMINAL_BODY_LEAK_MARKER"}}""")
        log.received("""{"t":"ev","seq":2,"m":"files.changed","p":{"body":"FILE_TOPIC_LEAK_MARKER"}}""")
        log.sent("""{"t":"req","id":10,"m":"files.read","p":{"workspaceFileScopeId":"s1","path":"a.txt"}}""")
        log.received("""{"t":"res","id":10,"ok":true,"r":{"content":"FILE_READ_LEAK_MARKER"}}""")
        log.sent("""{"t":"req","id":11,"m":"jobs.output","p":{"jobId":"j1","sessionId":"s1"}}""")
        log.received("""{"t":"res","id":11,"ok":true,"r":{"text":"JOB_OUTPUT_LEAK_MARKER"}}""")
        log.sent("""{"t":"req","id":12,"m":"session.fileStage","p":{"sessionId":"s1","name":"a.bin","data":"UPLOAD_BASE64_LEAK_MARKER"}}""")
        log.received("""{"t":"res","id":12,"ok":true,"r":{"receiptId":"r1","data":"UPLOAD_RES_LEAK"}}""")
        log.sent("""{"t":"req","id":13,"m":"session.prompt","p":{"sessionId":"s1","requestId":"rq","text":"hi","attachments":[{"mediaType":"image/png","data":"PROMPT_IMAGE_LEAK"}]}}""")

        val all = log.records.value.joinToString("\n") { it.message }
        for (marker in listOf(
            "TERMINAL_BODY_LEAK_MARKER", "FILE_TOPIC_LEAK_MARKER", "FILE_READ_LEAK_MARKER",
            "JOB_OUTPUT_LEAK_MARKER", "UPLOAD_BASE64_LEAK_MARKER", "UPLOAD_RES_LEAK", "PROMPT_IMAGE_LEAK",
        )) {
            assertFalse(marker, all.contains(marker))
        }
        assertTrue(log.records.value.any { it.message.contains("suppressed") })
        // Non-sensitive frames keep their diagnostic body.
        log.received("""{"t":"ev","seq":3,"m":"question.request","p":{"sessionId":"s1","note":"visible-note"}}""")
        assertTrue(log.records.value.last().message.contains("visible-note"))
    }

    @Test fun priorityBusDeliversApprovalsBeforeBulkAndCoalescesOverflowIntoGap() {
        val buf = PrioritySignalBuffer(bulkCapacity = 3)
        for (i in 1..50) {
            buf.push(BridgeSignal.Event(i.toLong(), "session.delta", buildJsonObject { put("n", i) }))
        }
        for (i in 1..3) {
            buf.push(BridgeSignal.Event(100 + i.toLong(), "approval.request", buildJsonObject { put("id", "ap" + i) }))
        }
        val drained = ArrayList<BridgeSignal>()
        while (true) {
            val next = buf.poll() ?: break
            drained.add(next)
        }
        val topics = drained.map { (it as? BridgeSignal.Event)?.topic ?: "gap" }
        assertEquals(listOf("approval.request", "approval.request", "approval.request"), topics.take(3))
        assertEquals(3 + 3 + 1, topics.size) // 3 approvals + 3 bulk + 1 overflow gap
        assertEquals("gap", topics.last())
        assertTrue(buf.bulk.isEmpty() && buf.critical.isEmpty())

        // Bulk arriving while the overflow gap is still queued is dropped, never interleaved after the gap.
        val buf2 = PrioritySignalBuffer(bulkCapacity = 2)
        buf2.push(BridgeSignal.Event(1, "session.delta", buildJsonObject {}))
        buf2.push(BridgeSignal.Event(2, "session.delta", buildJsonObject {}))
        buf2.push(BridgeSignal.Event(3, "session.delta", buildJsonObject {}))
        buf2.push(BridgeSignal.Event(4, "session.delta", buildJsonObject {}))
        assertEquals(3, buf2.totalSize)
        assertEquals(1L, (buf2.poll() as BridgeSignal.Event).seq)
        buf2.push(BridgeSignal.Event(5, "session.delta", buildJsonObject {})) // dropped until gap drains
        assertEquals(2L, (buf2.poll() as BridgeSignal.Event).seq)
        assertEquals(BridgeSignal.Gap(0, 3), buf2.poll())
        assertEquals(null, buf2.poll())
    }
}
