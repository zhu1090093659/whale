import Compression
import Foundation
import SQLite3
import Testing

@testable import RemoteKit

// MARK: - Helpers

private func rawDeflateCompress(_ data: Data) -> Data {
  var out = Data(count: max(64, data.count + 64))
  let compressedCount: Int = out.withUnsafeMutableBytes { dst in
    data.withUnsafeBytes { src in
      guard let dstPtr = dst.bindMemory(to: UInt8.self).baseAddress,
            let srcPtr = src.bindMemory(to: UInt8.self).baseAddress else { return 0 }
      return compression_encode_buffer(
        dstPtr, dst.count,
        srcPtr, src.count,
        nil,
        COMPRESSION_ZLIB
      )
    }
  }
  return out.prefix(compressedCount)
}

private actor Gate {
  private var continuations: [CheckedContinuation<Void, Never>] = []
  private var opened = false

  func wait() async {
    if opened { return }
    await withCheckedContinuation { cont in
      continuations.append(cont)
    }
  }

  func open() {
    opened = true
    let list = continuations
    continuations.removeAll()
    for c in list { c.resume() }
  }
}

private actor GatedReadTransport: SessionReadTransport {
  private let gates: [String: Gate]
  private let answers: [String: JSONValue]
  private var started: [String: Gate] = [:]

  init(gates: [String: Gate], answers: [String: JSONValue]) {
    self.gates = gates
    self.answers = answers
    for key in gates.keys {
      started[key] = Gate()
    }
  }

  func waitUntilStarted(_ sessionID: String) async {
    await started[sessionID]?.wait()
  }

  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    let sid = payload["sessionId"]?.stringValue ?? ""
    if let s = started[sid] { await s.open() }
    if let gate = gates[sid] { await gate.wait() }
    return answers[sid] ?? .object(["turns": .array([]), "lastSeq": .int(0), "empty": .bool(true)])
  }
}

private actor ScriptedHistoryTransport: SessionReadTransport {
  private let snapshotAnswer: JSONValue
  private var historyPages: [JSONValue]
  private(set) var historyRequests = 0

  init(snapshot: JSONValue, pages: [JSONValue]) {
    self.snapshotAnswer = snapshot
    self.historyPages = pages
  }

  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    if method == ProtocolV1.Method.sessionSnapshot {
      return snapshotAnswer
    }
    historyRequests += 1
    guard !historyPages.isEmpty else {
      return .object(["turns": .array([]), "hasMore": .bool(false)])
    }
    return historyPages.removeFirst()
  }
}

private actor ScriptedPromptTransport: SessionPromptTransport {
  enum Step: Sendable {
    case succeed
    case fail(BridgeRequestFailure)
    case gatedSuccess(Gate, Gate)
  }

  private var steps: [Step]
  private(set) var sentTexts: [String] = []

  init(steps: [Step]) {
    self.steps = steps
  }

  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
    sentTexts.append(payload["text"]?.stringValue ?? "")
    let step = steps.isEmpty ? .succeed : steps.removeFirst()
    switch step {
    case .succeed:
      return .object(["accepted": .bool(true)])
    case .fail(let err):
      throw err
    case .gatedSuccess(let entered, let release):
      await entered.open()
      await release.wait()
      return .object(["accepted": .bool(true)])
    }
  }
}

private actor GatedQuestionListSource: QuestionListTransport {
  let entered = Gate()
  let release = Gate()
  let response: JSONValue

  init(response: JSONValue) {
    self.response = response
  }

  func listPendingQuestions() async throws -> JSONValue {
    await entered.open()
    await release.wait()
    return response
  }
}

private actor GatedUIWire: UISurfaceTransport {
  let entered = Gate()
  let release = Gate()
  let response: JSONValue

  init(response: JSONValue) {
    self.response = response
  }

  func listUISurfaces() async throws -> JSONValue {
    await entered.open()
    await release.wait()
    return response
  }

  func uiEvent(payload: JSONValue) async throws -> JSONValue {
    .object(["ok": .bool(true)])
  }
}

private actor ScriptedBoardTransport: BoardTransport {
  var snapshots: [JSONValue]
  var applies: [JSONValue]
  private(set) var requestedSinces: [String?] = []

  init(snapshots: [JSONValue], applies: [JSONValue]) {
    self.snapshots = snapshots
    self.applies = applies
  }

  func boardSnapshot() async throws -> JSONValue {
    snapshots.removeFirst()
  }

  func boardSnapshot(since: String?) async throws -> WireAnswer {
    requestedSinces.append(since)
    let body = snapshots.removeFirst()
    return WireAnswer(payload: body, bytes: 100)
  }

  func boardOptions() async throws -> JSONValue { .object([:]) }

  func applyBoard(_ command: BoardCommand) async throws -> JSONValue {
    applies.removeFirst()
  }
}

@MainActor
private func makeTestSessionStore(
  read: (any SessionReadTransport)? = nil,
  prompt: (any SessionPromptTransport)? = nil,
  questions: (any QuestionListTransport)? = nil,
  ui: (any UISurfaceTransport)? = nil,
  cache: TranscriptCache? = nil
) -> SessionStore {
  let log = EventLog()
  let client = BridgeClient(
    configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!),
    log: log
  )
  let suite = "dev.dsh.Whale.tests.ce.\(UUID().uuidString)"
  let defaults = UserDefaults(suiteName: suite) ?? .standard
  return SessionStore(
    client: client,
    log: log,
    secrets: SecretStore(service: "dev.dsh.Whale.tests"),
    cache: cache,
    launchCache: nil,
    readTransport: read,
    promptTransport: prompt,
    questionListTransport: questions,
    uiTransport: ui,
    topicThreadDefaults: defaults
  )
}

// MARK: - Formal Counterexample Regression Suite

@Suite("Formal counterexamples & TranscriptCache v7")
struct FormalCounterexampleTests {

  // MARK: RK-01 (Trailing bytes after DEFLATE stream)

  @Test("RK-01: raw DEFLATE frame rejects trailing unconsumed bytes and decodes clean frames directly")
  func rk01DeflateTrailingBytesRejected() throws {
    let frameText = #"{"t":"ev","seq":1,"m":"session.delta","p":{"text":"ok"}}"#
    let compressed = rawDeflateCompress(Data(frameText.utf8))
    #expect(!compressed.isEmpty)

    let (decoded, utf8Data) = try Envelope.decodeDeflated(compressed)
    #expect(utf8Data == Data(frameText.utf8))
    if case .event(let seq, let topic, _) = decoded {
      #expect(seq == 1)
      #expect(topic == "session.delta")
    } else {
      Issue.record("expected event frame")
    }

    // Appending even 1 trailing byte must be rejected as malformed (RK-01 Z3 witness: src_size_remaining=1).
    var withTrailing = compressed
    withTrailing.append(0x00)
    #expect(throws: EnvelopeError.self) {
      _ = try Envelope.inflate(withTrailing)
    }
    #expect(throws: EnvelopeError.self) {
      _ = try Envelope.decodeDeflated(withTrailing)
    }
  }

  // MARK: RK-02 (Exact Int64 lexical parsing & no 2^63 saturation)

  @Test("RK-02: >2^53 integers stay distinct and 2^63 does not saturate to Int64.max")
  func rk02ExactInt64AndNoSaturation() throws {
    let v1 = JSONValue.parse("88829776738910202")
    let v2 = JSONValue.parse("88829776738910203")
    #expect(v1 == .int(88_829_776_738_910_202))
    #expect(v2 == .int(88_829_776_738_910_203))
    #expect(v1 != v2)

    let s1 = JSONValue.fromSerialized(NSNumber(value: Int64(88_829_776_738_910_202)))
    let s2 = JSONValue.fromSerialized(NSNumber(value: Int64(88_829_776_738_910_203)))
    #expect(s1 == .int(88_829_776_738_910_202))
    #expect(s2 == .int(88_829_776_738_910_203))
    #expect(s1 != s2)

    let twoTo63 = Double(Int64.max)
    #expect(JSONValue.fromSerialized(NSNumber(value: twoTo63)) == .double(twoTo63))
    #expect(JSONValue.parse("9223372036854775807.0") == .double(twoTo63))
    #expect(JSONValue.parse("9223372036854775808") == .double(twoTo63))
    #expect(JSONValue.parse("9223372036854775807") == .int(Int.max))
    #expect(JSONValue.parse("-9223372036854775808") == .int(Int.min))
  }

  // MARK: CE-03 / RK-08 (Overlapping loadSnapshot reference-counted aligning)

  @Test("CE-03 (RK-08): overlapping loadSnapshot calls completing out of order clear aligning cleanly")
  @MainActor
  func ce03OverlappingLoadsClearAligning() async {
    let gateA = Gate()
    let gateB = Gate()
    let read = GatedReadTransport(
      gates: ["sA": gateA, "sB": gateB],
      answers: [
        "sA": .object(["turns": .array([]), "lastSeq": .int(1), "empty": .bool(true)]),
        "sB": .object(["turns": .array([]), "lastSeq": .int(2), "empty": .bool(true)]),
      ]
    )
    let store = makeTestSessionStore(read: read)
    await store.adoptLink(.live(paired: true))

    let loadA = Task { await store.open(sessionID: "sA") }
    await read.waitUntilStarted("sA")
    #expect(store.aligning == true)

    let loadB = Task { await store.open(sessionID: "sB") }
    await read.waitUntilStarted("sB")
    #expect(store.aligning == true)

    await gateA.open()
    await loadA.value
    #expect(store.aligning == true)

    await gateB.open()
    await loadB.value
    #expect(store.aligning == false)
  }

  // MARK: CE-05 / RK-09 (Outbox unsent-only retry, post-send unknown failure, session switch, entry.id matching)

  @Test("CE-05 (RK-09): unsent notConnected failure keeps outbox entry queued and reconnect retries it once")
  @MainActor
  func ce05NotSentFailureStaysQueuedAndRetries() async {
    let spy = ScriptedPromptTransport(steps: [
      .fail(.notConnected),
      .succeed,
    ])
    let store = makeTestSessionStore(prompt: spy)
    await store.open(sessionID: "s1")
    #expect(await store.send("retry me") == true)
    #expect(store.outbox.count == 1)

    await store.adoptLink(.live(paired: false))
    await store.flushOutboxPump()
    #expect(store.outbox.count == 1)
    #expect(await spy.sentTexts.isEmpty)
    #expect(store.turnRunning == false)
    #expect(store.busy == false)

    await store.adoptLink(.live(paired: true))
    await store.flushOutboxPump()
    #expect(store.outbox.count == 1)
    #expect(store.outbox.first?.failure == nil)
    #expect(store.transcript.first(where: { $0.text == "retry me" })?.delivery == .queued)
    #expect(store.turnRunning == false)
    #expect(store.busy == false)
    #expect(store.queuedBehindTurn.isEmpty)
    #expect(store.transcript.filter { $0.text == "retry me" && $0.kind == .user }.count == 1)
    #expect(await spy.sentTexts == ["retry me"])

    await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "lost"))
    await store.adoptLink(.live(paired: true))
    await store.flushOutboxPump()
    #expect(store.outbox.isEmpty)
    #expect(await spy.sentTexts == ["retry me", "retry me"])
    let promoted = store.transcript.filter { $0.text == "retry me" && $0.kind == .user }
    #expect(promoted.count == 1)
    #expect(promoted.first?.delivery == nil)
    #expect(promoted.first?.deliveryFailure == nil)
    #expect(promoted.first?.isError == false)
    #expect(promoted.first?.turn != nil)
    #expect(store.queuedBehindTurn.isEmpty)
  }

  @Test("CE-05: post-send disconnect/timeout marks unknown failure, persists, and never auto-replays")
  @MainActor
  func ce05PostSendUnknownFailurePersistsAndNeverReplays() async throws {
    let failures: [BridgeRequestFailure] = [
      .disconnected(method: ProtocolV1.Method.sessionPrompt),
      .timeout(method: ProtocolV1.Method.sessionPrompt),
    ]
    for failure in failures {
      let spy = ScriptedPromptTransport(steps: [.fail(failure), .succeed])
      let cache = try TranscriptCache(inMemory: true)
      let store = makeTestSessionStore(prompt: spy, cache: cache)
      await store.open(sessionID: "s1")
      #expect(await store.send("maybe delivered") == true)
      let entryID = try #require(store.outbox.first?.id)

      await store.adoptLink(.live(paired: true))
      await store.flushOutboxPump()
      await store.flushCardWrites()

      #expect(store.outbox.count == 1)
      #expect(store.outbox.first?.failure?.contains("outcome unknown") == true)
      let row = store.transcript.first(where: { $0.text == "maybe delivered" })
      #expect(row?.delivery == .failed)
      #expect(row?.isError == true)
      #expect(row?.deliveryFailure != nil)
      #expect(store.composerError != nil)
      let persisted = try #require(try cache.loadPendingOutbox().first { $0.id == entryID })
      #expect(persisted.failure != nil)

      await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "lost"))
      await store.adoptLink(.live(paired: true))
      await store.flushOutboxPump()
      await store.restoreOutbox()
      #expect(store.outbox.count == 1)
      #expect(store.outbox.first?.failure != nil)
      #expect(await spy.sentTexts == ["maybe delivered"])

      let restored = makeTestSessionStore(prompt: spy, cache: cache)
      await restored.restoreOutbox()
      #expect(restored.outbox.count == 1)
      #expect(restored.outbox.first?.failure != nil)
    }
  }

  @Test("CE-05: duplicate-text queued prompts match by entry.id and session switch mid-send does not corrupt new session")
  @MainActor
  func ce05MatchesByEntryIDAndGuardsSessionSwitch() async {
    let entered = Gate()
    let release = Gate()
    let spy = ScriptedPromptTransport(steps: [.gatedSuccess(entered, release)])
    let store = makeTestSessionStore(prompt: spy)
    await store.open(sessionID: "s1")
    #expect(await store.send("same text") == true)
    #expect(await store.send("same text") == true)
    #expect(store.outbox.count == 2)
    #expect(store.transcript.count == 2)

    let firstID = store.outbox[0].id
    let secondID = store.outbox[1].id
    store.discardOutboxEntry(id: firstID)
    #expect(store.outbox.map(\.id) == [secondID])
    #expect(store.transcript.count == 1)

    await store.adoptLink(.live(paired: true))
    await entered.wait()
    await store.open(sessionID: "s2")
    let s2CountBefore = store.transcript.count
    await release.open()
    await store.flushOutboxPump()

    #expect(store.selectedSessionID == "s2")
    #expect(store.transcript.count == s2CountBefore)
    #expect(store.outbox.isEmpty)
  }

  // MARK: CE-12 / RK-03 (SeqTracker Int.max & duplicate drop)

  @Test("CE-12 (RK-03): SeqTracker handles Int.max without overflow and flags subsequent Int.max as duplicate")
  func ce12SeqTrackerIntMaxSafe() {
    var tracker = SeqTracker()
    #expect(tracker.observe(seq: 1) == .opened)
    #expect(tracker.observe(seq: 1) == .duplicate(received: 1))
    #expect(tracker.observe(seq: Int.max) == .gap(expected: 2, received: Int.max))
    #expect(tracker.observe(seq: Int.max) == .duplicate(received: Int.max))
    #expect(tracker.observe(seq: Int.max - 1) == .duplicate(received: Int.max - 1))
  }

  // MARK: CE-13 / RK-10 (question.list & ui.list live-card guard + ui.list adoption)

  @Test("CE-13 (RK-10): question.list does not retire a live question that arrived while list RPC was in flight")
  @MainActor
  func ce13QuestionListGuardsLiveArrival() async {
    let qSource = GatedQuestionListSource(response: .object([
      "questions": .array([]),
      "complete": .bool(true),
    ]))
    let store = makeTestSessionStore(questions: qSource)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.questionListCapability])

    let refreshTask = Task { await store.refreshPendingQuestions(reason: "test") }
    await qSource.entered.wait()

    let livePayload: JSONValue = .object([
      "sessionId": .string("s1"),
      "callId": .string("c-live"),
      "mode": .string("blocking"),
      "questions": .array([
        .object(["id": .string("q1"), "question": .string("Continue?")])
      ]),
    ])
    store.apply(seq: 1, topic: ProtocolV1.Topic.questionRequest, payload: livePayload)
    #expect(store.questions.map(\.key) == ["s1/c-live"])

    await qSource.release.open()
    let retired = await refreshTask.value
    #expect(retired.isEmpty)
    #expect(store.questions.map(\.key) == ["s1/c-live"])
  }

  @Test("CE-13 (RK-10): ui.list adopts missing host rows and does not retire live UI cards arrived mid-RPC")
  @MainActor
  func ce13UIListAdoptsAndGuardsLiveArrival() async {
    let adoptedPayload: JSONValue = .object([
      "sessionId": .string("s1"),
      "callId": .string("ui:adopted"),
      "state": .string("open"),
      "html": .string("<p>from list</p>"),
    ])
    let uiWire = GatedUIWire(response: .object([
      "cards": .array([
        .object([
          "key": .string("s1/ui:adopted"),
          "sessionId": .string("s1"),
          "payload": adoptedPayload,
        ]),
      ]),
      "complete": .bool(true),
    ]))
    let store = makeTestSessionStore(ui: uiWire)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.uiCapability, ProtocolV1.uiListCapability])

    let refreshTask = Task { await store.refreshUISurfaces(reason: "test") }
    await uiWire.entered.wait()

    let liveUI: JSONValue = .object([
      "sessionId": .string("s1"),
      "callId": .string("ui:live"),
      "state": .string("open"),
      "html": .string("<p>live</p>"),
    ])
    store.apply(seq: 1, topic: ProtocolV1.Topic.uiRequest, payload: liveUI)
    #expect(store.uiSurfaces["s1/ui:live"] != nil)

    await uiWire.release.open()
    let retired = await refreshTask.value
    #expect(retired.isEmpty)
    #expect(store.uiSurfaces["s1/ui:live"] != nil)
    #expect(store.uiSurfaces["s1/ui:adopted"]?.html == "<p>from list</p>")
  }

  // MARK: CE-14 / RK-11 (LaunchCache concurrent write serialization & unique temp files)

  @Test("CE-14 (RK-11): concurrent LaunchCache writes preserve both scopes without tmp clobber or lost updates")
  func ce14ConcurrentLaunchCacheWrites() async throws {
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("whale-ce14-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let cache = LaunchCache(directory: dir)

    await withTaskGroup(of: Bool.self) { group in
      for i in 0..<20 {
        group.addTask {
          let scope: LaunchCacheScope = (i % 2 == 0) ? .roster : .board
          return cache.write(scope, payload: .object(["iter": .int(i)]), rows: i + 1, token: "tok-\(i)")
        }
      }
      for await ok in group {
        #expect(ok == true)
      }
    }

    let meta = cache.meta()
    #expect(meta.entry(.roster) != nil)
    #expect(meta.entry(.board) != nil)
    let leftovers = (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
    #expect(leftovers.allSatisfy { !$0.hasSuffix(".tmp") })
  }

  // MARK: CE-16 (loadEntireHistory empty-page advance)

  @Test("CE-16: loadEntireHistory continues across a 0-row page when oldestCursor advances")
  @MainActor
  func ce16LoadEntireHistoryContinuesAcrossEmptyRenderedPage() async {
    let snapshot: JSONValue = .object([
      "turns": .array([
        .object(["entries": .array([
          .object(["type": .string("user/message"), "seq": .int(30), "data": .object(["text": .string("newest")])])
        ])])
      ]),
      "lastSeq": .int(30),
      "hasMore": .bool(true),
      "oldestCursor": .int(30),
    ])
    // Page 1: only unrendered turn/start entries (0 rendered rows), but nextBefore advances to 15.
    let emptyRenderedPage: JSONValue = .object([
      "turns": .array([
        .object(["entries": .array([
          .object(["type": .string("turn/start"), "seq": .int(20), "data": .object([:])])
        ])])
      ]),
      "hasMore": .bool(true),
      "nextBefore": .int(15),
    ])
    // Page 2: real older user message behind the empty page.
    let olderRealPage: JSONValue = .object([
      "turns": .array([
        .object(["entries": .array([
          .object(["type": .string("user/message"), "seq": .int(5), "data": .object(["text": .string("oldest")])])
        ])])
      ]),
      "hasMore": .bool(false),
    ])
    let transport = ScriptedHistoryTransport(snapshot: snapshot, pages: [emptyRenderedPage, olderRealPage])
    let store = makeTestSessionStore(read: transport)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.deepHistoryCapability])
    await store.open(sessionID: "s1")

    await store.loadEntireHistory()
    #expect(await transport.historyRequests == 2)
    #expect(store.transcript.map(\.text) == ["oldest", "newest"])
  }

  // MARK: CE-17 / RK-11 (RowMerge vs WireRows precedence & BoardStore.apply adopt/token)

  @Test("CE-17 (RK-11): RowMerge.applyDelta and WireRows.fold agree on changed ∩ removed and duplicate IDs")
  func ce17RowMergeAndWireRowsAgree() {
    struct Row: Identifiable, Equatable {
      let id: String
      let v: Int
    }
    let cached = [Row(id: "a", v: 1), Row(id: "b", v: 1)]
    let changed = [
      Row(id: "a", v: 2),
      Row(id: "b", v: 10),
      Row(id: "b", v: 99),
      Row(id: "c", v: 3),
    ]
    let removed = ["a", "c"]
    let merged = RowMerge.applyDelta(cached: cached, changed: changed, removed: removed)
    #expect(merged.rows == [Row(id: "b", v: 10)])

    var wire = WireRows([
      .object(["id": .string("a"), "v": .int(1)]),
      .object(["id": .string("b"), "v": .int(1)]),
    ])
    wire.fold(
      changed: [
        .object(["id": .string("a"), "v": .int(2)]),
        .object(["id": .string("b"), "v": .int(10)]),
        .object(["id": .string("b"), "v": .int(99)]),
        .object(["id": .string("c"), "v": .int(3)]),
      ],
      removed: removed
    )
    let wireOrdered = wire.array(ordered: merged.rows.map(\.id))
    #expect(wireOrdered == [.object(["id": .string("b"), "v": .int(10)])])
    #expect(wire.array(ordered: ["a"]) == nil)
    #expect(wire.array(ordered: ["c"]) == nil)
  }

  @Test("CE-17: BoardStore.apply checks adopt return value and updates adoptedToken")
  @MainActor
  func ce17BoardStoreApplyChecksAdoptAndToken() async {
    let snap5: JSONValue = .object([
      "snapshot": .object(["schemaVersion": .int(6), "revision": .int(5), "tasks": .array([])]),
      "token": .string("tok-rev-5"),
    ])
    let staleApplyRev3: JSONValue = .object([
      "snapshot": .object(["schemaVersion": .int(6), "revision": .int(3), "tasks": .array([])]),
      "token": .string("tok-rev-3"),
    ])
    let freshApplyRev6: JSONValue = .object([
      "snapshot": .object(["schemaVersion": .int(6), "revision": .int(6), "tasks": .array([])]),
      "token": .string("tok-rev-6"),
    ])
    let snap6: JSONValue = .object([
      "snapshot": .object(["schemaVersion": .int(6), "revision": .int(6), "tasks": .array([])]),
      "token": .string("tok-rev-6"),
    ])
    let transport = ScriptedBoardTransport(
      snapshots: [snap5, snap6, snap6],
      applies: [staleApplyRev3, freshApplyRev6]
    )
    let store = BoardStore(transport: transport)
    await store.load()
    #expect(store.revision == 5)

    _ = await store.apply(.move(taskID: "t1", status: .done))
    #expect(store.revision == 5)
    await store.load()
    let sincesAfterStale = await transport.requestedSinces
    #expect(sincesAfterStale.last == "tok-rev-5")

    _ = await store.apply(.move(taskID: "t1", status: .done))
    #expect(store.revision == 6)
    await store.load()
    let sincesAfterFresh = await transport.requestedSinces
    #expect(sincesAfterFresh.last == "tok-rev-6")
  }

  // MARK: CE-18 (BridgeClient signals stream-scoped termination)

  @Test("CE-18: terminating an older BridgeClient.signals() stream does not cancel a newer stream")
  func ce18SignalsScopedByStreamID() async {
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!),
      log: EventLog()
    )
    let s1 = await client.signals()
    let s2 = await client.signals()

    let t1 = Task { for await _ in s1 {} }
    t1.cancel()
    _ = await t1.result
    try? await Task.sleep(for: .milliseconds(20))

    let collector = Task<[BridgeSignal], Never> {
      var seen: [BridgeSignal] = []
      for await sig in s2 {
        seen.append(sig)
        if case .link(.closed) = sig { break }
      }
      return seen
    }
    await client.stop()
    let received = await collector.value
    let sawClosed = received.contains { if case .link(.closed) = $0 { return true }; return false }
    #expect(sawClosed)
  }

  // MARK: CE-19 / RK-05 (OriginFailover.following requires non-nil matching host IDs)

  @Test("CE-19 (RK-05): OriginFailover.following refuses announcement when base relay has no host ID")
  func ce19OriginFailoverFollowingRequiresHostID() {
    let lan = URL(string: "ws://192.168.31.10:8099")!
    let hostA = URL(string: "wss://a1b2c3d4e5f60718.dsh-market.com")!
    let lanOnly = OriginFailover(relay: lan, lan: nil)
    #expect(lanOnly.following(RelayAnnouncement(origin: hostA)) == lanOnly)
  }

  // MARK: CE-21 (RK-07 ReconnectPolicy NaN, APP-04 BootstrapToken, TranscriptStreaming)

  @Test("CE-21 (RK-07): ReconnectPolicy.delay never returns NaN on zero baseDelay + huge attempt")
  func ce21ReconnectPolicyNoNaN() {
    let policy = ReconnectPolicy(baseDelay: .zero, maximumDelay: .seconds(15), multiplier: 2)
    let delay = policy.delay(forAttempt: 10_000)
    #expect(!delay.seconds.isNaN)
    #expect(delay == .zero)

    let huge = ReconnectPolicy(baseDelay: .seconds(1), maximumDelay: .seconds(15), multiplier: 2)
    let capped = huge.delay(forAttempt: 10_000)
    #expect(!capped.seconds.isNaN)
    #expect(capped == .seconds(15))
  }

  @Test("CE-21 (APP-04): BootstrapToken.origin rejects disallowed schemes and empty hosts")
  func ce21BootstrapTokenOriginValidation() {
    let badScheme = BootstrapToken.parse(#"{"token":"abc","url":"javascript:alert(1)"}"#)
    #expect(badScheme?.token == "abc")
    #expect(badScheme?.origin == nil)

    let emptyHost = BootstrapToken.parse(#"{"token":"abc","url":"wss:///ios/v1"}"#)
    #expect(emptyHost?.origin == nil)

    let valid = BootstrapToken.parse(#"{"token":"abc","url":"wss://host.example:8099/ios/v1"}"#)
    #expect(valid?.origin == URL(string: "wss://host.example:8099"))
  }

  @Test("CE-21: empty callID does not coalesce tool calls, and applyToolResultDelta settles streaming rows")
  func ce21TranscriptStreamingGuards() {
    var rows: [TranscriptItem] = []
    rows.applyToolCallDelta(callID: "", name: "bash", argumentsDelta: #"{"command":"a"}"#)
    rows.applyToolCallDelta(callID: "", name: "bash", argumentsDelta: #"{"command":"b"}"#)
    #expect(rows.count == 2)

    rows.appendStreaming(kind: .assistant, text: "thinking out loud")
    #expect(rows.last?.streaming == true)
    rows.applyToolResultDelta(callID: "orphan", output: "done", isError: false, meta: nil)
    #expect(rows.allSatisfy { !$0.streaming })
  }

  // MARK: TranscriptCache v7 binary codec roundtrip & corruption fallback

  @Test("TranscriptCache v7: defaultURL is transcripts-v7.sqlite, full-field roundtrip & corruption fallback")
  func transcriptCacheV7BinaryRoundtripAndCorruption() throws {
    #expect(TranscriptCache.defaultURL().lastPathComponent == "transcripts-v7.sqlite")

    let allBlocksCard = ToolCard(
      name: "run_code",
      summary: "All blocks",
      notes: ["exit 0", "12B"],
      blocks: [
        .text("plain"),
        .code(CodeBlock(language: "swift", text: "let x = 1", lines: [NumberedLine(number: 42, text: "let x = 1")])),
        .diff([DiffHunk(path: "a.swift", oldText: "old", newText: "new")]),
        .list(title: "Steps", items: ["one", "two"]),
        .links([LinkItem(url: "https://example.com", title: "Ex", snippet: "snip")]),
        .matches([MatchGroup(path: "b.swift", matches: [MatchLine(lineNumber: 7, text: "hit")])]),
        .keyValues([KeyValue(key: "k", value: "v")]),
        .image(ImageRef(path: "/tmp/img.png", mediaType: "image/png", bytes: 123, width: 10, height: 20)),
        .calls([ToolCallLine(kind: .read, detail: "a.swift"), ToolCallLine(kind: .other, detail: "custom")]),
      ],
      status: .ok
    )
    let richItem = TranscriptItem(
      kind: .toolCall,
      text: #"{"code":"tools.read()"}"#,
      callID: "call-rich",
      toolName: "run_code",
      card: allBlocksCard,
      isError: false,
      streaming: true,
      attachments: [MessageAttachment(attachmentID: "att1", mediaType: "image/png", name: "shot.png")],
      time: 1_760_000_123_456.5,
      totalTokens: 4_096,
      usage: TokenUsage(inputTokens: 100, outputTokens: 200, totalTokens: 300, cacheReadTokens: 50, cacheWriteTokens: 25, reasoningTokens: 10),
      step: 3,
      timing: StepTiming(startedAt: 10, firstTokenAt: 20, completedAt: 35),
      fromPerson: false,
      turn: 9,
      sourceKind: "tool",
      seq: 77,
      task: TaskMessage(kind: .relay, peerSessionID: "child-1", form: "relay", sourceKind: "agent-message", toolName: "send_message", callID: "c1", count: 2, seqs: [70, 77]),
      jobNotice: JobNotice(id: "job-1", kind: "bash", label: "swift test", status: .other("custom-state"), detail: "exit 0"),
      delivery: .failed,
      deliveryFailure: "refused"
    )
    let plainItem = TranscriptItem(kind: .user, text: "hello 中文 🚀")

    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("whale-v7-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let dbURL = dir.appendingPathComponent("transcripts-v7.sqlite")
    let cache = try TranscriptCache(path: dbURL)

    let saved = CachedTranscript(
      sessionID: "s-rich",
      lastSeq: 77,
      marker: richItem.id,
      hostUpdatedAt: 1_760_000_000_000,
      savedAt: 1_760_000_001_000,
      items: [plainItem, richItem]
    )
    try cache.save(saved)
    let loaded = try #require(try cache.load(sessionID: "s-rich"))
    #expect(loaded == saved)

    // Corrupt / truncated blobs return nil cleanly instead of crashing.
    #expect(TranscriptBinaryCodec.decode(Data([0x57, 0x54, 0x42, 0x37])) == nil)
    #expect(TranscriptBinaryCodec.decode(Data([0x57, 0x54, 0x42, 0x37, 0xFF, 0xFF, 0xFF, 0x7F])) == nil)
    #expect(TranscriptBinaryCodec.decode(Data("not binary".utf8)) == nil)

    // Write garbage directly into SQLite items blob and verify load returns nil (miss, not crash).
    var db: OpaquePointer?
    #expect(sqlite3_open(dbURL.path, &db) == SQLITE_OK)
    defer { if let db { sqlite3_close(db) } }
    #expect(sqlite3_exec(db, "UPDATE transcript SET items = X'57544237DEADBEEF' WHERE sessionID = 's-rich'", nil, nil, nil) == SQLITE_OK)
    #expect(try cache.load(sessionID: "s-rich") == nil)
  }
}
