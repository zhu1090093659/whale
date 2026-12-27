@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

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
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private data class MemberCall(val squadId: String, val memberId: String, val firstMessage: String?)
private data class SquadCall(val squadId: String, val goal: String?)

private class FakeSquadsTransport : SquadsTransport {
    val stateSteps = ArrayList<suspend () -> JsonObject>()
    val listSteps = ArrayList<suspend () -> JsonObject>()
    val runsSteps = ArrayList<suspend () -> JsonObject>()
    val memberSteps = ArrayList<suspend () -> JsonObject>()
    val squadSteps = ArrayList<suspend () -> JsonObject>()
    val calls = ArrayList<String>()
    val memberCalls = ArrayList<MemberCall>()
    val squadCalls = ArrayList<SquadCall>()

    private fun take(queue: ArrayList<suspend () -> JsonObject>, label: String): suspend () -> JsonObject {
        calls.add(label)
        synchronized(queue) {
            if (queue.isEmpty()) throw BridgeRequestFailure.NotConnected
            return queue.removeAt(0)
        }
    }

    override suspend fun squadsState(): JsonObject = take(stateSteps, "state")()
    override suspend fun squadsList(): JsonObject = take(listSteps, "list")()
    override suspend fun squadsRuns(): JsonObject = take(runsSteps, "runs")()

    override suspend fun squadsRunMember(
        squadId: String,
        memberId: String,
        firstMessage: String?,
    ): JsonObject {
        memberCalls.add(MemberCall(squadId, memberId, firstMessage))
        return take(memberSteps, "runMember")()
    }

    override suspend fun squadsRunSquad(squadId: String, goal: String?): JsonObject {
        squadCalls.add(SquadCall(squadId, goal))
        return take(squadSteps, "runSquad")()
    }
}

class SquadsStoreTest {
    private fun j(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject

    private fun capable() = setOf(ProtocolV1.Capability.SQUADS)

    private val squadFixture = """
        {"id":"squad-release","name":"Release","description":"the release squad","workspaceId":"w-1","leadPreset":"liangshen","order":1,
         "members":[
           {"id":"m-lead","name":"Lead","preset":"liangshen","permission":"workspace-write"},
           {"id":"m-review","name":"Reviewer","model":"deepseek/deepseek-chat","reasoningEffort":"high","brief":"read the diff before the merge"}
         ]}
    """.trimIndent()

    private val run1 = """{"id":"run-1","squadId":"squad-release","kind":"member","memberId":"m-lead","sessionId":"session-a","createdAt":1760000001000,"status":"running"}"""
    private val run2 = """{"id":"run-2","squadId":"squad-release","kind":"member","memberId":"m-review","sessionId":"session-b","createdAt":1760000002000,"status":"running"}"""
    private val run3 = """{"id":"run-3","squadId":"squad-release","kind":"squad","sessionId":"session-c","createdAt":1760000003000,"status":"running"}"""

    @Test fun wireNamesRequestsAndModelParsing() {
        assertEquals("squads.state", ProtocolV1.Method.SQUADS_STATE)
        assertEquals("squads.list", ProtocolV1.Method.SQUADS_LIST)
        assertEquals("squads.runs", ProtocolV1.Method.SQUADS_RUNS)
        assertEquals("squads.runMember", ProtocolV1.Method.SQUADS_RUN_MEMBER)
        assertEquals("squads.runSquad", ProtocolV1.Method.SQUADS_RUN_SQUAD)
        assertEquals("squads.v1", ProtocolV1.Capability.SQUADS)
        assertEquals("squads-unavailable", ProtocolV1.Code.SQUADS_UNAVAILABLE)
        assertEquals("squads-run-unavailable", ProtocolV1.Code.SQUADS_RUN_UNAVAILABLE)

        val base = j("""{"squadId":"squad-release","memberId":"m-review"}""")
        assertEquals(base, SquadsRequest.runMember("squad-release", "m-review"))
        assertEquals(base, SquadsRequest.runMember("squad-release", "m-review", ""))
        assertEquals(base, SquadsRequest.runMember("squad-release", "m-review", "   \n "))
        assertEquals(
            j("""{"squadId":"squad-release","memberId":"m-review","firstMessage":"read the diff"}"""),
            SquadsRequest.runMember("squad-release", "m-review", "  read the diff "),
        )
        assertEquals(j("""{"squadId":"squad-release"}"""), SquadsRequest.runSquad("squad-release", "  "))
        assertEquals(
            j("""{"squadId":"squad-release","goal":"ship 0.5.0"}"""),
            SquadsRequest.runSquad("squad-release", " ship 0.5.0 "),
        )

        val squad = Squad.parse(j(squadFixture))!!
        assertEquals("the release squad", squad.summary)
        assertEquals("w-1", squad.workspaceId)
        assertEquals("liangshen", squad.leadPreset)
        assertEquals(1, squad.order)
        assertEquals(2, squad.memberCount)
        assertEquals("Release", squad.title)
        assertEquals("read the diff before the merge", squad.members[1].brief)
        assertEquals("deepseek/deepseek-chat", squad.members[1].model)
        assertEquals("audit-only", SquadMember.parse(j("""{"id":"m","name":"M","permission":"audit-only"}"""))?.permission)
        assertNull(SquadMember.parse(j("""{"id":"m","name":"M","brief":"","model":"  "}"""))?.brief)
        assertNull(Squad.parse(j("""{"id":""}""")))
        assertEquals("fallback-id", Squad.parse(j("""{"id":"fallback-id","name":"   "}"""))?.title)

        assertNull(SquadRun.parse(j("""{"id":"r","squadId":"s","createdAt":1}""")))
        assertNull(SquadRun.parse(j("""{"id":"r","squadId":"s","kind":"team","createdAt":1}""")))
        assertNull(SquadRun.parse(j("""{"id":"","squadId":"s","kind":"member","createdAt":1}""")))
        assertNull(SquadRun.parse(j("""{"id":"r","squadId":"s","kind":"member"}""")))
        val failed = SquadRun.parse(j("""{"id":"run-x","squadId":"s","kind":"squad","createdAt":1,"status":"failed","failure":"session/create refused"}"""))!!
        assertEquals(SquadRunKind.SQUAD, failed.kind)
        assertEquals(SquadRunStatus.Failed, failed.status)
        assertNull(failed.sessionId)
        assertEquals("session/create refused", failed.failure)
        assertEquals("running", SquadRunStatus("running").word)
        assertEquals("settled", SquadRunStatus("settled").word)
        assertEquals(SquadRunStatus.Settled, SquadRunStatus("settled"))
        assertEquals("unknown", SquadRunStatus("").word)
        assertEquals("paused", SquadRunStatus("paused").word)
        assertFalse(SquadRunStatus("paused").isRunning)
        assertTrue(SquadRunStatus("running").isRunning)

        assertNull(SquadsState.parse(j("""{"squads":[]}""")))
        assertNull(SquadsState.parse(j("""{"runs":[]}""")))
        val stAbs = SquadsState.parse(j("""{"squads":[],"runs":[]}"""))!!
        assertNull(stAbs.presets)
        assertNull(stAbs.ownerPid)
        val stEmp = SquadsState.parse(j("""{"squads":[],"runs":[],"presets":[],"host":{"ownerPid":4242}}"""))!!
        assertEquals(emptyList<String>(), stEmp.presets)
        assertEquals(4242, stEmp.ownerPid)
        assertNull(SquadsHalf.runs(j("""{}""")))
        assertNotNull(SquadsHalf.squads(j("""{"squads":[]}""")))
    }

    @Test fun capabilityGateBlocksAllFiveMethodsWithoutFrames() = runTest {
        val fake = FakeSquadsTransport()
        val s = SquadsStore(fake, capabilities = { emptySet() })
        assertFalse(s.isCapable)
        s.refresh()
        assertEquals(StoreAvailability.Unavailable("squads.v1"), s.availability)
        assertTrue(s.squads.isEmpty())
        assertTrue(s.errorMessage == null)
        assertFalse(s.loadList())
        assertFalse(s.loadRuns())
        val om = s.runMember("s1", "m1", "go")
        val os = s.runSquad("s1", "ship")
        assertEquals(SquadRunOutcome.NotSent("This host doesn't run squads"), om)
        assertEquals(SquadRunOutcome.NotSent("This host doesn't run squads"), os)
        assertTrue(fake.calls.isEmpty())
        assertTrue(fake.memberCalls.isEmpty())
        assertTrue(fake.squadCalls.isEmpty())
        assertNull(s.lastRun)
    }

    @Test fun runningCountIgnoresRunsWhoseSquadNoLongerExists() {
        val squad = Squad("known", "Known")
        val runs = listOf(
            SquadRun("kept", "known", SquadRunKind.MEMBER, createdAt = 1, status = SquadRunStatus.Running),
            SquadRun("orphan-1", "gone-1", SquadRunKind.SQUAD, createdAt = 2, status = SquadRunStatus.Running),
            SquadRun("orphan-2", "gone-2", SquadRunKind.MEMBER, createdAt = 3, status = SquadRunStatus.Running),
        )
        val state = SquadsUiState(squads = listOf(squad), runs = runs)
        assertEquals(listOf("kept"), state.attachedRuns.map { it.id })
        assertEquals(1, state.attachedRuns.count { it.status.isRunning })
        assertTrue(SquadsUiState(squads = emptyList(), runs = runs).attachedRuns.isEmpty())
    }

    @Test fun unavailableCodesClearStateWhileInternalPreservesRefusal() = runTest {
        for (code in listOf("unknown-method", "squads-unavailable")) {
            val fake = FakeSquadsTransport()
            fake.stateSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure(code, "no")) }
            val s = SquadsStore(fake, capabilities = ::capable)
            s.refresh()
            assertEquals(StoreAvailability.Unavailable(code), s.availability)
            assertTrue(s.errorMessage == null)
            assertTrue(s.squads.isEmpty())
            assertTrue(s.runs.isEmpty())
        }
        val fInt = FakeSquadsTransport()
        fInt.stateSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure("internal", "workspaceRegistry missing")) }
        val sInt = SquadsStore(fInt, capabilities = ::capable)
        sInt.refresh()
        assertEquals(StoreAvailability.Unknown, sInt.availability)
        assertEquals("squads.state: internal — workspaceRegistry missing", sInt.errorMessage)
    }

    @Test fun refreshSingleFlightListAndRunsHalvesAndMemberDirectory() = runTest {
        val fake = FakeSquadsTransport()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val fullBody = j("""{"squads":[""" + squadFixture + """],"runs":[""" + run1 + """],"presets":["liangshen","coder"],"host":{"ownerPid":4242}}""")
        fake.stateSteps.add { entered.complete(Unit); gate.await(); fullBody }
        fake.listSteps.add {
            j("""{"squads":[{"id":"squad-2","name":"Second","members":[{"id":"m-x","name":"X","preset":"coder"}]}]}""")
        }
        fake.runsSteps.add { j("""{"runs":[""" + run2 + """]}""") }
        val s = SquadsStore(fake, capabilities = ::capable)

        val r1 = async { s.refresh() }
        entered.await()
        val r2 = async { s.refresh() }
        runCurrent()
        assertTrue(s.loading)
        assertEquals(listOf("state"), fake.calls)
        gate.complete(Unit)
        r1.await()
        r2.await()
        assertFalse(s.loading)
        assertEquals(StoreAvailability.Available, s.availability)
        assertEquals(1, s.squads.size)
        assertEquals(listOf("liangshen", "coder"), s.presets)
        assertEquals(4242, s.ownerPid)
        assertEquals(2, s.memberDirectory.size)
        assertEquals("m-review", s.member("squad-release", "m-review")?.id)
        assertEquals(1, s.membersByPreset("liangshen").size)

        assertTrue(s.loadList())
        assertEquals(listOf("squad-2"), s.squads.map { it.id })
        assertEquals(listOf("run-1"), s.runs.map { it.id })

        assertTrue(s.loadRuns())
        assertEquals(listOf("run-2"), s.runs.map { it.id })
        assertEquals(listOf("squad-2"), s.squads.map { it.id })
        assertEquals(listOf("state", "list", "runs"), fake.calls)
    }

    @Test fun runMemberAndRunSquadSuccessUpsertAndReadRuns() = runTest {
        val fake = FakeSquadsTransport()
        fake.stateSteps.add { j("""{"squads":[""" + squadFixture + """],"runs":[""" + run1 + """]}""") }
        fake.memberSteps.add { j("{\"run\":" + run2 + "}") }
        fake.runsSteps.add { j("""{"runs":[""" + run2 + "," + run1 + """]}""") }
        val s = SquadsStore(fake, capabilities = ::capable)
        s.refresh()
        val outcome = s.runMember("squad-release", "m-review", "read the diff")
        assertTrue(outcome is SquadRunOutcome.Started)
        assertEquals("run-2", outcome.run?.id)
        assertEquals(SquadRunKind.MEMBER, outcome.run?.kind)
        assertEquals("session-b", outcome.run?.sessionId)
        assertEquals(s.lastRun, outcome.run)
        assertEquals(listOf("run-2", "run-1"), s.runs.map { it.id })
        assertNull(s.runningMemberId)
        assertNull(outcome.failure)
        assertEquals(listOf("state", "runMember", "runs"), fake.calls)
        assertEquals(MemberCall("squad-release", "m-review", "read the diff"), fake.memberCalls[0])

        fake.squadSteps.add { j("{\"run\":" + run3 + "}") }
        val os = s.runSquad("squad-release", "ship 0.5.0")
        assertTrue(os is SquadRunOutcome.Started)
        assertEquals(SquadRunKind.SQUAD, os.run?.kind)
        assertEquals("run-3", s.runs.first { it.id == "run-3" }.id)
        assertTrue(s.runs.any { it.id == "run-3" })
        assertNull(s.runningSquadId)
        assertEquals(SquadCall("squad-release", "ship 0.5.0"), fake.squadCalls[0])
    }

    @Test fun runRefusalsUnreadableMissingAndNotConnected() = runTest {
        val fake = FakeSquadsTransport()
        fake.stateSteps.add { j("""{"squads":[""" + squadFixture + """],"runs":[]}""") }
        fake.memberSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure("team-not-found", "no team has that id")) }
        fake.squadSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.SQUADS_RUN_UNAVAILABLE, "no loopback run route")) }
        fake.squadSteps.add { throw BridgeRequestFailure.NotConnected }
        fake.squadSteps.add { j("""{"run":{}}""") }
        val s = SquadsStore(fake, capabilities = ::capable)
        s.refresh()

        val o4m = s.runMember("squad-404", "m-lead") as SquadRunOutcome.Refused
        assertEquals("team-not-found", o4m.bridgeFailure.code)
        assertEquals("no team has that id", o4m.bridgeFailure.message)
        assertEquals("team-not-found — no team has that id", o4m.failure)
        assertEquals(listOf("squad-release"), s.squads.map { it.id })
        assertEquals(StoreAvailability.Available, s.availability)
        assertEquals("squads.runMember: team-not-found — no team has that id", s.errorMessage)
        assertNull(s.lastRun)

        val o4s = s.runSquad("squad-release") as SquadRunOutcome.Refused
        assertEquals(ProtocolV1.Code.SQUADS_RUN_UNAVAILABLE, o4s.bridgeFailure.code)
        assertEquals(StoreAvailability.Available, s.availability)
        assertEquals(1, s.squads.size)

        val nc = s.runSquad("squad-release")
        assertTrue(nc is SquadRunOutcome.Failed)
        assertTrue(s.errorMessage?.contains("squads.runSquad") == true)
        assertEquals(StoreAvailability.Available, s.availability)

        val ur = s.runSquad("squad-release") as SquadRunOutcome.Unreadable
        assertEquals("The host's reply didn't include the run", ur.reason)
        assertNull(s.lastRun)
        assertEquals("The host's reply didn't include the run", s.errorMessage)

        val beforeCalls = fake.calls.size
        assertEquals(SquadRunOutcome.NotSent("This run is missing its squad or member"), s.runMember("s1", ""))
        assertEquals(SquadRunOutcome.NotSent("This run is missing its squad or member"), s.runSquad("  "))
        assertEquals(beforeCalls, fake.calls.size)
    }

    @Test fun runsForSortingAndUnknownMethodDuringRun() = runTest {
        val fake = FakeSquadsTransport()
        val mkRun = { id: String, squad: String, at: Long ->
            "{\"id\":\"" + id + "\",\"squadId\":\"" + squad + "\",\"kind\":\"member\",\"sessionId\":\"s\",\"createdAt\":" + at + ",\"status\":\"running\"}"
        }
        fake.stateSteps.add {
            j("""{"squads":[],"runs":[""" +
                mkRun("old", "a", 1000) + "," + mkRun("other", "b", 9000) + "," +
                mkRun("tie-1", "a", 2000) + "," + mkRun("tie-2", "a", 2000) + "," +
                mkRun("new", "a", 3000) + """]}""")
        }
        val s = SquadsStore(fake, capabilities = ::capable)
        s.refresh()
        assertEquals(listOf("new", "tie-1", "tie-2", "old"), s.runsFor("a").map { it.id })
        assertEquals(listOf("other"), s.runsFor("b").map { it.id })
        assertTrue(s.runsFor("missing").isEmpty())

        fake.memberSteps.add { throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.UNKNOWN_METHOD, "no squads")) }
        val out = s.runMember("a", "m")
        assertTrue(out is SquadRunOutcome.Refused)
        assertEquals(StoreAvailability.Unavailable(ProtocolV1.Code.UNKNOWN_METHOD), s.availability)
    }
}
