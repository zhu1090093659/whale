import RemoteKit
import SwiftUI
struct CreateSession: Identifiable {
  let id = UUID()
}
struct CreateSessionWorkspaceChoice: Identifiable, Equatable {
  let id: String
  let path: String
  let workspaceID: String?
  let title: String
  let detail: String?
}
struct CreateSessionSheet: View {
  @Environment(AppModel.self) private var model
  let onCreated: (String) -> Void
  @State private var choice: CreateSessionWorkspaceChoice?
  @State private var presetID: String?
  @State private var creating = false
  @State private var report: DSFailure?
  @State private var didSeed = false
  @AppStorage("WhaleCreateWorkspace") private var storedWorkspace = ""
  @AppStorage("WhaleCreatePreset") private var storedPreset = ""
  var body: some View {
    DSSheetScaffold(title: "New session") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          if let report { DSBanner(kind: .failure, failure: report) }
          Text("A new session starts empty: no prompt, no context, nothing running.").font(DS.Typography.l2)
            .foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          workspaceSection
          presetSection
          if let note = footerNote { Text(note).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline() }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.top, DS.Space.l).padding(.bottom, DS.Space.l).dsLeading()
      }
      .dsCanvas()
      .safeAreaInset(edge: .bottom) { foot }
    }
    .presentationDetents([.large])
    .task { await load() }
  }
  private var choices: [CreateSessionWorkspaceChoice] {
    if let registry = model.store.workspaces {
      let names = Roster.workspaceNames(registry.workspaces.map(\.path))
      return registry.workspaces.enumerated().map { index, row in
        CreateSessionWorkspaceChoice(id: row.id, path: row.path, workspaceID: row.id, title: names[index], detail: row.path)
      }
    }
    var seen: Set<String> = []
    let paths = model.store.sessions
      .compactMap { session -> String? in
        guard let path = session.workspacePath?.trimmingCharacters(in: .whitespaces), !path.isEmpty else { return nil }
        return path
      }
      .filter { seen.insert($0).inserted }
    let names = Roster.workspaceNames(paths)
    return zip(paths, names).map { path, name in
      CreateSessionWorkspaceChoice(id: path, path: path, workspaceID: nil, title: name, detail: path)
    }
  }
  private var workspaceSection: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Text("Workspace").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
        .accessibilityIdentifier("create-session-workspace")
      if let failure = model.store.workspaceFailure, model.store.workspaces == nil {
        Text("\(failure) This host cannot list workspaces, so a session created here runs in that directory and is not attached to a workspace.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          .accessibilityIdentifier("create-session-workspace-note")
      }
      ForEach(choices) { row in
        Button {
          choice = row
        } label: {
          CreateSessionChoiceRow(title: row.title, detail: row.detail, isSelected: choice?.id == row.id, isEnabled: !creating)
        }
        .buttonStyle(.plain).disabled(creating).accessibilityIdentifier("create-session-workspace-\(row.id)")
      }
      if choices.isEmpty {
        Text("No workspace is available. Add one on the host or create a session with its default settings.").font(DS.Typography.l4)
          .foregroundStyle(DSColor.tertiaryLabel).dsMultiline().accessibilityIdentifier("create-session-workspace-empty")
      }
    }
    .dsLeading()
  }
  private var roster: AgentPresetRoster? { model.store.agentPresets }
  private var presetSection: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Text("Agent preset").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
        .accessibilityIdentifier("create-session-preset")
      if let presets = roster, !presets.isEmpty {
        ForEach(presets.presets) { preset in
          Button {
            presetID = presetID == preset.id ? nil : preset.id
          } label: {
            CreateSessionChoiceRow(
              title: preset.title,
              detail: preset.isUsable ? preset.description : preset.broken,
              isSelected: presetID == preset.id,
              isEnabled: preset.isUsable && !creating
            )
          }
          .buttonStyle(.plain).disabled(!preset.isUsable || creating)
          .accessibilityIdentifier("create-session-preset-\(preset.id)")
        }
        Text(presetNote).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          .accessibilityIdentifier("create-session-preset-note")
      } else {
        Text(noPresetNote).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          .accessibilityIdentifier("create-session-preset-note")
      }
    }
    .dsLeading()
  }
  private var presetNote: String {
    guard let presetID else {
      return String(localized: "No preset is picked, so the host composes the session with its own default. Tap a row again to clear it.")
    }
    return String(localized: "This session is created with \(presetID). Tap it again to leave the field out.")
  }
  private var noPresetNote: String {
    if let failure = model.store.agentPresetFailure {
      return String(localized: "\(failure) The session is created with the host's own default preset.")
    }
    return String(localized: "This host's preset roster is not readable here, so the session is created with the host's own default preset.")
  }
  private var foot: some View {
    DSActionButton(title: "Create", role: .primary, icon: .plus, isLoading: creating, isTrackWide: true) { create() }
    .disabled(creating).accessibilityIdentifier("create-session-submit").padding(.horizontal, DS.Metric.contentInset)
    .padding(.top, DS.Space.s).padding(.bottom, DS.Space.l).background(DSColor.canvas)
  }
  private func load() async {
    await model.store.loadWorkspaces(force: true)
    await model.store.loadAgentPresets()
    guard !didSeed else { return }
    didSeed = true
    let rows = choices
    let remembered = rows.first { $0.id == storedWorkspace } ?? rows.first { $0.path == recentPath } ?? rows.first
    choice = remembered
    if let rememberedPreset = roster?.preset(id: storedPreset), rememberedPreset.isUsable {
      presetID = rememberedPreset.id
    } else { presetID = roster?.selection(cardDefaultMode: nil) }
  }
  private var recentPath: String? {
    model.store.sessions
      .max(by: { $0.updatedAt < $1.updatedAt })?
      .workspacePath?.trimmingCharacters(in: .whitespaces)
  }
  private var footerNote: String? {
    guard let choice else { return nil }
    if choice.workspaceID != nil {
      return String(
        format: NSLocalizedString("The session is created in %@ and attached to that workspace on the host.", comment: ""),
        choice.path)
    }
    return String(
      format: NSLocalizedString(
        "The session is created in %@. This host has no workspace registry, so it is not attached to one.",
        comment: ""),
      choice.path)
  }
  private func create() {
    guard !creating else { return }
    creating = true
    report = nil
    Task { @MainActor in
      let outcome = await model.store.createSession(
        workspaceID: choice?.workspaceID,
        cwd: choice?.workspaceID == nil ? choice?.path : nil,
        presetID: presetID
      )
      creating = false
      guard let sessionID = outcome.sessionID else {
        report = DSFailure(
          text: outcome.report
            ?? String(localized: "The host didn't name the new session. Pull down on the session list to find it."),
          raw: model.store.createUnavailableDiagnostic)
        return
      }
      storedWorkspace = choice?.id ?? ""
      storedPreset = presetID ?? ""
      onCreated(sessionID)
    }
  }
}
private struct CreateSessionChoiceRow: View {
  let title: String
  let detail: String?
  let isSelected: Bool
  let isEnabled: Bool
  var body: some View {
    HStack(alignment: .top, spacing: DS.Space.s) {
      ZStack {
        Circle().fill(isSelected ? DSColor.accent : Color.clear)
        Circle().strokeBorder(isSelected ? DSColor.accent : DSColor.tertiaryLabel, lineWidth: 1.5)
      }
      .frame(width: DS.Metric.iconGlyph, height: DS.Metric.iconGlyph).padding(.top, DS.Metric.opticalNudge)
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        Text(title).font(DS.Typography.l1).foregroundStyle(isEnabled ? DSColor.onSurface : DSColor.tertiaryLabel).lineLimit(1)
          .truncationMode(.tail)
        if let detail { Text(detail).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline() }
      }
      Spacer(minLength: 0)
    }
    .padding(DS.Space.m).frame(maxWidth: .infinity, minHeight: DS.Metric.tapTarget, alignment: .leading)
    .dsContentSurface(DS.Radius.chip).accessibilityElement(children: .combine)
    .accessibilityAddTraits(isSelected ? [.isSelected] : [])
  }
}
