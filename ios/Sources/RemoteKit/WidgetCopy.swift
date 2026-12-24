import Foundation

public enum WidgetCopy {
  public static let locale = Locale(identifier: "en_US")

  // MARK: - The stamp
  public static let asOfPrefix = "As of "
  public static var spelled: Date.RelativeFormatStyle {
    Date.RelativeFormatStyle(presentation: .named, unitsStyle: .wide).locale(locale)
  }
  public static var terse: Date.RelativeFormatStyle {
    Date.RelativeFormatStyle(presentation: .named, unitsStyle: .abbreviated).locale(locale)
  }
  public static func asOf(_ writtenAt: Date) -> String { asOfPrefix + spelled.format(writtenAt) }
  public static func stamp(_ writtenAt: Date) -> String { terse.format(writtenAt) }

  // MARK: - Empty states
  public static let neverWritten = "Open Whale once to fill this in."
  public static let unreadable = "Whale can't read its snapshot. Open Whale to write a new one."
  public static let outdated = "Whale's snapshot came from a newer build. Open Whale to rewrite it."
  public static let noSessions = "No sessions yet."
  public static func empty(_ state: WidgetSnapshotState) -> String {
    switch state {
    case .neverWritten: neverWritten
    case .unreadable: unreadable
    case .outdated: outdated
    case .ready: noSessions
    }
  }

  // MARK: - Counts
  private static func runningClause(_ running: Int) -> String { running == 0 ? "Nothing running" : "\(running) running" }
  private static func waitingClause(_ waiting: Int, withOnYou: Bool) -> String {
    withOnYou ? "\(waiting) waiting on you" : "\(waiting) waiting"
  }
  public static func counts(_ counts: WidgetRoster.Counts) -> String {
    switch (counts.running, counts.waiting) {
    case (0, 0): runningClause(0)
    case (let running, 0): runningClause(running)
    case (0, let waiting): waitingClause(waiting, withOnYou: true)
    case (let running, let waiting): runningClause(running) + " · " + waitingClause(waiting, withOnYou: false)
    }
  }
  public static func compactCounts(_ counts: WidgetRoster.Counts) -> String {
    counts.waiting > 0
      ? waitingClause(counts.waiting, withOnYou: false)
      : runningClause(counts.running)
  }
  public static func inlinePrefix(_ counts: WidgetRoster.Counts) -> String {
    switch (counts.running, counts.waiting) {
    case (0, 0): "Nothing running · as of "
    case (let running, 0): "\(running) running · as of "
    case (0, let waiting): "\(waiting) waiting · as of "
    case (let running, let waiting): "\(running) running · \(waiting) waiting · as of "
    }
  }
  public static func inline(_ counts: WidgetRoster.Counts, writtenAt: Date) -> String {
    inlinePrefix(counts) + terse.format(writtenAt)
  }

  // MARK: - Spoken
  public static func spoken(
    _ state: WidgetSnapshotState, counts: WidgetRoster.Counts, now: Date = Date()
  ) -> String {
    switch state {
    case .neverWritten: return "Whale. \(neverWritten)"
    case .unreadable: return "Whale. \(unreadable)"
    case .outdated: return "Whale. \(outdated)"
    case .ready(let snapshot):
      let written = Date(timeIntervalSince1970: snapshot.writtenAt / 1000)
      return "Whale. \(phrase(counts)). As of \(spokenDate(written, now: now))."
    }
  }
  private static func phrase(_ counts: WidgetRoster.Counts) -> String {
    guard !counts.isQuiet else { return "Nothing running and nothing waiting" }
    var parts: [String] = []
    if counts.running == 1 { parts.append("1 session running") }
    if counts.running > 1 { parts.append("\(counts.running) sessions running") }
    if counts.waiting == 1 { parts.append("1 waiting on you") }
    if counts.waiting > 1 { parts.append("\(counts.waiting) waiting on you") }
    return parts.joined(separator: ", ")
  }
  private final class RelativeFormatterCache: @unchecked Sendable {
    private let lock = NSLock()
    private var fullByLocale: [String: RelativeDateTimeFormatter] = [:]
    func localizedFull(for writtenAt: Date, relativeTo now: Date, locale: Locale) -> String {
      lock.lock()
      defer { lock.unlock() }
      let key = locale.identifier
      let formatter: RelativeDateTimeFormatter
      if let cached = fullByLocale[key] {
        formatter = cached
      } else {
        let created = RelativeDateTimeFormatter()
        created.locale = locale; created.unitsStyle = .full; fullByLocale[key] = created; formatter = created
      }
      return formatter.localizedString(for: writtenAt, relativeTo: now)
    }
  }
  private static let relativeCache = RelativeFormatterCache()
  public static func formatFullRelativeDate(
    _ writtenAt: Date,
    relativeTo now: Date,
    locale: Locale = WidgetCopy.locale
  ) -> String { relativeCache.localizedFull(for: writtenAt, relativeTo: now, locale: locale) }
  private static func spokenDate(_ writtenAt: Date, now: Date) -> String {
    formatFullRelativeDate(writtenAt, relativeTo: now, locale: locale)
  }
}
