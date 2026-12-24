import Foundation

public enum NotificationEvent: String, Sendable, CaseIterable {
  case turnEnd = "turn-end"
  case turnError = "turn-error"
  case question, approval
  public init?(st raw: String?) {
    guard let raw, let event = NotificationEvent(rawValue: raw) else { return nil }
    self = event
  }
  public var needsDecision: Bool {
    switch self {
    case .question, .approval: return true
    case .turnEnd, .turnError: return false
    }
  }
}

public enum NotificationPolicy {
  public enum Subject: Sendable, Equatable {
    case event(NotificationEvent)
    case ungoverned
    public init(st raw: String?) {
      guard let event = NotificationEvent(st: raw) else { self = .ungoverned; return }
      self = .event(event)
    }
  }
  public enum Verdict: Sendable, Equatable {
    case present
    case suppressed(Reason)
    public enum Reason: String, Sendable, Equatable {
      case mutedSession, quietHours, decisionsOnly
    }
    public var isPresented: Bool {
      if case .present = self { return true }
      return false
    }
    public var reason: Reason? {
      if case .suppressed(let reason) = self { return reason }
      return nil
    }
  }
  public static func verdict(
    _ preferences: NotificationPreferences,
    sessionID: String?,
    subject: Subject,
    at date: Date = Date(),
    calendar: Calendar = .current
  ) -> Verdict {
    guard case .event(let event) = subject else { return .present }
    if let sessionID, preferences.isMuted(sessionID) { return .suppressed(.mutedSession) }
    guard !event.needsDecision else { return .present }
    if preferences.quietHours.isActive(at: date, calendar: calendar) { return .suppressed(.quietHours) }
    if preferences.tier == .decisionsOnly { return .suppressed(.decisionsOnly) }
    return .present
  }
}

public struct NotificationDeliveryState: Sendable, Equatable {
  public let tierWord: String
  public let isQuietNow: Bool
  public let quietEndsAt: String?
  public let quietRange: String?
  public let mutedCount: Int
  public init(
    _ preferences: NotificationPreferences,
    at date: Date = Date(),
    calendar: Calendar = .current
  ) {
    tierWord = preferences.tier.word
    let quiet = preferences.quietHours
    let end = quiet.nextEnd(after: date, calendar: calendar)
    isQuietNow = end != nil
    quietEndsAt = end.map { NotificationPreferences.QuietHours.clock(
      NotificationPreferences.QuietHours.minuteOfDay($0, calendar: calendar)) }
    quietRange = quiet.isEnabled ? quiet.clockRange : nil; mutedCount = preferences.mutedCount()
  }
  public var deliveryLine: String {
    guard let quietEndsAt else { return tierWord }
    return tierWord + " · quiet until " + quietEndsAt
  }
  public var quietLine: String {
    guard let quietRange else { return "Off" }
    guard let quietEndsAt else { return "Quiet " + quietRange }
    return "Quiet until " + quietEndsAt
  }
  public var mutedLine: String {
    switch mutedCount {
    case 0: return "None"
    case 1: return "1 session"
    default: return "\(mutedCount) sessions"
    }
  }
}
