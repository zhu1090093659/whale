import Foundation
import Testing
@testable import RemoteKit
@Suite("A page closes only its own session") @MainActor struct SessionCloseOwnershipTests {
  actor SnapshotHost: SessionReadTransport {
    private let holdsBaseline: Bool
    private var entered = false
    private var released = false
    private var onEnter: CheckedContinuation<Bool, Never>?
    private var onRelease: CheckedContinuation<Void, Never>?
    private var asked: [(method: String, sessionID: String)] = []
    init(holdsBaseline: Bool = false) { self.holdsBaseline = holdsBaseline }
    func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
      asked.append((method, payload["sessionId"]?.stringValue ?? ""))
      entered = true
      onEnter?.resume(returning: true)
      onEnter = nil
      if holdsBaseline { await holdUntilReleased() }
      return .object(["turns": .array([]), "lastSeq": .int(0), "hasMore": .bool(false)])
    }
    private func holdUntilReleased() async {
      if released { return }
      await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
        onRelease = continuation
      }
    }
    func waitUntilAsked(timeout: Duration = .seconds(5)) async -> Bool {
      if entered { return true }
      return await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
        onEnter = continuation
        Task { [timeout] in
          try? await Task.sleep(for: timeout)
          expireWaitingForRead()
        }
      }
    }
    private func expireWaitingForRead() {
      guard let continuation = onEnter else { return }
      onEnter = nil
      continuation.resume(returning: false)
    }
    func release() {
      released = true
      onRelease?.resume()
      onRelease = nil
    }
    func snapshotsAsked(for sessionID: String) -> Int {
      asked.filter { $0.method == ProtocolV1.Method.sessionSnapshot && $0.sessionID == sessionID }.count
    }
  }
  private func makeStore(host: SnapshotHost, log: EventLog = EventLog()) async -> SessionStore {
    let store = makeTestStore(log: log, readTransport: host)
    await store.adoptLink(.live(paired: true))
    return store
  }
  @Test("closing a session this store does not hold leaves the open one alone") func closeOfAnotherSessionKeepsTheOpenOne() async {
    let store = await makeStore(host: SnapshotHost())
    await store.open(sessionID: "A")
    #expect(store.selectedSessionID == "A")
    #expect(store.historyStatus == .ready)
    store.closeSession(sessionID: "B")
    #expect(store.selectedSessionID == "A")
    #expect(store.historyStatus == .ready)
  }
  @Test("closing the session this store holds empties it") func closeOfTheOpenSessionEmptiesIt() async {
    let store = await makeStore(host: SnapshotHost())
    await store.open(sessionID: "A")
    #expect(store.historyStatus == .ready)
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string("A"), "kind": .string("user-message"), "text": .string("a prompt")]))
    #expect(store.transcript.count == 1)
    store.closeSession(sessionID: "A")
    #expect(store.selectedSessionID == nil)
    #expect(store.transcript.isEmpty)
    #expect(store.historyStatus == .loading)
  }
  @Test("a baseline that lands after its page closed is still dropped") func lateBaselineIsDropped() async {
    let host = SnapshotHost(holdsBaseline: true)
    let store = await makeStore(host: host)
    let opening = Task { await store.open(sessionID: "A") }
    guard await host.waitUntilAsked() else {
      await host.release()
      await opening.value
      Issue.record("no session.snapshot was ever asked for: the store was not on a live link when open(sessionID:) ran, and loadSnapshot returns before it sends (SessionStore.swift:2433)")
      return
    }
    store.closeSession(sessionID: "A")
    await host.release()
    await opening.value
    #expect(await host.snapshotsAsked(for: "A") == 1)
    #expect(store.selectedSessionID == nil)
    #expect(store.transcript.isEmpty)
    #expect(store.historyStatus == .loading)
    #expect(store.emptyByDesign == false)
  }
}
