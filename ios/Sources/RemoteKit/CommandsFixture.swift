#if DEBUG
import Foundation

public struct CommandsFixture: SessionCommandTransport {
  public static let sessionID = "session-commands-fixture"
  public let commandCount: Int
  public init(commandCount: Int) { self.commandCount = commandCount }
  public static func armedTransport(log: EventLog) -> (any SessionCommandTransport)? {
    let count = UserDefaults.standard.integer(forKey: "WhaleCommandsFixture")
    guard count > 0 else { return nil }
    log.write("AUTO", "commands fixture armed: \(count) command(s), 2 skill(s)")
    return CommandsFixture(commandCount: count)
  }
  public func sessionCommands(sessionID: String) async throws -> JSONValue {
    Self.catalog(sessionID: sessionID, commands: commandCount)
  }
  public func runSessionCommand(sessionID: String, line: String) async throws -> JSONValue {
    Self.answer(line: line, catalog: Self.catalog(sessionID: sessionID, commands: commandCount))
  }
  public static func catalog(
    sessionID: String = CommandsFixture.sessionID,
    commands: Int,
    skills: Int = 2
  ) -> JSONValue {
    let names = [
      ("compact", "/compact ", "Fold the conversation so far into one summary"),
      ("review", "/review ", "Read the working tree and report what changed"),
      ("plan", "/plan ", "Write a step-by-step plan before touching anything"),
      ("test", "/test ", "Run the suite that covers the file just edited"),
      ("lint", "/lint ", "Check formatting and the repo's own rules"),
      ("explain", "/explain ", "Walk through the code that was just written"),
      ("fix", "/fix ", "Repair the failure in the last run"),
      ("docs", "/docs ", "Update the documents this change made stale"),
      ("bench", "/bench ", "Measure the path that was just optimised"),
      ("verify", "/verify ", "Prove the delivered behaviour against its brief"),
      ("ship", "/ship ", "Commit what is staged and open the pull request"),
      ("revert", "/revert ", "Undo the last change and say what it cost"),
    ]
    let skillNames = [
      ("adversarial-acceptance", "/adversarial-acceptance ", "Review the artefact before it leaves this machine"),
      ("handoff", "/handoff ", "Compress this session into a hand-off document"),
    ]
    func rows(_ pool: [(String, String, String)], _ count: Int, _ kind: String) -> [JSONValue] {
      pool.prefix(max(0, count)).map { name, line, description in
        .object([
          "name": .string(name), "description": .string(description), "kind": .string(kind), "line": .string(line),
        ])
      }
    }
    var items = rows(names, commands, "command")
    items.append(contentsOf: rows(skillNames, skills, "skill"))
    return .object(["sessionId": .string(sessionID), "items": .array(items)])
  }
  public static func answer(line: String, catalog: JSONValue) -> JSONValue {
    let first = line
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .split(separator: " ", maxSplits: 1)
      .first
      .map(String.init) ?? ""
    let name = first.hasPrefix("/") ? String(first.dropFirst()) : first
    let known = (catalog["items"]?.arrayValue ?? []).contains { $0["name"]?.stringValue == name }
    return .object(["matched": .bool(known)])
  }
}
#endif
