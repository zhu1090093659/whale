import RemoteKit
import SwiftUI
struct UsageCardSheet: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let totals: UsageTotals
  @State private var threshold = UsageReminderThreshold.load()
  private static let topUpURL = URL(string: "https://platform.deepseek.com/top_up")!
  private var card: UsageCard {
    UsageCard(
      totals: totals,
      context: model.store.usageContext,
      balance: model.store.usageBalance,
      threshold: threshold,
      stats: model.store.usageStats)
  }
  var body: some View {
    let card = self.card
    DSSheetScaffold(title: "Usage") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.xl) {
          if let context = card.context { contextBlock(context) }
          if let conversation = card.conversation { conversationBlock(conversation) }
          if let balance = card.balance { balanceBlock(balance) }
          if let trend = card.trend { trendBlock(trend) }
          if card.isEmpty {
            DSEmptyState(
              icon: .percentageCircle,
              title: "No usage readings yet",
              detail: "Nothing in this session has reported token usage.")
              .accessibilityIdentifier("usage-empty")
          }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
      .task { await model.store.loadUsageDetail(sessionID: sessionID) }
    }
  }
  private func contextBlock(_ context: UsageCard.Context) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionTitle("Context")
      HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
        Text(context.headline).font(DS.Typography.sectionTitle).foregroundStyle(DSColor.onSurface)
          .accessibilityIdentifier("usage-context-tokens")
        if let percent = context.percentText {
          Text(percent).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
            .accessibilityIdentifier("usage-context-percent")
        }
        Spacer(minLength: 0)
      }
      if let fraction = context.fraction { UsageMeter(fraction: fraction) }
      if let composition = context.compositionText {
        Text(composition).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          .accessibilityIdentifier("usage-composition")
      }
    }
    .dsLeading().accessibilityElement(children: .contain).accessibilityIdentifier("usage-context")
  }
  private func conversationBlock(_ conversation: UsageCard.Conversation) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionTitle("This conversation")
      Grid(alignment: .leading, horizontalSpacing: DS.Space.xxl, verticalSpacing: DS.Space.xxs) {
        GridRow {
          if conversation.inputText != nil { columnLabel("Input") }
          if conversation.outputText != nil { columnLabel("Output") }
          if conversation.cacheHitText != nil { columnLabel("Cache hit") }
        }
        GridRow {
          if let input = conversation.inputText { columnValue(input) }
          if let output = conversation.outputText { columnValue(output) }
          if let hit = conversation.cacheHitText { columnValue(hit) }
        }
      }
      .accessibilityIdentifier("usage-conversation-columns")
      if let footnote = conversation.footnote { Text(footnote).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel) }
    }
    .dsLeading().accessibilityElement(children: .contain).accessibilityIdentifier("usage-conversation")
  }
  private func columnLabel(_ text: LocalizedStringKey) -> some View {
    Text(text).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
  }
  private func columnValue(_ text: String) -> some View { Text(text).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface) }
  private func balanceBlock(_ balance: UsageCard.Balance) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
        sectionTitle("DeepSeek balance")
        Spacer(minLength: 0)
        topUpLink
      }
      Text(balance.totalText).font(DS.Typography.sectionTitle)
        .foregroundStyle(balance.isLow ? DSColor.warning : DSColor.onSurface).accessibilityIdentifier("usage-balance-total")
      Grid(alignment: .leading, horizontalSpacing: DS.Space.xxl, verticalSpacing: DS.Space.xxs) {
        GridRow {
          columnLabel("Topped up")
          columnLabel("Granted")
        }
        GridRow {
          columnValue(balance.toppedUpText)
          columnValue(balance.grantedText)
        }
      }
      thresholdRow
        .padding(.top, DS.Space.xs)
    }
    .dsLeading().accessibilityElement(children: .contain).accessibilityIdentifier("usage-balance")
  }
  private var topUpLink: some View {
    Link(destination: Self.topUpURL) {
      HStack(spacing: DS.Space.xs) {
        Text("Top up").font(DS.Typography.l2).foregroundStyle(DSColor.accent)
        DSGlyph(.openNewWindow, size: 11).foregroundStyle(DSColor.accent)
      }
      .frame(minHeight: DS.Metric.tapTarget, alignment: .trailing).contentShape(Rectangle())
    }
    .accessibilityIdentifier("usage-top-up").accessibilityHint(String(localized: "Opens the DeepSeek platform top-up page"))
  }
  private var thresholdRow: some View {
    HStack(spacing: DS.Space.s) {
      Text("Low balance reminder").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      Spacer(minLength: 0)
      Picker("Low balance reminder", selection: $threshold) {
        ForEach(UsageReminderThreshold.choices, id: \.self) { value in
          Text(UsageReminderThreshold.label(value)).tag(value)
        }
      }
      .pickerStyle(.menu).labelsHidden().accessibilityIdentifier("usage-threshold")
      .onChange(of: threshold) { _, value in
        UsageReminderThreshold.save(value)
      }
    }
  }
  private func trendBlock(_ trend: UsageCard.Trend) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionTitle("Usage trend")
      bucketRow(name: "Today", text: trend.todayText, identifier: "usage-trend-today")
      bucketRow(name: "Month", text: trend.monthText, identifier: "usage-trend-month")
      if !trend.days.isEmpty {
        UsageHeatmapGrid(map: UsageHeatmap(days: trend.days))
        if let caption = trend.caption {
          Text(caption).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
            .accessibilityIdentifier("usage-trend-caption")
        }
      }
      if let spend = trend.spendText {
        Text(spend).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          .accessibilityIdentifier("usage-trend-spend")
      }
    }
    .dsLeading().accessibilityElement(children: .contain).accessibilityIdentifier("usage-trend")
  }
  private func bucketRow(name: LocalizedStringKey, text: String, identifier: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      columnLabel(name)
        .frame(width: DS.Metric.fieldMaxWidth, alignment: .leading)
      Text(text).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).dsMultiline().accessibilityIdentifier(identifier)
    }
  }
  private func sectionTitle(_ text: LocalizedStringKey) -> some View {
    Text(text).font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.secondaryLabel)
  }
}
private struct UsageMeter: View {
  let fraction: Double
  var body: some View {
    GeometryReader { proxy in
      ZStack(alignment: .leading) {
        Capsule().fill(DSColor.surface2)
        Capsule().fill(DSColor.accentFill).frame(width: min(1, max(0, fraction)) * proxy.size.width)
      }
    }
    .frame(height: DS.Space.s).accessibilityHidden(true)
  }
}
private struct UsageHeatmapGrid: View {
  let map: UsageHeatmap
  private static let weekdays: [String] = {
    var calendar = Calendar(identifier: .gregorian)
    calendar.locale = DSRelativeTime.locale
    let sundayFirst = calendar.veryShortWeekdaySymbols
    guard sundayFirst.count == 7 else { return [] }
    return Array(sundayFirst[1...]) + [sundayFirst[0]]
  }()
  private var gap: CGFloat { DS.Space.xs }
  var body: some View {
    VStack(alignment: .leading, spacing: gap) {
      LazyVGrid(columns: columns, spacing: gap) {
        ForEach(Array(Self.weekdays.enumerated()), id: \.offset) { _, name in
          Text(name).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).frame(maxWidth: .infinity)
        }
      }
      LazyVGrid(columns: columns, spacing: gap) {
        ForEach(0..<(map.rows * map.columns), id: \.self) { slot in
          square(level: level(at: slot))
        }
      }
      legend
    }
    .frame(width: gridWidth).frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .ignore)
    .accessibilityLabel(summary).accessibilityIdentifier("usage-heatmap")
  }
  private var gridWidth: CGFloat { CGFloat(map.columns) * DS.Metric.heatCell + CGFloat(map.columns - 1) * gap }
  private var columns: [GridItem] { Array(repeating: GridItem(.flexible(), spacing: gap), count: map.columns) }
  private var legend: some View {
    HStack(spacing: gap) {
      Text("Less")
      ForEach(0..<5, id: \.self) { level in
        RoundedRectangle(cornerRadius: DS.Radius.chip / 2, style: .continuous).fill(fill(for: level))
          .frame(width: DS.Space.m, height: DS.Space.m)
      }
      Text("More")
    }
    .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).frame(maxWidth: .infinity, alignment: .trailing)
  }
  private func square(level: Int?) -> some View {
    RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous).fill(fill(for: level ?? -1))
      .aspectRatio(1, contentMode: .fit)
  }
  private func level(at slot: Int) -> Int? {
    map.cells.first { $0.row * map.columns + $0.column == slot }?.level
  }
  private func fill(for level: Int) -> Color {
    switch level {
    case 0: return DSColor.surface2
    case 1: return DSColor.heat1
    case 2: return DSColor.heat2
    case 3: return DSColor.heat3
    case 4: return DSColor.heat4
    default: return .clear
    }
  }
  private var summary: String {
    guard let peakCell = map.cells.max(by: { $0.total < $1.total }), map.peak > 0 else {
      return String(localized: "Usage heatmap, no readings in the window")
    }
    return String(localized: "Usage heatmap. Busiest day \(peakCell.day), \(WireSize.tokens(map.peak)) tokens.")
  }
}
