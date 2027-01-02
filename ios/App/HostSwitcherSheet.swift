import Iconoir
import RemoteKit
import SwiftUI
struct HostSwitcherSheet: View {
  let pick: (PairedHost) -> Void
  var pairAnother: (() -> Void)?
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var withoutToken: Set<String> = []
  @State private var editing = false
  @State private var expandedInbox = false
  @State private var drafts: [String: String] = [:]
  @State private var pendingDeletion: PairedHost?
  @State private var presented: Presented?
  var body: some View {
    DSSheetScaffold(title: "Devices") {
      List {
        crossDeviceSection
        readinessSection
        Section {
          ForEach(model.hosts) { host in
            if editing {
              editRow(host)
            } else { row(host) }
          }
        }
        Section {
          pairingRow
          editToggle
        }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden).dsCanvas().accessibilityIdentifier("host-switcher")
      .task { readTokens() }
    }
    .sheet(item: $presented) { sheet in
      switch sheet {
      case .pairing: PairingView()
      case .plan(let reason): HostPlanSheet(reason: reason)
      }
    }
    .alert(
      pendingDeletion.map { "Delete \($0.alias)?" } ?? "Delete this device?",
      isPresented: deletionAsked,
      presenting: pendingDeletion
    ) { host in
      Button("Forget locally", role: .destructive) { forget(host) }
      Button("Cancel", role: .cancel) { pendingDeletion = nil }
    } message: { _ in
      Text("Forgets this pairing on this phone and removes its account backup. It does not revoke access on the Mac itself; remote revocation is in Settings › Paired devices.")
    }
    .hostSwitchRefusalAlert(model)
  }
  private var crossDeviceSection: some View {
    let overview = model.hostOverview
    return Section {
      if overview.hostCount > 0 {
        Text("\(overview.liveHostCount)/\(overview.hostCount) online · \(overview.runningCount) running · \(overview.waitingCount) waiting · \(overview.failureCount) failed")
          .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          .accessibilityIdentifier("host-overview-counts")
      }
      Button {
        Task { await model.refreshAllHosts() }
      } label: { DSListRow(icon: .refresh, title: String(localized: "Refresh all devices")) }
      .buttonStyle(.plain).dsListRows().accessibilityIdentifier("host-switcher-refresh-all")
      ForEach(overview.todos.prefix(expandedInbox ? overview.todos.count : 20), id: \.id) { item in
        Button { open(item) } label: {
          HStack(spacing: DS.Space.m) {
            DSStatusDot(
              role: item.kind == .approval || item.kind == .question ? .warning : .danger,
              label: item.kind.rawValue, showsLabel: false)
            DSListRow(icon: nil, title: item.title, subtitle: "\(item.hostAlias) · \(item.detail)")
          }
          .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
        }
        .buttonStyle(.plain).dsListRows()
        .accessibilityIdentifier("host-todo-\(item.id)")
      }
      ForEach(overview.runningRows.prefix(expandedInbox ? overview.runningRows.count : 8), id: \.id) { row in
        let alias = model.hosts.first(where: { $0.id == row.hostID }).map { model.hostDisplayName($0) } ?? row.hostID
        Button {
          open(hostID: row.hostID, sessionID: row.sessionID)
        } label: {
          DSListRow(icon: .flash, title: row.title.isEmpty ? row.sessionID : row.title, subtitle: String(localized: "\(alias) · running"))
        }
        .buttonStyle(.plain).dsListRows()
      }
      if overview.todos.count > 20 || overview.runningRows.count > 8 {
        Button { expandedInbox.toggle() } label: {
          if expandedInbox { Text("Show fewer items") } else { Text("Show all activity") }
        }
      }
    } header: { Text("Across devices") }
  }

  private var readinessSection: some View {
    Section {
      Button {
        Task { _ = await model.preflightLongRunReadiness() }
      } label: { DSListRow(icon: .shieldCheck, title: String(localized: "Check readiness before a long run")) }
      .buttonStyle(.plain).dsListRows().accessibilityIdentifier("host-readiness-preflight")
      if let report = model.longRunReadinessReport {
        Text(report.summary).font(DS.Typography.l2)
          .foregroundStyle(report.canProceed ? DSColor.ok : DSColor.danger)
          .dsMultiline().accessibilityIdentifier("host-readiness-report")
      }
    }
  }

  private func open(_ item: HostTodoItem) {
    dismiss()
    Task { @MainActor in await model.openHostTodo(item) }
  }
  private func open(hostID: String, sessionID: String) {
    dismiss()
    guard let url = HostDeepLink.sessionURL(sessionID: sessionID, hostID: hostID) else { return }
    Task { @MainActor in model.open(url: url) }
  }

  private func row(_ host: PairedHost) -> some View {
    let state = state(of: host)
    let isCurrent = host.id == model.activeHost?.id
    return Button {
      pick(host)
    } label: {
      HStack(spacing: DS.Space.m) {
        DSStatusDot(role: model.hostSummary(for: host.id).isLive ? DSStatusRole.ok : state.role, label: state.word, showsLabel: false, isConnecting: state == .dialling)
        DSListRow(icon: nil, title: model.hostDisplayName(host), subtitle: subtitle(host, state: state)) {
          if isCurrent { DSGlyph(.check, size: DS.Metric.iconGlyph).foregroundStyle(DSColor.ok).accessibilityHidden(true) }
        }
      }
      .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).dsListRows().accessibilityIdentifier("host-row-\(host.id)").accessibilityValue(value(state, of: host))
    .accessibilityLabel(spoken(host))
  }
  private func editRow(_ host: PairedHost) -> some View {
    let state = state(of: host)
    return HStack(spacing: DS.Space.m) {
      DSStatusDot(role: state.role, label: state.word, showsLabel: false, isConnecting: state == .dialling)
      TextField("Name this device", text: draft(host))
        .textInputAutocapitalization(.words).autocorrectionDisabled().font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
        .submitLabel(.done)
        .onSubmit { commit(host) }.padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget)
        .dsContentSurface(DS.Radius.chip).accessibilityLabel(String(localized: "Name for \(host.alias)"))
        .accessibilityIdentifier("host-rename-\(host.id)")
      DSIconButton(icon: .check, accessibilityLabel: "Save the name for \(host.alias)", tint: DSColor.accent) { commit(host) }
      .disabled(!canCommit(host)).accessibilityIdentifier("host-rename-save-\(host.id)")
      DSIconButton(icon: .trash, accessibilityLabel: "Delete \(host.alias)", tint: DSColor.danger) { pendingDeletion = host }
      .accessibilityIdentifier("host-delete-\(host.id)")
    }
    .frame(minHeight: DS.Metric.tapTarget).dsListRows()
  }
  private enum DeviceState: Equatable {
    case current
    case dialling
    case offline
    case unpaired
    case beyondPlan(limit: Int)
    case remembered
    var role: DSStatusRole {
      switch self {
      case .current: return .ok
      case .dialling: return .accent
      case .offline: return .danger
      case .unpaired: return .warning
      case .beyondPlan: return .warning
      case .remembered: return .neutral
      }
    }
    var word: String {
      switch self {
      case .current: return String(localized: "connected")
      case .dialling: return String(localized: "connecting")
      case .offline: return String(localized: "not connected")
      case .unpaired: return String(localized: "needs pairing")
      case .beyondPlan(let limit): return String(format: NSLocalizedString("Free connects to %lld device", comment: ""), limit)
      case .remembered: return String(localized: "remembered")
      }
    }
    var sentence: String? {
      switch self {
      case .dialling: return String(localized: "Connecting…")
      case .offline: return String(localized: "Not connected")
      case .unpaired: return String(localized: "Needs pairing")
      case .beyondPlan(let limit):
        return limit == 1
          ? String(localized: "Free can connect to one device")
          : String(format: NSLocalizedString("Free can connect to %lld devices", comment: ""), limit)
      case .current, .remembered: return nil
      }
    }
    var standing: String {
      switch self {
      case .current: return String(localized: "connected")
      case .dialling: return String(localized: "connecting")
      case .offline: return String(localized: "not connected")
      case .unpaired: return String(localized: "needs pairing")
      case .beyondPlan(let limit):
        return limit == 1
          ? String(localized: "Free connects to one device")
          : String(format: NSLocalizedString("Free connects to %lld devices", comment: ""), limit)
      case .remembered: return String(localized: "remembered")
      }
    }
  }
  private func state(of host: PairedHost) -> DeviceState {
    if withoutToken.contains(host.id) { return .unpaired }
    guard host.id == model.activeHost?.id else {
      if let cap = hostCap, index(of: host) >= cap { return .beyondPlan(limit: cap) }
      return .remembered
    }
    switch model.store.link {
    case .live: return .current
    case .connecting, .idle: return .dialling
    case .retrying, .failed, .closed: return .offline
    }
  }
  private func index(of host: PairedHost) -> Int {
    model.hosts.firstIndex { $0.id == host.id } ?? 0
  }
  private func subtitle(_ host: PairedHost, state: DeviceState) -> String {
    let used = DSRelativeTime.string(host.lastUsedAt)
    let base = state.sentence.map { String(format: NSLocalizedString("%@ · %@", comment: ""), used, $0) } ?? used
    let summary = model.hostSummary(for: host.id)
    guard summary.isLive || summary.lastUpdatedAt != nil else { return base }
    var parts = [base]
    if summary.isLive { parts.append(String(localized: "connected")) }
    if summary.runningCount > 0 { parts.append(String(localized: "\(summary.runningCount) running")) }
    if summary.waitingCount > 0 { parts.append(String(localized: "\(summary.waitingCount) waiting on you")) }
    if summary.failureCount > 0 { parts.append(String(localized: "\(summary.failureCount) failed")) }
    return parts.joined(separator: " · ")
  }
  private func spoken(_ host: PairedHost) -> String {
    String(format: NSLocalizedString("%1$@, used %2$@", comment: ""), model.hostDisplayName(host), DSRelativeTime.string(host.lastUsedAt))
  }
  private func value(_ state: DeviceState, of host: PairedHost) -> String {
    guard host.id == model.activeHost?.id else { return state.standing }
    return String(format: NSLocalizedString("current device, %@", comment: ""), state.standing)
  }
  @ViewBuilder private var pairingRow: some View {
    if canPairAnother {
      Button {
        openPairing()
      } label: { DSListRow(icon: .plus, title: "Pair another device") }
      .buttonStyle(.plain).dsListRows().accessibilityIdentifier("host-pair-another")
    } else {
      Button {
        presented = .plan(reason: nil)
      } label: { DSListRow(icon: .crown, title: String(localized: "Add another device"), subtitle: HostPlanSheet.sentence) }
      .buttonStyle(.plain).dsListRows().accessibilityIdentifier("host-pair-plan")
    }
  }
  private var editToggle: some View {
    Button {
      withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { editing.toggle() }
      if editing {
        drafts = Dictionary(uniqueKeysWithValues: model.hosts.map { ($0.id, $0.alias) })
      } else { drafts = [:] }
    } label: {
      DSListRow(
        icon: editing ? .check : .editPencil,
        title: editing
          ? String(localized: "Done editing")
          : String(localized: "Edit devices"))
    }
    .buttonStyle(.plain).dsListRows().accessibilityIdentifier("host-edit-toggle")
  }
  private func openPairing() {
    if let pairAnother {
      pairAnother()
    } else { presented = .pairing }
  }
  private enum Presented: Identifiable {
    case pairing
    case plan(reason: String?)
    var id: String {
      switch self {
      case .pairing: return "pairing"
      case .plan: return "plan"
      }
    }
  }
  private func draft(_ host: PairedHost) -> Binding<String> {
    Binding(
      get: { drafts[host.id] ?? host.alias },
      set: { drafts[host.id] = $0 })
  }
  private func canCommit(_ host: PairedHost) -> Bool {
    let typed = (drafts[host.id] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    return !typed.isEmpty && typed != host.alias
  }
  private func commit(_ host: PairedHost) {
    guard canCommit(host) else { return }
    let typed = (drafts[host.id] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    model.renameHost(host.id, to: typed)
    drafts[host.id] = model.hosts.first { $0.id == host.id }?.alias ?? typed
  }
  private var deletionAsked: Binding<Bool> {
    Binding(
      get: { pendingDeletion != nil },
      set: { asked in if !asked { pendingDeletion = nil } })
  }
  private func forget(_ host: PairedHost) {
    pendingDeletion = nil
    drafts[host.id] = nil
    Task { await model.forgetHost(host.id) }
  }
  private var hostCap: Int? {
    #if DEBUG
      if forcedPlan { return 1 }
    #endif
    return model.hostLimit
  }
  private var canPairAnother: Bool {
    #if DEBUG
      if forcedPlan { return false }
    #endif
    return model.canAddAnotherHost
  }
  #if DEBUG
    private var forcedPlan: Bool { UserDefaults.standard.bool(forKey: "WhaleHostPlan") }
  #endif
  private func readTokens() {
    var missing: Set<String> = []
    for host in model.hosts where !hasToken(host.id) { missing.insert(host.id) }
    withoutToken = missing
  }
  private func hasToken(_ id: String) -> Bool {
    let stored = try? HostCredentialVault(hostID: id).loadDeviceToken()
    guard let token = stored ?? nil else { return false }
    return !token.isEmpty
  }
}
