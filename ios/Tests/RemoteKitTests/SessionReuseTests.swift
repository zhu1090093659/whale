import Foundation
import Testing
@testable import RemoteKit
@Suite("Session reuse") struct SessionReuseTests {
  @Test("one session serves every reconnect attempt, not one per attempt") func sessionOutlivesRetries() async throws {
    let (log, directory) = try temporaryLog("session-reuse")
    defer { try? FileManager.default.removeItem(at: directory) }
    let built = Box(0)
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: try #require(URL(string: "ws://127.0.0.1:1"))),
      log: log,
      sessionFactory: {
        built.update { $0 += 1 }
        return BridgeClient.makeSession()
      }
    )
    let first = await client.sessionIdentity()
    await client.start()
    let turned = await waitUntil(timeout: 30) {
      transcript(log).filter { $0.contains(" LINK dial ") }.count >= 2
    }
    await client.stop()
    #expect(turned, "the loop never dialled twice; transcript:\n\(transcript(log).joined(separator: "\n"))")
    #expect(built.value == 1, "one session was built per attempt (\(built.value) built)")
    #expect(await client.sessionIdentity() == first)
    #expect(transcript(log).contains { $0.contains(" LINK retry #1 in ") })
  }
  @Test("a forced reconnect and a stop both keep the session") func reconnectKeepsTheOneSession() async throws {
    let log = EventLog()
    let built = Box(0)
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: try #require(URL(string: "ws://127.0.0.1:1"))),
      log: log,
      sessionFactory: {
        built.update { $0 += 1 }
        return BridgeClient.makeSession()
      }
    )
    let first = await client.sessionIdentity()
    await client.reconnectNow(reason: "foreground")
    #expect(await client.sessionIdentity() == first)
    await client.stop()
    #expect(await client.sessionIdentity() == first)
    #expect(built.value == 1)
  }
}
private final class Box<Value: Sendable>: @unchecked Sendable {
  private let lock = NSLock()
  private var stored: Value
  init(_ value: Value) { stored = value }
  var value: Value {
    lock.lock()
    defer { lock.unlock() }
    return stored
  }
  func update(_ body: (inout Value) -> Void) {
    lock.lock()
    body(&stored)
    lock.unlock()
  }
}
private func waitUntil(timeout: TimeInterval = 20, _ condition: () -> Bool) async -> Bool {
  let deadline = Date().addingTimeInterval(timeout)
  while Date() < deadline {
    if condition() { return true }
    try? await Task.sleep(for: .milliseconds(20))
  }
  return condition()
}
private func temporaryLog(_ stem: String) throws -> (EventLog, URL) {
  let directory = FileManager.default.temporaryDirectory.appendingPathComponent("whale-session-reuse-\(UUID().uuidString)", isDirectory: true)
  try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
  return (EventLog(fileStem: stem, documents: directory), directory)
}
private func transcript(_ log: EventLog) -> [String] {
  (try? String(contentsOf: log.fileURL, encoding: .utf8))?.split(separator: "\n").map(String.init) ?? []
}
