import RemoteKit
import SwiftUI
struct TopicThreadHead: View {
  let thread: TopicThread
  let label: String?
  let anchorMissing: Bool
  let action: () -> Void
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    Button(action: action) {
      HStack(alignment: .top, spacing: DS.Space.s) {
        DSGlyph(.gitFork, size: 15).foregroundStyle(DSColor.accentText).frame(width: DS.Metric.iconGlyph)
          .accessibilityHidden(true)
        VStack(alignment: .leading, spacing: DS.Space.xxs) {
          Text(spokenTitle).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(2)
            .multilineTextAlignment(.leading)
          DSMetaLine {
            Text("Topic thread")
            Text("On this phone")
            Text(DSRelativeTime.string(thread.createdAt))
          }
          .font(DS.Typography.l4).foregroundStyle(DSColor.supporting)
          if anchorMissing {
            Text("The event this thread was cut at is not on this page, so the head sits at the end of the transcript.")
              .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          }
        }
        Spacer(minLength: 0)
        DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
      }
      .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m)
      .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading).contentShape(Rectangle())
    }
    .buttonStyle(.plain).dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center)
    .accessibilityIdentifier("topic-thread-head-\(thread.id)").accessibilityLabel(accessibilityLine)
    .accessibilityHint(String(localized: "Opens this thread's session"))
  }
  private var spokenTitle: String {
    if let label, !label.isEmpty { return label }
    return String(localized: "Topic thread \(String(thread.id.suffix(8)))")
  }
  private var accessibilityLine: String {
    var parts = [
      spokenTitle,
      String(localized: "topic thread on this phone"),
      DSRelativeTime.stamp(thread.createdAt),
    ]
    if anchorMissing { parts.append(String(localized: "its anchor is not on this page")) }
    return parts.joined(separator: ", ")
  }
}
struct TopicThreadBlockedLine: View {
  let reason: String
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    Text("Starting a topic thread is off here. \(reason)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      .dsMultiline().frame(maxWidth: DS.Metric.readableMeasure(for: widthClass), alignment: .leading)
      .accessibilityIdentifier("topic-thread-blocked")
  }
}
