package dev.dsh.whale.host

import dev.dsh.whale.account.InMemoryKeyValuePrefs
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.DeepLinkParser
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.QuestionOption
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.RemoteSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.*
import org.junit.Test

internal class FakeDomainTransport(
    caps: Set<String> = setOf(
        ProtocolV1.Capability.APPROVALS_QUERY, ProtocolV1.Capability.QUESTION_LIST,
        ProtocolV1.Capability.JOBS, "host.ops.v1",
    ),
) : OpsTransport {
    override val capabilities = MutableStateFlow(caps)
    override val link = MutableStateFlow<LinkState>(LinkState.Live(true))
    override val signals: Flow<dev.dsh.whale.core.BridgeSignal> = MutableSharedFlow()
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val handlers = mutableMapOf<String, suspend (JsonObject) -> JsonElement>()

    override suspend fun requestElement(method: String, payload: JsonObject): JsonElement {
        calls += method to payload
        handlers[method]?.let { return it(payload) }
        return when (method) {
            ProtocolV1.Method.APPROVAL_LIST -> buildJsonObject { put("complete", true); putJsonArray("approvals") {} }
            ProtocolV1.Method.QUESTION_LIST -> buildJsonObject { put("complete", true); putJsonArray("questions") {} }
            else -> JsonObject(emptyMap())
        }
    }
}

class HostDomainAndPushTest {

    @Test
    fun `read-only methods exclude writes and include schedule terminal files and diagnostics reads`() {
        val reads = listOf(
            "schedule.list", "schedule.view", "schedule.history", "schedule.catalog", "schedule.deliveryLimits",
            "terminal.list", "terminal.shells", "jobs.list", "jobs.output",
            "files.list", "files.read", "files.stat", "files.readBytes", "files.search",
            "host.readiness", "devices.list", "diagnostics.link", "plugins.list", "approval.list",
        )
        for (m in reads) assertFalse("expected read-only: $m", BridgeClient.isBusinessWriteMethod(m))
        val writes = listOf("schedule.edit", "schedule.run", "schedule.create", "devices.revoke", "approval.resolve", "question.answer", "terminal.input", "push.register", "push.prefs")
        for (m in writes) assertTrue("expected write: $m", BridgeClient.isBusinessWriteMethod(m))
    }

    @Test
    fun `client hello declares push prefs without advertising cloud push`() {
        val client = BridgeClient(
            originProvider = { "wss://example.com" },
            tokenProvider = { null },
            log = dev.dsh.whale.core.EventLog(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
        )
        val method = BridgeClient::class.java.getDeclaredMethod("clientHelloPayload", Boolean::class.javaPrimitiveType)
        method.isAccessible = true
        val hello = method.invoke(client, false) as JsonObject
        val caps = (hello["cap"] as JsonArray).map { (it as JsonPrimitive).content }.toSet()
        assertTrue("push.prefs.v1" in caps)
        assertFalse("push.fcm.v1" in caps)
        assertEquals(ProtocolV1.PROTO.toString(), hello["proto"]?.let { (it as JsonPrimitive).content })
        client.stop()
    }

    @Test fun `enabled hello negotiates FCM without disabling preference sync`() {
        val client = BridgeClient(
            originProvider = { "wss://example.com" }, tokenProvider = { null },
            log = dev.dsh.whale.core.EventLog(), scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
            fcmEnabled = true,
        )
        val method = BridgeClient::class.java.getDeclaredMethod("clientHelloPayload", Boolean::class.javaPrimitiveType)
        method.isAccessible = true
        val hello = method.invoke(client, false) as JsonObject
        val caps = (hello["cap"] as JsonArray).map { (it as JsonPrimitive).content }
        assertEquals(1, caps.count { it == "push.fcm.v1" })
        assertTrue("push.prefs.v1" in caps)
        client.stop()
    }

    @Test fun `cloud notifications never fall back to the current host when markers disagree`() {
        val base = mapOf("s" to "session", "approvalId" to "a1", "st" to "approval")
        assertNull(PushPresentationPlanner.plan(base + ("hostTag" to "unknown"), singleHostId = "only"))
        assertNull(PushPresentationPlanner.plan(base + ("hostId" to "forgotten"), singleHostId = "only"))
        assertNull(PushPresentationPlanner.plan(base + mapOf("hostId" to "h1", "hostTag" to "studio"),
            isKnownHostId = { it == "h1" }, resolveHostTag = { "h2" }))
        assertNull(PushPresentationPlanner.plan(base)?.hostId)
        assertEquals("only", PushPresentationPlanner.plan(base, singleHostId = "only")?.hostId)
    }

    @Test fun `running rows count parent once and never open orphaned child or wrong host`() {
        val summary = HostAggregateSummary.build("second", true, "live", listOf(
            RemoteSession("root", "Root", 10.0, false),
            RemoteSession("child", "Child", 11.0, true, parentSessionId = "root", origin = "subagent"),
            RemoteSession("orphan", "Orphan", 12.0, true, parentSessionId = "missing", origin = "subagent"),
        ), emptyList())
        val overview = MultiHostAggregator.overview(listOf(summary))
        assertEquals(1, overview.runningCount)
        assertEquals(summary, overview.byHost["second"])
        assertEquals("whale://session/root?hostId=second", overview.runningRows.single().deepLinkUrl)
    }

    @Test
    fun `host deep links carry hostId and exact aid and strip host routing cleanly`() {
        assertEquals("whale://session/s-1?hostId=h-2", HostDeepLinks.sessionUrl("s-1", hostId = "h-2"))
        val url = HostDeepLinks.sessionUrl("s-1", hostId = "h-2", approvalId = "aid-1", questionKey = "s-1/c-1")!!
        val parsed = DeepLinkParser.parseOrNull(url) as DeepLink.Session
        assertEquals("s-1", parsed.id)
        assertEquals("aid-1", parsed.approvalId)
        assertEquals("h-2", HostDeepLinks.hostIdFrom(url))
        assertEquals("s-1/c-1", HostDeepLinks.queryValue(url, "key"))
        val stripped = HostDeepLinks.stripHostRouting(url)
        assertEquals("whale://session/s-1?aid=aid-1&key=s-1%2Fc-1", stripped)
        assertTrue(HostDeepLinks.hasQueryParameter("whale://session/s?hostId=h1&hostId=h2", "hostId"))
        assertNull(HostDeepLinks.hostIdFrom("whale://session/s?hostId=h1&hostId=h2"))
    }

    @Test
    fun `push target detects conflicting approval ids and url fallback`() {
        val ok = HostDeepLinks.pushTarget(mapOf("s" to "s1", "st" to "approval", "approvalId" to "a1", "hostTag" to "mac-a"))!!
        assertEquals("a1", ok.approvalId)
        assertTrue(ok.isApprovalEvent)
        assertEquals("mac-a", ok.hostTag)
        val conflict = HostDeepLinks.pushTarget(mapOf("s" to "s1", "st" to "approval", "approvalId" to "a1", "aid" to "a2"))!!
        assertTrue(conflict.approvalConflict)
        assertNull(conflict.approvalId)
        val fromUrl = HostDeepLinks.pushTarget(mapOf("url" to "whale://session/s9?aid=a9", "st" to "approval"))!!
        assertEquals("s9", fromUrl.sessionId)
        assertEquals("a9", fromUrl.approvalId)
    }

    @Test
    fun `push presentation planner routes approval by aid type st and suppresses missing aid buttons`() {
        val byAid = PushPresentationPlanner.plan(mapOf("s" to "s1", "st" to "approval", "approvalId" to "a-10", "hostTag" to "tagB"), isKnownHostId = { false }, resolveHostTag = { tag -> if (tag == "tagB") "h-b" else null })
        assertTrue(byAid is PushPresentation.Approval)
        byAid as PushPresentation.Approval
        assertEquals("a-10", byAid.approvalId)
        assertTrue(byAid.actionsEnabled)
        assertEquals("h-b", byAid.hostId)

        val byType = PushPresentationPlanner.plan(mapOf("s" to "s2", "type" to "approval", "approvalId" to "a-11"))
        assertTrue(byType is PushPresentation.Approval && byType.actionsEnabled)

        val noAid = PushPresentationPlanner.plan(mapOf("s" to "s3", "st" to "approval"))
        assertTrue(noAid is PushPresentation.Approval)
        assertFalse((noAid as PushPresentation.Approval).actionsEnabled)
        assertEquals("", noAid.approvalId)

        val turn = PushPresentationPlanner.plan(mapOf("s" to "s4", "st" to "turn-end"))
        assertTrue(turn is PushPresentation.Turn)

        val question = PushPresentationPlanner.plan(mapOf("s" to "s5", "st" to "question", "questionKey" to "s5/c1"))
        assertTrue(question is PushPresentation.Question)
        assertEquals("c1", (question as PushPresentation.Question).callId)
    }

    @Test
    fun `multi host aggregator merges todos deterministically with hostId deep links`() {
        val a = HostAggregateSummary.build(
            hostId = "hA", isLive = true, linkWord = "live",
            rawSessions = listOf(RemoteSession("sa", "A session", 10.0, true)),
            rawApprovals = listOf(ApprovalPrompt("ap1", "sa", "Allow A", "bash")),
            rawQuestions = listOf(QuestionRequest("sa", "c1", "open", listOf(RemoteQuestion("q1", "Pick?", header = "Choice")))),
            lastUpdatedAtMs = 1000L,
        )
        val b = HostAggregateSummary.build(
            hostId = "hB", isLive = true, linkWord = "live",
            rawSessions = listOf(RemoteSession("sb", "B session", 20.0, true)),
            rawApprovals = listOf(ApprovalPrompt("ap2", "sb", "Allow B", "bash")),
            rawJobs = listOf(JobView("j1", "shell", "failed job", JobStatus.Failed, "sb", finishedAt = 50.0)),
            lastUpdatedAtMs = 2000L,
        )
        val overview = MultiHostAggregator.overview(listOf(b, a), aliases = mapOf("hA" to "Alpha", "hB" to "Beta"), preferredOrder = listOf("hA", "hB"))
        assertEquals(2, overview.hostCount)
        assertEquals(3, overview.waitingCount)
        assertEquals(1, overview.failureCount)
        assertEquals(2, overview.runningCount)
        assertEquals(listOf("hB", "hA", "hA", "hB"), overview.todos.map { it.hostId })
        assertEquals(HostTodoItem.Kind.APPROVAL, overview.todos[0].kind)
        assertEquals(HostTodoItem.Kind.APPROVAL, overview.todos[1].kind)
        assertEquals("whale://session/sb?aid=ap2&hostId=hB", overview.todos[0].deepLinkUrl)
        assertEquals("whale://session/sa?aid=ap1&hostId=hA", overview.todos[1].deepLinkUrl)
    }

    @Test
    fun `push preferences wire roundtrip caps muted list and local filter matches bridge rules`() {
        val muted = (1..600).map { "s$it" }.toSet() + setOf("bad\nkey")
        val prefs = HostPushPreferences(
            tier = PushPreferenceTier.DECISIONS,
            mutedSessionIds = muted,
            quietHours = PushQuietHours(enabled = true, startMinute = 22 * 60, endMinute = 7 * 60),
        )
        val payload = PushPreferencesWire.payload(prefs, timeZone = "UTC")
        val parsed = PushPreferencesWire.parsePreferences(buildJsonObject { put("preferences", payload) })!!
        assertEquals(512, parsed.mutedSessionIds.size)
        assertEquals(PushPreferenceTier.DECISIONS, parsed.tier)
        assertTrue(parsed.quietHours.enabled)
        assertEquals("UTC", (payload["timeZone"] as JsonPrimitive).content)
        // Muted silences even approvals.
        val firstMuted = parsed.mutedSessionIds.first()
        assertFalse(PushPreferencesWire.shouldDeliverLocally(parsed, "approval", firstMuted))
        // Quiet hours and decisions-only tier never block decision events.
        assertFalse(PushPreferencesWire.shouldDeliverLocally(parsed, "turn-end", "other"))
        val quietAll = prefs.copy(tier = PushPreferenceTier.ALL)
        val at23 = java.time.ZonedDateTime.of(2026, 1, 1, 23, 0, 0, 0, java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        assertFalse(PushPreferencesWire.shouldDeliverLocally(quietAll, "turn-end", "other", at23, "UTC"))
        assertTrue(PushPreferencesWire.shouldDeliverLocally(quietAll, "question", "other", at23, "UTC"))
        val badTz = PushPreferencesWire.payload(prefs, timeZone = "Not/AZone")
        assertNull(badTz["timeZone"])
    }

    @Test
    fun `host readiness gate degrades on old host and flags unavailable domains`() = runTest {
        val oldTransport = FakeDomainTransport(caps = setOf("session.stream.v1"))
        val degraded = HostReadinessGate.check(oldTransport)
        assertTrue(degraded.canProceed)
        assertFalse(degraded.checked)
        assertTrue(oldTransport.calls.isEmpty())

        val newTransport = FakeDomainTransport()
        newTransport.handlers["host.readiness"] = {
            buildJsonObject {
                put("ready", false)
                put("proto", 1)
                put("minor", 23)
                put("hostTag", "mac-one")
                put("domains", buildJsonObject {
                    put("session", buildJsonObject { put("available", false) })
                    put("push", buildJsonObject { put("available", false) })
                })
            }
        }
        val checked = HostReadinessGate.check(newTransport, requirePush = true)
        assertFalse(checked.canProceed)
        assertTrue(checked.checked)
        assertEquals("mac-one", checked.hostTag)
        assertEquals(1, newTransport.calls.count { it.first == "host.readiness" })

        val offline = HostReadinessGate.check(newTransport, linkIsLive = false)
        assertFalse(offline.canProceed)
    }

    @Test
    fun `approval settler never falls back to latest and never retries uncertain writes`() = runTest {
        val t = FakeDomainTransport()
        // Blank aid: zero requests sent.
        val blank = ApprovalActionSettler.settle(t, "s1", "", "allowed-once", linkIsLive = true)
        assertTrue(blank is ApprovalSettleOutcome.NotSent)
        assertTrue(t.calls.isEmpty())

        // approval.list has only another approval: must NOT approve it.
        t.handlers[ProtocolV1.Method.APPROVAL_LIST] = {
            buildJsonObject {
                put("complete", true)
                putJsonArray("approvals") {
                    add(buildJsonObject { put("id", "other-aid"); put("sessionId", "s1"); put("state", "open") })
                }
            }
        }
        val notOpen = ApprovalActionSettler.settle(t, "s1", "wanted-aid", "allowed-once", linkIsLive = true)
        assertTrue(notOpen is ApprovalSettleOutcome.NotOpen)
        assertTrue(t.calls.none { it.first == ProtocolV1.Method.APPROVAL_RESOLVE })

        // Exact open approval resolves once with exact id.
        t.calls.clear()
        t.handlers[ProtocolV1.Method.APPROVAL_LIST] = {
            buildJsonObject {
                put("complete", true)
                putJsonArray("approvals") {
                    add(buildJsonObject { put("id", "wanted-aid"); put("sessionId", "s1"); put("state", "open") })
                }
            }
        }
        t.handlers[ProtocolV1.Method.APPROVAL_RESOLVE] = { JsonObject(emptyMap()) }
        val ok = ApprovalActionSettler.settle(t, "s1", "wanted-aid", "rejected", linkIsLive = true)
        assertTrue(ok is ApprovalSettleOutcome.Resolved)
        val resolveCalls = t.calls.filter { it.first == ProtocolV1.Method.APPROVAL_RESOLVE }
        assertEquals(1, resolveCalls.size)
        assertEquals("wanted-aid", resolveCalls.single().second.string("id"))
        assertEquals("rejected", resolveCalls.single().second.string("decision"))

        // Timeout during resolve: Uncertain and exactly one attempt (never blind retry).
        t.calls.clear()
        t.handlers[ProtocolV1.Method.APPROVAL_RESOLVE] = { throw BridgeRequestFailure.Timeout("approval.resolve") }
        val timeout = ApprovalActionSettler.settle(t, "s1", "wanted-aid", "allowed-once", linkIsLive = true)
        assertTrue(timeout is ApprovalSettleOutcome.Uncertain)
        assertEquals(1, t.calls.count { it.first == ProtocolV1.Method.APPROVAL_RESOLVE })
    }

    @Test
    fun `question settler verifies open option before sending once`() = runTest {
        val t = FakeDomainTransport()
        t.handlers[ProtocolV1.Method.QUESTION_LIST] = {
            dev.dsh.whale.core.WireJson.parseToJsonElement(
                """
                {"complete":true,"questions":[{"key":"s1/c1","sessionId":"s1","payload":{"sessionId":"s1","callId":"c1","state":"open","questions":[{"id":"q1","question":"Pick","multiSelect":false,"options":[{"label":"A"},{"label":"B"}]}]}}]}
                """.trimIndent(),
            )
        }
        t.handlers[ProtocolV1.Method.QUESTION_ANSWER] = { JsonObject(emptyMap()) }
        val wrongOption = QuestionActionSettler.settle(t, "s1/c1", "q1", option = "Z", linkIsLive = true)
        assertTrue(wrongOption is QuestionSettleOutcome.NotOpen)
        assertTrue(t.calls.none { it.first == ProtocolV1.Method.QUESTION_ANSWER })

        val ok = QuestionActionSettler.settle(t, "s1/c1", "q1", option = "B", linkIsLive = true)
        assertTrue(ok is QuestionSettleOutcome.Resolved)
        assertEquals(1, t.calls.count { it.first == ProtocolV1.Method.QUESTION_ANSWER })
    }
}
