import Foundation

public struct ToolCallInput: Sendable {
  public var name: String
  public var arguments: String
  public var result: String
  public var isError: Bool
  public var hasResult: Bool
  public var meta: JSONValue?
  private let cachedArgs: JSONValue?
  private let cachedArguments: String?
  public init(
    name: String,
    arguments: String,
    result: String = "",
    isError: Bool = false,
    hasResult: Bool = false,
    meta: JSONValue? = nil
  ) {
    self.name = name
    self.arguments = arguments
    self.result = result
    self.isError = isError
    self.hasResult = hasResult
    self.meta = meta
    self.cachedArgs = nil
    self.cachedArguments = nil
  }
  internal init(
    name: String,
    arguments: String,
    predecodedArgs: JSONValue?,
    result: String = "",
    isError: Bool = false,
    hasResult: Bool = false,
    meta: JSONValue? = nil
  ) {
    self.name = name
    self.arguments = arguments
    self.result = result
    self.isError = isError
    self.hasResult = hasResult
    self.meta = meta
    self.cachedArgs = predecodedArgs
    self.cachedArguments = arguments
  }
  public var args: JSONValue? {
    if let cachedArgs, cachedArguments == arguments {
      return cachedArgs
    }
    guard !arguments.isEmpty else { return nil }
    return JSONValue.parse(arguments)
  }
}

public struct ToolPresenter: Sendable {
  public typealias Body = @Sendable (ToolCallInput) -> ToolCard
  public let name: String
  public let present: Body
}

public enum ToolPresenters {
  public static func card(for input: ToolCallInput) -> ToolCard {
    let presenter = registry[input.name] ?? generic
    var card = presenter(input)
    if card.kind == .read || card.kind == .edit || card.kind == .write {
      if !card.blocks.contains(where: { if case .diff = $0 { return true }; return false }) {
        let args = input.args
        card.filePath = input.meta?.string("path") ?? args?.string("file_path") ?? args?.string("path")
        if card.filePath == nil, card.kind == .read { card.filePath = envelope(input.result)?.path }
      }
    }
    card.status = input.isError ? .failed : (input.hasResult ? .ok : .running)
    return card
  }
  public static var covered: [String] { registry.keys.sorted() }
  private static let registry: [String: ToolPresenter.Body] = [
    "bash": shell,
    "win_bash": shell,
    "bash_persistent": shell,
    "pwsh": shell,
    "pwsh_persistent": shell,
    "run_code": shell,
    "code_run": shell,
    "read": read,
    "read_image": readImage,
    "edit": edit,
    "apply_patch": edit,
    "write": write,
    "str_replace_editor": editor,
    "grep": grep,
    "glob": glob,
    "web_search": search,
    "advanced_search": search,
    "multi_search": search,
    "research": search,
    "ask_user_question": askUser,
    "todo_write": todos,
    "skill": skill,
    "subagent": subagent,
    "codex_image_generate": imageGeneration,
    "antigravity_image_generate": imageGeneration,
  ]

  // MARK: - Shell-family tools
  private static let shell: ToolPresenter.Body = { input in
    let args = input.args
    let command = args?.string("command") ?? args?.string("code") ?? args?.string("script") ?? ""
    let description = args?.string("description") ?? ""
    let program = input.name == "run_code" || input.name == "code_run"
    let calls = program ? innerCalls(in: command) : []
    let language = program ? "typescript" : (input.name.hasPrefix("pwsh") ? "powershell" : "bash")
    var blocks: [ToolBlock] = []
    if program {
      if !calls.isEmpty { blocks.append(.calls(calls)) }
    } else if !command.isEmpty {
      blocks.append(.code(CodeBlock(language: language, text: trimTrailingNewlines(command))))
    }
    if !input.result.isEmpty {
      let result = trimTrailingNewlines(input.result)
      blocks.append(program ? .text(result) : .code(CodeBlock(language: nil, text: result)))
    }
    return ToolCard(
      name: input.name,
      summary: {
        if !description.isEmpty { return description }
        if program && !calls.isEmpty {
          let labels = calls.prefix(3).map { $0.kind.label }.joined(separator: " · ")
          return calls.count > 3 ? "\(labels) +\(calls.count - 3)" : labels
        }
        return program ? "Runs code" : firstLine(command)
      }(),
      notes: exitNote(input.result),
      blocks: blocks
    )
  }

  // MARK: - Calls inside a program
  static let innerCallLimit = 12
  static func innerCalls(in code: String) -> [ToolCallLine] {
    guard !code.isEmpty else { return [] }
    return ByteScan.withBytes(code) { bytes in
      var calls: [ToolCallLine] = []
      var index = 0
      let count = bytes.count
      while index < count, calls.count < innerCallLimit {
        let b = bytes[index]
        if b == 0x22 || b == 0x27 || b == 0x60 || b == 0x2F {
          if let end = SourceScan.skipLiteral(bytes, at: index, end: count) {
            index = end
            continue
          }
        }
        if b == 0x74, let call = SourceScan.toolCall(bytes, at: index, end: count) {
          let kind = ToolKind(toolName: call.name)
          calls.append(ToolCallLine(
            kind: kind,
            detail: callDetail(name: call.name, kind: kind, bytes: bytes, range: call.arguments)
          ))
          index = call.end
          continue
        }
        index += 1
      }
      return calls
    }
  }
  private static func callDetail(
    name: String,
    kind: ToolKind,
    bytes: UnsafeBufferPointer<UInt8>,
    range: Range<Int>
  ) -> String {
    func string(_ key: StaticString) -> String? {
      let value = SourceScan.stringProperty(key, in: bytes, range: range)?
        .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      return value.isEmpty ? nil : firstLine(value, limit: 200)
    }
    if let description = string("description") { return description }
    let subject: String?
    switch kind {
    case .command: subject = string("command")
    case .read, .readImage, .edit, .write: subject = string("file_path") ?? string("path")
    case .search, .findFiles: subject = string("pattern")
    case .webSearch:
      subject = string("query") ?? SourceScan.firstArrayString("queries", in: bytes, range: range)
        .map { firstLine($0, limit: 200) }
    case .subagent: subject = string("agent_id")
    case .jobOutput: subject = string("job_id")
    case .todos: subject = SourceScan.arrayCount("todos", in: bytes, range: range).map { "\($0) items" }
    case .skill: subject = string("name")
    case .other: subject = name
    default: subject = nil
    }
    return subject ?? kind.label
  }

  // MARK: - File tools
  private static let read: ToolPresenter.Body = { input in
    let path = input.meta?.string("path") ?? input.args?.string("file_path") ?? envelope(input.result)?.path ?? ""
    let language = language(of: path)
    if let lines = input.meta?["lines"]?.arrayValue {
      let numbered = lines.compactMap { line -> NumberedLine? in
        guard let number = line["number"]?.intValue else { return nil }
        return NumberedLine(number: number, text: line["text"]?.stringValue ?? "")
      }
      let total = input.meta?["totalLines"]?.intValue
      var notes = ["\(numbered.count) lines"]
      if let total, total != numbered.count { notes.append("of \(total)") }
      return ToolCard(
        name: input.name,
        summary: shortPath(path),
        notes: notes,
        blocks: [.code(CodeBlock(language: language, text: numbered.map(\.text).joined(separator: "\n"), lines: numbered))]
      )
    }
    let content = envelope(input.result)?.content ?? input.result
    return ToolCard(
      name: input.name,
      summary: shortPath(path.isEmpty ? firstLine(content) : path),
      blocks: content.isEmpty ? [] : [.code(CodeBlock(language: language, text: trimTrailingNewlines(content)))]
    )
  }
  private static let readImage: ToolPresenter.Body = { input in
    let path = input.meta?.string("path") ?? input.args?.string("file_path") ?? envelope(input.result)?.path ?? ""
    let ref = ImageRef(
      path: path,
      mediaType: input.meta?.string("mediaType") ?? envelope(input.result)?.type,
      bytes: input.meta?.int("bytes") ?? input.meta?.int("size"),
      width: input.meta?.int("width"),
      height: input.meta?.int("height")
    )
    var notes: [String] = []
    if let width = ref.width, let height = ref.height { notes.append("\(width)x\(height)") }
    if let bytes = ref.bytes { notes.append(byteCount(bytes)) }
    return ToolCard(
      name: input.name,
      summary: shortPath(path),
      notes: notes,
      blocks: path.isEmpty ? textBlocks(input.result) : [.image(ref)]
    )
  }
  private static let edit: ToolPresenter.Body = { input in
    let path = input.meta?.string("path") ?? input.args?.string("file_path") ?? ""
    let hunks = diffHunks(input.meta)
    if !hunks.isEmpty {
      return ToolCard(
        name: input.name,
        summary: shortPath(path.isEmpty ? (hunks.first?.path ?? "") : path),
        notes: ["\(hunks.count) hunk" + (hunks.count == 1 ? "" : "s")],
        blocks: [.diff(hunks)]
      )
    }
    return ToolCard(name: input.name, summary: shortPath(path), blocks: textBlocks(input.result))
  }
  private static let write: ToolPresenter.Body = { input in
    let metaPath = input.meta?.string("path")
    let operation = input.meta?.string("operation")
    let hunks = diffHunks(input.meta)
    if !hunks.isEmpty {
      let path = metaPath ?? input.args?.string("file_path") ?? ""
      return ToolCard(
        name: input.name,
        summary: shortPath(path.isEmpty ? (hunks.first?.path ?? "") : path),
        notes: [operation ?? "\(hunks.count) hunk" + (hunks.count == 1 ? "" : "s")],
        blocks: [.diff(hunks)]
      )
    }
    let args = input.args
    let path = metaPath ?? args?.string("file_path") ?? ""
    if operation == "create", let content = args?.string("content"), !path.isEmpty {
      return ToolCard(name: input.name, summary: shortPath(path), notes: ["create"],
        blocks: [.diff([DiffHunk(path: path, oldText: nil, newText: content)])])
    }
    let size = args?.string("content")?.count ?? 0
    return ToolCard(
      name: input.name,
      summary: shortPath(path),
      notes: operation.map { [$0] } ?? (size > 0 ? ["\(size) chars"] : []),
      blocks: textBlocks(input.result)
    )
  }
  private static let editor: ToolPresenter.Body = { input in
    let args = input.args
    let command = args?.string("command") ?? ""
    let path = args?.string("file_path") ?? args?.string("path") ?? ""
    return ToolCard(
      name: input.name,
      summary: [command, shortPath(path)].filter { !$0.isEmpty }.joined(separator: " "),
      blocks: textBlocks(input.result)
    )
  }
  private static let grep: ToolPresenter.Body = { input in
    let pattern = input.args?.string("pattern") ?? ""
    let groups = matchGroups(input.meta)
    if !groups.isEmpty {
      let hits = groups.reduce(0) { $0 + $1.matches.count }
      return ToolCard(
        name: input.name,
        summary: pattern,
        notes: ["\(hits) match" + (hits == 1 ? "" : "es"), "\(groups.count) file" + (groups.count == 1 ? "" : "s")],
        blocks: [.matches(groups)]
      )
    }
    return ToolCard(name: input.name, summary: pattern, blocks: textBlocks(input.result))
  }
  private static let glob: ToolPresenter.Body = { input in
    let args = input.args
    let pattern = args?.string("pattern") ?? ""
    let scope = args?.string("path") ?? ""
    let paths = input.meta?["paths"]?.arrayValue?.compactMap(\.stringValue) ?? []
    if !paths.isEmpty {
      return ToolCard(
        name: input.name,
        summary: [pattern, shortPath(scope)].filter { !$0.isEmpty }.joined(separator: " in "),
        notes: ["\(paths.count) paths"],
        blocks: [.list(title: nil, items: paths)]
      )
    }
    return ToolCard(name: input.name, summary: pattern, blocks: textBlocks(input.result))
  }
  private static let search: ToolPresenter.Body = { input in
    let args = input.args
    let query = args?.string("query")
      ?? args?["queries"]?.arrayValue?.compactMap(\.stringValue).joined(separator: " · ")
      ?? ""
    let sources = input.meta?["sources"]?.arrayValue ?? []
    let links = sources.compactMap { source -> LinkItem? in
      guard let url = source["url"]?.stringValue, !url.isEmpty else { return nil }
      return LinkItem(
        url: url,
        title: source["title"]?.stringValue ?? url,
        snippet: source["snippet"]?.stringValue
      )
    }
    if !links.isEmpty {
      return ToolCard(
        name: input.name,
        summary: firstLine(query),
        notes: ["\(links.count) sources"],
        blocks: [.links(links)]
      )
    }
    return ToolCard(name: input.name, summary: firstLine(query), blocks: textBlocks(input.result))
  }

  // MARK: - Conversational tools
  private static let askUser: ToolPresenter.Body = { input in
    let questions = input.args?["questions"]?.arrayValue ?? []
    let answers = answersByID(input.result)
    var pairs: [KeyValue] = []
    var optionBlocks: [ToolBlock] = []
    for question in questions {
      let id = question["id"]?.stringValue ?? ""
      let answer = answers[id]
      let header = question["header"]?.stringValue
      let body = question["question"]?.stringValue ?? id
      let multiSelect = question["multiSelect"]?.boolValue ?? false
      pairs.append(KeyValue(
        key: header.map { "\($0): \(body)" } ?? body,
        value: answer.map { answerText($0, multiSelect: multiSelect) } ?? ""
      ))
      let labels = (question["options"]?.arrayValue ?? []).compactMap { $0["label"]?.stringValue }
      guard !labels.isEmpty else { continue }
      let marked = answer.map { markedLabels($0, multiSelect: multiSelect) } ?? []
      optionBlocks.append(.list(
        title: questions.count == 1 ? nil : (header ?? body),
        items: labels.map { marked.contains($0) ? "[x] \($0)" : $0 }
      ))
    }
    return ToolCard(
      name: input.name,
      summary: questions.count == 1 ? "1 question" : "\(questions.count) questions",
      blocks: pairs.isEmpty ? textBlocks(input.result) : [.keyValues(pairs)] + optionBlocks
    )
  }
  private static let todos: ToolPresenter.Body = { input in
    let todos = input.args?["todos"]?.arrayValue ?? []
    let items = todos.map { todo -> String in
      let mark = todo["status"]?.stringValue == "completed" ? "[x]" : "[ ]"
      return "\(mark) \(todo["content"]?.stringValue ?? "")"
    }
    return ToolCard(
      name: input.name,
      summary: "\(items.count) items",
      blocks: items.isEmpty ? textBlocks(input.result) : [.list(title: nil, items: items)]
    )
  }
  private static let skill: ToolPresenter.Body = { input in
    let name = input.args?.string("name") ?? ""
    let content = envelope(input.result)?.content ?? input.result
    return ToolCard(
      name: input.name,
      summary: name,
      blocks: content.isEmpty ? [] : [.code(CodeBlock(language: "markdown", text: trimTrailingNewlines(content)))]
    )
  }
  private static let subagent: ToolPresenter.Body = { input in
    let args = input.args
    let description = args?.string("description") ?? ""
    let prompt = args?.string("prompt") ?? ""
    return ToolCard(
      name: input.name,
      summary: description.isEmpty ? firstLine(prompt) : description,
      blocks: input.result.isEmpty ? [] : [.text(trimTrailingNewlines(input.result))]
    )
  }
  private static let imageGeneration: ToolPresenter.Body = { input in
    let prompt = input.args?.string("prompt") ?? ""
    let path = firstPath(in: input.result)
    var blocks: [ToolBlock] = []
    if let path { blocks.append(.image(ImageRef(path: path))) }
    if !input.result.isEmpty { blocks.append(.text(trimTrailingNewlines(input.result))) }
    return ToolCard(name: input.name, summary: firstLine(prompt), blocks: blocks)
  }

  // MARK: - The generic card
  private static let generic: ToolPresenter.Body = { input in
    let summary = argumentSummary(input.args)
    return ToolCard(
      name: input.name,
      summary: summary,
      blocks: textBlocks(input.result)
    )
  }

  // MARK: - Shared readers
  private static let summaryKeys = [
    "file_path", "path", "command", "pattern", "query", "url", "name",
    "description", "prompt", "text", "id", "code",
  ]
  private static func argumentSummary(_ args: JSONValue?) -> String {
    guard let args else { return "" }
    for key in summaryKeys {
      if let value = args[key]?.stringValue, !value.isEmpty { return firstLine(value) }
    }
    guard let keys = args.objectValue?.keys.sorted(), !keys.isEmpty else { return "" }
    return keys.count == 1 ? keys[0] : "\(keys.count) arguments"
  }
  private static func textBlocks(_ text: String) -> [ToolBlock] {
    let trimmed = trimTrailingNewlines(text)
    return trimmed.isEmpty ? [] : [.text(trimmed)]
  }
  private static func diffHunks(_ meta: JSONValue?) -> [DiffHunk] {
    let diffs = meta?["diffs"]?.arrayValue ?? []
    return diffs.compactMap { diff in
      guard let path = diff["path"]?.stringValue else { return nil }
      return DiffHunk(path: path, oldText: diff["oldText"]?.stringValue, newText: diff["newText"]?.stringValue)
    }
  }
  private static func matchGroups(_ meta: JSONValue?) -> [MatchGroup] {
    let files = meta?["files"]?.arrayValue ?? []
    return files.compactMap { file in
      guard let path = file["path"]?.stringValue else { return nil }
      let matches = (file["matches"]?.arrayValue ?? []).map { match in
        MatchLine(lineNumber: match["lineNumber"]?.intValue, text: match["line"]?.stringValue ?? "")
      }
      return MatchGroup(path: path, matches: matches)
    }
  }
  private struct Answer: Sendable {
    var selected: [String]
    var custom: String?
  }
  private static func answerText(_ answer: Answer, multiSelect: Bool) -> String {
    let custom = answer.custom.flatMap { $0.isEmpty ? nil : $0 }
    if multiSelect {
      return (answer.selected + [custom].compactMap { $0 }).joined(separator: ", ")
    }
    return custom ?? answer.selected.joined(separator: ", ")
  }
  private static func markedLabels(_ answer: Answer, multiSelect: Bool) -> Set<String> {
    if !multiSelect, let custom = answer.custom, !custom.isEmpty { return [] }
    return Set(answer.selected)
  }
  private static func answersByID(_ result: String) -> [String: Answer] {
    guard !result.isEmpty,
          let payload = JSONValue.parse(result),
          let answers = payload["answers"]?.arrayValue
    else { return [:] }
    var byID: [String: Answer] = [:]
    for answer in answers {
      guard let id = answer["id"]?.stringValue else { continue }
      byID[id] = Answer(
        selected: answer["selected"]?.arrayValue?.compactMap(\.stringValue) ?? [],
        custom: answer["custom"]?.stringValue
      )
    }
    return byID
  }
  static func envelope(_ text: String) -> (path: String, type: String, content: String)? {
    ByteScan.withBytes(text) { bytes -> (path: String, type: String, content: String)? in
      let offsets = ByteScan.envelopeOffsets(in: bytes)
      guard let open = offsets.contentOpen else { return nil }
      var start = 0
      var end = bytes.count
      if let close = offsets.contentClose, open + ByteScan.openContent.count <= close {
        start = open + ByteScan.openContent.count
        end = close
      }
      if start < end, ByteScan.isNewlineCharacter(bytes, at: start) { start += 1 }
      while end > start, ByteScan.isNewlineCharacter(bytes, at: end - 1) { end -= 1 }
      func field(_ open: Int?, _ close: Int?, _ tag: [UInt8]) -> String {
        guard let open, let close, open + tag.count <= close else { return "" }
        return ByteScan.text(bytes, (open + tag.count)..<close)
      }
      return (
        path: field(offsets.pathOpen, offsets.pathClose, ByteScan.openPath),
        type: field(offsets.typeOpen, offsets.typeClose, ByteScan.openType),
        content: ByteScan.text(bytes, start..<end)
      )
    }
  }
  private static func firstPath(in text: String) -> String? {
    if let path = envelope(text)?.path, !path.isEmpty { return path }
    for token in text.split(whereSeparator: { $0 == " " || $0 == "\n" || $0 == "(" || $0 == ")" }) {
      if token.hasPrefix("/") || token.hasPrefix("~") { return String(token) }
    }
    return nil
  }
  static func exitNote(_ result: String) -> [String] {
    ByteScan.withBytes(result) { bytes -> [String] in
      guard let start = ByteScan.lastIndex(of: ByteScan.exitCode, in: bytes) else { return [] }
      let tail = ByteScan.numberPrefix(after: start + ByteScan.exitCode.count, in: bytes)
      return tail.isEmpty ? [] : ["exit \(tail)"]
    }
  }
  static func firstLine(_ text: String, limit: Int = 120) -> String {
    let line: String = ByteScan.withBytes(text) { bytes in
      ByteScan.firstLineRange(in: bytes).map { ByteScan.text(bytes, $0) } ?? ""
    }
    let trimmed = line.trimmingCharacters(in: .whitespaces)
    let head = trimmed.prefix(limit)
    return head.endIndex == trimmed.endIndex ? trimmed : String(head) + "…"
  }
  private static func shortPath(_ path: String) -> String {
    guard path.count > 44 else { return path }
    return "…" + String(path.suffix(43))
  }
  private static func byteCount(_ bytes: Int) -> String {
    if bytes >= 1_048_576 { return String(format: "%.1f MB", Double(bytes) / 1_048_576) }
    if bytes >= 1024 { return String(format: "%.1f KB", Double(bytes) / 1024) }
    return "\(bytes) B"
  }
  private static func trimTrailingNewlines(_ text: String) -> String {
    var value = text
    while value.hasSuffix("\n") { value.removeLast() }
    return value
  }
  static func language(of path: String) -> String? {
    switch (path as NSString).pathExtension.lowercased() {
    case "swift": return "swift"
    case "ts", "tsx": return "typescript"
    case "js", "jsx", "mjs", "cjs": return "javascript"
    case "py": return "python"
    case "sh", "bash", "zsh": return "bash"
    case "json": return "json"
    case "yml", "yaml": return "yaml"
    case "toml": return "toml"
    case "md", "markdown": return "markdown"
    case "html", "htm": return "html"
    case "css": return "css"
    case "rs": return "rust"
    case "go": return "go"
    default: return nil
    }
  }
}

private enum ByteScan {
  static let openPath: [UInt8] = Array("<path>".utf8)
  static let closePath: [UInt8] = Array("</path>".utf8)
  static let openType: [UInt8] = Array("<type>".utf8)
  static let closeType: [UInt8] = Array("</type>".utf8)
  static let openContent: [UInt8] = Array("<content>".utf8)
  static let closeContent: [UInt8] = Array("</content>".utf8)
  static let exitCode: [UInt8] = Array("exit code: ".utf8)
  static let newline = UInt8(ascii: "\n")
  static let carriageReturn = UInt8(ascii: "\r")
  struct Offsets {
    var pathOpen: Int?
    var pathClose: Int?
    var typeOpen: Int?
    var typeClose: Int?
    var contentOpen: Int?
    var contentClose: Int?
  }
  static func withBytes<R>(_ text: String, _ body: (UnsafeBufferPointer<UInt8>) -> R) -> R {
    if let result = text.utf8.withContiguousStorageIfAvailable(body) { return result }
    let bytes = Array(text.utf8)
    return bytes.withUnsafeBufferPointer(body)
  }
  static func text(_ bytes: UnsafeBufferPointer<UInt8>, _ range: Range<Int>) -> String {
    String(decoding: UnsafeBufferPointer(rebasing: bytes[range]), as: UTF8.self)
  }
  static func match(_ bytes: UnsafeBufferPointer<UInt8>, _ at: Int, _ needle: [UInt8]) -> Bool {
    guard at >= 0, at + needle.count <= bytes.count,
          memcmp(bytes.baseAddress! + at, needle, needle.count) == 0
    else { return false }
    if at > 0, bytes[at - 1] >= 0x80, !startsCharacter(bytes, at: at) { return false }
    let end = at + needle.count
    if end < bytes.count, bytes[end] >= 0x80, !endsCharacter(bytes, at: end) { return false }
    return true
  }
  private static func startsCharacter(_ bytes: UnsafeBufferPointer<UInt8>, at offset: Int) -> Bool {
    let window = text(bytes, max(0, offset - 16)..<(offset + 1))
    return window.last.map { $0.unicodeScalars.count == 1 } ?? false
  }
  private static func endsCharacter(_ bytes: UnsafeBufferPointer<UInt8>, at offset: Int) -> Bool {
    let window = text(bytes, (offset - 1)..<min(bytes.count, offset + 15))
    return window.first.map { $0.unicodeScalars.count == 1 } ?? false
  }
  static func isNewlineCharacter(_ bytes: UnsafeBufferPointer<UInt8>, at offset: Int) -> Bool {
    guard offset >= 0, offset < bytes.count, bytes[offset] == newline else { return false }
    if offset > 0, bytes[offset - 1] == carriageReturn { return false }
    if offset > 0, bytes[offset - 1] >= 0x80, !startsCharacter(bytes, at: offset) { return false }
    if offset + 1 < bytes.count, bytes[offset + 1] >= 0x80, !endsCharacter(bytes, at: offset + 1) {
      return false
    }
    return true
  }
  static func envelopeOffsets(in bytes: UnsafeBufferPointer<UInt8>) -> Offsets {
    var offsets = Offsets()
    guard let base = bytes.baseAddress, bytes.count > 0 else { return offsets }
    let count = bytes.count
    var index = 0
    while index < count, let hit = memchr(base + index, Int32(UInt8(ascii: "<")), count - index) {
      let at = UnsafeRawPointer(hit) - UnsafeRawPointer(base)
      switch at + 1 < count ? base[at + 1] : 0 {
      case UInt8(ascii: "p"):
        if offsets.pathOpen == nil, match(bytes, at, openPath) { offsets.pathOpen = at }
      case UInt8(ascii: "t"):
        if offsets.typeOpen == nil, match(bytes, at, openType) { offsets.typeOpen = at }
      case UInt8(ascii: "c"):
        if offsets.contentOpen == nil, match(bytes, at, openContent) { offsets.contentOpen = at }
      case UInt8(ascii: "/"):
        switch at + 2 < count ? base[at + 2] : 0 {
        case UInt8(ascii: "p"):
          if offsets.pathClose == nil, match(bytes, at, closePath) { offsets.pathClose = at }
        case UInt8(ascii: "t"):
          if offsets.typeClose == nil, match(bytes, at, closeType) { offsets.typeClose = at }
        case UInt8(ascii: "c"):
          if match(bytes, at, closeContent) { offsets.contentClose = at }
        default:
          break
        }
      default:
        break
      }
      index = at + 1
    }
    return offsets
  }
  static func firstLineRange(in bytes: UnsafeBufferPointer<UInt8>) -> Range<Int>? {
    guard let base = bytes.baseAddress else { return nil }
    let count = bytes.count
    var start = 0
    var cursor = 0
    while cursor < count {
      guard let hit = memchr(base + cursor, Int32(newline), count - cursor) else { break }
      let at = UnsafeRawPointer(hit) - UnsafeRawPointer(base)
      if isNewlineCharacter(bytes, at: at) {
        if at > start { return start..<at }
        start = at + 1
      }
      cursor = at + 1
    }
    return start < count ? start..<count : nil
  }
  static func lastIndex(of needle: [UInt8], in bytes: UnsafeBufferPointer<UInt8>) -> Int? {
    let count = bytes.count
    let length = needle.count
    guard let base = bytes.baseAddress, length > 0, count >= length else { return nil }
    let first = needle[0]
    var index = count - length
    while index >= 0 {
      if base[index] == first, match(bytes, index, needle) { return index }
      index -= 1
    }
    return nil
  }
  static func numberPrefix(after offset: Int, in bytes: UnsafeBufferPointer<UInt8>) -> String {
    guard let base = bytes.baseAddress, offset <= bytes.count else { return "" }
    let count = bytes.count
    var end = offset
    while end < count {
      let byte = base[end]
      if byte == UInt8(ascii: "-") || (0x30...0x39).contains(byte) {
        end += 1
        continue
      }
      guard byte >= 0x80 else { break }
      let tail = text(bytes, offset..<count)
      return String(tail.prefix(while: { $0.isNumber || $0 == "-" }))
    }
    return text(bytes, offset..<end)
  }
}

private enum SourceScan {
  @inline(__always)
  static func isIdentifierByte(_ b: UInt8) -> Bool {
    (b >= 0x61 && b <= 0x7A) || (b >= 0x41 && b <= 0x5A) ||
    (b >= 0x30 && b <= 0x39) || b == 0x5F || b == 0x24 || b >= 0x80
  }
  @inline(__always)
  static func isDigitByte(_ b: UInt8) -> Bool {
    b >= 0x30 && b <= 0x39
  }
  @inline(__always)
  static func isWhitespaceByte(_ b: UInt8) -> Bool {
    b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D
  }
  static func skipLiteral(_ bytes: UnsafeBufferPointer<UInt8>, at index: Int, end: Int) -> Int? {
    let b = bytes[index]
    if b == 0x22 || b == 0x27 || b == 0x60 {
      var i = index + 1
      while i < end {
        let cur = bytes[i]
        if cur == 0x5C {
          i += 2
          continue
        }
        if cur == b { return i + 1 }
        i += 1
      }
      return end
    }
    guard b == 0x2F, index + 1 < end else { return nil }
    let next = bytes[index + 1]
    if next == 0x2F {
      var i = index + 2
      while i < end && bytes[i] != 0x0A { i += 1 }
      return i
    }
    if next == 0x2A {
      var i = index + 2
      while i + 1 < end {
        if bytes[i] == 0x2A && bytes[i + 1] == 0x2F { return i + 2 }
        i += 1
      }
      return end
    }
    return nil
  }
  static func toolCall(
    _ bytes: UnsafeBufferPointer<UInt8>,
    at index: Int,
    end: Int
  ) -> (name: String, arguments: Range<Int>, end: Int)? {
    guard index + 6 < end,
          bytes[index] == 0x74, bytes[index + 1] == 0x6F, bytes[index + 2] == 0x6F,
          bytes[index + 3] == 0x6C, bytes[index + 4] == 0x73, bytes[index + 5] == 0x2E
    else { return nil }
    if index > 0 {
      let prev = bytes[index - 1]
      if isIdentifierByte(prev) || prev == 0x2E { return nil }
    }
    var cursor = index + 6
    let nameStart = cursor
    while cursor < end && isIdentifierByte(bytes[cursor]) { cursor += 1 }
    guard cursor > nameStart, !isDigitByte(bytes[nameStart]) else { return nil }
    let name = ByteScan.text(bytes, nameStart..<cursor)
    while cursor < end && isWhitespaceByte(bytes[cursor]) { cursor += 1 }
    guard cursor < end && bytes[cursor] == 0x28 else { return nil }
    let open = cursor
    var depth = 0
    while cursor < end {
      let cur = bytes[cursor]
      if cur == 0x22 || cur == 0x27 || cur == 0x60 || cur == 0x2F {
        if let skip = skipLiteral(bytes, at: cursor, end: end) {
          cursor = skip
          continue
        }
      }
      if cur == 0x28 {
        depth += 1
      } else if cur == 0x29 {
        depth -= 1
        if depth == 0 { break }
      }
      cursor += 1
    }
    let close = cursor
    let callEnd = close < end ? close + 1 : end
    return (name, (open + 1)..<close, callEnd)
  }
  static func stringProperty(
    _ key: StaticString,
    in bytes: UnsafeBufferPointer<UInt8>,
    range: Range<Int>
  ) -> String? {
    guard let value = propertyValue(key, in: bytes, range: range) else { return nil }
    return stringLiteral(bytes, at: value, end: range.upperBound)
  }
  static func firstArrayString(
    _ key: StaticString,
    in bytes: UnsafeBufferPointer<UInt8>,
    range: Range<Int>
  ) -> String? {
    guard let value = propertyValue(key, in: bytes, range: range),
          bytes[value] == 0x5B else { return nil }
    var i = value + 1
    while i < range.upperBound && isWhitespaceByte(bytes[i]) { i += 1 }
    return stringLiteral(bytes, at: i, end: range.upperBound)
  }
  static func arrayCount(
    _ key: StaticString,
    in bytes: UnsafeBufferPointer<UInt8>,
    range: Range<Int>
  ) -> Int? {
    guard let value = propertyValue(key, in: bytes, range: range),
          bytes[value] == 0x5B else { return nil }
    var depth = 0
    var count = 0
    var pending = false
    var i = value
    let end = range.upperBound
    while i < end {
      let b = bytes[i]
      if b == 0x22 || b == 0x27 || b == 0x60 || b == 0x2F {
        if let skip = skipLiteral(bytes, at: i, end: end) {
          if depth == 1 { pending = true }
          i = skip
          continue
        }
      }
      switch b {
      case 0x5B, 0x7B, 0x28:
        if depth == 1 { pending = true }
        depth += 1
      case 0x5D, 0x7D, 0x29:
        depth -= 1
        if depth == 0 { return count + (pending ? 1 : 0) }
      case 0x2C:
        if depth == 1 && pending {
          count += 1
          pending = false
        }
      default:
        if depth == 1 && !isWhitespaceByte(b) { pending = true }
      }
      i += 1
    }
    return nil
  }
  @inline(__always)
  private static func matches(
    _ key: StaticString,
    in bytes: UnsafeBufferPointer<UInt8>,
    start: Int,
    length: Int
  ) -> Bool {
    key.withUTF8Buffer { target in
      guard length == target.count else { return false }
      for k in 0..<length {
        if bytes[start + k] != target[k] { return false }
      }
      return true
    }
  }
  private static func propertyValue(
    _ key: StaticString,
    in bytes: UnsafeBufferPointer<UInt8>,
    range: Range<Int>
  ) -> Int? {
    var depth = 0
    var i = range.lowerBound
    let end = range.upperBound
    while i < end {
      let b = bytes[i]
      if b == 0x22 || b == 0x27 || b == 0x60 || b == 0x2F {
        if let skip = skipLiteral(bytes, at: i, end: end) {
          if depth == 1, b != 0x2F, skip - i >= 2,
             matches(key, in: bytes, start: i + 1, length: skip - i - 2),
             let value = valueStart(after: skip, in: bytes, end: end) {
            return value
          }
          i = skip
          continue
        }
      }
      switch b {
      case 0x7B, 0x5B, 0x28:
        depth += 1
      case 0x7D, 0x5D, 0x29:
        depth -= 1
      default:
        if depth == 1, isIdentifierByte(b),
           i == range.lowerBound || !isIdentifierByte(bytes[i - 1]) {
          var j = i
          while j < end && isIdentifierByte(bytes[j]) { j += 1 }
          if matches(key, in: bytes, start: i, length: j - i),
             let value = valueStart(after: j, in: bytes, end: end) {
            return value
          }
          i = j
          continue
        }
      }
      i += 1
    }
    return nil
  }
  private static func valueStart(
    after index: Int,
    in bytes: UnsafeBufferPointer<UInt8>,
    end: Int
  ) -> Int? {
    var i = index
    while i < end && isWhitespaceByte(bytes[i]) { i += 1 }
    guard i < end && bytes[i] == 0x3A else { return nil }
    i += 1
    while i < end && isWhitespaceByte(bytes[i]) { i += 1 }
    return i < end ? i : nil
  }
  private static func stringLiteral(
    _ bytes: UnsafeBufferPointer<UInt8>,
    at index: Int,
    end: Int
  ) -> String? {
    guard index < end else { return nil }
    let quote = bytes[index]
    guard quote == 0x22 || quote == 0x27 || quote == 0x60 else { return nil }
    var i = index + 1
    let bodyStart = i
    var hasEscape = false
    while i < end && bytes[i] != quote {
      if bytes[i] == 0x5C && i + 1 < end {
        hasEscape = true
        i += 2
        continue
      }
      i += 1
    }
    if !hasEscape {
      return ByteScan.text(bytes, bodyStart..<i)
    }
    var out: [UInt8] = []
    out.reserveCapacity(i - bodyStart)
    var k = bodyStart
    while k < i {
      if bytes[k] == 0x5C && k + 1 < i {
        let next = bytes[k + 1]
        if next == 0x6E { out.append(0x0A) }
        else if next == 0x74 { out.append(0x09) }
        else { out.append(next) }
        k += 2
        continue
      }
      out.append(bytes[k])
      k += 1
    }
    return String(decoding: out, as: UTF8.self)
  }
}
