import Foundation
import Testing
@testable import RemoteKit
@Suite("roster reads") @MainActor struct RosterReadTests {
  @Test("a failure earned on the old socket is withdrawn when the next one comes up") func oldSocketFailureIsWithdrawn() async {
    let store = DeltaStore.roster(cache: nil, wire: FailingRoster(failure: .timeout(method: "session.list")))
    await store.adoptLink(.live(paired: true))
    await store.refreshSessions()
    #expect(store.errorMessage == "session.list: The host didn't answer in time")
    await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "connection was cut off"))
    await store.adoptLink(.live(paired: true))
    #expect(store.errorMessage == nil)
  }
  @Test("a failure on the live socket stays until an answer replaces it") func liveSocketFailureStays() async {
    let store = DeltaStore.roster(cache: nil, wire: FailingRoster(failure: .timeout(method: "session.list")))
    await store.adoptLink(.live(paired: true))
    await store.refreshSessions()
    await store.adoptLink(.live(paired: true))
    #expect(store.errorMessage == "session.list: The host didn't answer in time")
  }
  @Test("two asks in one pass reach the host once") func oneListOneFrame() async {
    let wire = HeldRoster(answer: WireAnswer(payload: RosterBodies.rows([("a", 100)]), bytes: 1))
    let store = DeltaStore.roster(cache: nil, wire: wire)
    await store.adoptLink(.live(paired: true))
    let first = Task { await store.refreshSessions() }
    await wire.waitForFirstAsk()
    let second = Task { await store.refreshSessions() }
    await wire.letGo()
    await first.value
    await second.value
    #expect(await wire.askCount == 1)
    #expect(store.sessions.map(\.id) == ["a"])
  }
}
private struct FailingRoster: SessionListTransport {
  let failure: BridgeRequestFailure
  func sessionList(since: String?) async throws -> WireAnswer { throw failure }
}
private actor HeldRoster: SessionListTransport {
  private let answer: WireAnswer
  private var asks = 0
  private var askedWatchers: [CheckedContinuation<Void, Never>] = []
  private var heldReleases: [CheckedContinuation<Void, Never>] = []
  private var held = true
  init(answer: WireAnswer) { self.answer = answer }
  var askCount: Int { asks }
  func sessionList(since: String?) async throws -> WireAnswer {
    asks += 1
    let watchers = askedWatchers
    askedWatchers = []
    for watcher in watchers { watcher.resume() }
    if held {
      await withCheckedContinuation { heldReleases.append($0) }
    }
    return answer
  }
  func waitForFirstAsk() async {
    guard asks == 0 else { return }
    await withCheckedContinuation { askedWatchers.append($0) }
  }
  func letGo() {
    held = false
    let releases = heldReleases
    heldReleases = []
    for release in releases { release.resume() }
  }
}
