import SwiftUI

public struct SessionActivityCardWidth: Layout {
  public init() {}
  public func sizeThatFits(
    proposal: ProposedViewSize,
    subviews: Subviews,
    cache: inout ()
  ) -> CGSize {
    subviews[0].sizeThatFits(
      ProposedViewSize(width: Self.finite(proposal.width), height: proposal.height))
  }
  public func placeSubviews(
    in bounds: CGRect,
    proposal: ProposedViewSize,
    subviews: Subviews,
    cache: inout ()
  ) {
    subviews[0].place(
      at: bounds.origin,
      proposal: ProposedViewSize(width: bounds.width, height: bounds.height))
  }
  private static func finite(_ width: CGFloat?) -> CGFloat? {
    guard let width, width.isFinite else { return nil }
    return width
  }
}

public struct SessionActivityLockBody<Badge: View>: View {
  private let facts: SessionActivityLockFacts
  private let badge: Badge
  private let words: SessionPhaseLookup
  public init(
    facts: SessionActivityLockFacts,
    words: @escaping SessionPhaseLookup = SessionPhaseWords.english,
    @ViewBuilder badge: () -> Badge
  ) { self.facts = facts; self.badge = badge(); self.words = words }
  private typealias Metrics = SessionActivityLockMetrics
  public var body: some View {
    SessionActivityCardWidth {
      VStack(alignment: .leading, spacing: Metrics.bandSpacing) {
        brandRow
        rows
      }
      .padding(.vertical, Metrics.verticalPadding)
      .padding(.horizontal, Metrics.horizontalPadding)
      .environment(\.locale, WidgetCopy.locale)
    }
  }
  private var brandRow: some View {
    HStack(spacing: Metrics.markSpacing) {
      badge
      Text(facts.brand)
        .font(.system(size: Metrics.brand, weight: .semibold))
        .foregroundStyle(.secondary)
        .lineLimit(1)
        .truncationMode(.tail)
      Spacer(minLength: 0)
      corner
    }
  }
  private func options(_ labels: [String]) -> some View {
    HStack(spacing: Metrics.optionSpacing) {
      ForEach(labels.indices, id: \.self) { index in
        Text(labels[index])
          .font(.system(size: Metrics.question))
          .foregroundStyle(.secondary)
          .lineLimit(1)
          .truncationMode(.tail)
      }
    }
  }
  private var rows: some View {
    VStack(alignment: .leading, spacing: Metrics.rowSpacing) {
      ForEach(facts.rows.indices, id: \.self) { index in
        rowBody(facts.rows[index])
      }
    }
  }
  private func rowBody(_ row: SessionActivityCardRow) -> some View {
    VStack(alignment: .leading, spacing: Metrics.lineSpacing) {
      Text(row.name)
        .font(.system(size: Metrics.rowName, weight: .semibold))
        .lineLimit(1)
        .truncationMode(.tail)
      if !row.status.isEmpty {
        phaseWordInk(row.status, words)
          .font(.system(size: Metrics.rowStatus))
          .foregroundStyle(.secondary)
          .lineLimit(1)
          .truncationMode(.tail)
      }
      if let question = row.questionHeader {
        Text(question)
          .font(.system(size: Metrics.question))
          .foregroundStyle(.primary)
          .lineLimit(1)
          .truncationMode(.tail)
      }
      if !row.optionLabels.isEmpty { options(row.optionLabels) }
    }
  }
  @ViewBuilder private var corner: some View {
    switch facts.corner {
    case .timer(let since):
      Text(timerInterval: since...Date.distantFuture, countsDown: false)
        .font(.system(size: Metrics.clock))
        .monospacedDigit()
        .foregroundStyle(.secondary)
        .lineLimit(1)
        .frame(maxWidth: Metrics.clockWidth, alignment: .trailing)
    case .count(let line, let emphasised):
      Text(line)
        .font(.system(size: Metrics.count, weight: emphasised ? .semibold : .regular))
        .foregroundStyle(.secondary)
        .lineLimit(1)
        .truncationMode(.tail)
    case .asOf(let date):
      Self.asOf(date)
        .font(.system(size: Metrics.count))
        .foregroundStyle(.secondary)
        .lineLimit(1)
        .truncationMode(.tail)
    }
  }
  private static func asOf(_ date: Date) -> Text {
    Text(verbatim: WidgetCopy.asOfPrefix) + Text(date, format: WidgetCopy.spelled)
  }
}

public extension SessionActivityLockBody where Badge == SessionActivityCardBadge {
  init(facts: SessionActivityLockFacts, words: @escaping SessionPhaseLookup = SessionPhaseWords.english) {
    self.init(facts: facts, words: words) { SessionActivityCardBadge(points: SessionActivityLockMetrics.mark) }
  }
}

public struct SessionActivityCardBadge: View {
  public let points: CGFloat
  public init(points: CGFloat) { self.points = points }
  public var body: some View {
    Image(WhaleBadge.assetName)
      .resizable()
      .scaledToFill()
      .frame(width: points, height: points)
      .clipShape(
        RoundedRectangle(
          cornerRadius: SessionActivityLockMetrics.markCornerRadius, style: .continuous))
      .accessibilityHidden(true)
  }
}

public struct SessionActivityIslandLines<Badge: View>: View {
  private let name: String
  private let claim: SessionActivityClaim
  private let badge: Badge
  private let words: SessionPhaseLookup
  public init(
    name: String,
    claim: SessionActivityClaim,
    words: @escaping SessionPhaseLookup = SessionPhaseWords.english,
    @ViewBuilder badge: () -> Badge
  ) { self.name = name; self.claim = claim; self.badge = badge(); self.words = words }
  private typealias Metrics = SessionActivityIslandMetrics.Expanded
  public var body: some View {
    HStack(spacing: Metrics.badgeSpacing) {
      badge
      VStack(alignment: .leading, spacing: Metrics.lineSpacing) {
        Text(name)
          .font(.system(size: Metrics.name, weight: .semibold))
          .lineLimit(1)
          .truncationMode(.tail)
        claimLine
      }
      .fixedSize(horizontal: false, vertical: true)
      .frame(maxWidth: .infinity, alignment: .leading)
    }
    .padding(.vertical, Metrics.verticalPadding)
    .environment(\.locale, WidgetCopy.locale)
  }
  @ViewBuilder private var claimLine: some View {
    switch claim {
    case .asOf(let date):
      (Text(verbatim: WidgetCopy.asOfPrefix) + Text(date, format: WidgetCopy.spelled))
        .font(.system(size: Metrics.status))
        .foregroundStyle(.secondary)
        .lineLimit(1)
    case .status(let line, let emphasised):
      phaseWordInk(line, words)
        .font(.system(size: Metrics.status, weight: emphasised ? .semibold : .regular))
        .foregroundStyle(.secondary)
        .lineLimit(1)
    }
  }
}

public extension SessionActivityIslandLines where Badge == WhaleBadgeIcon {
  init(name: String, claim: SessionActivityClaim, words: @escaping SessionPhaseLookup = SessionPhaseWords.english) {
    self.init(name: name, claim: claim, words: words) {
      WhaleBadgeIcon(points: SessionActivityIslandMetrics.Expanded.badge)
    }
  }
}

private func phaseWordInk(_ line: String, _ words: SessionPhaseLookup) -> Text {
  guard let word = SessionPhaseWord(drawn: line) else { return Text(line) }
  return Text(words(word))
}
