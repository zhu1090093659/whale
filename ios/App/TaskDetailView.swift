import Iconoir
import RemoteKit
import SwiftUI
struct TaskDetailView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @Environment(\.widthClass) private var widthClass
  let taskID: String
  let onOpenTask: (String) -> Void
  @State private var promptDraft = ""
  @State private var descriptionDraft = ""
  @State private var labelSelection: Set<String> = []
  @State private var seededText: (prompt: String, description: String) = ("", "")
  @State private var seededTaskID: String?
  @State private var labelDraft = ""
  @State private var labelCandidates: [String] = []
  @State private var showingNewSubtask = false
  @State private var confirming: Confirmation?
  @State private var writingCount = 0
  private var writing: Bool { writingCount > 0 }
  @State private var pendingSessionOpen: String?
  private enum Confirmation: Identifiable {
    case archive
    case delete
    var id: String {
      switch self {
      case .archive: return "archive"
      case .delete: return "delete"
      }
    }
  }
  private var board: BoardStore { model.board }
  var body: some View {
    DSSheetScaffold(title: "Task") { content }
    .onDisappear {
      guard let id = pendingSessionOpen else { return }
      pendingSessionOpen = nil
      model.log.write("NAV", "card sheet gone; landing on \(id.prefix(8))")
      model.pendingSessionPush = id
    }
    .task(id: taskID) {
      syncDrafts()
      await board.loadOptions()
    }
    .onChange(of: board.revision) { _, _ in syncDrafts() }
    .onChange(of: board.applying) { _, _ in syncDrafts() }
    .onChange(of: board.snapshot, initial: true) { _, _ in syncLabelCandidates() }
  }
  @ViewBuilder private var content: some View {
    if let task = board.task(id: taskID) {
      List {
        if let error = board.errorMessage {
          Section {
            BoardFailureBanner(text: error) { board.clearError() }
              .listRowSeparator(.hidden).accessibilityIdentifier("board-detail-error")
          }
        }
        statusSection(task)
        textSection(task)
        runSection(task)
        targetSection(task)
        scheduleSection(task)
        labelSection(task)
        subtaskSection(task)
        reviewSection(task)
        historySection(task)
        removeSection(task)
      }
      .listStyle(.plain).scrollContentBackground(.hidden).dsCanvas()
      .confirmationDialog(
        confirmationTitle(task),
        isPresented: Binding(
          get: { confirming != nil },
          set: { shown in if !shown { confirming = nil } }
        ),
        titleVisibility: .visible
      ) {
        if confirming == .delete {
          Button("Delete", role: .destructive) { write(.delete(taskID: task.id), dismisses: true) }
        } else {
          Button(task.isArchived ? "Restore" : "Archive") {
            write(task.isArchived ? .restore(taskID: task.id) : .archive(taskID: task.id))
          }
        }
        Button("Cancel", role: .cancel) {}
      } message: { Text(confirmationMessage(task)) }
      .sheet(isPresented: $showingNewSubtask) { NewTaskSheet(parentID: task.id) }
    } else {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          DSEmptyState(
            icon: .minusSquare,
            title: "This card is gone",
            detail: "It is no longer in the host's board, so there is nothing left to edit here."
          )
          DSActionButton(title: "Close", role: .primary, icon: .xmark) { dismiss() }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
      }
      .dsCanvas()
    }
  }
  private func statusSection(_ task: BoardTask) -> some View {
    Section {
      Menu {
        ForEach(BoardColumn.displayOrder, id: \.self) { column in
          Button {
            write(.move(taskID: task.id, status: column))
          } label: {
            Label { Text("Move to \(NSLocalizedString(column.title, comment: ""))") } icon: {
              DSGlyph(BoardFacts.role(column).symbol, size: 15)
            }
          }
          .disabled(task.column == column)
        }
      } label: {
        HStack(spacing: DS.Space.s) {
          DSStatusDot(role: BoardFacts.role(task.column), label: task.column.map { NSLocalizedString($0.title, comment: "") } ?? task.status)
          Spacer(minLength: DS.Space.s)
          Text("Change").font(DS.Typography.l2).foregroundStyle(DSColor.accentText)
        }
        .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
      }
      .accessibilityIdentifier("board-status-menu")
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        Text(task.title.isEmpty ? "Untitled card" : task.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
          .dsMultiline().accessibilityIdentifier("board-detail-title")
        Text(task.id).font(DS.Typography.l2.monospaced()).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
          .truncationMode(.middle)
        if let created = BoardFacts.timestamp(task.createdAt) { detailLine("Created", created) }
        if let updated = BoardFacts.timestamp(task.updatedAt ?? task.createdAt) { detailLine("Updated", updated) }
        if task.isArchived { detailLine("Archived", BoardFacts.timestamp(task.archivedAt) ?? String(localized: "yes")) }
      }
      .padding(.vertical, DS.Space.xs)
    } header: { Text("Status") }
  }
  private func textSection(_ task: BoardTask) -> some View {
    Section {
      TextField("Prompt", text: $promptDraft, axis: .vertical)
        .lineLimit(3...12).font(DS.Typography.l2.monospaced()).foregroundStyle(DSColor.onSurface)
        .accessibilityIdentifier("board-prompt")
      TextField("Description (optional)", text: $descriptionDraft, axis: .vertical)
        .lineLimit(2...8).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).accessibilityIdentifier("board-description")
      DSActionButton(title: "Save", role: .primary, icon: .download, isLoading: writing) { saveText(task) }
      .disabled(!hasTextChanges(task)).listRowSeparator(.hidden).accessibilityIdentifier("board-save")
    } header: {
      Text("Prompt and description")
    } footer: {
      Text("The prompt is what a run is asked to do; saving sends only the fields that changed, as an update patch.")
    }
  }
  private func hasTextChanges(_ task: BoardTask) -> Bool { promptDraft != task.prompt || descriptionDraft != task.description }
  private func saveText(_ task: BoardTask) {
    var patch = BoardTaskPatch()
    if promptDraft != task.prompt { patch.prompt = promptDraft }
    if descriptionDraft != task.description { patch.description = descriptionDraft }
    guard !patch.isEmpty else { return }
    write(.update(taskID: task.id, patch: patch))
  }
  @ViewBuilder private func runSection(_ task: BoardTask) -> some View {
    Section {
      if let action = BoardFacts.launch(task) {
        DSActionButton(title: BoardFacts.launchTitle(task), role: .primary, icon: .play, isLoading: writing) { write(action) }
        .disabled(board.applying).listRowSeparator(.hidden).accessibilityIdentifier("board-launch")
      }
      if let refusal = BoardFacts.launchRefusal(task) {
        Text(refusal).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
      if task.hasOpenExecution {
        SheetActionRow(title: "Force settle", icon: .xmarkCircle, isDestructive: true, isLoading: writing) {
          write(.settle(taskID: task.id))
        }
        .disabled(board.applying).accessibilityIdentifier("board-settle")
        Text("Force settle closes the open execution and records it as cancelled, so the card can be launched again.")
          .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
    } header: { Text("Run") }
  }
  @ViewBuilder private func targetSection(_ task: BoardTask) -> some View {
    Section {
      NavigationLink {
        OptionTargetList(
          title: String(localized: "Permission"),
          footer: { board in
            guard let sessionDefault = board.sessionDefaultPermission else {
              return String(localized: "The host has not said what this board's session default is, so every preset is offered.")
            }
            return String(
              format: NSLocalizedString(
                "This board's session default is %@. A preset above it needs the board UI to confirm the binding, which a phone cannot vouch for.",
                comment: ""),
              NSLocalizedString(BoardRules.name(ofPermission: sessionDefault), comment: ""))
          },
          groups: { board in
            [OptionTargetGroup(id: "perm", header: nil, rows: board.permissionChoices.map { choice in
              OptionTargetRow(
                id: choice.id, title: choice.name,
                detail: choice.isSelectable ? nil : choice.reason,
                selected: choice.id == task.permission,
                isEnabled: choice.isSelectable,
                accessibilityID: "board-permission-\(choice.id)",
                value: choice.id)
            })]
          }
        ) { id in
          write(.update(taskID: task.id, patch: BoardTaskPatch(permission: id)))
        }
      } label: {
        settingRow("Permission", value: task.permission.map {
          NSLocalizedString(BoardRules.name(ofPermission: $0), comment: "")
        } ?? String(localized: "Board default"))
      }
      NavigationLink {
        OptionTargetList(
          title: String(localized: "Model"),
          singleSection: false,
          footer: { $0.modelOptions.isEmpty ? nil : String(localized: "Picking a model keeps the current reasoning effort pin; change or reset effort separately under Reasoning effort.") },
          emptyMessage: { _ in String(localized: "The host has not answered with its model catalog yet.") },
          emptyReloadTitle: "Read the catalog",
          groups: { board in
            var order: [String] = []
            var byName: [String: [BoardModelOption]] = [:]
            for option in board.modelOptions {
              if byName[option.providerName] == nil { order.append(option.providerName) }
              byName[option.providerName, default: []].append(option)
            }
            return order.map { name in
              OptionTargetGroup(id: name, header: name, rows: (byName[name] ?? []).map { option in
                OptionTargetRow(
                  id: option.id, title: option.name,
                  detail: option.efforts.isEmpty
                    ? nil
                    : String(localized: "effort: ") + option.efforts.map(\.name).joined(separator: ", "),
                  selected: task.model == option.id,
                  isEnabled: true,
                  accessibilityID: "board-model-\(option.provider)-\(option.model)",
                  value: (option.provider, option.model))
              })
            }
          }
        ) { picked in
          write(.update(
            taskID: task.id,
            patch: BoardRules.modelPatch(provider: picked.0, model: picked.1)))
        }
      } label: { settingRow("Model", value: modelLabel(task.model)) }
      NavigationLink {
        let route: (provider: String, model: String)? = {
          guard let pinned = task.model else { return nil }
          let parts = pinned.split(separator: "/", maxSplits: 1).map(String.init)
          return parts.count == 2 ? (parts[0], parts[1]) : nil
        }()
        OptionTargetList(
          title: String(localized: "Reasoning effort"),
          singleSection: false,
          emptyMessage: { _ in
            route == nil
              ? String(localized: "No model pinned, so the run uses the board's default route.")
              : String(localized: "This model declares a single effort level, so there is nothing to choose.")
          },
          groups: { board in
            guard let route else { return [] }
            let options = board.effortOptions(provider: route.provider, model: route.model)
            guard !options.isEmpty else { return [] }
            let defaultRow = OptionTargetRow(
              id: "model-default", title: String(localized: "Model default"),
              detail: board.catalog?.defaultEffort(provider: route.provider, model: route.model).map { String(localized: "default: ") + $0 },
              selected: task.reasoningEffort?.isEmpty != false, isEnabled: true,
              accessibilityID: "board-effort-default",
              value: "")
            let effortRows = options.map { option in
              OptionTargetRow(
                id: option.id, title: option.name, detail: option.id,
                selected: option.id == task.reasoningEffort, isEnabled: true,
                accessibilityID: "board-effort-\(option.id)",
                value: option.id)
            }
            return [OptionTargetGroup(id: "effort", header: nil, rows: [defaultRow] + effortRows)]
          }
        ) { effort in
          write(.update(taskID: task.id, patch: BoardTaskPatch(reasoningEffort: effort)))
        }
      } label: { settingRow("Reasoning effort", value: task.reasoningEffort ?? String(localized: "Model default")) }
      Toggle("Reuse the previous session", isOn: binding(task.reuseSession) { on in
        write(.update(taskID: task.id, patch: BoardTaskPatch(reuseSession: on)))
      })
      .accessibilityIdentifier("board-reuse-session")
      Toggle("Run as an agent team", isOn: binding(task.teamRun) { on in
        write(.update(taskID: task.id, patch: BoardTaskPatch(teamRun: on)))
      })
      .disabled(board.teamRunAvailable != true).accessibilityIdentifier("board-team-run")
      if board.teamRunAvailable != true {
        reasonText(String(localized: "This deployment serves no Agent Teams, so a card cannot be run as one."))
      }
      Toggle("Goal run", isOn: binding(task.goalRun) { on in
        write(.update(taskID: task.id, patch: BoardTaskPatch(goalRun: on)))
      })
      .disabled(board.goalRunEnabled == false).accessibilityIdentifier("board-goal-run")
      if board.goalRunEnabled == false {
        reasonText(String(localized: "The host's native goal mode is switched off on this deployment."))
      }
    } header: {
      Text("Execution targets")
    } footer: {
      DSDisclosure(
        summary: "A target set here is this card's own; an unset one follows the board's defaults.",
        detail: "Models and efforts come from the host's catalog only, and a permission above the board's session default is not offered.",
        identifier: "disclosure-execution-targets")
    }
  }
  private func binding(_ value: Bool, set: @escaping (Bool) -> Void) -> Binding<Bool> {
    Binding(get: { value }, set: { set($0) })
  }
  private func settingRow(_ title: LocalizedStringKey, value: String) -> some View {
    HStack(spacing: DS.Space.s) {
      Text(title).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
      Spacer(minLength: DS.Space.s)
      Text(value).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1).truncationMode(.middle)
    }
    .frame(minHeight: DS.Metric.tapTarget)
  }
  private func reasonText(_ text: String) -> some View {
    Text(text).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
  }
  private func modelLabel(_ qualified: String?) -> String {
    guard let qualified, !qualified.isEmpty else { return String(localized: "Board default") }
    let parts = qualified.split(separator: "/", maxSplits: 1).map(String.init)
    guard parts.count == 2 else { return qualified }
    let match = board.modelOptions.first { $0.provider == parts[0] && $0.model == parts[1] }
    return match.map { "\($0.name) · \($0.providerName)" } ?? qualified
  }
  @ViewBuilder private func scheduleSection(_ task: BoardTask) -> some View {
    Section {
      if let schedule = task.schedule {
        let state = BoardFacts.scheduleState(schedule)
        HStack(spacing: DS.Space.s) {
          DSStatusDot(role: state.role, label: state.text)
          Spacer(minLength: DS.Space.s)
        }
        Text(BoardFacts.scheduleSummary(schedule)).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline()
        if let planned = schedule.plannedAt {
          detailLine("Next run", BoardFacts.timestamp(planned) ?? String(localized: "unknown"))
        }
        detailLine("Runs", BoardFacts.scheduleBudget(schedule))
        if let zone = board.scheduler?.timeZone, !zone.isEmpty { detailLine("Host zone", zone) }
        Toggle("Scheduled runs", isOn: binding(schedule.enabled) { on in
          write(.setSchedule(taskID: task.id, patch: .enabled(on)))
        })
        .accessibilityIdentifier("board-schedule-enabled")
      } else { Text("No schedule on this card.").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel) }
      presetLinks(task)
    } header: {
      Text("Schedule")
    } footer: {
      DSDisclosure(
        summary: "The phone arms one of three presets and never writes a cron expression by hand.",
        detail: "A preset leaves the zone alone, so the work runs on the host's clock rather than on this phone's.",
        identifier: "disclosure-schedule")
    }
  }
  private func presetLinks(_ task: BoardTask) -> some View {
    Group {
      NavigationLink("Daily") { SchedulePresetForm(taskID: task.id, preset: .daily) }
      NavigationLink("Weekly") { SchedulePresetForm(taskID: task.id, preset: .weekly) }
      NavigationLink("Once") { SchedulePresetForm(taskID: task.id, preset: .once) }
    }
  }
  private func labelSection(_ task: BoardTask) -> some View {
    Section {
      ForEach(labelCandidates, id: \.self) { name in
        Button {
          if labelSelection.contains(name) {
            labelSelection.remove(name)
          } else { labelSelection.insert(name) }
        } label: {
          HStack(spacing: DS.Space.s) {
            Text(name).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
            Spacer(minLength: DS.Space.s)
            if labelSelection.contains(name) {
              DSGlyph(.check, size: 13).foregroundStyle(DSColor.accent).accessibilityLabel(String(localized: "On this card"))
            }
          }
          .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
        }
        .buttonStyle(.plain).accessibilityAddTraits(labelSelection.contains(name) ? [.isSelected] : [])
      }
      HStack(spacing: DS.Space.s) {
        TextField("New label", text: $labelDraft)
          .font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).autocorrectionDisabled()
          .textInputAutocapitalization(.never).accessibilityIdentifier("board-label-field")
        DSIconButton(icon: .plusCircle, accessibilityLabel: "Add this label") { addLabelDraft() }
      }
      .frame(minHeight: DS.Metric.tapTarget)
      DSActionButton(title: "Save labels", role: .primary, icon: .label, isLoading: writing) { saveLabels(task) }
      .disabled(!labelsChanged(task)).listRowSeparator(.hidden).accessibilityIdentifier("board-save-labels")
    } header: {
      Text("Labels")
    } footer: {
      DSDisclosure(
        summary: "The candidates are every label this board uses, deduplicated; a new name added here becomes one of them.",
        detail: "The host prepends a label's prompt prefix to a run when the label carries one.",
        identifier: "disclosure-labels")
    }
  }
  private func syncLabelCandidates() { labelCandidates = BoardFacts.tagCandidates(board.snapshot) }
  private func addLabelDraft() {
    let name = labelDraft.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !name.isEmpty else { return }
    labelSelection.insert(name)
    labelDraft = ""
  }
  private func labelsChanged(_ task: BoardTask) -> Bool { labelSelection != Set(task.tags.map(\.name)) }
  private func saveLabels(_ task: BoardTask) {
    let update: BoardTagUpdate = labelSelection.isEmpty
      ? .clear
      : .set(labelSelection.sorted().map { BoardTag(name: $0) })
    write(.update(taskID: task.id, patch: BoardTaskPatch(tags: update)))
  }
  @ViewBuilder private func subtaskSection(_ task: BoardTask) -> some View {
    let children = (board.snapshot?.tasks ?? []).filter { $0.parentID == task.id }
    Section {
      if children.isEmpty {
        Text("No subtasks on this card.").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
      } else {
        ForEach(children) { child in
          Button {
            onOpenTask(child.id)
          } label: {
            HStack(spacing: DS.Space.s) {
              DSStatusDot(role: BoardFacts.role(child.column), label: child.title)
              Spacer(minLength: DS.Space.s)
              DSGlyph(.navArrowRight, size: 15).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
            }
            .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
          }
          .buttonStyle(.plain).accessibilityLabel(String(localized: "Open subtask \(child.title)"))
          .accessibilityIdentifier("board-subtask-\(child.id)")
        }
      }
      if let reason = subtaskRefusal(task) {
        reasonText(reason)
      } else {
        SheetActionRow(title: "New subtask", icon: .plus, isDestructive: false, isLoading: false) { showingNewSubtask = true }
        .accessibilityIdentifier("board-new-subtask")
      }
    } header: { Text("Subtasks") }
  }
  private func subtaskRefusal(_ task: BoardTask) -> String? {
    guard task.parentID != nil else { return nil }
    let depth = board.maxSubtaskDepth ?? 1
    guard depth <= 1 else { return nil }
    return String(
      format: NSLocalizedString(
        "This board allows %lld level of subtask, and this card is already one. Its subtasks belong to its parent.",
        comment: ""),
      depth)
  }
  @ViewBuilder private func reviewSection(_ task: BoardTask) -> some View {
    Section {
      if let execution = task.latestExecution {
        if let verification = execution.verification {
          if let applicability = verification.applicability, !applicability.isEmpty {
            detailLine("Applicability", applicability)
          }
          if let contract = verification.contract {
            detailLine("Acceptance", contract.enabled ? String(localized: "enabled") : String(localized: "disabled"))
            if let threshold = contract.threshold { detailLine("Threshold", String(format: "%.2f", threshold)) }
            if let preset = contract.preset, !preset.isEmpty { detailLine("Preset", preset) }
            if let route = contract.route {
              detailLine("Judge", route.qualifiedModel
                + (route.reasoningEffort.map { " · \($0)" } ?? ""))
            }
          }
          if let reason = verification.failedReason, !reason.isEmpty { detailLine("Failed", reason) }
          if verification.attempts.isEmpty {
            Text("No acceptance attempt was recorded on this execution.").font(DS.Typography.l2)
              .foregroundStyle(DSColor.tertiaryLabel)
          } else {
            ForEach(Array(verification.attempts.enumerated()), id: \.offset) { index, attempt in
              attemptRow(index: index, attempt: attempt)
            }
          }
        } else {
          Text("This execution carries no acceptance record: the card ran without the gate, or the host froze none.")
            .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        }
      } else { Text("This card has not run yet.").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel) }
    } header: {
      Text("Review")
    } footer: { Text("Read-only. The verdict belongs to the host, and the phone can neither record it nor lift it.") }
  }
  private func attemptRow(index: Int, attempt: BoardVerificationAttempt) -> some View {
    let outcome = BoardFacts.attemptOutcome(attempt)
    return VStack(alignment: .leading, spacing: DS.Space.xxs) {
      HStack(spacing: DS.Space.s) {
        Text("Attempt \(index + 1)").font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
        Text(attempt.stage).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
        Spacer(minLength: DS.Space.s)
        DSBadge(text: outcome.text, role: outcome.role)
      }
      Text("score \(String(format: "%.2f", attempt.score)) against a baseline of \(String(format: "%.2f", attempt.baseline))")
        .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
      if let at = BoardFacts.timestamp(attempt.at) {
        Text("at \(at)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
    }
    .padding(.vertical, DS.Space.xxs)
  }
  @ViewBuilder private func historySection(_ task: BoardTask) -> some View {
    Section {
      if task.executions.isEmpty {
        Text("No execution yet.").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
      } else {
        ForEach(Array(task.executions.reversed())) { execution in
          executionRow(execution)
        }
      }
    } header: { Text("Execution history") }
  }
  private func executionRow(_ execution: BoardExecution) -> some View {
    Group {
      if let session = execution.sessionID, !session.isEmpty {
        Button {
          openExecutionSession(session)
        } label: { executionReadout(execution, showsWayThrough: true) }
        .buttonStyle(.plain).accessibilityLabel(executionSpoken(execution))
        .accessibilityHint(String(localized: "Opens this session's transcript"))
        .accessibilityIdentifier("board-execution-\(execution.id)")
      } else {
        executionReadout(execution, showsWayThrough: false)
          .accessibilityIdentifier("board-execution-\(execution.id)")
      }
    }
  }
  private func executionReadout(_ execution: BoardExecution, showsWayThrough: Bool) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      HStack(spacing: DS.Space.s) {
        Text(execution.isOpen ? String(localized: "running")
          : (execution.result.map { NSLocalizedString($0, comment: "") } ?? String(localized: "settled")))
          .font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
        if execution.isExternal { Text("external").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel) }
        Spacer(minLength: DS.Space.s)
        Text(BoardFacts.timestamp(execution.startedAt) ?? String(localized: "unknown start")).font(DS.Typography.l4)
          .foregroundStyle(DSColor.tertiaryLabel)
      }
      if let ended = execution.endedAt, let stamp = BoardFacts.timestamp(ended) {
        Text("ended \(stamp)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
      if let session = execution.sessionID, !session.isEmpty {
        HStack(spacing: DS.Space.s) {
          Text("session \(session)").font(DS.Typography.l4.monospaced()).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
            .truncationMode(.middle)
          Spacer(minLength: DS.Space.s)
          if showsWayThrough { DSListAccessory(kind: .disclosure) }
        }
      }
      if let by = execution.initiatedBy, !by.isEmpty {
        Text("started by \(by)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
      if let error = execution.error, !error.isEmpty {
        Text(error).font(DS.Typography.l2).foregroundStyle(DSStatusRole.danger.textColor).dsMultiline()
      }
    }
    .padding(.vertical, DS.Space.xxs).contentShape(Rectangle())
  }
  private func executionSpoken(_ execution: BoardExecution) -> String {
    var parts = [execution.isOpen ? String(localized: "running")
      : NSLocalizedString(execution.result ?? "settled", comment: "")]
    if execution.isExternal { parts.append(String(localized: "external")) }
    if let stamp = BoardFacts.timestamp(execution.startedAt) { parts.append(stamp) }
    if let session = execution.sessionID, !session.isEmpty { parts.append(String(localized: "session \(session)")) }
    if let by = execution.initiatedBy, !by.isEmpty { parts.append(String(localized: "started by \(by)")) }
    if let error = execution.error, !error.isEmpty { parts.append(error) }
    return parts.joined(separator: ", ")
  }
  private func openExecutionSession(_ id: String) {
    model.log.write("NAV", "execution row tapped for \(id.prefix(8)); closing the sheet first")
    pendingSessionOpen = id
    dismiss()
  }
  private func removeSection(_ task: BoardTask) -> some View {
    Section {
      SheetActionRow(
        title: task.isArchived ? "Restore" : "Archive",
        icon: task.isArchived ? .undo : .archive,
        isDestructive: false,
        isLoading: false
      ) { confirming = .archive }
      .disabled(board.applying).accessibilityIdentifier("board-archive")
      SheetActionRow(title: "Delete", icon: .trash, isDestructive: true, isLoading: false) { confirming = .delete }
      .disabled(board.applying).accessibilityIdentifier("board-delete")
    } header: {
      Text("Remove")
    } footer: { Text("Archiving is reversible and keeps the history. Deleting is not.") }
  }
  private func confirmationTitle(_ task: BoardTask) -> String {
    switch confirming {
    case .delete: return String(localized: "Delete this card?")
    case .archive:
      return task.isArchived
        ? String(localized: "Restore this card?")
        : String(localized: "Archive this card?")
    case nil: return ""
    }
  }
  private func confirmationMessage(_ task: BoardTask) -> String {
    switch confirming {
    case .delete:
      return String(localized: "The host removes the card and its execution history. This cannot be undone from the phone.")
    case .archive:
      return task.isArchived
        ? String(localized: "Restoring puts it back on the board it came from.")
        : String(localized: "Archiving keeps the card and its history on the host, and takes it off the columns.")
    case nil: return ""
    }
  }
  private func detailLine(_ key: LocalizedStringKey, _ value: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.m) {
      Text(key).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.controlTrack(for: widthClass), alignment: .leading)
      Text(value).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).dsMultiline().dsLeading()
    }
  }
  private func syncDrafts(force: Bool = false) {
    guard let task = board.task(id: taskID) else { return }
    let untouched = promptDraft == seededText.prompt && descriptionDraft == seededText.description
    let matchesTask = promptDraft == task.prompt && descriptionDraft == task.description
    guard force || seededTaskID != taskID || untouched || matchesTask else { return }
    promptDraft = task.prompt
    descriptionDraft = task.description
    labelSelection = Set(task.tags.map(\.name))
    seededText = (task.prompt, task.description)
    seededTaskID = taskID
  }
  private func write(_ action: BoardAction, dismisses: Bool = false) {
    BoardHaptics.impact()
    writingCount += 1
    Task {
      let took = await board.apply(action)
      writingCount = max(0, writingCount - 1)
      BoardHaptics.notify(succeeded: took)
      guard took else { return }
      if dismisses {
        dismiss()
      } else { syncDrafts() }
    }
  }
}
private struct SheetActionRow: View {
  let title: LocalizedStringKey
  let icon: Iconoir
  let isDestructive: Bool
  let isLoading: Bool
  let action: () -> Void
  @Environment(\.isEnabled) private var isEnabled
  var body: some View {
    Button(action: action) {
      HStack(spacing: DS.Space.s) {
        if isLoading {
          ProgressView().controlSize(.small)
        } else { DSGlyph(icon, size: DS.Metric.iconGlyph) }
        Text(title).font(DS.Typography.l1)
        Spacer(minLength: 0)
      }
      .foregroundStyle(foreground).frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityLabel(title)
  }
  private var foreground: Color {
    guard isEnabled else { return DSColor.tertiaryLabel }
    return isDestructive ? DSColor.danger : DSColor.onSurface
  }
}
private struct OptionTargetRow<Value>: Identifiable {
  let id: String
  let title: String
  let detail: String?
  let selected: Bool
  let isEnabled: Bool
  let accessibilityID: String
  let value: Value
}
private struct OptionTargetGroup<Value>: Identifiable {
  let id: String
  let header: String?
  let rows: [OptionTargetRow<Value>]
}
private struct OptionTargetList<Value>: View {
  @Environment(AppModel.self) private var model
  let title: String
  var singleSection: Bool = true
  var footer: ((BoardStore) -> String?)? = nil
  var emptyMessage: ((BoardStore) -> String)? = nil
  var emptyReloadTitle: LocalizedStringKey? = nil
  let groups: (BoardStore) -> [OptionTargetGroup<Value>]
  let onPick: (Value) -> Void
  private var board: BoardStore { model.board }
  var body: some View {
    let resolved = groups(board)
    DSTargetList(
      title: title,
      layout: singleSection ? .single : .sections,
      footer: footer?(board),
      loads: { [board] in await board.loadOptions() }
    ) {
      if resolved.isEmpty, let message = emptyMessage?(board) {
        Section {
          Text(message).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          if let emptyReloadTitle {
            DSActionButton(title: emptyReloadTitle, role: .secondary, icon: .refresh) {
              Task { await board.loadOptions() }
            }
            .listRowSeparator(.hidden)
          }
        }
      }
      ForEach(resolved) { group in
        if singleSection {
          rows(group.rows)
        } else if let header = group.header {
          Section(header) { rows(group.rows) }
        } else {
          Section { rows(group.rows) }
        }
      }
    }
  }
  @ViewBuilder private func rows(_ items: [OptionTargetRow<Value>]) -> some View {
    ForEach(items) { row in
      Button { onPick(row.value) } label: {
        TargetChoiceRow(title: row.title, detail: row.detail, selected: row.selected, isEnabled: row.isEnabled)
      }
      .disabled(!row.isEnabled).accessibilityIdentifier(row.accessibilityID)
    }
  }
}
private struct TargetChoiceRow: View {
  let title: String
  let detail: String?
  let selected: Bool
  let isEnabled: Bool
  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(title).font(DS.Typography.l1).foregroundStyle(isEnabled ? DSColor.onSurface : DSColor.tertiaryLabel)
        if let detail, !detail.isEmpty {
          Text(detail).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        }
      }
      Spacer(minLength: DS.Space.s)
      if selected {
        DSGlyph(.check, size: 13).foregroundStyle(DSColor.accent).accessibilityLabel(String(localized: "Selected"))
          .dsOpticalMark(.l1)
      }
    }
    .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
  }
}
struct SchedulePresetForm: View {
  enum Preset {
    case daily
    case weekly
    case once
    var title: String {
      switch self {
      case .daily: return String(localized: "Daily")
      case .weekly: return String(localized: "Weekly")
      case .once: return String(localized: "Once")
      }
    }
    var action: String {
      switch self {
      case .daily: return String(localized: "Arm daily")
      case .weekly: return String(localized: "Arm weekly")
      case .once: return String(localized: "Arm one run")
      }
    }
    var footer: String {
      switch self {
      case .daily: return String(localized: "Every day at this time, on the host's clock.")
      case .weekly: return String(localized: "One day a week at this time, on the host's clock.")
      case .once: return String(localized: "One run at a single instant. A one-shot carries its own budget: one run.")
      }
    }
  }
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  let taskID: String
  let preset: Preset
  @State private var time = Date()
  @State private var weekday: BoardWeekday = .monday
  @State private var writing = false
  var body: some View {
    List {
      Section {
        if preset != .once {
          DatePicker("Time of day", selection: $time, displayedComponents: .hourAndMinute)
            .accessibilityIdentifier("board-schedule-time")
        }
        if preset == .weekly {
          Picker("Day of the week", selection: $weekday) {
            ForEach(BoardWeekday.allCases, id: \.self) { day in
              Text(NSLocalizedString(day.title, comment: "")).tag(day)
            }
          }
          .accessibilityIdentifier("board-schedule-weekday")
        }
        if preset == .once {
          DatePicker("When", selection: $time)
            .accessibilityIdentifier("board-schedule-instant")
        }
      } header: {
        Text(preset.title)
      } footer: { Text(preset.footer) }
      Section {
        DSActionButton(title: preset.action, role: .primary, icon: .calendar, isLoading: writing) { arm() }
        .disabled(model.board.applying).listRowSeparator(.hidden).accessibilityIdentifier("board-arm-schedule")
      }
    }
    .listStyle(.plain).scrollContentBackground(.hidden).dsCanvas().navigationTitle(preset.title)
  }
  private func arm() {
    let parts = Calendar.current.dateComponents([.hour, .minute], from: time)
    let rule: BoardSchedulePreset?
    switch preset {
    case .daily: rule = BoardSchedulePreset.daily(hour: parts.hour ?? 0, minute: parts.minute ?? 0)
    case .weekly: rule = BoardSchedulePreset.weekly(weekday, hour: parts.hour ?? 0, minute: parts.minute ?? 0)
    case .once: rule = BoardSchedulePreset.once(atMilliseconds: Int((time.timeIntervalSince1970 * 1000).rounded()))
    }
    guard let rule else { return }
    writing = true
    BoardHaptics.impact()
    Task {
      let took = await model.board.apply(.setSchedule(taskID: taskID, patch: rule.patch()))
      writing = false
      BoardHaptics.notify(succeeded: took)
      if took { dismiss() }
    }
  }
}
