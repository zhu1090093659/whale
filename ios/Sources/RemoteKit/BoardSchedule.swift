import Foundation

public enum BoardWeekday: Int, Sendable, CaseIterable, Hashable {
  case sunday = 0
  case monday, tuesday, wednesday, thursday, friday, saturday
  public var cronField: String { String(rawValue) }
  public var title: String {
    switch self {
    case .sunday: "Sunday"
    case .monday: "Monday"
    case .tuesday: "Tuesday"
    case .wednesday: "Wednesday"
    case .thursday: "Thursday"
    case .friday: "Friday"
    case .saturday: "Saturday"
    }
  }
}

public struct BoardSchedulePreset: Sendable, Equatable {
  public let weekday: BoardWeekday?
  public let hour: Int
  public let minute: Int
  public let at: Int?
  private init(weekday: BoardWeekday?, hour: Int, minute: Int, at: Int?) {
    self.weekday = weekday; self.hour = hour; self.minute = minute; self.at = at
  }
  public static func daily(hour: Int, minute: Int) -> BoardSchedulePreset? {
    guard isClock(hour: hour, minute: minute) else { return nil }
    return BoardSchedulePreset(weekday: nil, hour: hour, minute: minute, at: nil)
  }
  public static func weekly(_ weekday: BoardWeekday, hour: Int, minute: Int) -> BoardSchedulePreset? {
    guard isClock(hour: hour, minute: minute) else { return nil }
    return BoardSchedulePreset(weekday: weekday, hour: hour, minute: minute, at: nil)
  }
  public static func once(atMilliseconds: Int) -> BoardSchedulePreset {
    BoardSchedulePreset(weekday: nil, hour: 0, minute: 0, at: atMilliseconds)
  }
  public var isOnce: Bool { at != nil }
  public var mode: String { isOnce ? "once" : "cron" }
  public var cron: String? {
    guard !isOnce else { return nil }
    let dayOfWeek = weekday?.cronField ?? "*"
    return "\(minute) \(hour) * * \(dayOfWeek)"
  }
  public func patch(enabled: Bool = true, timeZone: String? = nil, maxRuns: Int? = nil) -> BoardSchedulePatch {
    BoardSchedulePatch(
      enabled: enabled, mode: mode, cron: cron, at: at, timeZone: timeZone, maxRuns: isOnce ? nil : maxRuns
    )
  }
  public func rule(enabled: Bool = true, timeZone: String? = nil, maxRuns: Int? = nil) -> BoardScheduleRule {
    BoardScheduleRule(
      enabled: enabled, mode: mode, cron: cron, at: at, timeZone: timeZone, maxRuns: isOnce ? nil : maxRuns
    )
  }
  private static func isClock(hour: Int, minute: Int) -> Bool { (0...23).contains(hour) && (0...59).contains(minute) }
}

public struct BoardSchedulePatch: Sendable, Equatable {
  public var enabled: Bool?
  public var mode: String?
  public var cron: String?
  public var at: Int?
  public var timeZone: String?
  public var maxRuns: Int?
  public init(
    enabled: Bool? = nil,
    mode: String? = nil,
    cron: String? = nil,
    at: Int? = nil,
    timeZone: String? = nil,
    maxRuns: Int? = nil
  ) {
    self.enabled = enabled; self.mode = mode; self.cron = cron; self.at = at; self.timeZone = timeZone
    self.maxRuns = maxRuns
  }
  public static func enabled(_ value: Bool) -> BoardSchedulePatch { BoardSchedulePatch(enabled: value) }
  public var isEmpty: Bool {
    enabled == nil && mode == nil && cron == nil && at == nil && timeZone == nil && maxRuns == nil
  }
  public var json: JSONValue {
    var object: [String: JSONValue] = [:]
    if let enabled { object["enabled"] = .bool(enabled) }
    if let mode { object["mode"] = .string(mode) }
    if let cron { object["cron"] = .string(cron) }
    if let at { object["at"] = .int(at) }
    if let timeZone { object["timeZone"] = .string(timeZone) }
    if let maxRuns { object["maxRuns"] = .int(maxRuns) }
    return .object(object)
  }
}

public struct BoardScheduleRule: Sendable, Equatable {
  public var enabled: Bool
  public var mode: String?
  public var cron: String?
  public var at: Int?
  public var timeZone: String?
  public var maxRuns: Int?
  public init(
    enabled: Bool,
    mode: String? = nil,
    cron: String? = nil,
    at: Int? = nil,
    timeZone: String? = nil,
    maxRuns: Int? = nil
  ) {
    self.enabled = enabled; self.mode = mode; self.cron = cron; self.at = at; self.timeZone = timeZone
    self.maxRuns = maxRuns
  }
  public var json: JSONValue {
    var object: [String: JSONValue] = ["enabled": .bool(enabled)]
    if let mode { object["mode"] = .string(mode) }
    if let cron { object["cron"] = .string(cron) }
    if let at { object["at"] = .int(at) }
    if let timeZone { object["timeZone"] = .string(timeZone) }
    if let maxRuns { object["maxRuns"] = .int(maxRuns) }
    return .object(object)
  }
}
