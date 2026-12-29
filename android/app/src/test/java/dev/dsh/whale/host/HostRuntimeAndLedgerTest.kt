package dev.dsh.whale.host

import dev.dsh.whale.account.HostLedger
import dev.dsh.whale.account.HostSecretVault
import dev.dsh.whale.account.InMemoryKeyValuePrefs
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.PrefsPairingOriginStore
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.RemoteSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.*
import org.junit.Test

private class MemSecrets : HostSecretVault {
    val map = mutableMapOf<String, String>()
    override fun loadString(account: String): String? = map[account]
    override fun storeString(value: String, account: String) { map[account] = value }
    override fun removeString(account: String) { map.remove(account) }
}

private fun makeLedger(prefs: InMemoryKeyValuePrefs = InMemoryKeyValuePrefs(), secrets: MemSecrets = MemSecrets()): HostLedger =
    HostLedger(prefs, secrets, PrefsPairingOriginStore(prefs), nowEpochSeconds = { 1000L })

private fun host(id: String, alias: String = id, origin: String = "wss://$id.example.com"): PairedHost =
    PairedHost(
        id = id, alias = alias, origin = origin, deviceId = "dev-$id",
        pairedAtEpochSeconds = 1000L, lastUsedAtEpochSeconds = 1000L,
    )

private class FakePoolLink(
    override val transport: FakePoolTransport,
    override val credentialStamp: String = "",
) : HostPoolLink {
    var startCount = 0
    var stopCount = 0
    override fun start() { startCount += 1 }
    override fun stop() { stopCount += 1 }
}

private class FakePoolTransport : OpsTransport {
    override val capabilities = MutableStateFlow(setOf(
        ProtocolV1.Capability.APPROVALS_QUERY, ProtocolV1.Capability.QUESTION_LIST,
        ProtocolV1.Capability.JOBS, "host.ops.v1",
    ))
    override val link = MutableStateFlow<LinkState>(LinkState.Live(true))
    private val _signals = MutableSharedFlow<BridgeSignal>(extraBufferCapacity = 32)
    override val signals: Flow<BridgeSignal> = _signals
    val calls = mutableListOf<String>()

    override suspend fun requestElement(method: String, payload: JsonObject): JsonElement {
        calls += method
        return when (method) {
            ProtocolV1.Method.SESSION_LIST -> buildJsonObject {
                putJsonArray("sessions") {
                    add(buildJsonObject { put("id", "sess-1"); put("title", "Run"); put("updatedAt", 10.0); put("agentRunning", true) })
                }
            }
            ProtocolV1.Method.APPROVAL_LIST -> buildJsonObject {
                put("complete", true)
                putJsonArray("approvals") {
                    add(buildJsonObject { put("id", "ap-1"); put("sessionId", "sess-1"); put("toolName", "bash"); put("summary", "run it"); put("state", "open") })
                }
            }
            ProtocolV1.Method.QUESTION_LIST -> buildJsonObject { put("complete", true); putJsonArray("questions") {} }
            ProtocolV1.Method.JOBS_LIST -> buildJsonObject { putJsonArray("jobs") {} }
            "host.readiness" -> buildJsonObject {
                put("ready", true)
                put("hostTag", "tag-${link.value.hashCode() % 7}")
                put("domains", buildJsonObject { put("session", buildJsonObject { put("available", true) }) })
            }
            else -> JsonObject(emptyMap())
        }
    }
}

class HostRuntimeAndLedgerTest {

    @Test
    fun `HostLedger isolates tokens emits revision and resolves unique hostTags`() {
        val ledger = makeLedger()
        val r0 = ledger.revision.value
        ledger.add(host("h1", "Mac"), "token-one")
        ledger.add(host("h2", "Mac"), "token-two")
        assertEquals(2, ledger.hosts.size)
        assertEquals("token-one", ledger.token("h1"))
        assertEquals("token-two", ledger.token("h2"))
        assertEquals("Mac", ledger.host("h1")!!.alias)
        assertEquals("Mac 2", ledger.host("h2")!!.alias)
        val beforeRename = ledger.revision.value
        ledger.rename("h2", "Studio")
        assertTrue(ledger.revision.value > beforeRename)
        assertEquals("Studio", ledger.host("h2")!!.alias)

        ledger.noteHostTag("h1", "mac-tag-1")
        assertEquals("h1", ledger.hostIdForTag("mac-tag-1"))
        ledger.noteHostTag("h2", "mac-tag-1")
        assertNull("ambiguous hostTag must not map to arbitrary host", ledger.hostIdForTag("mac-tag-1"))
        assertTrue(ledger.revision.value > r0)

        ledger.forget("h2")
        assertNull(ledger.token("h2"))
        assertEquals("h1", ledger.hostIdForTag("mac-tag-1"))
    }

    @Test
    fun `pool only links non-active hosts keeps one link per host and pauses background auto refresh without killing sockets`() = runTest {
        val ledger = makeLedger()
        ledger.add(host("A"), "tokA")
        ledger.add(host("B"), "tokB")
        ledger.add(host("C"), "tokC")
        ledger.setActive("A")
        val links = mutableMapOf<String, MutableList<FakePoolLink>>()
        val pool = HostAggregationStore(
            scope = backgroundScope,
            linkFactory = { h ->
                val l = FakePoolLink(FakePoolTransport(), credentialStamp = h.id)
                links.getOrPut(h.id) { mutableListOf() }.add(l)
                l
            },
        )
        pool.sync(ledger.hosts, ledger.activeId)
        pool.sync(ledger.hosts, ledger.activeId) // idempotent
        runCurrent()
        assertTrue(links["A"].isNullOrEmpty())
        assertEquals(1, links["B"]!!.size)
        assertEquals(1, links["C"]!!.size)
        assertNotNull(pool.poolTransport("B"))
        assertNull(pool.poolTransport("A"))

        pool.refresh("B", manual = true)
        val summaryB = pool.summaryFor("B")!!
        assertTrue(summaryB.isLive)
        assertEquals(1, summaryB.approvals.size)
        assertEquals(1, summaryB.runningCount)

        pool.setForeground(false)
        // Pool sockets stay open best-effort so bridge pairedClients never drops to 0 on backgrounding.
        assertEquals(0, links["B"]!!.single().stopCount)
        assertEquals(0, links["C"]!!.single().stopCount)
        assertTrue(pool.summaryFor("B")!!.isLive)
        assertEquals(1, pool.summaryFor("B")!!.approvals.size)
        val transportB = links["B"]!!.single().transport as FakePoolTransport
        val callsBeforeAutoRefresh = transportB.calls.size
        pool.refresh("B", manual = false) // auto refresh paused in background
        assertEquals(callsBeforeAutoRefresh, transportB.calls.size)
        pool.refresh("B", manual = true) // explicit/manual refresh still allowed
        assertTrue(transportB.calls.size > callsBeforeAutoRefresh)

        pool.setForeground(true)
        runCurrent()
        assertEquals(1, links["B"]!!.single().startCount) // socket was never closed
        pool.close()
    }

    @Test
    fun `switching active host retires target pool before main and never duplicates sockets`() = runTest {
        val ledger = makeLedger()
        ledger.add(host("A"), "tokA")
        ledger.add(host("B"), "tokB")
        ledger.setActive("A")
        val liveLinks = mutableMapOf<String, MutableList<FakePoolLink>>()
        val registry = HostRuntimeRegistry(
            ledger = ledger,
            scope = backgroundScope,
            activeTransportProvider = { FakePoolTransport() },
            poolLinkFactory = { h ->
                val l = FakePoolLink(FakePoolTransport(), h.id)
                liveLinks.getOrPut(h.id) { mutableListOf() }.add(l)
                l
            },
            initialActiveState = { SessionState(link = LinkState.Live(true), sessions = listOf(RemoteSession("as", "Active session", 1.0, true))) },
        )
        registry.start()
        runCurrent()
        assertTrue(liveLinks["A"].isNullOrEmpty())
        assertEquals(1, liveLinks["B"]!!.size)

        // Switch A -> B: pool link for B retired before main switch.
        registry.beforeActiveHostSwitch("B")
        assertEquals(1, liveLinks["B"]!!.single().stopCount)
        ledger.setActive("B")
        registry.afterActiveHostSwitch()
        runCurrent()
        // Now pool serves A only; B pool link never restarted for active B.
        assertEquals(1, liveLinks["B"]!!.size)
        assertEquals(1, liveLinks["B"]!!.single().startCount)
        assertTrue(liveLinks["A"]!!.isNotEmpty())
        assertNull(registry.poolTransportFor("B"))
        assertNotNull(registry.poolTransportFor("A"))
        registry.close()
    }

    @Test
    fun `registry resolves hostId and hostTag deep links fail closed on unknown or duplicate hostId`() = runTest {
        val ledger = makeLedger()
        ledger.add(host("h1", "One"), "t1")
        ledger.add(host("h2", "Two"), "t2")
        ledger.setActive("h1")
        ledger.noteHostTag("h2", "studio-tag")
        val registry = HostRuntimeRegistry(
            ledger = ledger,
            scope = backgroundScope,
            activeTransportProvider = { FakePoolTransport() },
            poolLinkFactory = { FakePoolLink(FakePoolTransport(), it.id) },
        )
        val explicit = registry.resolveSessionDeepLink("whale://session/s1?aid=a1&hostId=h2")!!
        assertEquals("h2", explicit.hostId)
        assertTrue(explicit.shouldSwitchHost)
        assertEquals("whale://session/s1?aid=a1", explicit.cleanedUrl)

        val tagged = registry.resolveSessionDeepLink("whale://session/s2?hostTag=studio-tag")!!
        assertEquals("h2", tagged.hostId)
        assertTrue(tagged.shouldSwitchHost)

        assertNull(registry.resolveSessionDeepLink("whale://session/s3?hostId=does-not-exist"))
        assertNull(registry.resolveSessionDeepLink("whale://session/s3?hostId=h2&hostId=h1"))

        val answer = registry.resolveSessionDeepLink("whale://answer?session=s2&key=s2%2Fc1&hostId=h2")!!
        assertEquals("h2", answer.hostId)
        assertEquals("s2/c1", answer.questionKey)
        assertEquals("s2", answer.sessionId)
        assertTrue(answer.shouldSwitchHost)
        assertNull(registry.resolveSessionDeepLink("whale://answer?session=s2&key=s1%2Fc1&hostId=h2"))

        val active = registry.resolveSessionDeepLink("whale://session/s4?aid=aa")!!
        assertEquals("h1", active.hostId)
        assertFalse(active.shouldSwitchHost)
        assertEquals("whale://session/s4?aid=aa", active.cleanedUrl)
        registry.close()
    }

    @Test
    fun `credential stamp change retires old pool link and builds fresh one`() = runTest {
        val ledger = makeLedger()
        ledger.add(host("A"), "tokA")
        ledger.add(host("B"), "tokB")
        ledger.setActive("A")
        val stamps = mutableMapOf("A" to "stampA1", "B" to "stampB1")
        val created = mutableListOf<Pair<String, String>>()
        val pool = HostAggregationStore(
            scope = backgroundScope,
            linkFactory = { h ->
                FakePoolLink(FakePoolTransport(), stamps[h.id] ?: "").also {
                    created.add(h.id to (stamps[h.id] ?: ""))
                }
            },
        )
        pool.sync(ledger.hosts, ledger.activeId, stamps)
        assertEquals(1, created.count { it.first == "B" && it.second == "stampB1" })
        stamps["B"] = "stampB2"
        pool.sync(ledger.hosts, ledger.activeId, stamps)
        assertEquals(1, created.count { it.first == "B" && it.second == "stampB2" })
        pool.close()
    }
}
