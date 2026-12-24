import Foundation

public struct SlashCommandItem: Sendable, Equatable, Identifiable {
  public enum Kind: Sendable, Equatable {
    case command, skill
    case other(String)
    public init(raw: String) {
      switch raw {
      case "command": self = .command
      case "skill": self = .skill
      default: self = .other(raw)
      }
    }
    public var heading: String {
      switch self {
      case .command: return "Commands"
      case .skill: return "Skills"
      case .other(let raw): return raw
      }
    }
  }
  public let name: String
  public let description: String
  public let kind: Kind
  public let line: String
  public var id: String { "\(kind.heading)|\(name)" }
  public init(name: String, description: String, kind: Kind, line: String) {
    self.name = name; self.description = description; self.kind = kind; self.line = line
  }
}

public struct SlashCommandCatalog: Sendable, Equatable {
  public let sessionID: String
  public let items: [SlashCommandItem]
  public init(sessionID: String, items: [SlashCommandItem]) { self.sessionID = sessionID; self.items = items }
  public var commands: [SlashCommandItem] { items.filter { $0.kind == .command } }
  public var skills: [SlashCommandItem] { items.filter { $0.kind == .skill } }
  public var others: [SlashCommandItem] {
    items.filter { if case .other = $0.kind { return true } else { return false } }
  }
  public static func parse(_ payload: JSONValue, expecting sessionID: String) -> SlashCommandCatalog? {
    guard case .object(let body) = payload, let rows = body["items"]?.arrayValue else { return nil }
    if let answered = body["sessionId"]?.stringValue, answered != sessionID { return nil }
    var items: [SlashCommandItem] = []
    items.reserveCapacity(rows.count)
    for row in rows {
      guard case .object(let fields) = row,
            let name = fields["name"]?.stringValue, !name.isEmpty,
            let line = fields["line"]?.stringValue, !line.isEmpty
      else { continue }
      items.append(SlashCommandItem(
        name: name, description: fields["description"]?.stringValue ?? "",
        kind: SlashCommandItem.Kind(raw: fields["kind"]?.stringValue ?? ""), line: line
      ))
    }
    return SlashCommandCatalog(sessionID: sessionID, items: items)
  }
}

public enum SlashCommandLine {
  public static let prefix = "/"
  public static func isCandidate(_ draft: String) -> Bool {
    draft.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix(prefix)
  }
  public static func wireLine(_ draft: String) -> String { draft.trimmingCharacters(in: .whitespacesAndNewlines) }
}

public enum SessionCommandsRequest {
  public static func listPayload(sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID)]) }
  public static func commandPayload(sessionID: String, line: String) -> JSONValue {
    .object(["sessionId": .string(sessionID), "line": .string(line)])
  }
}
