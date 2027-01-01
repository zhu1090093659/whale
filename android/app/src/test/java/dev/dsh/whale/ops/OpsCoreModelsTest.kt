package dev.dsh.whale.ops

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.EventLogText
import dev.dsh.whale.core.EventRecord
import java.time.Instant
import java.time.ZoneId
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.ui.session.SessionOpsTool
import dev.dsh.whale.ui.session.availableSessionOpsTools
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpsCoreModelsTest {
    @Test fun markdownIsTextOnlyAndIncompleteOrStaleReadsCannotContinue() {
        val preview = FilePreviewState("/docs/README.MD", "README.MD", version = "a")
        assertTrue(preview.isMarkdown)
        assertTrue(preview.copy(name = "guide.Markdown").isMarkdown)
        assertFalse(preview.copy(name = "guide.md.txt").isMarkdown)
        assertFalse(preview.copy(mode = FilePreviewMode.BINARY).isMarkdown)
        assertTrue(preview.canLoadMore)
        assertFalse(preview.copy(versionChanged = true).canLoadMore)
        assertFalse(preview.copy(stalled = true).canLoadMore)
        assertFalse(preview.copy(phoneLimitReached = true).canLoadMore)
        assertFalse(preview.copy(loadingMore = true).canLoadMore)
    }



    @Test fun protocolStaysV1AndDeclaresAllOpsCapabilitiesInHello() {
        assertEquals(1, ProtocolV1.PROTO)
        assertEquals("/ios/v1", ProtocolV1.WS_PATH)
        val expected = listOf(
            "host.ops.v1", "jobs.output.v1", "jobs.kill.v1", "schedule.v1",
            "files.read.v1", "diagnostics.v1", "terminal.v1",
        )
        for (cap in expected) assertTrue("missing $cap", cap in ProtocolV1.clientCapabilities)
        assertTrue(ProtocolV1.clientCapabilities.distinct().size == ProtocolV1.clientCapabilities.size)
        val helloCap = ProtocolV1.helloPayload.getValue("cap").toString()
        for (cap in expected) assertTrue(helloCap.contains(cap))
    }

    @Test fun sessionMenuToolsGateStrictlyOnCapabilities() {
        assertEquals(emptyList<SessionOpsTool>(), availableSessionOpsTools(emptySet()))
        assertEquals(listOf(SessionOpsTool.TERMINALS), availableSessionOpsTools(setOf(OpsCapability.TERMINAL)))
        assertEquals(listOf(SessionOpsTool.JOBS, SessionOpsTool.SCHEDULES), availableSessionOpsTools(setOf(OpsCapability.JOBS_OUTPUT, OpsCapability.SCHEDULE)))
        val full = availableSessionOpsTools(OpsCapability::class.java.declaredFields.mapNotNull { it.get(null) as? String }.toSet())
        assertTrue(full.contains(SessionOpsTool.JOBS))
        assertTrue(full.contains(SessionOpsTool.FILES))
        assertTrue(full.contains(SessionOpsTool.TERMINALS))
        assertTrue(full.contains(SessionOpsTool.SCHEDULES))
    }

    @Test fun eventLogSuppressesTerminalFilesAndJobBodiesEvenWithWireShapes() {
        val log = EventLog(capacity = 50)
        log.sent("""{"t":"req","id":101,"m":"terminal.input","p":{"id":"t1","type":"write","data":"TERMINAL_INPUT_SECRET_9f8e"}}""")
        log.received("""{"t":"res","id":101,"r":{"ok":true,"sequence":1}}""")
        log.received("""{"t":"ev","seq":2,"m":"terminal.frame","p":{"id":"t1","type":"snapshot","screen":"TERMINAL_SCREEN_SECRET_7a6b"}}""")
        log.received("""{"t":"ev","seq":3,"m":"terminal.frame","p":{"id":"t1","type":"output","data":"TERMINAL_OUTPUT_SECRET_5c4d"}}""")
        log.sent("""{"t":"req","id":102,"m":"files.read","p":{"workspaceFileScopeId":"s1","path":"secret.md"}}""")
        log.received("""{"t":"res","id":102,"r":{"absolutePath":"/w/secret.md","text":"FILE_TEXT_SECRET_3e2d"}}""")
        log.received("""{"t":"ev","seq":4,"m":"jobs.output","p":{"text":"JOB_TOPIC_SECRET_1z2y"}}""")
        log.sent("""{"t":"req","id":103,"m":"jobs.output","p":{"jobId":"j1"}}""")
        log.received("""{"t":"res","id":103,"r":{"text":"JOB_RES_SECRET_8x9w"}}""")
        val all = log.records.value.joinToString("\n") { it.message }
        listOf(
            "TERMINAL_INPUT_SECRET_9f8e", "TERMINAL_SCREEN_SECRET_7a6b", "TERMINAL_OUTPUT_SECRET_5c4d",
            "FILE_TEXT_SECRET_3e2d", "JOB_TOPIC_SECRET_1z2y", "JOB_RES_SECRET_8x9w",
        ).forEach { marker -> assertFalse("leaked $marker in EventLog", all.contains(marker)) }
    }

    @Test fun eventLogCopyIncludesMillisecondTimestampsAndClearKeepsRedactionState() {
        val first = EventRecord(Instant.parse("2026-12-31T15:00:01.234Z"), "LINK", "dial host")
        val second = EventRecord(Instant.parse("2026-12-31T15:00:02.345Z"), "WARN", "connection failed")
        val expectedFirst = "2026-12-31 15:00:01.234  LINK  dial host"
        val expectedSecond = "2026-12-31 15:00:02.345  WARN  connection failed"
        assertEquals(expectedFirst, EventLogText.line(first, ZoneId.of("UTC")))
        assertEquals(expectedFirst + "\n" + expectedSecond, EventLogText.copyText(listOf(first, second), ZoneId.of("UTC")))

        val log = EventLog()
        log.sent("{\"t\":\"req\",\"id\":101,\"m\":\"files.read\",\"p\":{\"path\":\"secret.md\"}}")
        log.clear()
        assertTrue(log.records.value.isEmpty())
        log.received("{\"t\":\"res\",\"id\":101,\"r\":{\"text\":\"FILE_SECRET_AFTER_CLEAR\"}}")
        assertFalse(log.records.value.single().message.contains("FILE_SECRET_AFTER_CLEAR"))
    }

    @Test fun jobOutputCursorDeduplicatesOverlapAndHandlesUtf8Split() {
        // "你好" = 6 UTF-8 bytes; cut 1 byte inside first char must advance to second char boundary.
        val text = "你好世界"
        assertEquals("好世界", droppingLeadingUtf8Bytes(1, text))
        assertEquals("", droppingLeadingUtf8Bytes(100, text))
        assertEquals(text, droppingLeadingUtf8Bytes(0, text))

        val buffer = JobOutputBuffer(maxCharacters = 1024)
        buffer.apply(JobOutputPage(
            jobId = "j1", from = 0L, next = 6L,
            chunks = listOf(JobOutputChunk(at = 0L, text = "abcdef")),
            text = "abcdef", bytes = 6L, eof = false, lossy = false, job = null,
        ))
        // Second page overlaps bytes 4..12: only bytes from cursor 6 onward are appended.
        buffer.apply(JobOutputPage(
            jobId = "j1", from = 4L, next = 12L,
            chunks = listOf(JobOutputChunk(at = 4L, text = "efghijkl")),
            text = "efghijkl", bytes = 8L, eof = true, lossy = true, job = null,
        ))
        assertEquals("abcdefghijkl", buffer.text)
        assertEquals(12L, buffer.nextCursor)
        assertTrue(buffer.eof)
        assertTrue(buffer.lossy)
    }

    @Test fun jobOutputGapAndPageValidation() {
        val buffer = JobOutputBuffer(maxCharacters = 1024)
        buffer.apply(JobOutputPage("j", from = 10L, next = 15L, chunks = listOf(JobOutputChunk(10L, "hello")), text = "hello", bytes = 5L, eof = false, lossy = false, job = null))
        buffer.apply(JobOutputPage("j", from = 20L, next = 25L, chunks = listOf(JobOutputChunk(20L, "world", gapBefore = true)), text = "world", bytes = 5L, eof = true, lossy = true, job = null))
        assertEquals("helloworld", buffer.text)
        assertTrue(buffer.gapDetected)
        assertNull(JobOutputPage.parse(buildJsonObject { put("jobId", "j"); put("from", 10); put("next", 4) }))
    }

    @Test fun scheduleTimingWireShapesMatchHostSnakeCaseSchema() {
        val after = ScheduleTimingInput.After(120)
        assertEquals("after", after.json.string("kind"))
        assertEquals(120, after.json.int("after_seconds"))
        val local = ScheduleTimingInput.AtLocal("2026-12-29", "09:30", "Asia/Shanghai")
        val atObj = local.json.obj("at")!!
        assertEquals("2026-12-29", atObj.string("date"))
        assertEquals("Asia/Shanghai", atObj.string("time_zone"))
        val weekly = ScheduleTimingInput.Weekly("08:00", "UTC", listOf(5, 1, 3))
        val days = weekly.json.obj("weekly")!!.array("weekdays")!!.map { (it as JsonPrimitive).content.toInt() }
        assertEquals(listOf(1, 3, 5), days)
        assertNotNull(ScheduleTimingInput.Every(59).validationMessage())
        assertNull(ScheduleTimingInput.Every(60).validationMessage())
        assertNotNull(ScheduleTimingInput.Cron("0 9 * *", "UTC").validationMessage())
        assertNull(ScheduleTimingInput.Cron("0 9 * * 1-5", "UTC").validationMessage())
        assertNotNull(ScheduleTimingInput.Weekly("09:00", "UTC", listOf(1, 1)).validationMessage())
        assertNotNull(ScheduleTimingInput.After(0).validationMessage())

        // Record round-trip from stored camelCase fields.
        val record = buildJsonObject {
            put("kind", "daily"); put("time", "07:15"); put("timeZone", "Europe/Berlin")
        }
        val rebuilt = ScheduleTimingInput.fromRecord(record)
        assertEquals("daily", rebuilt?.json?.string("kind"))
        assertEquals("Europe/Berlin", rebuilt?.json?.obj("daily")?.string("time_zone"))
        assertNull(ScheduleTimingInput.fromRecord(buildJsonObject { put("kind", "mystery") }))
    }

    @Test fun schedulePatchValidationAndOutcomes() {
        assertTrue(SchedulePatchInput().validate().isFailure)
        assertTrue(SchedulePatchInput(title = " ").validate().isFailure)
        assertTrue(SchedulePatchInput(title = "a".repeat(121)).validate().isFailure)
        val ok = SchedulePatchInput(title = "Daily check", active = false).validate()
        assertTrue(ok.isSuccess)
        assertEquals(false, ok.getOrThrow().bool("active"))

        val conflict = ScheduleEditOutcome.parse(buildJsonObject { put("code", "schedule_conflict"); put("id", "s1") }, "fallback")
        assertTrue(conflict is ScheduleEditOutcome.Conflict && conflict.id == "s1")
        assertTrue(ScheduleEditOutcome.parse(buildJsonObject { put("code", "schedule_execution_pending") }) is ScheduleEditOutcome.ExecutionPending)
        assertTrue(ScheduleEditOutcome.parse(buildJsonObject { put("code", "schedule_not_found") }) is ScheduleEditOutcome.NotFound)
        assertTrue(ScheduleEditOutcome.parse(buildJsonObject { put("deleted", true); put("id", "s2") }) is ScheduleEditOutcome.Deleted)
        val task = buildJsonObject {
            put("id", "s3"); put("title", "T"); put("kind", "every"); put("status", "active"); put("everySeconds", 300)
        }
        assertTrue(ScheduleEditOutcome.parse(task) is ScheduleEditOutcome.Updated)
        assertEquals(300, ScheduleTask.parse(task)?.everySeconds)

        val hist = ScheduleHistoryPage.parse(buildJsonObject {
            put("records", kotlinx.serialization.json.JsonArray(emptyList()))
            put("nextBefore", "cursor-2"); put("earlierRecordsPruned", true)
        })!!
        assertEquals("cursor-2", hist.nextBefore)
        assertTrue(hist.earlierRecordsPruned)
        val miss = ScheduleHistoryPage.parse(buildJsonObject { put("code", "delivery_cursor_not_found") })!!
        assertEquals("delivery_cursor_not_found", miss.missCode)
    }

    @Test fun workspacePathsAndTextBufferSemantics() {
        assertTrue(WorkspacePath.isAbsolute("/workspace"))
        assertTrue(WorkspacePath.isAbsolute("C:\\work\\src"))
        assertFalse(WorkspacePath.isAbsolute("relative/path"))
        assertEquals("/workspace/src/a.kt", WorkspacePath.join("/workspace/src", "a.kt"))
        assertEquals("/", WorkspacePath.parent("/a"))
        assertNull(WorkspacePath.parent("/"))
        assertNull(WorkspacePath.parent("C:/"))
        val crumbs = WorkspacePath.breadcrumbs("/work", "/work/src/ops")
        assertEquals(listOf("work", "src", "ops"), crumbs.map { it.first })
        assertEquals("/work/src/ops", crumbs.last().second)

        val buffer = WorkspaceTextBuffer(maxCharacters = 1024)
        assertTrue(buffer.apply(WorkspaceTextPage("/w/a.txt", "v1", 20L, offset = 1, text = "line1\nline2", lines = 2, eof = false)))
        assertTrue(buffer.apply(WorkspaceTextPage("/w/a.txt", "v1", 20L, offset = 3, text = "line3", lines = 1, eof = true)))
        assertEquals("line1\nline2\nline3", buffer.text)
        assertTrue(buffer.eof)
        assertEquals(4, buffer.nextOffset)

        val versionBuf = WorkspaceTextBuffer()
        versionBuf.apply(WorkspaceTextPage("/w/a.txt", "v1", null, 1, "a", 1, false))
        assertFalse(versionBuf.apply(WorkspaceTextPage("/w/a.txt", "v2", null, 2, "b", 1, true)))
        assertTrue(versionBuf.versionChanged)

        val gapBuf = WorkspaceTextBuffer()
        gapBuf.apply(WorkspaceTextPage("/w/a.txt", "v1", null, 1, "a", 1, false))
        assertFalse(gapBuf.apply(WorkspaceTextPage("/w/a.txt", "v1", null, 5, "e", 1, true)))
        assertTrue(gapBuf.stalled)
    }

    @Test fun filesRequestsAlwaysCarryWorkspaceFileScopeIdAndBounds() {
        val read = WorkspaceFilesRequest.read("session-123", "/w/a.txt", offset = 0, limit = 999_999)
        assertEquals("session-123", read.string("workspaceFileScopeId"))
        assertEquals(1, read.int("offset"))
        assertEquals(FileOpsLimits.READ_MAX_LINES, read.int("limit"))
        val bytes = WorkspaceFilesRequest.readBytes("session-123", "/w/b.bin", offset = -4L, length = 9_999_999)
        assertEquals("session-123", bytes.string("workspaceFileScopeId"))
        assertEquals(0L, bytes.long("offset"))
        assertEquals(FileOpsLimits.READ_BYTES_MAX, bytes.int("length"))
        val search = WorkspaceFilesRequest.search("session-123", "/w", "  foo  ", excludedPaths = List(80) { "e$it" })
        assertEquals("session-123", search.string("workspaceFileScopeId"))
        assertEquals("foo", search.string("query"))
        assertEquals(64, search.array("excludedPaths")?.size)
    }

    @Test fun ansiScreenBufferHandlesEscapeSplitsCsiAndOsc() {
        val screen = AnsiScreenBuffer(cols = 12, rows = 4)
        screen.feed("Hello\r\nWorld")
        assertEquals(listOf("Hello", "World", "", ""), screen.gridLines())
        // Split CSI sequence across feeds.
        screen.feed("\u001b[")
        screen.feed("1;3HX")
        assertEquals("HeXlo", screen.gridLines()[0])
        // SGR color ignored, OSC title ignored (BEL and ST variants).
        screen.feed("\u001b[2;1H\u001b[K\u001b[31mRed\u001b[0m")
        screen.feed("\u001b]0;title text\u0007")
        screen.feed("\u001b]0;second\u001b\\")
        assertEquals("Red", screen.gridLines()[1])
        assertFalse(screen.renderScreen().contains("title text"))
        screen.feed("\u001b[2J")
        assertEquals("", screen.renderScreen())
    }

    @Test fun prioritySignalBufferBoundsTerminalFloodWithoutEvictingCriticalApprovals() {
        val buffer = dev.dsh.whale.core.PrioritySignalBuffer(bulkCapacity = 8)
        for (i in 0 until 5_000) {
            buffer.push(BridgeSignal.Event(i.toLong(), OpsTopic.TERMINAL_FRAME, buildJsonObject { put("data", "x") }))
        }
        buffer.push(BridgeSignal.Event(9000L, "approval.request", buildJsonObject { put("id", "ap1") }))
        assertTrue(buffer.totalSize <= 12)
        val first = buffer.poll()
        assertTrue(first is BridgeSignal.Event && first.topic == "approval.request")
        var sawGap = false
        var bulkCount = 0
        while (true) {
            val next = buffer.poll() ?: break
            when (next) {
                is BridgeSignal.Gap -> sawGap = true
                is BridgeSignal.Event -> bulkCount++
                else -> Unit
            }
        }
        assertTrue(sawGap)
        assertTrue(bulkCount <= 8)
    }
}
