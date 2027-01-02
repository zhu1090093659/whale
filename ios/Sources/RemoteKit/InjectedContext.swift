import Foundation

public struct InjectedContext: Equatable, Sendable {
  public enum Kind: String, Sendable, CaseIterable {
    case workspaceInstructions = "workspace-instructions"
    case runtimeContext = "runtime-context"
    case skillsCatalog = "skills-catalog"
    case skillContent = "skill-content"
    case toolList = "tool-list"
    case workingContext = "working-context"
    case compactionCheckpoint = "compact-checkpoint"
    case workingDirectory = "working-directory"
    case modelSelection = "model-selection"
    case repeatToolReminder = "repeat-tool-reminder"
    case planMode = "plan-mode"
    case systemReminder = "system-reminder"
    public var label: String {
      switch self {
      case .workspaceInstructions: return "Workspace instructions"
      case .runtimeContext: return "Runtime context"
      case .skillsCatalog: return "Skills"
      case .skillContent: return "Skill"
      case .toolList: return "Tools"
      case .workingContext: return "Working context"
      case .compactionCheckpoint: return "Checkpoint"
      case .workingDirectory: return "Working directory"
      case .modelSelection: return "Model change"
      case .repeatToolReminder: return "Repeated tool call"
      case .planMode: return "Plan mode"
      case .systemReminder: return "System reminder"
      }
    }
  }
  public let kind: Kind
  public let body: String
  public let skill: LoadedSkill?
  public struct LoadedSkill: Equatable, Sendable {
    public let name: String
    public let description: String
  }
  static let frameOpen = "<system-reminder>"
  static let frameClose = "</system-reminder>"
  static let escapedClose = "<\\/system-reminder>"
  static let skillOpen = "<skill_content"
  static let skillClose = "</skill_content>"
  static let instructionsOpen = "<skill_instructions>"
  static let instructionsClose = "</skill_instructions>"
  static let excerptLimit = 240
  public static func parse(_ text: String, sourceKind: String? = nil) -> InjectedContext? {
    let trimmed = trimmingWhitespace(text[...])
    guard !trimmed.isEmpty else { return nil }
    if let skill = loadedSkill(trimmed) { return skill }
    if let inner = frameBody(trimmed) {
      let body = unescaped(inner)
      let kind = classify(inner) ?? injectedKind(sourceKind) ?? .systemReminder
      return InjectedContext(kind: kind, body: body, skill: nil)
    }
    guard let kind = injectedKind(sourceKind) ?? classify(trimmed) else { return nil }
    return InjectedContext(kind: kind, body: unescaped(trimmed), skill: nil)
  }
  private static func injectedKind(_ sourceKind: String?) -> Kind? {
    guard let sourceKind else { return nil }
    return sourceKinds[sourceKind]
  }
  public var accessibilityIdentifier: String { "context-block-\(kind.rawValue)" }
  public var title: String { skill?.name ?? kind.label }
  public var summary: String {
    var characters = 0
    var lines = 1
    for character in body {
      characters += 1
      if character.isNewline { lines += 1 }
    }
    guard characters > 0 else { return "Empty" }
    let size = characters == 1 ? "1 character" : "\(characters) characters"
    return lines > 1 ? "\(size) · \(lines) lines" : size
  }
  static let sourceKinds: [String: Kind] = [
    "runtime-context": .runtimeContext, "agent-instructions": .workspaceInstructions, "skill-catalog": .skillsCatalog,
    "skill-invocation": .skillContent, "liangshen-tool-catalog": .toolList, "liangshen-working-context": .workingContext,
    "compact-checkpoint": .compactionCheckpoint, "working-directory": .workingDirectory,
    "model-selection": .modelSelection, "repeat-tool-reminder": .repeatToolReminder, "plan-mode": .planMode,
  ]
  private static func classify(_ body: Substring) -> Kind? {
    if body.hasPrefix("The following workspace instructions") { return .workspaceInstructions }
    if body.hasPrefix("Current runtime context.") { return .runtimeContext }
    if body.hasPrefix("A skill is a reusable set of task-specific instructions")
      || body.hasPrefix("The available skill catalog changed") { return .skillsCatalog }
    if body.hasPrefix("The following tools are available in this session") { return .toolList }
    if body.hasPrefix("[Working Context:") { return .workingContext }
    return nil
  }
  private static func unescaped(_ body: Substring) -> String {
    guard body.range(of: escapedClose) != nil else { return String(body) }
    var out = String()
    out.reserveCapacity(body.utf8.count)
    var rest = body[...]
    while let range = rest.range(of: escapedClose) {
      out.append(contentsOf: rest[rest.startIndex..<range.lowerBound])
      out += frameClose
      rest = rest[range.upperBound...]
    }
    out.append(contentsOf: rest)
    return out
  }
  private static func loadedSkill(_ text: Substring) -> InjectedContext? {
    guard let block = skillBlock(text) else { return nil }
    return InjectedContext(
      kind: .skillContent, body: unescaped(block.inner),
      skill: LoadedSkill(name: block.name, description: excerpt(of: block.inner))
    )
  }
  private static func skillBlock(_ text: Substring) -> (name: String, inner: Substring)? {
    guard text.hasPrefix(skillOpen), text.hasSuffix(skillClose),
          text.utf8.count > skillOpen.utf8.count + skillClose.utf8.count else { return nil }
    var rest = text.dropFirst(skillOpen.count)
    guard let boundary = rest.first, boundary == ">" || boundary.isWhitespace else { return nil }
    guard let openEnd = rest.firstIndex(of: ">") else { return nil }
    guard let name = nameAttribute(rest[rest.startIndex..<openEnd]) else { return nil }
    rest = rest[rest.index(after: openEnd)...]
    guard rest.hasSuffix(skillClose) else { return nil }
    return (name, trimmingWhitespace(rest.dropLast(skillClose.count)))
  }
  private static func frameBody(_ text: Substring) -> Substring? {
    guard text.hasPrefix(frameOpen), text.hasSuffix(frameClose),
          text.utf8.count >= frameOpen.utf8.count + frameClose.utf8.count else { return nil }
    return trimmingWhitespace(text.dropFirst(frameOpen.count).dropLast(frameClose.count))
  }
  public static func isInjected(_ text: String, sourceKind: String? = nil) -> Bool {
    if injectedKind(sourceKind) != nil {
      let trimmed = trimmingWhitespace(text[...])
      return !trimmed.isEmpty
    }
    guard startsLikeInjectedContext(text) else { return false }
    let trimmed = trimmingWhitespace(text[...])
    guard !trimmed.isEmpty else { return false }
    if skillBlock(trimmed) != nil { return true }
    if frameBody(trimmed) != nil { return true }
    return classify(trimmed) != nil
  }
  /// Every frame and prefix `isInjected` knows begins with `<`, `T`, `C`, `A` or `[`. The byte
  /// scan lets ActivityLayout skip the substring work for ordinary prose; a leading non-ASCII
  /// byte falls through so Unicode whitespace is trimmed exactly as `trimmingWhitespace` does.
  private static func startsLikeInjectedContext(_ text: String) -> Bool {
    for byte in text.utf8 {
      switch byte {
      case 0x20, 0x0A, 0x09, 0x0D: continue
      case 0x3C, 0x54, 0x43, 0x41, 0x5B: return true
      case 0x00...0x7F: return false
      default:
        // A non-ASCII character cannot start any known prefix; only Unicode whitespace can
        // precede one, so fall through to the full check exactly then.
        let rest = text.drop(while: { $0.isASCII && $0.isWhitespace })
        return rest.first?.isWhitespace ?? false
      }
    }
    return false
  }
  private static func nameAttribute(_ attributes: Substring) -> String? {
    guard let key = attributes.range(of: "name=\""),
          let close = attributes[key.upperBound...].firstIndex(of: "\"") else { return nil }
    let value = attributes[key.upperBound..<close]
    return value.isEmpty ? nil : String(value)
  }
  private static func excerpt(of body: Substring) -> String {
    let instructions: Substring
    if let open = body.range(of: instructionsOpen),
       let close = body.range(of: instructionsClose, options: .backwards),
       open.upperBound <= close.lowerBound {
      instructions = body[open.upperBound..<close.lowerBound]
    } else { instructions = body }
    var paragraph: [Substring] = []
    for raw in instructions.split(separator: "\n", omittingEmptySubsequences: false) {
      let line = trimmingWhitespace(raw)
      if line.isEmpty {
        if paragraph.isEmpty { continue }
        break
      }
      if paragraph.isEmpty, line.hasPrefix("#") { continue }
      paragraph.append(line)
    }
    let text = paragraph.reduce(into: "") { joined, line in
      if let last = joined.last, let first = line.first, last.isASCII, first.isASCII { joined.append(" ") }
      joined.append(contentsOf: line)
    }
    return clipped(text)
  }
  private static func clipped(_ text: String) -> String {
    guard text.count > excerptLimit else { return text }
    var cut = String(text.prefix(excerptLimit))
    if let space = cut.lastIndex(of: " ") {
      let keep = cut.distance(from: cut.startIndex, to: space)
      if keep > excerptLimit / 2 { cut = String(cut[cut.startIndex..<space]) }
    }
    return cut + "…"
  }
  private static func trimmingWhitespace(_ text: Substring) -> Substring {
    guard let first = text.firstIndex(where: { !$0.isWhitespace }) else {
      return text[text.startIndex..<text.startIndex]
    }
    let last = text.lastIndex(where: { !$0.isWhitespace }) ?? first
    return text[first..<text.index(after: last)]
  }
}

/// Parses the envelope rendered by `@deepseek-ai/dsh-im` for `source.kind == "im"` user rows:
/// an optional `<im-chat ... />` header line followed by one or more
/// `<im-message seq="..." from="..." time="..." [self="true"]>escaped body</im-message>` elements.
/// `dsh-im` escapes `&` and `<` in bodies and `& < > "` in attributes, so tag delimiters never appear inside values.
public struct IMMessageEnvelope: Equatable, Sendable {
  public struct Part: Equatable, Sendable {
    public let sender: String?
    public let time: String?
    public let isSelf: Bool
    public let body: String
  }

  public let parts: [Part]

  public init?(text: String) {
    var rest = text[...]
    var parsed: [Part] = []
    while let openRange = rest.range(of: "<im-message") {
      let afterName = rest[openRange.upperBound...]
      guard let boundary = afterName.first, boundary == ">" || boundary.isWhitespace else {
        rest = afterName
        continue
      }
      guard let tagEnd = afterName.firstIndex(of: ">") else { break }
      let attrs = rest[openRange.upperBound..<tagEnd]
      let bodyStart = rest.index(after: tagEnd)
      guard let closeRange = rest[bodyStart...].range(of: "</im-message>") else { break }
      parsed.append(Part(
        sender: Self.attribute("from", in: attrs).map(Self.unescape),
        time: Self.attribute("time", in: attrs),
        isSelf: Self.attribute("self", in: attrs) == "true",
        body: Self.unescape(String(rest[bodyStart..<closeRange.lowerBound]))
          .trimmingCharacters(in: .whitespacesAndNewlines)
      ))
      rest = rest[closeRange.upperBound...]
    }
    guard !parsed.isEmpty else { return nil }
    self.parts = parsed
  }

  /// Human chat input unless every parsed `<im-message>` is the bot's own (`self="true"`).
  /// Custom `delivery.content` without `<im-message>` tags still carries `source.kind == "im"` and counts as human.
  public static func isHumanUser(text: String) -> Bool {
    guard let envelope = IMMessageEnvelope(text: text) else { return true }
    return envelope.parts.contains { !$0.isSelf }
  }

  /// Clean message bodies for display without the routing envelope; falls back to raw text.
  public static func displayBody(text: String) -> String {
    guard let envelope = IMMessageEnvelope(text: text) else { return text }
    let bodies = envelope.parts.map(\.body).filter { !$0.isEmpty }
    return bodies.isEmpty ? text : bodies.joined(separator: "\n")
  }

  private static func attribute(_ name: String, in attributes: Substring) -> String? {
    var rest = attributes
    while true {
      while let first = rest.first, first.isWhitespace { rest = rest.dropFirst() }
      guard let eq = rest.firstIndex(of: "=") else { return nil }
      let key = rest[..<eq]
      guard !key.isEmpty, !key.contains(where: { $0.isWhitespace }) else { return nil }
      let afterEq = rest.index(after: eq)
      guard afterEq < rest.endIndex, rest[afterEq] == "\"" else { return nil }
      let valueStart = rest.index(after: afterEq)
      guard let closeQuote = rest[valueStart...].firstIndex(of: "\"") else { return nil }
      if key == name { return String(rest[valueStart..<closeQuote]) }
      rest = rest[rest.index(after: closeQuote)...]
    }
  }

  private static func unescape(_ value: String) -> String {
    guard value.contains("&") else { return value }
    return value
      .replacingOccurrences(of: "&lt;", with: "<")
      .replacingOccurrences(of: "&gt;", with: ">")
      .replacingOccurrences(of: "&quot;", with: "\"")
      .replacingOccurrences(of: "&amp;", with: "&")
  }
}
