import Foundation
import RemoteKit
import SwiftUI
enum BoardFilter: String, CaseIterable, Identifiable {
  case all
  case todo
  case running
  case done
  case failed
  case archived
  var id: String { rawValue }
  var title: String {
    switch self {
    case .all: return String(localized: "All")
    case .todo: return String(localized: "To do")
    case .running: return String(localized: "Running")
    case .done: return String(localized: "Done")
    case .failed: return String(localized: "Failed")
    case .archived: return String(localized: "Archived")
    }
  }
  var column: BoardColumn? {
    switch self {
    case .all, .archived: return nil
    case .todo: return .todo
    case .running: return .running
    case .done: return .done
    case .failed: return .failed
    }
  }
  var includesArchive: Bool { self == .archived }
}
enum BoardFacts {
  static func cards(groups: [BoardGroup], filter: BoardFilter, showsSubtasks: Bool) -> [BoardTask] {
    slice(groups: groups, filter: filter)
      .filter { showsSubtasks || !isSubtask($0) }
  }
  static func hiddenSubtaskCount(groups: [BoardGroup], filter: BoardFilter) -> Int {
    slice(groups: groups, filter: filter).filter(isSubtask).count
  }
  private static func slice(groups: [BoardGroup], filter: BoardFilter) -> [BoardTask] {
    switch filter {
    case .archived: return groups.flatMap(\.tasks).filter(\.isArchived)
    case .all: return groups.flatMap(\.tasks).filter(\.isOnBoard)
    default:
      guard let column = filter.column else { return [] }
      return groups.first { $0.column == column }?.tasks ?? []
    }
  }
  static func counts(_ snapshot: BoardSnapshot?, showsSubtasks: Bool) -> [BoardFilter: Int] {
    let tasks = snapshot?.tasks ?? []
    let counted = showsSubtasks ? tasks : tasks.filter { !isSubtask($0) }
    let onBoard = counted.filter(\.isOnBoard)
    var counts: [BoardFilter: Int] = [:]
    counts[.all] = onBoard.count
    for filter in BoardFilter.allCases where filter.column != nil {
      counts[filter] = onBoard.filter { $0.column == filter.column }.count
    }
    counts[.archived] = counted.filter(\.isArchived).count
    return counts
  }
  static func isSubtask(_ task: BoardTask) -> Bool {
    guard let parent = task.parentID else { return false }
    return !parent.isEmpty
  }
  static func childCounts(_ snapshot: BoardSnapshot?) -> [String: Int] {
    var counts: [String: Int] = [:]
    for task in snapshot?.tasks ?? [] {
      guard let parent = task.parentID, !parent.isEmpty else { continue }
      counts[parent, default: 0] += 1
    }
    return counts
  }
  static func launch(_ task: BoardTask) -> BoardAction? {
    guard !task.isArchived, !task.hasOpenExecution else { return nil }
    return task.executions.isEmpty ? .run(taskID: task.id) : .rerun(taskID: task.id)
  }
  static func launchTitle(_ task: BoardTask) -> String {
    task.executions.isEmpty ? String(localized: "Run") : String(localized: "Rerun")
  }
  static func launchRefusal(_ task: BoardTask) -> String? {
    if task.isArchived { return String(localized: "This card is archived. Restore it before running it again.") }
    if task.hasOpenExecution { return String(localized: "An execution is still open on this card. The host refuses a second launch.") }
    return nil
  }
  static func role(_ column: BoardColumn?) -> DSStatusRole {
    switch column {
    case .backlog: return .neutral
    case .todo: return .accent
    case .running: return .running
    case .done: return .ok
    case .failed: return .danger
    case nil: return .neutral
    }
  }
  static func date(_ milliseconds: Int?) -> Date? {
    guard let milliseconds else { return nil }
    return Date(timeIntervalSince1970: Double(milliseconds) / 1000)
  }
  static func relative(_ milliseconds: Int?) -> String? {
    guard let date = date(milliseconds) else { return nil }
    return DSRelativeTime.string(date)
  }
  static func timestamp(_ milliseconds: Int?) -> String? {
    guard let date = date(milliseconds) else { return nil }
    return DSRelativeTime.stamp(date)
  }
  static func tagCandidates(_ snapshot: BoardSnapshot?) -> [String] {
    let tasks = snapshot?.tasks ?? []
    let names = Set(tasks.flatMap { $0.tags.map(\.name) })
    return names.sorted { $0.localizedCaseInsensitiveCompare($1) == .orderedAscending }
  }
  static func scheduleSummary(_ schedule: BoardSchedule) -> String {
    if schedule.isOnce {
      let when = timestamp(schedule.at) ?? String(localized: "an unreadable instant")
      return String(localized: "Once, \(when)")
    }
    let fields = (schedule.cron ?? "").split(separator: " ").map(String.init)
    guard fields.count == 5, fields[2] == "*", fields[3] == "*",
          let minute = Int(fields[0]), let hour = Int(fields[1]) else {
      return String(localized: "Cron \(schedule.cron ?? "unknown")")
    }
    let clock = String(format: "%02d:%02d", hour, minute)
    if fields[4] == "*" { return String(localized: "Every day at \(clock)") }
    if let raw = Int(fields[4]), let weekday = BoardWeekday(rawValue: raw) {
      return String(localized: "Every \(NSLocalizedString(weekday.title, comment: "")) at \(clock)")
    }
    return String(localized: "Cron \(schedule.cron ?? "unknown")")
  }
  static func scheduleState(_ schedule: BoardSchedule) -> (text: String, role: DSStatusRole) {
    if let reason = schedule.endedReason, schedule.endedAt != nil {
      return (String(format: NSLocalizedString("Ended: %@", comment: ""), reason), .neutral)
    }
    if schedule.isExhausted { return (String(localized: "Finished its runs"), .neutral) }
    if !schedule.enabled { return (String(localized: "Off"), .neutral) }
    return (String(localized: "On"), .ok)
  }
  static func scheduleBudget(_ schedule: BoardSchedule) -> String {
    guard let budget = schedule.runBudget else {
      return String(format: NSLocalizedString("%lld runs, no cap", comment: ""), schedule.runCount)
    }
    return String(format: NSLocalizedString("%1$lld of %2$lld runs", comment: ""), schedule.runCount, budget)
  }
  static func attemptOutcome(_ attempt: BoardVerificationAttempt) -> (text: String, role: DSStatusRole) {
    if let error = attempt.error, !error.isEmpty {
      return (String(format: NSLocalizedString("No verdict: %@", comment: ""), error), .warning)
    }
    if let reason = attempt.invalidReason, !reason.isEmpty {
      return (String(format: NSLocalizedString("Invalid: %@", comment: ""), reason), .danger)
    }
    return attempt.passed
      ? (String(localized: "Passed"), .ok)
      : (String(localized: "Failed"), .danger)
  }
}
@MainActor
enum BoardHaptics {
  static func impact() {
    let generator = UIImpactFeedbackGenerator(style: .light)
    generator.impactOccurred()
  }
  static func notify(succeeded: Bool) {
    let generator = UINotificationFeedbackGenerator()
    generator.notificationOccurred(succeeded ? .success : .error)
  }
}
