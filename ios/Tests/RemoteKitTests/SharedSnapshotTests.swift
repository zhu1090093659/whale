import Foundation
import Testing
@testable import RemoteKit
@Suite("shared snapshot") struct SharedSnapshotTests {
  @Test("the roster, the questions and the link — and nothing a prompt could be in") func mapping() throws {
    let written = Date(timeIntervalSince1970: 1_700_000_000)
    let roster = [RemoteSession(id: "s1", title: "Fix the login", updatedAt: 1_700_000_010_000, agentRunning: true, cwd: "/Users/zcl/code/whale"), RemoteSession(id: "s2", title: "", updatedAt: 0, agentRunning: false)]
    let questions = [QuestionRequest(sessionID: "s1", callID: "c9", state: "open", questions: [RemoteQuestion(id: "q1", question: "Which one?", header: "Pick"), RemoteQuestion(id: "q2", question: "And then?")])]
    let snapshot = SharedSnapshot(roster: roster, questions: questions, link: .live(paired: true), writtenAt: written)
    #expect(snapshot.version == SharedSnapshot.schemaVersion)
    #expect(snapshot.writtenAt == 1_700_000_000_000)
    #expect(snapshot.sessions.map(\.id) == ["s1", "s2"])
    #expect(snapshot.sessions[0].name == "Fix the login")
    #expect(snapshot.sessions[0].workspaceShort == "whale")
    #expect(snapshot.sessions[0].agentRunning)
    #expect(snapshot.sessions[0].updatedAt == 1_700_000_010_000)
    #expect(snapshot.sessions[1].name == Roster.label(for: roster[1], names: [:]))
    #expect(snapshot.sessions[1].workspaceShort == nil)
    #expect(snapshot.questions == [SharedSnapshot.PendingQuestion(key: "s1/c9", sessionID: "s1", header: "Pick", questionCount: 2)])
    #expect(snapshot.connection.state == .live)
  }
  @Test("an operator's rename is the name the snapshot carries") func renameWins() {
    let roster = [RemoteSession(id: "s1", title: "Host title", updatedAt: 0, agentRunning: false)]
    let snapshot = SharedSnapshot(roster: roster, questions: [], link: .idle, names: ["s1": "Mine"])
    #expect(snapshot.sessions[0].name == "Mine")
  }
  @Test("every link state maps to one a reader outside the process can act on") func linkMapping() {
    #expect(SharedSnapshot.Connection(link: .idle).state == .idle)
    #expect(SharedSnapshot.Connection(link: .connecting).state == .connecting)
    #expect(SharedSnapshot.Connection(link: .live(paired: true)).state == .live)
    #expect(SharedSnapshot.Connection(link: .live(paired: false)).state == .liveUnpaired)
    #expect(SharedSnapshot.Connection(link: .retrying(attempt: 6, delaySeconds: 14.4, reason: "timeout")).state == .retrying)
    #expect(SharedSnapshot.Connection(link: .failed("no route")).state == .failed)
    #expect(SharedSnapshot.Connection(link: .closed).state == .closed)
  }
  @Test("the encoded shape has no field content could hide in") func encodedShapeIsStateOnly() throws {
    let roster = [RemoteSession(id: "s1", title: "T", updatedAt: 1, agentRunning: false, cwd: "/Users/zcl/code/whale"), RemoteSession(id: "s2", title: "T2", updatedAt: 2, agentRunning: false)]
    let data = try SharedSnapshotStore.encoded(SharedSnapshot(roster: roster, questions: [], link: .idle))
    let root = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
    #expect(Set(root.keys) == ["connection", "questions", "sessions", "version", "writtenAt"])
    let sessions = try #require(root["sessions"] as? [[String: Any]])
    #expect(Set(sessions[0].keys) == ["agentRunning", "id", "name", "updatedAt", "workspaceShort"])
    #expect(Set(sessions[1].keys) == ["agentRunning", "id", "name", "updatedAt"])
  }
  @Test("a file survives the round trip through the container") func roundTrip() throws {
    let directory = try TempDirectory()
    defer { directory.destroy() }
    let store = SharedSnapshotStore(directory: directory.url)
    let snapshot = SharedSnapshot(roster: [RemoteSession(id: "s1", title: "T", updatedAt: 7, agentRunning: true)], questions: [], link: .live(paired: true))
    try store.write(snapshot)
    #expect(try store.read() == snapshot)
    #expect(store.fileURL?.lastPathComponent == SharedSnapshot.fileName)
  }
  @Test("nothing written yet reads as nothing, not as an empty roster") func absentIsNil() throws {
    let directory = try TempDirectory()
    defer { directory.destroy() }
    #expect(try SharedSnapshotStore(directory: directory.url).read() == nil)
  }
  @Test("a container that is not there is an error, never a fallback path") func containerUnavailable() {
    let store = SharedSnapshotStore(groupID: "group.dev.dsh.Whale.absent") { nil }
    let snapshot = SharedSnapshot(roster: [], questions: [], link: .idle)
    #expect(throws: SharedSnapshotStore.Failure.containerUnavailable("group.dev.dsh.Whale.absent")) { try store.write(snapshot) }
    #expect(throws: SharedSnapshotStore.Failure.containerUnavailable("group.dev.dsh.Whale.absent")) { try store.read() }
    #expect(store.fileURL == nil)
  }
  @Test("a write leaves the complete file and no staging file behind") func writesAreAtomic() throws {
    let directory = try TempDirectory()
    defer { directory.destroy() }
    let store = SharedSnapshotStore(directory: directory.url)
    let first = SharedSnapshot(roster: [RemoteSession(id: "s1", title: "First", updatedAt: 1, agentRunning: false)], questions: [], link: .idle)
    let second = SharedSnapshot(roster: [RemoteSession(id: "s2", title: "Second", updatedAt: 2, agentRunning: true)], questions: [], link: .live(paired: true))
    try store.write(first)
    try store.write(second)
    #expect(directory.entries == [SharedSnapshot.fileName])
    #expect(try store.read() == second)
  }
  @Test("the same state encodes to the same bytes, so an unchanged write can be skipped") func encodingIsDeterministic() throws {
    let sessions = [SharedSnapshot.Session(id: "s1", name: "T", workspaceShort: "w", agentRunning: false, updatedAt: 3)]
    let one = SharedSnapshot(writtenAt: 1_700_000_000_000, sessions: sessions, questions: [], connection: .init(state: .live))
    let two = SharedSnapshot(writtenAt: 1_700_000_000_000, sessions: sessions, questions: [], connection: .init(state: .live))
    #expect(try SharedSnapshotStore.encoded(one) == SharedSnapshotStore.encoded(two))
  }
  @Test("a file this build cannot read is reported, not read as empty") func unreadableFilesAreReported() throws {
    let directory = try TempDirectory()
    defer { directory.destroy() }
    let store = SharedSnapshotStore(directory: directory.url)
    let file = try #require(store.fileURL)
    try Data("{ this is not the snapshot".utf8).write(to: file)
    #expect {
      try store.read()
    } throws: { error in
      guard case SharedSnapshotStore.Failure.decodeFailed = error else { return false }
      return true
    }
    let newer = SharedSnapshot(roster: [], questions: [], link: .idle)
    var object = try #require(try JSONSerialization.jsonObject(with: JSONEncoder().encode(newer)) as? [String: Any])
    object["version"] = SharedSnapshot.schemaVersion + 1
    try JSONSerialization.data(withJSONObject: object).write(to: file)
    #expect(throws: SharedSnapshotStore.Failure.unsupportedVersion(found: SharedSnapshot.schemaVersion + 1, expected: SharedSnapshot.schemaVersion)) { try store.read() }
  }
  @Test("the group identity is the one the entitlements declare") func groupIdentity() { #expect(SharedSnapshot.appGroupID == "group.dev.dsh.Whale") }
}
private struct TempDirectory {
  let url: URL
  init() throws {
    url = FileManager.default.temporaryDirectory.appendingPathComponent("whale-snapshot-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
  }
  func destroy() { try? FileManager.default.removeItem(at: url) }
  var entries: [String] { ((try? FileManager.default.contentsOfDirectory(atPath: url.path)) ?? []).sorted() }
}
