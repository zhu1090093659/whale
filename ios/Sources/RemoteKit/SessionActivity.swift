import Foundation

public struct SessionActivityAttributes: Codable, Hashable, Sendable {
  public let sessionID, sessionName: String
  public let workspaceShort: String?
  public let startedAt: Date
  public init(sessionID: String, sessionName: String, workspaceShort: String?, startedAt: Date) {
    self.sessionID = sessionID; self.sessionName = sessionName; self.workspaceShort = workspaceShort; self.startedAt = startedAt
  }
}

extension SessionActivityAttributes {
  public static let compactNameLimit = 6
  public static func compactName(_ sessionName: String) -> String? {
    let name = sessionName.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !name.isEmpty else { return nil }
    return name.count > compactNameLimit ? String(name.prefix(compactNameLimit)) + "…" : name
  }
  public var displayName: String { SessionActivityDisplayName.display(sessionName, workspaceShort: workspaceShort) }
}

public enum SessionActivityDisplayName {
  public static let limit = 20
  public static let fallback = "Session"
  private static let hangingMarks: Set<Character> = ["(", "（", "/", "\\", "·", "-", "—"]

  public static func display(_ rawName: String, workspaceShort: String? = nil) -> String {
    let clean = { (s: String) in shortened(trimmingHanging(strippingTrailingPathGroups(s.split(whereSeparator: \.isWhitespace).joined(separator: " ")))) }
    let name = clean(rawName)
    if !name.isEmpty { return name }
    let workspace = clean(workspaceShort ?? "")
    return workspace.isEmpty ? fallback : workspace
  }

  private static func strippingTrailingPathGroups(_ text: String) -> String {
    var text = text
    while let group = trailingNoiseGroup(in: text) { text = trimmingHanging(String(text[..<group])) }
    return text
  }

  private static func trailingNoiseGroup(in text: String) -> String.Index? {
    guard let open = text.lastIndex(where: { $0 == "(" || $0 == "（" }) else { return nil }
    var inner = Substring(text[text.index(after: open)...])
    while let last = inner.last, last == ")" || last == "）" || last.isWhitespace { inner = inner.dropLast() }
    return (inner.isEmpty || inner.contains("/") || inner.contains("\\")) ? open : nil
  }

  private static func trimmingHanging(_ text: String) -> String {
    var text = text
    while let last = text.last {
      if last.isWhitespace { text.removeLast(); continue }
      if last == ")" || last == "）" {
        guard !text.dropLast().contains(last == ")" ? "(" : "（") else { break }
        text.removeLast(); continue
      }
      guard hangingMarks.contains(last) else { break }
      text.removeLast()
    }
    return text
  }

  private static func shortened(_ text: String) -> String {
    guard text.count > limit else { return text }
    let head = trimmingHanging(String(text.prefix(limit)))
    return head.isEmpty ? "" : head + "…"
  }
}

public struct SessionActivityRow: Codable, Hashable, Sendable {
  public let name, status: String
  public let phase: SessionActivityState.Phase
  public init(name: String, status: String, phase: SessionActivityState.Phase) { self.name = name; self.status = status; self.phase = phase }
  private enum CodingKeys: String, CodingKey { case name, status, phase }
  public init(from decoder: any Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    let name = try c.decode(String.self, forKey: .name)
    guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      throw DecodingError.dataCorruptedError(forKey: .name, in: c, debugDescription: "a row with no name is not a row")
    }
    self.name = name; self.status = try c.decode(String.self, forKey: .status)
    self.phase = try c.decode(SessionActivityState.Phase.self, forKey: .phase)
  }
}

public struct SessionActivityCardRow: Hashable, Sendable {
  public let name, status: String
  public let phase: SessionActivityState.Phase
  public let questionHeader: String?
  public let optionLabels: [String]
  public init(name: String, status: String, phase: SessionActivityState.Phase, questionHeader: String? = nil, optionLabels: [String] = []) {
    self.name = name; self.status = status; self.phase = phase; self.questionHeader = questionHeader; self.optionLabels = optionLabels
  }
}

private struct WireRow: Decodable {
  let row: SessionActivityRow?
  init(from decoder: any Decoder) throws { row = try? SessionActivityRow(from: decoder) }
}

public struct SessionActivityState: Codable, Hashable, Sendable {
  public enum Phase: String, Codable, Hashable, Sendable { case running, waitingForAnswer, failed, ended, unreachable }
  public let phase: Phase
  public let statusLine: String
  public let questionHeader: String?
  public let optionLabels: [String]
  public let asOf: Date
  public let runningCount: Int
  public let rows: [SessionActivityRow]
  private enum CodingKeys: String, CodingKey { case phase, statusLine, questionHeader, optionLabels, asOf, runningCount, rows }

  public init(
    phase: Phase, statusLine: String, questionHeader: String? = nil, optionLabels: [String] = [],
    asOf: Date, runningCount: Int = 1, rows: [SessionActivityRow] = []
  ) {
    self.phase = phase; self.statusLine = statusLine; self.questionHeader = questionHeader
    self.optionLabels = optionLabels; self.asOf = asOf
    self.rows = Array(rows.prefix(SessionActivity.rowLimit)); self.runningCount = max(1, runningCount)
  }

  public init(from decoder: any Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    phase = try c.decode(Phase.self, forKey: .phase)
    statusLine = (try? c.decode(String.self, forKey: .statusLine)) ?? ""
    questionHeader = try c.decodeIfPresent(String.self, forKey: .questionHeader)
    optionLabels = try c.decodeIfPresent([String].self, forKey: .optionLabels) ?? []
    asOf = Self.toleratedDate(c, forKey: .asOf)
    runningCount = max(1, try c.decodeIfPresent(Int.self, forKey: .runningCount) ?? 1)
    let wireRows = try? c.decodeIfPresent([WireRow].self, forKey: .rows)
    rows = Array((wireRows ?? []).compactMap(\.row).prefix(SessionActivity.rowLimit))
  }

  private static let appleToUnixEpochOffset: Double = 978307200
  private static func toleratedDate(_ c: KeyedDecodingContainer<CodingKeys>, forKey key: CodingKeys) -> Date {
    if let seconds = try? c.decode(Double.self, forKey: key) {
      let refNow = Date.now.timeIntervalSinceReferenceDate
      return Date(timeIntervalSinceReferenceDate: seconds > refNow + 365 * 86400 ? seconds - appleToUnixEpochOffset : seconds)
    }
    if let s = try? c.decode(String.self, forKey: key) {
      return (try? Date(s, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true)))
        ?? (try? Date(s, strategy: .iso8601)) ?? Date(timeIntervalSinceReferenceDate: 0)
    }
    return Date(timeIntervalSinceReferenceDate: 0)
  }

  public var isLiveClaim: Bool { phase == .running || phase == .waitingForAnswer }
  public static let phraseTable: Set<String> = Set(SessionPhaseWord.wireWords.map(\.word))
  public static func phrase(for phase: Phase) -> String { SessionPhaseWord(phase: phase).word }
  public var claimLine: String {
    let line = statusLine.trimmingCharacters(in: .whitespacesAndNewlines)
    return line.isEmpty ? Self.phrase(for: phase) : line
  }

  public func cardRows(attributes: SessionActivityAttributes, isStale: Bool = false) -> [SessionActivityCardRow] {
    let base = plainRows(attributes: attributes)
    return isStale ? base.map { SessionActivityCardRow(name: $0.name, status: "", phase: $0.phase) } : withQuestionBlock(base)
  }

  private func plainRows(attributes: SessionActivityAttributes) -> [SessionActivityCardRow] {
    if rows.isEmpty { return [SessionActivityCardRow(name: attributes.displayName, status: claimLine, phase: phase)] }
    return rows.prefix(SessionActivity.rowLimit).map { row in
      let word = row.status.trimmingCharacters(in: .whitespacesAndNewlines)
      return SessionActivityCardRow(
        name: SessionActivityDisplayName.display(row.name, workspaceShort: attributes.workspaceShort),
        status: Self.phraseTable.contains(word) ? word : Self.phrase(for: row.phase), phase: row.phase)
    }
  }

  private func withQuestionBlock(_ rows: [SessionActivityCardRow]) -> [SessionActivityCardRow] {
    guard phase == .waitingForAnswer, let idx = rows.firstIndex(where: { $0.phase == .waitingForAnswer }) else { return rows }
    let header = questionHeader?.trimmingCharacters(in: .whitespacesAndNewlines)
    let labels = Array(optionLabels.prefix(SessionActivity.optionLabelLimit))
    guard !(header?.isEmpty ?? true) || !labels.isEmpty else { return rows }
    var out = rows; let r = out[idx]
    out[idx] = SessionActivityCardRow(name: r.name, status: r.status, phase: r.phase, questionHeader: (header?.isEmpty ?? true) ? nil : header, optionLabels: labels)
    return out
  }

  public func saysTheSame(as other: SessionActivityState) -> Bool {
    phase == other.phase && statusLine == other.statusLine && questionHeader == other.questionHeader
      && optionLabels == other.optionLabels && runningCount == other.runningCount && rows == other.rows
  }
}

public enum SessionActivityTurnEnd: Codable, Hashable, Sendable { case completed, stopped(String) }

public struct SessionActivityFacts: Sendable, Equatable {
  public let sessions: [RemoteSession]
  public let questions: [QuestionRequest]
  public let link: LinkState
  public let turnEnd: SessionActivityTurnEnd?
  public let liveTurnSessionID: String?
  public let subagentRunningChildIDs: Set<String>
  public let jobs: [JobView]
  public let reach: SessionActivityReach
  public let names: [String: String]

  public init(
    sessions: [RemoteSession], questions: [QuestionRequest], link: LinkState, turnEnd: SessionActivityTurnEnd? = nil,
    liveTurnSessionID: String? = nil, subagentRunningChildIDs: Set<String> = [], jobs: [JobView] = [],
    names: [String: String] = [:], reach: SessionActivityReach = .unknown
  ) {
    self.sessions = sessions; self.questions = questions; self.link = link; self.turnEnd = turnEnd
    self.liveTurnSessionID = liveTurnSessionID; self.subagentRunningChildIDs = subagentRunningChildIDs
    self.jobs = jobs; self.names = names; self.reach = reach
  }
  var run: SessionRun { SessionRun(sessions: sessions, liveTurnSessionID: liveTurnSessionID, subagentRunningChildIDs: subagentRunningChildIDs, jobs: jobs) }
}

public enum SessionActivity {
  public static let freshWindow: TimeInterval = 90
  public static let optionLabelLimit = 2
  public static let rowLimit = 3
  public static let cardCapacity = 1
  public static let runningListThreshold = 2
  public static func tapOpensTheRunningList(_ runningCount: Int) -> Bool { runningCount >= runningListThreshold }

  public static func attributes(for session: RemoteSession, names: [String: String] = [:], startedAt: Date) -> SessionActivityAttributes {
    SessionActivityAttributes(sessionID: session.id, sessionName: Roster.label(for: session, names: names), workspaceShort: Roster.workspaceShortName(session.workspacePath), startedAt: startedAt)
  }

  public static func state(for sessionID: String, from facts: SessionActivityFacts, asOf: Date) -> SessionActivityState {
    if facts.reach.isSilent {
      return SessionActivityState(phase: .unreachable, statusLine: SessionPhaseWord.unreachable.word, asOf: asOf, runningCount: 1)
    }
    let run = facts.run
    let drawn = cardSessions(from: facts, keeping: sessionID)
    let runningCount = max(1, drawn.waiting.count + drawn.running.count)
    let rows = cardRows(drawn, facts: facts, keeping: sessionID)
    guard facts.sessions.contains(where: { $0.id == sessionID }) else {
      return SessionActivityState(phase: .ended, statusLine: "Session closed", asOf: asOf, runningCount: runningCount, rows: rows)
    }
    if let request = waitingQuestion(for: sessionID, in: facts.questions) {
      let answerable: Bool = { if case .live(let p) = facts.link { return p }; return false }()
      let asked = request.questions.first
      return SessionActivityState(
        phase: .waitingForAnswer, statusLine: answerable ? "Waiting for your answer" : "Waiting — not paired",
        questionHeader: trimmed(asked?.header), optionLabels: answerable ? optionLabels(of: asked) : [],
        asOf: asOf, runningCount: runningCount, rows: rows)
    }
    if run.isRunning(sessionID) { return SessionActivityState(phase: .running, statusLine: "Running", asOf: asOf, runningCount: runningCount, rows: rows) }
    if case .stopped(let reason) = facts.turnEnd {
      return SessionActivityState(phase: .failed, statusLine: "Stopped: \(reason)", asOf: asOf, runningCount: runningCount, rows: rows)
    }
    return SessionActivityState(phase: .ended, statusLine: "Turn finished", asOf: asOf, runningCount: runningCount, rows: rows)
  }

  static func cardSessionIDs(from facts: SessionActivityFacts) -> [String] { let d = cardSessions(from: facts, keeping: nil); return d.waiting + d.running }
  static func cardRowIDs(from facts: SessionActivityFacts) -> [String] { cut(cardSessions(from: facts, keeping: nil), keeping: nil) }

  private static func cardSessions(from facts: SessionActivityFacts, keeping kept: String?) -> (waiting: [String], running: [String]) {
    let run = facts.run
    let drawable = facts.sessions.filter { (($0.archived != true && !$0.isSubagent) || $0.id == kept) && run.isRunning($0.id) }
    let drawableIDs = Set(drawable.map(\.id))
    var waiting: [String] = [], running: [String] = [], seen: Set<String> = []
    for req in facts.questions where !req.isContinued && drawableIDs.contains(req.sessionID) && seen.insert(req.sessionID).inserted {
      waiting.append(req.sessionID)
    }
    for s in Roster.ordered(drawable, ordering: .recent, manualOrder: []) where seen.insert(s.id).inserted { running.append(s.id) }
    return (waiting, running)
  }

  private static func cut(_ drawn: (waiting: [String], running: [String]), keeping kept: String?) -> [String] {
    let ids = drawn.waiting + drawn.running
    var rows = (ids.count > rowLimit && drawn.waiting.count >= rowLimit && drawn.running.first != nil)
      ? Array(ids.prefix(rowLimit - 1)) + [drawn.running[0]] : Array(ids.prefix(rowLimit))
    if let kept, ids.contains(kept), !rows.contains(kept) {
      if rows.count >= rowLimit { rows.removeLast() }
      rows.append(kept)
    }
    return rows
  }

  private static func cardRows(_ drawn: (waiting: [String], running: [String]), facts: SessionActivityFacts, keeping kept: String?) -> [SessionActivityRow] {
    cut(drawn, keeping: kept).compactMap { id in
      guard let session = facts.sessions.first(where: { $0.id == id }) else { return nil }
      let phase: SessionActivityState.Phase = waitingQuestion(for: id, in: facts.questions) == nil ? .running : .waitingForAnswer
      return SessionActivityRow(name: Roster.label(for: session, names: facts.names), status: SessionActivityState.phrase(for: phase), phase: phase)
    }
  }

  public static func selection(from facts: SessionActivityFacts) -> [String] {
    let onRoster = Set(facts.sessions.map(\.id))
    var ordered: [String] = [], seen: Set<String> = []
    for req in facts.questions where !req.isContinued && onRoster.contains(req.sessionID) && seen.insert(req.sessionID).inserted {
      ordered.append(req.sessionID)
    }
    let running = facts.run.runningIDs
    for s in Roster.ordered(facts.sessions.filter { running.contains($0.id) }, ordering: .recent, manualOrder: []) where seen.insert(s.id).inserted {
      ordered.append(s.id)
    }
    return ordered
  }

  public static func starting(from facts: SessionActivityFacts, existing: Set<String>, capacity: Int = cardCapacity) -> [String] {
    let room = max(0, capacity - existing.count)
    return room > 0 ? Array(selection(from: facts).filter { !existing.contains($0) }.prefix(room)) : []
  }

  public struct SessionActivityCard: Sendable, Equatable {
    public let activityId, sessionID: String
    public let token: String?
    public let state: SessionActivityCardState
    public init(activityId: String, sessionID: String, token: String?, state: SessionActivityCardState) {
      self.activityId = activityId; self.sessionID = sessionID; self.token = token; self.state = state
    }
  }

  public enum SessionActivityCardState: String, Sendable, Equatable, CaseIterable {
    case active, stale, dismissed, ended
    public var isUp: Bool { self == .active || self == .stale }
  }

  public static func tokensToRegister(_ cards: [SessionActivityCard]) -> [PushRegistration.LiveActivityToken] {
    cards.filter(\.state.isUp).compactMap { c in
      c.token.flatMap { PushRegistration.LiveActivityToken(activityId: c.activityId, token: $0, sessionID: c.sessionID) }
    }.sorted { $0.activityId < $1.activityId }
  }

  public static func cardedSessions(_ cards: [SessionActivityCard]) -> Set<String> { Set(cards.filter(\.state.isUp).map(\.sessionID)) }

  public static func rosterNeededForTurn(turnRunning: Bool, selectedSessionID: String?, sessions: [RemoteSession], cardedSessions: Set<String>) -> Bool {
    guard let selectedSessionID else { return false }
    let running = Roster.runningIDs(sessions)
    if !turnRunning { return cardedSessions.contains(selectedSessionID) && running.contains(selectedSessionID) }
    return !cardedSessions.contains(selectedSessionID) && !running.contains(selectedSessionID)
  }

  private static func waitingQuestion(for sessionID: String, in questions: [QuestionRequest]) -> QuestionRequest? {
    questions.first { $0.sessionID == sessionID && !$0.isContinued }
  }
  private static func optionLabels(of question: RemoteQuestion?) -> [String] {
    Array((question?.options.compactMap { trimmed($0.label) } ?? []).prefix(optionLabelLimit))
  }
  private static func trimmed(_ text: String?) -> String? {
    let t = text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    return t.isEmpty ? nil : t
  }
}

#if os(iOS)
import ActivityKit
extension SessionActivityAttributes: ActivityAttributes { public typealias ContentState = SessionActivityState }
#endif
