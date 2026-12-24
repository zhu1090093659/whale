import Foundation

public struct ProseBlock: Equatable, Sendable {
  public enum Kind: Equatable, Sendable {
    case proseRun
    case codeBlock
    case table
  }
  public let kind: Kind
  public let source: String
  public init(kind: Kind, source: String) {
    self.kind = kind
    self.source = source
  }
}

public enum ProseBlocks {
  public static func split(_ markdown: String) -> [ProseBlock] {
    guard !markdown.isEmpty else { return [] }
    let source = markdown.utf8.contains(0x0D)
      ? markdown.replacingOccurrences(of: "\r\n", with: "\n")
      : markdown
    if let result = source.utf8.withContiguousStorageIfAvailable({ splitBytes($0) }) {
      return result
    }
    let arr = Array(source.utf8)
    return arr.withUnsafeBufferPointer { splitBytes($0) }
  }
  private struct LineSpan {
    let start: Int
    let end: Int
  }
  private struct Fence {
    let byte: UInt8
    let length: Int
  }
  private static func splitBytes(_ bytes: UnsafeBufferPointer<UInt8>) -> [ProseBlock] {
    let count = bytes.count
    guard let base = bytes.baseAddress, count > 0 else { return [] }
    var lines: [LineSpan] = []
    lines.reserveCapacity(max(8, count / 40))
    var lineStart = 0
    for i in 0..<count {
      if base[i] == 0x0A {
        lines.append(LineSpan(start: lineStart, end: i))
        lineStart = i + 1
      }
    }
    lines.append(LineSpan(start: lineStart, end: count))
    var blocks: [ProseBlock] = []
    var proseFirst = -1
    var proseLast = -1
    @inline(__always)
    func sliceString(_ start: Int, _ end: Int) -> String {
      if start >= end { return "" }
      return String(decoding: UnsafeBufferPointer(start: base.advanced(by: start), count: end - start), as: UTF8.self)
    }
    func flushProse() {
      guard proseFirst >= 0 else { return }
      var first = proseFirst
      var last = proseLast
      while first <= last && isBlank(base, lines[first]) { first += 1 }
      while last >= first && isBlank(base, lines[last]) { last -= 1 }
      if first <= last {
        blocks.append(ProseBlock(kind: .proseRun, source: sliceString(lines[first].start, lines[last].end)))
      }
      proseFirst = -1
      proseLast = -1
    }
    var index = 0
    let lineCount = lines.count
    while index < lineCount {
      let line = lines[index]
      if let fence = openingFence(base, line) {
        flushProse()
        var endIdx = index + 1
        while endIdx < lineCount && !closes(base, lines[endIdx], fence) { endIdx += 1 }
        let last = min(endIdx, lineCount - 1)
        blocks.append(ProseBlock(kind: .codeBlock, source: sliceString(lines[index].start, lines[last].end)))
        index = last + 1
        continue
      }
      if index + 1 < lineCount,
         let columns = headerCells(base, line),
         delimiterCells(base, lines[index + 1]) == columns {
        flushProse()
        var endIdx = index + 2
        while endIdx < lineCount && !isBlank(base, lines[endIdx]) && !startsOtherBlock(base, lines[endIdx]) {
          endIdx += 1
        }
        blocks.append(ProseBlock(kind: .table, source: sliceString(lines[index].start, lines[endIdx - 1].end)))
        index = endIdx
        continue
      }
      if proseFirst < 0 { proseFirst = index }
      proseLast = index
      index += 1
    }
    flushProse()
    return blocks
  }
  @inline(__always)
  private static func isBlank(_ base: UnsafePointer<UInt8>, _ line: LineSpan) -> Bool {
    var i = line.start
    while i < line.end {
      let b = base[i]
      if b != 0x20 && b != 0x09 { return false }
      i += 1
    }
    return true
  }
  @inline(__always)
  private static func leadingSpaces(_ base: UnsafePointer<UInt8>, _ line: LineSpan) -> Int {
    var i = line.start
    while i < line.end && base[i] == 0x20 { i += 1 }
    return i - line.start
  }
  @inline(__always)
  private static func openingFence(_ base: UnsafePointer<UInt8>, _ line: LineSpan) -> Fence? {
    guard line.start < line.end else { return nil }
    let mark = base[line.start]
    guard mark == 0x60 || mark == 0x7E else { return nil } // ` or ~
    var i = line.start + 1
    while i < line.end && base[i] == mark { i += 1 }
    let length = i - line.start
    guard length >= 3 else { return nil }
    if mark == 0x60 {
      var j = i
      while j < line.end {
        if base[j] == 0x60 { return nil }
        j += 1
      }
    }
    return Fence(byte: mark, length: length)
  }
  @inline(__always)
  private static func closes(_ base: UnsafePointer<UInt8>, _ line: LineSpan, _ fence: Fence) -> Bool {
    let indent = leadingSpaces(base, line)
    guard indent <= 3 else { return false }
    var i = line.start + indent
    let start = i
    while i < line.end && base[i] == fence.byte { i += 1 }
    guard i - start >= fence.length else { return false }
    return isBlank(base, LineSpan(start: i, end: line.end))
  }
  @inline(__always)
  private static func startsOtherBlock(_ base: UnsafePointer<UInt8>, _ line: LineSpan) -> Bool {
    if openingFence(base, line) != nil { return true }
    let indent = leadingSpaces(base, line)
    guard indent <= 3 else { return false }
    let s = line.start + indent
    guard s < line.end else { return false }
    let first = base[s]
    if first == 0x3E || first == 0x23 { return true } // > or #
    return isListItem(base, start: s, end: line.end)
  }
  @inline(__always)
  private static func isListItem(_ base: UnsafePointer<UInt8>, start: Int, end: Int) -> Bool {
    let first = base[start]
    if first == 0x2D || first == 0x2A || first == 0x2B { // - * +
      let next = start + 1
      return next >= end || base[next] == 0x20 || base[next] == 0x09
    }
    var i = start
    while i < end && base[i] >= 0x30 && base[i] <= 0x39 { i += 1 }
    let digits = i - start
    guard digits >= 1 && digits <= 9, i < end else { return false }
    let mark = base[i]
    guard mark == 0x2E || mark == 0x29 else { return false } // . or )
    let next = i + 1
    return next >= end || base[next] == 0x20 || base[next] == 0x09
  }
  @inline(__always)
  private static func isASCIISpaceOrTab(_ b: UInt8) -> Bool {
    b == 0x20 || b == 0x09
  }
  @inline(__always)
  private static func headerCells(_ base: UnsafePointer<UInt8>, _ line: LineSpan) -> Int? {
    guard line.start < line.end else { return nil }
    let first = base[line.start]
    guard first != 0x20 && first != 0x09 && first != 0x3E else { return nil }
    var hasPipe = false
    var k = line.start
    while k < line.end {
      if base[k] == 0x7C { hasPipe = true; break }
      k += 1
    }
    guard hasPipe else { return nil }
    var s = line.start
    var e = line.end
    while s < e && isASCIISpaceOrTab(base[s]) { s += 1 }
    while e > s && isASCIISpaceOrTab(base[e - 1]) { e -= 1 }
    if s < e && base[s] == 0x7C { s += 1 }
    if e > s && base[e - 1] == 0x7C && !(e - 2 >= s && base[e - 2] == 0x5C) { e -= 1 }
    var cells = 1
    var escaped = false
    var i = s
    while i < e {
      let b = base[i]
      if escaped {
        escaped = false
      } else if b == 0x5C {
        escaped = true
      } else if b == 0x7C {
        cells += 1
      }
      i += 1
    }
    return cells
  }
  @inline(__always)
  private static func delimiterCells(_ base: UnsafePointer<UInt8>, _ line: LineSpan) -> Int? {
    guard line.start < line.end else { return nil }
    let first = base[line.start]
    guard first != 0x20 && first != 0x09 else { return nil }
    var hasDash = false
    var hasPipe = false
    var k = line.start
    while k < line.end {
      let b = base[k]
      if b == 0x2D { hasDash = true }
      else if b == 0x7C { hasPipe = true }
      k += 1
    }
    guard hasDash else { return nil }
    var s = line.start
    var e = line.end
    while s < e && isASCIISpaceOrTab(base[s]) { s += 1 }
    while e > s && isASCIISpaceOrTab(base[e - 1]) { e -= 1 }
    if s < e && base[s] == 0x7C { s += 1 }
    if e > s && base[e - 1] == 0x7C && !(e - 2 >= s && base[e - 2] == 0x5C) { e -= 1 }
    var cellCount = 0
    var cellStart = s
    var escaped = false
    func checkCell(_ cs: Int, _ ce: Int) -> Bool {
      var a = cs
      var b = ce
      while a < b && isASCIISpaceOrTab(base[a]) { a += 1 }
      while b > a && isASCIISpaceOrTab(base[b - 1]) { b -= 1 }
      if a < b && base[a] == 0x3A { a += 1 }
      if b > a && base[b - 1] == 0x3A { b -= 1 }
      guard a < b else { return false }
      var j = a
      while j < b {
        if base[j] != 0x2D { return false }
        j += 1
      }
      return true
    }
    var i = s
    while i < e {
      let b = base[i]
      if escaped {
        escaped = false
      } else if b == 0x5C {
        escaped = true
      } else if b == 0x7C {
        guard checkCell(cellStart, i) else { return nil }
        cellCount += 1
        cellStart = i + 1
      }
      i += 1
    }
    guard checkCell(cellStart, e) else { return nil }
    cellCount += 1
    if cellCount == 1 && !hasPipe { return nil }
    return cellCount
  }
}

public struct ProseParagraph: Equatable, Sendable {
  public enum Role: Equatable, Sendable {
    case paragraph
    case heading(Int)
    case codeBlock
    case thematicBreak
  }
  public enum Container: Equatable, Sendable {
    case quote(id: Int)
    case listItem(ordered: Bool, ordinal: Int, item: Int, list: Int)
  }
  public struct ListLevel: Equatable, Sendable {
    public let ordered: Bool
    public let ordinal: Int
    public init(ordered: Bool, ordinal: Int) {
      self.ordered = ordered
      self.ordinal = ordinal
    }
  }
  public let role: Role
  public let containers: [Container]
  public let opensItem: Bool
  public let content: AttributedString
  public var quoteDepth: Int {
    containers.filter { if case .quote = $0 { return true } else { return false } }.count
  }
  public var lists: [ListLevel] {
    containers.compactMap {
      if case .listItem(let ordered, let ordinal, _, _) = $0 { return ListLevel(ordered: ordered, ordinal: ordinal) }
      return nil
    }
  }
}

public enum ProseRun {
  public static func paragraphs(_ markdown: String) -> [ProseParagraph] {
    let options = AttributedString.MarkdownParsingOptions(
      allowsExtendedAttributes: false,
      interpretedSyntax: .full,
      failurePolicy: .returnPartiallyParsedIfPossible)
    guard let parsed = try? AttributedString(markdown: markdown, options: options) else {
      return markdown.isEmpty ? [] : [
        ProseParagraph(role: .paragraph, containers: [], opensItem: false,
          content: AttributedString(markdown))
      ]
    }
    var result: [ProseParagraph] = []
    var currentID: Int?
    var current: (intent: PresentationIntent?, content: AttributedString)?
    var openedItems = Set<Int>()
    func flush() {
      guard let paragraph = current else { return }
      let components = paragraph.intent?.components ?? []
      let role: ProseParagraph.Role
      switch components.first?.kind {
      case .header(let level)?: role = .heading(level)
      case .codeBlock?: role = .codeBlock
      case .thematicBreak?: role = .thematicBreak
      default: role = .paragraph
      }
      var containers: [ProseParagraph.Container] = []
      var innermostItem: Int?
      for (offset, component) in components.enumerated().reversed() {
        switch component.kind {
        case .blockQuote:
          containers.append(.quote(id: component.identity))
        case .listItem(let ordinal):
          let parent = offset + 1 < components.count ? components[offset + 1] : nil
          var ordered = false
          if case .orderedList? = parent?.kind { ordered = true }
          containers.append(.listItem(
            ordered: ordered, ordinal: ordinal, item: component.identity, list: parent?.identity ?? 0))
          innermostItem = component.identity
        default:
          continue
        }
      }
      var opens = false
      if let item = innermostItem, !openedItems.contains(item) {
        openedItems.insert(item)
        opens = true
      }
      var content = paragraph.content
      if role == .codeBlock {
        while content.characters.last == "\n" {
          content.removeSubrange(content.index(beforeCharacter: content.endIndex)..<content.endIndex)
        }
      }
      result.append(ProseParagraph(
        role: role, containers: containers, opensItem: opens, content: content))
      current = nil
    }
    var lastCell: Int?
    for run in parsed.runs {
      let intent = run.presentationIntent
      let id = intent?.components.first(where: {
        if case .tableCell = $0.kind { return false } else { return true }
      })?.identity
      let cell = intent?.components.lazy.compactMap { component -> Int? in
        if case .tableCell(let column) = component.kind { return column } else { return nil }
      }.first
      var piece = AttributedString(parsed[run.range])
      if id != currentID || current == nil {
        flush()
        currentID = id
        current = (intent, piece)
      } else {
        if let cell, let lastCell, cell != lastCell { piece = AttributedString(" | ") + piece }
        current?.content.append(piece)
      }
      lastCell = cell
    }
    flush()
    return result
  }
}
