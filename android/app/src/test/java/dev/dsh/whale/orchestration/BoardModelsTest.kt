package dev.dsh.whale.orchestration

import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.WireJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardModelsTest {
    private fun j(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject

    private val fullTaskJson = """
        {"id":"t1","title":"Ship the board","description":"protocol 12","prompt":"do the thing","status":"running",
        "createdAt":1757000000000,"updatedAt":1757000100000,"parentId":"t0",
        "tags":[{"name":"ios","promptPrefix":"Prefer Swift."},{"name":"ui"}],
        "schedule":{"enabled":true,"mode":"cron","cron":"30 9 * * 1","timeZone":"Europe/Berlin",
          "nextRunAt":1757060000000,"lastTriggeredAt":1757000000000,"runCount":2,"maxRuns":5},
        "executions":[
          {"id":"e1","sessionId":"s1","startedAt":1757000050000,"endedAt":1757000060000,"result":"succeeded",
           "initiatedBy":"agent","verification":{
             "contract":{"enabled":true,"modelSource":"explicit","route":{"provider":"acme","model":"judge","reasoningEffort":"high"},"preset":"coding","threshold":0.7},
             "attempts":[{"index":1,"at":1757000055000,"stage":"exception","passed":false,"score":0.1,"baseline":0.2,"error":"timeout"},
               {"index":2,"at":1757000056000,"stage":"quality","passed":true,"score":0.9,"baseline":0.2}],
             "applicability":"enforced"}},
          {"id":"e2","startedAt":1757000070000}],
        "workspaceId":"w1","mode":"coding","permission":"workspace-write","model":"acme/coder","reasoningEffort":"high",
        "reuseSession":true,"teamRun":false,"goalRun":true,"skipVerification":false,
        "archivedAt":1757000200000,"hidden":false}
    """.trimIndent()

    @Test fun fullSnapshotAndTaskWireFieldsParse() {
        val raw = """{"snapshot":{"schemaVersion":6,"revision":12,"tasks":[""" + fullTaskJson + """
          ],"scheduler":{"timeZone":"Europe/Berlin","lastTickAt":1757000000000},
          "power":{"phase":"active","enabled":true,"runningSessions":1,"armedSchedules":2},
          "sessionDefaultPermission":"workspace-write","maxSubtaskDepth":2,
          "teamRunAvailable":true,"goalRunEnabled":true,
          "cardDefaults":{"mode":"coding","permission":"read-only"},
          "extensions":{"custom":"kept"}}}
        """
        val snap = BoardSnapshot.parseResponse(j(raw))!!
        assertEquals(12L, snap.revision)
        assertEquals(6, snap.schemaVersion)
        assertEquals("Europe/Berlin", snap.scheduler?.timeZone)
        assertEquals(1757000000000L, snap.scheduler?.lastTickAt)
        assertEquals(2, snap.power?.armedSchedules)
        assertEquals("workspace-write", snap.sessionDefaultPermission)
        assertEquals(2, snap.maxSubtaskDepth)
        assertEquals(true, snap.teamRunAvailable)
        assertEquals(true, snap.goalRunEnabled)
        assertEquals("read-only", snap.cardDefaults?.permission)
        assertEquals("kept", snap.extensions?.get("custom")?.toString()?.trim('"'))
        assertEquals(snap, BoardSnapshot.parseResponse(j("{\"snapshot\":" + snap.toJson() + "}")))

        val t = snap.task("t1")!!
        assertEquals(BoardColumn.RUNNING, t.column)
        assertEquals("t0", t.parentId)
        assertEquals(listOf(BoardTag("ios", "Prefer Swift."), BoardTag("ui")), t.tags)
        assertEquals(1757000100000L, t.updatedAt)
        assertTrue(t.isArchived)
        assertFalse(t.isOnBoard)
        assertTrue(t.hasOpenExecution)
        assertEquals("e2", t.latestExecution?.id)
        assertEquals("acme/coder", t.model)
        assertEquals("high", t.reasoningEffort)
        assertEquals("w1", t.workspaceId)
        assertEquals("workspace-write", t.permission)
        assertEquals(true, t.reuseSession)
        assertEquals(false, t.teamRun)
        assertEquals(true, t.goalRun)
        assertEquals(false, t.skipVerification)
        val sch = t.schedule!!
        assertFalse(sch.isOnce)
        assertEquals(1757060000000L, sch.plannedAt)
        assertEquals(5, sch.runBudget)
        assertFalse(sch.isExhausted)
        val ver = t.executions[0].verification!!
        assertTrue(ver.hasPassingQualityAttempt)
        assertFalse(ver.isInFlight)
        assertEquals("enforced", ver.applicability)
        assertEquals(0.7, ver.contract?.threshold)
        assertEquals("acme/judge", ver.contract?.route?.qualifiedModel)
        assertEquals("high", ver.contract?.route?.reasoningEffort)
        assertEquals(t, BoardTask.parse(t.toJson()))
    }

    @Test fun bareTasksUnknownStatusStrictRevisionAndFallbackRevision() {
        val bare = BoardSnapshot.parseResponse(j("""{"snapshot":{"revision":1,"tasks":[{"id":"t1","title":"Bare"}]}}"""))!!
        val bt = bare.task("t1")!!
        assertEquals("", bt.description)
        assertEquals("", bt.status)
        assertNull(bt.column)
        assertTrue(bt.isOnBoard)
        assertFalse(bt.hasOpenExecution)

        val unknown = BoardSnapshot.parseResponse(j("""{"snapshot":{"revision":1,"tasks":[{"id":"t1","status":"paused"},{"title":"no id"},{"id":""}]}}"""))!!
        assertEquals(1, unknown.tasks.size)
        assertEquals("paused", unknown.tasks[0].status)
        assertNull(unknown.tasks[0].column)
        assertEquals(5, unknown.groups().size)
        assertTrue(unknown.groups().all { it.isEmpty })

        assertEquals(21L, BoardSnapshot.parseResponse(j("""{"revision":21,"snapshot":{"tasks":[]}}"""))?.revision)
        assertNull(BoardSnapshot.parseResponse(j("""{"snapshot":{"tasks":[]}}""")))
        assertNull(BoardSnapshot.parseResponse(j("""{"tasks":[]}""")))
        assertNull(BoardSnapshot.revisionOf(j("""{"revision":42.0}""")))
        assertNull(BoardSnapshot.revisionOf(j("""{"revision":"42"}""")))
        assertEquals(42L, BoardSnapshot.revisionOf(j("""{"revision":42}""")))
        val millis = BoardTask.parse(j("""{"id":"x","status":"todo","createdAt":1757000000000.4}"""))
        assertEquals(1757000000000L, millis?.createdAt)
    }

    @Test fun fiveColumnsGroupingQueryAndMerging() {
        val snap = BoardSnapshot(
            revision = 3,
            tasks = listOf(
                BoardTask(id = "b", title = "Backlog card", status = "backlog"),
                BoardTask(id = "a", title = "Ship board", status = "todo", tags = listOf(BoardTag("ios"))),
                BoardTask(id = "c", title = "Other", description = "web work", status = "todo"),
                BoardTask(id = "arch", title = "Old", status = "todo", archivedAt = 100),
                BoardTask(id = "hid", title = "Secret", status = "todo", hidden = true),
            ),
        )
        assertEquals(listOf("backlog", "todo", "running", "done", "failed"), BoardColumn.displayOrder.map { it.wire })
        assertEquals(listOf("Backlog", "Todo", "Running", "Done", "Failed"), snap.groups().map { it.title })
        assertEquals(listOf("b"), snap.groups()[0].tasks.map { it.id })
        assertEquals(listOf("a", "c"), snap.groups()[1].tasks.map { it.id })
        assertEquals(listOf("a"), snap.groups(BoardQuery(tag = "ios"))[1].tasks.map { it.id })
        assertEquals(listOf("c"), snap.groups(BoardQuery(needle = "WEB"))[1].tasks.map { it.id })
        assertTrue(BoardQuery(needle = "   ").isDefault)
        assertEquals(listOf("a", "c", "arch"), snap.groups(BoardQuery(includeArchived = true))[1].tasks.map { it.id })
        assertEquals(listOf("arch"), snap.archivedTasks.map { it.id })
        assertEquals(3, snap.onBoardTasks.size)

        val held = BoardSnapshot.parseResponse(j("""{"snapshot":{"revision":8,"sessionDefaultPermission":"workspace-write","maxSubtaskDepth":2,"tasks":[]}}"""))!!
        val rep = BoardSnapshot.parseResponse(j("""{"snapshot":{"revision":9,"tasks":[]}}"""))!!
        val merged = held.merging(rep)
        assertEquals(9L, merged.revision)
        assertEquals("workspace-write", merged.sessionDefaultPermission)
        assertEquals(2, merged.maxSubtaskDepth)
        assertEquals("read-only", held.merging(
            BoardSnapshot(revision = 10, sessionDefaultPermission = "read-only"),
        ).sessionDefaultPermission)
    }

    @Test fun optimisticProjectionOnlyForReversibleActions() {
        val snap = BoardSnapshot(
            revision = 5,
            tasks = listOf(
                BoardTask(id = "a", title = "A", status = "todo"),
                BoardTask(id = "arch", title = "Archived", status = "done", archivedAt = 10),
            ),
        )
        assertEquals("done", snap.projecting(BoardAction.Move("a", BoardColumn.DONE))?.task("a")?.status)
        assertEquals(5L, snap.projecting(BoardAction.Move("a", BoardColumn.DONE))?.revision)
        assertEquals(999L, snap.projecting(BoardAction.Archive("a"), nowMillis = 999)?.task("a")?.archivedAt)
        val restored = snap.projecting(BoardAction.Restore("arch"))!!
        assertNull(restored.task("arch")?.archivedAt)
        assertNull(snap.projecting(BoardAction.Archive("arch")))
        assertNull(snap.projecting(BoardAction.Restore("a")))
        assertEquals(1, snap.projecting(BoardAction.Delete("a"))?.tasks?.size)
        assertNull(snap.projecting(BoardAction.Move("missing", BoardColumn.DONE)))
        assertNull(snap.projecting(BoardAction.Run("a")))
        assertNull(snap.projecting(BoardAction.Rerun("a")))
        assertNull(snap.projecting(BoardAction.Create("x", BoardNewTaskInput("X"))))
        val updated = snap.projecting(BoardAction.Update("a", BoardTaskPatch(title = "new")))
        assertEquals("new", updated?.task("a")?.title)
        assertEquals(5L, updated?.revision)
        assertNull(snap.projecting(BoardAction.SetSchedule("a", BoardSchedulePatch.enabled(false))))
        assertNull(snap.projecting(BoardAction.Settle("a")))
        assertNull(snap.projecting(BoardAction.ResetVerification("a")))
        assertNull(snap.projecting(BoardAction.RecordExternalOutcome("a", BoardExternalResult.FAILED, "human")))
    }

    @Test fun schedulePresetsCronValidationAndSummary() {
        val daily = BoardSchedulePreset.daily(9, 30)!!
        assertEquals("30 9 * * *", daily.cron)
        assertEquals("cron", daily.mode)
        assertEquals("30 9 * * *", daily.patch().cron)
        assertEquals(4, daily.patch(maxRuns = 4).maxRuns)
        assertNull(BoardSchedulePreset.daily(24, 0))
        assertNull(BoardSchedulePreset.daily(0, 60))

        val weekly = BoardSchedulePreset.weekly(BoardWeekday.MONDAY, 9, 30)!!
        assertEquals("30 9 * * 1", weekly.cron)
        assertEquals(BoardWeekday.SUNDAY, BoardWeekday.fromRaw(0))
        assertEquals(7, BoardWeekday.values().size)

        val once = BoardSchedulePreset.once(1757100000000L)
        assertEquals("once", once.mode)
        assertEquals(1757100000000L, once.patch(maxRuns = 5).at)
        assertNull(once.patch(maxRuns = 5).maxRuns)
        assertFalse(once.patch().toJson().containsKey("maxRuns"))

        assertTrue(BoardCron.isValid("30 9 * * 1"))
        assertTrue(BoardCron.isValid("*/15 0-23/2 1,15 * 1-5"))
        assertFalse(BoardCron.isValid("60 9 * * *"))
        assertFalse(BoardCron.isValid("0 24 * * *"))
        assertFalse(BoardCron.isValid("0 9 * *"))
        assertFalse(BoardCron.isValid("0 9 * * * extra"))
        assertFalse(BoardCron.isValid("0 9 5-2 * *"))
        assertTrue(BoardCron.isValid("0 9 * * 7"))
        assertEquals(setOf(0), BoardCron.parse("0 9 * * 7")?.daysOfWeek)
        assertEquals(setOf(0, 15, 30, 45), BoardCron.parse("*/15 * * * *")?.minuteField)

        val wkSummary = BoardCron.summary(BoardSchedule(enabled = true, cron = "30 9 * * 1"))
        assertEquals(BoardCronExpression.Summary.Weekly(BoardWeekday.MONDAY, 9, 30), wkSummary)
        assertEquals("Every Monday at 09:30", wkSummary.text)
        assertEquals("Every day at 09:30", BoardCron.summaryText(BoardSchedule(enabled = true, cron = "30 9 * * *")))
        assertEquals("Cron 0 */2 * * *", BoardCron.summaryText(BoardSchedule(enabled = true, cron = "0 */2 * * *")))
        assertTrue(BoardCron.summaryText(BoardSchedule(enabled = true, mode = "once", at = 1757100000000L)).startsWith("Once, "))

        val spent = BoardSchedule(enabled = false, cron = "0 9 * * *", runCount = 3, maxRuns = 3, endedReason = "limit")
        assertTrue(spent.isExhausted)
        val onceSch = BoardSchedule(enabled = true, mode = "once", at = 100, runCount = 1)
        assertEquals(1, onceSch.runBudget)
        assertEquals(100L, onceSch.plannedAt)
        assertTrue(onceSch.isExhausted)
        val legacy = BoardSchedule.parse(j("""{"enabled":true,"cron":"0 9 * * *"}"""))
        assertEquals("cron", legacy?.mode)
        assertEquals(legacy, BoardSchedule.parse(legacy!!.toJson()))
    }

    @Test fun actionAndCommandExactJsonShapes() {
        val full = BoardNewTaskInput(
            title = "Ship it", description = "the whole thing", prompt = "run the tests",
            parentId = "t0", workspaceId = "w1", mode = "coding", permission = "workspace-write",
            model = "acme/coder", reasoningEffort = "high", reuseSession = true, teamRun = false,
            goalRun = true, skipVerification = true,
            tags = listOf(BoardTag("ios", "Prefer Swift."), BoardTag("ui")),
            schedule = BoardScheduleRule(enabled = true, mode = "cron", cron = "30 9 * * 1", maxRuns = 4),
        )
        assertEquals(
            j("""{"kind":"create","id":"t9","input":{"title":"Ship it","description":"the whole thing","prompt":"run the tests","parentId":"t0","workspaceId":"w1","mode":"coding","permission":"workspace-write","model":"acme/coder","reasoningEffort":"high","reuseSession":true,"teamRun":false,"goalRun":true,"skipVerification":true,"tags":[{"name":"ios","promptPrefix":"Prefer Swift."},{"name":"ui"}],"schedule":{"enabled":true,"mode":"cron","cron":"30 9 * * 1","maxRuns":4}}}"""),
            BoardAction.Create("t9", full).toJson(),
        )

        assertEquals(
            j("""{"kind":"create","id":"t1","input":{"title":"Only text","description":"","prompt":""}}"""),
            BoardAction.createTask(BoardNewTaskInput("Only text"), id = "t1").toJson(),
        )
        assertEquals(
            j("""{"kind":"update","taskId":"t1","patch":{"tags":null}}"""),
            BoardAction.Update("t1", BoardTaskPatch(tags = BoardTagUpdate.Clear)).toJson(),
        )
        assertEquals(
            j("""{"kind":"update","taskId":"t1","patch":{"tags":null}}"""),
            BoardAction.Update("t1", BoardTaskPatch(tags = BoardTagUpdate.Set(emptyList()))).toJson(),
        )
        assertEquals(
            j("""{"kind":"update","taskId":"t1","patch":{"tags":[{"name":"ios"}]}}"""),
            BoardAction.Update("t1", BoardTaskPatch(tags = BoardTagUpdate.Set(listOf(BoardTag("ios"))))).toJson(),
        )
        assertEquals(j("""{"kind":"update","taskId":"t1","patch":{}}"""), BoardAction.Update("t1", BoardTaskPatch()).toJson())
        assertTrue(BoardTaskPatch().isEmpty)
        assertFalse(BoardTaskPatch(tags = BoardTagUpdate.Clear).isEmpty)

        val simple = listOf(
            BoardAction.Archive("t1") to """{"kind":"archive","taskId":"t1"}""",
            BoardAction.Restore("t1") to """{"kind":"restore","taskId":"t1"}""",
            BoardAction.Delete("t1") to """{"kind":"delete","taskId":"t1"}""",
            BoardAction.Settle("t1") to """{"kind":"settle","taskId":"t1"}""",
            BoardAction.Run("t1") to """{"kind":"run","taskId":"t1"}""",
            BoardAction.Rerun("t1") to """{"kind":"rerun","taskId":"t1"}""",
            BoardAction.ResetVerification("t1") to """{"kind":"reset-verification","taskId":"t1"}""",
            BoardAction.Move("t1", BoardColumn.DONE) to """{"kind":"move","taskId":"t1","status":"done"}""",
            BoardAction.SetSchedule("t1", BoardSchedulePatch.enabled(false)) to """{"kind":"set-schedule","taskId":"t1","patch":{"enabled":false}}""",
        )
        for ((action, expected) in simple) assertEquals(j(expected), action.toJson())

        assertEquals(
            j("""{"kind":"record-external-outcome","taskId":"t1","result":"succeeded","initiatedBy":"human","summary":"ok"}"""),
            BoardAction.RecordExternalOutcome("t1", BoardExternalResult.SUCCEEDED, "human", "ok").toJson(),
        )
        assertEquals(
            j("""{"kind":"record-external-outcome","taskId":"t1","result":"failed","initiatedBy":"agent"}"""),
            BoardAction.RecordExternalOutcome("t1", BoardExternalResult.FAILED, "agent", "   ").toJson(),
        )

        val c1 = BoardCommand(BoardAction.Move("t1", BoardColumn.TODO))
        val c2 = BoardCommand(BoardAction.Move("t1", BoardColumn.TODO))
        assertEquals(36, c1.requestId.length)
        assertEquals(c1.requestId, c1.requestId.lowercase())
        assertNotEquals(c1.requestId, c2.requestId)
        val expectedPayload = "{\"requestId\":\"" + c1.requestId + "\",\"action\":{\"kind\":\"move\",\"taskId\":\"t1\",\"status\":\"todo\"}}"
        assertEquals(j(expectedPayload), c1.payload)
        assertEquals("board.apply", ProtocolV1.Method.BOARD_APPLY)
    }

    @Test fun permissionLadderCatalogOnlyModelsAndHierarchyRules() {
        val choices = BoardRules.permissionChoices("read-only")
        assertEquals(listOf(true, false, false), choices.map { it.isSelectable })
        assertNotNull(choices[2].reason)
        assertEquals(listOf(true, true, true), BoardRules.permissionChoices(null).map { it.isSelectable })
        assertEquals(listOf(true, true, true), BoardRules.permissionChoices("custom-permission").map { it.isSelectable })
        assertEquals("Read only", BoardRules.permissionName("read-only"))
        assertEquals("Workspace write", BoardRules.permissionName("workspace-write"))
        assertEquals("Full access", BoardRules.permissionName("danger-full-access"))

        val opts = BoardOptions.parse(
            j("""{"verification":{"settings":{"enabled":true,"model":"acme/judge","reasoningEffort":"high"},"catalog":{"default":{"provider":"acme","model":"coder"},"groups":[{"id":"acme","name":"Acme","models":[{"id":"coder","name":"Coder","reasoning":{"efforts":[{"id":"low","name":"Low"},{"id":"high","name":"High"}],"defaultEffort":"high"}},{"id":"writer","name":"Writer"}]}]}},"meta":{"sessionDefaultPermission":"read-only","maxSubtaskDepth":1,"teamRunAvailable":false,"goalRunEnabled":true,"cardDefaults":{"model":"acme/coder"}}}"""),
        )!!
        assertEquals("read-only", opts.sessionDefaultPermission)
        assertEquals(1, opts.maxSubtaskDepth)
        assertEquals(false, opts.teamRunAvailable)
        assertEquals(true, opts.goalRunEnabled)
        assertEquals(listOf("acme/coder", "acme/writer"), BoardRules.modelOptions(opts.catalog).map { it.id })
        assertEquals(listOf("low", "high"), BoardRules.effortOptions(opts.catalog, "acme", "coder").map { it.id })
        assertTrue(BoardRules.effortOptions(opts.catalog, "acme", "writer").isEmpty())
        assertEquals("high", BoardRules.defaultEffortFor(opts.catalog, "acme", "coder"))
        assertTrue(BoardRules.isCatalogModel(opts.catalog, "acme", "coder"))
        assertFalse(BoardRules.isCatalogModel(opts.catalog, "acme", "ghost"))
        assertTrue(BoardRules.isCatalogModel(opts.catalog, "acme/coder"))
        assertTrue(BoardRules.isCatalogSelection(opts.catalog, "acme/coder", "high"))
        assertFalse(BoardRules.isCatalogSelection(opts.catalog, "acme/coder", "ultra"))
        assertFalse(BoardRules.isCatalogSelection(opts.catalog, "ghost/model", null))
        assertFalse(BoardRules.isCatalogEffort(opts.catalog, "acme", "writer", "high"))

        val root = BoardTask(id = "r", title = "R", status = "todo")
        val child = BoardTask(id = "c", title = "C", status = "todo", parentId = "r")
        val grand = BoardTask(id = "g", title = "G", status = "todo", parentId = "c")
        val snap = BoardSnapshot(revision = 1, tasks = listOf(root, child, grand))
        assertEquals(listOf("c"), BoardRules.children(snap, "r").map { it.id })
        assertEquals(mapOf("r" to 1, "c" to 1), BoardRules.childCounts(snap))
        assertEquals(0, BoardRules.levelOf(snap.tasks, root))
        assertEquals(1, BoardRules.levelOf(snap.tasks, child))
        assertEquals(2, BoardRules.levelOf(snap.tasks, grand))
        assertNull(BoardRules.subtaskRefusal(root, 1, snap.tasks))
        assertNull(BoardRules.subtaskRefusal(child, 2, snap.tasks))
        assertNotNull(BoardRules.subtaskRefusal(child, 1, snap.tasks))
        assertNotNull(BoardRules.subtaskRefusal(child, 1))
        assertNotNull(BoardRules.subtaskRefusal(grand, 2, snap.tasks))

        val cycleA = BoardTask(id = "ca", title = "A", status = "todo", parentId = "cb")
        val cycleB = BoardTask(id = "cb", title = "B", status = "todo", parentId = "ca")
        assertTrue(BoardRules.levelOf(listOf(cycleA, cycleB), cycleA) < 10)

        assertEquals(BoardAction.Run("r"), BoardRules.launch(root))
        val withEnded = root.copy(executions = listOf(BoardExecution(id = "e1", startedAt = 1, endedAt = 2)))
        assertEquals(BoardAction.Rerun("r"), BoardRules.launch(withEnded))
        val openExec = root.copy(executions = listOf(BoardExecution(id = "e2", startedAt = 1)))
        assertNull(BoardRules.launch(openExec))
        assertNotNull(BoardRules.launchRefusal(openExec))

        assertEquals(BoardRules.EmptyReason.UNAVAILABLE, BoardRules.emptyReason(true, false, false, false, 0, 0))
        assertEquals(BoardRules.EmptyReason.READING, BoardRules.emptyReason(false, true, false, false, 0, 0))
        assertEquals(BoardRules.EmptyReason.NOT_PAIRED, BoardRules.emptyReason(false, false, true, false, 0, 0))
        assertEquals(BoardRules.EmptyReason.NOT_CONNECTED, BoardRules.emptyReason(false, false, false, false, 0, 0))
        assertEquals(BoardRules.EmptyReason.HIDDEN_SUBTASKS, BoardRules.emptyReason(false, true, true, true, 2, 3))
        assertEquals(BoardRules.EmptyReason.NO_CARDS, BoardRules.emptyReason(false, true, true, true, 0, 0))
        assertEquals(BoardRules.EmptyReason.EMPTY_SLICE, BoardRules.emptyReason(false, true, true, true, 0, 3))
    }

    @Test fun boardFilterSlicesAndRowMergeDeltaSemantics() {
        val snap = BoardSnapshot(
            revision = 1,
            tasks = listOf(
                BoardTask(id = "p", title = "Parent", status = "todo"),
                BoardTask(id = "s", title = "Sub", status = "todo", parentId = "p"),
                BoardTask(id = "archSub", title = "ArchSub", status = "todo", parentId = "p", archivedAt = 5),
            ),
        )
        val groups = snap.groups(BoardQuery(includeArchived = true))
        assertEquals(listOf("p"), BoardRules.cards(groups, BoardFilter.ALL, showsSubtasks = false).map { it.id })
        assertEquals(1, BoardRules.hiddenSubtaskCount(groups, BoardFilter.ALL))
        assertEquals(2, BoardRules.cards(groups, BoardFilter.ALL, showsSubtasks = true).size)
        assertEquals(1, BoardRules.counts(snap, showsSubtasks = false)[BoardFilter.ALL])
        assertEquals(2, BoardRules.counts(snap, showsSubtasks = true)[BoardFilter.ALL])

        val a = BoardTask("a", "a", status = "todo")
        val b = BoardTask("b", "b", status = "todo")
        val a2 = a.copy(title = "a2")
        val merged = RowMerge.merge(listOf(a, b), listOf(a2))
        assertEquals(listOf("a"), merged.rows.map { it.id })
        assertEquals(setOf("a"), merged.changed)
        assertEquals(setOf("b"), merged.dropped)

        val removedWins = RowMerge.applyDelta(listOf(a, b), listOf(a2), listOf("a"))
        assertEquals(listOf("b"), removedWins.rows.map { it.id })
        assertEquals(setOf("a"), removedWins.removed)
        assertTrue(removedWins.unknown.isEmpty())

        val newArrival = RowMerge.applyDelta(listOf(a), listOf(b), emptyList())
        assertEquals(listOf("a", "b"), newArrival.rows.map { it.id })
        assertEquals(listOf("b"), newArrival.unknown)

        // Delta-capable clients read the reset rows once under `tasks`; the host no longer copies them into `snapshot`.
        val rowsOnly = BoardAnswer.parse(j("""{"mode":"reset","token":"t1","revision":5,"tasks":[{"id":"a","status":"todo"},{"id":"b","status":"done"}]}"""))!!
        val reset = rowsOnly.body as BoardAnswer.Body.Reset
        assertEquals(listOf("a", "b"), reset.snapshot.tasks.map { it.id })
        assertEquals(5L, reset.snapshot.revision)
        assertEquals("t1", rowsOnly.frame.token)
        // Older hosts still send the reset inside `snapshot` and omit `tasks`; both shapes must load.
        val older = BoardAnswer.parse(j("""{"mode":"reset","token":"","revision":2,"snapshot":{"revision":2,"tasks":[{"id":"a","status":"todo"}]}}"""))!!
        assertEquals(listOf("a"), (older.body as BoardAnswer.Body.Reset).snapshot.tasks.map { it.id })
        val legacy = BoardAnswer.parse(j("""{"snapshot":{"revision":2,"tasks":[{"id":"a","status":"todo"}]}}"""))!!
        assertTrue(legacy.body is BoardAnswer.Body.Reset)
        assertEquals("", legacy.frame.token)
        val delta = BoardAnswer.parse(j("""{"mode":"delta","token":"t2","revision":3,"changed":[{"id":"a","status":"done"}],"removed":[]}"""))!!
        assertTrue(delta.body is BoardAnswer.Body.Delta)
        assertEquals(3L, (delta.body as BoardAnswer.Body.Delta).delta.revision)
    }
}
