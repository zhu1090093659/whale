import RemoteKit
import SwiftUI

// Hidden children miss normal roster paging. Match all naming sources by child, not by list position.
@MainActor func subagentTitle(_ childID: String, in store: SessionStore, label: String? = nil) -> String {
  func usable(_ value: String?) -> String? {
    guard let name = value?.trimmingCharacters(in: .whitespacesAndNewlines),
          !name.isEmpty, name != childID, name != SessionHeader.untitled,
          name != SessionHeader.untitledSubagent else { return nil }
    return name
  }
  if let name = usable(store.titles[childID]) { return name }
  if let title = usable(store.sessions.first { $0.id == childID }?.title) { return title }
  if let label = usable(label ?? store.threads.thread(childID: childID)?.label) { return label }
  return String(localized: "Subagent · \(String(childID.suffix(8)))")
}

struct ThreadsSheet: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let onOpen: (String) -> Void
  var body: some View {
    let runningIDs = model.sessionRun.runningIDs
    let children = model.store.selectedSessionID == sessionID ? model.store.threads.threads : []
    let threads = children.sorted { lhs, rhs in
      let left = lhs.state == .running || runningIDs.contains(lhs.childID)
      let right = rhs.state == .running || runningIDs.contains(rhs.childID)
      return left && !right
    }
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
      .task {
        let store = model.store
        guard store.selectedSessionID == sessionID, store.link.isLive else { return }
        await store.loadTitles(store.threads.threads.map(\.childID))
      }
    }
  }
}
private struct ThreadRow: View {
  @Environment(AppModel.self) private var model
  let thread: SubagentThread
  let isKnownRunning: Bool
  var body: some View {
    HStack(spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          RunStateDot(state: thread.state, isKnownRunning: isKnownRunning).dsOpticalMark(.l1Title)
          Text(subagentTitle(thread.childID, in: model.store, label: thread.label))
            .font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2)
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
  private var sessionRootPath: String? {
    guard let sessionID else { return nil }
    return model.store.sessions.first(where: { $0.id == sessionID })?.workspacePath
  }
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
                  NavigationLink {
                    JobOpsDetailView(job: job, scope: scope, sessionID: sessionID)
                  } label: {
                    JobRow(job: job)
                  }
                  .buttonStyle(.plain)
                  .accessibilityIdentifier("job-row-\(job.id)")
                }
              }
            }
            Text(model.jobs.opsTransport != nil
              ? "Open a job to read its live output by cursor or stop it on the host after confirmation. Stop is sent once and never retried automatically."
              : "This phone reads the job list for this scope.")
              .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          }
          VStack(alignment: .leading, spacing: DS.Space.s) {
            Text("Agent operations").font(DS.Typography.sectionTitle).foregroundStyle(DSColor.onSurface)
            NavigationLink {
              ScheduleListView(sessionID: sessionID)
            } label: {
              DSListRow(icon: .clock, title: String(localized: "Schedules"), subtitle: String(localized: "Create, edit, pause, run now and delivery history")) {
                DSListAccessory(kind: .disclosure)
              }
            }
            .buttonStyle(.plain).accessibilityIdentifier("ops-schedules-link")
            if let sessionID, !sessionID.isEmpty {
              NavigationLink {
                FileBrowserView(sessionID: sessionID, rootPath: sessionRootPath)
              } label: {
                DSListRow(icon: .folder, title: String(localized: "Workspace files"), subtitle: String(localized: "Read-only directories, search and preview")) {
                  DSListAccessory(kind: .disclosure)
                }
              }
              .buttonStyle(.plain).accessibilityIdentifier("ops-files-link")
              NavigationLink {
                TerminalListSheetView(sessionID: sessionID)
              } label: {
                DSListRow(icon: .terminal, title: String(localized: "Terminals"), subtitle: String(localized: "Interactive host shells with snapshot recovery")) {
                  DSListAccessory(kind: .disclosure)
                }
              }
              .buttonStyle(.plain).accessibilityIdentifier("ops-terminals-link")
            }
          }
          .padding(.top, DS.Space.m)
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
      HStack(spacing: DS.Space.s) {
        Text(job.title.split(whereSeparator: { $0.isWhitespace }).joined(separator: " "))
          .font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2).truncationMode(.tail).dsLeading()
        DSListAccessory(kind: .disclosure)
      }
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

// MARK: - Job output cursor & confirmed kill

struct JobOpsDetailView: View {
  @Environment(AppModel.self) private var model
  let job: JobView
  let scope: JobScope
  let sessionID: String?
  @State private var store: JobOpsStore?
  @State private var storeOwner: ObjectIdentifier?
  @State private var confirmingKill = false
  @State private var follow = true

  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: DS.Space.m) {
        Text(verbatim: job.label.isEmpty ? job.title : job.label)
          .font(DS.Typography.l2.monospaced()).foregroundStyle(DSColor.onSurface)
          .textSelection(.enabled).dsMultiline().dsLeading().accessibilityIdentifier("job-full-label")
        if let store {
          content(store)
        } else {
          if model.jobs.opsTransport == nil {
            DSBanner(kind: .notice, text: String(localized: "Job output controls are unavailable in this preview."))
          } else {
            ProgressView().accessibilityIdentifier("job-ops-loading")
          }
        }
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
    }
    .dsCanvas()
    .navigationTitle("Background job")
    .navigationBarTitleDisplayMode(.inline)
    .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
    .onDisappear { store?.stop() }
  }

  @ViewBuilder private func content(_ store: JobOpsStore) -> some View {
  Group {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      DSMetaLine {
        Text(NSLocalizedString((store.job ?? job).status.word, comment: "")).foregroundStyle(DSColor.onSurface)
        if !(store.job ?? job).kind.isEmpty { Text((store.job ?? job).kind).foregroundStyle(DSColor.secondaryLabel) }
        if let elapsed = (store.job ?? job).elapsed() { Text(JobElapsed.text(elapsed)).foregroundStyle(DSColor.secondaryLabel) }
      }
      .font(DS.Typography.l2)
      if let owner = (store.job ?? job).ownerSessionID {
        Text("Owner session: \(owner)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      } else {
        Text("Unowned host job").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
    }
    if store.outputAvailability.isUnavailable {
      DSBanner(kind: .notice, text: String(localized: "This host does not support reading job output."))
        .accessibilityIdentifier("job-output-unsupported")
    } else {
      if store.outputLossy {
        DSBanner(kind: .action, text: String(localized: "Some earlier output bytes were dropped by the host buffer. Shown text may have gaps."))
          .accessibilityIdentifier("job-output-lossy")
      }
      if let error = store.outputError {
        DSBanner(kind: .failure, failure: DSFailure(text: error))
      }
      HStack(spacing: DS.Space.m) {
        Toggle("Follow", isOn: Binding(
          get: { follow },
          set: { value in follow = value; store.setFollowing(value) }))
          .tint(DSColor.accent).font(DS.Typography.l2)
          .accessibilityIdentifier("job-output-follow")
        Spacer(minLength: DS.Space.s)
        Button(store.outputLoading ? "Loading…" : "Reload") {
          Task { await store.reloadOutput() }
        }
        .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(store.outputLoading)
        .accessibilityIdentifier("job-output-reload")
      }
      Text(store.outputText.isEmpty ? String(localized: "No output captured in this window yet.") : store.outputText)
        .font(.system(.caption, design: .monospaced))
        .foregroundStyle(DSColor.onSurface)
        .textSelection(.enabled)
        .dsMultiline()
        .padding(DS.Space.m)
        .frame(maxWidth: .infinity, alignment: .leading)
        .dsContentSurface(DS.Radius.card)
        .accessibilityIdentifier("job-output-text")
      HStack(spacing: DS.Space.m) {
        if !store.outputEof {
          Button(store.outputLoadingMore ? "Loading…" : "Read next chunk") {
            Task { await store.loadMoreOutput() }
          }
          .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(store.outputLoadingMore || store.outputLoading)
          .accessibilityIdentifier("job-output-more")
        }
        Text(store.outputEof ? "End of job output" : "Cursor \(store.buffer.nextCursor ?? 0)")
          .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
    }
    Divider().overlay(DSColor.separator)
    if let notice = store.killNotice {
      DSBanner(kind: .action, text: notice).accessibilityIdentifier("job-kill-notice")
    }
    if let error = store.killError {
      DSBanner(kind: .failure, failure: DSFailure(text: error)).accessibilityIdentifier("job-kill-error")
    }
    if (store.job ?? job).isActive {
      Button(role: .destructive) { confirmingKill = true } label: {
        DSListRow(icon: .handBrake, title: store.killInFlight ? String(localized: "Stopping…") : String(localized: "Stop this job"), tone: .destructive)
      }
      .buttonStyle(.plain)
      .disabled(store.killInFlight || store.killAvailability.isUnavailable)
      .accessibilityIdentifier("job-kill-button")
      if store.killAvailability.isUnavailable {
        Text("This host does not expose remote job kill.").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      } else {
        Text("Stop is sent once to the host after confirmation. It never runs from this phone and is never retried blindly.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
    }
    }
    .alert("Stop this job?", isPresented: $confirmingKill) {
      Button("Stop job", role: .destructive) {
        Task {
          let receipt = await store.kill(sessionID: sessionID)
          await model.jobs.load(scope: scope, sessionID: sessionID)
          _ = receipt
        }
      }
      Button("Cancel", role: .cancel) {}
    } message: {
      Text("The host stops this background job and records the reason as cancelled by the user.")
    }
  }

  @MainActor private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = JobOpsStore(transport: transport)
    store = created
    storeOwner = owner
    await created.open(job: job, sessionID: sessionID)
    if !created.outputEof { follow = true; created.setFollowing(true) } else { follow = false }
  }
}

// MARK: - Schedules

struct ScheduleOpsHubSheet: View {
  let sessionID: String?
  var body: some View {
    DSSheetScaffold(title: "Schedules") { ScheduleListView(sessionID: sessionID) }
  }
}

struct ScheduleEditorContext: Identifiable {
  let id: String
  let task: ScheduleTask?
}

struct ScheduleListView: View {
  @Environment(AppModel.self) private var model
  let sessionID: String?
  @State private var store: ScheduleOpsStore?
  @State private var storeOwner: ObjectIdentifier?
  @State private var editorTarget: ScheduleEditorContext?
  @State private var historyTask: ScheduleTask?
  @State private var deleteTarget: ScheduleTask?
  @State private var confirmingCleanup = false

  var body: some View {
    Group {
      if let store { listContent(store) }
      else if model.jobs.opsTransport == nil {
        DSEmptyState(icon: .clock, title: "Schedules unavailable", detail: "A live host bridge connection is required.")
      } else { ProgressView() }
    }
    .dsCanvas()
    .navigationTitle("Schedules")
    .navigationBarTitleDisplayMode(.inline)
    .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
    .onDisappear { store?.stop() }
    .sheet(item: $editorTarget) { target in
      if let store {
        ScheduleEditorView(store: store, task: target.task, defaultSessionID: sessionID, knownSessions: model.store.sessions.filter { !$0.isSubagent && $0.archived != true }.map { (id: $0.id, title: Roster.label(for: $0, names: model.store.titles)) })
      }
    }
    .sheet(item: $historyTask) { task in
      if let store { ScheduleHistorySheet(store: store, task: task) }
    }
    .alert("Delete this schedule?", isPresented: Binding(
      get: { deleteTarget != nil },
      set: { if !$0 { deleteTarget = nil } })) {
      Button("Delete", role: .destructive) {
        if let task = deleteTarget, let store { Task { _ = await store.delete(task: task) } }
        deleteTarget = nil
      }
      Button("Cancel", role: .cancel) { deleteTarget = nil }
    } message: {
      Text("The host removes the task and its saved delivery history.")
    }
  }

  @ViewBuilder private func listContent(_ store: ScheduleOpsStore) -> some View {
    List {
      Section {
        Picker("Filter", selection: Binding(
          get: { store.filter },
          set: { next in Task { await store.load(filter: next) } })) {
          Text("All").tag(ScheduleActiveFilter.all)
          Text("Active").tag(ScheduleActiveFilter.active)
          Text("Inactive").tag(ScheduleActiveFilter.inactive)
        }
        .pickerStyle(.segmented).listRowBackground(Color.clear).accessibilityIdentifier("schedule-filter")
      }
      .listRowSeparator(.hidden)

      if let error = store.errorMessage {
        Section { DSBanner(kind: .failure, failure: DSFailure(text: error)).accessibilityIdentifier("schedule-error") }
          .listRowBackground(Color.clear)
      }
      if let notice = store.noticeMessage {
        Section { DSBanner(kind: .notice, text: notice).accessibilityIdentifier("schedule-notice") }
          .listRowBackground(Color.clear)
      }
      if let conflict = store.conflict {
        Section {
          VStack(alignment: .leading, spacing: DS.Space.s) {
            Text("Schedule changed on another device").font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
            Text("Host kept the newer revision (\(conflict.taskID)). Your change was not applied.")
              .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
            HStack(spacing: DS.Space.m) {
              Button("Reapply mine") { Task { _ = await store.reapplyConflict() } }
                .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(store.mutationInFlight)
                .accessibilityIdentifier("schedule-conflict-reapply")
              Button("Reload host version") { Task { await store.refresh(silent: false) } }
                .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).disabled(store.loading)
                .accessibilityIdentifier("schedule-conflict-reload")
            }
          }
        }
      }

      if store.availability.isUnavailable {
        Section {
          DSEmptyState(icon: .clock, title: "Schedules not supported", detail: "This host or bridge does not serve the schedule endpoints (schedule.v1).")
            .accessibilityIdentifier("schedule-unsupported")
        }
      } else {
        Section {
          if store.tasks.isEmpty {
            Text(store.loading ? "Loading schedules…" : "No schedules match this filter.")
              .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          } else {
            ForEach(store.tasks) { task in
              scheduleRow(store, task: task)
            }
          }
          if store.hasMore {
            Button(store.loadingMore ? "Loading…" : "Load more") { Task { await store.loadMore() } }
              .disabled(store.loadingMore).accessibilityIdentifier("schedule-load-more")
          }
        } footer: {
          Text("Host holds \(store.total) matching task(s); active tasks come first." + (store.newSessionIntervalSeconds.map { " New-session minimum spacing: \($0)s." } ?? ""))
        }
        Section {
          Button("New schedule…") { editorTarget = ScheduleEditorContext(id: "new", task: nil) }
            .accessibilityIdentifier("schedule-new-button")
          Button("Remove ended schedules…", role: .destructive) { confirmingCleanup = true }
            .disabled(store.mutationInFlight).accessibilityIdentifier("schedule-cleanup-button")
        }
      }
    }
    .listStyle(.insetGrouped).scrollContentBackground(.hidden).tint(DSColor.accent)
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button { editorTarget = ScheduleEditorContext(id: "new", task: nil) } label: {
          Image(systemName: "plus")
        }
        .accessibilityIdentifier("schedule-toolbar-new")
      }
    }
    .refreshable { await store.refresh(silent: false) }
    .alert("Remove all ended schedules?", isPresented: $confirmingCleanup) {
      Button("Remove ended", role: .destructive) { Task { _ = await store.deleteInactive() } }
      Button("Cancel", role: .cancel) {}
    } message: {
      Text("The host deletes every ended task in one call.")
    }
  }

  @ViewBuilder private func scheduleRow(_ store: ScheduleOpsStore, task: ScheduleTask) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Button { editorTarget = ScheduleEditorContext(id: task.id, task: task) } label: {
        VStack(alignment: .leading, spacing: DS.Space.xs) {
          HStack {
            Text(task.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).dsMultiline()
            Spacer(minLength: DS.Space.s)
            Text(task.status)
              .font(DS.Typography.l3)
              .foregroundStyle(task.isActive ? DSColor.ok : (task.isEnded ? DSColor.tertiaryLabel : DSColor.warning))
          }
          Text(task.timingSummary).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          Text(task.prompt).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).lineLimit(2).dsMultiline()
          HStack(spacing: DS.Space.s) {
            Text(task.targetKind).font(DS.Typography.l4)
            if let next = task.scheduledAt { Text("· next \(next)").font(DS.Typography.l4) }
            if task.executionActive { Text("· running").font(DS.Typography.l4).foregroundStyle(DSColor.ok) }
          }
          .foregroundStyle(DSColor.tertiaryLabel)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
      }
      .buttonStyle(.plain).accessibilityIdentifier("schedule-row-\(task.id)")
      HStack(spacing: DS.Space.m) {
        if task.status != "ended" {
          Button(task.isPaused ? "Resume" : "Pause") {
            Task { _ = await store.setPaused(!task.isPaused, task: task) }
          }
          .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(store.mutationInFlight)
          .accessibilityIdentifier("schedule-pause-\(task.id)")
        }
        Button("Run now") { Task { _ = await store.runNow(task: task) } }
          .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(store.mutationInFlight)
          .accessibilityIdentifier("schedule-run-\(task.id)")
        Button("History") { historyTask = task }
          .font(DS.Typography.l2).foregroundStyle(DSColor.accent)
          .accessibilityIdentifier("schedule-history-\(task.id)")
        Spacer(minLength: DS.Space.s)
        Button("Delete", role: .destructive) { deleteTarget = task }
          .font(DS.Typography.l2).disabled(store.mutationInFlight)
          .accessibilityIdentifier("schedule-delete-\(task.id)")
      }
    }
    .padding(.vertical, DS.Space.xxs)
  }

  private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = ScheduleOpsStore(transport: transport)
    store = created
    storeOwner = owner
    await created.load()
  }
}

struct ScheduleHistorySheet: View {
  @Environment(\.dismiss) private var dismiss
  let store: ScheduleOpsStore
  let task: ScheduleTask

  var body: some View {
    DSSheetScaffold(title: "Delivery history") {
      List {
        Section {
          Text(task.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
          if let notice = store.historyNotice {
            Text(notice).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          }
        }
        Section {
          if store.history.isEmpty {
            Text(store.historyLoading ? "Loading deliveries…" : "No saved deliveries for this schedule.")
              .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          } else {
            ForEach(store.history) { record in
              VStack(alignment: .leading, spacing: DS.Space.xs) {
                Text("Delivered \(record.deliveredAt)").font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
                Text("Target session: \(record.targetSessionID)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
                if let prompt = record.prompt, !prompt.isEmpty {
                  Text(prompt).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).lineLimit(3).dsMultiline()
                }
              }
            }
            if store.historyNextBefore != nil {
              Button("Load older deliveries") { Task { await store.loadHistory(id: task.id, reset: false) } }
                .disabled(store.historyLoading).accessibilityIdentifier("schedule-history-more")
            }
          }
        }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden).dsCanvas()
      .task { await store.loadHistory(id: task.id, reset: true) }
    }
  }
}

struct ScheduleEditorView: View {
  @Environment(\.dismiss) private var dismiss
  let store: ScheduleOpsStore
  let task: ScheduleTask?
  let defaultSessionID: String?
  let knownSessions: [(id: String, title: String)]

  @State private var loaded = false
  @State private var title = ""
  @State private var prompt = ""
  @State private var kind = "every"
  @State private var afterSeconds = "60"
  @State private var atText = ""
  @State private var everySeconds = "300"
  @State private var clockTime = "09:00:00"
  @State private var timeZone = TimeZone.current.identifier
  @State private var weekdays: Set<Int> = [1, 2, 3, 4, 5]
  @State private var cronExpression = "0 9 * * *"
  @State private var rruleText = ""
  @State private var targetKind = "new_once"
  @State private var targetSessionID = ""
  @State private var activeValue = true
  @State private var originalActive = true
  @State private var localError: String?

  var body: some View {
    DSSheetScaffold(title: task == nil ? String(localized: "New schedule") : String(localized: "Edit schedule")) {
      Form {
        Section("Task") {
          TextField("Title", text: $title).accessibilityIdentifier("schedule-edit-title")
          TextField("Prompt to deliver", text: $prompt, axis: .vertical).lineLimit(3...8)
            .accessibilityIdentifier("schedule-edit-prompt")
        }
        Section("Timing") {
          Picker("Kind", selection: $kind) {
            Text("After delay (once)").tag("after")
            Text("At (once)").tag("at")
            Text("Every interval").tag("every")
            Text("Daily").tag("daily")
            Text("Weekly").tag("weekly")
            Text("Cron").tag("cron")
            Text("RRULE").tag("rrule")
          }
          .accessibilityIdentifier("schedule-edit-kind")
          timingFields
        }
        Section("Destination") {
          Picker("Target", selection: $targetKind) {
            Text("Existing session").tag("session")
            Text("New session once").tag("new_once")
            Text("Fresh session each run").tag("new")
          }
          .accessibilityIdentifier("schedule-edit-target")
          if targetKind == "session" {
            TextField("Session ID", text: $targetSessionID)
              .textInputAutocapitalization(.never).autocorrectionDisabled()
              .accessibilityIdentifier("schedule-edit-target-session")
            if !knownSessions.isEmpty {
              Menu("Pick from known sessions") {
                ForEach(knownSessions, id: \.id) { item in
                  Button(item.title.isEmpty ? item.id : item.title) { targetSessionID = item.id }
                }
              }
              .font(DS.Typography.l2)
            }
          }
        }
        if task != nil {
          Section {
            Toggle("Active", isOn: $activeValue).tint(DSColor.accent).accessibilityIdentifier("schedule-edit-active")
          }
        }
        if let error = localError ?? store.errorMessage {
          Section { Text(error).font(DS.Typography.l3).foregroundStyle(DSColor.danger).dsMultiline() }
        }
        if store.conflict != nil {
          Section {
            Text("The host has a newer revision of this schedule. Reapply explicitly to write your draft over the latest version.")
              .font(DS.Typography.l3).foregroundStyle(DSColor.warning).dsMultiline()
            Button("Reapply my draft to latest") {
              Task {
                guard let patch = buildPatch(forEdit: true), let task else { return }
                guard let fresh = await store.view(id: task.id) else { return }
                if await store.update(id: task.id, patch: patch, expectedUpdatedAt: fresh.updatedAt) { dismiss() }
              }
            }
            .accessibilityIdentifier("schedule-edit-reapply")
          }
        }
        Section {
          Button(task == nil ? "Create schedule" : "Save changes") { save() }
            .disabled(store.mutationInFlight)
            .accessibilityIdentifier("schedule-edit-save")
        }
      }
      .tint(DSColor.accent).scrollContentBackground(.hidden).dsCanvas()
      .onAppear { loadInitial() }
    }
  }

  private var scheduleClock: some View {
    let zone = TimeZone(identifier: timeZone) ?? .current
    let clock = DateFormatter()
    clock.locale = Locale(identifier: "en_US_POSIX")
    clock.timeZone = zone
    clock.dateFormat = "HH:mm:ss"
    return Group {
      DatePicker("Time of day", selection: Binding(
        get: { clock.date(from: clockTime) ?? clock.date(from: clockTime + ":00") ?? Date() },
        set: { clockTime = clock.string(from: $0) }), displayedComponents: .hourAndMinute)
        .environment(\.timeZone, zone)
      TextField("Time HH:mm:ss", text: $clockTime).textInputAutocapitalization(.never).autocorrectionDisabled()
    }
  }

  @ViewBuilder private var timingFields: some View {
    switch kind {
    case "after":
      TextField("Delay seconds", text: $afterSeconds).keyboardType(.numberPad)
    case "at":
      DatePicker("Date and time", selection: Binding(
        get: { ISO8601DateFormatter().date(from: atText) ?? Date() },
        set: { atText = ISO8601DateFormatter().string(from: $0) }))
      TextField("RFC 3339 UTC time (e.g. 2026-12-29T09:00:00Z)", text: $atText)
        .textInputAutocapitalization(.never).autocorrectionDisabled()
    case "every":
      TextField("Interval seconds (min 60)", text: $everySeconds).keyboardType(.numberPad)
    case "daily":
      scheduleClock
      TextField("IANA time zone", text: $timeZone).textInputAutocapitalization(.never).autocorrectionDisabled()
    case "weekly":
      scheduleClock
      TextField("IANA time zone", text: $timeZone).textInputAutocapitalization(.never).autocorrectionDisabled()
      HStack(spacing: DS.Space.xs) {
        ForEach(1...7, id: \.self) { day in
          Button(weekdayShort(day)) {
            if weekdays.contains(day) { weekdays.remove(day) } else { weekdays.insert(day) }
          }
          .font(DS.Typography.l4)
          .padding(.horizontal, 6).padding(.vertical, 6)
          .background(weekdays.contains(day) ? DSColor.accentSoft : Color.clear, in: Capsule())
        }
      }
    case "cron":
      TextField("Cron (5 fields)", text: $cronExpression).textInputAutocapitalization(.never).autocorrectionDisabled()
      TextField("IANA time zone", text: $timeZone).textInputAutocapitalization(.never).autocorrectionDisabled()
    default:
      TextField("RRULE text", text: $rruleText, axis: .vertical).lineLimit(2...5)
    }
  }

  private func loadInitial() {
    guard !loaded else { return }
    loaded = true
    if atText.isEmpty {
      atText = ISO8601DateFormatter().string(from: Date().addingTimeInterval(3600))
    }
    targetSessionID = defaultSessionID ?? knownSessions.first?.id ?? ""
    guard let task else { return }
    title = task.title; prompt = task.prompt
    kind = task.kind
    activeValue = task.isActive; originalActive = task.isActive
    switch task.timing {
    case .after(let seconds): afterSeconds = String(seconds)
    case .atRFC3339(let value): atText = value
    case .every(let seconds): everySeconds = String(seconds)
    case .daily(let time, let zone): clockTime = time; timeZone = zone
    case .weekly(let time, let zone, let days): clockTime = time; timeZone = zone; weekdays = Set(days)
    case .cron(let expression, let zone): cronExpression = expression; timeZone = zone
    case .rrule(let rule): rruleText = rule
    case .atLocal(let date, let time, let zone):
      atText = Self.rfc3339(date: date, time: time, timeZone: zone) ?? ""
    case nil: break
    }
    if task.targetKind == "session", let targetSessionID = task.targetSessionID {
      targetKind = "session"; self.targetSessionID = targetSessionID
    } else if task.targetKind == "new" {
      targetKind = "new"
    } else {
      targetKind = "new_once"
    }
  }

  private static func rfc3339(date: String, time: String, timeZone: String) -> String? {
    let formatter = DateFormatter()
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.timeZone = TimeZone(identifier: timeZone) ?? TimeZone(secondsFromGMT: 0)
    for format in ["yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"] {
      formatter.dateFormat = format
      if let parsed = formatter.date(from: "\(date) \(time)") {
        return ISO8601DateFormatter().string(from: parsed)
      }
    }
    return nil
  }

  private func buildTiming() -> ScheduleTimingInput? {
    switch kind {
    case "after": return Int(afterSeconds).map { .after(seconds: $0) }
    case "at": return .atRFC3339(atText.trimmingCharacters(in: .whitespacesAndNewlines))
    case "every": return Int(everySeconds).map { .every(seconds: $0) }
    case "daily": return .daily(time: clockTime, timeZone: timeZone)
    case "weekly": return .weekly(time: clockTime, timeZone: timeZone, weekdays: Array(weekdays))
    case "cron": return .cron(expression: cronExpression, timeZone: timeZone)
    default: return .rrule(rruleText)
    }
  }

  private func buildTarget() -> ScheduleTargetInput? {
    switch targetKind {
    case "session": return .session(sessionID: targetSessionID.trimmingCharacters(in: .whitespacesAndNewlines))
    case "new": return .newSession(create: nil)
    default: return .newOnce(create: nil)
    }
  }

  private func buildPatch(forEdit: Bool) -> SchedulePatchInput? {
    guard let timing = buildTiming() else { localError = "Enter a numeric delay/interval."; return nil }
    localError = nil
    let target = buildTarget()
    if task == nil || !forEdit {
      return SchedulePatchInput(title: title, prompt: prompt, timing: timing, target: target)
    }
    return SchedulePatchInput(
      title: title == task?.title ? nil : title,
      prompt: prompt == task?.prompt ? nil : prompt,
      timing: timingChanged(timing) ? timing : nil,
      target: targetKind == task?.targetKind ? nil : target,
      active: activeValue != originalActive ? activeValue : nil)
  }

  private func timingChanged(_ timing: ScheduleTimingInput) -> Bool {
    guard let existing = task?.timing else { return true }
    // Always include timing when kind differs or user-edited text differs from stored canonical input.
    switch (existing, timing) {
    case (.after(let a), .after(let b)): return a != b
    case (.atRFC3339(let a), .atRFC3339(let b)): return a != b
    case (.every(let a), .every(let b)): return a != b
    case (.daily(let t1, let z1), .daily(let t2, let z2)): return t1 != t2 || z1 != z2
    case (.weekly(let t1, let z1, let d1), .weekly(let t2, let z2, let d2)): return t1 != t2 || z1 != z2 || d1.sorted() != d2.sorted()
    case (.cron(let e1, let z1), .cron(let e2, let z2)): return e1 != e2 || z1 != z2
    case (.rrule(let r1), .rrule(let r2)): return r1 != r2
    default: return true
    }
  }

  private func save() {
    if task == nil {
      guard let timing = buildTiming() else { localError = "Enter a numeric delay/interval."; return }
      Task {
        let ok = await store.create(title: title, prompt: prompt, timing: timing, target: buildTarget())
        if ok { dismiss() }
      }
    } else if let task, let patch = buildPatch(forEdit: true) {
      Task {
        let ok = await store.update(id: task.id, patch: patch, expectedUpdatedAt: task.updatedAt)
        if ok { dismiss() }
      }
    }
  }

  private func weekdayShort(_ day: Int) -> String {
    ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"][max(0, min(6, day - 1))]
  }
}
// MARK: - Read-only workspace files

struct FileBrowserView: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let rootPath: String?
  @State private var store: FileBrowserStore?
  @State private var storeOwner: ObjectIdentifier?

  private var effectiveRoot: String? {
    rootPath ?? model.store.sessions.first(where: { $0.id == sessionID })?.workspacePath
  }

  var body: some View {
    Group {
      if let store { content(store) }
      else if model.jobs.opsTransport == nil {
        DSEmptyState(icon: .folder, title: "Files unavailable", detail: "A live host bridge connection is required.")
      } else { ProgressView() }
    }
    .dsCanvas()
    .navigationTitle("Workspace files")
    .navigationBarTitleDisplayMode(.inline)
    .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
  }

  @ViewBuilder private func content(_ store: FileBrowserStore) -> some View {
    VStack(spacing: 0) {
      HStack(spacing: DS.Space.s) {
        TextField("Search workspace files…", text: Binding(
          get: { store.searchQuery }, set: { store.searchQuery = $0 }))
          .textFieldStyle(.roundedBorder).textInputAutocapitalization(.never).autocorrectionDisabled()
          .accessibilityIdentifier("file-search-input")
          .onSubmit { Task { await store.runSearch() } }
        Button("Search") { Task { await store.runSearch() } }
          .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(store.searching)
          .accessibilityIdentifier("file-search-button")
        if store.searchResults != nil {
          Button("Clear") { store.clearSearch() }.font(DS.Typography.l2)
        }
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.top, DS.Space.s)
      HStack(spacing: DS.Space.m) {
        Toggle("Hidden files", isOn: Binding(
          get: { store.includeHidden },
          set: { store.includeHidden = $0; Task { await store.runSearch() } }))
          .font(DS.Typography.l3).tint(DSColor.accent)
        Toggle("Respect gitignore", isOn: Binding(
          get: { store.respectGitignore },
          set: { store.respectGitignore = $0; Task { await store.runSearch() } }))
          .font(DS.Typography.l3).tint(DSColor.accent)
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.xs)

      List {
        if store.availability.isUnavailable {
          Section {
            DSEmptyState(icon: .folder, title: "Files not supported", detail: "This host or bridge does not serve read-only workspace files (files.read.v1).")
              .accessibilityIdentifier("files-unsupported")
          }
        } else {
          if let error = store.errorMessage {
            Section { DSBanner(kind: .failure, failure: DSFailure(text: error)) }
          }
          if store.rootPath == nil || store.currentPath.isEmpty {
            Section("Workspace root") {
              Text("The session workspace root was not reported. Enter its absolute path to browse read-only.")
                .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
              TextField("/absolute/workspace/path", text: Binding(
                get: { store.rootDraft }, set: { store.rootDraft = $0 }))
                .textInputAutocapitalization(.never).autocorrectionDisabled()
              Button("Open directory") { Task { await store.openRootFromDraft() } }
                .accessibilityIdentifier("files-open-root")
            }
          } else {
            Section {
              ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: DS.Space.s) {
                  ForEach(Array(store.breadcrumbs.enumerated()), id: \.offset) { entry in
                    Button(entry.element.label) {
                      Task { await store.openBreadcrumb(path: entry.element.path) }
                    }
                    .font(DS.Typography.l3)
                    .foregroundStyle(entry.offset == store.breadcrumbs.count - 1 ? DSColor.onSurface : DSColor.accent)
                  }
                }
              }
            } header: {
              Text(store.relativePath.isEmpty ? "Workspace root" : "Workspace: " + store.relativePath)
            }
          }

          if let matches = store.searchResults {
            Section {
              if let searchError = store.searchError {
                Text(searchError).font(DS.Typography.l3).foregroundStyle(DSColor.danger)
              }
              if matches.isEmpty {
                Text(store.searching ? "Searching…" : "No matching files or folders.").foregroundStyle(DSColor.secondaryLabel)
              } else {
                ForEach(matches) { match in
                  Button { Task { await store.openSearchMatch(match) } } label: {
                    DSListRow(
                      icon: match.isDirectory ? .folder : .page,
                      title: match.path,
                      subtitle: match.isDirectory ? String(localized: "Folder") : String(localized: "File")) {
                      DSListAccessory(kind: .disclosure)
                    }
                  }
                  .buttonStyle(.plain).accessibilityIdentifier("file-match-\(match.path)")
                }
              }
            } footer: {
              Text((store.searchTruncated ? "Host result cap reached. " : "") + (store.searchIncomplete ? "File scan was incomplete — narrow the query." : ""))
            }
          } else {
            Section {
              ForEach(store.visibleEntries) { entry in
                if entry.isDirectory {
                  Button { Task { await store.openDirectory(name: entry.name, path: entry.absolutePath(in: store.currentPath)) } } label: {
                    DSListRow(icon: .folder, title: entry.name, subtitle: String(localized: "Folder")) { DSListAccessory(kind: .disclosure) }
                  }
                  .buttonStyle(.plain).accessibilityIdentifier("file-dir-\(entry.name)")
                } else if entry.isFile {
                  Button { Task { await store.openFile(entry: entry) } } label: {
                    DSListRow(icon: .page, title: entry.name, subtitle: entry.size.map { ByteCountFormatter.string(fromByteCount: Int64($0), countStyle: .file) }) {
                      DSListAccessory(kind: .disclosure)
                    }
                  }
                  .buttonStyle(.plain).accessibilityIdentifier("file-entry-\(entry.name)")
                } else {
                  DSListRow(icon: .warningTriangle, title: entry.name, subtitle: String(localized: "Other filesystem entry — cannot be previewed"))
                }
              }
              if store.canShowMore {
                Button("Show more (\(max(0, store.entries.count - store.visibleCount)) hidden on phone)") { store.showMore() }
                  .font(DS.Typography.l2).accessibilityIdentifier("files-show-more")
              }
            } header: {
              Text(store.loading ? "Loading…" : "\(store.entries.count) entries")
            } footer: {
              Text((store.listingTruncated ? "The host capped this directory listing. Use Search to find items beyond the cap. " : "") + "Read-only browser: files are never modified from this phone.")
            }
          }
        }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden).tint(DSColor.accent)
    }
    .sheet(isPresented: Binding(
      get: { store.preview != nil },
      set: { presented in if !presented { store.closePreview() } })) {
      FilePreviewSheet(store: store).id(store.preview?.absolutePath)
    }
  }

  private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = FileBrowserStore(transport: transport, sessionID: sessionID, rootPath: effectiveRoot)
    store = created
    storeOwner = owner
    await created.openInitial()
  }
}

struct FilePreviewSheet: View {
  @State private var source = false
  let store: FileBrowserStore
  var body: some View {
    DSSheetScaffold(title: store.preview?.name ?? String(localized: "File preview")) {
      Group {
        if let preview = store.preview {
          ScrollView {
            VStack(alignment: .leading, spacing: DS.Space.m) {
              Text(preview.absolutePath).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
              if preview.versionConflict {
                DSBanner(
                  kind: .action, text: String(localized: "This file changed on the host while you were reading it."),
                  action: DSBanner.Action(title: "Reload from start") { Task { await store.reloadPreviewFromStart() } })
              }
              if let error = preview.error {
                DSBanner(kind: .failure, failure: DSFailure(text: error))
              }
              if preview.loading {
                ProgressView()
              } else if preview.mode == .text {
                if preview.isMarkdown {
                  Picker("Markdown", selection: $source) {
                    Text("Preview").tag(false)
                    Text("Source").tag(true)
                  }
                  .pickerStyle(.segmented).accessibilityIdentifier("file-preview-mode")
                }
                if preview.isMarkdown && !source && !preview.textBuffer.text.isEmpty {
                  DSMarkdown(preview.textBuffer.text)
                    .padding(DS.Space.m).dsContentSurface(DS.Radius.card)
                    .accessibilityIdentifier("file-preview-markdown")
                } else {
                  Text(preview.textBuffer.text.isEmpty ? String(localized: "Empty file") : preview.textBuffer.text)
                    .font(.system(.caption, design: .monospaced)).foregroundStyle(DSColor.onSurface)
                    .textSelection(.enabled).dsMultiline()
                    .padding(DS.Space.m).dsContentSurface(DS.Radius.card)
                    .accessibilityIdentifier("file-preview-text")
                }
                if store.preview?.textBuffer.stoppedByPhoneLimit == true {
                  Text("Preview paused on this phone to keep memory bounded.")
                    .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
                } else if store.preview?.canLoadMore == true {
                  Button(preview.loadingMore ? "Loading…" : "Read next lines (from line \(preview.textBuffer.nextOffset))") {
                    Task { await store.loadMorePreview() }
                  }
                  .font(DS.Typography.l2).foregroundStyle(DSColor.accent).disabled(preview.loadingMore)
                  .accessibilityIdentifier("file-preview-more")
                }
                Button("Hex preview of first bytes") { Task { await store.showBytePreview() } }
                  .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
              } else {
                if let summary = preview.binarySummary {
                  Text(summary).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
                }
                Text(preview.binaryHex ?? "").font(.system(.caption2, design: .monospaced)).textSelection(.enabled).dsMultiline()
              }
            }
            .padding(DS.Metric.contentInset).dsLeading()
          }
        } else {
          ProgressView()
        }
      }
      .dsCanvas()
    }
  }
}

// MARK: - Interactive terminals

struct TerminalOpenTarget: Identifiable, Hashable {
  let id: String
}

struct TerminalListSheetView: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  @State private var store: TerminalStore?
  @State private var storeOwner: ObjectIdentifier?
  @State private var selectedShell: String = ""
  @State private var openTarget: TerminalOpenTarget?
  @State private var closeTarget: TerminalInfo?

  var body: some View {
    Group {
      if let store { content(store) }
      else if model.jobs.opsTransport == nil {
        DSEmptyState(icon: .terminal, title: "Terminals unavailable", detail: "A live host bridge connection is required.")
      } else { ProgressView() }
    }
    .dsCanvas()
    .navigationTitle("Terminals")
    .navigationBarTitleDisplayMode(.inline)
    .navigationDestination(item: $openTarget) { target in
      TerminalDetailView(sessionID: sessionID, terminalID: target.id)
    }
    .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
    .onDisappear { if openTarget == nil { store?.stop() } }
    .alert("Close this terminal?", isPresented: Binding(
      get: { closeTarget != nil },
      set: { if !$0 { closeTarget = nil } })) {
      Button("Close & stop shell", role: .destructive) {
        if let target = closeTarget, let store {
          Task { _ = await store.close(id: target.id) }
        }
        closeTarget = nil
      }
      Button("Cancel", role: .cancel) { closeTarget = nil }
    } message: {
      Text("Closing kills the shell and its child processes on the host. Leaving or detaching never stops the shell.")
    }
  }

  @ViewBuilder private func content(_ store: TerminalStore) -> some View {
    List {
      if store.availability.isUnavailable {
        Section {
          DSEmptyState(icon: .terminal, title: "Terminals not supported", detail: "This bridge or host does not serve terminal.v1.")
            .accessibilityIdentifier("terminals-unsupported")
        }
      } else {
        if let error = store.errorMessage {
          Section { DSBanner(kind: .failure, failure: DSFailure(text: error)) }
        }
        if let notice = store.noticeMessage {
          Section { DSBanner(kind: .notice, text: notice) }
        }
        Section("Open a new shell") {
          Picker("Shell", selection: $selectedShell) {
            Text("Host default").tag("")
            ForEach(store.shells) { shell in
              Text("\(shell.name) — \(shell.path)").tag(shell.path)
            }
          }
          .accessibilityIdentifier("terminal-shell-picker")
          Button("Create & open terminal") {
            Task {
              let shell = selectedShell.isEmpty ? nil : selectedShell
              if let created = await store.create(cols: 80, rows: 24, shellPath: shell) {
                openTarget = TerminalOpenTarget(id: created.id)
              }
            }
          }
          .accessibilityIdentifier("terminal-create-button")
        }
        Section {
          if store.terminals.isEmpty {
            Text(store.loading ? "Loading terminals…" : "No terminals retained for this session.")
              .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          } else {
            ForEach(store.terminals) { term in
              VStack(alignment: .leading, spacing: DS.Space.xs) {
                Button { openTarget = TerminalOpenTarget(id: term.id) } label: {
                  DSListRow(
                    icon: .terminal,
                    title: term.title,
                    subtitle: "\(term.state) · \(term.cols)×\(term.rows) · \(term.control == "agent" ? "Agent controls" : "You control")") {
                    DSListAccessory(kind: .disclosure)
                  }
                }
                .buttonStyle(.plain).accessibilityIdentifier("terminal-open-\(term.id)")
                if !term.cwd.isEmpty {
                  Text(term.cwd).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
                }
                HStack {
                  Spacer()
                  Button("Close…", role: .destructive) { closeTarget = term }
                    .font(DS.Typography.l3).accessibilityIdentifier("terminal-close-\(term.id)")
                }
              }
            }
          }
        } footer: {
          Text("Retained for this Host lifetime. Opening a terminal attaches to its current screen; the shell keeps running if you go back or detach.")
        }
      }
    }
    .listStyle(.insetGrouped).scrollContentBackground(.hidden).tint(DSColor.accent)
    .refreshable { await store.refresh() }
  }

  private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = TerminalStore(transport: transport, sessionID: sessionID)
    store = created
    storeOwner = owner
    await created.open(sessionID: sessionID)
  }
}

struct TerminalDetailView: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let terminalID: String
  @State private var store: TerminalStore?
  @State private var confirmingClose = false
  @State private var renameDraft = ""
  @State private var showingRename = false

  var body: some View {
    Group {
      if let store { content(store) }
      else { ProgressView() }
    }
    .dsCanvas()
    .navigationTitle(store?.info?.title ?? store?.terminals.first(where: { $0.id == terminalID })?.title ?? "Terminal")
    .navigationBarTitleDisplayMode(.inline)
    .task(id: ObjectIdentifier(model.jobs)) { await attachOnce() }
    .onDisappear {
      if let current = store {
        Task { await current.detachCurrent(); current.stop() }
      }
    }
    .alert("Close terminal and stop shell?", isPresented: $confirmingClose) {
      Button("Close & stop", role: .destructive) {
        if let store { Task { if await store.close(id: terminalID) { } } }
      }
      Button("Cancel", role: .cancel) {}
    } message: {
      Text("This kills the shell process on the host. Detaching instead leaves the shell running.")
    }
    .alert("Rename terminal", isPresented: $showingRename) {
      TextField("Title", text: $renameDraft)
      Button("Save") {
        if let store { Task { _ = await store.rename(id: terminalID, title: renameDraft) } }
      }
      Button("Cancel", role: .cancel) {}
    }
  }

  @ViewBuilder private func content(_ store: TerminalStore) -> some View {
    VStack(spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        HStack(spacing: DS.Space.s) {
          DSStatusDot(role: stateRole(store.connectionState), label: stateWord(store.connectionState), showsLabel: false, size: .small)
          Text(stateWord(store.connectionState)).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
          Text("· \(store.screen.cols)×\(store.screen.rows)").font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
          Spacer(minLength: DS.Space.s)
          Text(store.info?.control == "agent" ? "Agent input" : "User input").font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
        }
        if let error = store.lastInputError {
          Text(error).font(DS.Typography.l4).foregroundStyle(DSColor.warning).dsMultiline()
        }
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.top, DS.Space.s)

      GeometryReader { geo in
        ScrollView {
          Text(store.screen.plainText.isEmpty ? String(localized: "Waiting for terminal screen…") : store.screen.plainText)
            .font(.system(size: 11, design: .monospaced))
            .foregroundStyle(DSColor.onSurface)
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(DS.Space.s)
            .id("terminal-screen-bottom")
        }
        .defaultScrollAnchor(.bottom)
        .background(DSColor.surface1, in: RoundedRectangle(cornerRadius: DS.Radius.card))
        .overlay(RoundedRectangle(cornerRadius: DS.Radius.card).stroke(DSColor.separator, lineWidth: 1))
        .padding(.horizontal, DS.Metric.contentInset)
        .onChange(of: geo.size) { _, newSize in
          let cols = max(20, min(200, Int(newSize.width / 7.2)))
          store.resize(cols: cols, rows: max(12, min(80, Int(newSize.height / 15))))
        }
      }
      .frame(height: 260)
      .accessibilityIdentifier("terminal-screen")

      HStack(spacing: DS.Space.m) {
        if store.isAttached {
          Button("Detach (keep running)") { Task { await store.detachCurrent() } }
            .font(DS.Typography.l2).foregroundStyle(DSColor.accent)
            .accessibilityIdentifier("terminal-detach-button")
        } else {
          Button("Re-attach (fresh snapshot)") { Task { await store.attach(id: terminalID) } }
            .font(DS.Typography.l2).foregroundStyle(DSColor.accent)
            .accessibilityIdentifier("terminal-reattach-button")
        }
        Menu("More") {
          Button("Rename…") { renameDraft = store.info?.title ?? ""; showingRename = true }
          if store.info?.canHandBack == true {
            Button("Hand back to Agent") { Task { _ = await store.handBack() } }
          }
          Button("Resize 80×24") { store.resize(cols: 80, rows: 24, immediate: true) }
          Button("Resize 120×30") { store.resize(cols: 120, rows: 30, immediate: true) }
          Button("Close & stop shell…", role: .destructive) { confirmingClose = true }
        }
        .font(DS.Typography.l2).foregroundStyle(DSColor.accent)
        Spacer(minLength: 0)
      }
      .padding(.horizontal, DS.Metric.contentInset)

      Text("Detach or reconnect re-reads a host snapshot and never replays earlier input.")
        .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        .padding(.horizontal, DS.Metric.contentInset).dsLeading()

      ScrollView(.horizontal, showsIndicators: false) {
        HStack(spacing: DS.Space.s) {
          keyButton("Esc", .escape, store)
          keyButton("Tab", .tab, store)
          keyButton("^C", .ctrlC, store)
          keyButton("^D", .ctrlD, store)
          keyButton("^L", .ctrlL, store)
          keyButton("Enter", .enter, store)
          keyButton("⌫", .backspace, store)
          keyButton("↑", .up, store)
          keyButton("↓", .down, store)
          keyButton("←", .left, store)
          keyButton("→", .right, store)
        }
        .padding(.horizontal, DS.Metric.contentInset)
      }

      HStack(spacing: DS.Space.s) {
        TextField("Type to shell…", text: Binding(
          get: { store.inputDraft }, set: { store.inputDraft = $0 }), axis: .vertical)
          .textFieldStyle(.roundedBorder).lineLimit(1...4)
          .textInputAutocapitalization(.never).autocorrectionDisabled()
          .disabled(!store.canSendInput)
          .accessibilityIdentifier("terminal-input-field")
          .onSubmit { Task { _ = await store.sendDraft() } }
        Button("Send") { Task { _ = await store.sendDraft() } }
          .font(DS.Typography.l1)
          .disabled(!store.canSendInput || store.inputDraft.isEmpty)
          .accessibilityIdentifier("terminal-send-button")
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.bottom, DS.Space.s)

      if let notice = store.noticeMessage {
        Text(notice).font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          .padding(.horizontal, DS.Metric.contentInset)
      }
    }
    .alert("Hand input back to the Agent?", isPresented: Binding(
      get: { store.handBackNeedsConfirmation },
      set: { presented in if !presented { store.dismissHandBackPrompt() } })) {
      Button("Confirm hand-back") { Task { _ = await store.handBack(confirmed: true) } }
      Button("Cancel", role: .cancel) { store.dismissHandBackPrompt() }
    } message: {
      Text("A program other than the shell is in the foreground. Its output could include secrets if the Agent reads it after hand-back.")
    }
  }

  private func keyButton(_ label: String, _ key: TerminalSpecialKey, _ store: TerminalStore) -> some View {
    Button(label) { Task { _ = await store.sendKey(key) } }
      .font(DS.Typography.l2)
      .padding(.horizontal, DS.Space.s).padding(.vertical, DS.Space.xs)
      .dsContentSurface(DS.Radius.card)
      .disabled(!store.canSendInput)
      .accessibilityIdentifier("terminal-key-\(key.rawValue)")
  }

  @MainActor private func attachOnce() async {
    guard store == nil, let transport = model.jobs.opsTransport else { return }
    let created = TerminalStore(transport: transport, sessionID: sessionID)
    store = created
    await created.attach(id: terminalID, sessionID: sessionID)
  }

  private func stateRole(_ state: TerminalAttachState) -> DSStatusRole {
    switch state {
    case .attached: return .ok
    case .attaching: return .running
    case .detached, .idle: return .warning
    case .ended, .failed: return .danger
    }
  }
  private func stateWord(_ state: TerminalAttachState) -> String {
    switch state {
    case .idle: return String(localized: "Not attached")
    case .attaching: return String(localized: "Attaching…")
    case .attached: return String(localized: "Attached")
    case .detached: return String(localized: "Detached — shell still running")
    case .ended(let reason): return "Ended (\(reason))"
    case .failed: return String(localized: "Attachment failed — tap Re-attach")
    }
  }
}
