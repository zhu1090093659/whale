import Foundation
import Observation

public enum TerminalOps {
  public static let capability = ProtocolV1.terminalCapability
  public static let topic = ProtocolV1.Topic.terminalFrame
  public static let defaultCols = 80
  public static let defaultRows = 24
  public static let maxCols = 500
  public static let maxRows = 200
  public static let inputChunkBytes = 4096
}

public struct TerminalInfo: Sendable, Equatable, Identifiable {
  public let id: String
  public let title: String
  public let shellPath: String
  public let shellName: String
  public let shellArgs: [String]
  public let cwd: String
  public let cols: Int
  public let rows: Int
  public let state: String
  public let exitCode: Int?
  public let origin: String
  public let control: String
  public let agentReleased: Bool
  public let sandboxMode: String?

  public init(json: JSONValue) {
    id = json.nonEmpty("id") ?? ""
    title = json.nonEmpty("title") ?? (json.nonEmpty("id") ?? "")
    let shell = json["shell"] ?? .null
    shellPath = shell.string("path") ?? json.string("shellPath") ?? ""
    shellName = shell.string("name") ?? (shellPath.isEmpty ? "" : WorkspacePath.lastComponent(of: shellPath))
    shellArgs = shell.array("args").compactMap(\.stringValue)
    cwd = json.string("cwd") ?? ""
    cols = json.intFromNumber("cols") ?? TerminalOps.defaultCols
    rows = json.intFromNumber("rows") ?? TerminalOps.defaultRows
    state = json.string("state") ?? "running"
    exitCode = json.intFromNumber("exitCode")
    origin = json.string("origin") ?? "user"
    control = json.string("control") ?? "user"
    agentReleased = json.bool("agentReleased") == true
    sandboxMode = json.string("sandboxMode")
  }
  public init(id: String, title: String, cols: Int = 80, rows: Int = 24, state: String = "running", control: String = "user", origin: String = "user", agentReleased: Bool = false) {
    self.id = id; self.title = title; self.shellPath = ""; self.shellName = ""; self.shellArgs = []
    self.cwd = ""; self.cols = cols; self.rows = rows; self.state = state; self.exitCode = nil
    self.origin = origin; self.control = control; self.agentReleased = agentReleased; self.sandboxMode = nil
  }
  public static func parse(_ json: JSONValue) -> TerminalInfo? {
    guard json.nonEmpty("id") != nil else { return nil }
    return TerminalInfo(json: json)
  }
  public var isRunning: Bool { state == "running" }
  public var canHandBack: Bool {
    isRunning && origin == "agent" && control == "user" && !agentReleased
  }
}

public struct TerminalShellOption: Sendable, Equatable, Identifiable {
  public let path: String
  public let args: [String]
  public let name: String
  public var id: String { path }
  public static func parseList(_ json: JSONValue) -> [TerminalShellOption] {
    let raw = json.arrayValue ?? json.array("shells")
    return raw.compactMap { entry -> TerminalShellOption? in
      guard let path = entry.nonEmpty("path") else { return nil }
      return TerminalShellOption(path: path, args: entry.array("args").compactMap(\.stringValue), name: entry.string("name") ?? path)
    }
  }
}

public struct TerminalFrameEvent: Sendable, Equatable {
  public let id: String
  public let sessionId: String
  public let type: String
  public let sequence: Int?
  public let screen: String?
  public let data: String?
  public let info: TerminalInfo?
  public let writable: Bool?
  public let inputWindow: [String: JSONValue]?
  public let refusal: String?
  public let clientSequence: Int?
  public let reason: String?
  public let code: String?
  public let msg: String?

  public static func parse(_ json: JSONValue) -> TerminalFrameEvent? {
    guard let id = json.nonEmpty("id"), let type = json.nonEmpty("type") else { return nil }
    return TerminalFrameEvent(
      id: id, sessionId: json.string("sessionId") ?? "", type: type,
      sequence: json.intFromNumber("sequence"), screen: json.string("screen"), data: json.string("data"),
      info: json["info"].flatMap(TerminalInfo.parse), writable: json.bool("writable"),
      inputWindow: json["inputWindow"]?.objectValue, refusal: json.string("refusal"),
      clientSequence: json.intFromNumber("clientSequence"), reason: json.string("reason"),
      code: json.string("code"), msg: json.string("msg"))
  }
}

public enum TerminalRequest {
  public static func validID(_ id: String) -> Bool {
    id.range(of: "^[A-Za-z0-9_-]{1,128}$", options: .regularExpression) != nil
  }
  public static func generatedID() -> String {
    "ios-" + String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).lowercased()
  }
  public static func list(sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID)]) }
  public static func shells(sessionID: String) -> JSONValue { .object(["agentId": .string(sessionID)]) }
  public static func create(sessionID: String, id: String, cols: Int, rows: Int, shellPath: String? = nil) -> JSONValue? {
    guard validID(id), cols >= 2, cols <= TerminalOps.maxCols, rows >= 1, rows <= TerminalOps.maxRows else { return nil }
    var body: [String: JSONValue] = ["agentId": .string(sessionID), "id": .string(id), "cols": .int(cols), "rows": .int(rows)]
    if let shellPath, !shellPath.isEmpty { body["shellPath"] = .string(shellPath) }
    return .object(body)
  }
  public static func attach(id: String, sessionID: String) -> JSONValue {
    .object(["id": .string(id), "agentId": .string(sessionID), "sessionId": .string(sessionID)])
  }
  public static func write(id: String, data: String, typed: Bool, sequence: Int) -> JSONValue {
    .object(["id": .string(id), "type": .string("write"), "data": .string(data), "typed": .bool(typed), "sequence": .int(sequence)])
  }
  public static func resize(id: String, cols: Int, rows: Int, sequence: Int) -> JSONValue {
    .object(["id": .string(id), "type": .string("resize"), "cols": .int(cols), "rows": .int(rows), "sequence": .int(sequence)])
  }
  public static func detach(id: String) -> JSONValue { .object(["id": .string(id)]) }
  public static func close(id: String, sessionID: String) -> JSONValue {
    .object(["id": .string(id), "agentId": .string(sessionID), "sessionId": .string(sessionID)])
  }
}

/// Splits text on Character boundaries so each piece fits within maxBytes of UTF-8.
public func splitUTF8Payload(_ text: String, maxBytes: Int) -> [String] {
  let budget = max(1, maxBytes)
  var pieces: [String] = []
  var current = ""
  var currentBytes = 0
  for ch in text {
    let charBytes = String(ch).utf8.count
    if currentBytes > 0 && currentBytes + charBytes > budget {
      pieces.append(current); current = ""; currentBytes = 0
    }
    current.append(ch)
    currentBytes += charBytes
  }
  if !current.isEmpty { pieces.append(current) }
  return pieces
}

public enum TerminalSpecialKey: String, CaseIterable, Sendable {
  case enter, tab, escape, backspace, ctrlC, ctrlD, ctrlL, up, down, left, right
  public var data: String {
    switch self {
    case .enter: return "\r"
    case .tab: return "\t"
    case .escape: return "\u{1B}"
    case .backspace: return "\u{7F}"
    case .ctrlC: return "\u{03}"
    case .ctrlD: return "\u{04}"
    case .ctrlL: return "\u{0C}"
    case .up: return "\u{1B}[A"
    case .down: return "\u{1B}[B"
    case .left: return "\u{1B}[D"
    case .right: return "\u{1B}[C"
    }
  }
}

/// Bounded plain-text grid terminal model: consumes SerializeAddon snapshots and raw PTY output chunks.
public struct TerminalScreenBuffer: Sendable, Equatable {
  public private(set) var cols: Int
  public private(set) var rows: Int
  public let maxScrollback: Int
  private var grid: [[Character]]
  public private(set) var scrollback: [String]
  private var row = 0
  private var col = 0
  private var wrapPending = false
  private var savedRow: Int?
  private var savedCol: Int?
  private var topMargin = 0
  private var bottomMargin: Int
  private enum ParseState: Equatable { case ground, escape, csi(String), osc, oscEscape, skipOne }
  private var parseState: ParseState = .ground

  public init(cols: Int = 80, rows: Int = 24, maxScrollback: Int = 2000) {
    let c = max(2, min(1000, cols))
    let r = max(1, min(500, rows))
    self.cols = c; self.rows = r; self.maxScrollback = max(0, maxScrollback)
    self.grid = Array(repeating: Array(repeating: Character(" "), count: c), count: r)
    self.scrollback = []
    self.bottomMargin = r - 1
  }

  public var visibleLines: [String] { grid.map { String($0).trimmingTrailingSpaces() } }
  public var plainText: String {
    var lines = visibleLines
    while lines.last?.isEmpty == true { lines.removeLast() }
    return (scrollback + lines).joined(separator: "\n")
  }
  public func line(_ index: Int) -> String {
    guard index >= 0, index < rows else { return "" }
    return String(grid[index]).trimmingTrailingSpaces()
  }
  public var cursorPosition: (row: Int, col: Int) { (row, col) }

  public mutating func clearScreen() {
    grid = Array(repeating: Array(repeating: Character(" "), count: cols), count: rows)
  }

  public mutating func replaceWithSnapshot(screen text: String, cols newCols: Int? = nil, rows newRows: Int? = nil) {
    let c = max(2, min(1000, newCols ?? cols))
    let r = max(1, min(500, newRows ?? rows))
    self = TerminalScreenBuffer(cols: c, rows: r, maxScrollback: maxScrollback)
    feed(text)
  }

  public mutating func resize(cols newCols: Int, rows newRows: Int) {
    let c = max(2, min(1000, newCols))
    let r = max(1, min(500, newRows))
    guard c != cols || r != rows else { return }
    var next = Array(repeating: Array(repeating: Character(" "), count: c), count: r)
    if r < rows {
      for index in 0..<(rows - r) { scrollback.append(String(grid[index])) }
      for offset in 0..<r { next[offset] = paddedCells(grid[offset + (rows - r)], width: c) }
    } else {
      for index in 0..<rows { next[index] = paddedCells(grid[index], width: c) }
      let extra = r - rows
      if extra > 0, !scrollback.isEmpty {
        let take = min(extra, scrollback.count)
        let prefixLines = Array(scrollback.suffix(take))
        scrollback.removeLast(take)
        for (offset, line) in prefixLines.enumerated() { next[offset] = paddedCells(Array(line), width: c) }
      }
    }
    trimScrollback()
    cols = c; rows = r; grid = next
    topMargin = 0; bottomMargin = r - 1
    row = min(max(0, row), r - 1); col = min(max(0, col), c - 1); wrapPending = false
  }

  public mutating func feed(_ chunk: String) {
    for ch in chunk {
      // Swift reads CR LF as one grapheme cluster, so it never reaches the single-character cases.
      if ch == "\r\n" { col = 0; wrapPending = false; linefeed(); continue }
      consume(ch)
    }
  }

  private mutating func consume(_ ch: Character) {
    switch parseState {
    case .ground:
      if ch == "\u{1B}" { parseState = .escape; return }
      switch ch {
      case "\r": col = 0; wrapPending = false
      case "\n": linefeed()
      case "\u{08}": col = max(0, col - 1); wrapPending = false
      case "\t": col = min(cols - 1, ((col / 8) + 1) * 8); wrapPending = false
      case "\u{07}", "\u{00}": break
      default:
        if ch.unicodeScalars.allSatisfy({ $0.value >= 0x20 && $0.value != 0x7F }) { putCharacter(ch) }
      }
    case .escape:
      switch ch {
      case "[": parseState = .csi("")
      case "]": parseState = .osc
      case "(", ")", "#", "%": parseState = .skipOne
      case "D": linefeed(); parseState = .ground
      case "E": linefeed(); col = 0; wrapPending = false; parseState = .ground
      case "M": reverseIndex(); parseState = .ground
      case "7": savedRow = row; savedCol = col; parseState = .ground
      case "8": restoreSavedCursor(); parseState = .ground
      case "c":
        let c = cols, r = rows, m = maxScrollback
        self = TerminalScreenBuffer(cols: c, rows: r, maxScrollback: m)
        parseState = .ground
      default: parseState = .ground
      }
    case .skipOne:
      parseState = .ground
    case .osc:
      if ch == "\u{07}" { parseState = .ground }
      else if ch == "\u{1B}" { parseState = .oscEscape }
    case .oscEscape:
      if ch == "\\" { parseState = .ground }
      else { parseState = .osc }
    case .csi(let buffer):
      let value = ch.unicodeScalars.first?.value ?? 0
      if value >= 0x40 && value <= 0x7E {
        applyCSI(final: ch, params: buffer)
        parseState = .ground
      } else if buffer.count < 64 {
        parseState = .csi(buffer + String(ch))
      }
    }
  }

  private mutating func applyCSI(final: Character, params raw: String) {
    var s = raw
    var privateMode = false
    while let first = s.first, !first.isNumber && first != ";" && first != " " {
      if first == "?" { privateMode = true }
      s.removeFirst()
    }
    let parts = s.split(separator: ";", omittingEmptySubsequences: false).map { Int($0) }
    func param(_ index: Int, default def: Int) -> Int {
      guard parts.indices.contains(index), let v = parts[index] else { return def }
      return v == 0 ? def : v
    }
    func optParam(_ index: Int) -> Int? { parts.indices.contains(index) ? parts[index] : nil }
    switch final {
    case "H", "f":
      row = min(rows - 1, max(0, param(0, default: 1) - 1))
      col = min(cols - 1, max(0, param(1, default: 1) - 1))
      wrapPending = false
    case "A": row = max(0, row - max(1, param(0, default: 1))); wrapPending = false
    case "B": row = min(rows - 1, row + max(1, param(0, default: 1))); wrapPending = false
    case "C": col = min(cols - 1, col + max(1, param(0, default: 1))); wrapPending = false
    case "D": col = max(0, col - max(1, param(0, default: 1))); wrapPending = false
    case "E": row = min(rows - 1, row + max(1, param(0, default: 1))); col = 0; wrapPending = false
    case "F": row = max(0, row - max(1, param(0, default: 1))); col = 0; wrapPending = false
    case "G": col = min(cols - 1, max(0, param(0, default: 1) - 1)); wrapPending = false
    case "d": row = min(rows - 1, max(0, param(0, default: 1) - 1)); wrapPending = false
    case "J": eraseDisplay(optParam(0) ?? 0)
    case "K": eraseLine(optParam(0) ?? 0)
    case "X":
      let count = max(1, param(0, default: 1))
      for x in col..<min(cols, col + count) { grid[row][x] = " " }
    case "@":
      let count = max(1, param(0, default: 1))
      for _ in 0..<count { grid[row].insert(" ", at: min(col, cols - 1)); grid[row].removeLast() }
    case "P":
      let count = max(1, param(0, default: 1))
      for _ in 0..<count where col < grid[row].count { grid[row].remove(at: col); grid[row].append(" ") }
    case "L":
      let count = max(1, param(0, default: 1))
      guard row >= topMargin && row <= bottomMargin else { return }
      for _ in 0..<count {
        grid.insert(Array(repeating: " ", count: cols), at: row)
        grid.remove(at: bottomMargin + 1)
      }
    case "M":
      let count = max(1, param(0, default: 1))
      guard row >= topMargin && row <= bottomMargin else { return }
      for _ in 0..<count {
        grid.remove(at: row)
        grid.insert(Array(repeating: " ", count: cols), at: bottomMargin)
      }
    case "S": scrollUpLines(max(1, param(0, default: 1)))
    case "T": scrollDownLines(max(1, param(0, default: 1)))
    case "r":
      let top = max(0, param(0, default: 1) - 1)
      let bottom = min(rows - 1, param(1, default: rows) - 1)
      if top < bottom {
        topMargin = top; bottomMargin = bottom; row = top; col = 0; wrapPending = false
      }
    case "s": savedRow = row; savedCol = col
    case "u": restoreSavedCursor()
    case "h" where privateMode:
      if parts.contains(1049) || parts.contains(1047) || parts.contains(47) {
        clearScreen(); row = 0; col = 0; wrapPending = false
      }
    default: break
    }
  }

  private mutating func putCharacter(_ ch: Character) {
    if wrapPending {
      col = 0
      linefeed()
      wrapPending = false
    }
    guard grid[row].indices.contains(col) else { return }
    grid[row][col] = ch
    if col == cols - 1 { wrapPending = true } else { col += 1 }
  }

  private mutating func linefeed() {
    wrapPending = false
    if row == bottomMargin { scrollUpLines(1) } else { row = min(rows - 1, row + 1) }
  }

  private mutating func reverseIndex() {
    wrapPending = false
    if row == topMargin { scrollDownLines(1) } else { row = max(0, row - 1) }
  }

  private mutating func scrollUpLines(_ count: Int) {
    for _ in 0..<count {
      scrollback.append(String(grid[topMargin]))
      grid.remove(at: topMargin)
      grid.insert(Array(repeating: " ", count: cols), at: bottomMargin)
    }
    trimScrollback()
  }

  private mutating func scrollDownLines(_ count: Int) {
    for _ in 0..<count {
      grid.remove(at: bottomMargin)
      grid.insert(Array(repeating: " ", count: cols), at: topMargin)
    }
  }

  private mutating func eraseDisplay(_ mode: Int) {
    switch mode {
    case 0:
      for x in col..<cols { grid[row][x] = " " }
      for r in (row + 1)..<rows { for x in 0..<cols { grid[r][x] = " " } }
    case 1:
      for x in 0...min(col, cols - 1) { grid[row][x] = " " }
      for r in 0..<row { for x in 0..<cols { grid[r][x] = " " } }
    default: clearScreen()
    }
    wrapPending = false
  }

  private mutating func eraseLine(_ mode: Int) {
    switch mode {
    case 0: for x in col..<cols { grid[row][x] = " " }
    case 1: for x in 0...min(col, cols - 1) { grid[row][x] = " " }
    default: for x in 0..<cols { grid[row][x] = " " }
    }
    wrapPending = false
  }

  private mutating func restoreSavedCursor() {
    if let r = savedRow { row = min(rows - 1, max(0, r)) }
    if let c = savedCol { col = min(cols - 1, max(0, c)) }
    wrapPending = false
  }

  private mutating func trimScrollback() {
    if scrollback.count > maxScrollback { scrollback.removeFirst(scrollback.count - maxScrollback) }
  }
}

private func paddedCells(_ chars: [Character], width: Int) -> [Character] {
  var result = Array(chars.prefix(width))
  while result.count < width { result.append(" ") }
  return result
}

private extension String {
  func trimmingTrailingSpaces() -> String {
    var copy = self
    while copy.hasSuffix(" ") { copy.removeLast() }
    return copy
  }
}

public enum TerminalAttachState: Sendable, Equatable {
  case idle, attaching, attached, detached
  case ended(String)
  case failed(String)
}

@MainActor
@Observable
public final class TerminalStore {
  public private(set) var availability: OpsAvailability = .unknown
  public private(set) var sessionID: String
  public private(set) var terminals: [TerminalInfo] = []
  public private(set) var shells: [TerminalShellOption] = []
  public private(set) var loading = false
  public private(set) var errorMessage: String?
  public private(set) var noticeMessage: String?

  public private(set) var attachedID: String?
  public private(set) var info: TerminalInfo?
  public private(set) var writable = false
  public private(set) var screen = TerminalScreenBuffer()
  public private(set) var connectionState: TerminalAttachState = .idle
  public var inputDraft = ""
  public private(set) var lastInputError: String?
  public private(set) var lastAckedClientSequence = 0
  public private(set) var lastHostSequence = 0
  public private(set) var handBackNeedsConfirmation = false
  public var autoReattachOnReconnect = true

  private let transport: any OpsTransport
  private var attachingID: String?
  private var generation = 0
  private var clientSequence = 0
  private var signalTask: Task<Void, Never>?
  private var resizeTask: Task<Void, Never>?
  private var linkWasDown = false
  private var lastSize: (Int, Int)?
  private var preferredReattachID: String?

  public init(transport: any OpsTransport, sessionID: String) {
    self.transport = transport; self.sessionID = sessionID
  }

  public var canSendInput: Bool { connectionState == .attached && attachedID != nil }
  public var isAttached: Bool { connectionState == .attached }

  public func start() {
    guard signalTask == nil else { return }
    signalTask = Task { [weak self] in
      guard let self else { return }
      let stream = await self.transport.opsEventStream()
      for await signal in stream {
        if Task.isCancelled { break }
        await self.handleSignal(signal)
      }
    }
  }

  public func open(sessionID: String? = nil) async {
    if let sessionID { self.sessionID = sessionID }
    start()
    await preflight()
    guard !availability.isUnavailable else { return }
    await refresh()
    await loadShells()
  }

  public func preflight() async {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(TerminalOps.capability) {
      availability = .unavailable(TerminalOps.capability)
    }
  }

  public func refresh() async {
    guard !sessionID.isEmpty, !availability.isUnavailable else { return }
    loading = true
    defer { loading = false }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.terminalList, payload: TerminalRequest.list(sessionID: sessionID))
      terminals = (body.arrayValue ?? body.array("terminals")).compactMap(TerminalInfo.parse)
      if let aid = attachedID, let fresh = terminals.first(where: { $0.id == aid }) { info = fresh }
      availability = .available
      errorMessage = nil
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.terminalUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.terminalUnavailable)
        errorMessage = nil
      } else {
        errorMessage = "\(info.code.map { "\($0): " } ?? "")\(info.message)"
      }
    }
  }

  public func loadShells() async {
    guard !sessionID.isEmpty, !availability.isUnavailable else { return }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.terminalShells, payload: TerminalRequest.shells(sessionID: sessionID))
      shells = TerminalShellOption.parseList(body)
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.terminalUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.terminalUnavailable)
      }
    }
  }

  @discardableResult
  public func create(cols: Int = 80, rows: Int = 24, shellPath: String? = nil) async -> TerminalInfo? {
    guard !availability.isUnavailable, !sessionID.isEmpty else { return nil }
    let id = TerminalRequest.generatedID()
    guard let payload = TerminalRequest.create(sessionID: sessionID, id: id, cols: cols, rows: rows, shellPath: shellPath) else {
      errorMessage = "Invalid terminal size"; return nil
    }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.terminalCreate, payload: payload)
      errorMessage = nil
      let created = TerminalInfo.parse(body)
      await refresh()
      if let created, !terminals.contains(where: { $0.id == created.id }) { terminals.append(created) }
      return created
    } catch {
      // Create is single-shot on the client: transport failures are never blind-retried.
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.terminalUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.terminalUnavailable)
      } else {
        errorMessage = "Create not retried automatically: \(info.message)"
      }
      return nil
    }
  }

  public func attach(id: String, sessionID explicitSessionID: String? = nil) async {
    if let explicitSessionID { sessionID = explicitSessionID }
    start()
    resizeTask?.cancel()
    if let old = attachedID, old != id {
      attachedID = nil
      _ = try? await transport.opsRequest(ProtocolV1.Method.terminalDetach, payload: TerminalRequest.detach(id: old))
    }
    generation &+= 1
    let gen = generation
    attachingID = id
    attachedID = nil
    connectionState = .attaching
    writable = false
    clientSequence = 0
    lastAckedClientSequence = 0
    lastHostSequence = 0
    lastInputError = nil
    handBackNeedsConfirmation = false
    inputDraft = ""
    let known = terminals.first(where: { $0.id == id })
    screen = TerminalScreenBuffer(cols: known?.cols ?? TerminalOps.defaultCols, rows: known?.rows ?? TerminalOps.defaultRows)
    lastSize = nil
    do {
      _ = try await transport.opsRequest(ProtocolV1.Method.terminalAttach, payload: TerminalRequest.attach(id: id, sessionID: sessionID))
      guard gen == generation else {
        _ = try? await transport.opsRequest(ProtocolV1.Method.terminalDetach, payload: TerminalRequest.detach(id: id))
        return
      }
      attachingID = nil
      attachedID = id
      preferredReattachID = id
      if connectionState == .attaching { connectionState = .attached }
      availability = .available
    } catch {
      guard gen == generation else { return }
      attachingID = nil
      attachedID = nil
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.terminalUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.terminalUnavailable)
      }
      connectionState = .failed(info.message)
    }
  }

  /// Detaches the view only: the host process keeps running and unsent input is dropped, never queued for replay.
  public func detachCurrent() async {
    let targetID = attachedID ?? attachingID
    generation &+= 1
    resizeTask?.cancel()
    attachedID = nil; attachingID = nil
    preferredReattachID = nil
    writable = false
    clientSequence = 0
    inputDraft = ""
    connectionState = .detached
    if let targetID {
      _ = try? await transport.opsRequest(ProtocolV1.Method.terminalDetach, payload: TerminalRequest.detach(id: targetID))
    }
  }

  public func close(id: String) async -> Bool {
    let isCurrent = (attachedID == id || attachingID == id)
    if isCurrent {
      generation &+= 1
      resizeTask?.cancel()
      attachedID = nil; attachingID = nil
      preferredReattachID = nil
      writable = false; inputDraft = ""
      connectionState = .idle
    }
    do {
      _ = try await transport.opsRequest(ProtocolV1.Method.terminalClose, payload: TerminalRequest.close(id: id, sessionID: sessionID))
      terminals.removeAll { $0.id == id }
      noticeMessage = String(localized: "Terminal closed and its shell process was stopped.")
      errorMessage = nil
      await refresh()
      return true
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.terminalUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.terminalUnavailable)
      } else {
        errorMessage = "Close not retried automatically: \(info.message)"
      }
      return false
    }
  }

  public func rename(id: String, title: String) async -> Bool {
    let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, trimmed.count <= 120 else { errorMessage = "Title must be 1–120 characters"; return false }
    do {
      _ = try await transport.opsRequest(ProtocolV1.Method.terminalRename, payload: .object(["id": .string(id), "sessionId": .string(sessionID), "title": .string(trimmed)]))
      await refresh()
      noticeMessage = String(localized: "Terminal renamed")
      return true
    } catch {
      errorMessage = OpsErrorInfo.from(error).message
      return false
    }
  }

  @discardableResult
  public func handBack(id explicitID: String? = nil, confirmed: Bool = false) async -> String? {
    guard let id = explicitID ?? attachedID else { return nil }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.terminalHandBack, payload: .object(["id": .string(id), "sessionId": .string(sessionID), "confirmed": .bool(confirmed)]))
      let outcome = body.stringValue ?? body.nonEmpty("outcome")
      switch outcome {
      case "returned":
        handBackNeedsConfirmation = false
        noticeMessage = String(localized: "Input control returned to the Agent.")
        errorMessage = nil
      case "needs-confirmation":
        handBackNeedsConfirmation = true
      default:
        handBackNeedsConfirmation = false
        noticeMessage = String(localized: "This terminal cannot be handed back right now.")
      }
      await refresh()
      return outcome
    } catch {
      handBackNeedsConfirmation = false
      errorMessage = OpsErrorInfo.from(error).message
      return nil
    }
  }

  public func dismissHandBackPrompt() { handBackNeedsConfirmation = false }

  /// On partial failure inputDraft keeps ONLY the unsent remainder so resend never replays accepted bytes.
  @discardableResult
  public func sendDraft(typed: Bool = true) async -> Bool {
    let text = inputDraft
    guard !text.isEmpty else { return true }
    guard let id = attachedID, connectionState == .attached else {
      lastInputError = String(localized: "Terminal is not attached. Re-attach to type; earlier input is not replayed.")
      return false
    }
    let result = await sendPieces(splitUTF8Payload(text, maxBytes: TerminalOps.inputChunkBytes), id: id, typed: typed)
    // Replace only the prefix we attempted so characters typed while sending stay in the box.
    if inputDraft == text || inputDraft.hasPrefix(text) {
      let unsent = droppingLeadingUTF8Bytes(result.bytesSent, from: text)
      inputDraft = unsent + String(inputDraft.dropFirst(text.count))
    }
    return result.ok
  }

  @discardableResult
  public func sendText(_ text: String, typed: Bool = true) async -> Bool {
    guard let id = attachedID, connectionState == .attached else {
      lastInputError = String(localized: "Terminal is not attached. Re-attach to type; earlier input is not replayed.")
      return false
    }
    let result = await sendPieces(splitUTF8Payload(text, maxBytes: TerminalOps.inputChunkBytes), id: id, typed: typed)
    return result.ok
  }

  public func sendKey(_ key: TerminalSpecialKey) async -> Bool {
    await sendText(key.data, typed: true)
  }

  private func sendPieces(_ pieces: [String], id: String, typed: Bool) async -> (ok: Bool, bytesSent: Int) {
    var sent = 0
    for piece in pieces {
      clientSequence &+= 1
      let seq = clientSequence
      do {
        _ = try await transport.opsRequest(ProtocolV1.Method.terminalInput, payload: TerminalRequest.write(id: id, data: piece, typed: typed, sequence: seq))
        sent += piece.utf8.count
        lastInputError = nil
      } catch {
        let info = OpsErrorInfo.from(error)
        if info.code == ProtocolV1.Code.terminalNotAttached || info.code == ProtocolV1.Code.terminalUnavailable {
          connectionState = .detached; writable = false
        }
        lastInputError = "\(info.code.map { "\($0): " } ?? "")\(info.message) — unsent input kept in the box; sent input was not repeated."
        return (false, sent)
      }
    }
    return (true, sent)
  }

  public func resize(cols: Int, rows: Int, immediate: Bool = false) {
    guard canSendInput else { return }
    let c = max(2, min(TerminalOps.maxCols, cols))
    let r = max(1, min(TerminalOps.maxRows, rows))
    if let last = lastSize, last.0 == c && last.1 == r { return }
    resizeTask?.cancel()
    resizeTask = Task { [weak self] in
      if !immediate { try? await Task.sleep(for: .milliseconds(90)) }
      guard !Task.isCancelled, let self, let id = self.attachedID, self.connectionState == .attached else { return }
      self.clientSequence &+= 1
      do {
        _ = try await self.transport.opsRequest(ProtocolV1.Method.terminalInput, payload: TerminalRequest.resize(id: id, cols: c, rows: r, sequence: self.clientSequence))
        self.lastSize = (c, r)
      } catch {
        self.lastInputError = OpsErrorInfo.from(error).message
      }
    }
  }

  public func handleSignal(_ signal: BridgeSignal) async {
    switch signal {
    case .event(_, let topic, let payload) where topic == TerminalOps.topic:
      if let event = TerminalFrameEvent.parse(payload) { handleFrame(event) }
    case .link(let state):
      if state.isLive {
        if linkWasDown {
          linkWasDown = false
          await refresh()
          if autoReattachOnReconnect, let target = preferredReattachID {
            await attach(id: target)
          }
        }
      } else {
        if let current = attachedID ?? attachingID { preferredReattachID = current }
        linkWasDown = true
        generation &+= 1
        writable = false
        if connectionState == .attached || connectionState == .attaching {
          attachedID = nil; attachingID = nil
          connectionState = .detached
        }
      }
    default: break
    }
  }

  public func handleFrame(_ frame: TerminalFrameEvent) {
    let matchesActive = frame.id == attachedID
    let matchesAttaching = connectionState == .attaching && frame.id == attachingID
    guard matchesActive || matchesAttaching else { return }
    switch frame.type {
    case "snapshot":
      let cols = frame.info?.cols ?? info?.cols ?? TerminalOps.defaultCols
      let rows = frame.info?.rows ?? info?.rows ?? TerminalOps.defaultRows
      var fresh = TerminalScreenBuffer(cols: cols, rows: rows)
      fresh.feed(frame.screen ?? "")
      screen = fresh
      if let info = frame.info { self.info = info }
      if let writable = frame.writable { self.writable = writable }
      lastHostSequence = frame.sequence ?? 0
      lastSize = (cols, rows)
      if connectionState == .attaching { connectionState = .attached }
    case "output":
      if let seq = frame.sequence, seq <= lastHostSequence, lastHostSequence > 0 { return }
      if let seq = frame.sequence { lastHostSequence = seq }
      screen.feed(frame.data ?? "")
    case "state":
      if let info = frame.info { self.info = info }
      if let writable = frame.writable { self.writable = writable }
    case "ack":
      if let clientSequence = frame.clientSequence {
        lastAckedClientSequence = max(lastAckedClientSequence, clientSequence)
      }
      if let refusal = frame.refusal {
        lastInputError = refusal == "read-only" ? String(localized: "Terminal input is read-only") : String(localized: "Terminal shell is not running")
      }
    case "end":
      writable = false
      if frame.reason == "error" {
        connectionState = .ended(frame.code ?? frame.msg ?? "error")
      } else {
        connectionState = .ended(frame.reason ?? "ended")
      }
    default: break
    }
  }

  public func stop() {
    signalTask?.cancel(); signalTask = nil
    resizeTask?.cancel(); resizeTask = nil
    generation &+= 1
  }
}
