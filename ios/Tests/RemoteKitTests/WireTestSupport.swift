import Foundation
import Testing
@testable import RemoteKit
struct EmptyBaseline: SessionReadTransport {
  var hasMore: Bool?
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    hasMore.map { .object(["turns": .array([]), "lastSeq": .int(0), "hasMore": .bool($0)]) } ?? .object(["lastSeq": .int(0), "turns": .array([])])
  }
}
func scratchDefaults(_ prefix: String) -> UserDefaults {
  let name = "dev.dsh.Whale.\(prefix).tests." + UUID().uuidString
  let defaults = UserDefaults(suiteName: name)!
  defaults.removePersistentDomain(forName: name)
  return defaults
}
func decodeJSON(_ text: String) -> JSONValue { (try? JSONDecoder().decode(JSONValue.self, from: Data(text.utf8))) ?? .null }
func makeSession(_ id: String = "s1", title: String = "", updated: Double = 0, running: Bool = false, cwd: String? = nil, parent: String? = nil, origin: String? = nil, blank: Bool? = nil, archived: Bool? = nil) -> RemoteSession {
  RemoteSession(id: id, title: title, updatedAt: updated, agentRunning: running, cwd: cwd, parentSessionId: parent, origin: origin, blank: blank, archived: archived)
}
func question(session: String, call: String, state: String = "open", ask: String = "Which way?") -> JSONValue {
  .object(["sessionId": .string(session), "callId": .string(call), "state": .string(state), "questions": .array([.object(["id": .string("\(call)-q1"), "question": .string(ask), "options": .array([.object(["label": .string("left")]), .object(["label": .string("right")])])])])])
}
func approval(id: String, session: String, summary: String = "run the tests", tool: String = "bash", state: String? = nil) -> JSONValue {
  var payload: [String: JSONValue] = ["id": .string(id), "sessionId": .string(session), "summary": .string(summary), "toolName": .string(tool)]
  if let state { payload["state"] = .string(state) }
  return .object(payload)
}
@MainActor func deliver(_ store: SessionStore, seq: Int, _ topic: String, _ payload: JSONValue) { store.apply(seq: seq, topic: topic, payload: payload) }
func waitUntil(timeout: Double = 5, stepMs: Int = 5, _ condition: @Sendable () async -> Bool) async -> Bool {
  let deadline = Date().addingTimeInterval(timeout)
  while Date() < deadline {
    if await condition() { return true }
    try? await Task.sleep(for: .milliseconds(stepMs))
  }
  return await condition()
}
func withTempDir<T>(_ prefix: String = "whale", _ body: (URL) async throws -> T) async throws -> T {
  let dir = FileManager.default.temporaryDirectory.appendingPathComponent("\(prefix)-\(UUID().uuidString)", isDirectory: true)
  try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
  defer { try? FileManager.default.removeItem(at: dir) }
  return try await body(dir)
}
func logLines(_ log: EventLog) -> [String] { (try? String(contentsOf: log.fileURL, encoding: .utf8))?.split(separator: "\n").map(String.init) ?? [] }
func queryMap(_ url: URL?) -> [String: String] { Dictionary(uniqueKeysWithValues: (url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []).map { ($0.name, $0.value ?? "") }) }
func reqJSONObject(_ req: URLRequest?) throws -> [String: Any] {
  let body = try #require(req?.httpBody)
  return try #require(try JSONSerialization.jsonObject(with: body) as? [String: Any])
}
func remoteSource(_ path: String) throws -> String {
  try String(contentsOf: URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().appending(path: path), encoding: .utf8)
}
func commentFree(_ source: String) -> String {
  source.split(separator: "\n", omittingEmptySubsequences: false).filter { !$0.trimmingCharacters(in: .whitespaces).hasPrefix("//") }.joined(separator: "\n")
}
func callArguments(_ label: String, in source: String) -> [String] {
  let code = commentFree(source); var args: [String] = []; var s = code.startIndex
  while s < code.endIndex, let found = code.range(of: label, range: s..<code.endIndex) {
    var depth = 1, cur = found.upperBound, close = cur
    while cur < code.endIndex {
      if code[cur] == "(" { depth += 1 } else if code[cur] == ")" { depth -= 1; if depth == 0 { close = cur; break } }
      cur = code.index(after: cur)
    }
    args.append(String(code[found.upperBound..<close]).trimmingCharacters(in: .whitespacesAndNewlines))
    s = code.index(after: close)
  }
  return args
}
final class TestBox<Value: Sendable>: @unchecked Sendable {
  private let lock = NSLock()
  private var stored: Value
  init(_ value: Value) { stored = value }
  var value: Value { lock.withLock { stored } }
  func update(_ body: (inout Value) -> Void) { lock.withLock { body(&stored) } }
}
