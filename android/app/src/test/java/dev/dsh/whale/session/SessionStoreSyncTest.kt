package dev.dsh.whale.session

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.RosterGrouping
import dev.dsh.whale.session.model.RosterOrdering
import dev.dsh.whale.session.model.RosterScope
import dev.dsh.whale.session.model.TranscriptGap
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.TranscriptRender
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.session.wire.SessionBridge
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal data class RecordedCall(val method: String, val payload: JsonObject)

internal class FakeSessionBridge : SessionBridge {
    val linkFlow = MutableStateFlow<LinkState>(LinkState.Idle)
    val capsFlow = MutableStateFlow<Set<String>>(emptySet())
    private val signalsMutable = MutableSharedFlow<BridgeSignal>(replay = 64, extraBufferCapacity = 256)

    override val link: StateFlow<LinkState> get() = linkFlow
    override var viaRelay: Boolean = false
    override val hostCapabilities: StateFlow<Set<String>> get() = capsFlow
    override val signals: Flow<BridgeSignal> get() = signalsMutable

    val calls = ArrayList<RecordedCall>()
    val lifecycleCalls = ArrayList<String>()
    private val queued = HashMap<String, ArrayDeque<Any>>()
    var beforeRespond: (suspend (String, JsonObject) -> Unit)? = null
    var defaultResponder: ((String, JsonObject) -> JsonObject?)? = null

    fun goLive(paired: Boolean = true, capabilities: Set<String> = emptySet()) {
        capsFlow.value = capabilities
        linkFlow.value = LinkState.Live(paired)
    }

    fun enqueue(method: String, result: JsonObject) { queueFor(method).addLast(result) }
    fun enqueueError(method: String, error: Throwable) { queueFor(method).addLast(error) }
    fun refuse(method: String, code: String, message: String = "refused by host") =
        enqueueError(method, BridgeRequestFailure.Refused(BridgeFailure(code, message)))

    private fun queueFor(method: String): ArrayDeque<Any> = queued.getOrPut(method) { ArrayDeque() }

    fun callsTo(method: String): List<RecordedCall> = calls.filter { it.method == method }
    fun clearCalls() { calls.clear() }

    suspend fun emitEvent(seq: Long, topic: String, payload: JsonObject) {
        signalsMutable.emit(BridgeSignal.Event(seq, topic, payload))
        yield()
    }

    suspend fun emitGap(expected: Long, received: Long) {
        signalsMutable.emit(BridgeSignal.Gap(expected, received))
        yield()
    }

    override suspend fun request(method: String, payload: JsonObject): JsonObject {
        calls.add(RecordedCall(method, payload))
        beforeRespond?.invoke(method, payload)
        yield()
        val q = queued[method]
        if (q != null && q.isNotEmpty()) {
            val next = q.removeFirst()
            if (next is Throwable) throw next
            if (next is JsonObject) return next
        }
        val custom = defaultResponder?.invoke(method, payload)
        if (custom != null) return custom
        return defaultResult(method, payload)
    }

    override suspend fun requestElement(method: String, payload: JsonObject): kotlinx.serialization.json.JsonElement =
        request(method, payload)

    private fun defaultResult(method: String, payload: JsonObject): JsonObject = when (method) {
        ProtocolV1.Method.SESSION_LIST -> buildJsonObject {
            put("mode", "reset"); put("token", ""); put("sessions", JsonArray(emptyList()))
        }
        ProtocolV1.Method.SESSION_SNAPSHOT -> buildJsonObject {
            put("turns", JsonArray(emptyList())); put("lastSeq", 0); put("hasMore", false)
        }
        ProtocolV1.Method.SESSION_HISTORY, ProtocolV1.Method.SESSION_HISTORY_DEEP -> buildJsonObject {
            put("turns", JsonArray(emptyList())); put("hasMore", false)
        }
        ProtocolV1.Method.SESSION_PROMPT -> buildJsonObject { put("accepted", true) }
        ProtocolV1.Method.SESSION_INTERRUPT -> buildJsonObject { put("ok", true) }
        ProtocolV1.Method.APPROVAL_RESOLVE -> buildJsonObject { put("ok", true) }
        ProtocolV1.Method.QUESTION_ANSWER -> buildJsonObject { put("ok", true) }
        ProtocolV1.Method.SESSION_COMMAND -> buildJsonObject { put("matched", false) }
        ProtocolV1.Method.QUESTION_LIST -> buildJsonObject { put("questions", JsonArray(emptyList())); put("complete", true) }
        ProtocolV1.Method.UI_LIST -> buildJsonObject { put("cards", JsonArray(emptyList())); put("complete", true) }
        ProtocolV1.Method.SESSION_TITLES -> buildJsonObject { put("titles", buildJsonObject {}) }
        else -> buildJsonObject {}
    }

    override fun start() { lifecycleCalls.add("start") }
    override fun stop() { lifecycleCalls.add("stop") }
    override fun reconnectNow(reason: String) { lifecycleCalls.add("reconnect:" + reason) }
}

internal class FakeCredentialVault : dev.dsh.whale.session.wire.DeviceCredentialVault {
    var credential: DeviceCredential? = null
    override fun load(): DeviceCredential? = credential
    override fun save(credential: DeviceCredential) { this.credential = credential }
    override fun clear() { credential = null }
}

internal class FakeSigner : dev.dsh.whale.session.wire.SessionDeviceSigner {
    override val kindName: String = "fake-p256"
    var lastSigned: ByteArray? = null
    override fun publicKeySPKI(): ByteArray = ByteArray(65) { (it % 7 + 1).toByte() }
    override fun sign(message: ByteArray): ByteArray {
        lastSigned = message.copyOf()
        return ByteArray(64) { (it % 13 + 1).toByte() }
    }
}


internal class GatedCacheStore(
    private val delegate: dev.dsh.whale.session.cache.SessionCacheStore,
    private val onReadQuestions: (suspend (List<dev.dsh.whale.session.cache.CachedPendingQuestion>) -> Unit)? = null,
    private val onReadOutbox: (suspend (List<dev.dsh.whale.session.model.OutboxEntry>) -> Unit)? = null,
    private val onReadTranscript: (suspend () -> Unit)? = null,
) : dev.dsh.whale.session.cache.SessionCacheStore by delegate {
    override suspend fun loadTranscript(sessionId: String): dev.dsh.whale.session.cache.CachedTranscript? {
        val snapshot = delegate.loadTranscript(sessionId)
        onReadTranscript?.invoke()
        return snapshot
    }

    override suspend fun loadPendingQuestions(): List<dev.dsh.whale.session.cache.CachedPendingQuestion> {
        val snapshot = delegate.loadPendingQuestions()
        onReadQuestions?.invoke(snapshot)
        return snapshot
    }

    override suspend fun loadPendingOutbox(): List<dev.dsh.whale.session.model.OutboxEntry> {
        val snapshot = delegate.loadPendingOutbox()
        onReadOutbox?.invoke(snapshot)
        return snapshot
    }
}
internal class StoreHarness(
    private val testScope: TestScope,
    baselineRetries: List<Long> = listOf(1L, 1L),
    streamBatching: Boolean = false,
    val bridge: FakeSessionBridge = FakeSessionBridge(),
    val cache: dev.dsh.whale.session.cache.SessionCacheStore = dev.dsh.whale.session.cache.InMemorySessionCache(),
    val kv: dev.dsh.whale.session.cache.InMemoryKeyValueStore = dev.dsh.whale.session.cache.InMemoryKeyValueStore(),
    ownsBridgeLifecycle: Boolean = false,
    outboxTransientBackoffMillis: Long = 2_000L,
) {
    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScope.testScheduler))
    var clockMs: Long = 1_700_000_000_000L
    val store = SessionStore(
        bridge = bridge,
        scope = scope,
        cache = cache,
        kv = kv,
        nowMillis = { clockMs },
        baselineRetryDelaysMillis = baselineRetries,
        streamBatching = streamBatching,
        outboxTransientBackoffMillis = outboxTransientBackoffMillis,
        ownsBridgeLifecycle = ownsBridgeLifecycle,
    )

    suspend fun settle() {
        repeat(3) { yield() }
        testScope.advanceUntilIdle()
    }

    suspend fun goLive(paired: Boolean = true, caps: Set<String> = emptySet()) {
        bridge.goLive(paired, caps)
        settle()
    }

    fun close() {
        store.stop()
        scope.cancel()
    }
}

class RosterScopeStoreTest {
    @Test fun sameHostStorageRestoresRosterChoicesAcrossStoreRecreation() = runTest {
        val h = StoreHarness(this)
        try {
            val scope = RosterScope(
                grouping = RosterGrouping.WORKSPACE,
                ordering = RosterOrdering.MANUAL,
                hideBlank = true,
                hideSubagent = false,
                manualOrder = listOf("s2", "s1"),
                collapsedSections = setOf("cwd:/work/a"),
                collapsedParents = setOf("s1"),
            )
            h.store.saveRosterScope(scope)
            val recreated = SessionStore(FakeSessionBridge(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), kv = h.kv)
            assertEquals(scope, recreated.loadRosterScope())
            val otherHost = SessionStore(FakeSessionBridge(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            assertEquals(RosterScope(), otherHost.loadRosterScope())
        } finally {
            h.close()
        }
    }
}

private fun textTurn(vararg entries: Pair<Long, JsonObject>): JsonObject = buildJsonObject {
    put("seq", entries.firstOrNull()?.first ?: 0L)
    put("entries", JsonArray(entries.map { it.second }))
}

private fun entry(seq: Long, type: String, data: JsonObject): Pair<Long, JsonObject> =
    seq to buildJsonObject {
        put("seq", seq)
        put("time", 1_700_000_000_000L + seq)
        put("type", type)
        put("data", data)
    }

private fun snapshotPayload(lastSeq: Long, items: List<Pair<Long, JsonObject>>, hasMore: Boolean = false, extra: JsonObject? = null): JsonObject =
    buildJsonObject {
        put("turns", JsonArray(listOf(textTurn(*items.toTypedArray()))))
        put("lastSeq", lastSeq)
        put("hasMore", hasMore)
        extra?.let { for ((k, v) in it) put(k, v) }
    }

private fun userEntry(seq: Long, text: String, messageId: String = "um-" + seq): Pair<Long, JsonObject> =
    entry(seq, "user/message", buildJsonObject {
        put("text", text)
        put("id", messageId)
        put("source", buildJsonObject { put("kind", "user") })
    })

private fun assistantEntry(seq: Long, text: String): Pair<Long, JsonObject> =
    entry(seq, "assistant/message", buildJsonObject {
        put("message", buildJsonObject {
            put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) })))
        })
    })

class SessionStoreSyncTest {
    @Test fun startupWaitsForAPairingInsteadOfDiallingTheDefaultAddress() = runTest {
        val h = StoreHarness(this)
        try {
            val vault = FakeCredentialVault()
            h.store.adoptStoredCredential(vault)
            h.store.start()
            h.settle()
            h.store.start()
            h.store.reconnect()
            h.settle()
            assertTrue(h.store.state.value.unpaired)
            assertEquals(LinkState.Idle, h.store.state.value.link)
            assertTrue(h.bridge.lifecycleCalls.isEmpty())
            assertTrue(h.bridge.calls.isEmpty())

            vault.credential = DeviceCredential("token", "id", "test")
            h.store.adoptStoredCredential(vault, reconnect = true)
            assertEquals(listOf("reconnect:credential-adopted"), h.bridge.lifecycleCalls)
            assertFalse(h.store.state.value.unpaired)
        } finally { h.close() }
    }

    @Test fun pairedStartupStillConnectsWhenCollectorsAreAlreadyRunning() = runTest {
        val h = StoreHarness(this)
        try {
            h.settle()
            h.store.adoptStoredCredential(FakeCredentialVault().apply { credential = DeviceCredential("token", "id", "test") })
            h.store.start()
            h.store.start()
            h.settle()
            assertEquals(listOf("start"), h.bridge.lifecycleCalls)
        } finally { h.close() }
    }

    @Test fun snapshotReplacesBaselineAndNeverComparesLastSeqWithConnectionSeq() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(
                ProtocolV1.Method.SESSION_SNAPSHOT,
                snapshotPayload(50_000L, listOf(userEntry(10, "baseline question"), assistantEntry(11, "baseline answer"))),
            )
            h.goLive(true, setOf(ProtocolV1.Capability.STREAM))
            h.store.open("s1")
            h.settle()

            assertEquals("s1", h.store.state.value.selectedSessionId)
            assertEquals(HistoryStatus.READY, h.store.state.value.historyStatus)
            assertEquals(50_000L, h.store.state.value.lastAlignedSeq)
            assertEquals(2, h.store.state.value.transcript.size)

            // Connection event seq=2 is far below snapshot harness cursor 50,000: must NOT be treated as duplicate or gap.
            h.bridge.emitEvent(
                2L,
                ProtocolV1.Topic.SESSION_DELTA,
                buildJsonObject {
                    put("sessionId", "s1"); put("kind", "text"); put("text", " streaming"); put("blockIndex", 0)
                },
            )
            h.settle()
            assertTrue(h.store.state.value.transcript.any { it.kind == TranscriptItem.Kind.ASSISTANT && it.text.contains("streaming") })
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).size)

            // A new snapshot replaces baseline rows rather than appending.
            h.bridge.enqueue(
                ProtocolV1.Method.SESSION_SNAPSHOT,
                snapshotPayload(60_000L, listOf(userEntry(20, "replacement row"))),
            )
            h.store.refreshTranscript()
            h.settle()
            assertEquals(1, h.store.state.value.transcript.size)
            assertEquals("replacement row", h.store.state.value.transcript.single().text)
            assertEquals(60_000L, h.store.state.value.lastAlignedSeq)
        } finally {
            h.close()
        }
    }

    @Test fun relayUsesSmallFollowAndHistoryPagesAndReusesTheFinishedOpen() = runTest {
        val h = StoreHarness(this)
        val snapshot = ProtocolV1.Method.SESSION_SNAPSHOT
        try {
            h.bridge.viaRelay = true
            h.goLive(caps = setOf(ProtocolV1.Capability.SNAPSHOT_PAGE, ProtocolV1.Capability.DEEP_HISTORY))
            h.bridge.enqueue(snapshot, snapshotPayload(40L, listOf(userEntry(23, "cached")), hasMore = true))
            h.store.openSession("s1")
            h.store.ensureSessionOpen("s1")
            assertEquals(256L * 1024, h.bridge.callsTo(snapshot).single().payload.long("maxBytes"))
            h.store.loadOlderHistory()
            val page = h.bridge.callsTo(ProtocolV1.Method.SESSION_HISTORY_DEEP).single().payload
            assertEquals(23L, page.long("before"))
            assertEquals(256L * 1024, page.long("maxBytes"))
            h.bridge.viaRelay = false
            h.store.refreshTranscript()
            assertEquals(1536L * 1024, h.bridge.callsTo(snapshot).last().payload.long("maxBytes"))
        } finally { h.close() }
    }

    @Test fun cancelledHistoryFetchCanRetryTheSameCursorWhileLiveRowsArrive() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        val gate = CompletableDeferred<Unit>()
        try {
            h.goLive(caps = setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(30, listOf(userEntry(22, "latest")), hasMore = true))
            h.store.open("s1")
            h.bridge.beforeRespond = { method, _ -> if (method == deep) gate.await() }
            val page = launch { h.store.loadOlderHistory() }
            runCurrent()
            assertTrue(h.store.state.value.loadingOlderHistory)
            page.cancel()
            page.join()
            assertFalse(h.store.state.value.loadingOlderHistory)
            assertTrue(h.store.state.value.canLoadOlderHistory)
            h.bridge.beforeRespond = null
            h.bridge.emitEvent(1, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("messageId", "m-new"); put("text", "live")
            })
            h.settle()
            h.bridge.enqueue(deep, snapshotPayload(21, listOf(userEntry(10, "earlier"))))
            h.store.loadEntireHistory()
            assertEquals(listOf(22L, 22L), h.bridge.callsTo(deep).map { it.payload.long("before") })
            assertEquals(listOf("earlier", "latest", "live"), h.store.state.value.transcript.map { it.text })
            assertFalse(h.store.state.value.canLoadOlderHistory)
        } finally { h.close() }
    }

    @Test fun earlierCatalogPageRestoresNamesAndAnchorsEvenWithoutVisibleRowsOrRoster() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        try {
            h.goLive(caps = setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(99, listOf(userEntry(90, "latest")), hasMore = true))
            h.store.open("s1")
            h.settle()
            h.bridge.enqueue(deep, snapshotPayload(89, listOf(entry(42, "subagent/catalog", buildJsonObject {
                put("childId", "child-1"); put("callId", "spawn"); put("label", "Review")
            })), hasMore = true, extra = buildJsonObject { put("nextBefore", 42) }))
            h.bridge.enqueue(deep, snapshotPayload(41, listOf(userEntry(8, "first"))))
            h.store.loadEntireHistory()
            val restored = h.store.state.value.subagentRuns("s1").single()
            assertEquals("spawn", restored.callId)
            assertEquals("Review", restored.title)
            assertEquals(listOf("first", "latest"), h.store.state.value.transcript.map { it.text })
            h.bridge.enqueue(ProtocolV1.Method.SESSION_TITLES, buildJsonObject {
                put("titles", buildJsonObject { put("child-1", "Renamed"); put("unasked", "Ignore") })
            })
            h.store.loadTitles(listOf("child-1"))
            assertEquals("Renamed", h.store.state.value.subagentRuns("s1").single().title)
            assertNull(h.store.state.value.titles["unasked"])
        } finally { h.close() }
    }

    @Test fun lostConnectionDoesNotStackRosterAndOlderPageErrors() = runTest {
        val h = StoreHarness(this)
        val gate = CompletableDeferred<Unit>()
        val history = ProtocolV1.Method.SESSION_HISTORY_DEEP
        try {
            val caps = setOf(ProtocolV1.Capability.SNAPSHOT_PAGE, ProtocolV1.Capability.DEEP_HISTORY)
            h.goLive(caps = caps)
            val data = snapshotPayload(30L, listOf(userEntry(14, "saved")), hasMore = true)
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, data)
            h.store.open("s1")
            h.bridge.enqueueError(ProtocolV1.Method.SESSION_LIST, BridgeRequestFailure.Transport("bond offline"))
            h.store.refreshSessions()
            assertNull(h.store.state.value.errorMessage)
            h.bridge.enqueueError(history, BridgeRequestFailure.Transport("bond offline"))
            h.bridge.beforeRespond = { method, _ -> if (method == history) gate.await() }
            val page = launch { h.store.loadOlderHistory() }
            runCurrent()
            assertTrue(h.store.state.value.loadingOlderHistory)
            h.bridge.linkFlow.value = LinkState.Connecting
            h.settle()
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, data)
            h.goLive(caps = caps)
            gate.complete(Unit)
            page.join()
            assertNull(h.store.state.value.olderHistoryNote)
            assertFalse(h.store.state.value.loadingOlderHistory)
            assertTrue(h.store.state.value.canLoadOlderHistory)
            assertEquals("saved", h.store.state.value.transcript.single().text)
        } finally { h.close() }
    }

    @Test fun firstLiveWhileReadingCacheStartsJustOneFollowAfterTheCache() = runTest {
        val gate = CompletableDeferred<Unit>()
        val cache = GatedCacheStore(dev.dsh.whale.session.cache.InMemorySessionCache(), onReadTranscript = { gate.await() })
        val h = StoreHarness(this, cache = cache)
        try {
            val opening = launch { h.store.openSession("s1") }
            runCurrent()
            h.goLive()
            assertTrue(h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).isEmpty())
            gate.complete(Unit)
            opening.join()
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).size)
        } finally { h.close() }
    }

    @Test fun transientReadRetriesOnceButADeadSocketNeverRetriesOrInventsAGap() = runTest {
        val h = StoreHarness(this)
        val m = ProtocolV1.Method.SESSION_SNAPSHOT
        try {
            h.goLive()
            h.bridge.enqueueError(m, BridgeRequestFailure.Timeout(m))
            h.bridge.enqueue(m, snapshotPayload(1, listOf(userEntry(1, "saved"))))
            h.store.open("s1")
            assertEquals(2, h.bridge.callsTo(m).size)
            assertEquals("saved", h.store.state.value.transcript.single().text)
            h.bridge.clearCalls()
            repeat(2) { h.bridge.enqueueError(m, BridgeRequestFailure.Transport("bond offline")) }
            h.store.refreshTranscript()
            assertEquals(2, h.bridge.callsTo(m).size)
            with(h.store.state.value) {
                assertEquals("transport", snapshotErrorCode)
                assertNull(errorMessage)
                assertNull(transcriptGap)
                assertEquals("saved", transcript.single().text)
            }
            h.bridge.enqueueError(m, BridgeRequestFailure.Transport("bond offline"))
            val retry = launch { h.store.refreshTranscript() }
            runCurrent()
            h.bridge.linkFlow.value = LinkState.Retrying(1, 100, "bond offline")
            h.settle()
            retry.join()
            assertEquals(3, h.bridge.callsTo(m).size)
            with(h.store.state.value) {
                assertNull(errorMessage)
                assertNull(snapshotErrorCode)
                assertNull(transcriptGap)
                assertFalse(aligning)
                assertEquals("saved", transcript.single().text)
            }
            h.bridge.enqueue(m, snapshotPayload(2, listOf(userEntry(1, "saved"), assistantEntry(2, "updated"))))
            h.goLive()
            assertEquals(4, h.bridge.callsTo(m).size)
            assertEquals("updated", h.store.state.value.transcript.last().text)
            assertNull(h.store.state.value.snapshotErrorCode)
            assertTrue(h.bridge.callsTo(ProtocolV1.Method.SESSION_PROMPT).isEmpty())
        } finally { h.close() }
    }

    @Test fun losingASocketWhileItsReconnectSnapshotIsBlockedDoesNotLeaveTheUiLive() = runTest {
        val h = StoreHarness(this)
        try {
            val caps = setOf(ProtocolV1.Capability.AGENTS)
            h.goLive(caps = caps)
            h.store.open("s1")
            h.bridge.linkFlow.value = LinkState.Retrying(1, 100, "lost")
            h.settle()
            val blocked = CompletableDeferred<Unit>()
            h.bridge.beforeRespond = { method, _ -> if (method == ProtocolV1.Method.SESSION_SNAPSHOT) blocked.await() }
            h.goLive(caps = caps)
            assertTrue(h.store.state.value.aligning)
            h.bridge.linkFlow.value = LinkState.Connecting
            h.bridge.capsFlow.value = emptySet()
            h.settle()
            assertFalse(h.store.state.value.isLive)
            assertFalse(h.store.state.value.canCreateSession)
            assertNull(h.store.createUnavailableDiagnostic)
            h.bridge.beforeRespond = null
            h.goLive(caps = caps)
            assertFalse(h.store.state.value.aligning)
            assertTrue(h.store.state.value.canCreateSession)
        } finally { h.close() }
    }

    @Test fun seqGapAndReconnectPullFreshBaselineAndReconcileOncePerSocket() = runTest {
        val h = StoreHarness(this)
        try {
            var snapshotCount = 0
            h.bridge.defaultResponder = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT) {
                    snapshotCount += 1
                    snapshotPayload(100L, listOf(userEntry(snapshotCount.toLong(), "baseline-" + snapshotCount)))
                } else null
            }
            val caps = setOf(ProtocolV1.Capability.QUESTION_LIST)
            h.goLive(true, caps)
            h.store.open("s1")
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).size)
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)

            // Same Live re-emission must not trigger another question.list (same socket).
            h.bridge.linkFlow.value = LinkState.Live(true)
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)

            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(200L, listOf(userEntry(2, "after-gap"))))
            h.bridge.emitGap(5L, 9L)
            h.settle()
            assertEquals(2, h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).size)
            assertTrue(h.store.state.value.transcript.any { it.text == "after-gap" })

            // Disconnect resets socket seq and forces a full baseline + per-socket question.list on new socket.
            h.bridge.linkFlow.value = LinkState.Closed
            h.settle()
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(300L, listOf(userEntry(3, "after-reconnect"))))
            h.bridge.goLive(true, caps)
            h.settle()
            assertEquals(2, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)
            assertTrue(h.store.state.value.transcript.any { it.text == "after-reconnect" })
            assertTrue(h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).size >= 3)
        } finally {
            h.close()
        }
    }

    @Test fun snapshotTooLargeRetriesThenEntersExplicitDegradedModeKeepingLiveStream() = runTest {
        val h = StoreHarness(this)
        try {
            val m = ProtocolV1.Method.SESSION_SNAPSHOT
            repeat(3) { h.bridge.refuse(m, ProtocolV1.Code.SNAPSHOT_TOO_LARGE, "window too large") }
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()

            assertEquals(3, h.bridge.callsTo(m).size)
            assertEquals(HistoryStatus.FAILED, h.store.state.value.historyStatus)
            assertEquals(ProtocolV1.Code.SNAPSHOT_TOO_LARGE, h.store.state.value.snapshotErrorCode)
            assertTrue(h.store.state.value.baselineDegraded)
            assertFalse(h.store.state.value.emptyByDesign)

            // §8.3: real-time session.delta still flows in degraded mode; failure is never disguised as an empty session.
            h.bridge.emitEvent(
                1L, ProtocolV1.Topic.SESSION_DELTA,
                buildJsonObject { put("sessionId", "s1"); put("kind", "text"); put("text", "live token") },
            )
            h.settle()
            assertFalse(h.store.state.value.transcript.isEmpty())
            assertTrue(TranscriptRender.body(h.store.state.value.transcript.size, h.store.state.value.historyStatus, null, false) is TranscriptRender.Body.Rows)

            // A retry that succeeds on attempt 2 recovers to READY.
            val h2 = StoreHarness(this)
            try {
                h2.bridge.refuse(m, ProtocolV1.Code.SNAPSHOT_TOO_LARGE, "too big")
                h2.bridge.enqueue(m, snapshotPayload(12L, listOf(userEntry(1, "second try ok"))))
                h2.goLive(true, emptySet())
                h2.store.open("s2")
                h2.settle()
                assertEquals(2, h2.bridge.callsTo(m).size)
                assertEquals(HistoryStatus.READY, h2.store.state.value.historyStatus)
                assertEquals("second try ok", h2.store.state.value.transcript.single().text)
            } finally {
                h2.close()
            }
        } finally {
            h.close()
        }
    }

    @Test fun unreadableAndFailedSnapshotErrorsAreExplicitStatesNotEmptySessions() = runTest {
        val h = StoreHarness(this)
        try {
            val m = ProtocolV1.Method.SESSION_SNAPSHOT
            h.bridge.refuse(m, ProtocolV1.Code.SESSION_NOT_FOLLOWABLE, "delegated child")
            h.goLive(true, emptySet())
            h.store.open("sub-1")
            h.settle()
            assertEquals(HistoryStatus.UNAVAILABLE, h.store.state.value.historyStatus)
            assertEquals(ProtocolV1.Code.SESSION_NOT_FOLLOWABLE, h.store.state.value.snapshotErrorCode)
            assertNotNull(h.store.state.value.historyExplanation)
            assertFalse(h.store.state.value.historyStatus == HistoryStatus.READY && h.store.state.value.transcript.isEmpty())

            val h2 = StoreHarness(this)
            try {
                h2.bridge.refuse(m, ProtocolV1.Code.SNAPSHOT_UNAVAILABLE, "no follow stream")
                h2.goLive(true, emptySet())
                h2.store.open("s2")
                h2.settle()
                assertEquals(HistoryStatus.FAILED, h2.store.state.value.historyStatus)
                assertEquals(ProtocolV1.Code.SNAPSHOT_UNAVAILABLE, h2.store.state.value.snapshotErrorCode)
                assertNull("the local failure must not also become a global banner", h2.store.state.value.errorMessage)
                assertNull(h2.store.state.value.transcriptGap)
                assertEquals(1, h2.bridge.callsTo(m).size)
            } finally {
                h2.close()
            }
        } finally {
            h.close()
        }
    }

    @Test fun unpairedAndRequiresRepairingFailuresAreExplicitStates() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(false, emptySet())
            assertTrue(h.store.state.value.unpaired)
            assertFalse(h.store.state.value.paired)
            assertFalse(h.store.state.value.isLiveAndPaired)

            // Offline -> paired live clears explicit unpaired flag.
            h.goLive(true, emptySet())
            assertFalse(h.store.state.value.unpaired)
            assertTrue(h.store.state.value.paired)

            // Server refuses session.list with unpaired -> latch explicit repair-required state.
            h.bridge.refuse(ProtocolV1.Method.SESSION_LIST, ProtocolV1.Code.UNPAIRED, "no device token")
            h.store.refreshSessions()
            h.settle()
            assertTrue(h.store.state.value.unpaired)
            assertTrue(h.store.state.value.authBroken)
            assertEquals(dev.dsh.whale.session.model.CredentialState.ABSENT, h.store.state.value.credentialState)
            assertTrue(h.store.state.value.errorMessage!!.contains("unpaired"))

            h.goLive(true, emptySet())
            h.bridge.refuse(ProtocolV1.Method.SESSION_SNAPSHOT, ProtocolV1.Code.SIGNATURE_INVALID, "bad signature")
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.state.value.unpaired)
            assertFalse(h.store.state.value.paired)
        } finally {
            h.close()
        }
    }

    @Test fun duplicateMessageIdAndOwnEchoSuppressionAndSubagentMerge() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.SUBAGENT_THREAD))
            h.store.open("s1")
            h.settle()

            fun userDelta(id: String, text: String, seq: Long, actor: JsonObject? = null) = buildJsonObject {
                put("sessionId", "s1"); put("kind", "user-message"); put("messageId", id); put("text", text)
                actor?.let { put("actor", it) }
            }

            h.bridge.emitEvent(1L, ProtocolV1.Topic.SESSION_DELTA, userDelta("m-1", "from desktop", 1))
            h.bridge.emitEvent(2L, ProtocolV1.Topic.SESSION_DELTA, userDelta("m-1", "from desktop", 2))
            h.settle()
            assertEquals(1, h.store.state.value.transcript.count { it.text == "from desktop" })

            // Own send followed by host user-message echo with a new messageId must not produce a second row.
            h.store.send("sent from phone")
            h.settle()
            h.bridge.emitEvent(3L, ProtocolV1.Topic.SESSION_DELTA, userDelta("m-2", "sent from phone", 3))
            h.settle()
            assertEquals(1, h.store.state.value.transcript.count { it.text == "sent from phone" })

            // Live subagent spawn without callId, then baseline provides callId -> anchor heals, one thread header only.
            h.bridge.emitEvent(
                4L, ProtocolV1.Topic.SESSION_DELTA,
                buildJsonObject {
                    put("sessionId", "s1"); put("kind", "subagent"); put("childId", "child-12345678")
                    put("label", "Researcher"); put("mode", "continuable")
                },
            )
            h.settle()
            assertEquals(1, h.store.state.value.threads.threads.size)
            assertNull(h.store.state.value.threads.threads.single().callId)

            val catalogData = buildJsonObject {
                put("childId", "child-12345678"); put("callId", "call-spawn-1")
                put("label", "Researcher"); put("mode", "continuable"); put("childCreatedAt", 1_700_000_000_000L)
            }
            h.bridge.enqueue(
                ProtocolV1.Method.SESSION_SNAPSHOT,
                snapshotPayload(
                    50L,
                    listOf(
                        entry(40L, "tool/call", buildJsonObject {
                            put("callId", "call-spawn-1"); put("name", "subagent"); put("arguments", "{}")
                        }),
                        entry(41L, "subagent/catalog", catalogData),
                    ),
                ),
            )
            h.store.refreshTranscript()
            h.settle()
            assertEquals(1, h.store.state.value.threads.threads.size)
            assertEquals("call-spawn-1", h.store.state.value.threads.threads.single().callId)
            assertTrue(h.store.state.value.unanchoredThreads.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun toolCallDeltasResultsAndEmptyCallIdsDoNotDuplicateRows() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("s1")
            h.settle()

            h.bridge.emitEvent(1L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "tool-call"); put("callId", "c1"); put("name", "bash"); put("argumentsDelta", "{\"command\":\"")
            })
            h.bridge.emitEvent(2L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "tool-call"); put("callId", "c1"); put("name", "bash"); put("argumentsDelta", "ls\"}")
            })
            h.bridge.emitEvent(3L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "tool-result"); put("callId", "c1"); put("output", "file.txt"); put("isError", false)
            })
            // Empty callIds must never merge into each other (CE-21).
            h.bridge.emitEvent(4L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "tool-call"); put("callId", ""); put("name", "bash"); put("argumentsDelta", "{}")
            })
            h.bridge.emitEvent(5L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "tool-call"); put("callId", ""); put("name", "bash"); put("argumentsDelta", "{}")
            })
            h.settle()

            val rows = h.store.state.value.transcript
            val c1Rows = rows.filter { it.callId == "c1" }
            assertEquals(1, c1Rows.size)
            assertEquals(TranscriptItem.Kind.TOOL_CALL, c1Rows.single().kind)
            assertNotNull(c1Rows.single().card)
            assertEquals(dev.dsh.whale.session.model.ToolCard.Status.OK, c1Rows.single().card!!.status)
            assertEquals("{\"command\":\"ls\"}", c1Rows.single().text)
            assertEquals(2, rows.count { it.kind == TranscriptItem.Kind.TOOL_CALL && it.callId.isEmpty() })
        } finally {
            h.close()
        }
    }

    @Test fun deepCapabilityDoesNotOfferHistoryForAFirstMessageWithOnlyBookkeepingBeforeIt() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        val release = CompletableDeferred<Unit>()
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(12, listOf(userEntry(8, "first"), assistantEntry(12, "reply"))))
            h.bridge.enqueue(deep, snapshotPayload(7, listOf(entry(7, "session/title", buildJsonObject {}))))
            h.bridge.beforeRespond = { method, _ -> if (method == deep) release.await() }
            h.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.store.open("s1")
            h.settle()
            val first = h.store.state.value
            assertEquals(listOf("first", "reply"), first.transcript.map { it.text })
            assertFalse(first.canLoadOlderHistory)
            assertFalse(first.loadingOlderHistory)
            assertFalse(first.aligning)
            release.complete(Unit)
            h.settle()
            assertFalse(h.store.state.value.canLoadOlderHistory)
            h.store.loadEntireHistory()
            assertEquals(8L, h.bridge.callsTo(deep).single().payload.long("before"))
            assertNull(h.store.state.value.olderHistoryNote)
        } finally { h.close() }
    }

    @Test fun closedSnapshotWindowStillOffersRealDeepHistoryWithoutAdvancingTheCursor() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(500, listOf(userEntry(420, "latest"))))
            val older = snapshotPayload(419, listOf(userEntry(10, "earlier")))
            h.bridge.enqueue(deep, older)
            h.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.state.value.canLoadOlderHistory)
            assertEquals(listOf("latest"), h.store.state.value.transcript.map { it.text })
            h.bridge.enqueue(deep, older)
            h.store.loadEntireHistory()
            assertEquals(listOf("earlier", "latest"), h.store.state.value.transcript.map { it.text })
            assertEquals(listOf(420L, 420L), h.bridge.callsTo(deep).map { it.payload.long("before") })
            assertFalse(h.store.state.value.canLoadOlderHistory)
        } finally { h.close() }
    }

    @Test fun switchingSessionsDropsAnOldCheckAndSequenceZeroNeedsNoCheck() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        val release = CompletableDeferred<Unit>()
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(99, listOf(userEntry(99, "old session"))))
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(0, listOf(userEntry(0, "first"))))
            h.bridge.beforeRespond = { method, _ -> if (method == deep) release.await() }
            h.bridge.enqueue(deep, snapshotPayload(50, listOf(userEntry(50, "old history"))))
            h.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.store.open("s1")
            h.settle()
            assertEquals("s1", h.bridge.callsTo(deep).single().payload.string("sessionId"))
            h.store.open("s2")
            release.complete(Unit)
            h.settle()
            assertEquals(1, h.bridge.callsTo(deep).size)
            assertEquals("first", h.store.state.value.transcript.single().text)
            assertFalse(h.store.state.value.canLoadOlderHistory)
        } finally { h.close() }
    }

    @Test fun checkingHistorySkipsHiddenSetupPagesAndStopsWhenTheyEnd() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(24, listOf(userEntry(24, "first"))))
            h.bridge.enqueue(deep, snapshotPayload(23, listOf(entry(18, "turn/start", buildJsonObject {})),
                hasMore = true, extra = buildJsonObject { put("nextBefore", 18L) }))
            h.bridge.enqueue(deep, snapshotPayload(17, emptyList()))
            h.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.store.open("s1")
            h.store.loadEntireHistory()
            h.settle()
            assertEquals(listOf(24L, 18L), h.bridge.callsTo(deep).map { it.payload.long("before") })
            assertFalse(h.store.state.value.canLoadOlderHistory)
            assertEquals(listOf("first"), h.store.state.value.transcript.map { it.text })
        } finally { h.close() }
    }

    @Test fun failedHistoryCheckKeepsTheOriginalCursorForARetryWithoutFailingTheSnapshot() = runTest {
        val h = StoreHarness(this)
        val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
        try {
            h.bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, snapshotPayload(30, listOf(userEntry(30, "latest"))))
            h.bridge.enqueueError(deep, BridgeRequestFailure.Timeout(deep))
            h.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.store.open("s1")
            h.settle()
            assertEquals(HistoryStatus.READY, h.store.state.value.historyStatus)
            assertTrue(h.store.state.value.olderHistoryFailed)
            h.bridge.enqueue(deep, snapshotPayload(20, listOf(userEntry(20, "older"))))
            h.store.loadOlderHistory()
            assertEquals(listOf(30L, 30L), h.bridge.callsTo(deep).map { it.payload.long("before") })
            assertEquals(listOf("older", "latest"), h.store.state.value.transcript.map { it.text })
            assertFalse(h.store.state.value.canLoadOlderHistory)
            assertNull(h.store.state.value.olderHistoryNote)
        } finally { h.close() }
    }

    @Test fun deepHistoryFallsBackToLegacyOnUnknownMethodAndStopsAtEnd() = runTest {
        val h = StoreHarness(this)
        try {
            h.bridge.enqueue(
                ProtocolV1.Method.SESSION_SNAPSHOT,
                snapshotPayload(500L, listOf(userEntry(100, "baseline-oldest")), hasMore = true),
            )
            h.goLive(true, setOf(ProtocolV1.Capability.DEEP_HISTORY))
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.state.value.canLoadOlderHistory)

            val deep = ProtocolV1.Method.SESSION_HISTORY_DEEP
            val legacy = ProtocolV1.Method.SESSION_HISTORY
            h.bridge.refuse(deep, ProtocolV1.Code.UNKNOWN_METHOD, "old bridge")
            h.bridge.enqueue(
                legacy,
                buildJsonObject {
                    put("turns", JsonArray(listOf(textTurn(entry(80, "user/message", buildJsonObject { put("text", "older page row") })))))
                    put("nextBefore", 70L)
                    put("hasMore", true)
                },
            )
            h.store.loadOlderHistory()
            h.settle()
            assertEquals(1, h.bridge.callsTo(deep).size)
            assertEquals(1, h.bridge.callsTo(legacy).size)
            assertEquals(100L, h.bridge.callsTo(deep).single().payload["before"]?.let { (it as JsonPrimitive).content.toLong() })
            assertEquals(100L, h.bridge.callsTo(legacy).single().payload["before"]?.let { (it as JsonPrimitive).content.toLong() })
            assertEquals("older page row", h.store.state.value.transcript.first().text)
            assertTrue(h.store.state.value.canLoadOlderHistory)

            // Second page uses legacy directly and ends cleanly when hasMore=false without nextBefore.
            h.bridge.enqueue(
                legacy,
                buildJsonObject {
                    put("turns", JsonArray(listOf(textTurn(entry(10, "user/message", buildJsonObject { put("text", "first turn") })))))
                    put("hasMore", false)
                },
            )
            h.store.loadOlderHistory()
            h.settle()
            assertEquals(2, h.bridge.callsTo(legacy).size)
            assertEquals(1, h.bridge.callsTo(deep).size)
            assertFalse(h.store.state.value.canLoadOlderHistory)
            assertNull(h.store.state.value.olderHistoryNote)
        } finally {
            h.close()
        }
    }

    @Test fun snapshotSinceIncrementMergesAndFallsBackToWholeWhenUncontinuable() = runTest {
        val h = StoreHarness(this)
        try {
            val snap = ProtocolV1.Method.SESSION_SNAPSHOT
            h.bridge.enqueue(snap, snapshotPayload(100L, listOf(userEntry(1, "first")), hasMore = false))
            h.goLive(true, setOf(ProtocolV1.Capability.SNAPSHOT_SINCE))
            h.store.open("s1")
            h.settle()
            assertEquals(100L, h.store.state.value.lastAlignedSeq)
            assertNull(h.bridge.callsTo(snap).first().payload["sinceSeq"])

            h.bridge.enqueue(
                snap,
                buildJsonObject {
                    put("mode", "since")
                    put("lastSeq", 110L)
                    put("hasMore", false)
                    put("turns", JsonArray(listOf(textTurn(assistantEntry(105, "delta assistant")))))
                },
            )
            h.store.refreshTranscript()
            h.settle()
            assertEquals(110L, h.store.state.value.lastAlignedSeq)
            val firstSince = h.bridge.callsTo(snap)[1].payload
            assertEquals(100L, (firstSince["sinceSeq"] as JsonPrimitive).content.toLong())
            assertTrue(h.store.state.value.transcript.any { it.text == "first" })
            assertTrue(h.store.state.value.transcript.any { it.text == "delta assistant" })

            // Next since request carries 110 (cursor advances). Also fold a live row arriving while snapshot is in flight.
            var injected = false
            h.bridge.beforeRespond = { method, payload ->
                if (!injected && method == snap && payload["sinceSeq"] != null) {
                    injected = true
                    h.bridge.emitEvent(
                        50L, ProtocolV1.Topic.SESSION_DELTA,
                        buildJsonObject { put("sessionId", "s1"); put("kind", "text"); put("text", "live row during fetch") },
                    )
                }
            }
            h.bridge.enqueue(
                snap,
                buildJsonObject {
                    put("mode", "since")
                    put("lastSeq", 120L)
                    put("hasMore", false)
                    put("turns", JsonArray(listOf(textTurn(assistantEntry(115, "second delta")))))
                },
            )
            h.store.refreshTranscript()
            h.settle()
            h.bridge.beforeRespond = null
            val secondSince = h.bridge.callsTo(snap)[2].payload
            assertEquals(110L, (secondSince["sinceSeq"] as JsonPrimitive).content.toLong())
            assertEquals(120L, h.store.state.value.lastAlignedSeq)
            assertTrue("concurrent live row preserved after since merge", h.store.state.value.transcript.any { it.text.contains("live row during fetch") })
            assertTrue(h.store.state.value.transcript.any { it.text == "second delta" })
            assertEquals(1, h.store.state.value.transcript.count { it.text == "first" })

            // Bridge answers a since payload whose lastSeq cannot continue -> client immediately pulls a whole baseline.
            h.bridge.enqueue(snap, buildJsonObject {
                put("mode", "since"); put("lastSeq", 40L)
                put("turns", JsonArray(emptyList()))
            })
            h.bridge.enqueue(snap, snapshotPayload(150L, listOf(userEntry(1, "whole replacement"))))
            h.store.refreshTranscript()
            h.settle()
            assertEquals(120L, (h.bridge.callsTo(snap)[3].payload["sinceSeq"] as JsonPrimitive).content.toLong())
            assertEquals(1, h.store.state.value.transcript.size)
            assertEquals("whole replacement", h.store.state.value.transcript.single().text)
            val lastReq = h.bridge.callsTo(snap).last().payload
            assertNull(lastReq["sinceSeq"])
            assertEquals(150L, h.store.state.value.lastAlignedSeq)
        } finally {
            h.close()
        }
    }

    @Test fun questionListAdoptsReconcilesAndProtectsLateArrivalsAndPartialLists() = runTest {
        val h = StoreHarness(this)
        try {
            val cap = ProtocolV1.Capability.QUESTION_LIST
            fun qPayload(session: String, call: String, state: String = "open") = buildJsonObject {
                put("sessionId", session); put("callId", call); put("state", state)
                put("questions", JsonArray(listOf(buildJsonObject { put("id", "q1"); put("question", "Pick?") })))
            }
            fun listRow(payload: JsonObject) = buildJsonObject {
                put("key", payload.string("sessionId") + "/" + payload.string("callId"))
                put("sessionId", payload.string("sessionId"))
                put("state", payload.string("state"))
                put("payload", payload)
            }

            // Initial new-socket auto read returns nothing held.
            h.goLive(true, setOf(cap))
            h.store.open("s1")
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)

            // Adopt cards from a manual list read when local holds none.
            val qA = qPayload("s1", "callA")
            val qB = qPayload("s2", "callB")
            h.bridge.enqueue(
                ProtocolV1.Method.QUESTION_LIST,
                buildJsonObject {
                    put("questions", JsonArray(listOf(listRow(qA), listRow(qB))))
                    put("complete", true)
                },
            )
            val retiredInitial = h.store.refreshPendingQuestions("adopt-test")
            h.settle()
            assertTrue(retiredInitial.isEmpty())
            assertEquals(2, h.store.state.value.questions.size)

            // Hide qB in memory (never sends a frame, never deletes disk row).
            val wireBefore = h.bridge.calls.size
            assertTrue(h.store.hideQuestion(h.store.state.value.questions.first { it.key == "s2/callB" }))
            h.settle()
            assertTrue(h.store.state.value.hiddenQuestionKeys.contains("s2/callB"))
            assertEquals(wireBefore, h.bridge.calls.size)

            // Reconcile: list only holds qA; hidden qB absent from host list is retired (cleans hidden & disk);
            // a brand-new live card qC arriving after the request started is protected from retirement (CE-13).
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.QUESTION_LIST) {
                    h.bridge.emitEvent(77L, ProtocolV1.Topic.QUESTION_REQUEST, qPayload("s1", "callC"))
                }
            }
            h.bridge.enqueue(
                ProtocolV1.Method.QUESTION_LIST,
                buildJsonObject {
                    put("questions", JsonArray(listOf(listRow(qA))))
                    put("complete", true)
                },
            )
            val retired = h.store.refreshPendingQuestions("reconcile")
            h.settle()
            assertEquals(listOf("s2/callB"), retired)
            val keys = h.store.state.value.questions.map { it.key }.toSet()
            assertEquals(setOf("s1/callA", "s1/callC"), keys)
            assertFalse("s2/callB" in h.store.state.value.hiddenQuestionKeys)
            h.bridge.beforeRespond = null

            // Partial list (complete=false) or unreadable row retires nothing, yet adopts valid new rows.
            val qD = qPayload("s1", "callD")
            h.bridge.enqueue(
                ProtocolV1.Method.QUESTION_LIST,
                buildJsonObject {
                    put("questions", JsonArray(listOf(listRow(qD), buildJsonObject { put("payload", buildJsonObject { put("sessionId", "s1") }) })))
                    put("complete", true)
                },
            )
            val retiredPartial = h.store.refreshPendingQuestions("unreadable-row")
            assertTrue(retiredPartial.isEmpty())
            assertTrue("s1/callD" in h.store.state.value.questions.map { it.key })
            assertTrue("s1/callA" in h.store.state.value.questions.map { it.key })

            // settled broadcast retires immediately and removes disk row.
            h.bridge.emitEvent(80L, ProtocolV1.Topic.QUESTION_REQUEST, qPayload("s1", "callA", "settled"))
            h.settle()
            h.store.flushCacheWrites()
            assertFalse("s1/callA" in h.store.state.value.questions.map { it.key })
            assertFalse(h.cache.loadPendingQuestions().any { it.key == "s1/callA" })
        } finally {
            h.close()
        }
    }

    @Test fun questionListSendsZeroFramesWhenCapabilityUnannouncedAndDeepLinkReadsOnce() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, setOf(ProtocolV1.Capability.QUESTIONS)) // questions.v1 but NOT questions.list.v1
            h.store.open("s1")
            h.settle()
            h.store.refreshPendingQuestions("manual")
            h.settle()
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)

            // Without announcement, whale://answer also sends zero question.list frames (§24.1/§24.4).
            val ok = h.store.handleDeepLink("whale://answer?session=s1&key=s1%2FcallX")
            h.settle()
            assertTrue(ok)
            assertEquals("s1/callX", h.store.state.value.focusedQuestionKey)
            assertEquals(0, h.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)
        } finally {
            h.close()
        }
        val h2 = StoreHarness(this)
        try {
            h2.goLive(true, setOf(ProtocolV1.Capability.QUESTION_LIST))
            h2.bridge.clearCalls()
            h2.store.handleDeepLink("whale://answer?session=s1&key=s1%2FcallX")
            h2.settle()
            assertEquals(1, h2.bridge.callsTo(ProtocolV1.Method.QUESTION_LIST).size)
            assertEquals("s1/callX", h2.store.state.value.focusedQuestionKey)
        } finally {
            h2.close()
        }
    }

    @Test fun interactiveSurfaceListAdoptsReconcilesAndUiRequestSettledRemoves() = runTest {
        val h = StoreHarness(this)
        try {
            val cap = ProtocolV1.Capability.UI_LIST
            fun uiPayload(call: String, state: String = "open") = buildJsonObject {
                put("sessionId", "s1"); put("callId", call); put("state", state)
                put("html", "<!doctype html><html><body>hi</body></html>")
            }
            fun row(p: JsonObject) = buildJsonObject {
                put("key", p.string("sessionId") + "/" + p.string("callId"))
                put("sessionId", "s1")
                put("state", p.string("state"))
                put("payload", p)
            }
            h.goLive(true, setOf(cap))
            h.settle()
            assertEquals(1, h.bridge.callsTo(ProtocolV1.Method.UI_LIST).size)

            val c1 = uiPayload("ui1")
            h.bridge.enqueue(ProtocolV1.Method.UI_LIST, buildJsonObject {
                put("cards", JsonArray(listOf(row(c1)))); put("complete", true)
            })
            h.store.refreshUISurfaces("adopt")
            h.settle()
            assertEquals(1, h.store.state.value.uiSurfaces.size)

            // complete=false adopts new cards but never retires.
            val c2 = uiPayload("ui2")
            h.bridge.enqueue(ProtocolV1.Method.UI_LIST, buildJsonObject {
                put("cards", JsonArray(listOf(row(c2)))); put("complete", false)
            })
            val retired = h.store.refreshUISurfaces("partial")
            assertTrue(retired.isEmpty())
            assertEquals(setOf("s1/ui1", "s1/ui2"), h.store.state.value.uiSurfaces.keys)

            h.bridge.emitEvent(9L, ProtocolV1.Topic.UI_REQUEST, uiPayload("ui1", "settled"))
            h.settle()
            h.store.flushCacheWrites()
            assertEquals(setOf("s1/ui2"), h.store.state.value.uiSurfaces.keys)
            assertTrue(h.cache.loadUISurfaces().none { it.key == "s1/ui1" })
        } finally {
            h.close()
        }
    }

    @Test fun approvalsAreGlobalAcrossSessionsReplayInPlaceSettleDeletesDiskAndExpireAt120s() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true, emptySet())
            h.store.open("current-session")
            h.settle()
            h.bridge.clearCalls()

            fun approval(id: String, state: String = "open") = buildJsonObject {
                put("sessionId", "other-session"); put("id", id); put("summary", "Allow bash?")
                put("toolName", "bash"); put("state", state)
            }
            h.bridge.emitEvent(1L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a1"))
            h.settle()
            // Approval belongs to other-session: stays globally held (§19.3a) even though another session is open.
            assertEquals(1, h.store.state.value.approvals.size)
            assertNull(h.store.state.value.approval)
            assertNotNull(h.store.state.value.approvalsForSession("other-session").firstOrNull())
            assertEquals(0, h.bridge.calls.size) // receiving a card sends no request

            h.clockMs += 30_000L
            h.bridge.emitEvent(2L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a1")) // re-announce updates in place
            h.settle()
            assertEquals(1, h.store.state.value.approvals.size)

            // 30s + 80s = 110s since FIRST arrival -> still alive.
            h.clockMs += 80_000L
            h.store.pruneExpiredApprovals()
            assertEquals(1, h.store.state.value.approvals.size)
            // +11s = 121s -> expired by original arrival clock.
            h.clockMs += 11_000L
            h.store.pruneExpiredApprovals()
            h.store.flushCacheWrites()
            assertTrue(h.store.state.value.approvals.isEmpty())
            assertTrue(h.cache.loadPendingApprovals().isEmpty())

            // settled broadcast removes both memory and disk row.
            h.bridge.emitEvent(3L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a2"))
            h.settle()
            assertEquals(1, h.store.state.value.approvals.size)
            h.bridge.emitEvent(4L, ProtocolV1.Topic.APPROVAL_REQUEST, approval("a2", "settled"))
            h.settle()
            h.store.flushCacheWrites()
            assertTrue(h.store.state.value.approvals.isEmpty())
            assertTrue(h.cache.loadPendingApprovals().isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun reopeningRecentSessionPaintsMemoryImmediatelyAndRefreshesQuietly() = runTest {
        val backing = dev.dsh.whale.session.cache.InMemorySessionCache()
        var diskReads = 0
        val gated = GatedCacheStore(backing, onReadTranscript = { diskReads += 1 })
        val h = StoreHarness(this, cache = gated)
        var gate: CompletableDeferred<Unit>? = null
        var opener: Job? = null
        try {
            h.bridge.enqueue(
                ProtocolV1.Method.SESSION_SNAPSHOT,
                snapshotPayload(100L, listOf(userEntry(1, "recent prompt"))),
            )
            h.goLive(true, setOf(ProtocolV1.Capability.SNAPSHOT_SINCE))
            h.store.open("recent")
            h.settle()
            assertEquals(1, h.store.state.value.transcript.size)
            assertEquals(1, diskReads)
            val cachedRow = h.store.state.value.transcript.single()

            h.store.closeSelectedSession()
            assertEquals(0, h.store.state.value.transcript.size)

            gate = CompletableDeferred()
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT) gate.await()
            }
            h.bridge.enqueue(
                ProtocolV1.Method.SESSION_SNAPSHOT,
                snapshotPayload(101L, listOf(userEntry(2, "newer host row"))),
            )
            opener = h.scope.launch { h.store.open("recent") }
            h.settle()

            val reopened = h.store.state.value
            assertEquals("recent", reopened.selectedSessionId)
            assertEquals(1, reopened.transcript.size)
            assertEquals(cachedRow.id, reopened.transcript.single().id)
            assertEquals(HistoryStatus.READY, reopened.historyStatus)
            assertFalse("cached reopen must not show the blocking refresh indicator", reopened.aligning)
            assertEquals("memory cache must avoid a disk parse on reopen", 1, diskReads)
            assertEquals(
                "reopen must ask only for the delta after the cached baseline",
                100L,
                h.bridge.callsTo(ProtocolV1.Method.SESSION_SNAPSHOT).last().payload.long("sinceSeq"),
            )

            gate.complete(Unit)
            h.settle()
            opener.join()
        } finally {
            gate?.complete(Unit)
            h.bridge.beforeRespond = null
            opener?.cancel()
            h.close()
        }
    }

    @Test fun initialRestoreDoesNotReviveRetiredOrExpiredCards() = runTest {
        val backing = dev.dsh.whale.session.cache.InMemorySessionCache()
        val qPayload = buildJsonObject {
            put("sessionId", "s1"); put("callId", "cR"); put("state", "open")
            put("questions", JsonArray(listOf(buildJsonObject { put("id", "q1"); put("question", "Pick?") })))
        }
        backing.savePendingQuestion(dev.dsh.whale.session.cache.CachedPendingQuestion("s1/cR", qPayload, 10.0))
        val baseClock = 1_700_000_000_000L
        backing.savePendingApproval(dev.dsh.whale.session.cache.CachedPendingApproval("ap-expired", "s1", "Old", "bash", (baseClock - 200_000L).toDouble()))
        backing.savePendingApproval(dev.dsh.whale.session.cache.CachedPendingApproval("ap-tomb", "s1", "Fresh", "bash", (baseClock - 1_000L).toDouble()))

        var storeRef: SessionStore? = null
        var fired = false
        val gated = GatedCacheStore(
            delegate = backing,
            onReadQuestions = {
                if (!fired) {
                    fired = true
                    storeRef?.let { s ->
                        s.answerQuestion("s1", "cR", listOf(dev.dsh.whale.session.model.QuestionAnswer("q1", listOf("A"))))
                        s.resolveApproval("ap-tomb", ApprovalPrompt.ALLOWED_ONCE)
                    }
                }
            },
        )
        val h = StoreHarness(this, cache = gated)
        storeRef = h.store
        try {
            h.settle()
            h.store.flushCacheWrites()
            // Cards retired while disk read was suspended must not be revived by stale snapshot; expired card removed on write chain.
            assertTrue(h.store.state.value.questions.none { it.key == "s1/cR" })
            assertTrue(h.store.state.value.approvals.none { it.id == "ap-tomb" || it.id == "ap-expired" })
            assertTrue(backing.loadPendingQuestions().isEmpty())
            assertTrue(backing.loadPendingApprovals().isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun restoreOutboxMergesDiskWithMessagesQueuedDuringRead() = runTest {
        val backing = dev.dsh.whale.session.cache.InMemorySessionCache()
        val m1 = dev.dsh.whale.session.model.OutboxEntry(
            id = "m1-id", sessionId = "s1", text = "persisted first",
            requestId = "req-m1-fixed", queuedAt = 1000.0,
        )
        backing.savePendingOutbox(m1)

        var storeRef: SessionStore? = null
        var fired = false
        val gated = GatedCacheStore(
            delegate = backing,
            onReadOutbox = { snapshot ->
                if (!fired) {
                    fired = true
                    assertEquals(1, snapshot.size) // stale snapshot has only M1
                    storeRef?.let { s ->
                        s.openSession("s1")
                        assertTrue(s.send("typed during disk read"))
                    }
                }
            },
        )
        val h = StoreHarness(this, cache = gated)
        storeRef = h.store
        try {
            h.settle()
            val texts = h.store.state.value.outbox.map { it.text }
            assertEquals(2, texts.size)
            assertTrue(texts.contains("persisted first"))
            assertTrue(texts.contains("typed during disk read"))
            val m1Restored = h.store.state.value.outbox.first { it.id == "m1-id" }
            assertEquals("req-m1-fixed", m1Restored.requestId)
        } finally {
            h.close()
        }
    }

    @Test fun cancellingOpenCallerDoesNotAbortStoreOwnedSnapshot() = runTest {
        val h = StoreHarness(this)
        try {
            h.goLive(true)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT) {
                    started.complete(Unit)
                    release.await()
                }
            }
            val caller = launch { h.store.openSession("s1") }
            runCurrent()
            started.await()

            caller.cancel()
            runCurrent()
            release.complete(Unit)
            advanceUntilIdle()

            assertEquals("s1", h.store.state.value.selectedSessionId)
            assertEquals(HistoryStatus.READY, h.store.state.value.historyStatus)
        } finally {
            h.close()
        }
    }

    @Test fun closeAndReopenDuringPendingOpenStartsFreshLoad() = runTest {
        val h = StoreHarness(this)
        val release = CompletableDeferred<Unit>()
        try {
            h.goLive(true)
            val started = CompletableDeferred<Unit>()
            var snapshots = 0
            h.bridge.beforeRespond = { method, _ ->
                if (method == ProtocolV1.Method.SESSION_SNAPSHOT) {
                    snapshots += 1
                    if (snapshots == 1) {
                        started.complete(Unit)
                        release.await()
                    }
                }
            }
            launch { h.store.openSession("s1") }
            runCurrent()
            started.await()

            h.store.closeSelectedSession()
            launch { h.store.openSession("s1") }
            runCurrent()
            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(2, snapshots)
            assertEquals("s1", h.store.state.value.selectedSessionId)
            assertEquals(HistoryStatus.READY, h.store.state.value.historyStatus)
        } finally {
            release.complete(Unit)
            h.close()
        }
    }

    @Test fun sinceReplacesACompletedLiveTurnOnceIncludingBothToolResultsAndFinalText() = runTest {
        val h = StoreHarness(this)
        val snap = ProtocolV1.Method.SESSION_SNAPSHOT
        val since = buildJsonObject { put("mode", "since") }
        try {
            h.bridge.enqueue(snap, snapshotPayload(100, listOf(userEntry(1, "base"))))
            h.goLive(caps = setOf(ProtocolV1.Capability.SNAPSHOT_SINCE))
            h.store.open("s1")
            var event = 0L
            suspend fun delta(kind: String, text: String = "", call: String = "") {
                h.bridge.emitEvent(++event, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                    put("sessionId", "s1"); put("kind", kind); put("text", text)
                    put("messageId", "question"); put("name", "bash"); put("callId", call)
                    put("argumentsDelta", "{}"); put("output", "ok")
                })
            }
            delta("user-message", "question")
            delta("reasoning", "think")
            delta("text", "checking")
            val entries = mutableListOf(userEntry(101, "question"), entry(102, "assistant/message", buildJsonObject {
                put("content", JsonArray(listOf(
                    buildJsonObject { put("type", "reasoning"); put("text", "think") },
                    buildJsonObject { put("type", "text"); put("text", "checking") },
                )))
            }))
            for ((seq, call) in listOf(103L to "c1", 105L to "c2")) {
                delta("tool-call", call = call)
                delta("tool-result", call = call)
                entries += entry(seq, "tool/call", buildJsonObject { put("callId", call); put("name", "bash"); put("arguments", "{}") })
                entries += entry(seq + 1, "tool/result", buildJsonObject {
                    put("message", buildJsonObject { put("toolCallId", call); put("content", "ok") })
                })
            }
            delta("text", "partial")
            delta("turn-end")
            h.settle()
            entries += assistantEntry(107, "complete answer")
            h.bridge.enqueue(snap, snapshotPayload(108, entries, extra = since))
            h.store.refreshTranscript()
            h.bridge.enqueue(snap, snapshotPayload(109, emptyList(), extra = since))
            h.store.refreshTranscript()
            h.store.flushCacheWrites()
            val rows = h.store.state.value.transcript
            assertEquals(listOf("base", "question", "think", "checking", "{}", "{}", "complete answer"), rows.map { it.text })
            assertEquals(listOf("c1", "c2"), rows.filter { it.card != null }.map { it.callId })
            assertTrue(rows.filter { it.card != null }.all { it.card?.status == dev.dsh.whale.session.model.ToolCard.Status.OK })
            val cached = h.cache.loadTranscript("s1")!!
            assertEquals(rows.last().id, cached.marker)
            assertEquals(rows.map { it.text }, cached.items.map { it.text })
            assertEquals(108L, h.bridge.callsTo(snap).last().payload.long("sinceSeq"))
        } finally { h.close() }
    }

    @Test fun sincePreservesConcurrentToolResultAndAnotherCallWithTheSameArguments() = runTest {
        val h = StoreHarness(this)
        val snap = ProtocolV1.Method.SESSION_SNAPSHOT
        try {
            h.bridge.enqueue(snap, snapshotPayload(100, listOf(userEntry(1, "base"))))
            h.goLive(caps = setOf(ProtocolV1.Capability.SNAPSHOT_SINCE))
            h.store.open("s1")
            suspend fun call(id: String, seq: Long) = h.bridge.emitEvent(seq, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "tool-call"); put("callId", id); put("name", "bash"); put("argumentsDelta", "{}")
            })
            call("one", 1)
            h.settle()
            h.bridge.beforeRespond = { method, _ ->
                if (method == snap) {
                    h.bridge.emitEvent(2, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                        put("sessionId", "s1"); put("kind", "tool-result"); put("callId", "one"); put("output", "ok")
                    })
                    call("two", 3)
                }
            }
            val first = entry(101, "tool/call", buildJsonObject { put("callId", "one"); put("name", "bash"); put("arguments", "{}") })
            h.bridge.enqueue(snap, snapshotPayload(101, listOf(first), extra = buildJsonObject { put("mode", "since") }))
            h.store.refreshTranscript()
            h.settle()
            val cards = h.store.state.value.transcript.filter { it.card != null }
            assertEquals(listOf("one", "two"), cards.map { it.callId })
            assertEquals(dev.dsh.whale.session.model.ToolCard.Status.OK, cards.first().card!!.status)
            assertEquals(cards.first().id, h.cache.loadTranscript("s1")!!.marker)
        } finally { h.close() }
    }

    @Test fun sinceDoesNotCommitConcurrentTextOrEndAnActiveTurn() = runTest {
        val h = StoreHarness(this)
        val snap = ProtocolV1.Method.SESSION_SNAPSHOT
        val since = buildJsonObject { put("mode", "since") }
        try {
            h.bridge.enqueue(snap, snapshotPayload(100, listOf(userEntry(1, "base"))))
            h.goLive(caps = setOf(ProtocolV1.Capability.SNAPSHOT_SINCE))
            h.store.open("s1")
            assertTrue(h.store.send("active"))
            assertTrue(h.store.send("later"))
            h.bridge.beforeRespond = { method, _ ->
                if (method == snap) h.bridge.emitEvent(1, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                    put("sessionId", "s1"); put("kind", "text"); put("text", "new tokens")
                })
            }
            h.bridge.enqueue(snap, snapshotPayload(101, listOf(userEntry(101, "active")), extra = since))
            h.store.refreshTranscript()
            h.bridge.beforeRespond = null
            h.settle()
            val live = h.store.state.value
            assertTrue(live.turnRunning && live.busy)
            assertEquals(listOf("later"), live.queuedBehindTurn.map { it.text })
            assertEquals(listOf("base", "active", "new tokens"), live.transcript.map { it.text })
            assertEquals(live.transcript[1].id, h.cache.loadTranscript("s1")!!.marker)
            h.bridge.enqueue(snap, snapshotPayload(102, listOf(assistantEntry(102, "new tokens complete")), extra = since))
            h.store.refreshTranscript()
            assertEquals(listOf("base", "active", "new tokens complete"), h.store.state.value.transcript.map { it.text })
        } finally { h.close() }
    }

    @Test fun sinceMergeLandsBufferedTokensBeforeMergingWhenBatchingEnabled() = runTest {
        val h = StoreHarness(this, streamBatching = true)
        try {
            val snap = ProtocolV1.Method.SESSION_SNAPSHOT
            h.bridge.enqueue(snap, snapshotPayload(100L, listOf(userEntry(1, "base row"))))
            h.goLive(true, setOf(ProtocolV1.Capability.SNAPSHOT_SINCE))
            h.store.open("s1")
            h.settle()
            assertTrue(h.store.state.value.transcript.none { it.text.contains("unlanded token") })

            h.bridge.emitEvent(2L, ProtocolV1.Topic.SESSION_DELTA, buildJsonObject {
                put("sessionId", "s1"); put("kind", "text"); put("text", "unlanded token")
            })
            // Do not advance virtual time past cadence delay: tokens remain in streamBuffer when snapshot returns.
            h.bridge.enqueue(snap, buildJsonObject {
                put("mode", "since"); put("lastSeq", 105L); put("hasMore", false)
                put("turns", JsonArray(emptyList()))
            })
            h.store.refreshTranscript()
            h.settle()
            assertTrue(h.store.state.value.transcript.any { it.text.contains("unlanded token") })
            assertEquals(105L, h.store.state.value.lastAlignedSeq)
        } finally {
            h.close()
        }
    }
}
