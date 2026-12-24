import RemoteKit
import SwiftUI
struct ThreadsSheet: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let onOpen: (String) -> Void
  var body: some View {
    let threads = model.store.threads.threads
    let runningIDs = model.sessionRun.runningIDs
    DSSheetScaffold(title: "Subagent runs") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.m) {
          Text("Subagent runs this session spawned. A run opens from this list, and from the tool call that started it, on the transcript.")
            .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          if threads.isEmpty {
            DSEmptyState(
              icon: .group,
              title: "No subagent runs in this session",
              detail: "Nothing here has spawned a subagent, or the host does not send the correlation this list is built from.")
              .accessibilityIdentifier("threads-empty")
          } else {
            VStack(spacing: DS.Space.s) {
              ForEach(threads) { thread in
                Button {
                  onOpen(thread.childID)
                } label: { ThreadRow(thread: thread, isKnownRunning: runningIDs.contains(thread.childID)) }
                .buttonStyle(.plain).accessibilityIdentifier("thread-row-\(thread.childID)")
                .accessibilityHint(String(localized: "Opens this run's session"))
              }
            }
          }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
    }
  }
}
private struct ThreadRow: View {
  let thread: SubagentThread
  let isKnownRunning: Bool
  var body: some View {
    HStack(spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          RunStateDot(state: thread.state, isKnownRunning: isKnownRunning).dsOpticalMark(.l1Title)
          Text(thread.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2)
        }
        DSMetaLine {
          Text(NSLocalizedString(thread.state.rawValue, comment: ""))
            .foregroundStyle(thread.state == .failed ? DSColor.danger : DSColor.secondaryLabel)
          Text(String(format: NSLocalizedString("%lld events", comment: ""), thread.eventCount))
            .foregroundStyle(DSColor.secondaryLabel)
          if let elapsed = thread.elapsed() { Text(JobElapsed.text(elapsed)).foregroundStyle(DSColor.secondaryLabel) }
        }
        .font(DS.Typography.l3).accessibilityElement(children: .combine).accessibilityLabel(accessibilityLine)
      }
      .dsLeading()
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true)
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m).dsContentSurface(DS.Radius.card).contentShape(Rectangle())
  }
  private var accessibilityLine: String {
    var parts = [
      NSLocalizedString(thread.state.rawValue, comment: ""),
      String(format: NSLocalizedString("%lld events", comment: ""), thread.eventCount),
    ]
    if let elapsed = thread.elapsed() {
      parts.append(String(format: NSLocalizedString("running for %@", comment: ""), JobElapsed.spoken(elapsed)))
    }
    return parts.joined(separator: ", ")
  }
}
struct JobsSheet: View {
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  let scope: JobScope
  let sessionID: String?
  var body: some View {
    DSSheetScaffold(title: "Background jobs") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          Text(scopeSentence).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
            .accessibilityIdentifier("jobs-scope")
          if model.jobs.availability.isUnavailable {
            Text("This host does not expose background tasks.").font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
              .dsMultiline().accessibilityIdentifier("jobs-unsupported")
          } else {
            if let error = model.jobs.errorMessage {
              DSBanner(kind: .failure, failure: DSFailure(text: error)).dsBannerTransition(reduceMotion: reduceMotion)
                .accessibilityIdentifier("jobs-error")
            }
            if model.jobs.jobs.isEmpty {
              DSEmptyState(
                icon: .terminal,
                title: emptyTitle,
                detail: String(localized: "A job appears here while the host is running it for this scope."))
                .accessibilityIdentifier("jobs-empty")
            } else {
              VStack(spacing: DS.Space.s) {
                ForEach(model.jobs.jobs) { job in
                  JobRow(job: job)
                    .accessibilityIdentifier("job-row-\(job.id)")
                }
              }
            }
          }
          Text("This phone does not stop jobs: it reads the list and nothing else.").font(DS.Typography.l4)
            .foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
      .task { await model.jobs.load(scope: scope, sessionID: sessionID) }
    }
  }
  private var scopeSentence: String {
    switch scope {
    case .session:
      return String(localized: "Jobs this session owns, plus work no session owns. Other sessions' jobs are not here, and this is not a count of everything the host is running.")
    case .unowned:
      return String(localized: "Work the host runs for no session at all. These jobs also appear in the session that lists alongside them; neither list is a total.")
    }
  }
  private var emptyTitle: String {
    switch scope {
    case .session: return String(localized: "No background tasks in this session")
    case .unowned: return String(localized: "No unowned background tasks")
    }
  }
}
private struct JobRow: View {
  let job: JobView
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      Text(job.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2).dsMultiline()
      DSMetaLine {
        DSStatusDot(
          role: job.status.statusRole,
          label: NSLocalizedString(job.status.word, comment: ""),
          showsLabel: false,
          size: .small
        )
        .accessibilityHidden(true)
        Text(NSLocalizedString(job.status.word, comment: "")).foregroundStyle(job.status.statusRole.textColor)
        if !job.kind.isEmpty { Text(job.kind).foregroundStyle(DSColor.secondaryLabel) }
        if let elapsed = job.elapsed() { Text(JobElapsed.text(elapsed)).foregroundStyle(DSColor.secondaryLabel) }
      }
      .font(DS.Typography.l3).accessibilityElement(children: .combine).accessibilityLabel(accessibilityLine)
    }
    .dsLeading().padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m).dsContentSurface(DS.Radius.card)
  }
  private var accessibilityLine: String {
    var parts = [NSLocalizedString(job.status.word, comment: "")]
    if !job.kind.isEmpty { parts.append(job.kind) }
    if let elapsed = job.elapsed() {
      parts.append(String(format: NSLocalizedString("%@ so far", comment: ""), JobElapsed.spoken(elapsed)))
    }
    return parts.joined(separator: ", ")
  }
}
enum JobElapsed {
  static func text(_ seconds: TimeInterval) -> String {
    let total = Int(max(0, seconds).rounded())
    if total < 60 { return "\(total)s" }
    let minutes = total / 60
    if minutes < 60 { return total % 60 == 0 ? "\(minutes)m" : "\(minutes)m \(total % 60)s" }
    let hours = minutes / 60
    return minutes % 60 == 0 ? "\(hours)h" : "\(hours)h \(minutes % 60)m"
  }
  static func spoken(_ seconds: TimeInterval) -> String {
    let total = Int(max(0, seconds).rounded())
    if total < 60 { return String(format: NSLocalizedString("%lld seconds", comment: ""), total) }
    let minutes = total / 60
    if minutes < 60 {
      let rest = total % 60
      return rest == 0
        ? String(format: NSLocalizedString("%lld minutes", comment: ""), minutes)
        : String(format: NSLocalizedString("%1$lld minutes %2$lld seconds", comment: ""), minutes, rest)
    }
    let hours = minutes / 60
    let rest = minutes % 60
    return rest == 0
      ? String(format: NSLocalizedString("%lld hours", comment: ""), hours)
      : String(format: NSLocalizedString("%1$lld hours %2$lld minutes", comment: ""), hours, rest)
  }
}
