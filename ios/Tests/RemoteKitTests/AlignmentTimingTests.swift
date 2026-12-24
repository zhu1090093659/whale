import Foundation
import Testing
@testable import RemoteKit
@Suite("Alignment timing") struct AlignmentTimingTests {
  @Test("a reconnect logs its alignment start, the snapshot's fetch cost and its end, in that order") @MainActor func reconnectEdgeIsLogged() async throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent("whale-align-timing-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = EventLog(fileStem: "align-timing", documents: directory)
    let host = FakeSessionHost(count: 3, newestPage: 3, pageSize: 3)
    let store = SessionStore(client: BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: log), log: log, secrets: SecretStore(service: "dev.dsh.Whale.tests"), cache: nil, launchCache: nil, readTransport: host)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "connection was cut off"))
    await store.adoptLink(.live(paired: true))
    let lines = try String(contentsOf: log.fileURL, encoding: .utf8).split(separator: "\n").map(String.init)
    let start = try #require(lines.firstIndex { $0.contains(" SYNC aligning start (reconnect)") })
    let snapshot = try #require(lines.firstIndex { $0.contains(" SYNC snapshot(reconnect) -> ") })
    let aligned = try #require(lines.firstIndex { $0.contains(" SYNC aligned (reconnect) in ") })
    #expect(start < snapshot && snapshot < aligned)
    #expect(lines[snapshot].contains(") -> 3 rows, lastSeq=3, 1 turns in "))
    let fetch = try #require(milliseconds(after: " fetch=", in: lines[snapshot]))
    #expect(lines[snapshot].hasSuffix(" fetch=\(fetch)ms"))
    let duration = try #require(milliseconds(after: " in ", in: lines[aligned]))
    #expect(lines[aligned].hasSuffix(" in \(duration)ms"))
    for line in [lines[start], lines[snapshot], lines[aligned]] { print("ALIGN-LINE: \(line)") }
  }
}
private func milliseconds(after marker: String, in line: String) -> Int? {
  guard let range = line.range(of: marker) else { return nil }
  return Int(line[range.upperBound...].prefix { $0.isNumber })
}
