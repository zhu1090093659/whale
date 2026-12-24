import Foundation

public enum TurnWatch {
  // MARK: - Thresholds
  static let tickInterval: Duration = .seconds(12)
  static let silenceInterval: Duration = .seconds(720)

  // MARK: - What the wire says
  public enum Phase: Sendable, Equatable {
    case runningTool(name: String?)
    case waitingOnOperator, writing, waitingForFirstOutput
  }
  struct Facts: Sendable, Equatable {
    var linkLive: Bool
    var turnOpen: Bool
    var realigning: Bool
    var phase: Phase
    var silence: Duration
    var acknowledged: Bool
    var interval: Duration
  }
  enum Verdict: Sendable, Equatable {
    case quiet
    case notApplicable(Reason)
    case stalled(TurnStall)
    enum Reason: String, Sendable, Equatable {
      case linkDown, noTurn, realigning, runningTool, waitingOnOperator, acknowledged
    }
  }
  public struct TurnStall: Sendable, Equatable {
    public let phase: Phase
    public let silence: Duration
    public let interval: Duration
    init(phase: Phase, silence: Duration, interval: Duration) {
      self.phase = phase; self.silence = silence; self.interval = interval
    }
  }
  static func verdict(_ facts: Facts) -> Verdict {
    guard facts.linkLive else { return .notApplicable(.linkDown) }
    guard facts.turnOpen else { return .notApplicable(.noTurn) }
    if case .runningTool = facts.phase { return .notApplicable(.runningTool) }
    if facts.phase == .waitingOnOperator { return .notApplicable(.waitingOnOperator) }
    if facts.realigning { return .notApplicable(.realigning) }
    if facts.acknowledged { return .notApplicable(.acknowledged) }
    guard facts.silence > facts.interval else { return .quiet }
    return .stalled(TurnStall(phase: facts.phase, silence: facts.silence, interval: facts.interval))
  }
  static func diagnostic(_ stall: TurnStall) -> String {
    let phase: String
    switch stall.phase {
    case .runningTool(let name): phase = "tool=" + (name ?? "-")
    case .waitingOnOperator: phase = "operator"
    case .writing: phase = "writing"
    case .waitingForFirstOutput: phase = "no-output-yet"
    }
    return "silence=" + String(format: "%.1fs", seconds(stall.silence))
      + " interval=" + String(format: "%.0fs", seconds(stall.interval)) + " phase=" + phase
  }
  static func seconds(_ duration: Duration) -> Double {
    let parts = duration.components
    return Double(parts.seconds) + Double(parts.attoseconds) / 1e18
  }
}

struct TurnActivity: Sendable, Equatable {
  struct OpenCall: Sendable, Equatable {
    let id: String
    let name: String?
  }
  private(set) var openedAt: Date?
  private(set) var lastDeltaAt: Date?
  private(set) var openCalls: [OpenCall] = []
  private(set) var acknowledged = false
  init() {}
  mutating func openTurn(at moment: Date) {
    openedAt = moment; lastDeltaAt = nil; openCalls = []; acknowledged = false
  }
  mutating func closeTurn() {
    openedAt = nil; lastDeltaAt = nil; openCalls = []; acknowledged = false
  }
  mutating func noteDelta(at moment: Date) {
    lastDeltaAt = moment; acknowledged = false
  }
  mutating func noteToolCall(id: String, name: String?) {
    guard !openCalls.contains(where: { $0.id == id }) else { return }
    openCalls.append(OpenCall(id: id, name: name))
  }
  mutating func noteToolResult(id: String) {
    openCalls.removeAll { $0.id == id }
  }
  mutating func acknowledge() { acknowledged = true }
  mutating func restartClock(at moment: Date) {
    guard openedAt != nil else { return }
    openedAt = moment
    if lastDeltaAt != nil { lastDeltaAt = moment }
    acknowledged = false
  }
  func silence(at moment: Date) -> Duration {
    guard let anchor = lastDeltaAt ?? openedAt else { return .zero }
    return .seconds(max(0, moment.timeIntervalSince(anchor)))
  }
  func phase() -> TurnWatch.Phase {
    if let newest = openCalls.last { return .runningTool(name: newest.name) }
    return lastDeltaAt == nil ? .waitingForFirstOutput : .writing
  }
}

public enum TurnWatchText {
  public struct Line: Sendable, Equatable {
    public let title: String
    public let detail: String
    public let interrupt: String
    public let reconnect: String
    public let dismiss: String
  }
  public static func line(_ stall: TurnWatch.TurnStall) -> Line {
    let silent = clock(stall.silence)
    switch stall.phase {
    case .waitingForFirstOutput:
      return Line(
        title: "No answer yet",
        detail: "The turn was accepted and nothing has come back for " + silent + ".",
        interrupt: "Interrupt",
        reconnect: "Reconnect",
        dismiss: "Dismiss")
    default:
      return Line(
        title: "The answer stopped",
        detail: "Nothing has arrived for " + silent + ", and the host has not ended this turn.",
        interrupt: "Interrupt",
        reconnect: "Reconnect",
        dismiss: "Dismiss")
    }
  }
  static func clock(_ duration: Duration) -> String {
    let total = Int(TurnWatch.seconds(duration).rounded(.down))
    return String(format: "%d:%02d", total / 60, total % 60)
  }
}
