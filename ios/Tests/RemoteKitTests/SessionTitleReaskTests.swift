import Foundation
import Testing
@testable import RemoteKit
@Suite("session.titles, asked again once the session is alive") @MainActor struct SessionTitleReaskTests {
  @Test("the frame carries the ids and nothing else") func frameShape() throws {
    let text = try Envelope.request(id: 3, method: ProtocolV1.Method.sessionTitles, payload: SessionTitles.request(ids: ["A"]))
    #expect(text == #"{"id":3,"m":"session.titles","p":{"ids":["A"]},"t":"req"}"#)
  }
  @Test("opening a session asks session.titles again for an id the prefetch already spent") func openAsksAgain() async {
    let titles = TitleWire([["A": ""], ["A": "Livermore story"]])
    let store = makeStore(titles: titles)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    await store.pageTitles(["A"], appearedAt: 0)
    #expect(await titles.frames == [["A"]])
    #expect(store.titles["A"] == nil)
    await store.open(sessionID: "A")
    #expect(await titles.frames.count == 2)
    #expect(await titles.frames.last == ["A"])
    #expect(store.titles["A"] == "Livermore story")
  }
  @Test("hidden run titles refresh in distinct, bounded batches without accepting unrelated IDs")
  func hiddenChildTitles() async {
    let titles = TitleWire([["c0": "Review", "other": "Unasked"], ["c100": "Build"], ["c0": "  "]])
    let store = makeStore(titles: titles)
    store.armLinkForAutomation(.live(paired: true), capabilities: [])
    let ids = (0...100).map { "c" + String($0) }
    await store.loadTitles([""] + ids + ["c0"])
    await store.loadTitles(["c0"])
    #expect(await titles.frames == [Array(ids.prefix(100)), ["c100"], ["c0"]])
    #expect(store.titles == ["c0": "Review", "c100": "Build"])
  }
  @Test("an empty answer stays out of the titles table") func emptyAnswerIsNotAName() async {
    let titles = TitleWire([["A": ""], ["A": ""]])
    let store = makeStore(titles: titles)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    await store.pageTitles(["A"], appearedAt: 0)
    await store.open(sessionID: "A")
    #expect(await titles.frames.count == 2)
    #expect(store.titles["A"] == nil)
  }
  @Test("the name that arrives after a baseline is the roster row's label") func nameReachesTheRow() async {
    let titles = TitleWire([["A": ""], ["A": "Livermore story"]])
    let store = makeStore(titles: titles, roster: ListWire(rows: [DeltaBodies.row("A", updatedAt: 100)]))
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    await store.refreshSessions()
    await store.pageTitles(["A"], appearedAt: 0)
    await store.open(sessionID: "A")
    let sections = Roster.sections(store.sessions, query: RosterQuery(names: store.titles))
    #expect(sections.first?.rows.first?.label == "Livermore story")
    #expect(sections.first?.rows.first?.hasName == true)
  }
  @Test("two turn ends in one turn are one question") func oneAskPerTurnEnd() async {
    let titles = TitleWire([["A": ""], ["A": ""]])
    let store = makeStore(titles: titles)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    await store.open(sessionID: "A")
    #expect(await titles.frames.count == 1)
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: turnEnd("A"))
    store.apply(seq: 2, topic: ProtocolV1.Topic.sessionDelta, payload: turnEnd("A"))
    #expect(await waitForFrames(titles, count: 2))
    try? await Task.sleep(for: .milliseconds(150))
    #expect(await titles.frames.count == 2)
  }
  @Test("a turn end does not ask for a name the page already has") func namedSessionIsNotAskedAgain() async {
    let titles = TitleWire([["A": "Livermore story"]])
    let store = makeStore(titles: titles)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    await store.open(sessionID: "A")
    #expect(store.titles["A"] == "Livermore story")
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: turnEnd("A"))
    try? await Task.sleep(for: .milliseconds(150))
    #expect(await titles.frames.count == 1)
  }
  private func turnEnd(_ sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID), "kind": .string(ProtocolV1.DeltaKind.turnEnd), "reason": .string("completed")]) }
}
@Suite("session.create from the roster") @MainActor struct SessionCreateTests {
  @Test("a created session is on the roster before its id is handed back") func createRefreshesBeforeReturning() async {
    let order = FrameOrder()
    let create = CreateWire(id: "session-new", order: order)
    let store = makeStore(titles: TitleWire([]), create: create, roster: ListWire(order: order, rows: [DeltaBodies.row("session-new", updatedAt: 100)]))
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    let outcome = await store.createSession()
    #expect(outcome == .created("session-new"))
    #expect(await order.methods == ["session.create", "session.list"])
    #expect(await create.requests == [.object([:])])
    #expect(store.sessions.map(\.id) == ["session-new"])
  }
  @Test("a host that never announced agents.v1 is sent no frame at all") func capabilityGatesTheWrite() async {
    let order = FrameOrder()
    let store = makeStore(titles: TitleWire([]), create: CreateWire(id: "session-new", order: order), roster: ListWire(order: order, rows: [DeltaBodies.row("session-new", updatedAt: 100)]))
    await store.armLinkForAutomation(.live(paired: true), capabilities: [])
    let outcome = await store.createSession()
    guard case .notCreated(let text) = outcome else {
      Issue.record("a host without agents.v1 was answered \(outcome) instead of refused")
      return
    }
    #expect(text == "This host can't create sessions")
    #expect(store.createUnavailableDiagnostic?.contains("agents.v1") == true)
    #expect(await order.methods.isEmpty)
    #expect(store.sessions.isEmpty)
  }
  @Test("an answer with no session id is a refusal that names what arrived") func answerWithoutAnIDIsARefusal() async {
    let store = makeStore(titles: TitleWire([]), create: SilentCreateWire())
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    let outcome = await store.createSession()
    guard case .notCreated(let text) = outcome else {
      Issue.record("a body with no id became \(outcome)")
      return
    }
    #expect(text.contains("sessionId"))
  }
}
@Suite("the session header's name line") struct SessionHeaderTests {
  @Test("a name is drawn as it arrived, and an absent one as a word") func nameLine() {
    #expect(SessionHeader.name("Livermore story") == "Livermore story")
    #expect(SessionHeader.name(nil) == "Untitled session")
    #expect(SessionHeader.name("") == "Untitled session")
    #expect(SessionHeader.name("   ") == "Untitled session")
    #expect(SessionHeader.name("  Livermore story  ") == "Livermore story")
    #expect(SessionHeader.untitled == "Untitled session")
  }
}
@MainActor
private func makeStore(titles: any SessionTitlesTransport, create: (any SessionCreateTransport)? = nil, roster: (any SessionListTransport)? = nil) -> SessionStore { makeTestStore(createTransport: create, titlesTransport: titles, rosterTransport: roster, readTransport: EmptyBaseline(hasMore: false)) }
private actor FrameOrder {
  private(set) var methods: [String] = []
  func note(_ method: String) { methods.append(method) }
}
private actor CreateWire: SessionCreateTransport {
  private let id: String
  private let order: FrameOrder?
  private(set) var requests: [JSONValue] = []
  init(id: String, order: FrameOrder? = nil) {
    self.id = id
    self.order = order
  }
  func createSession(request: JSONValue) async throws -> JSONValue {
    requests.append(request)
    await order?.note(ProtocolV1.Method.sessionCreate)
    return .object(["sessionId": .string(id)])
  }
}
private struct SilentCreateWire: SessionCreateTransport {
  func createSession(request: JSONValue) async throws -> JSONValue { .object(["agentPreset": .string("liangshen")]) }
}
private struct ListWire: SessionListTransport {
  var order: FrameOrder?
  let rows: [JSONValue]
  func sessionList(since: String?) async throws -> WireAnswer {
    await order?.note(ProtocolV1.Method.sessionList)
    return DeltaWire.answer(DeltaBodies.reset(rows, token: "t1"))
  }
}
private actor TitleWire: SessionTitlesTransport {
  private var replies: [[String: String]]
  private(set) var frames: [[String]] = []
  init(_ replies: [[String: String]]) { self.replies = replies }
  func sessionTitles(ids: [String]) async throws -> JSONValue {
    frames.append(ids)
    let next = replies.isEmpty ? [:] : replies.removeFirst()
    return .object(["titles": .object(next.mapValues { JSONValue.string($0) })])
  }
}
private func waitForFrames(_ wire: TitleWire, count: Int, timeout: Duration = .seconds(2)) async -> Bool {
  let deadline = ContinuousClock.now + timeout
  while ContinuousClock.now < deadline {
    if await wire.frames.count >= count { return true }
    try? await Task.sleep(for: .milliseconds(10))
  }
  return await wire.frames.count >= count
}
