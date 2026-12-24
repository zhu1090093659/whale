import RemoteKit
import SwiftUI
import WidgetKit

/// The lock-screen accessories (plan §5.2): a count in the circle, two rows in the rectangle, one
struct WhaleLockWidget: Widget {
  static let kind = "WhaleLock"

  var body: some WidgetConfiguration {
    StaticConfiguration(kind: Self.kind, provider: WhaleTimelineProvider()) { entry in
      WhaleLockView(entry: entry)
    }
    .configurationDisplayName("Whale")
    .description("What was running and what was waiting, as of the last time Whale wrote it down.")
    .supportedFamilies([.accessoryCircular, .accessoryRectangular, .accessoryInline])
  }
}

/// The three accessories' type scale: the live card's own steps, and no fourth one.
private enum LockAccessoryMetrics {
  static let number: CGFloat = SessionActivityLockMetrics.rowName
  static let name: CGFloat = SessionActivityLockMetrics.rowStatus
  static let qualifier: CGFloat = SessionActivityLockMetrics.count
}

struct WhaleLockView: View {
  @Environment(\.widgetFamily) private var family
  let entry: WhaleTimelineEntry

  var body: some View {
    content
      .widgetURL(rows.first?.url)
      .accessibilityElement(children: .ignore)
      .accessibilityLabel(Text(WhaleCopy.spoken(entry.state, counts: counts)))
  }

  @ViewBuilder private var content: some View {
    switch family {
    case .accessoryCircular: circular
    case .accessoryRectangular: rectangular
    case .accessoryInline: inline
    default: rectangular
    }
  }

  private var rows: [WidgetRow] {
    guard let snapshot = entry.state.snapshot else { return [] }
    return WidgetRoster.rows(snapshot)
  }

  private var counts: WidgetRoster.Counts { WidgetRoster.Counts(rows) }

  // MARK: - Circle: the count, and its stamp

  private var circular: some View {
    ZStack {
      AccessoryWidgetBackground()
      if let writtenAt = entry.state.writtenAt {
        VStack(spacing: -1) {
          Text("\(counts.running)")
            .font(.system(size: LockAccessoryMetrics.number, weight: .semibold))
            .minimumScaleFactor(0.7)
            .lineLimit(1)
          WhaleCopy.stamp(writtenAt)
            .font(.system(size: LockAccessoryMetrics.qualifier))
            .foregroundStyle(.secondary)
            .minimumScaleFactor(0.5)
            .lineLimit(1)
        }
      } else {
        circularEmpty
      }
    }
  }

  private var circularEmpty: some View {
    VStack(spacing: 1) {
      if entry.state.isFault {
        Image(systemName: "exclamationmark.triangle")
          .font(.system(size: LockAccessoryMetrics.name, weight: .semibold))
      } else {
        WhaleMark(points: 13)
      }
      (entry.state.isFault ? Text("Stale") : Text("Open Whale"))
        .font(.system(size: LockAccessoryMetrics.qualifier))
        .minimumScaleFactor(0.6)
        .lineLimit(1)
    }
  }

  // MARK: - Rectangle: two rows and the stamp

  private var rectangular: some View {
    VStack(alignment: .leading, spacing: WidgetRosterMetrics.lineSpacing) {
      if let writtenAt = entry.state.writtenAt {
        if rows.isEmpty {
          WhaleCopy.empty(entry.state)
            .font(.system(size: WidgetRosterMetrics.name, weight: .medium))
            .lineLimit(1)
        } else {
          let limit = WidgetRoster.rowLimit(for: .lockRectangle)
          ForEach(WidgetRoster.top(rows, limit: limit)) { row in
            HStack(spacing: WidgetRosterMetrics.dotSpacing) {
              Text(row.name)
                .font(.system(size: WidgetRosterMetrics.name, weight: .medium))
                .lineLimit(1)
              Spacer(minLength: 0)
              WhaleCopy.status(row.status)
                .font(.system(size: WidgetRosterMetrics.status))
                .foregroundStyle(.secondary)
                .lineLimit(1)
            }
          }
        }
        WhaleCopy.asOf(writtenAt)
          .font(.system(size: WidgetRosterMetrics.status))
          .foregroundStyle(.secondary)
          .lineLimit(1)
      } else {
        Text("Whale")
          .font(.system(size: WidgetRosterMetrics.name, weight: .semibold))
        WhaleCopy.empty(entry.state)
          .font(.system(size: WidgetRosterMetrics.status))
          .foregroundStyle(.secondary)
          .lineLimit(2)
      }
    }
  }

  // MARK: - Inline: one sentence

  private var inline: some View {
    if let writtenAt = entry.state.writtenAt {
      WhaleCopy.inline(counts, writtenAt: writtenAt)
    } else {
      WhaleCopy.empty(entry.state)
    }
  }
}
