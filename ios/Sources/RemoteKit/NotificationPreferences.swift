import Foundation

public struct NotificationPreferences: Codable, Sendable, Equatable {
  public enum Tier: String, Codable, Sendable, CaseIterable {
    case all
    case decisionsOnly = "decisions"
    public var word: String {
      switch self {
      case .all: return "Everything"
      case .decisionsOnly: return "Only questions and approvals"
      }
    }
  }
  public struct QuietHours: Codable, Sendable, Equatable {
    public var isEnabled: Bool
    public var startMinute: Int
    public var endMinute: Int
    public init(isEnabled: Bool = false, startMinute: Int = 22 * 60, endMinute: Int = 7 * 60) {
      self.isEnabled = isEnabled; self.startMinute = Self.clamp(startMinute); self.endMinute = Self.clamp(endMinute)
    }
    private static func clamp(_ minute: Int) -> Int { min(max(minute, 0), 24 * 60 - 1) }
    public func isActive(at date: Date, calendar: Calendar = .current) -> Bool {
      guard isEnabled, startMinute != endMinute else { return false }
      let minute = Self.minuteOfDay(date, calendar: calendar)
      if startMinute < endMinute { return minute >= startMinute && minute < endMinute }
      return minute >= startMinute || minute < endMinute
    }
    public func nextEnd(after date: Date, calendar: Calendar = .current) -> Date? {
      guard isActive(at: date, calendar: calendar) else { return nil }
      let startOfDay = calendar.startOfDay(for: date)
      let today = calendar.date(byAdding: .minute, value: endMinute, to: startOfDay)
      let minute = Self.minuteOfDay(date, calendar: calendar)
      if minute < endMinute, let today { return today }
      return today.flatMap { calendar.date(byAdding: .day, value: 1, to: $0) }
    }
    public static func minuteOfDay(_ date: Date, calendar: Calendar = .current) -> Int {
      let parts = calendar.dateComponents([.hour, .minute], from: date)
      return (parts.hour ?? 0) * 60 + (parts.minute ?? 0)
    }
    public static func clock(_ minute: Int) -> String {
      String(format: "%02d:%02d", clamp(minute) / 60, clamp(minute) % 60)
    }
    public var clockRange: String { Self.clock(startMinute) + "–" + Self.clock(endMinute) }
  }
  public var tier: Tier
  public var mutedSessionIDs: Set<String>
  public var quietHours: QuietHours
  public init(
    tier: Tier = .all,
    mutedSessionIDs: Set<String> = [],
    quietHours: QuietHours = QuietHours()
  ) { self.tier = tier; self.mutedSessionIDs = mutedSessionIDs; self.quietHours = quietHours }
  public static let standard = NotificationPreferences()

  // MARK: - Mute
  public func isMuted(_ sessionID: String) -> Bool { mutedSessionIDs.contains(sessionID) }
  public func mutedCount() -> Int { mutedSessionIDs.count }
  public mutating func setMuted(_ muted: Bool, sessionID: String) {
    let id = sessionID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !id.isEmpty else { return }
    if muted {
      mutedSessionIDs.insert(id)
    } else { mutedSessionIDs.remove(id) }
  }
  public mutating func unmuteAll() { mutedSessionIDs.removeAll() }

  // MARK: - Saved form
  private enum CodingKeys: String, CodingKey {
    case tier, mutedSessions, quietHours
  }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    tier = try box.decodeIfPresent(Tier.self, forKey: .tier) ?? NotificationPreferences.standard.tier
    mutedSessionIDs = Set(try box.decodeIfPresent([String].self, forKey: .mutedSessions) ?? [])
    quietHours = try box.decodeIfPresent(QuietHours.self, forKey: .quietHours) ?? .init()
  }
  public func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(tier, forKey: .tier)
    try box.encode(mutedSessionIDs.sorted(), forKey: .mutedSessions)
    try box.encode(quietHours, forKey: .quietHours)
  }
}

public struct NotificationPreferencesStore: Sendable {
  public static let defaultsKey = "WhaleNotificationPreferences"
  public static let shared = NotificationPreferencesStore()
  private let suiteName: String?
  public init(suiteName: String? = SharedSnapshot.appGroupID) { self.suiteName = suiteName }
  private var defaults: UserDefaults {
    guard let suiteName, let suite = UserDefaults(suiteName: suiteName) else { return .standard }
    return suite
  }
  public func read() -> NotificationPreferences {
    guard let data = defaults.data(forKey: Self.defaultsKey),
          let decoded = try? JSONDecoder().decode(NotificationPreferences.self, from: data)
    else { return .standard }
    return decoded
  }
  public func write(_ preferences: NotificationPreferences) {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    guard let data = try? encoder.encode(preferences) else { return }
    defaults.set(data, forKey: Self.defaultsKey)
  }
  @discardableResult
  public func update(_ body: (inout NotificationPreferences) -> Void) -> NotificationPreferences {
    var preferences = read()
    body(&preferences)
    write(preferences)
    return preferences
  }
}
