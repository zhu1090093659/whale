package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.WireJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class HotfixBoardTransport : BoardTransport {
    val snapshotSteps = ArrayList<suspend () -> JsonObject>()
    val applySteps = ArrayList<suspend () -> JsonObject>()
    val optionSteps = ArrayList<suspend () -> JsonObject>()
    val snapshotCalls = ArrayList<String?>()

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
        val step = synchronized(optionSteps) { if (optionSteps.isEmpty()) null else optionSteps.removeAt(0) }
            ?: throw BridgeRequestFailure.NotConnected
        return step()
    }

    override suspend fun applyBoard(command: BoardCommand): JsonObject {
        val step = synchronized(applySteps) { if (applySteps.isEmpty()) null else applySteps.removeAt(0) }
            ?: throw BridgeRequestFailure.NotConnected
        return step()
    }
}

class BoardModelHotfixTest {
    private fun j(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject

    private fun task(
        id: String = "t1",
        title: String = "Title " + id,
        model: String? = null,
        effort: String? = null,
    ) = BoardTask(
        id = id,
        title = title,
        status = "todo",
        model = model,
        reasoningEffort = effort,
    )

    private fun resetBody(rev: Long, token: String = "", tasks: List<BoardTask>): JsonObject = buildJsonObject {
        put("mode", "reset")
        put("token", token)
        put("revision", rev)
        put("snapshot", BoardSnapshot(rev, tasks).toJson())
    }

    private fun applyReply(rev: Long, tasks: List<BoardTask>): JsonObject = buildJsonObject {
        put("revision", rev)
        put("snapshot", BoardSnapshot(rev, tasks).toJson())
    }

    private fun deltaBody(rev: Long, token: String, changed: List<BoardTask>): JsonObject = buildJsonObject {
        put("mode", "delta")
        put("token", token)
        put("revision", rev)
        putJsonArray("changed") { changed.forEach { add(it.toJson()) } }
        putJsonArray("removed") {}
    }

    private fun catalogJson(provider: String, model: String): String =
        """{"default":{"provider":"$provider","model":"$model"},"groups":[{"id":"$provider","name":"$provider","models":[{"id":"$model","name":"$model"}]}]}"""

    @Test
    fun boardOptionsPrefersTopLevelCatalogAndFallsBackToLegacyVerification() = runTest {
        val f = HotfixBoardTransport()
        f.optionSteps.add {
            j("""{"catalog":${catalogJson("acme", "coder")},"verification":{"settings":{"enabled":true},"catalog":${catalogJson("legacy", "judge")}},"meta":{"sessionDefaultPermission":"read-only","cardDefaults":{"model":"acme/coder"}}}""")
        }
        val s = BoardStore(f)
        assertTrue(s.loadOptions())
        assertEquals(listOf("acme/coder"), s.modelOptions.map { it.id })
        assertEquals("read-only", s.sessionDefaultPermission)
        assertEquals("acme/coder", s.cardDefaults?.model)
        assertEquals("legacy/judge", s.options?.acceptance?.catalog?.defaultRoute?.qualifiedModel)

        f.optionSteps.add { j("""{"verification":{"catalog":${catalogJson("legacy", "judge")}}}""") }
        assertTrue(s.loadOptions())
        assertEquals(listOf("legacy/judge"), s.modelOptions.map { it.id })

        // Explicit catalog:null from a host whose catalog is unavailable stays null and never
        // becomes a fake empty whitelist that blocks the user's model pin.
        f.optionSteps.add { j("""{"catalog":null,"verification":{"catalog":null},"meta":{"maxSubtaskDepth":1}}""") }
        assertTrue(s.loadOptions())
        assertNull(s.catalog)
        assertTrue(BoardRules.isCatalogSelection(s.catalog, "acme/coder", "high"))
        assertTrue(BoardRules.isCatalogSelection(s.catalog, "acme/coder", null))
        assertEquals(1, s.maxSubtaskDepth)
    }

    @Test
    fun modelPatchOmitsEffortAndNewCardOptsIntoDefaults() {
        val catalog = BoardModelCatalog.parse(j(catalogJson("acme", "coder")))
        val modelOnly = BoardRules.modelPatch("acme", "coder")
        assertEquals("acme/coder", modelOnly.model)
        assertNull(modelOnly.reasoningEffort)
        assertFalse(modelOnly.toJson().containsKey("reasoningEffort"))
        assertEquals("""{"model":"acme/coder"}""", modelOnly.toJson().toString())
        assertTrue(catalog.groups.isNotEmpty())

        val input = BoardNewTaskInput(
            title = "Pin model",
            prompt = "Run",
            model = "acme/coder",
            applyCardDefaults = true,
        )
        val json = input.toJson()
        assertEquals("acme/coder", json["model"]?.jsonPrimitive?.content)
        assertEquals("true", json["applyCardDefaults"]?.jsonPrimitive?.content)
        assertFalse(BoardNewTaskInput("plain").toJson().containsKey("applyCardDefaults"))
    }

    @Test
    fun updateProjectsOptimisticallyAndKeepsTokenWhenApplyReplyHasNoToken() = runTest {
        val f = HotfixBoardTransport()
        f.snapshotSteps.add { resetBody(5, token = "tok-5", tasks = listOf(task(model = "acme/old", effort = "high"))) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        f.applySteps.add {
            entered.complete(Unit)
            gate.await()
            applyReply(6, listOf(task(model = "acme/new", effort = "high")))
        }
        f.snapshotSteps.add { deltaBody(7, token = "tok-7", changed = listOf(task(model = "acme/new", effort = "high"))) }
        val s = BoardStore(f, clock = { 999_000L })
        s.load()
        val patch = BoardTaskPatch(model = "acme/new")
        val job = async { s.apply(BoardAction.Update("t1", patch)) }
        entered.await()
        runCurrent()
        assertEquals("acme/new", s.task("t1")?.model)
        assertEquals("high", s.task("t1")?.reasoningEffort)
        assertEquals(999_000L, s.task("t1")?.updatedAt)
        assertEquals(5L, s.revision)
        gate.complete(Unit)
        assertTrue(job.await())
        assertEquals(6L, s.revision)

        s.load()
        assertEquals(listOf<String?>(null, "tok-5"), f.snapshotCalls)
        assertEquals(7L, s.revision)
    }

    @Test
    fun olderApplyReplyAndRollbackDoNotRegressRevisionOrNewerHostState() = runTest {
        val f = HotfixBoardTransport()
        f.snapshotSteps.add { resetBody(5, token = "tok-5", tasks = listOf(task(title = "Before"))) }
        f.snapshotSteps.add { resetBody(5, token = "tok-5b", tasks = listOf(task(title = "Host concurrent"))) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        f.applySteps.add {
            entered.complete(Unit)
            gate.await()
            throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.BOARD_REFUSED, "nope"))
        }
        val s = BoardStore(f)
        s.load()
        val job = async { s.apply(BoardAction.Update("t1", BoardTaskPatch(title = "Optimistic"))) }
        entered.await()
        runCurrent()
        assertEquals("Optimistic", s.task("t1")?.title)

        // Concurrent refetch at the SAME ledger revision replaces state; failed apply must not
        // roll that newer host state back just because its numeric revision matches.
        s.load()
        assertEquals("Host concurrent", s.task("t1")?.title)
        gate.complete(Unit)
        assertFalse(job.await())
        assertEquals("Host concurrent", s.task("t1")?.title)
        assertEquals(5L, s.revision)

        // A late older apply response must neither replace revision 5 nor overwrite its token.
        f.applySteps.add { applyReply(4, listOf(task(title = "Stale apply"))) }
        f.snapshotSteps.add { deltaBody(6, token = "tok-6", changed = listOf(task(title = "After delta"))) }
        assertTrue(s.apply(BoardAction.Update("t1", BoardTaskPatch(title = "Host concurrent"))))
        assertEquals(5L, s.revision)
        s.load()
        assertEquals(listOf<String?>(null, "tok-5", "tok-5b"), f.snapshotCalls)
        assertEquals(6L, s.revision)
    }
}
