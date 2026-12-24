import Foundation
import RemoteKit
import SwiftUI

/// Localized SwiftUI/VoiceOver facade over RemoteKit's WidgetCopy for this extension bundle.
enum WhaleCopy {
  static let locale = Locale(identifier: Bundle.main.preferredLocalizations.first ?? "en")

  enum Punctuation {
    static let clause = "，"
    static let item = "、"
    static let colon = "："
    static let end = "。"
  }

  // MARK: - Stamps

  private static let stampPrefix = String(localized: "As of") + " "

  static func asOf(_ writtenAt: Date) -> Text {
    Text(verbatim: stampPrefix) + Text(writtenAt, format: WidgetCopy.spelled)
  }

  static func stamp(_ writtenAt: Date) -> Text {
    Text(writtenAt, format: WidgetCopy.terse)
  }

  static func spelled(_ writtenAt: Date, now: Date = Date()) -> String {
    WidgetCopy.formatFullRelativeDate(writtenAt, relativeTo: now, locale: locale)
  }

  static func asOfWords(_ writtenAt: Date, now: Date = Date()) -> String {
    stampPrefix + spelled(writtenAt, now: now)
  }

  // MARK: - Counts

  private static func runningClause(_ running: Int) -> String {
    running == 0 ? String(localized: "Nothing running") : String(localized: "\(running) running")
  }

  private static func waitingClause(_ waiting: Int) -> String {
    waiting == 1 ? String(localized: "1 waiting on you") : String(localized: "\(waiting) waiting on you")
  }

  static func sentence(_ counts: WidgetRoster.Counts) -> String {
    switch (counts.running, counts.waiting) {
    case (0, 0): runningClause(0)
    case (let r, 0): runningClause(r)
    case (0, let w): waitingClause(w)
    case (let r, let w): runningClause(r) + Punctuation.clause + waitingClause(w)
    }
  }

  static func compact(_ counts: WidgetRoster.Counts) -> Text {
    Text(verbatim: counts.waiting > 0 ? waitingClause(counts.waiting) : runningClause(counts.running))
  }

  static func counts(_ counts: WidgetRoster.Counts) -> Text {
    Text(verbatim: sentence(counts))
  }

  static func inline(_ counts: WidgetRoster.Counts, writtenAt: Date) -> Text {
    Text(verbatim: sentence(counts) + Punctuation.clause + stampPrefix)
      + Text(writtenAt, format: WidgetCopy.terse)
  }

  static func cornerCount(running: Int, waiting: Int) -> String {
    guard waiting >= 1 else { return runningClause(running) }
    return runningClause(running) + Punctuation.clause + waitingClause(waiting)
  }

  static func cornerLine(_ counts: SessionActivityCounts) -> String {
    cornerCount(running: counts.running, waiting: counts.waiting)
  }

  // MARK: - Empty states, row words, and controls

  static func empty(_ state: WidgetSnapshotState) -> Text {
    Text(verbatim: NSLocalizedString(WidgetCopy.empty(state), comment: ""))
  }

  static func status(_ status: WidgetRow.Status) -> Text {
    Text(verbatim: NSLocalizedString(status.word, comment: ""))
  }

  static func spokenStatus(_ word: String) -> String {
    NSLocalizedString(word, comment: "")
  }

  static func phaseWord(_ word: SessionPhaseWord) -> String {
    NSLocalizedString(word.word, comment: "")
  }

  static func interruptVerb() -> Text {
    Text(verbatim: NSLocalizedString(SessionActivityInterrupt.verb, comment: ""))
  }

  static func interruptLabel(_ target: SessionInterruptTarget) -> Text {
    let name = target.sessionName.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !name.isEmpty else { return interruptVerb() }
    return Text(verbatim: String(format: String(localized: "Interrupt %@"), name))
  }

  // MARK: - Spoken

  private static func phrase(_ counts: WidgetRoster.Counts) -> String {
    guard !counts.isQuiet else { return String(localized: "Nothing running and nothing waiting") }
    var parts: [String] = []
    if counts.running == 1 { parts.append(String(localized: "1 session running")) }
    else if counts.running > 1 { parts.append(String(localized: "\(counts.running) sessions running")) }
    if counts.waiting == 1 { parts.append(String(localized: "1 waiting on you")) }
    else if counts.waiting > 1 { parts.append(String(localized: "\(counts.waiting) waiting on you")) }
    return parts.joined(separator: Punctuation.clause)
  }

  static func spoken(
    _ state: WidgetSnapshotState, counts: WidgetRoster.Counts, now: Date = Date()
  ) -> String {
    let opening = SessionActivityLockFacts.brandName + Punctuation.end
    switch state {
    case .neverWritten, .unreadable, .outdated:
      return opening + NSLocalizedString(WidgetCopy.empty(state), comment: "")
    case .ready(let snapshot):
      let written = Date(timeIntervalSince1970: snapshot.writtenAt / 1000)
      return opening + phrase(counts) + Punctuation.end + asOfWords(written, now: now) + Punctuation.end
    }
  }
}
