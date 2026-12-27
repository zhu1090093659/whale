@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.WireJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeAgentDirectoryTransport : AgentDirectoryTransport {
    val listSteps = ArrayList<suspend () -> JsonObject>()
    val createSteps = ArrayList<suspend (JsonObject) -> JsonObject>()
    var listCalls = 0
    val createRequests = ArrayList<JsonObject>()

    override suspend fun listPresets(): JsonObject {
        listCalls++
        val step = synchronized(listSteps) {
            if (listSteps.isEmpty()) null else listSteps.removeAt(0)
        } ?: throw BridgeRequestFailure.NotConnected
        return step()
    }

    override suspend fun createSession(request: JsonObject): JsonObject {
        createRequests.add(request)
        val step = synchronized(createSteps) {
            if (createSteps.isEmpty()) null else createSteps.removeAt(0)
        } ?: throw BridgeRequestFailure.NotConnected
        return step(request)
    }
}

class AgentDirectoryTest {
    private fun j(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject
    private fun agentsCap() = setOf(ProtocolV1.Capability.AGENTS)

    @Test fun presetParsingRosterSelectionAndCreatePayload() {
        val p = AgentPreset.parse(j("""{"id":"liangshen","name":" Liang ","isDefault":true,"broken":""}"""))!!
        assertTrue(p.isDefault)
        assertTrue(p.isUsable)
        assertEquals("Liang", p.title)
        assertEquals("plain-id", AgentPreset(id = "plain-id", name = "   ").title)
        assertFalse(AgentPreset(id = "bad", broken = "missing file").isUsable)
        assertNull(AgentPreset.parse(j("""{"id":""}""")))

        val r1 = AgentPresetRoster(listOf(AgentPreset("def", isDefault = true), AgentPreset("other")))
        assertEquals("def", r1.selection("other"))
        val r2 = AgentPresetRoster(listOf(AgentPreset("def", isDefault = true, broken = "broken"), AgentPreset("other")))
        assertEquals("other", r2.selection(" other "))
        assertNull(r2.selection("ghost"))
        assertNull(r2.selection("   "))
        assertNull(AgentPresetRoster.parse(j("""{}""")))

        assertEquals("presets.list", ProtocolV1.Method.PRESETS_LIST)
        assertEquals("session.create", ProtocolV1.Method.SESSION_CREATE)
        assertEquals("agents.v1", ProtocolV1.Capability.AGENTS)

        assertEquals(
            j("""{"workspaceId":"w1","agentPreset":"liangshen"}"""),
            AgentChannelRequest.createSession(workspaceId = " w1 ", cwd = "/tmp/x", presetId = " liangshen "),
        )
        assertEquals(j("""{"cwd":"/tmp/x"}"""), AgentChannelRequest.createSession(cwd = " /tmp/x "))
        assertEquals(
            j("""{"workspaceId":"w1","sessionId":"s-fixed"}"""),
            AgentChannelRequest.createSession(workspaceId = "w1", sessionId = "s-fixed"),
        )
        assertFalse(AgentChannelRequest.createSession(presetId = "p").containsKey("request"))
    }

    @Test fun capabilityGateWithholdsFramesAndNeverFakesSessionIds() = runTest {
        val fake = FakeAgentDirectoryTransport()
        val store = AgentDirectoryStore(fake, capabilities = { emptySet() })
        assertFalse(store.isCapable)
        assertFalse(store.loadPresets())
        assertEquals(0, fake.listCalls)
        val outcome = store.createSession(presetId = "liangshen")
        assertTrue(outcome is SessionCreateOutcome.NotCreated)
        assertEquals("This host can't create sessions", (outcome as SessionCreateOutcome.NotCreated).reason)
        assertTrue(fake.createRequests.isEmpty())
        assertNull(store.state.value.lastCreatedSessionId)
    }

    @Test fun loadPresetsSingleFlightCachesAndForceRefreshes() = runTest {
        val fake = FakeAgentDirectoryTransport()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        fake.listSteps.add {
            entered.complete(Unit)
            gate.await()
            j("""{"presets":[{"id":"liangshen","isDefault":true},{"id":"coder"}]}""")
        }
        fake.listSteps.add { j("""{"presets":[{"id":"reviewer"}]}""") }
        val store = AgentDirectoryStore(fake, capabilities = ::agentsCap)

        val a = async { store.loadPresets() }
        entered.await()
        val b = async { store.loadPresets() }
        runCurrent()
        assertTrue(store.state.value.loading)
        assertEquals(1, fake.listCalls)
        gate.complete(Unit)
        assertTrue(a.await())
        assertTrue(b.await())
        assertFalse(store.state.value.loading)
        assertEquals(listOf("liangshen", "coder"), store.state.value.presets.map { it.id })
        assertEquals("liangshen", store.state.value.selection())

        assertTrue(store.loadPresets())
        assertEquals(1, fake.listCalls)
        assertTrue(store.loadPresets(force = true))
        assertEquals(2, fake.listCalls)
        assertEquals(listOf("reviewer"), store.state.value.presets.map { it.id })

        val fBad = FakeAgentDirectoryTransport()
        fBad.listSteps.add { j("""{"nope":[]}""") }
        val sBad = AgentDirectoryStore(fBad, capabilities = ::agentsCap)
        assertFalse(sBad.loadPresets())
        assertEquals(OrchestrationText.AGENTS_PRESETS_UNUSABLE, sBad.state.value.errorMessage)

        val fEmpty = FakeAgentDirectoryTransport()
        fEmpty.listSteps.add { j("""{"presets":[]}""") }
        val sEmpty = AgentDirectoryStore(fEmpty, capabilities = ::agentsCap)
        assertTrue(sEmpty.loadPresets())
        assertEquals(OrchestrationText.AGENTS_PRESET_REGISTRY_EMPTY, sEmpty.state.value.errorMessage)
    }

    @Test fun openingWhileConnectingDoesNotReportMissingAgentsOrJoinAnObsoleteRead() = runTest {
        val fake = FakeAgentDirectoryTransport()
        val oldRead = CompletableDeferred<JsonObject>()
        fake.listSteps.add { oldRead.await() }
        fake.listSteps.add { j("""{"presets":[{"id":"current"}]}""") }
        val link = MutableStateFlow<LinkState>(LinkState.Connecting)
        val store = AgentDirectoryStore(fake, capabilities = { if (link.value is LinkState.Live) agentsCap() else emptySet() })
        store.start(backgroundScope, link)
        runCurrent()
        assertFalse(store.loadPresets())
        assertNull(store.state.value.errorMessage)
        assertTrue(store.state.value.waitingForHost)
        link.value = LinkState.Live(true)
        runCurrent()
        assertTrue(store.state.value.loading)
        link.value = LinkState.Retrying(1, 100, "drop")
        runCurrent()
        link.value = LinkState.Live(true)
        runCurrent()
        assertEquals("current", store.state.value.presets.single().id)
        assertFalse(store.state.value.waitingForHost)
        store.stop()
    }

    @Test fun eachFreshLiveConnectionReloadsThePresetRoster() = runTest {
        val fake = FakeAgentDirectoryTransport()
        fake.listSteps.add { j("""{"presets":[{"id":"first"}]}""") }
        fake.listSteps.add { j("""{"presets":[{"id":"second"}]}""") }
        val link = MutableStateFlow<LinkState>(LinkState.Connecting)
        val store = AgentDirectoryStore(fake, capabilities = ::agentsCap)
        store.start(backgroundScope, link)
        runCurrent()
        assertEquals(0, fake.listCalls)

        link.value = LinkState.Live(paired = true)
        advanceUntilIdle()
        runCurrent()
        assertEquals(1, fake.listCalls)
        assertEquals(listOf("first"), store.state.value.presets.map { it.id })

        link.value = LinkState.Retrying(1, 100, "socket dropped")
        runCurrent()
        link.value = LinkState.Live(paired = true)
        advanceUntilIdle()
        runCurrent()
        assertEquals(2, fake.listCalls)
        assertEquals(listOf("second"), store.state.value.presets.map { it.id })
        assertNull(store.state.value.errorMessage)
        store.stop()
    }

    @Test fun createSessionUsesHostIdOnlyAndPreservesHostRefusal() = runTest {
        val fake = FakeAgentDirectoryTransport()
        val callbacks = ArrayList<String>()
        fake.createSteps.add { j("""{"sessionId":"sess-1","agentPreset":"liangshen"}""") }
        fake.createSteps.add { j("""{"sessionId":"sess-2"}""") }
        fake.createSteps.add { j("""{}""") }
        fake.createSteps.add {
            throw BridgeRequestFailure.Refused(BridgeFailure("invocation-unavailable", "agentPresets service missing"))
        }
        val store = AgentDirectoryStore(fake, capabilities = ::agentsCap, onSessionCreated = { id ->
            callbacks.add(id)
            if (id == "sess-2") throw RuntimeException("local roster refresh failed")
        })

        val ok = store.createSession(workspaceId = "w1", presetId = "liangshen")
        assertEquals(SessionCreateOutcome.Created("sess-1"), ok)
        assertEquals(j("""{"workspaceId":"w1","agentPreset":"liangshen"}"""), fake.createRequests[0])
        assertEquals(listOf("sess-1"), callbacks)

        // Local post-create callback failure never rewrites an already-created host session.
        val ok2 = store.createSession(cwd = "/repo")
        assertEquals(SessionCreateOutcome.Created("sess-2"), ok2)
        assertEquals(listOf("sess-1", "sess-2"), callbacks)
        assertNull(store.state.value.createErrorMessage)

        val missingId = store.createSession(presetId = "liangshen")
        assertTrue(missingId is SessionCreateOutcome.NotCreated)
        assertTrue((missingId as SessionCreateOutcome.NotCreated).reason.startsWith("session.create answered without a sessionId"))
        assertEquals(listOf("sess-1", "sess-2"), callbacks)
        assertEquals("sess-2", store.state.value.lastCreatedSessionId)

        val refused = store.createSession(presetId = "liangshen")
        assertTrue(refused is SessionCreateOutcome.NotCreated)
        val nc = refused as SessionCreateOutcome.NotCreated
        assertEquals("invocation-unavailable", nc.hostFailure?.code)
        assertEquals("invocation-unavailable — agentPresets service missing", nc.hostFailure?.let { OrchestrationText.codeAndMessage(it.code, it.message) })
        assertEquals("invocation-unavailable — agentPresets service missing", nc.reason)
        assertEquals("invocation-unavailable — agentPresets service missing", store.state.value.createErrorMessage)
    }
}
