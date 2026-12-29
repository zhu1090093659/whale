package dev.dsh.whale.ops

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.JobScope
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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

internal class FakeOpsTransport(
    initialCaps: Set<String> = emptySet(),
    initialLink: LinkState = LinkState.Live(paired = true),
) : OpsTransport {
    override val capabilities = MutableStateFlow(initialCaps)
    override val link = MutableStateFlow<LinkState>(initialLink)
    private val signalBus = MutableSharedFlow<BridgeSignal>(replay = 8, extraBufferCapacity = 128)
    override val signals: Flow<BridgeSignal> = signalBus

    val calls = mutableListOf<Pair<String, JsonObject>>()
    var handler: suspend (String, JsonObject) -> JsonElement = { _, _ -> JsonObject(emptyMap()) }

    override suspend fun requestElement(method: String, payload: JsonObject): JsonElement {
        synchronized(calls) { calls.add(method to payload) }
        return handler(method, payload)
    }

    suspend fun emit(signal: BridgeSignal) = signalBus.emit(signal)
    fun callCount(method: String): Int = synchronized(calls) { calls.count { it.first == method } }
    fun callsFor(method: String): List<JsonObject> = synchronized(calls) { calls.filter { it.first == method }.map { it.second } }
}

private suspend fun eventually(timeoutMs: Long = 4_000L, condition: () -> Boolean) {
    withTimeout(timeoutMs) {
        while (!condition()) delay(25L)
    }
}

private fun objOf(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in pairs) {
        when (v) {
            null -> put(k, JsonNull)
            is String -> put(k, v)
            is Int -> put(k, v)
            is Long -> put(k, v)
            is Boolean -> put(k, v)
            is JsonObject -> put(k, v)
            is JsonArray -> put(k, v)
        }
    }
}

class OpsStoresTest {

    @Test fun jobOutputCursorFollowAndSingleAttemptKill() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.JOBS, OpsCapability.JOBS_OUTPUT, OpsCapability.JOBS_KILL))
        var page2 = false
        transport.handler = { method, payload ->
            when (method) {
                OpsMethod.JOBS_LIST -> objOf(
                    "scope" to "session", "sessionId" to "s1",
                    "jobs" to JsonArray(listOf(objOf("id" to "j1", "kind" to "command", "label" to "build", "status" to "running")))
                )
                OpsMethod.JOBS_OUTPUT -> {
                    val from = payload.long("from")
                    if (from == null) objOf(
                        "jobId" to "j1", "from" to 0, "next" to 5, "bytes" to 5, "eof" to false,
                        "chunks" to JsonArray(listOf(objOf("at" to 0, "text" to "abcde")))
                    ) else {
                        assertEquals(5L, from)
                        objOf(
                            "jobId" to "j1", "from" to 5, "next" to 10, "bytes" to 10, "eof" to true,
                            "chunks" to JsonArray(listOf(objOf("at" to 3, "text" to "defghij")))
                        )
                    }
                }
                OpsMethod.JOBS_KILL -> throw BridgeRequestFailure.Disconnected(OpsMethod.JOBS_KILL)
                else -> objOf()
            }
        }
        val store = JobOpsStore(transport)
        try {
            store.loadJobs(JobScope.SESSION, "s1")
            assertEquals(1, store.state.value.jobs.size)
            store.openJob(store.state.value.jobs[0], "s1")
            assertEquals("abcde", store.state.value.outputText)
            store.loadMoreOutput()
            assertEquals("abcdefghij", store.state.value.outputText)
            assertTrue(store.state.value.outputEof)
            assertEquals(5L, transport.callsFor(OpsMethod.JOBS_OUTPUT).last().long("from"))

            val receipt = store.kill()
            assertNull(receipt)
            assertEquals("kill must be attempted exactly once", 1, transport.callCount(OpsMethod.JOBS_KILL))
            assertTrue(store.state.value.killError.orEmpty().contains("not retried automatically"))
        } finally {
            store.close()
        }
    }

    @Test fun jobUnownedWithoutSessionCannotKillAndOldHostWithdrawsOutput() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.JOBS, OpsCapability.JOBS_OUTPUT, OpsCapability.JOBS_KILL))
        val store = JobOpsStore(transport)
        try {
            store.loadJobs(JobScope.UNOWNED, null)
            // Fake default handler returned non-job box earlier; set job directly via handler.
            transport.handler = { method, _ ->
                if (method == OpsMethod.JOBS_LIST) objOf("scope" to "unowned", "jobs" to JsonArray(listOf(objOf("id" to "ju", "status" to "running", "kind" to "bash"))))
                else objOf()
            }
            store.loadJobs(JobScope.UNOWNED, null)
            val unowned = store.state.value.jobs.first()
            assertNull(unowned.ownerSessionID)
            store.openJob(unowned, null)
            assertNull(store.kill())
            assertEquals(0, transport.callCount(OpsMethod.JOBS_KILL))
            assertNotNull(store.state.value.killError)

            val oldHost = FakeOpsTransport(initialCaps = setOf(OpsCapability.JOBS))
            val s2 = JobOpsStore(oldHost)
            s2.openJob(unowned, "s1")
            assertTrue(s2.state.value.outputAvailability.isUnavailable)
            assertEquals(0, oldHost.callCount(OpsMethod.JOBS_OUTPUT))
            s2.close()
        } finally {
            store.close()
        }
    }

    @Test fun scheduleCrudUsesCasPauseResumeRunHistoryAndEmptyPayloadMethods() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.SCHEDULE))
        val t1 = "2026-12-28T10:00:00Z"
        val t2 = "2026-12-28T10:05:00Z"
        var currentUpdatedAt = t1
        transport.handler = { method, payload ->
            when (method) {
                OpsMethod.SCHEDULE_LIST -> objOf(
                    "items" to JsonArray(listOf(objOf(
                        "id" to "sch1", "title" to "Daily standup", "prompt" to "say hi",
                        "kind" to "daily", "status" to "active", "time" to "09:00", "timeZone" to "UTC",
                        "updatedAt" to currentUpdatedAt, "target" to objOf("kind" to "new_once"),
                    ))),
                    "shown" to 1, "total" to 1, "limit" to 50, "offset" to 0,
                )
                OpsMethod.SCHEDULE_CREATE -> objOf(
                    "id" to "sch-new", "title" to payload.string("title"), "prompt" to payload.string("prompt"),
                    "kind" to "every", "status" to "active", "everySeconds" to 300, "updatedAt" to t1,
                )
                OpsMethod.SCHEDULE_EDIT -> {
                    assertEquals("sch1", payload.string("id"))
                    assertEquals(currentUpdatedAt, payload.string("expectedUpdatedAt"))
                    val patch = payload.obj("patch")!!
                    currentUpdatedAt = t2
                    objOf(
                        "id" to "sch1", "title" to (patch.string("title") ?: "Daily standup"), "prompt" to "say hi",
                        "kind" to "daily", "status" to (if (patch.bool("active") == false) "paused" else "active"),
                        "time" to "09:00", "timeZone" to "UTC", "updatedAt" to currentUpdatedAt,
                    )
                }
                OpsMethod.SCHEDULE_RUN -> objOf(
                    "id" to "sch1", "title" to "Daily standup", "kind" to "daily", "status" to "active", "updatedAt" to currentUpdatedAt,
                )
                OpsMethod.SCHEDULE_DELETE_INACTIVE -> {
                    assertTrue("deleteInactive takes no args", payload.isEmpty())
                    objOf("deleted" to 3)
                }
                OpsMethod.SCHEDULE_HISTORY -> {
                    if (payload.string("before") == null) objOf(
                        "records" to JsonArray(listOf(objOf(
                            "messageId" to "m1", "targetSessionId" to "s1",
                            "scheduledAt" to t1, "deliveredAt" to t2,
                        ))),
                        "nextBefore" to "cur-1",
                    ) else objOf(
                        "records" to JsonArray(listOf(
                            objOf("messageId" to "m1", "targetSessionId" to "s1", "scheduledAt" to t1),
                            objOf("messageId" to "m0", "targetSessionId" to "s1", "scheduledAt" to t1),
                        )),
                        "earlierRecordsPruned" to true,
                    )
                }
                else -> objOf()
            }
        }
        val store = ScheduleOpsStore(transport)
        try {
            store.load()
            assertEquals(1, store.state.value.tasks.size)
            assertEquals("Daily at 09:00 (UTC)", store.state.value.tasks[0].timingSummary)

            assertTrue(store.create("New", "p", ScheduleTimingInput.Every(300), ScheduleTargetInput.Session("s1")))
            assertEquals("s1", transport.callsFor(OpsMethod.SCHEDULE_CREATE).single().obj("target")?.string("sessionId"))

            assertTrue(store.update("sch1", SchedulePatchInput(title = "Renamed"))) // uses CAS t1
            assertTrue(store.setPaused(true, store.state.value.tasks.first { it.id == "sch1" })) // CAS t2 -> paused
            val edits = transport.callsFor(OpsMethod.SCHEDULE_EDIT)
            assertEquals(t1, edits[0].string("expectedUpdatedAt"))
            assertEquals(t2, edits[1].string("expectedUpdatedAt"))
            assertEquals(false, edits[1].obj("patch")?.bool("active"))

            assertTrue(store.runNow(store.state.value.tasks.first { it.id == "sch1" }))
            assertTrue(store.deleteInactive())

            store.loadHistory("sch1", reset = true)
            store.loadHistory("sch1", reset = false)
            assertEquals(listOf("m1", "m0"), store.state.value.history.map { it.messageId })
            assertTrue(store.state.value.historyNotice.orEmpty().contains("retention"))
        } finally {
            store.close()
        }
    }

    @Test fun scheduleCasConflictBodyReloadsLatestAndReappliesOnce() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.SCHEDULE))
        var editAttempts = 0
        var lastTitle = "Old"
        var first = true
        val tHost = "2026-12-28T11:00:00Z"
        transport.handler = { method, payload ->
            when (method) {
                OpsMethod.SCHEDULE_LIST -> objOf(
                    "items" to JsonArray(listOf(objOf("id" to "s1", "title" to lastTitle, "prompt" to "p", "kind" to "every", "status" to "active", "everySeconds" to 60, "updatedAt" to tHost))),
                    "total" to 1,
                )
                OpsMethod.SCHEDULE_EDIT -> {
                    editAttempts++
                    if (first) {
                        first = false
                        objOf("code" to "schedule_conflict", "id" to "s1")
                    } else {
                        assertEquals(tHost, payload.string("expectedUpdatedAt"))
                        lastTitle = payload.obj("patch")!!.string("title")!!
                        objOf("id" to "s1", "title" to lastTitle, "prompt" to "p", "kind" to "every", "status" to "active", "everySeconds" to 60, "updatedAt" to "t2")
                    }
                }
                OpsMethod.SCHEDULE_VIEW -> objOf(
                    "id" to "s1", "title" to "Host version", "prompt" to "p", "kind" to "every", "status" to "active", "everySeconds" to 60, "updatedAt" to tHost,
                )
                else -> objOf()
            }
        }
        val store = ScheduleOpsStore(transport)
        try {
            store.load()
            assertFalse(store.update("s1", SchedulePatchInput(title = "Mine"), expectedUpdatedAt = "t0"))
            assertEquals(1, editAttempts)
            assertNotNull(store.state.value.conflict)
            // Latest host task fetched for display.
            assertEquals("Host version", store.state.value.conflict?.latestTask?.title)

            assertTrue(store.reapplyConflict())
            assertEquals(2, editAttempts)
            assertNull(store.state.value.conflict)
            assertEquals("Mine", store.state.value.tasks.first { it.id == "s1" }.title)
        } finally {
            store.close()
        }
    }

    @Test fun scheduleDegradesOnOldHostAndCoalescesChangedEvents() = runBlocking {
        val oldTransport = FakeOpsTransport(initialCaps = setOf("session.stream.v1"))
        val oldStore = ScheduleOpsStore(oldTransport)
        oldStore.load()
        assertTrue(oldStore.state.value.availability.isUnavailable)
        assertEquals(0, oldTransport.callCount(OpsMethod.SCHEDULE_LIST))
        oldStore.close()

        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.SCHEDULE))
        transport.handler = { method, _ ->
            if (method == OpsMethod.SCHEDULE_LIST) objOf("items" to JsonArray(emptyList()), "total" to 0) else objOf()
        }
        val store = ScheduleOpsStore(transport)
        val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            store.startObserving(scope = bg, debounceMillis = 40L)
            store.load()
            val baseline = transport.callCount(OpsMethod.SCHEDULE_LIST)
            transport.emit(BridgeSignal.Event(1L, OpsTopic.SCHEDULE_CHANGED, objOf("changed" to true)))
            transport.emit(BridgeSignal.Event(2L, OpsTopic.SCHEDULE_CHANGED, objOf("changed" to true)))
            transport.emit(BridgeSignal.Event(3L, OpsTopic.TERMINAL_FRAME, objOf("id" to "t", "type" to "output", "data" to "noisy")))
            eventually { transport.callCount(OpsMethod.SCHEDULE_LIST) >= baseline + 1 }
            assertEquals(baseline + 1, transport.callCount(OpsMethod.SCHEDULE_LIST))
        } finally {
            store.close()
            bg.cancel()
        }
    }

    @Test fun filesStoreIsReadOnlyScopedAndHandlesPagingVersionAndBinaryFallback() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.FILES_READ))
        val readOnlyMethods = setOf(OpsMethod.SESSION_LIST, OpsMethod.FILES_LIST, OpsMethod.FILES_READ, OpsMethod.FILES_STAT, OpsMethod.FILES_READ_BYTES, OpsMethod.FILES_SEARCH)
        transport.handler = { method, payload ->
            assertEquals("workspaceFileScopeId must equal sessionId", "s1", payload.string("workspaceFileScopeId"))
            when (method) {
                OpsMethod.FILES_STAT -> objOf("absolutePath" to "/repo", "version" to "v0")
                OpsMethod.FILES_LIST -> objOf(
                    "path" to "", "truncated" to false,
                    "entries" to JsonArray(listOf(
                        objOf("name" to "readme.md", "type" to "file", "size" to 20),
                        objOf("name" to "src", "type" to "directory"),
                    )),
                )
                OpsMethod.FILES_READ -> {
                    val path = payload.string("path")!!
                    val offset = payload.int("offset")!!
                    if (path.endsWith("bin.dat")) throw BridgeRequestFailure.Refused(BridgeFailure(OpsCode.FILE_NOT_TEXT, "binary"))
                    if (offset == 1) objOf(
                        "absolutePath" to path, "version" to "v1", "offset" to 1, "text" to "alpha", "lines" to 1, "eof" to false,
                    ) else objOf(
                        "absolutePath" to path, "version" to "v1", "offset" to offset, "text" to "beta", "lines" to 1, "eof" to true,
                    )
                }
                OpsMethod.FILES_READ_BYTES -> {
                    val bytes = byteArrayOf(0, 1, 65)
                    objOf(
                        "absolutePath" to "/repo/bin.dat", "version" to "b1", "offset" to (payload.long("offset") ?: 0L),
                        "bytes" to 3, "eof" to true, "data" to Base64.getEncoder().encodeToString(bytes),
                    )
                }
                OpsMethod.FILES_SEARCH -> objOf(
                    "matches" to JsonArray(listOf(objOf("path" to "src", "type" to "directory"), objOf("path" to "readme.md", "type" to "file"))),
                    "truncated" to false, "incomplete" to false,
                )
                else -> objOf()
            }
        }
        val store = FileOpsStore(transport)
        store.openScope("s1", "/repo")
        assertEquals("/repo", store.state.value.currentPath)
        assertTrue(store.state.value.entries.first().isDirectory)
        assertEquals("/repo/src", WorkspacePath.join("/repo", store.state.value.entries[0].name))

        store.openEntry(store.state.value.entries.first { it.name == "readme.md" })
        store.loadMorePreview()
        assertEquals("alpha\nbeta", store.state.value.preview?.text)
        assertTrue(store.state.value.preview?.eof == true)

        // Binary fallback on not-text.
        store.openPreview("/repo/bin.dat", "bin.dat")
        assertEquals(FilePreviewMode.BINARY, store.state.value.preview?.mode)
        assertTrue(store.state.value.preview?.hexText?.contains("00 01 41") == true)

        // Search maps relative paths against searched directory.
        store.search("src")
        assertEquals(2, store.state.value.searchMatches.size)
        store.openSearchMatch(store.state.value.searchMatches.first())
        assertFalse(store.state.value.searchActive)
        assertEquals("/repo/src", store.state.value.currentPath)

        assertTrue("non-readonly call made", transport.calls.all { (method, _) -> method in readOnlyMethods })

        val old = FakeOpsTransport(initialCaps = setOf("jobs.v1"))
        val oldStore = FileOpsStore(old)
        oldStore.openScope("s1", "/repo")
        assertTrue(oldStore.state.value.availability.isUnavailable)
        assertEquals(0, old.calls.size)
    }

    @Test fun terminalDuplexCursorAcksDetachVsCloseAndSnapshotBeforeAttachAck() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.TERMINAL))
        val store = TerminalOpsStore(transport)
        transport.handler = { method, payload ->
            when (method) {
                OpsMethod.TERMINAL_ATTACH -> {
                    val id = payload.string("id")!!
                    // Simulate bridge emitting snapshot BEFORE attach RPC response arrives.
                    store.handleFrame(objOf(
                        "id" to id, "sessionId" to "s1", "type" to "snapshot", "sequence" to 10,
                        "screen" to "READY> ", "writable" to true,
                    ))
                    objOf("ok" to true, "attached" to true, "id" to id, "sessionId" to "s1")
                }
                OpsMethod.TERMINAL_INPUT -> objOf("ok" to true, "sequence" to 1, "clientSequence" to payload.long("sequence"))
                OpsMethod.TERMINAL_DETACH -> objOf("ok" to true, "detached" to true)
                OpsMethod.TERMINAL_CLOSE -> objOf("ok" to true, "closed" to true, "id" to payload.string("id"))
                else -> objOf()
            }
        }
        try {
            assertTrue(store.attach("s1", "term1"))
            val a = store.state.value.attachments["term1"]!!
            assertTrue(a.attached)
            assertFalse(a.attaching)
            assertEquals("READY>", a.screenText)

            // Late duplicate output sequence <= snapshot sequence ignored; newer output applied.
            store.handleFrame(objOf("id" to "term1", "sessionId" to "s1", "type" to "output", "sequence" to 10, "data" to "DUP"))
            assertEquals("READY>", store.state.value.attachments["term1"]?.screenText)
            store.handleFrame(objOf("id" to "term1", "sessionId" to "s1", "type" to "output", "sequence" to 11, "data" to "ok"))
            assertEquals("READY> ok", store.state.value.attachments["term1"]?.screenText)

            assertTrue(store.sendInput("term1", "ls", typed = true))
            assertTrue(store.sendInput("term1", "\r"))
            val inputs = transport.callsFor(OpsMethod.TERMINAL_INPUT)
            assertEquals(2, inputs.size)
            assertEquals(1L, inputs[0].long("sequence"))
            assertEquals(2L, inputs[1].long("sequence"))

            // detach never kills process.
            assertTrue(store.detach("term1"))
            assertEquals(1, transport.callCount(OpsMethod.TERMINAL_DETACH))
            assertEquals(0, transport.callCount(OpsMethod.TERMINAL_CLOSE))
            assertFalse(store.sendInput("term1", "should not send"))
            assertEquals(2, transport.callCount(OpsMethod.TERMINAL_INPUT))

            // close kills host process.
            assertTrue(store.closeTerminal("s1", "term1"))
            assertEquals(1, transport.callCount(OpsMethod.TERMINAL_CLOSE))
        } finally {
            store.close()
        }
    }

    @Test fun terminalInputNeverReplayedOnRateLimitOrReconnectAndSnapshotRestoresScreen() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.TERMINAL))
        var inputAttempts = 0
        var rejectRate = true
        transport.handler = { method, payload ->
            when (method) {
                OpsMethod.TERMINAL_ATTACH -> objOf("ok" to true, "attached" to true, "id" to payload.string("id"))
                OpsMethod.TERMINAL_INPUT -> {
                    inputAttempts++
                    if (rejectRate) throw BridgeRequestFailure.Refused(BridgeFailure(OpsCode.RATE_LIMITED, "slow down"))
                    objOf("ok" to true, "sequence" to 1)
                }
                else -> objOf()
            }
        }
        val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = TerminalOpsStore(transport)
        try {
            store.start(scope = bg)
            assertTrue(store.attach("s1", "t2"))
            store.handleFrame(objOf("id" to "t2", "type" to "snapshot", "sequence" to 1, "screen" to "before"))

            assertFalse(store.sendInput("t2", "secret-cmd"))
            assertEquals(1, inputAttempts)
            assertTrue(store.state.value.attachments["t2"]?.notice.orEmpty().contains("not"))
            rejectRate = false

            // Drop link -> attachment marked detached locally; typing while offline is refused without RPC.
            transport.link.value = LinkState.Closed
            eventually { store.state.value.attachments["t2"]?.attached == false }
            assertFalse(store.sendInput("t2", "typed while offline"))
            assertEquals(1, inputAttempts)

            // Reconnect -> fresh terminal.attach; host snapshot restores screen; old input never replayed.
            transport.handler = { method, payload ->
                when (method) {
                    OpsMethod.TERMINAL_ATTACH -> {
                        store.handleFrame(objOf("id" to "t2", "type" to "snapshot", "sequence" to 99, "screen" to "fresh-snapshot-line"))
                        objOf("ok" to true, "attached" to true, "id" to payload.string("id"))
                    }
                    OpsMethod.TERMINAL_INPUT -> { inputAttempts++; objOf("ok" to true, "sequence" to 1) }
                    else -> objOf()
                }
            }
            transport.link.value = LinkState.Live(paired = true)
            eventually { store.state.value.attachments["t2"]?.attached == true && transport.callCount(OpsMethod.TERMINAL_ATTACH) >= 2 }
            assertEquals(1, inputAttempts) // still zero replayed input calls!
            assertEquals("fresh-snapshot-line", store.state.value.attachments["t2"]?.screenText)

            // New attachment client sequence restarts from 1 cleanly.
            assertTrue(store.sendInput("t2", "next"))
            assertEquals(1L, transport.callsFor(OpsMethod.TERMINAL_INPUT).last().long("sequence"))
        } finally {
            store.close()
            bg.cancel()
        }
    }

    @Test fun diagnosticsAndDevicesPartialDegradationAndRevoke() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.HOST_OPS, OpsCapability.DIAGNOSTICS))
        transport.handler = { method, payload ->
            when (method) {
                OpsMethod.HOST_READINESS -> objOf(
                    "ready" to true, "proto" to 1, "minor" to 23,
                    "domains" to objOf("session" to objOf("available" to true), "schedule" to objOf("available" to false)),
                )
                OpsMethod.DEVICES_LIST -> objOf(
                    "devices" to JsonArray(listOf(
                        objOf("deviceId" to "d-self", "fingerprint" to "abcd1234efgh", "createdAt" to 1000, "lastSeenAt" to 2000, "current" to true),
                        objOf("deviceId" to "d-other", "fingerprint" to "zzzz1234", "createdAt" to 1000, "lastSeenAt" to 1500,
                            "push" to objOf("platform" to "android", "environment" to "production", "hasRelayToken" to true, "liveActivityCount" to 0)),
                    )),
                )
                OpsMethod.DIAGNOSTICS_LINK -> objOf(
                    "server" to "dsh-remote-bridge", "proto" to 1, "minor" to 23, "paired" to true,
                    "push" to objOf("enabled" to true, "mode" to "fcm"),
                    "gateway" to objOf("ok" to true, "latencyMs" to 7),
                    "endpoints" to objOf("schedule" to false, "files" to true),
                )
                OpsMethod.PLUGINS_LIST -> objOf(
                    "entries" to JsonArray(listOf(
                        objOf("entryId" to "e1", "moduleName" to "pkg-a", "enabled" to true, "fiberPhase" to "active",
                            "meta" to objOf("title" to objOf("en" to "Plugin A"))),
                        objOf("entryId" to "e2", "moduleName" to "pkg-b", "enabled" to false, "fiberPhase" to JsonNull,
                            "diagnostic" to "startup failed"),
                    )),
                )
                OpsMethod.DEVICES_REVOKE -> {
                    val target = payload.string("deviceId")
                    if (target == "d-fail") throw BridgeRequestFailure.Refused(BridgeFailure("internal", "roster write failed"))
                    objOf("ok" to true, "revoked" to true)
                }
                else -> objOf()
            }
        }
        val store = DiagnosticsOpsStore(transport)
        store.refreshAll()
        val s = store.state.value
        assertEquals(true, s.readiness?.domainAvailable("session"))
        assertEquals(false, s.readiness?.domainAvailable("schedule"))
        assertEquals(2, s.devices.size)
        assertEquals("Plugin A", s.plugins?.entries?.first()?.title)
        assertNull(s.plugins?.entries?.get(1)?.fiberPhase)
        assertEquals(7L, s.link?.gatewayLatencyMs)

        assertFalse(store.revokeDevice("d-fail"))
        assertEquals(1, transport.callCount(OpsMethod.DEVICES_REVOKE))
        assertTrue(store.state.value.revokeError.orEmpty().contains("not retried automatically"))

        assertTrue(store.revokeDevice("d-other"))
        assertTrue(store.state.value.devices.none { it.deviceId == "d-other" })
        assertFalse(store.state.value.selfRevoked)

        assertTrue(store.revokeDevice("d-self"))
        assertTrue(store.state.value.selfRevoked)
        assertTrue(store.state.value.revokeNotice.orEmpty().contains("pair again"))

        // Partial capabilities: only host.ops present -> diagnostics endpoints skipped cleanly.
        val partialTransport = FakeOpsTransport(initialCaps = setOf(OpsCapability.HOST_OPS))
        partialTransport.handler = { method, _ ->
            if (method == OpsMethod.HOST_READINESS) objOf("ready" to true, "domains" to objOf())
            else objOf("devices" to JsonArray(emptyList()))
        }
        val partial = DiagnosticsOpsStore(partialTransport)
        partial.refreshAll()
        assertTrue(partial.state.value.linkAvailability.isUnavailable)
        assertTrue(partial.state.value.pluginsAvailability.isUnavailable)
        assertEquals(0, partialTransport.callCount(OpsMethod.DIAGNOSTICS_LINK))
        assertEquals(0, partialTransport.callCount(OpsMethod.PLUGINS_LIST))

        // Old host without any new ops capabilities -> zero RPCs, unavailable cards data ready.
        val legacy = FakeOpsTransport(initialCaps = setOf("jobs.v1"))
        val legacyStore = DiagnosticsOpsStore(legacy)
        legacyStore.refreshAll()
        assertEquals(0, legacy.calls.size)
        assertTrue(legacyStore.state.value.devicesAvailability.isUnavailable)
    }

    @Test fun terminalAckRefusalStateAndEndFrameGateInput() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.TERMINAL))
        transport.handler = { method, payload ->
            if (method == OpsMethod.TERMINAL_ATTACH) objOf("ok" to true, "attached" to true, "id" to payload.string("id"))
            else objOf("ok" to true, "sequence" to 1)
        }
        val store = TerminalOpsStore(transport)
        try {
            store.attach("s1", "tx")
            store.handleFrame(objOf("id" to "tx", "type" to "ack", "sequence" to 2, "clientSequence" to 1, "refusal" to "read-only"))
            assertEquals("read-only", store.state.value.attachments["tx"]?.inputRefusal)
            assertEquals(1L, store.state.value.attachments["tx"]?.ackClientSequence)
            store.handleFrame(objOf("id" to "tx", "type" to "state", "writable" to false,
                "info" to objOf("id" to "tx", "title" to "tx", "cols" to 120, "rows" to 40, "state" to "running", "cwd" to "/tmp")))
            assertFalse(store.state.value.attachments["tx"]!!.writable)
            assertEquals(120, store.state.value.attachments["tx"]?.cols)

            store.handleFrame(objOf("id" to "tx", "type" to "end", "reason" to "ended"))
            assertTrue(store.state.value.attachments["tx"]?.ended == true)
            assertFalse(store.sendInput("tx", "ignored"))
            assertEquals(0, transport.callCount(OpsMethod.TERMINAL_INPUT))
        } finally { store.close() }
    }

    @Test fun jobsChangedTopicSignalRefreshesRosterState() = runBlocking {
        val transport = FakeOpsTransport(initialCaps = setOf(OpsCapability.JOBS, OpsCapability.JOBS_OUTPUT))
        transport.handler = { method, _ ->
            if (method == OpsMethod.JOBS_LIST) objOf("scope" to "session", "sessionId" to "s1", "jobs" to JsonArray(listOf(objOf("id" to "j1", "status" to "running"))))
            else objOf("jobId" to "j1", "from" to 0, "next" to 0, "bytes" to 0, "eof" to true, "chunks" to JsonArray(emptyList()))
        }
        val store = JobOpsStore(transport)
        val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            store.loadJobs(JobScope.SESSION, "s1")
            store.startObserving(scope = bg)
            transport.emit(BridgeSignal.Event(9L, OpsTopic.JOBS_CHANGED, objOf("scope" to "session", "sessionId" to "s1",
                "jobs" to JsonArray(listOf(objOf("id" to "j1", "status" to "completed"), objOf("id" to "j2", "status" to "running"))))))
            eventually { store.state.value.jobs.size == 2 }
            assertEquals("completed", store.state.value.jobs.first { it.id == "j1" }.status.word)
        } finally { store.close(); bg.cancel() }
    }

}
