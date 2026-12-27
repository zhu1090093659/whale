@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.WireJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeBoardTransport : BoardTransport {
    val snapshotSteps = ArrayList<suspend () -> JsonObject>()
    val applySteps = ArrayList<suspend () -> JsonObject>()
    val optionSteps = ArrayList<suspend () -> JsonObject>()
    val snapshotCalls = ArrayList<String?>()
    val applyCalls = ArrayList<BoardCommand>()
    var optionCalls = 0

    override suspend fun boardSnapshot(): JsonObject = boardSnapshot(null).payload

    override suspend fun boardSnapshot(since: String?): WireAnswer {
        val step = synchronized(snapshotSteps) {
            snapshotCalls.add(since)
            if (snapshotSteps.isEmpty()) null else snapshotSteps.removeAt(0)
        } ?: throw BridgeRequestFailure.NotConnected
        val body = step()
        return WireAnswer(body, body.toString().toByteArray(Charsets.UTF_8).size)
    }

    override suspend fun boardOptions(): JsonObject {
        val step = synchronized(optionSteps) {
            optionCalls++
            if (optionSteps.isEmpty()) null else optionSteps.removeAt(0)
        } ?: throw BridgeRequestFailure.NotConnected
        return step()
    }

    override suspend fun applyBoard(command: BoardCommand): JsonObject {
        val step = synchronized(applySteps) {
            applyCalls.add(command)
            if (applySteps.isEmpty()) null else applySteps.removeAt(0)
        } ?: throw BridgeRequestFailure.NotConnected
        return step()
    }
}

class BoardStoreTest {
    private fun j(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject

    private fun task(id: String, status: String = "todo", archivedAt: Long? = null) =
        BoardTask(id = id, title = "Title " + id, status = status, archivedAt = archivedAt)

    private fun resetBody(rev: Long, token: String = "", tasks: List<BoardTask>): JsonObject = buildJsonObject {
        put("mode", "reset")
        put("token", token)
        put("revision", rev)
        put("snapshot", BoardSnapshot(rev, tasks).toJson())
    }

    private fun deltaBody(rev: Long?, token: String, changed: List<BoardTask>, removed: List<String>): JsonObject =
        buildJsonObject {
            put("mode", "delta")
            put("token", token)
            if (rev != null) put("revision", rev)
            putJsonArray("changed") { changed.forEach { add(it.toJson()) } }
            putJsonArray("removed") { removed.forEach { add(JsonPrimitive(it)) } }
        }

    @Test fun loadAvailabilityOptionsAndQueryFiltering() = runTest {
        val f1 = FakeBoardTransport()
        f1.snapshotSteps.add { resetBody(3, tasks = listOf(task("t1", "todo"))) }
        val s1 = BoardStore(f1)
        s1.load()
        assertTrue(s1.state.value.isLoaded)
        assertEquals(StoreAvailability.Available, s1.state.value.availability)
        assertEquals(3L, s1.revision)
        assertEquals(listOf(BoardColumn.BACKLOG, BoardColumn.TODO, BoardColumn.RUNNING, BoardColumn.DONE, BoardColumn.FAILED), s1.groups.map { it.column })
        assertEquals(1, s1.groups[1].tasks.size)
        assertEquals(1, f1.snapshotCalls.size)

        val f2 = FakeBoardTransport()
        f2.snapshotSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.UNKNOWN_METHOD, "no board")) }
        val s2 = BoardStore(f2)
        s2.load()
        assertEquals(StoreAvailability.Unavailable(ProtocolV1.Code.UNKNOWN_METHOD), s2.availability)
        assertTrue(s2.availability.isUnavailable)
        assertNull(s2.errorMessage)
        assertNull(s2.snapshot)

        val f3 = FakeBoardTransport()
        f3.snapshotSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.BOARD_UNAVAILABLE, "snapshot exploded")) }
        val s3 = BoardStore(f3)
        s3.load()
        assertEquals(StoreAvailability.Unknown, s3.availability)
        assertEquals("board.snapshot: board-unavailable — snapshot exploded", s3.errorMessage)
        assertFalse(s3.isLoaded)

        val f4 = FakeBoardTransport()
        f4.snapshotSteps.add {
            resetBody(2, tasks = listOf(
                BoardTask("ios", "ios", status = "todo", tags = listOf(BoardTag("ios"))),
                BoardTask("web", "web", status = "todo", tags = listOf(BoardTag("web"))),
                BoardTask("old", "old", status = "todo", tags = listOf(BoardTag("ios")), archivedAt = 100),
            ))
        }
        val s4 = BoardStore(f4)
        s4.load()
        assertEquals(listOf("ios", "web"), s4.groups[1].tasks.map { it.id })
        assertEquals(1, s4.archivedCount)
        s4.updateQuery { it.copy(tag = "ios") }
        assertEquals(listOf("ios"), s4.state.value.groups[1].tasks.map { it.id })
        s4.setQuery(BoardQuery(includeArchived = true))
        assertEquals(listOf("ios", "web", "old"), s4.groups[1].tasks.map { it.id })
        s4.setQuery(BoardQuery(needle = "WEB"))
        assertEquals(listOf("web"), s4.groups[1].tasks.map { it.id })

        val f5 = FakeBoardTransport()
        f5.optionSteps.add {
            j("""{"verification":{"catalog":{"groups":[{"id":"acme","name":"Acme","models":[{"id":"coder","name":"Coder","reasoning":{"efforts":[{"id":"low","name":"Low"},{"id":"high","name":"High"}],"defaultEffort":"high"}}]}]}},"meta":{"sessionDefaultPermission":"read-only","maxSubtaskDepth":1,"teamRunAvailable":false,"goalRunEnabled":true}}""")
        }
        val s5 = BoardStore(f5)
        assertTrue(s5.loadOptions())
        assertEquals(StoreAvailability.Available, s5.availability)
        assertEquals(listOf("acme/coder"), s5.modelOptions.map { it.id })
        assertEquals(listOf("low", "high"), s5.effortOptions("acme", "coder").map { it.id })
        assertEquals(listOf(true, false, false), s5.permissionChoices.map { it.isSelectable })
        assertEquals(1, s5.maxSubtaskDepth)
        assertFalse(s5.teamRunAvailable!!)
        assertTrue(s5.goalRunEnabled!!)
        assertEquals(1, f5.optionCalls)
    }

    @Test fun optimisticApplyRollbackAndFreshIdempotencyKeys() = runTest {
        val f1 = FakeBoardTransport()
        f1.snapshotSteps.add { resetBody(3, tasks = listOf(task("t1", "todo"))) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        f1.applySteps.add {
            entered.complete(Unit)
            gate.await()
            resetBody(4, tasks = listOf(task("t1", "done")))
        }
        val s1 = BoardStore(f1)
        s1.load()
        val w1 = async { s1.apply(BoardAction.Move("t1", BoardColumn.DONE)) }
        entered.await()
        runCurrent()
        assertEquals("done", s1.snapshot?.task("t1")?.status)
        assertEquals(3L, s1.revision)
        assertTrue(s1.applying)
        assertFalse(s1.apply(BoardAction.Archive("t1")))
        assertEquals(OrchestrationText.BOARD_BUSY, s1.errorMessage)
        assertEquals(1, f1.applyCalls.size)
        gate.complete(Unit)
        assertTrue(w1.await())
        assertEquals(4L, s1.revision)
        assertFalse(s1.applying)
        assertNull(s1.errorMessage)
        assertEquals("move", f1.applyCalls[0].action.kind)

        f1.applySteps.add { resetBody(5, tasks = listOf(task("t1", "todo"))) }
        assertTrue(s1.apply(BoardAction.Move("t1", BoardColumn.TODO)))
        assertTrue(f1.applyCalls[0].requestId != f1.applyCalls[1].requestId)
        assertEquals(36, f1.applyCalls[1].requestId.length)

        val f2 = FakeBoardTransport()
        f2.snapshotSteps.add { resetBody(5, tasks = listOf(task("t1", "todo"))) }
        val gate2 = CompletableDeferred<Unit>()
        val entered2 = CompletableDeferred<Unit>()
        f2.applySteps.add {
            entered2.complete(Unit)
            gate2.await()
            throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.BOARD_REFUSED, "archived task is read-only"))
        }
        val s2 = BoardStore(f2)
        s2.load()
        val w2 = async { s2.applyDetailed(BoardAction.Archive("t1")) }
        entered2.await()
        runCurrent()
        assertTrue(s2.snapshot?.task("t1")?.isArchived == true)
        gate2.complete(Unit)
        val outcome = w2.await()
        assertTrue(outcome is BoardWriteOutcome.Refused)
        val refused = outcome as BoardWriteOutcome.Refused
        assertEquals("board-refused", refused.failure.code)
        assertEquals("archived task is read-only", refused.failure.message)
        assertFalse(s2.snapshot?.task("t1")?.isArchived == true)
        assertEquals(5L, s2.revision)
        assertEquals("board.apply archive: board-refused — archived task is read-only", s2.errorMessage)
        assertEquals(listOf("t1"), s2.groups[1].tasks.map { it.id })
        assertFalse(s2.applying)
    }

    @Test fun runIsNotOptimisticallyProjectedAndUnreadableReplyRollsBack() = runTest {
        val f = FakeBoardTransport()
        f.snapshotSteps.add { resetBody(3, tasks = listOf(task("t1", "todo"))) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        f.applySteps.add {
            entered.complete(Unit)
            gate.await()
            j("""{"revision":4,"snapshot":{"revision":4,"tasks":[{"id":"t1","status":"todo","executions":[{"id":"e1","startedAt":1}]}]}}""")
        }
        val s = BoardStore(f)
        s.load()
        val w = async { s.apply(BoardAction.Run("t1")) }
        entered.await()
        runCurrent()
        assertTrue(s.applying)
        assertFalse(s.snapshot?.task("t1")?.hasOpenExecution == true)
        gate.complete(Unit)
        assertTrue(w.await())
        assertEquals(4L, s.revision)
        assertTrue(s.snapshot?.task("t1")?.hasOpenExecution == true)

        val f2 = FakeBoardTransport()
        f2.snapshotSteps.add { resetBody(5, tasks = listOf(task("t1", "todo"))) }
        f2.applySteps.add { j("""{"ok":true}""") }
        val s2 = BoardStore(f2)
        s2.load()
        assertFalse(s2.apply(BoardAction.Archive("t1")))
        assertEquals(5L, s2.revision)
        assertFalse(s2.snapshot?.task("t1")?.isArchived == true)
        assertEquals(OrchestrationText.boardApplyMissingSnapshot("archive"), s2.errorMessage)
    }

    @Test fun rollbackDoesNotClobberNewerRevisionFromConcurrentRefetch() = runTest {
        val f = FakeBoardTransport()
        f.snapshotSteps.add { resetBody(5, tasks = listOf(task("t1", "todo"))) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        f.applySteps.add {
            entered.complete(Unit)
            gate.await()
            throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.BOARD_REFUSED, "host refused"))
        }
        f.snapshotSteps.add { resetBody(6, tasks = listOf(task("t1", "done"))) }
        val s = BoardStore(f)
        s.load()
        val w = async { s.apply(BoardAction.Archive("t1")) }
        entered.await()
        runCurrent()
        s.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{"revision":6}"""))
        assertEquals(6L, s.revision)
        gate.complete(Unit)
        assertFalse(w.await())
        assertEquals(6L, s.revision)
        assertEquals("done", s.snapshot?.task("t1")?.status)
        assertEquals("board.apply archive: board-refused — host refused", s.errorMessage)
    }

    @Test fun boardChangedAlignmentAndLagCatchUp() = runTest {
        val f1 = FakeBoardTransport()
        f1.snapshotSteps.add { resetBody(5, tasks = listOf(task("t1", "todo"))) }
        f1.snapshotSteps.add { resetBody(6, tasks = listOf(task("t1", "done"))) }
        val s1 = BoardStore(f1)
        s1.load()
        s1.noteEvent(ProtocolV1.Topic.SESSION_DELTA, j("""{"revision":99}"""))
        s1.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{}"""))
        s1.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{"revision":42.0}"""))
        s1.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{"revision":5}"""))
        assertEquals(1, f1.snapshotCalls.size)
        s1.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{"revision":6}"""))
        assertEquals(2, f1.snapshotCalls.size)
        assertEquals(6L, s1.revision)
        assertEquals("done", s1.task("t1")?.status)

        val f2 = FakeBoardTransport()
        f2.snapshotSteps.add { resetBody(5, tasks = listOf(task("t1", "todo"))) }
        f2.snapshotSteps.add { resetBody(4, tasks = listOf(task("t1", "backlog"))) }
        val s2 = BoardStore(f2)
        s2.load()
        s2.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{"revision":6}"""))
        assertEquals(5L, s2.revision)
        assertEquals("todo", s2.task("t1")?.status)

        val f3 = FakeBoardTransport()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        f3.snapshotSteps.add {
            entered.complete(Unit)
            gate.await()
            resetBody(6, tasks = listOf(task("t1", "todo")))
        }
        f3.snapshotSteps.add { resetBody(7, tasks = listOf(task("t1", "done"))) }
        val s3 = BoardStore(f3)
        val loading = async { s3.load() }
        entered.await()
        runCurrent()
        // Event arrives during in-flight load: it must be caught up by the active refresh loop.
        val ev = async { s3.noteEvent(ProtocolV1.Topic.BOARD_CHANGED, j("""{"revision":7}""")) }
        runCurrent()
        gate.complete(Unit)
        loading.await()
        ev.await()
        assertEquals(7L, s3.revision)
        assertEquals("done", s3.task("t1")?.status)
        assertEquals(2, f3.snapshotCalls.size)
    }

    @Test fun sinceTokenDeltaMergeAndUnknownDeltaRecovery() = runTest {
        val f = FakeBoardTransport()
        f.snapshotSteps.add { resetBody(3, token = "tok-3", tasks = listOf(task("t1", "todo"))) }
        f.snapshotSteps.add {
            deltaBody(4, token = "tok-4", changed = listOf(task("t1", "done")), removed = emptyList())
        }
        f.snapshotSteps.add {
            deltaBody(5, token = "tok-5", changed = emptyList(), removed = listOf("t1"))
        }
        f.snapshotSteps.add {
            deltaBody(6, token = "tok-6", changed = listOf(task("ghost", "todo")), removed = emptyList())
        }
        f.snapshotSteps.add { resetBody(6, token = "tok-6b", tasks = listOf(task("t2", "todo"))) }
        val s = BoardStore(f)
        s.load()
        assertEquals(listOf<String?>(null), f.snapshotCalls)
        s.load()
        assertEquals(listOf<String?>(null, "tok-3"), f.snapshotCalls)
        assertEquals("done", s.task("t1")?.status)
        assertEquals(4L, s.revision)
        s.load()
        assertNull(s.task("t1"))
        assertEquals(5L, s.revision)
        s.load()
        assertEquals(listOf<String?>(null, "tok-3", "tok-4", "tok-5", null), f.snapshotCalls)
        assertEquals(listOf("t2"), s.snapshot?.tasks?.map { it.id })
        assertEquals(6L, s.revision)

        val f2 = FakeBoardTransport()
        f2.snapshotSteps.add { resetBody(3, token = "t3", tasks = listOf(task("t1"))) }
        f2.snapshotSteps.add { deltaBody(null, token = "bad", changed = emptyList(), removed = emptyList()) }
        f2.snapshotSteps.add { deltaBody(null, token = "bad2", changed = emptyList(), removed = emptyList()) }
        val s2 = BoardStore(f2)
        s2.load()
        s2.refresh()
        assertEquals(OrchestrationText.BOARD_DELTA_NO_REVISION, s2.errorMessage)
        assertEquals(3L, s2.revision)
    }

    @Test fun deltaWithoutRevisionReasksOnceThenReportsError() = runTest {
        val f = FakeBoardTransport()
        f.snapshotSteps.add { resetBody(3, token = "t3", tasks = listOf(task("t1"))) }
        f.snapshotSteps.add { deltaBody(null, token = "bad", changed = emptyList(), removed = emptyList()) }
        f.snapshotSteps.add { deltaBody(null, token = "bad2", changed = emptyList(), removed = emptyList()) }
        val s = BoardStore(f)
        s.load()
        s.refresh()
        assertEquals(OrchestrationText.BOARD_DELTA_NO_REVISION, s.errorMessage)
        assertEquals(3L, s.revision)
        assertEquals(listOf<String?>(null, "t3", null), f.snapshotCalls)
    }

    @Test fun freshLiveConnectionLoadsSnapshotAndOptionsWithoutLaunchCache() = runTest {
        val fake = FakeBoardTransport()
        fake.snapshotSteps.add { resetBody(3, tasks = listOf(task("t1"))) }
        fake.optionSteps.add { j("""{"meta":{"sessionDefaultPermission":"workspace-write"}}""") }
        val link = kotlinx.coroutines.flow.MutableStateFlow<LinkState>(LinkState.Connecting)
        val store = BoardStore(fake, signals = MutableSharedFlow(), linkFlow = link)
        store.start(backgroundScope)
        runCurrent()
        assertEquals(0, fake.snapshotCalls.size)
        assertEquals(0, fake.optionCalls)

        link.value = LinkState.Live(paired = true)
        advanceUntilIdle()
        runCurrent()

        assertEquals(1, fake.snapshotCalls.size)
        assertEquals(1, fake.optionCalls)
        assertTrue(store.isLoaded)
        assertEquals("workspace-write", store.state.value.sessionDefaultPermission)
        assertNull(store.errorMessage)
        store.stop()
    }

    @Test fun eventBroadcastSupportsMultipleStoresAndIndependentStop() = runTest {
        val sharedSignals = MutableSharedFlow<BridgeSignal>()
        val f1 = FakeBoardTransport()
        val f2 = FakeBoardTransport()
        for (f in listOf(f1, f2)) {
            f.snapshotSteps.add { resetBody(5, token = "a5", tasks = listOf(task("t1", "todo"))) }
            f.snapshotSteps.add { resetBody(6, token = "b6", tasks = listOf(task("t1", "done"))) }
            f.snapshotSteps.add { resetBody(7, token = "c7", tasks = listOf(task("t1", "done"))) }
            f.snapshotSteps.add { resetBody(8, token = "d8", tasks = listOf(task("t1", "done"))) }
        }
        val s1 = BoardStore(f1, signals = sharedSignals)
        val s2 = BoardStore(f2, signals = sharedSignals)
        s1.load()
        s2.load()
        s1.start(backgroundScope)
        s2.start(backgroundScope)
        runCurrent()

        sharedSignals.emit(
            BridgeSignal.Event(seq = 2, topic = ProtocolV1.Topic.BOARD_CHANGED, payload = buildJsonObject { put("revision", 6) }),
        )
        advanceUntilIdle()
        runCurrent()
        assertEquals(6L, s1.revision)
        assertEquals(6L, s2.revision)

        // A sequence gap triggers a baseline pull on both stores without blocking the flow.
        sharedSignals.emit(BridgeSignal.Gap(expected = 3, received = 4))
        advanceUntilIdle()
        runCurrent()
        assertEquals(7L, s1.revision)
        assertEquals(7L, s2.revision)

        s1.stop()
        runCurrent()
        sharedSignals.emit(
            BridgeSignal.Event(seq = 5, topic = ProtocolV1.Topic.BOARD_CHANGED, payload = buildJsonObject { put("revision", 8) }),
        )
        advanceUntilIdle()
        runCurrent()
        assertEquals(7L, s1.revision)
        assertEquals(8L, s2.revision)
        assertTrue(backgroundScope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true)
    }
}
