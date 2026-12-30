import Foundation

public struct ToolCard: Codable, Sendable, Equatable {
  public enum Status: String, Codable, Sendable {
    case running, ok, failed
  }
  public var name: String
  public var summary: String
  public var notes: [String]
  public var blocks: [ToolBlock]
  public var status: Status
  public var filePath: String?
  public init(
    name: String,
    summary: String,
    notes: [String] = [],
    blocks: [ToolBlock] = [],
    status: Status = .ok
  ) { self.name = name; self.summary = summary; self.notes = notes; self.blocks = blocks; self.status = status }
  public var kind: ToolKind { ToolKind(toolName: name) }
  public var title: String { kind == .other ? name : kind.label }
}

public struct NumberedLine: Codable, Sendable, Equatable {
  public var number: Int
  public var text: String
  public init(number: Int, text: String) { self.number = number; self.text = text }
}

public struct CodeBlock: Codable, Sendable, Equatable {
  public var language: String?
  public var text: String
  public var lines: [NumberedLine]?
  public init(language: String?, text: String, lines: [NumberedLine]? = nil) {
    self.language = language; self.text = text; self.lines = lines
  }
}

public struct DiffHunk: Codable, Sendable, Equatable {
  public var path: String
  public var oldText: String?
  public var newText: String?
  public init(path: String, oldText: String?, newText: String?) {
    self.path = path; self.oldText = oldText; self.newText = newText
  }
}

public struct LinkItem: Codable, Sendable, Equatable {
  public var url: String
  public var title: String
  public var snippet: String?
  public init(url: String, title: String, snippet: String? = nil) {
    self.url = url; self.title = title; self.snippet = snippet
  }
}

public struct MatchLine: Codable, Sendable, Equatable {
  public var lineNumber: Int?
  public var text: String
  public init(lineNumber: Int?, text: String) { self.lineNumber = lineNumber; self.text = text }
}

public struct MatchGroup: Codable, Sendable, Equatable {
  public var path: String
  public var matches: [MatchLine]
  public init(path: String, matches: [MatchLine]) { self.path = path; self.matches = matches }
}

public struct KeyValue: Codable, Sendable, Equatable {
  public var key: String
  public var value: String
  public init(key: String, value: String) { self.key = key; self.value = value }
}

public struct ImageRef: Codable, Sendable, Equatable {
  public var path: String
  public var mediaType: String?
  public var bytes: Int?
  public var width: Int?
  public var height: Int?
  public init(path: String, mediaType: String? = nil, bytes: Int? = nil, width: Int? = nil, height: Int? = nil) {
    self.path = path; self.mediaType = mediaType; self.bytes = bytes; self.width = width; self.height = height
  }
}

public struct ToolCallLine: Codable, Sendable, Equatable {
  public let kind: ToolKind
  public let detail: String
  public init(kind: ToolKind, detail: String) { self.kind = kind; self.detail = detail }
}

public enum ToolBlock: Codable, Sendable, Equatable {
  case text(String)
  case code(CodeBlock)
  case diff([DiffHunk])
  case list(title: String?, items: [String])
  case links([LinkItem])
  case matches([MatchGroup])
  case keyValues([KeyValue])
  case image(ImageRef)
  case calls([ToolCallLine])
}
