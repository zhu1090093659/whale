import ActivityKit
import Foundation
import RemoteKit
import SwiftUI
import WidgetKit

/// The Live Activity: one lock-screen card and the Dynamic Island's four presentations (plan §5.1).
struct SessionActivityWidget: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: SessionActivityAttributes.self) { context in
      SessionActivityLockCard(context: context)
    } dynamicIsland: { context in
      DynamicIsland {
        DynamicIslandExpandedRegion(.leading) {
          SessionActivityExpandedLines(context: context)
        }
        DynamicIslandExpandedRegion(.trailing) {
          SessionActivityExpandedTrailing(context: context)
        }
      } compactLeading: {
        SessionActivityCompactLeading(context: context)
      } compactTrailing: {
        SessionActivityCompactTrailing(context: context)
      } minimal: {
        WhaleBadgeIcon(points: SessionActivityIslandMetrics.Minimal.mark)
      }
      .widgetURL(SessionActivityTap.url(context))
    }
  }
}

/// Where a tap on this card goes, decided once for both of its presentations.
private enum SessionActivityTap {
  static func url(_ context: ActivityViewContext<SessionActivityAttributes>) -> URL? {
    ShortcutLink.liveActivity(
      sessionID: context.attributes.sessionID,
      runningCount: context.state.runningCount)
  }
}

/// Compact leading: who this card is about — the whale, then the session's short name.
private struct SessionActivityCompactLeading: View {
  let context: ActivityViewContext<SessionActivityAttributes>

  private typealias Metrics = SessionActivityIslandMetrics.Compact

  var body: some View {
    HStack(spacing: Metrics.badgeSpacing) {
      WhaleBadgeIcon(points: Metrics.badge)
      if let name = SessionActivityAttributes.compactName(context.attributes.displayName) {
        Text(name)
          .font(.system(size: Metrics.name, weight: .medium))
          .lineLimit(1)
          .truncationMode(.tail)
          .fixedSize(horizontal: true, vertical: false)
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
  }
}

/// Compact trailing: how many turns are in flight, or — when there is only this one — its clock.
private struct SessionActivityCompactTrailing: View {
  let context: ActivityViewContext<SessionActivityAttributes>

  private typealias Metrics = SessionActivityIslandMetrics.Compact

  var body: some View {
    let corner = SessionActivityLockFacts(
      attributes: context.attributes,
      state: context.state,
      isStale: context.isStale
    ).corner
    Group {
      switch corner {
      case .asOf(let date):
        WhaleCopy.stamp(date)
          .font(.system(size: Metrics.stamp))
          .foregroundStyle(.secondary)
          .lineLimit(1)
      case .count:
        Text("\(context.state.runningCount)")
          .font(.system(size: Metrics.count, weight: .semibold))
          .monospacedDigit()
          .lineLimit(1)
          .accessibilityLabel(
            Text(String(localized: "\(context.state.runningCount) sessions running")))
      case .timer(let since):
        Text(timerInterval: since...Date.distantFuture, countsDown: false)
          .font(.system(size: Metrics.timer, weight: .semibold))
          .monospacedDigit()
          .lineLimit(1)
      }
    }
    .frame(maxWidth: Metrics.clockWidth, alignment: .trailing)
    .frame(maxWidth: .infinity, alignment: .trailing)
  }
}

/// The expanded island: the session's name, then what it is doing, beside the face in the leading
private struct SessionActivityExpandedLines: View {
  let context: ActivityViewContext<SessionActivityAttributes>

  var body: some View {
    let facts = SessionActivityIslandFacts(
      attributes: context.attributes,
      state: context.state,
      isStale: context.isStale)
    SessionActivityIslandLines(
      name: facts.name, claim: facts.claim, words: WhaleCopy.phaseWord)
  }
}

/// The expanded strip's trailing bay: the turn's clock, or how many turns are in flight.
private struct SessionActivityExpandedElapsed: View {
  let context: ActivityViewContext<SessionActivityAttributes>

  private typealias Metrics = SessionActivityIslandMetrics.Expanded

  var body: some View {
    let corner = SessionActivityLockFacts(
      attributes: context.attributes,
      state: context.state,
      isStale: context.isStale
    ).corner
    Group {
      switch corner {
      case .count:
        Text("\(context.state.runningCount)")
          .font(.system(size: Metrics.name, weight: .semibold))
          .monospacedDigit()
          .lineLimit(1)
          .accessibilityLabel(
            Text(String(localized: "\(context.state.runningCount) sessions running")))
      case .timer(let since):
        Text(timerInterval: since...Date.distantFuture, countsDown: false)
          .font(.system(size: Metrics.status, weight: .medium))
          .monospacedDigit()
          .lineLimit(1)
      case .asOf:
        EmptyView()
      }
    }
    .frame(maxWidth: Metrics.clockWidth, alignment: .trailing)
    .frame(maxWidth: .infinity, alignment: .trailing)
  }
}

/// The expanded strip's trailing bay: the one control, or the clock it stands in for.
private struct SessionActivityExpandedTrailing: View {
  let context: ActivityViewContext<SessionActivityAttributes>

  private var target: SessionInterruptTarget? {
    SessionActivityInterrupt.target(
      attributes: context.attributes,
      state: context.state,
      isStale: context.isStale)
  }

  var body: some View {
    if let target {
      SessionActivityInterruptButton(
        target: target,
        air: 0,
        padding: SessionActivityInterruptMetrics.islandCapsulePadding)
    } else {
      SessionActivityExpandedElapsed(context: context)
    }
  }
}

/// The lock-screen card: two bands on one rail, drawn from RemoteKit's facts.
private struct SessionActivityLockCard: View {
  let context: ActivityViewContext<SessionActivityAttributes>
  @Environment(\.colorScheme) private var colorScheme

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      SessionActivityLockBody(
        facts: SessionActivityLockFacts(
          attributes: context.attributes,
          state: context.state,
          isStale: context.isStale,
          countLine: WhaleCopy.cornerLine),
        words: WhaleCopy.phaseWord)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(SessionActivitySpeech.sentence(context)))
      if let target = interruptTarget {
        SessionActivityInterruptButton(target: target)
          .padding(.leading, SessionActivityLockMetrics.horizontalPadding)
          .padding(
            .bottom, SessionActivityLockMetrics.verticalPadding
              - SessionActivityInterruptMetrics.hitSlop)
      }
    }
    .widgetURL(SessionActivityTap.url(context))
    .activityBackgroundTint(platterTint)
  }

  private var platterTint: Color {
    Color(
      .sRGB,
      red: Double(SessionActivityLockTint.brandRed),
      green: Double(SessionActivityLockTint.brandGreen),
      blue: Double(SessionActivityLockTint.brandBlue),
      opacity: Double(
        colorScheme == .dark
          ? SessionActivityLockTint.darkAlpha
          : SessionActivityLockTint.lightAlpha))
  }

  private var interruptTarget: SessionInterruptTarget? {
    SessionActivityInterrupt.target(
      attributes: context.attributes,
      state: context.state,
      isStale: context.isStale)
  }
}

/// What a person hears instead of the fragments.
private enum SessionActivitySpeech {
  static func sentence(_ context: ActivityViewContext<SessionActivityAttributes>) -> String {
    let facts = SessionActivityLockFacts(
      attributes: context.attributes,
      state: context.state,
      isStale: context.isStale,
      countLine: WhaleCopy.cornerLine)
    var parts = [facts.brand + WhaleCopy.Punctuation.end]
    switch facts.corner {
    case .timer(let since):
      parts.append(
        String(format: String(localized: "Started %@"), WhaleCopy.spelled(since))
          + WhaleCopy.Punctuation.end)
    case .count(let line, _):
      parts.append(line + WhaleCopy.Punctuation.end)
    case .asOf(let date):
      parts.append(WhaleCopy.asOfWords(date) + WhaleCopy.Punctuation.end)
    }
    for row in facts.rows {
      guard !row.status.isEmpty else {
        parts.append(row.name + WhaleCopy.Punctuation.end)
        continue
      }
      parts.append(
        row.name + WhaleCopy.Punctuation.colon + WhaleCopy.spokenStatus(row.status)
          + WhaleCopy.Punctuation.end)
      if let header = row.questionHeader {
        parts.append(
          String(localized: "Question") + WhaleCopy.Punctuation.colon + header
            + WhaleCopy.Punctuation.end)
      }
      if !row.optionLabels.isEmpty {
        parts.append(
          String(localized: "Choices") + WhaleCopy.Punctuation.colon
            + row.optionLabels.joined(separator: WhaleCopy.Punctuation.item)
            + WhaleCopy.Punctuation.end)
      }
    }
    return parts.joined()
  }
}
/// The card's one control, drawn the same way on both of its faces.
private struct SessionActivityInterruptButton: View {
  let target: SessionInterruptTarget
  var air: CGFloat = SessionActivityInterruptMetrics.hitSlop
  var padding: CGFloat = SessionActivityInterruptMetrics.capsulePadding

  @Environment(\.colorScheme) private var colorScheme

  var body: some View {
    Button(intent: InterruptSessionIntent(sessionID: target.sessionID)) {
      WhaleCopy.interruptVerb()
        .font(.system(size: SessionActivityInterruptMetrics.verb, weight: .semibold))
        .foregroundStyle(.primary)
        .lineLimit(1)
        .padding(.horizontal, padding)
        .frame(height: SessionActivityInterruptMetrics.capsuleHeight)
        .background(Capsule(style: .continuous).fill(fill))
        .padding(.vertical, air)
        .contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .accessibilityLabel(WhaleCopy.interruptLabel(target))
  }

  private var fill: Color {
    Color(
      .sRGB,
      red: Double(SessionActivityLockTint.brandRed),
      green: Double(SessionActivityLockTint.brandGreen),
      blue: Double(SessionActivityLockTint.brandBlue),
      opacity: Double(
        colorScheme == .dark
          ? SessionActivityInterruptTint.darkAlpha
          : SessionActivityInterruptTint.lightAlpha))
  }
}
