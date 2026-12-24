import CoreGraphics
import Foundation

public enum WidgetSnapshotState: Equatable, Sendable {
  case neverWritten, unreadable, outdated
  case ready(SharedSnapshot)
}

extension WidgetSnapshotState {
  public var snapshot: SharedSnapshot? {
    guard case .ready(let snapshot) = self else { return nil }
    return snapshot
  }
  public var writtenAt: Date? {
    snapshot.map { Date(timeIntervalSince1970: $0.writtenAt / 1000) }
  }
  public var isFault: Bool {
    switch self {
    case .neverWritten, .ready: false
    case .unreadable, .outdated: true
    }
  }
}

public enum WidgetSnapshotReader {
  public static func read(
    _ store: SharedSnapshotStore = SharedSnapshotStore()
  ) -> WidgetSnapshotState {
    do {
      guard let snapshot = try store.read() else { return .neverWritten }
      return .ready(snapshot)
    } catch SharedSnapshotStore.Failure.unsupportedVersion(_, _) {
      return .outdated
    } catch { return .unreadable }
  }
}

public struct WidgetRow: Identifiable, Equatable, Sendable {
  public enum Status: Equatable, Sendable {
    case running, waiting, idle
    public var word: String {
      switch self {
      case .running: "running"
      case .waiting: "waiting"
      case .idle: "idle"
      }
    }
  }
  public let id: String
  public let name: String
  public let status: Status
  public let url: URL
  public init(id: String, name: String, status: Status, url: URL) {
    self.id = id; self.name = name; self.status = status; self.url = url
  }
}

public enum WidgetRoster {
  public struct Counts: Equatable, Sendable {
    public let running: Int
    public let waiting: Int
    public init(_ rows: [WidgetRow]) {
      running = rows.count { $0.status == .running }
      waiting = rows.count { $0.status == .waiting }
    }
    public var isQuiet: Bool { running == 0 && waiting == 0 }
  }
  public static func rows(_ snapshot: SharedSnapshot) -> [WidgetRow] {
    let waiting = Set(snapshot.questions.map(\.sessionID))
    var runningRows: [WidgetRow] = []
    var waitingRows: [WidgetRow] = []
    var idleRows: [WidgetRow] = []
    for session in snapshot.sessions {
      let status: WidgetRow.Status = session.agentRunning
        ? .running
        : (waiting.contains(session.id) ? .waiting : .idle)
      guard let url = ShortcutLink.session(session.id) else { continue }
      let row = WidgetRow(
        id: session.id,
        name: session.name,
        status: status,
        url: url)
      switch status {
      case .running: runningRows.append(row)
      case .waiting: waitingRows.append(row)
      case .idle: idleRows.append(row)
      }
    }
    return runningRows + waitingRows + idleRows
  }
  public static func top(_ rows: [WidgetRow], limit: Int) -> [WidgetRow] {
    guard limit > 0 else { return [] }
    return Array(rows.prefix(limit))
  }
  public enum Family: String, Sendable {
    case medium, small, lockRectangle
  }
  public static func rowLimit(for family: Family) -> Int {
    switch family {
    case .medium: WidgetRosterMetrics.mediumRows
    case .small: WidgetRosterMetrics.smallRows
    case .lockRectangle: WidgetRosterMetrics.lockRectangleRows
    }
  }
}

public enum WidgetRosterMetrics {
  // MARK: - The three steps
  public static let summary: CGFloat = SessionActivityLockMetrics.rowName
  public static let name: CGFloat = SessionActivityLockMetrics.brand
  public static let status: CGFloat = SessionActivityLockMetrics.count

  // MARK: - Line boxes and rhythm
  public static let lineBoxFactor: CGFloat = 1.2
  public static func lineBox(_ size: CGFloat) -> CGFloat { (size * lineBoxFactor).rounded(.up) }
  public static var rowHeight: CGFloat { lineBox(name) }
  public static let dot: CGFloat = 6
  public static let dotSpacing: CGFloat = SessionActivityLockMetrics.markSpacing
  public static let lineSpacing: CGFloat = SessionActivityLockMetrics.lineSpacing
  public static let rowSpacing: CGFloat = 5
  public static let headerSpacing: CGFloat = SessionActivityLockMetrics.bandSpacing
  public static let footerSpacing: CGFloat = 8

  // MARK: - The room
  public static let cardHeight: CGFloat = 162.7
  public static let cardInset: CGFloat = 16
  public static func contentHeight(for family: WidgetRoster.Family) -> CGFloat? {
    switch family {
    case .medium, .small: cardHeight - 2 * cardInset
    case .lockRectangle: nil
    }
  }

  // MARK: - The row counts, and the arithmetic that gives them
  public static let mediumRows = 4
  public static let smallRows = 2
  public static let lockRectangleRows = 2
  public static func listHeight(_ rows: Int) -> CGFloat {
    guard rows > 0 else { return 0 }
    return CGFloat(rows) * rowHeight + CGFloat(rows - 1) * rowSpacing
  }
  public static func headerHeight(for family: WidgetRoster.Family) -> CGFloat {
    switch family {
    case .medium: lineBox(summary)
    case .small: lineBox(name) + lineSpacing + lineBox(summary)
    case .lockRectangle: lineBox(name)
    }
  }
  public static func budget(_ rows: Int, for family: WidgetRoster.Family) -> WidgetRosterBudget? {
    guard let content = contentHeight(for: family) else { return nil }
    return WidgetRosterBudget(
      family: family,
      header: headerHeight(for: family) + headerSpacing,
      rows: listHeight(rows),
      footer: footerSpacing + lineBox(status),
      content: content)
  }
  public static func largestFittingRows(for family: WidgetRoster.Family) -> Int? {
    guard contentHeight(for: family) != nil else { return nil }
    var rows = 0
    while let next = budget(rows + 1, for: family), next.fits { rows += 1 }
    return rows
  }
}

public struct WidgetRosterBudget: Equatable, Sendable, CustomStringConvertible {
  public let family: WidgetRoster.Family
  public let header: CGFloat
  public let rows: CGFloat
  public let footer: CGFloat
  public let content: CGFloat
  public var needed: CGFloat { header + rows + footer }
  public var slack: CGFloat { content - needed }
  public var fits: Bool { needed <= content }
  public var description: String {
    let verdict = fits ? "fits" : "over by " + Self.points(content - needed)
    return family.rawValue + ": needs " + Self.points(needed) + " (header " + Self.points(header)
      + " + rows " + Self.points(rows) + " + footer " + Self.points(footer)
      + ") of " + Self.points(content) + ", " + verdict
  }
  private static func points(_ value: CGFloat) -> String { String(format: "%.1f", Double(value)) }
}
