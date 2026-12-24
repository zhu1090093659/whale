import RemoteKit
import SwiftUI
import WidgetKit

/// The home-screen roster (plan §5.2): the top of the list, each row a deep link.
struct WhaleRosterWidget: Widget {
  static let kind = "WhaleRoster"

  var body: some WidgetConfiguration {
    StaticConfiguration(kind: Self.kind, provider: WhaleTimelineProvider()) { entry in
      WhaleRosterView(entry: entry)
        .containerBackground(.fill.tertiary, for: .widget)
    }
    .configurationDisplayName("Whale roster")
    .description("The top of the roster, a tap away, as of the last time Whale wrote it down.")
    .supportedFamilies([.systemSmall, .systemMedium])
  }
}

struct WhaleRosterView: View {
  @Environment(\.widgetFamily) private var family
  let entry: WhaleTimelineEntry

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      header
        .padding(.bottom, WidgetRosterMetrics.headerSpacing)
      if let writtenAt = entry.state.writtenAt {
        if rows.isEmpty {
          sentence
        } else {
          rowsColumn
        }
        Spacer(minLength: WidgetRosterMetrics.footerSpacing)
        WhaleCopy.asOf(writtenAt)
          .font(.system(size: WidgetRosterMetrics.status))
          .foregroundStyle(.secondary)
          .lineLimit(1)
      } else {
        sentence
        Spacer(minLength: 0)
      }
    }
    .accessibilityElement(children: .contain)
    .accessibilityLabel(Text(WhaleCopy.spoken(entry.state, counts: counts)))
  }

  // MARK: - The header

  private var header: some View {
    VStack(alignment: .leading, spacing: WidgetRosterMetrics.lineSpacing) {
      HStack(spacing: SessionActivityLockMetrics.markSpacing) {
        WhaleBadgeIcon(points: WidgetRosterMetrics.rowHeight)
        Text("Whale")
          .font(.system(size: WidgetRosterMetrics.name, weight: .semibold))
        Spacer(minLength: 0)
        if isWide {
          summary
        }
      }
      if !isWide {
        summary
      }
    }
  }

  private var summaryLine: Text {
    isWide ? WhaleCopy.counts(counts) : WhaleCopy.compact(counts)
  }

  @ViewBuilder private var summary: some View {
    if entry.state.writtenAt != nil {
      summaryLine
        .font(.system(size: WidgetRosterMetrics.summary))
        .lineLimit(1)
    }
  }

  // MARK: - The list

  private var rowsColumn: some View {
    VStack(alignment: .leading, spacing: WidgetRosterMetrics.rowSpacing) {
      ForEach(WidgetRoster.top(rows, limit: WidgetRoster.rowLimit(for: rosterFamily))) { row in
        Link(destination: row.url) {
          HStack(spacing: WidgetRosterMetrics.dotSpacing) {
            statusSlot(row.status)
            Text(row.name)
              .font(.system(size: WidgetRosterMetrics.name, weight: .semibold))
              .lineLimit(1)
            Spacer(minLength: 0)
            WhaleCopy.status(row.status)
              .font(.system(size: WidgetRosterMetrics.status))
              .foregroundStyle(.secondary)
              .lineLimit(1)
          }
          .frame(maxWidth: .infinity, alignment: .leading)
          .frame(height: WidgetRosterMetrics.rowHeight)
          .contentShape(Rectangle())
        }
      }
    }
  }

  private func statusSlot(_ status: WidgetRow.Status) -> some View {
    Circle()
      .fill(status == .running ? Self.runningMark : Color.clear)
      .frame(width: WidgetRosterMetrics.dot, height: WidgetRosterMetrics.dot)
      .accessibilityHidden(true)
  }

  private static let runningMark = Color(
    red: Double(SessionActivityLockTint.brandRed),
    green: Double(SessionActivityLockTint.brandGreen),
    blue: Double(SessionActivityLockTint.brandBlue))

  // MARK: - The empty faces

  private var sentence: some View {
    WhaleCopy.empty(entry.state)
      .font(.system(size: WidgetRosterMetrics.name))
      .foregroundStyle(.secondary)
      .fixedSize(horizontal: false, vertical: true)
  }

  // MARK: - The facts

  private var rosterFamily: WidgetRoster.Family { family == .systemMedium ? .medium : .small }

  private var isWide: Bool { rosterFamily == .medium }

  private var rows: [WidgetRow] {
    guard let snapshot = entry.state.snapshot else { return [] }
    return WidgetRoster.rows(snapshot)
  }

  private var counts: WidgetRoster.Counts { WidgetRoster.Counts(rows) }
}
