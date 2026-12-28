import Foundation

// Collapsed-by-default model for the closing message of a subagent-stopped notice.
public struct SubagentClosingPreview: Sendable, Equatable {
  public static let defaultPreviewLimit = 160
  public let rawText: String
  public let closingMessage: String
  public let previewText: String
  public let isTruncated: Bool
  public private(set) var isExpanded: Bool

  public init(text: String, previewLimit: Int = SubagentClosingPreview.defaultPreviewLimit) {
    self.rawText = text
    let closing = Self.closingMessage(in: text)
    self.closingMessage = closing
    let limit = max(16, previewLimit)
    self.previewText = Self.plainPreview(of: closing, limit: limit)
    self.isTruncated = Self.plainText(of: closing).count > limit || closing.contains("\n")
    self.isExpanded = false
  }

  public var hasToggleableContent: Bool { !closingMessage.isEmpty }

  public mutating func toggle() { isExpanded.toggle() }

  public static func closingMessage(in raw: String) -> String {
    let lines = raw.components(separatedBy: "\n")
    for (index, line) in lines.enumerated() {
      let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
      let lower = trimmed.lowercased()
      if lower == "its closing message:" || (trimmed.count <= 40 && lower.hasSuffix("closing message:")) {
        let rest = lines.dropFirst(index + 1).joined(separator: "\n")
          .trimmingCharacters(in: .whitespacesAndNewlines)
        if !rest.isEmpty { return rest }
      }
    }
    return raw.trimmingCharacters(in: .whitespacesAndNewlines)
  }

  public static func plainText(of text: String) -> String {
    var parts: [String] = []
    for rawLine in text.components(separatedBy: .newlines) {
      var line = rawLine.trimmingCharacters(in: .whitespaces)
      if line.hasPrefix("#") {
        while line.hasPrefix("#") { line.removeFirst() }
        line = line.trimmingCharacters(in: .whitespaces)
      }
      while line.hasPrefix(">") {
        line.removeFirst()
        line = line.trimmingCharacters(in: .whitespaces)
      }
      line = String(line.filter { $0 != "`" && $0 != "*" })
      if !line.isEmpty { parts.append(line) }
    }
    return parts.joined(separator: " ")
      .split(whereSeparator: { $0.isWhitespace })
      .joined(separator: " ")
  }

  public static func plainPreview(of text: String, limit: Int) -> String {
    let plain = plainText(of: text)
    guard plain.count > limit else { return plain }
    return String(plain.prefix(max(1, limit))) + "…"
  }
}
