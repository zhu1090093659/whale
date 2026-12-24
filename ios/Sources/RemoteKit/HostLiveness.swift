import Foundation

public enum SessionActivityReach: Sendable, Equatable, Hashable {
  case unknown
  case answered(Date)
  case silent(Date)
  public var isSilent: Bool {
    if case .silent = self { return true }
    return false
  }
  public var answeredAt: Date? {
    if case .answered(let at) = self { return at }
    return nil
  }
  public var label: String {
    switch self {
    case .unknown: return "unknown"
    case .answered: return "answered"
    case .silent: return "silent"
    }
  }
}

public enum HostAnswer: Sendable, Equatable {
  case answered, noAnswer, inconclusive
  public init(kind: LinkFailure.Kind) {
    switch kind {
    case .unauthorized, .refused: self = .answered
    case .dns, .tls: self = .inconclusive
    case .unreachable, .routeMissing, .upgradeRejected, .unknown: self = .noAnswer
    }
  }
}

public enum HostLiveness {
  public static let freshFor: TimeInterval = 30
  public static let handshakeDeadline: TimeInterval = 8
  public static let attemptsPerRound = 2
  public static let retryGapMilliseconds = 1_500
  public static func reach(
    linkIsLive: Bool,
    now: Date,
    lastAnsweredAt: Date?,
    lastRound: SessionActivityReach
  ) -> SessionActivityReach {
    if linkIsLive { return .answered(now) }
    if let lastAnsweredAt, now.timeIntervalSince(lastAnsweredAt) < freshFor { return .answered(lastAnsweredAt) }
    if case .silent(let at) = lastRound, at >= (lastAnsweredAt ?? .distantPast) { return .silent(at) }
    return .unknown
  }
  public static func needsRound(
    linkIsLive: Bool,
    now: Date,
    lastAnsweredAt: Date?,
    lastRound: SessionActivityReach
  ) -> Bool {
    if linkIsLive { return false }
    if let lastAnsweredAt, now.timeIntervalSince(lastAnsweredAt) < freshFor { return false }
    if case .silent(let at) = lastRound, now.timeIntervalSince(at) < freshFor { return false }
    return true
  }
  public static func tickNeedsAPass(linkIsLive: Bool, hasCard: Bool) -> Bool { !linkIsLive && hasCard }
  @MainActor
  public static func round(
    now: Date = Date(),
    ask: @MainActor () async -> HostAnswer
  ) async -> SessionActivityReach {
    var everyAnswerWasSilence = true
    for attempt in 1...attemptsPerRound {
      if attempt > 1 { try? await Task.sleep(for: .milliseconds(retryGapMilliseconds)) }
      if Task.isCancelled { return .unknown }
      switch await ask() {
      case .answered: return .answered(now)
      case .noAnswer: continue
      case .inconclusive: everyAnswerWasSilence = false
      }
    }
    return everyAnswerWasSilence ? .silent(now) : .unknown
  }
}
