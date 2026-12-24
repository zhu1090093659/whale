import Foundation
import Testing
@testable import RemoteKit
@Suite("launch cache") struct LaunchCacheTests {
  @Test("a body survives the round trip through the disk") func roundTrip() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let payload = RosterBodies.rows([("a", 100), ("b", 200)])
    let savedAt = Date(timeIntervalSince1970: 1_700_000_000)
    #expect(cache.cache.write(.roster, payload: payload, rows: 2, savedAt: savedAt))
    let read = cache.cache.read(.roster)
    #expect(read?.payload == payload)
    #expect(read?.version == LaunchCache.version)
    #expect(read?.savedAt == savedAt)
    #expect(read?.payload["sessions"]?.arrayValue?.count == 2)
  }
  @Test("a corrupt file is dropped and reads as no cache at all") func corruptFileIsIgnored() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    try Data("{ this is not the envelope".utf8).write(to: cache.cache.fileURL(.roster))
    #expect(cache.cache.read(.roster) == nil)
    #expect(cache.cache.payload(.roster) == nil)
    #expect(cache.cache.meta().isEmpty)
    #expect(FileManager.default.fileExists(atPath: cache.cache.fileURL(.roster).path) == false)
  }
  @Test("a body from another envelope version is dropped") func versionMismatchIsIgnored() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let future = LaunchCacheEnvelope(version: LaunchCache.version + 1, savedAt: Date(), payload: RosterBodies.rows([("a", 100)]))
    try JSONEncoder().encode(future).write(to: cache.cache.fileURL(.roster))
    #expect(cache.cache.read(.roster) == nil)
    #expect(FileManager.default.fileExists(atPath: cache.cache.fileURL(.roster).path) == false)
  }
  @Test("the record carries the numbers the Settings tab prints") func metaReportsWhatTheScreenShows() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.meta().isEmpty)
    let rosterAt = Date(timeIntervalSince1970: 1_700_000_100)
    let boardAt = Date(timeIntervalSince1970: 1_700_000_200)
    let roster = RosterBodies.rows([("a", 100), ("b", 200), ("c", 300)])
    let board = BoardFixtures.snapshot(revision: 7, tasks: [BoardFixtures.task(id: "t1", status: "todo"), BoardFixtures.task(id: "t2", status: "done")])
    #expect(cache.cache.write(.roster, payload: roster, rows: 3, savedAt: rosterAt))
    #expect(cache.cache.write(.board, payload: board, rows: 2, savedAt: boardAt))
    let meta = cache.cache.meta()
    let rostered = try #require(meta.entry(.roster))
    let boarded = try #require(meta.entry(.board))
    #expect(rostered.rows == 3)
    #expect(boarded.rows == 2)
    #expect(rostered.savedAt == rosterAt)
    #expect(boarded.savedAt == boardAt)
    #expect(rostered.bytes == TempCache.size(of: cache.cache.fileURL(.roster)))
    #expect(boarded.bytes == TempCache.size(of: cache.cache.fileURL(.board)))
    #expect(meta.totalBytes == rostered.bytes + boarded.bytes)
    #expect(cache.cache.write(.roster, payload: roster, rows: 3) == true)
    #expect(cache.cache.meta().entry(.board)?.rows == 2)
  }
  @Test("clear removes every file and reports nothing cached") func clearRemovesEverything() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.roster, payload: RosterBodies.rows([("a", 100)]), rows: 1))
    #expect(cache.cache.write(.board, payload: BoardFixtures.snapshot(revision: 1, tasks: []), rows: 0))
    #expect(cache.cache.meta().isEmpty == false)
    let after = cache.cache.clear()
    #expect(after.isEmpty)
    #expect(after.totalBytes == 0)
    #expect(cache.cache.meta().isEmpty)
    #expect(FileManager.default.fileExists(atPath: cache.cache.fileURL(.roster).path) == false)
    #expect(FileManager.default.fileExists(atPath: cache.cache.fileURL(.board).path) == false)
    #expect(FileManager.default.fileExists(atPath: cache.cache.metaURL.path) == false)
  }
  @Test("a full answer replaces only the rows that changed") func rosterMergeKeepsUnchangedRows() {
    let cached = [RosterBodies.session("a", updatedAt: 100), RosterBodies.session("b", updatedAt: 200), RosterBodies.session("c", updatedAt: 300)]
    let incoming = [RosterBodies.session("a", updatedAt: 100), RosterBodies.session("b", updatedAt: 250), RosterBodies.session("c", updatedAt: 300), RosterBodies.session("d", updatedAt: 400)]
    let merged = RowMerge.merge(cached: cached, incoming: incoming)
    #expect(merged.changed == ["b"])
    #expect(merged.added == ["d"])
    #expect(merged.dropped.isEmpty)
    #expect(merged.rows.map(\.id) == ["a", "b", "c", "d"])
    #expect(merged.rows[0] == cached[0])
    #expect(merged.rows[2] == cached[2])
    #expect(merged.rows[1] == incoming[1])
    #expect(merged.isUnchanged == false)
  }
  @Test("an answer identical to the cache moves nothing at all") func identicalAnswerChangesNothing() {
    let cached = [RosterBodies.session("a", updatedAt: 100), RosterBodies.session("b", updatedAt: 200)]
    let merged = RowMerge.merge(cached: cached, incoming: cached)
    #expect(merged.isUnchanged)
    #expect(merged.rows.map(\.id) == ["a", "b"])
  }
  @Test("a row the host no longer carries leaves, whatever the cache says") func absentRowsAreDropped() {
    let cached = [RosterBodies.session("a", updatedAt: 100), RosterBodies.session("gone", updatedAt: 200)]
    let merged = RowMerge.merge(cached: cached, incoming: [RosterBodies.session("a", updatedAt: 100)])
    #expect(merged.rows.map(\.id) == ["a"])
    #expect(merged.dropped == ["gone"])
  }
  @Test("cards merge by id too, and only the changed card is replaced") func boardCardsMergeByID() throws {
    let cached = BoardSnapshot.parse(BoardFixtures.snapshotObject(revision: 4, tasks: [BoardFixtures.task(id: "t1", status: "todo"), BoardFixtures.task(id: "t2", status: "running")]))
    let incoming = BoardSnapshot.parse(BoardFixtures.snapshotObject(revision: 5, tasks: [BoardFixtures.task(id: "t1", status: "todo"), BoardFixtures.task(id: "t2", status: "done")]))
    let before = try #require(cached)
    let after = try #require(incoming)
    let merged = before.merging(after)
    #expect(merged.revision == 5)
    #expect(merged.tasks.map(\.id) == ["t1", "t2"])
    #expect(merged.tasks[0] == before.tasks[0])
    #expect(merged.tasks[1].status == "done")
  }
}
@Suite("launch cache, store side") @MainActor struct LaunchCacheStoreTests {
  @Test("the roster is painted from disk before any host answers") func rosterPaintsFromDisk() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let savedAt = Date(timeIntervalSince1970: 1_700_000_500)
    #expect(cache.cache.write(.roster, payload: RosterBodies.rows([("a", 100), ("b", 200)]), rows: 2, savedAt: savedAt))
    let store = StoreFixture.store(cache: cache.cache)
    #expect(store.link.isLive == false)
    #expect(store.hydrateRoster())
    #expect(store.sessions.map(\.id) == ["a", "b"])
    #expect(store.rosterIsCached)
  }
  @Test("an empty cache is nothing yet, not a cached roster") func emptyCacheIsNotCached() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let store = StoreFixture.store(cache: cache.cache)
    #expect(store.hydrateRoster() == false)
    #expect(store.sessions.isEmpty)
    #expect(store.rosterIsCached == false)
    #expect(cache.cache.write(.roster, payload: RosterBodies.rows([]), rows: 0))
    #expect(store.hydrateRoster() == false)
    #expect(store.rosterIsCached == false)
  }
  @Test("a live answer that matches the cache keeps the rows and drops the cached claim") func identicalLiveAnswerClearsTheClaim() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    let rows = [RosterBodies.session("a", updatedAt: 100), RosterBodies.session("b", updatedAt: 200)]
    #expect(cache.cache.write(.roster, payload: RosterBodies.rows([("a", 100), ("b", 200)]), rows: 2))
    let store = StoreFixture.store(cache: cache.cache)
    #expect(store.hydrateRoster())
    let painted = store.sessions
    store.adoptRoster(rows)
    #expect(store.rosterIsCached == false)
    #expect(store.sessions == painted)
  }
  @Test("a live answer is authoritative: it updates the changed row and drops the absent one") func liveAnswerWins() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.roster, payload: RosterBodies.rows([("a", 100), ("b", 200)]), rows: 2))
    let store = StoreFixture.store(cache: cache.cache)
    #expect(store.hydrateRoster())
    store.adoptRoster([RosterBodies.session("a", updatedAt: 900), RosterBodies.session("c", updatedAt: 950)])
    #expect(store.sessions.map(\.id) == ["a", "c"])
    #expect(store.sessions[0].updatedAt == 900)
    #expect(store.rosterIsCached == false)
  }
  @Test("clearing the cache empties a cached roster and leaves a live one alone") func clearingDropsOnlyCachedRows() throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.roster, payload: RosterBodies.rows([("a", 100)]), rows: 1))
    let store = StoreFixture.store(cache: cache.cache)
    #expect(store.hydrateRoster())
    store.forgetCachedRoster()
    #expect(store.sessions.isEmpty)
    #expect(store.rosterIsCached == false)
    store.adoptRoster([RosterBodies.session("live", updatedAt: 10)])
    store.forgetCachedRoster()
    #expect(store.sessions.map(\.id) == ["live"])
  }
  @Test("a cached board older than the live ledger never outranks it") func cachedBoardLosesToTheLedger() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.board, payload: BoardFixtures.snapshot(revision: 5, tasks: [BoardFixtures.task(id: "t1", status: "todo")]), rows: 1))
    let fake = FakeBoardTransport(snapshots: [.body(BoardFixtures.snapshot(revision: 6, tasks: [BoardFixtures.task(id: "t1", status: "done"), BoardFixtures.task(id: "t2", status: "todo")]))])
    let store = BoardStore(transport: fake, launchCache: cache.cache)
    #expect(await store.hydrateFromCache())
    #expect(store.revision == 5)
    #expect(store.snapshotIsCached)
    #expect(store.snapshot?.tasks.map(\.id) == ["t1"])
    await store.load()
    #expect(store.revision == 6)
    #expect(store.snapshotIsCached == false)
    #expect(store.snapshot?.tasks.map(\.status) == ["done", "todo"])
    await store.flushBoardWrites()
    let rewritten = try #require(cache.cache.payload(.board))
    #expect(rewritten["snapshot"]?["revision"]?.intValue == 6)
    #expect(cache.cache.meta().entry(.board)?.rows == 2)
  }
  @Test("a stale live answer does not overwrite the cached board") func staleLiveAnswerKeepsTheCache() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.board, payload: BoardFixtures.snapshot(revision: 9, tasks: [BoardFixtures.task(id: "t1", status: "done")]), rows: 1))
    let fake = FakeBoardTransport(snapshots: [.body(BoardFixtures.snapshot(revision: 8, tasks: [BoardFixtures.task(id: "t1", status: "todo")]))])
    let store = BoardStore(transport: fake, launchCache: cache.cache)
    #expect(await store.hydrateFromCache())
    await store.load()
    #expect(store.revision == 9)
    #expect(store.snapshot?.tasks.map(\.status) == ["done"])
    #expect(store.snapshotIsCached)
    await store.flushBoardWrites()
    #expect(cache.cache.payload(.board)?["snapshot"]?["revision"]?.intValue == 9)
  }
  @Test("clearing the cache leaves a live board alone") func clearingDropsOnlyACachedBoard() async throws {
    let cache = try TempCache()
    defer { cache.destroy() }
    #expect(cache.cache.write(.board, payload: BoardFixtures.snapshot(revision: 2, tasks: [BoardFixtures.task(id: "t1", status: "todo")]), rows: 1))
    let fake = FakeBoardTransport(snapshots: [.body(BoardFixtures.snapshot(revision: 3, tasks: [BoardFixtures.task(id: "t1", status: "todo")]))])
    let store = BoardStore(transport: fake, launchCache: cache.cache)
    #expect(await store.hydrateFromCache())
    store.forgetCachedSnapshot()
    #expect(store.snapshot == nil)
    #expect(store.snapshotIsCached == false)
    await store.load()
    store.forgetCachedSnapshot()
    #expect(store.revision == 3)
    #expect(store.snapshot?.tasks.map(\.id) == ["t1"])
  }
}
struct TempCache {
  let directory: URL
  let cache: LaunchCache
  init() throws {
    directory = FileManager.default.temporaryDirectory.appendingPathComponent("whale-launch-cache-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    cache = LaunchCache(directory: directory)
  }
  func destroy() { try? FileManager.default.removeItem(at: directory) }
  static func size(of url: URL) -> Int {
    let attributes = try? FileManager.default.attributesOfItem(atPath: url.path)
    return (attributes?[.size] as? Int) ?? -1
  }
}
enum RosterBodies {
  static func session(_ id: String, updatedAt: Double) -> RemoteSession { RemoteSession(id: id, title: "", updatedAt: updatedAt, agentRunning: false) }
  static func rows(_ rows: [(String, Double)]) -> JSONValue {
    .object([
      "sessions": .array(rows.map { id, updatedAt in.object(["id": .string(id), "updatedAt": .int(Int(updatedAt)), "agentRunning": .bool(false)])
      })
    ])
  }
}
enum StoreFixture {
  @MainActor
  static func store(cache: LaunchCache?) -> SessionStore { return makeTestStore(launchCache: cache) }
}
@Suite("launch cache, which host it belongs to") struct LaunchCacheOriginTests {
  @Test("the same name is the same host") func sameName() { #expect(LaunchCache.namesSameHost(url("wss://8957f5eb.dsh-market.com"), url("wss://8957f5eb.dsh-market.com"))) }
  @Test("the host is one host in any case") func hostCase() { #expect(LaunchCache.namesSameHost(url("wss://Host.DSH-Market.com"), url("wss://host.dsh-market.com"))) }
  @Test("a default port written out is the same port") func defaultPortWrittenOut() {
    #expect(LaunchCache.namesSameHost(url("wss://host"), url("wss://host:443")))
    #expect(LaunchCache.namesSameHost(url("ws://host"), url("ws://host:80")))
    #expect(LaunchCache.namesSameHost(url("https://host"), url("https://host:443")))
  }
  @Test("the origin a phone reaches over loopback keeps its copy") func loopback() { #expect(LaunchCache.namesSameHost(url("ws://127.0.0.1:19395"), url("ws://127.0.0.1:19395"))) }
  @Test("another port, scheme or name is another host") func anotherHost() {
    #expect(LaunchCache.namesSameHost(url("wss://host"), url("wss://host:444")) == false)
    #expect(LaunchCache.namesSameHost(url("ws://host"), url("wss://host")) == false)
    #expect(LaunchCache.namesSameHost(url("wss://one"), url("wss://two")) == false)
    #expect(LaunchCache.namesSameHost(url("http://host"), url("https://host")) == false)
    #expect(LaunchCache.namesSameHost(url("ws://127.0.0.1:19395"), url("ws://127.0.0.1:19396")) == false)
  }
  @Test("a name this build cannot read is never the same host") func unreadable() {
    #expect(LaunchCache.namesSameHost(url("host"), url("host")) == false)
    #expect(LaunchCache.namesSameHost(url("ftp://host"), url("ftp://host")) == false)
  }
  private func url(_ text: String) -> URL {
    guard let url = URL(string: text) else {
      Issue.record("not a URL: \(text)")
      return URL(string: "about:blank")!
    }
    return url
  }
}
