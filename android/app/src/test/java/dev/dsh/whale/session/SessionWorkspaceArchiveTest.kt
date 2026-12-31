package dev.dsh.whale.session

import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.string
import dev.dsh.whale.session.cache.InMemoryKeyValueStore
import dev.dsh.whale.session.model.KnownWorkspace
import dev.dsh.whale.session.model.SessionCreateOutcome
import dev.dsh.whale.session.model.decodeKnownWorkspaces
import dev.dsh.whale.session.model.encodeKnownWorkspaces
import dev.dsh.whale.session.model.mergeKnownWorkspaces
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionWorkspaceArchiveTest {
    private fun wsRow(id: String, path: String, title: String = path.substringAfterLast('/')): JsonObject = buildJsonObject {
        put("id", id); put("path", path); put("title", title)
    }

    private fun wsBody(vararg rows: JsonObject): JsonObject = buildJsonObject {
        put("workspaces", buildJsonArray { rows.forEach { add(it) } })
        put("archivedSessionIds", JsonArray(emptyList()))
        put("pinnedSessionIds", JsonArray(emptyList()))
    }

    private fun sessionRow(id: String, cwd: String, updatedAt: Long = 100): JsonObject = buildJsonObject {
        put("id", id); put("title", id); put("cwd", cwd); put("updatedAt", updatedAt.toDouble()); put("agentRunning", false)
    }

    private fun rosterBody(vararg rows: JsonObject) = buildJsonObject {
        put("mode", "reset"); put("token", ""); put("sessions", buildJsonArray { rows.forEach { add(it) } })
    }

    private val caps = setOf(ProtocolV1.Capability.AGENTS, ProtocolV1.Capability.WORKSPACE, ProtocolV1.Capability.SESSION_ADMIN)

    @Test fun knownWorkspaceMergeKeepsIdsAndSurvivesEncodeRoundTrip() {
        val a = KnownWorkspace("/work/a/", id = "w1", title = "A")
        val merged = mergeKnownWorkspaces(listOf(a), listOf(KnownWorkspace("/work/a", id = null, title = null), KnownWorkspace("/work/b")))
        assertEquals(2, merged.size)
        assertEquals("w1", merged[0].id)
        val decoded = decodeKnownWorkspaces(encodeKnownWorkspaces(merged))
        assertEquals(merged, decoded)
        assertTrue(decodeKnownWorkspaces("not json").isEmpty())
    }

    @Test fun archivingAwayAllSessionsOmitsRosterRowsButKeepsWorkspaceAndKnownPathSelectable() = runTest {
        val h = StoreHarness(this)
        try {
            var registry = wsBody(wsRow("w-a", "/work/a"), wsRow("w-arch", "/work/archived-only", "Archived"))
            var sessions = rosterBody(sessionRow("s1", "/work/a"), sessionRow("s2", "/work/archived-only"))
            h.bridge.defaultResponder = { method, _ ->
                when (method) {
                    ProtocolV1.Method.WORKSPACE_LIST -> registry
                    ProtocolV1.Method.SESSION_LIST -> sessions
                    else -> null
                }
            }
            h.goLive(true, caps)
            h.store.loadWorkspaces()
            h.store.refreshSessions(); h.settle()
            assertEquals(2, h.store.state.value.workspaces!!.workspaces.size)
            assertTrue(h.store.state.value.knownWorkspaces.any { it.path == "/work/archived-only" })

            // Both sessions in w-arch get archived; session.list omits them entirely (protocol §16).
            sessions = rosterBody(sessionRow("s1", "/work/a"))
            h.store.refreshSessions(); h.settle()
            assertEquals(listOf("s1"), h.store.state.value.sessions.map { it.id })
            // Persisted known paths and workspace registry both still hold the archived-only workspace.
            assertTrue(h.store.state.value.knownWorkspaces.any { it.path == "/work/archived-only" })
            assertNotNull(h.store.state.value.workspaces?.workspaces?.firstOrNull { it.id == "w-arch" })

            // Fresh SessionStore over the same KV (cold app restart) still remembers the directory.
            val fresh = SessionStore(bridge = FakeSessionBridge(), scope = h.scope, kv = h.kv)
            assertTrue(fresh.state.value.knownWorkspaces.any { it.path == "/work/archived-only" })
            fresh.stop()
        } finally {
            h.close()
        }
    }

    @Test fun hostDeletionReplacesRememberedPathsEvenWhenTheSessionLogSurvives() = runTest {
        val h = StoreHarness(this)
        try {
            var registry = wsBody(wsRow("old", "/work/gone"))
            h.bridge.defaultResponder = { method, _ -> when (method) {
                ProtocolV1.Method.WORKSPACE_LIST -> registry
                ProtocolV1.Method.SESSION_LIST -> rosterBody(sessionRow("history", "/work/gone"))
                else -> null
            } }
            h.goLive(true, caps)
            h.store.loadWorkspaces()
            assertEquals("old", h.store.state.value.knownWorkspaces.single().id)
            registry = wsBody()
            h.store.refreshWorkspaces()
            h.store.refreshSessions(); h.settle()
            assertTrue(h.store.state.value.knownWorkspaces.isEmpty())
            assertEquals("/work/gone", h.store.state.value.sessions.single().cwd)
            val fresh = SessionStore(bridge = FakeSessionBridge(), scope = h.scope, kv = h.kv)
            assertTrue(fresh.state.value.knownWorkspaces.isEmpty())
            fresh.stop()
        } finally { h.close() }
    }

    @Test fun refreshWorkspacesRefetchesEvenWhenCachedAndPreservesCacheOnFailure() = runTest {
        val h = StoreHarness(this)
        try {
            var registry = wsBody(wsRow("w1", "/work/one"))
            h.bridge.defaultResponder = { method, _ -> if (method == ProtocolV1.Method.WORKSPACE_LIST) registry else null }
            h.goLive(true, caps)
            h.store.loadWorkspaces()
            assertEquals(1, h.store.state.value.workspaces!!.workspaces.size)
            // loadWorkspaces() caches; refreshWorkspaces() must hit the wire even when a snapshot exists.
            registry = wsBody(wsRow("w1", "/work/one"), wsRow("w-new", "/work/new-empty", "New"))
            h.bridge.clearCalls()
            h.store.loadWorkspaces()
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.WORKSPACE_LIST).size)
            h.store.refreshWorkspaces()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.WORKSPACE_LIST).size)
            assertEquals(listOf("w1", "w-new"), h.store.state.value.workspaces!!.workspaces.map { it.id })

            h.bridge.clearCalls()
            h.bridge.refuse(ProtocolV1.Method.WORKSPACE_LIST, "internal", "temporary failure")
            h.store.refreshWorkspaces()
            assertEquals(listOf("w1", "w-new"), h.store.state.value.workspaces!!.workspaces.map { it.id })
        } finally {
            h.close()
        }
    }

    @Test fun transientDisconnectRetainsChoicesWithoutGrantingCapabilitiesAndRefreshesTheNextEpoch() = runTest {
        val h = StoreHarness(this)
        val presets = ProtocolV1.Method.PRESETS_LIST
        val workspace = ProtocolV1.Method.WORKSPACE_LIST
        val create = ProtocolV1.Method.SESSION_CREATE
        try {
            var version = "one"
            h.bridge.defaultResponder = { method, _ -> when (method) {
                presets -> buildJsonObject { put("presets", JsonArray(listOf(buildJsonObject { put("id", version) }))) }
                workspace -> wsBody(wsRow(version, "/code/$version"))
                else -> null
            } }
            h.goLive(caps = caps)
            h.bridge.enqueueError(presets, BridgeRequestFailure.Timeout(presets))
            h.store.loadAgentPresets()
            h.store.loadWorkspaces()
            assertEquals(2, h.bridge.callsTo(presets).size)
            assertTrue(h.store.state.value.canCreateSession)
            h.bridge.enqueueError(create, BridgeRequestFailure.Disconnected(create))
            val outcome = h.store.createSession() as SessionCreateOutcome.NotCreated
            assertTrue(outcome.resultUnknown)

            h.bridge.linkFlow.value = LinkState.Retrying(1, 500, "drop")
            h.settle()
            h.bridge.linkFlow.value = LinkState.Connecting
            h.bridge.capsFlow.value = emptySet()
            h.settle()
            h.store.refreshAgentPresets()
            h.store.refreshWorkspaces()
            val offline = h.store.state.value
            assertEquals("one", offline.agentPresets!!.presets.single().id)
            assertEquals("one", offline.workspaces!!.workspaces.single().id)
            assertNull(offline.workspaceFailure)
            assertNull(offline.agentPresetFailure)
            assertNull(h.store.createUnavailableDiagnostic)
            assertTrue(!offline.canCreateSession)
            assertNull(h.store.createSession().sessionId)
            assertEquals(2, h.bridge.callsTo(presets).size)
            assertEquals(1, h.bridge.callsTo(workspace).size)

            version = "two"
            h.goLive(caps = caps)
            h.store.loadAgentPresets()
            h.store.loadWorkspaces()
            assertEquals("two", h.store.state.value.agentPresets!!.presets.single().id)
            assertEquals("two", h.store.state.value.workspaces!!.workspaces.single().id)
            assertEquals(1, h.bridge.callsTo(create).size)
            h.goLive(paired = false, caps = caps)
            assertNull(h.store.state.value.agentPresets)
            assertNull(h.store.state.value.workspaces)
            assertTrue(!h.store.state.value.canCreateSession)
        } finally { h.close() }
    }

    @Test fun staleWorkspaceIdFallsBackToCwdWhenHostReturnsWorkspaceNotFound() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, caps)
            h.bridge.refuse(ProtocolV1.Method.SESSION_CREATE, "workspace/not-found", "workspace missing")
            h.bridge.enqueue(ProtocolV1.Method.SESSION_CREATE, buildJsonObject { put("sessionId", "created-by-cwd") })
            val outcome = h.store.createSession(workspaceId = "w-deleted", cwd = "/work/deleted-dir", presetId = "code")
            assertEquals("created-by-cwd", (outcome as dev.dsh.whale.session.model.SessionCreateOutcome.Created).id)
            val calls = h.bridge.callsTo(ProtocolV1.Method.SESSION_CREATE)
            assertEquals(2, calls.size)
            assertEquals("w-deleted", calls[0].payload.string("workspaceId"))
            assertNull(calls[0].payload["cwd"])
            assertNull(calls[1].payload["workspaceId"])
            assertEquals("/work/deleted-dir", calls[1].payload.string("cwd"))
            assertEquals("code", calls[1].payload.string("agentPreset"))
        } finally {
            h.close()
        }
    }
}
