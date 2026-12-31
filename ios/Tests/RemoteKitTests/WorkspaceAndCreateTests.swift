import Foundation
import Testing
@testable import RemoteKit
@Suite("workspace.list (§25.2)") struct WorkspaceListTests {
  private func body(_ rows: [JSONValue], archived: [String] = [], pinned: [String] = []) -> JSONValue {
    .object(["workspaces": .array(rows), "archivedSessionIds": .array(archived.map { .string($0) }), "pinnedSessionIds": .array(pinned.map { .string($0) })])
  }
  private func row(id: String = "ws-1", path: String = "/Users/zcl/remote/local1", title: String? = nil, createdAt: Int? = nil) -> JSONValue {
    var object: [String: JSONValue] = ["id": .string(id), "path": .string(path)]
    if let title { object["title"] = .string(title) }
    if let createdAt { object["createdAt"] = .int(createdAt) }
    return .object(object)
  }
  @Test("a registry answer is read field for field, and the two global sets with it") func readsTheRegistry() throws {
    let parsed = try #require(WorkspaceList.parse(body([row(id: "ws-1", path: "/Users/zcl/remote/local1", title: "local1", createdAt: 1_700_000_000), row(id: "ws-2", path: "/Users/zcl/code/work/caffe", title: "caffe")], archived: ["session-a"], pinned: ["session-b", "session-c"])))
    #expect(parsed.workspaces.map(\.id) == ["ws-1", "ws-2"])
    #expect(parsed.workspaces.map(\.title) == ["local1", "caffe"])
    #expect(parsed.workspaces.first?.path == "/Users/zcl/remote/local1")
    #expect(parsed.workspaces.first?.createdAt == 1_700_000_000)
    #expect(parsed.archivedSessionIDs == ["session-a"])
    #expect(parsed.pinnedSessionIDs == ["session-b", "session-c"])
    #expect(parsed.workspace(id: "ws-2")?.path == "/Users/zcl/code/work/caffe")
  }
  @Test("a row without a title is named by its path's last component") func titleFallsBackToThePath() throws {
    let parsed = try #require(WorkspaceList.parse(body([row(id: "ws-1", path: "/Users/zcl/remote/local1/"), row(id: "ws-2", path: "/Users/zcl/code/work/caffe")])))
    #expect(parsed.workspaces.map(\.title) == ["local1", "caffe"])
  }
  @Test("a row with no id, or with an empty path, is dropped rather than repaired") func dropsUnusableRows() throws {
    let parsed = try #require(WorkspaceList.parse(body([row(id: "ws-1", path: "/a/b"),.object(["path": .string("/no-id")]),.object(["id": .string("ws-3"), "path": .string("")]),.object(["id": .string("ws-4"), "path": .string("   ")]),.object(["id": .string("ws-5")]),.object(["id": .string(""), "path": .string("/empty-id")])])))
    #expect(parsed.workspaces.map(\.id) == ["ws-1"])
  }
  @Test("two empty sets are a claim the host made, not a body this client could not read") func emptySetsAreAClaim() throws {
    let parsed = try #require(WorkspaceList.parse(body([row()])))
    #expect(parsed.archivedSessionIDs.isEmpty)
    #expect(parsed.pinnedSessionIDs.isEmpty)
    let empty = try #require(WorkspaceList.parse(body([])))
    #expect(empty.isEmpty)
  }
  @Test("a body that is not §25.2's answer is nil, so the screen can fall back to cwd") func rejectsAForeignBody() {
    #expect(WorkspaceList.parse(.object([:])) == nil)
    #expect(WorkspaceList.parse(.object(["workspaces": .string("nope")])) == nil)
    #expect(WorkspaceList.parse(.array([])) == nil)
  }
}
@Suite("workspace registry read and session.create") @MainActor struct WorkspaceReadAndCreateTests {
  @Test("a host that never announced workspace.v1 is sent no frame at all") func capabilityGatesTheRead() async {
    let registry = WorkspaceWire([.object(["workspaces": .array([]), "archivedSessionIds": .array([]), "pinnedSessionIds": .array([])])])
    let store = makeStore(workspaces: registry)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    await store.loadWorkspaces()
    #expect(await registry.frames == 0)
    #expect(store.workspaces == nil)
    #expect(store.workspaceFailure?.contains("workspace.v1") == true)
  }
  @Test("one registry read per connection, and a second caller costs no frame") func readsOnce() async {
    let registry = WorkspaceWire([.object(["workspaces": .array([.object(["id": .string("ws-1"), "path": .string("/Users/zcl/remote/local1")])]), "archivedSessionIds": .array([]), "pinnedSessionIds": .array([.string("session-pinned")])])])
    let store = makeStore(workspaces: registry)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.workspaceCapability])
    await store.loadWorkspaces()
    await store.loadWorkspaces()
    #expect(await registry.frames == 1)
    #expect(store.workspaces?.workspaces.map(\.id) == ["ws-1"])
    #expect(store.workspaces?.pinnedSessionIDs == ["session-pinned"])
    #expect(store.workspaceFailure == nil)
  }
  @Test func refreshingTheWorkspaceListKeepsItOnFailureButAcceptsAnEmptyRegistry() async {
    let registry = WorkspaceWire([
      .object(["workspaces": .array([.object(["id": .string("a"), "path": .string("/work/a")])])]),
      .object([:]),
      .object(["workspaces": .array([])]),
    ])
    let store = makeStore(workspaces: registry)
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.workspaceCapability])
    await store.loadWorkspaces()
    await store.refreshWorkspaces()
    #expect(store.workspaces?.workspaces.map(\.id) == ["a"])
    #expect(store.workspaceFailure != nil)
    await store.refreshWorkspaces()
    #expect(store.workspaces?.isEmpty == true)
    #expect(await registry.frames == 3)
  }
  @Test("a picked workspace travels as workspaceId and never beside a cwd") func workspaceShape() {
    let payload = SessionStore.createRequest(workspaceID: "ws-1", cwd: "/Users/zcl/remote/local1", presetID: "liangshen")
    #expect(payload == .object(["workspaceId": .string("ws-1"), "agentPreset": .string("liangshen")]))
    #expect(payload["cwd"] == nil)
  }
  @Test("the cwd fallback is the path itself, with the preset beside it") func cwdShape() {
    #expect(SessionStore.createRequest(workspaceID: nil, cwd: "/Users/zcl/remote/local1", presetID: "liangshen") == .object(["cwd": .string("/Users/zcl/remote/local1"), "agentPreset": .string("liangshen")]))
    #expect(SessionStore.createRequest(workspaceID: nil, cwd: "/a/b", presetID: nil) == .object(["cwd": .string("/a/b")]))
  }
  @Test("neither choice sends the preset alone, and no preset at all sends the empty object") func bareShapes() {
    #expect(SessionStore.createRequest(workspaceID: nil, cwd: nil, presetID: "liangshen") == .object(["agentPreset": .string("liangshen")]))
    #expect(SessionStore.createRequest(workspaceID: nil, cwd: nil, presetID: nil) == .object([:]))
    #expect(SessionStore.createRequest(workspaceID: "  ", cwd: "\n", presetID: "") == .object([:]))
  }
  @Test("the store sends the picked shape, then refreshes the roster before returning the id") func createUsesTheShapeAndRefreshes() async {
    let order = FrameOrder()
    let create = CreateWire(id: "session-new", order: order)
    let store = makeStore(workspaces: WorkspaceWire([]), create: create, roster: ListWire(order: order, rows: [DeltaBodies.row("session-new", updatedAt: 100)]))
    await store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.agentsCapability])
    let outcome = await store.createSession(workspaceID: "ws-1", cwd: nil, presetID: "liangshen")
    #expect(outcome == .created("session-new"))
    #expect(await create.requests == [["workspaceId": .string("ws-1"), "agentPreset": .string("liangshen")]])
    #expect(await order.methods == ["session.create", "session.list"])
    #expect(store.sessions.map(\.id) == ["session-new"])
  }
}
@MainActor
private func makeStore(workspaces: any SessionWorkspacesTransport, create: (any SessionCreateTransport)? = nil, roster: (any SessionListTransport)? = nil) -> SessionStore { makeTestStore(createTransport: create, workspacesTransport: workspaces, rosterTransport: roster, readTransport: EmptyBaseline(hasMore: false)) }
private actor WorkspaceWire: SessionWorkspacesTransport {
  private var replies: [JSONValue]
  private(set) var frames = 0
  init(_ replies: [JSONValue]) { self.replies = replies }
  func listWorkspaces() async throws -> JSONValue {
    frames += 1
    guard !replies.isEmpty else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.internalError, message: "no queued workspace.list reply")) }
    return replies.removeFirst()
  }
}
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
private struct ListWire: SessionListTransport {
  var order: FrameOrder?
  let rows: [JSONValue]
  func sessionList(since: String?) async throws -> WireAnswer {
    await order?.note(ProtocolV1.Method.sessionList)
    return DeltaWire.answer(DeltaBodies.reset(rows, token: "t1"))
  }
}
