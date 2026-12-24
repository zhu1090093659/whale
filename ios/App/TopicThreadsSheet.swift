import RemoteKit
import SwiftUI
struct TopicThreadsSheet: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let onOpen: (String) -> Void
  var body: some View {
    let threads = model.store.topicThreads(for: sessionID)
    let runningIDs = model.sessionRun.runningIDs
    DSSheetScaffold(title: "Topic threads") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.m) {
          Text("Threads this phone forked off this session. A thread also opens from the head it left on the transcript.")
            .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          if threads.isEmpty {
            DSEmptyState(
              icon: .gitFork,
              title: "No topic threads in this session",
              detail: "Nothing has been forked off this session on this phone. The record lives here rather than on the host, so another device keeps its own.")
              .accessibilityIdentifier("topic-threads-empty")
          } else {
            VStack(spacing: DS.Space.s) {
              ForEach(threads) { thread in
                Button {
                  onOpen(thread.id)
                } label: { TopicThreadRow(thread: thread, label: label(thread), isRunning: runningIDs.contains(thread.id)) }
                .buttonStyle(.plain).accessibilityIdentifier("topic-thread-row-\(thread.id)")
                .accessibilityHint(String(localized: "Opens this thread's session"))
              }
            }
          }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
    }
  }
  private func label(_ thread: TopicThread) -> String? {
    if let named = model.store.titles[thread.id]?.trimmingCharacters(in: .whitespacesAndNewlines),
       !named.isEmpty
    { return named }
    return thread.title
  }
}
private struct TopicThreadRow: View {
  let thread: TopicThread
  let label: String?
  let isRunning: Bool
  var body: some View {
    HStack(spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          DSGlyph(.gitFork, size: 15).foregroundStyle(DSColor.accentText).dsOpticalMark(.l1Title).accessibilityHidden(true)
          Text(spokenTitle).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2)
        }
        DSMetaLine {
          Text("Topic thread")
          Text("On this phone")
          Text(DSRelativeTime.string(thread.createdAt))
          if isRunning { Text(NSLocalizedString(SessionRun.runningPhrase, comment: "")) }
        }
        .font(DS.Typography.l3).foregroundStyle(DSColor.supporting).accessibilityElement(children: .combine)
        .accessibilityLabel(accessibilityLine)
      }
      .dsLeading()
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true)
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m).dsContentSurface(DS.Radius.card).contentShape(Rectangle())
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
    if isRunning { parts.append(NSLocalizedString(SessionRun.runningPhrase, comment: "")) }
    return parts.joined(separator: ", ")
  }
}
