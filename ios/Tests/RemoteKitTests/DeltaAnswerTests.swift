import Foundation
import Testing
@testable import RemoteKit
@Suite("delta answers") struct DeltaAnswerTests {
  @Test("hello declares delta.v1, and the client keeps its own minor") func helloDeclaresDelta() throws {
    #expect(ProtocolV1.deltaCapability == "delta.v1")
    #expect(ProtocolV1.clientCapabilities.contains("delta.v1"))
    #expect(ProtocolV1.minor == 1)
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(#""delta.v1""#))
  }
  @Test("a request with no base sends no since key at all") func noBaseSendsNoSince() {
    #expect(SincePayload.make(nil) == .object([:]))
    #expect(SincePayload.make("") == .object([:]))
    #expect(SincePayload.make("d1.a.b.1") == .object(["since": .string("d1.a.b.1")]))
  }
  @Test("a reset with no token stores the rows and no token") @MainActor func resetWithoutToken() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let wire = RosterWire([DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100), DeltaBodies.row("b", updatedAt: 200)], token: "")])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire)
    await store.readRoster()
    #expect(store.sessions.map(\.id) == ["a", "b"])
    #expect(cache.cache.meta().entry(.roster)?.rows == 2)
    #expect(cache.cache.token(.roster) == nil)
    let body = try #require(cache.cache.payload(.roster))
    #expect(RemoteSession.list(from: body).map(\.id) == ["a", "b"])
  }
  @Test("a reset with a token stores it beside the rows") @MainActor func resetWithToken() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let wire = RosterWire([DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100)], token: "t1")])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire)
    await store.readRoster()
    #expect(cache.cache.token(.roster) == "t1")
    #expect(cache.cache.meta().entry(.roster)?.rows == 1)
  }
  @Test("a record written before §15 has no token and reads as no base") func oldRecordHasNoToken() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.roster, payload: DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100)], token: ""), rows: 1))
    let legacy = #"{"entries":[{"scope":"roster","rows":1,"bytes":0,"savedAt":0}]}"#
    try Data(legacy.utf8).write(to: cache.cache.metaURL)
    #expect(cache.cache.meta().entry(.roster)?.token == "")
    #expect(cache.cache.meta().entry(.roster)?.rows == 1)
    #expect(cache.cache.token(.roster) == nil)
  }
  @Test("a delta replaces one row, drops one, and leaves the third alone") @MainActor func deltaMergesIntoTheRows() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let wire = RosterWire([DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100), DeltaBodies.row("b", updatedAt: 200), DeltaBodies.row("c", updatedAt: 300)], token: "t1"), DeltaBodies.delta(changed: [DeltaBodies.row("b", updatedAt: 999)], removed: ["c"], token: "t2")])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire)
    await store.readRoster()
    await store.readRoster()
    #expect(store.sessions.map(\.id) == ["a", "b"])
    #expect(store.sessions.first { $0.id == "a" }?.updatedAt == 100)
    #expect(store.sessions.first { $0.id == "b" }?.updatedAt == 999)
    #expect(cache.cache.token(.roster) == "t2")
    let body = try #require(cache.cache.payload(.roster))
    #expect(RemoteSession.list(from: body).map(\.id) == ["a", "b"])
    #expect(cache.cache.meta().entry(.roster)?.rows == 2)
  }
  @Test("the token a previous cache holds is sent as since, and a cleared cache sends none") @MainActor func sinceFollowsTheCache() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.roster, payload: DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100), DeltaBodies.row("b", updatedAt: 200)], token: ""), rows: 2, token: "t-prev"))
    let wire = RosterWire([DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100)], token: "t-next"), DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100)], token: "t-next")])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire)
    #expect(store.hydrateRoster())
    await store.readRoster()
    #expect(await wire.bases == ["t-prev"])
    #expect(cache.cache.clear().isEmpty)
    await store.readRoster()
    #expect(await wire.bases == ["t-prev", nil])
  }
  @Test("a delta naming an id this roster does not hold costs exactly one reset") @MainActor func unknownIDReAsksOnce() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let wire = RosterWire([DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100)], token: "t1"), DeltaBodies.delta(changed: [DeltaBodies.row("zzz", updatedAt: 900)], removed: [], token: "t2"), DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100), DeltaBodies.row("zzz", updatedAt: 900)], token: "t3")])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire)
    await store.readRoster()
    await store.readRoster()
    #expect(await wire.bases == [nil, "t1", nil])
    #expect(store.sessions.map(\.id) == ["a", "zzz"])
    #expect(store.errorMessage == nil)
    #expect(cache.cache.token(.roster) == "t3")
  }
  @Test("a host that predates §15 reads as a reset and leaves the cache usable") @MainActor func oldBridgeBody() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let wire = RosterWire([DeltaBodies.legacy([DeltaBodies.row("a", updatedAt: 100), DeltaBodies.row("b", updatedAt: 200)])])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire)
    await store.readRoster()
    #expect(store.sessions.map(\.id) == ["a", "b"])
    #expect(cache.cache.token(.roster) == nil)
    let body = try #require(cache.cache.payload(.roster))
    #expect(RemoteSession.list(from: body).map(\.id) == ["a", "b"])
  }
  @Test("an older board delta is ignored, an equal and a newer one are applied") @MainActor func boardRevisionOutranksDelta() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let todo = BoardFixtures.task(id: "t1", status: "todo")
    let done = BoardFixtures.task(id: "t1", status: "done")
    let wire = BoardWire([BoardDeltaBodies.reset(revision: 5, tasks: [todo], token: "k1"), BoardDeltaBodies.delta(revision: 4, changed: [done], removed: [], token: "k2"), BoardDeltaBodies.delta(revision: 5, changed: [done], removed: [], token: "k3"), BoardDeltaBodies.delta(revision: 6, changed: [], removed: ["t1"], token: "k4")])
    let board = DeltaStore.board(cache: cache.cache, wire: wire)
    await board.load()
    #expect(board.revision == 5)
    #expect(board.task(id: "t1")?.status == "todo")
    await board.load()
    #expect(board.revision == 5)
    #expect(board.task(id: "t1")?.status == "todo")
    await board.load()
    #expect(board.revision == 5)
    #expect(board.task(id: "t1")?.status == "done")
    await board.load()
    #expect(board.revision == 6)
    #expect(board.task(id: "t1") == nil)
    #expect(await wire.bases == [nil, "k1", "k1", "k3"])
    await board.flushBoardWrites()
    #expect(cache.cache.token(.board) == "k4")
  }
  @Test("a board delta naming an unknown card costs exactly one reset") @MainActor func boardUnknownCardReAsksOnce() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let wire = BoardWire([BoardDeltaBodies.reset(revision: 5, tasks: [BoardFixtures.task(id: "t1", status: "todo")], token: "k1"), BoardDeltaBodies.delta(revision: 6, changed: [BoardFixtures.task(id: "t9", status: "done")], removed: [], token: "k2"), BoardDeltaBodies.reset(revision: 6, tasks: [BoardFixtures.task(id: "t9", status: "done")], token: "k3")])
    let board = DeltaStore.board(cache: cache.cache, wire: wire)
    await board.load()
    await board.load()
    #expect(await wire.bases == [nil, "k1", nil])
    #expect(board.revision == 6)
    #expect(board.task(id: "t1") == nil)
    #expect(board.task(id: "t9")?.status == "done")
    #expect(board.errorMessage == nil)
  }
  @Test("the ACTION line states the mode, the counts and the bytes that crossed") @MainActor func actionLineStatesTheSaving() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent("whale-delta-log-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = EventLog(fileStem: "delta", documents: directory)
    let wire = RosterWire([DeltaBodies.reset([DeltaBodies.row("a", updatedAt: 100), DeltaBodies.row("b", updatedAt: 200), DeltaBodies.row("c", updatedAt: 300)], token: "t1"), DeltaBodies.delta(changed: [DeltaBodies.row("b", updatedAt: 999)], removed: ["c"], token: "t2")])
    let store = DeltaStore.roster(cache: cache.cache, wire: wire, log: log)
    await store.readRoster()
    await store.readRoster()
    let text = try String(contentsOf: log.fileURL, encoding: .utf8)
    let actions = text.split(separator: "\n").filter { $0.contains(" ACTION ") }
    for line in actions { print("DELTA-ACTION: \(line)") }
    #expect(actions.count == 2)
    #expect(actions.first?.contains("(no base) -> mode=reset rows=3") == true)
    #expect(actions.last?.contains("(since) -> mode=delta changed=1 removed=1") == true)
    #expect(actions.allSatisfy { $0.contains("B in ") })
  }
}
actor RosterWire: SessionListTransport {
  private var replies: [JSONValue]
  private(set) var bases: [String?] = []
  init(_ replies: [JSONValue]) { self.replies = replies }
  func sessionList(since: String?) async throws -> WireAnswer {
    bases.append(since)
    guard !replies.isEmpty else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.internalError, message: "no queued session.list reply")) }
    return DeltaWire.answer(replies.removeFirst())
  }
}
actor BoardWire: BoardTransport {
  private var replies: [JSONValue]
  private(set) var bases: [String?] = []
  init(_ replies: [JSONValue]) { self.replies = replies }
  func boardSnapshot() async throws -> JSONValue { try DeltaWire.answer(DeltaWire.pop(&replies)).payload }
  func boardSnapshot(since: String?) async throws -> WireAnswer {
    bases.append(since)
    return try DeltaWire.answer(DeltaWire.pop(&replies))
  }
  func boardOptions() async throws -> JSONValue { .object([:]) }
  func applyBoard(_ command: BoardCommand) async throws -> JSONValue { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.internalError, message: "no board.apply in this fixture")) }
}
enum DeltaWire {
  static func pop(_ replies: inout [JSONValue]) throws -> JSONValue {
    guard !replies.isEmpty else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.internalError, message: "no queued reply")) }
    return replies.removeFirst()
  }
  static func answer(_ payload: JSONValue) -> WireAnswer { WireAnswer(payload: payload, bytes: (try? Envelope.encode(payload).utf8.count) ?? 0) }
}
enum DeltaBodies {
  static func row(_ id: String, updatedAt: Int) -> JSONValue { .object(["id": .string(id), "updatedAt": .int(updatedAt), "agentRunning": .bool(false)]) }
  static func reset(_ rows: [JSONValue], token: String) -> JSONValue { .object(["mode": .string("reset"), "token": .string(token), "sessions": .array(rows)]) }
  static func delta(changed: [JSONValue], removed: [String], token: String) -> JSONValue {
    .object(["mode": .string("delta"), "token": .string(token), "changed": .array(changed), "removed": .array(removed.map { .string($0) })])
  }
  static func legacy(_ rows: [JSONValue]) -> JSONValue { .object(["sessions": .array(rows)]) }
}
enum BoardDeltaBodies {
  static func reset(revision: Int, tasks: [JSONValue], token: String) -> JSONValue {
    .object(["mode": .string("reset"), "token": .string(token), "revision": .int(revision), "snapshot": BoardFixtures.snapshotObject(revision: revision, tasks: tasks), "tasks": .array(tasks)])
  }
  static func delta(revision: Int, changed: [JSONValue], removed: [String], token: String) -> JSONValue {
    .object(["mode": .string("delta"), "token": .string(token), "revision": .int(revision), "changed": .array(changed), "removed": .array(removed.map { .string($0) })])
  }
}
@MainActor
enum DeltaStore {
  static func roster(cache: LaunchCache?, wire: any SessionListTransport, log: EventLog = EventLog()) -> SessionStore { return makeTestStore(log: log, launchCache: cache, rosterTransport: wire) }
  static func board(cache: LaunchCache?, wire: any BoardTransport, log: EventLog = EventLog()) -> BoardStore { BoardStore(transport: wire, log: log, launchCache: cache) }
}
