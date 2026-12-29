import Foundation
import Testing
@testable import RemoteKit
@Suite("roster row menu (§25)") struct RosterRowMenuTests {
  private let admin = ProtocolV1.sessionAdminCapability
  private let fork = ProtocolV1.forkCapability
  @Test("a bridge that serves §25 draws five rows, in the desktop's order") func fullMenu() {
    let items = RosterRowMenu.items(capabilities: [admin, fork], pinnedSessionIDs: ["other"], sessionID: "s1", isRunning: false)
    #expect(items.map(\.action) == [.pin, .rename, .fork, .archive, .copySessionID])
    #expect(items.map(\.title) == ["Pin", "Rename…", "Fork into a new session", "Archive…", "Copy Session ID"])
  }
  @Test("an already pinned row offers Unpin, and a running one says what archiving costs") func pinnedAndRunning() {
    let items = RosterRowMenu.items(capabilities: [admin, fork], pinnedSessionIDs: ["s1"], sessionID: "s1", isRunning: true)
    #expect(items.first?.action == .unpin)
    #expect(items.first?.title == "Unpin")
    #expect(items.first { $0.action == .archive }?.title == "Archive… (stops this run)")
  }
  @Test("a bridge built before §25 draws fork and copy, and nothing else") func olderBridge() {
    #expect(RosterRowMenu.items(capabilities: [fork], pinnedSessionIDs: [], sessionID: "s1", isRunning: false).map(\.action) == [.fork, .copySessionID])
    #expect(RosterRowMenu.items(capabilities: [], pinnedSessionIDs: nil, sessionID: "s1", isRunning: false).map(\.action) == [.copySessionID])
  }
  @Test("pin is hidden when the connection holds no pin set to read") func pinNeedsState() { #expect(RosterRowMenu.items(capabilities: [admin], pinnedSessionIDs: nil, sessionID: "s1", isRunning: false).map(\.action) == [.rename, .archive, .copySessionID]) }
  @Test("the archive question names what happens to a running turn") func archiveWords() {
    #expect(RosterRowMenu.archiveMessage(isRunning: true, name: "Livermore").contains("stops this run"))
    #expect(RosterRowMenu.archiveMessage(isRunning: false, name: "Livermore").contains("reversible"))
  }
}
@Suite("pinned rows sort first") struct RosterPinnedOrderTests {
  private func session(_ id: String, at updatedAt: Double, in path: String = "/w") -> RemoteSession { RemoteSession(id: id, title: "", updatedAt: updatedAt, agentRunning: false, cwd: path, parentSessionId: nil, origin: nil, blank: false, archived: false) }
  @Test("pinned rows lead in the host's order, and the rest keep the order they had") func pinnedFirst() {
    let rows = [session("a", at: 300), session("b", at: 200), session("c", at: 100)]
    let ordered = Roster.ordered(rows, ordering: .recent, manualOrder: [], pinned: ["c", "a"])
    #expect(ordered.map(\.id) == ["c", "a", "b"])
  }
  @Test("an id in the pin set that this roster does not hold changes nothing") func unknownPinsAreIgnored() {
    let rows = [session("a", at: 200), session("b", at: 100)]
    let ordered = Roster.ordered(rows, ordering: .recent, manualOrder: [], pinned: ["gone", "b"])
    #expect(ordered.map(\.id) == ["b", "a"])
  }
  @Test("a repeated pin keeps its first position instead of being counted twice") func repeatedPins() {
    let rows = [session("a", at: 200), session("b", at: 100)]
    let ordered = Roster.ordered(rows, ordering: .recent, manualOrder: [], pinned: ["b", "b", "a"])
    #expect(ordered.map(\.id) == ["b", "a"])
  }
  @Test("pinned rows lead inside their own workspace group, not across groups") func insideAGroup() {
    let rows = [session("x1", at: 400, in: "/w/alpha"), session("y1", at: 300, in: "/w/beta"), session("x2", at: 200, in: "/w/alpha"), session("y2", at: 100, in: "/w/beta")]
    let query = RosterQuery(grouping: .workspace, pinned: ["x2", "y2"])
    let sections = Roster.sections(rows, query: query)
    #expect(sections.map { $0.rows.map(\.id) } == [["x2", "x1"], ["y2", "y1"]])
  }
  @Test("nil and an empty pin set are the same order") func noPins() {
    let rows = [session("a", at: 200), session("b", at: 100)]
    #expect(Roster.ordered(rows, ordering: .recent, manualOrder: [], pinned: []) == Roster.ordered(rows, ordering: .recent, manualOrder: []))
  }
}
@Suite("session writes (§25.3, §25.4)") @MainActor struct SessionAdminWriteTests {
  @Test("rename sends the two keys the host's request type has, and writes the answer into titles") func rename() async {
    let wire = AdminWire(["session.rename": .object(["title": .string("Livermore story")])])
    let store = makeStore(admin: wire)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    let outcome = await store.renameSession("s1", to: "  Livermore story  ")
    #expect(outcome == .done)
    #expect(await wire.calls.map(\.method) == [ProtocolV1.Method.sessionRename])
    #expect(await wire.calls.first?.payload == .object(["sessionId": .string("s1"), "title": .string("Livermore story")]))
    #expect(store.titles["s1"] == "Livermore story")
  }
  @Test("a name of nothing is refused before any frame") func renameRefusesBlanks() async {
    let wire = AdminWire([:])
    let store = makeStore(admin: wire)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    for blank in ["", "   ", "\n\t"] {
      let outcome = await store.renameSession("s1", to: blank)
      guard case .refused(let text) = outcome else {
        Issue.record("a blank title was sent: \(outcome)")
        continue
      }
      #expect(text.contains("needs a name"))
    }
    #expect(await wire.calls.isEmpty)
    #expect(store.titles["s1"] == nil)
  }
  @Test("pin and unpin are two one-key frames, and success re-reads the set") func pinAndUnpin() async {
    let registry = MutableWorkspaceWire([.object(["workspaces": .array([]), "archivedSessionIds": .array([]), "pinnedSessionIds": .array([])]),.object(["workspaces": .array([]), "archivedSessionIds": .array([]), "pinnedSessionIds": .array([.string("s1")])])])
    let wire = AdminWire([:])
    let store = makeStore(admin: wire, workspaces: registry)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability, ProtocolV1.workspaceCapability])
    await store.loadWorkspaces()
    let pinned = await store.pinSession("s1")
    #expect(pinned == .done)
    #expect(await wire.calls.map(\.method) == [ProtocolV1.Method.sessionPin])
    #expect(await wire.calls.first?.payload == .object(["sessionId": .string("s1")]))
    #expect(await registry.frames == 2)
    #expect(store.workspaces?.pinnedSessionIDs == ["s1"])
    let unpinned = await store.unpinSession("s1")
    #expect(unpinned == .done)
    #expect(await wire.calls.map(\.method) == [ProtocolV1.Method.sessionPin, ProtocolV1.Method.sessionUnpin])
  }
  @Test("archive carries stopActivity only when a person confirmed it") func archivePayloads() async {
    let quiet = AdminWire([:])
    let store = makeStore(admin: quiet)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    _ = await store.archiveSession("s1")
    #expect(await quiet.calls.first?.payload == .object(["sessionId": .string("s1")]))
    let loud = AdminWire([:])
    let store2 = makeStore(admin: loud)
    await store2.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    _ = await store2.archiveSession("s1", stopActivity: true)
    #expect(await loud.calls.first?.payload == .object(["sessionId": .string("s1"), "stopActivity": .bool(true)]))
  }
  @Test("archive only touches confirmed descendants and reports missing confirmations") func archiveChildren() async {
    let wire = AdminWire([:])
    let rows: [JSONValue] = [
      DeltaBodies.row("s1", updatedAt: 100),
      .object(["id": .string("child"), "parentSessionId": .string("s1"), "origin": .string("subagent"), "updatedAt": .int(90)]),
      .object(["id": .string("later"), "parentSessionId": .string("s1"), "origin": .string("subagent"), "updatedAt": .int(80)])
    ]
    let store = makeStore(admin: wire, roster: ListQueueWire([rows, [rows[2]]]))
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    await store.refreshSessions()
    let outcome = await store.archiveSession("s1", stopActivity: true, subagentIDs: ["child", "gone"])
    #expect(outcome == .partiallyArchived(1))
    let calls = await wire.calls
    #expect(calls.count == 2)
    #expect(calls.last?.payload == .object(["sessionId": .string("child"), "stopActivity": .bool(true)]))
    #expect(store.sessions.map(\.id) == ["later"])
  }

  @Test("archiving takes the row and its pin off this phone before the reads come back") func archiveIsLocalFirst() async {
    let registry = MutableWorkspaceWire([.object(["workspaces": .array([]), "archivedSessionIds": .array([]), "pinnedSessionIds": .array([.string("s1")])]),.object(["workspaces": .array([]), "archivedSessionIds": .array([.string("s1")]), "pinnedSessionIds": .array([])])])
    let store = makeStore(admin: AdminWire([:]), workspaces: registry, roster: ListQueueWire([[DeltaBodies.row("s1", updatedAt: 100), DeltaBodies.row("s2", updatedAt: 50)], [DeltaBodies.row("s2", updatedAt: 50)]]))
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability, ProtocolV1.workspaceCapability])
    await store.refreshSessions()
    await store.loadWorkspaces()
    #expect(store.sessions.map(\.id) == ["s1", "s2"])
    let outcome = await store.archiveSession("s1")
    #expect(outcome == .done)
    #expect(store.sessions.map(\.id) == ["s2"])
    #expect(store.workspaces?.pinnedSessionIDs.isEmpty == true)
    #expect(store.workspaces?.archivedSessionIDs == ["s1"])
  }
  @Test("unarchive sends the one key and reads the roster again") func unarchive() async {
    let wire = AdminWire([:])
    let store = makeStore(admin: wire)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    let outcome = await store.unarchiveSession("s1")
    #expect(outcome == .done)
    #expect(await wire.calls.map(\.method) == [ProtocolV1.Method.sessionUnarchive])
    #expect(await wire.calls.first?.payload == .object(["sessionId": .string("s1")]))
  }
  @Test("a host that never announced session.admin.v1 is sent no frame, and the refusal names it") func capabilityGate() async {
    let wire = AdminWire([:])
    let store = makeStore(admin: wire)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.forkCapability])
    for outcome in [await store.renameSession("s1", to: "name"), await store.pinSession("s1"), await store.unpinSession("s1"), await store.archiveSession("s1"), await store.unarchiveSession("s1")] {
      guard case .refused(let text) = outcome else {
        Issue.record("a write left the phone without the capability: \(outcome)")
        continue
      }
      #expect(text == "This host can't change sessions")
      #expect(!text.contains(ProtocolV1.sessionAdminCapability))
    }
    #expect(store.sessionAdminUnavailableDiagnostic?.contains(ProtocolV1.sessionAdminCapability) == true)
    #expect(await wire.calls.isEmpty)
  }
  @Test("a host's refusal crosses as itself, with no second verdict") func failuresPassThrough() async {
    let wire = AdminWire([:], failure: BridgeRequestFailure.refused(BridgeFailure(code: "session/not-found", message: "no such session")))
    let store = makeStore(admin: wire)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.sessionAdminCapability])
    let outcome = await store.renameSession("s1", to: "name")
    guard case .refused(let text) = outcome else {
      Issue.record("a refusal became \(outcome)")
      return
    }
    #expect(text.contains("session/not-found"))
    #expect(text.contains("no such session"))
    #expect(store.titles["s1"] == nil)
  }
  @Test("forking from a row sends that row's id and leaves the open session alone") func forkFromARow() async {
    let fork = ForkWire(childID: "session-child")
    let store = makeStore(admin: AdminWire([:]), fork: fork)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.forkCapability])
    let outcome = await store.forkSession("session-row", entry: .rosterRow)
    #expect(outcome.thread?.id == "session-child")
    #expect(await fork.parents == ["session-row"])
    #expect(store.selectedSessionID == nil)
  }
}
@MainActor
private func makeStore(admin: any SessionAdminTransport, workspaces: (any SessionWorkspacesTransport)? = nil, fork: (any SessionForkTransport)? = nil, roster: (any SessionListTransport)? = nil) -> SessionStore {
  let log = EventLog()
  let client = BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: log)
  return SessionStore(
    client: client,
    log: log,
    secrets: SecretStore(service: "dev.dsh.Whale.tests"),
    cache: nil,
    launchCache: nil,
    workspacesTransport: workspaces,
    adminTransport: admin,
    rosterTransport: roster,
    readTransport: EmptyBaseline(hasMore: false),
    forkTransport: fork,
    topicThreadDefaults: UserDefaults(suiteName: "dev.dsh.Whale.admin-tests") ?? .standard
  )
}
private struct AdminCall: Equatable, Sendable {
  let method: String
  let payload: JSONValue
}
private actor AdminWire: SessionAdminTransport {
  private let replies: [String: JSONValue]
  private let failure: (any Error)?
  private(set) var calls: [AdminCall] = []
  init(_ replies: [String: JSONValue], failure: (any Error)? = nil) {
    self.replies = replies
    self.failure = failure
  }
  private func answer(_ method: String, _ payload: JSONValue) throws -> JSONValue {
    calls.append(key: method, payload: payload)
    if let failure { throw failure }
    return replies[method] ?? .object(["ok": .bool(true)])
  }
  func renameSession(sessionID: String, title: String) async throws -> JSONValue { try answer(ProtocolV1.Method.sessionRename, .object(["sessionId": .string(sessionID), "title": .string(title)])) }
  func pinSession(sessionID: String) async throws -> JSONValue { try answer(ProtocolV1.Method.sessionPin, .object(["sessionId": .string(sessionID)])) }
  func unpinSession(sessionID: String) async throws -> JSONValue { try answer(ProtocolV1.Method.sessionUnpin, .object(["sessionId": .string(sessionID)])) }
  func archiveSession(sessionID: String, stopActivity: Bool) async throws -> JSONValue {
    var payload: [String: JSONValue] = ["sessionId": .string(sessionID)]
    if stopActivity { payload["stopActivity"] = .bool(true) }
    return try answer(ProtocolV1.Method.sessionArchive, .object(payload))
  }
  func unarchiveSession(sessionID: String) async throws -> JSONValue { try answer(ProtocolV1.Method.sessionUnarchive, .object(["sessionId": .string(sessionID)])) }
}
private extension Array where Element == AdminCall {
  mutating func append(key: String, payload: JSONValue) { append(AdminCall(method: key, payload: payload)) }
}
private actor MutableWorkspaceWire: SessionWorkspacesTransport {
  private var replies: [JSONValue]
  private(set) var frames = 0
  init(_ replies: [JSONValue]) { self.replies = replies }
  func listWorkspaces() async throws -> JSONValue {
    frames += 1
    return replies.isEmpty ? .object(["workspaces": .array([]), "archivedSessionIds": .array([]), "pinnedSessionIds": .array([])]) : replies.removeFirst()
  }
}
private actor ListQueueWire: SessionListTransport {
  private var bodies: [[JSONValue]]
  private(set) var frames = 0
  init(_ bodies: [[JSONValue]]) { self.bodies = bodies }
  func sessionList(since: String?) async throws -> WireAnswer {
    frames += 1
    let rows = bodies.count > 1 ? bodies.removeFirst() : (bodies.first ?? [])
    return DeltaWire.answer(DeltaBodies.reset(rows, token: "t1"))
  }
}
private actor ForkWire: SessionForkTransport {
  private let childID: String
  private(set) var parents: [String] = []
  init(childID: String) { self.childID = childID }
  func forkSession(sessionID: String, atSeq: Int?) async throws -> JSONValue {
    parents.append(sessionID)
    return .object(["sessionId": .string(childID)])
  }
}
