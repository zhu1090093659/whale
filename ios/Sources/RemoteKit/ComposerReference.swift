import Foundation

public struct FileReferenceCandidate: Sendable, Equatable, Identifiable {
  public enum Kind: String, Sendable, Equatable { case file, directory }
  public let path: String
  public let kind: Kind
  public init(path: String, kind: Kind) { self.path = path; self.kind = kind }
  public var id: String { kind.rawValue + ":" + path }
  public var name: String {
    let trimmed = path.replacingOccurrences(of: "\\", with: "/").trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    let last = trimmed.split(separator: "/").last.map(String.init)
    return (last?.isEmpty == false ? last : nil) ?? (path.isEmpty ? String(localized: "root") : path)
  }
  public var parentPath: String {
    let normalized = path.replacingOccurrences(of: "\\", with: "/")
    guard let slash = normalized.lastIndex(of: "/") else { return "" }
    let parent = String(normalized[normalized.startIndex..<slash])
    return parent.isEmpty ? "/" : parent
  }
  public static func parseList(_ payload: JSONValue) -> [FileReferenceCandidate] {
    var result: [FileReferenceCandidate] = []
    for row in payload.array("items") {
      guard result.count < 500 else { break }
      guard let path = row.nonEmpty("path"), path.count <= 4096 else { continue }
      let kind: Kind = row.string("kind") == "directory" ? .directory : .file
      result.append(FileReferenceCandidate(path: path, kind: kind))
    }
    return result
  }
}

public struct ActiveMentionToken: Sendable, Equatable {
  public let prefix: String
  public let query: String
  public let quoted: Bool
  public let tokenRange: NSRange
  public init(prefix: String, query: String, quoted: Bool, tokenRange: NSRange) {
    self.prefix = prefix; self.query = query; self.quoted = quoted; self.tokenRange = tokenRange
  }
}

public enum FileMentionGrammar {
  public static let maxQueryCharacters = 512

  // Mirrors host dsh-file-reference grammar.ts activeAtToken: UTF-16 cursor offsets, whitespace boundary, no email match.
  public static func activeToken(in text: String, cursorUTF16: Int) -> ActiveMentionToken? {
    let totalUTF16 = text.utf16.count
    let clamped = max(0, min(cursorUTF16, totalUTF16))
    let cursorIndex = text.indices.first(where: { $0.utf16Offset(in: text) >= clamped }) ?? text.endIndex
    let before = text[..<cursorIndex]
    if let quoteIndex = before.lastIndex(of: "\""), quoteIndex != before.startIndex {
      let atIndex = before.index(before: quoteIndex)
      if before[atIndex] == "@" {
        let boundaryOK = atIndex == before.startIndex || before[before.index(before: atIndex)].isWhitespace
        if boundaryOK {
          let queryStart = before.index(after: quoteIndex)
          let query = String(before[queryStart..<before.endIndex])
          let prefix = String(before[atIndex..<before.endIndex])
          if query.count <= maxQueryCharacters {
            return ActiveMentionToken(
              prefix: prefix, query: query, quoted: true,
              tokenRange: NSRange(location: atIndex.utf16Offset(in: text), length: prefix.utf16.count))
          }
        }
      }
    }
    var tokenStart = before.startIndex
    for index in before.indices where before[index].isWhitespace {
      tokenStart = before.index(after: index)
    }
    guard tokenStart != before.endIndex, before[tokenStart] == "@" else { return nil }
    let queryStart = before.index(after: tokenStart)
    let query = String(before[queryStart..<before.endIndex])
    guard query.count <= maxQueryCharacters else { return nil }
    let prefix = String(before[tokenStart..<before.endIndex])
    return ActiveMentionToken(
      prefix: prefix, query: query, quoted: false,
      tokenRange: NSRange(location: tokenStart.utf16Offset(in: text), length: prefix.utf16.count))
  }

  public static func isAbsolutePath(_ path: String) -> Bool {
    if path.hasPrefix("/") || path.hasPrefix("\\\\") { return true }
    let scalars = Array(path.unicodeScalars)
    guard scalars.count >= 3, scalars[0].properties.isAlphabetic, scalars[1] == ":" else { return false }
    return scalars[2] == "/" || scalars[2] == "\\"
  }

  // Mirrors host resolveWorkspacePath(cwd:path:).
  public static func resolveWorkspacePath(cwd: String?, path: String) -> String {
    if isAbsolutePath(path) { return path }
    guard let cwd, !cwd.isEmpty else { return path }
    let windowsStyle = isWindowsStyle(cwd) && cwd.contains("\\")
    let separator: Character = windowsStyle ? "\\" : "/"
    let base = String(cwd.dropLastWhileSeparator())
    var relative = Substring(path)
    while true {
      if relative.hasPrefix("./") || relative.hasPrefix(".\\") {
        relative = relative.dropFirst(2)
      } else if relative.first == "/" || relative.first == "\\" {
        relative = relative.dropFirst()
      } else {
        break
      }
    }
    let relativeText = windowsStyle ? String(relative).replacingOccurrences(of: "/", with: "\\") : String(relative)
    return base + String(separator) + relativeText
  }

  private static func isWindowsStyle(_ value: String) -> Bool {
    let scalars = Array(value.unicodeScalars)
    guard scalars.count >= 3, scalars[1] == ":" else { return value.hasPrefix("\\\\") }
    return scalars[2] == "/" || scalars[2] == "\\"
  }

  public static func formatPathMention(path: String, isDirectory: Bool, preserveQuote: Bool) -> String? {
    var value = path
    if isDirectory {
      while value.count > 1 && (value.hasSuffix("/") || value.hasSuffix("\\")) { value.removeLast() }
      value += "/"
    }
    for scalar in value.unicodeScalars {
      let v = scalar.value
      if v <= 0x1F || (v >= 0x7F && v <= 0x9F) || scalar == "\"" { return nil }
    }
    let needsQuote = preserveQuote || value.contains(where: { $0.isWhitespace })
    if !needsQuote { return "@" + value }
    return isDirectory ? "@\"" + value : "@\"" + value + "\""
  }

  public static func formatMention(candidate: FileReferenceCandidate, preserveQuote: Bool) -> String? {
    formatPathMention(path: candidate.path, isDirectory: candidate.kind == .directory, preserveQuote: preserveQuote)
  }

  // Replaces the active token with a relative directory prefix and keeps completion open.
  public static func drill(
    candidate: FileReferenceCandidate, in text: String, cursorUTF16: Int
  ) -> (text: String, cursorUTF16: Int)? {
    guard candidate.kind == .directory,
          let active = activeToken(in: text, cursorUTF16: cursorUTF16),
          let mention = formatMention(candidate: candidate, preserveQuote: active.quoted),
          let range = Range(active.tokenRange, in: text) else { return nil }
    var updated = text
    updated.replaceSubrange(range, with: mention)
    return (updated, active.tokenRange.location + mention.utf16.count)
  }

  // Settles a candidate as an absolute-path text mention (@/abs/path or @"/abs path").
  public static func insertAbsoluteMention(
    candidate: FileReferenceCandidate, workspaceRoot: String?, in text: String, cursorUTF16: Int
  ) -> (text: String, cursorUTF16: Int)? {
    guard let active = activeToken(in: text, cursorUTF16: cursorUTF16),
          let range = Range(active.tokenRange, in: text) else { return nil }
    let absolute = resolveWorkspacePath(cwd: workspaceRoot, path: candidate.path)
    let cleanPath = absolute.count > 1 ? String(absolute.dropLastWhileSeparator()) : absolute
    guard let mention = formatPathMention(path: cleanPath, isDirectory: false, preserveQuote: active.quoted) else { return nil }
    let afterToken = Range(NSRange(location: NSMaxRange(active.tokenRange), length: 0), in: text)?.lowerBound
    let suffixStartsWithSpace: Bool = {
      guard let afterToken, afterToken != text.endIndex else { return false }
      return text[afterToken].isWhitespace
    }()
    let inserted = suffixStartsWithSpace ? mention : mention + " "
    var updated = text
    updated.replaceSubrange(range, with: inserted)
    return (updated, active.tokenRange.location + inserted.utf16.count)
  }
}

private extension String {
  func dropLastWhileSeparator() -> Substring {
    var view = Substring(self)
    while let last = view.last, last == "/" || last == "\\" { view.removeLast() }
    return view
  }
}
