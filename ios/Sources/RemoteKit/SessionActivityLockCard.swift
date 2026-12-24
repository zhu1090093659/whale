import CoreGraphics
import Foundation

public enum SessionActivityClaim: Hashable, Sendable {
  case status(_ line: String, emphasised: Bool)
  case asOf(_ date: Date)
}

public struct SessionActivityLockFacts: Hashable, Sendable {
  public enum Corner: Hashable, Sendable {
    case timer(since: Date)
    case count(line: String, emphasised: Bool)
    case asOf(_ date: Date)
  }
  public static let brandName = "Whale"
  public var brand: String { Self.brandName }
  public let corner: Corner
  public let rows: [SessionActivityCardRow]
  public init(
    attributes: SessionActivityAttributes,
    state: SessionActivityState,
    isStale: Bool,
    countLine: @escaping SessionActivityCountLookup = SessionActivityCountLines.english
  ) {
    self.rows = state.cardRows(attributes: attributes, isStale: isStale)
    if isStale {
      self.corner = .asOf(state.asOf)
      return
    }
    let waiting = max(
      self.rows.filter { $0.phase == .waitingForAnswer }.count,
      state.phase == .waitingForAnswer ? 1 : 0)
    guard let counts = Self.counts(running: state.runningCount, waiting: waiting) else {
      self.corner = .timer(since: attributes.startedAt)
      return
    }
    self.corner = .count(line: countLine(counts), emphasised: counts.waiting >= 1)
  }
  static func counts(running: Int, waiting: Int) -> SessionActivityCounts? {
    running >= 2 ? SessionActivityCounts(running: running, waiting: waiting) : nil
  }
  static func countLine(running: Int, waiting: Int) -> String {
    guard let counts = counts(running: running, waiting: waiting) else { return "" }
    return SessionActivityCountLines.english(counts)
  }
}

public struct SessionActivityIslandFacts: Hashable, Sendable {
  public let name: String
  public let claim: SessionActivityClaim
  public init(attributes: SessionActivityAttributes, state: SessionActivityState, isStale: Bool) {
    self.name = attributes.displayName; self.claim = isStale
      ? .asOf(state.asOf)
      : .status(state.claimLine, emphasised: state.phase == .waitingForAnswer)
  }
}

public enum SessionActivityLockMetrics {
  public static let mark: CGFloat = 18
  public static let markCornerRadius: CGFloat = 5
  public static let markSpacing: CGFloat = 6
  public static let brand: CGFloat = 13
  public static let count: CGFloat = 11
  public static let clock: CGFloat = 15
  public static let clockWidth: CGFloat = 64
  public static let rowName: CGFloat = 15
  public static let rowStatus: CGFloat = 13
  public static let question: CGFloat = 13
  public static let verticalPadding: CGFloat = 17
  public static let horizontalPadding: CGFloat = 15
  public static let bandSpacing: CGFloat = 6
  public static let lineSpacing: CGFloat = 2
  public static let rowSpacing: CGFloat = 8
  public static let optionSpacing: CGFloat = 10
}

public enum SessionActivityLockTint {
  public static let brandRed: CGFloat = 65.0 / 255.0
  public static let brandGreen: CGFloat = 118.0 / 255.0
  public static let brandBlue: CGFloat = 230.0 / 255.0
  public static let lightAlpha: CGFloat = 0.08
  public static let darkAlpha: CGFloat = 0.16
}

public enum SessionActivityIslandMetrics {
  public enum Expanded {
    public static let name: CGFloat = 13
    public static let status: CGFloat = 11
    public static let lineSpacing: CGFloat = 0
    public static let verticalPadding: CGFloat = 1
    public static let badge: CGFloat = 17
    public static let badgeSpacing: CGFloat = 6
    public static let clockWidth: CGFloat = 56
    public static let heightBudget: CGFloat = 32
  }
  public enum Compact {
    public static let name: CGFloat = 12
    public static let timer: CGFloat = 12
    public static let count: CGFloat = 15
    public static let stamp: CGFloat = 11
    public static let badge: CGFloat = 17
    public static let badgeSpacing: CGFloat = 6
    public static let clockWidth: CGFloat = 56
  }
  public enum Minimal {
    public static let mark: CGFloat = 14
  }
}
