import Foundation
import Testing
@testable import RemoteKit
@Suite("live interrupt requests") struct LiveInterruptTests {
  private func temporaryDirectory() throws -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent("whale-live-interrupt-" + UUID().uuidString)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
  }
  private actor Recorder {
    private(set) var requests: [LiveInterruptRequest] = []
    private(set) var directoryWasEmpty: [Bool] = []
    func record(_ request: LiveInterruptRequest, directoryWasEmpty empty: Bool) {
      requests.append(request)
      directoryWasEmpty.append(empty)
    }
  }
  private func request(sessionID: String = "s1", age: TimeInterval = 0, now: Date = .now)
    -> LiveInterruptRequest
  { LiveInterruptRequest(sessionID: sessionID, requestedAt: (now.timeIntervalSince1970 - age) * 1000) }
  private func entries(_ store: LiveInterruptStore) -> [String] {
    guard let directory = store.directoryURL else { return [] }
    let names = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
    return names.sorted()
  }
  @Test("the published names and numbers the two sides of the hand-over share") func schemaConstants() {
    #expect(LiveInterruptRequest.schemaVersion == 1)
    #expect(LiveInterruptRequest.directoryName == "live-interrupts")
    #expect(LiveInterruptRequest.fileNameSuffix == ".json")
    #expect(LiveInterruptRequest.maximumAge == 90)
    #expect(request().version == 1)
  }
  @Test("the bytes: version 1, sorted keys, and slashes left alone") func encodedBytes() throws {
    let encoded = try LiveInterruptStore.encoded(LiveInterruptRequest(sessionID: "s/1", requestedAt: 1_700_000_000_000))
    let json = String(decoding: encoded, as: UTF8.self)
    #expect(json == #"{"requestedAt":1700000000000,"sessionID":"s/1","version":1}"#)
    #expect(!json.contains(#"s\/1"#))
  }
  @Test("a write lands one file in the directory, and the app reads the same request back") func writeThenRead() throws {
    let store = LiveInterruptStore(directory: try temporaryDirectory())
    let id = try store.write(sessionID: "session-a", at: 1_700_000_000_000)
    #expect(entries(store) == [id + LiveInterruptRequest.fileNameSuffix])
    #expect(store.fileURL(requestID: id)?.lastPathComponent == id + ".json")
    let read = try #require(try store.read(requestID: id))
    #expect(read.sessionID == "session-a")
    #expect(read.requestedAt == 1_700_000_000_000)
    #expect(read.version == 1)
  }
  @Test("a missing id is nil; another build's version is refused, not misread") func readRefusals() throws {
    let directory = try temporaryDirectory()
    let store = LiveInterruptStore(directory: directory)
    let missing = try store.read(requestID: "nope")
    #expect(missing == nil)
    try FileManager.default.createDirectory(at: try #require(store.directoryURL), withIntermediateDirectories: true)
    try Data(#"{"requestedAt":1,"sessionID":"s1","version":2}"#.utf8).write(to: try #require(store.fileURL(requestID: "newer")))
    #expect(throws: LiveInterruptStore.Failure.unsupportedVersion(found: 2, expected: 1)) { _ = try store.read(requestID: "newer") }
  }
  @Test("no container is an error, never a write somewhere private") func containerUnavailable() {
    let store = LiveInterruptStore(groupID: "group.nowhere", container: { nil })
    #expect(store.directoryURL == nil)
    #expect(throws: LiveInterruptStore.Failure.containerUnavailable("group.nowhere")) { _ = try store.write(sessionID: "s1") }
  }
  @Test("a request is fresh up to exactly ninety seconds, and stale one tick after") func expiryBoundary() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let exactly = request(age: LiveInterruptRequest.maximumAge, now: now)
    let past = request(age: LiveInterruptRequest.maximumAge + 0.001, now: now)
    #expect(LiveInterruptStore.isExpired(exactly, now: now) == false)
    #expect(LiveInterruptStore.isExpired(past, now: now))
    #expect(LiveInterruptStore.isExpired(request(age: 0, now: now), now: now) == false)
  }
  @Test("nothing was ever written: the drain is empty and does not throw") func drainOfNothing() async throws {
    let store = LiveInterruptStore(directory: try temporaryDirectory())
    let recorder = Recorder()
    let report = try await store.drain { request in
      await recorder.record(request, directoryWasEmpty: false)
    }
    #expect(report == LiveInterruptDrainReport())
    #expect(report.isEmpty)
    #expect(await recorder.requests.isEmpty)
  }
  @Test("the drain acts on the fresh request and drops the expired one without acting") func drainSkipsExpired() async throws {
    let store = LiveInterruptStore(directory: try temporaryDirectory())
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let freshID = try store.write(sessionID: "fresh", at: (now.timeIntervalSince1970 - 1) * 1000)
    let staleAge: TimeInterval = LiveInterruptRequest.maximumAge + 5
    try store.write(sessionID: "stale", at: (now.timeIntervalSince1970 - staleAge) * 1000)
    let recorder = Recorder()
    let report = try await store.drain(now: now) { request in
      await recorder.record(request, directoryWasEmpty: false)
    }
    #expect(report.interrupted.map(\.sessionID) == ["fresh"])
    #expect(report.expired == 1)
    #expect(report.unreadable == 0)
    #expect(await recorder.requests.map(\.sessionID) == ["fresh"])
    let consumed = try store.read(requestID: freshID)
    #expect(consumed == nil)
    #expect(entries(store).isEmpty)
    let second = try await store.drain(now: now) { request in
      await recorder.record(request, directoryWasEmpty: false)
    }
    #expect(second.isEmpty)
    #expect(await recorder.requests.count == 1)
  }
  @Test("a file nothing can read is dropped rather than left to jam the queue") func drainDropsUnreadable() async throws {
    let store = LiveInterruptStore(directory: try temporaryDirectory())
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    try store.write(sessionID: "real", at: (now.timeIntervalSince1970 - 1) * 1000)
    try Data("{ not a request".utf8).write(to: try #require(store.directoryURL).appendingPathComponent("broken.json"))
    let recorder = Recorder()
    let report = try await store.drain(now: now) { request in
      await recorder.record(request, directoryWasEmpty: false)
    }
    #expect(report.interrupted.map(\.sessionID) == ["real"])
    #expect(report.unreadable == 1)
    #expect(entries(store).isEmpty)
  }
  @Test("oldest first: two presses are delivered in the order they happened") func drainOrdersByRequestedAt() async throws {
    let store = LiveInterruptStore(directory: try temporaryDirectory())
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    try store.write(sessionID: "second", at: (now.timeIntervalSince1970 - 2) * 1000)
    try store.write(sessionID: "first", at: (now.timeIntervalSince1970 - 20) * 1000)
    let recorder = Recorder()
    let report = try await store.drain(now: now) { request in
      await recorder.record(request, directoryWasEmpty: false)
    }
    #expect(report.interrupted.map(\.sessionID) == ["first", "second"])
    #expect(await recorder.requests.map(\.sessionID) == ["first", "second"])
  }
  @Test("the container is empty before any interrupt runs, so a re-entry cannot deliver twice") func drainDeletesBeforeActing() async throws {
    let store = LiveInterruptStore(directory: try temporaryDirectory())
    let directory = try #require(store.directoryURL)
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    try store.write(sessionID: "s1", at: (now.timeIntervalSince1970 - 1) * 1000)
    try store.write(sessionID: "s2", at: (now.timeIntervalSince1970 - 2) * 1000)
    let recorder = Recorder()
    _ = try await store.drain(now: now) { request in
      let remaining = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
      await recorder.record(request, directoryWasEmpty: remaining.isEmpty)
    }
    #expect(await recorder.directoryWasEmpty == [true, true])
  }
  private func attributes(name: String = "Fix the flaky test") -> SessionActivityAttributes { SessionActivityAttributes(sessionID: "session-a", sessionName: name, workspaceShort: "whale", startedAt: Date(timeIntervalSince1970: 1_700_000_000)) }
  private func state(phase: SessionActivityState.Phase = .running, runningCount: Int = 1, rows: [SessionActivityRow] = []) -> SessionActivityState { SessionActivityState(phase: phase, statusLine: "Working", asOf: Date(timeIntervalSince1970: 1_700_000_010), runningCount: runningCount, rows: rows) }
  private func row(_ name: String, phase: SessionActivityState.Phase = .running)
    -> SessionActivityRow
  { SessionActivityRow(name: name, status: "Working", phase: phase) }
  @Test("one running turn and nothing else: the button names this card's own session") func targetForTheOnlyTurn() throws {
    let target = try #require(SessionActivityInterrupt.target(attributes: attributes(), state: state(), isStale: false))
    #expect(target.sessionID == "session-a")
    #expect(target.sessionName == "Fix the flaky test")
    #expect(SessionActivityInterrupt.verb == "Interrupt")
    #expect(target.label == "Interrupt Fix the flaky test")
  }
  @Test("a single row of the bridge's own is still one subject") func targetWithOneBridgeRow() { #expect(SessionActivityInterrupt.target(attributes: attributes(), state: state(rows: [row("Only one")]), isStale: false) != nil) }
  @Test("two sessions running, or two rows drawn: no button, because the subject would be a guess") func noTargetWhenAmbiguous() {
    #expect(SessionActivityInterrupt.target(attributes: attributes(), state: state(runningCount: 2), isStale: false) == nil)
    #expect(SessionActivityInterrupt.target(attributes: attributes(), state: state(rows: [row("a"), row("b")]), isStale: false) == nil)
  }
  @Test("a card that is waiting, ended or stale offers nothing to stop") func noTargetWithoutARunningTurn() {
    #expect(SessionActivityInterrupt.target(attributes: attributes(), state: state(phase: .waitingForAnswer), isStale: false) == nil)
    #expect(SessionActivityInterrupt.target(attributes: attributes(), state: state(phase: .failed), isStale: false) == nil)
    #expect(SessionActivityInterrupt.target(attributes: attributes(), state: state(), isStale: true) == nil)
  }
  @Test("a label never ends on the verb alone when there is a name, and never on a blank") func labelCopies() {
    #expect(SessionActivityInterrupt.accessibilityLabel(name: "  Ship it  ") == "Interrupt Ship it")
    #expect(SessionActivityInterrupt.accessibilityLabel(name: "   ") == "Interrupt")
  }
  @Test("the row's numbers: the card's own 13pt step, and a 44pt target around a 32pt capsule") func metrics() {
    #expect(SessionActivityInterruptMetrics.verb == 13)
    #expect(SessionActivityInterruptMetrics.capsuleHeight == 32)
    #expect(SessionActivityInterruptMetrics.capsuleHeight + 2 * SessionActivityInterruptMetrics.hitSlop == 44)
  }
}
