package dev.dsh.whale.ui.session

import dev.dsh.whale.core.WireJson
import dev.dsh.whale.session.model.*
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SessionWorkTest {
    private val rows = SnapshotRenderer.render(WireJson.parseToJsonElement("""
    {"turns":[{"entries":[
      {"seq":1,"type":"tool/call","data":{"name":"todo_write","callId":"c:1","arguments":"{\"todos\":[{\"content\":\"check\",\"status\":\"completed\"},{\"content\":\"ship\",\"status\":\"in_progress\"}]}"}},
      {"seq":2,"type":"tool/result","data":{"message":{"toolCallId":"c:1","isError":false,"content":[]}}},
      {"seq":3,"type":"tool/call","data":{"name":"read","callId":"c:2","arguments":"{\"file_path\":\"src/Page.kt\"}"}},
      {"seq":4,"type":"tool/result","data":{"message":{"toolCallId":"c:2","isError":false,"content":[]}}},
      {"seq":5,"type":"tool/call","data":{"name":"apply_patch","callId":"c:3","arguments":"{}"}},
      {"seq":6,"type":"tool/result","data":{"message":{"toolCallId":"c:3","isError":false,"content":[]},"meta":{"diffs":[{"path":"C:\\project\\src\\Page.kt","oldText":"old\nkeep","newText":"new\nkeep"},{"path":"C:/project/src/Page.kt","oldText":"keep","newText":"keep\nlast"}]}}}
    ]}]}
    """).jsonObject).items

    @Test fun replayAndCachedRowsAgreeOnThePlanAndChanges() {
        val cached = rows.map { requireNotNull(TranscriptItem.fromJson(it.toJson())) }
        val work = sessionWork(cached, "C:/project")
        assertEquals(sessionWork(rows, "C:/project"), work)
        assertEquals(listOf("completed", "in_progress"), work.steps.map { it.status })
        assertEquals("C:/project/src/Page.kt", work.files.single().path)
        assertTrue(work.files.single().matches("SRC/page"))
        assertFalse(work.files.single().matches("Page.kt.bak"))
        val entry = work.changes.entries.single()
        val review = ReviewDiff(entry.key, entry.value)
        assertEquals(2, review.added)
        assertEquals(1, review.removed)
        assertEquals(2, review.parts.size)
    }

    @Test fun pendingAndFailedChangesDoNotCountAndAnEmptyWriteClears() {
        val failed = rows.last().copy(isError = true)
        val running = rows.last().copy(card = rows.last().card!!.copy(status = ToolCard.Status.RUNNING))
        assertTrue(sessionWork(listOf(failed, running), null).files.isEmpty())
        val empty = rows.first().copy(text = """{"todos":[]}""")
        assertEquals(2, currentPlan(rows + empty.copy(isError = true)).size)
        assertTrue(currentPlan(rows + empty).isEmpty())
        assertTrue(currentPlan(rows + TranscriptItem(TranscriptItem.Kind.USER, "next", fromPerson = true)).isEmpty())
        assertEquals(2, currentPlan(rows + TranscriptItem(TranscriptItem.Kind.USER, "note", sourceKind = "plugin")).size)
    }

    @Test fun attachmentNamesDoNotTurnIntoPathsAndProgramsDoNotInventChanges() {
        val file = MessageAttachment("a", "image/png", "preview.png")
        val row = TranscriptItem(TranscriptItem.Kind.USER, "", attachments = listOf(file), fileAttachments = listOf(file))
        val script = ToolCallInput("code_run", """{"code":"tools.write({file_path: 'not-real'})"}""", hasResult = true)
        val program = TranscriptItem(TranscriptItem.Kind.TOOL_CALL, script.arguments, card = ToolPresenters.card(script))
        val work = sessionWork(listOf(row, program), "/project")
        assertEquals(file, work.files.single().attachment)
        assertEquals("preview.png", work.files.single().path)
        assertTrue(work.changes.isEmpty())
        assertEquals(ToolKind.COMMAND, ToolKind.of("win_bash"))
    }
}
