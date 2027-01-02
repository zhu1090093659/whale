import RemoteKit
import Iconoir
import SwiftUI
struct SettingsView: View {
  @Environment(AppModel.self) private var model
  @Environment(PushRegistrar.self) private var push
  @Environment(\.widthClass) private var widthClass
  @AppStorage(AppModel.loadFromCacheKey) private var loadFromCache = true
  @State private var meta = LaunchCacheMeta.empty
  @State private var confirmingClear = false
  @State private var confirmingUnpair = false
  @State private var confirmingRemoteRevoke = false
  @State private var remoteRevokeInFlight = false
  @State private var settingsActionNotice: String?
  @State private var showingConnection = false
  @State private var showingHostSwitcher = false
  @State private var pendingHostID: String?
  @State private var showingTeam = false
  @State private var showingLog = false
  @State private var showsStorage = false
  @State private var showsNotifications = false
  @State private var showsWaitingCards = false
  @State private var showsTeamGroup = false
  @State private var showsConnectionGroup = false
  @State private var showsAbout = false
  @State private var showsOpsGroup = false
  @State private var showingOpsDiagnostics = false
  @State private var showingOpsPlugins = false
  @State private var showingOpsDevices = false
  @State private var showingOpsSchedules = false
  @State private var workspaceTool: WorkspaceTool?
  @State private var preferences = NotificationPreferences.standard
  @State private var now = Date()
  @State private var showingMuted = false
  @State private var cardPreferences = WaitingCardPreferences.standard
  @AppStorage("WhaleContextBlocks") private var contextBlocksRaw = HostContextDisplay.standard.rawValue
  private var delivery: NotificationDeliveryState { NotificationDeliveryState(preferences, at: now) }
  private static let storageAnchor = "settings-storage-anchor"
  private static let waitingCardsAnchor = "settings-waiting-anchor"
  var body: some View {
    ScrollViewReader { proxy in
      List {
        AccountSection()
        LinkedAccountsSection()
        SubscriptionSection()
        ServiceAddressSection()
        storage
        notifications
        waitingCards
        team
        connection
        operations
        about
        AccountExitSection()
      }
      .listStyle(.insetGrouped).listSectionSpacing(.custom(DS.Space.m))
      .environment(\.defaultMinListRowHeight, DS.Metric.tapTarget).listRowSeparatorTint(DSColor.separator)
      .scrollContentBackground(.hidden).tint(DSColor.accent)
      .contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent)
      .frame(maxWidth: DS.Metric.contentColumn(for: widthClass)).frame(maxWidth: .infinity).dsCanvas().dshChrome()
      .dsRootBar("Settings", identifier: "root-title-settings")
      .task {
        meta = model.cacheMeta
        preferences = NotificationPreferencesStore.shared.read()
        cardPreferences = WaitingCardPreferencesStore.shared.read()
        while !Task.isCancelled {
          try? await Task.sleep(for: .seconds(30))
          now = Date()
        }
      }
      .onChange(of: model.store.rosterIsCached) { _, _ in meta = model.cacheMeta }
      .onChange(of: model.board.revision) { _, _ in meta = model.cacheMeta }
      .onChange(of: model.board.snapshotIsCached) { _, _ in meta = model.cacheMeta }
      .onAppear { scrollToFoot(proxy) }
    }
    .sheet(isPresented: $showingConnection) { OriginView() }
    .sheet(isPresented: $showingHostSwitcher, onDismiss: switchToPickedHost) {
      HostSwitcherSheet { host in
        pendingHostID = host.id
        showingHostSwitcher = false
      }
    }
    .sheet(isPresented: $showingOpsDiagnostics) { DiagnosticsHubSheet() }
    .sheet(isPresented: $showingOpsPlugins) { PluginsHubSheet() }
    .sheet(isPresented: $showingOpsDevices) { DevicesHubSheet() }
    .sheet(item: $workspaceTool) { WorkspaceToolSheet(tool: $0) }
    .sheet(isPresented: $showingOpsSchedules) { ScheduleOpsHubSheet(sessionID: model.store.selectedSessionID) }
    .sheet(isPresented: $showingMuted) { MutedSessionsSheet(rows: mutedRows, muted: mutedBinding, unmuteAll: unmuteAll) }
    .sheet(isPresented: $showingTeam) {
      DSSheetScaffold(title: "Team") { TeamSignInView(team: model.team) }
    }
    .onChange(of: model.connectionSheetRequest) { _, requested in
      guard requested else { return }
      model.connectionSheetRequest = false
      showingConnection = true
    }
    .hostSwitchRefusalAlert(model)
    #if DEBUG
      .sheet(isPresented: $showingLog) { LogView() }
      .onAppear {
        guard UserDefaults.standard.bool(forKey: "WhaleOpenLog") else { return }
        Task { @MainActor in
          try? await Task.sleep(for: .milliseconds(700))
          showingLog = true
        }
      }
    #endif
    .alert("Clear saved data?", isPresented: $confirmingClear) {
      Button("Clear", role: .destructive) {
        model.clearCache()
        meta = model.cacheMeta
      }
      Button("Cancel", role: .cancel) {}
    } message: { Text("Sessions and tasks saved on this phone are deleted. They load again the next time the host answers.") }
    .alert("Unpair this phone?", isPresented: $confirmingUnpair) {
      Button("Unpair", role: .destructive) {
        guard let id = model.activeHost?.id else { return }
        Task { await model.forgetHost(id) }
      }
      Button("Cancel", role: .cancel) {}
    } message: { Text("Removes this pairing from this phone and your account backup only. It does not revoke access on the Mac itself; use 'Revoke this phone on the host' for that.") }
    .alert("Revoke this phone on the host?", isPresented: $confirmingRemoteRevoke) {
      Button("Revoke remotely", role: .destructive) {
        remoteRevokeInFlight = true
        Task {
          let result = await model.revokeCurrentPhoneOnHost()
          settingsActionNotice = result.sentence
          remoteRevokeInFlight = false
        }
      }
      Button("Cancel", role: .cancel) {}
    } message: {
      Text("Sends devices.revoke once to the host. This phone's host credential becomes invalid immediately and you must pair again to reconnect.")
    }
  }
  private var storage: some View {
    Section {
      DSListFold(icon: .database, title: "Storage", runtimeSubtitle: storageSummary, isOpen: $showsStorage)
      .accessibilityIdentifier("settings-storage").id(Self.storageAnchor)
      if showsStorage { storageDetails }
    }
    .dsSettingsRows()
  }
  private var storageSummary: String {
    let entries = LaunchCacheScope.allCases.compactMap { meta.entry($0) }
    guard !entries.isEmpty else { return String(localized: "Nothing saved yet") }
    return String(
      format: NSLocalizedString("%@ on this phone", comment: ""),
      Self.bytes(entries.reduce(0) { $0 + $1.bytes }))
  }
  @ViewBuilder private var storageDetails: some View {
    scopeRow(.roster, icon: .chatLines)
    scopeRow(.board, icon: .taskList)
    Toggle(isOn: $loadFromCache) {
      DSListRow(
        icon: .flash,
        title: "Open with saved data",
        subtitle: "Show the last copy instantly while the host reconnects."
      )
    }
    .tint(DSColor.accent).accessibilityIdentifier("settings-load-from-cache")
    Button(role: .destructive) {
      confirmingClear = true
    } label: { DSListRow(icon: .trash, title: "Clear saved data", tone: .destructive) }
    .disabled(meta.isEmpty).accessibilityIdentifier("settings-clear-cache")
    if model.store.rosterIsCached || model.board.snapshotIsCached {
      explanation("You're looking at saved data. It refreshes as soon as the host answers.")
        .accessibilityIdentifier("settings-cache-state")
    }
  }
  private func scopeRow(_ scope: LaunchCacheScope, icon: Iconoir) -> some View {
    let entry = meta.entry(scope)
    return DSListRow(
      icon: icon,
      title: scope.title,
      subtitle: entry.map {
        String(format: NSLocalizedString("%1$@, %2$@", comment: ""), Self.bytes($0.bytes), DSRelativeTime.string($0.savedAt))
      } ?? String(localized: "Nothing saved yet")
    ) {
      if let entry {
        Text(entry.rows.formatted()).font(DS.Typography.l1.monospacedDigit()).foregroundStyle(DSColor.secondaryLabel)
      }
    }
    .accessibilityElement(children: .combine).accessibilityIdentifier("settings-cache-\(scope.rawValue)")
  }
  private var notifications: some View {
    Section {
      DSListFold(icon: .bell, title: "Notifications", runtimeSubtitle: notificationsSummary, isOpen: $showsNotifications)
      .accessibilityIdentifier("settings-delivery")
      if showsNotifications {
        pushRow
        if pushStateIsOff { explanation("Allow notifications for Whale in the iOS Settings app.") }
        deliveryTierPicker
        quietHoursToggle
        if preferences.quietHours.isEnabled { quietHourClocks }
        mutedSessionsRow
        pushFleetStatus
      }
    }
    .dsSettingsRows()
  }
  private var notificationsSummary: String {
    String(format: NSLocalizedString("%@ · %@", comment: ""), pushState, NSLocalizedString(delivery.tierWord, comment: ""))
  }
  private var pushRow: some View {
    DSListRow(icon: .bell, title: "Push notifications") {
      HStack(spacing: DS.Space.m) {
        Text(pushState).font(DS.Typography.l1).foregroundStyle(DSColor.secondaryLabel)
          .accessibilityIdentifier("settings-push-state")
        if canRetryPush {
          Button("Retry") {
            Task { await push.retry() }
          }
          .buttonStyle(.borderless).font(DS.Typography.l1).foregroundStyle(DSColor.accent)
          .accessibilityIdentifier("settings-push-retry")
        }
      }
    }
  }
  private var deliveryTierPicker: some View {
    Picker(selection: tierBinding) {
      ForEach(NotificationPreferences.Tier.allCases, id: \.self) { tier in
        Text(NSLocalizedString(tier.word, comment: "")).tag(tier)
      }
    } label: { Text("Delivery") }
    .pickerStyle(.segmented).accessibilityIdentifier("settings-delivery-tier")
  }
  private var quietHoursLine: String {
    guard let range = delivery.quietRange else { return String(localized: "Off") }
    guard let endsAt = delivery.quietEndsAt else { return String(format: NSLocalizedString("Quiet %@", comment: ""), range) }
    return String(format: NSLocalizedString("Quiet until %@", comment: ""), endsAt)
  }
  private var quietHoursToggle: some View {
    Toggle(isOn: quietEnabledBinding) {
      DSListRow(icon: .halfMoon, title: String(localized: "Quiet hours"), subtitle: quietHoursLine)
    }
    .tint(DSColor.accent).accessibilityIdentifier("settings-quiet-hours")
  }
  @ViewBuilder private var quietHourClocks: some View {
    DatePicker(selection: quietStartBinding, displayedComponents: .hourAndMinute) { Text("From") }
    .accessibilityIdentifier("settings-quiet-from")
    DatePicker(selection: quietEndBinding, displayedComponents: .hourAndMinute) { Text("To") }
    .accessibilityIdentifier("settings-quiet-to")
  }
  private var mutedSessionsLine: String {
    guard delivery.mutedCount > 0 else { return String(localized: "Nothing is muted.") }
    return String(format: NSLocalizedString("%lld muted sessions", comment: ""), delivery.mutedCount)
  }
  private var mutedSessionsRow: some View {
    Button {
      showingMuted = true
    } label: {
      DSListRow(icon: .bellOff, title: String(localized: "Muted sessions"), subtitle: mutedSessionsLine) {
        DSListAccessory(kind: .disclosure)
      }
    }
    .accessibilityIdentifier("settings-muted-sessions")
  }
  private func binding<Value>(_ keyPath: WritableKeyPath<NotificationPreferences, Value>) -> Binding<Value> {
    Binding(
      get: { preferences[keyPath: keyPath] },
      set: { value in
        preferences[keyPath: keyPath] = value
        NotificationPreferencesStore.shared.write(preferences)
        push.preferencesDidChange(preferences)
      })
  }
  private var tierBinding: Binding<NotificationPreferences.Tier> { binding(\.tier) }
  private var quietEnabledBinding: Binding<Bool> {
    Binding(
      get: { preferences.quietHours.isEnabled },
      set: { enabled in
        preferences.quietHours = .init(
          isEnabled: enabled,
          startMinute: preferences.quietHours.startMinute,
          endMinute: preferences.quietHours.endMinute)
        NotificationPreferencesStore.shared.write(preferences)
        push.preferencesDidChange(preferences)
      })
  }
  private var quietStartBinding: Binding<Date> { quietClock(\.startMinute) }
  private var quietEndBinding: Binding<Date> { quietClock(\.endMinute) }
  private func quietClock(_ keyPath: WritableKeyPath<NotificationPreferences.QuietHours, Int>) -> Binding<Date> {
    Binding(
      get: { Self.clockDate(preferences.quietHours[keyPath: keyPath]) },
      set: { date in
        preferences.quietHours[keyPath: keyPath] = NotificationPreferences.QuietHours
          .minuteOfDay(date)
        NotificationPreferencesStore.shared.write(preferences)
        push.preferencesDidChange(preferences)
      })
  }
  private static func clockDate(_ minutes: Int) -> Date {
    let calendar = Calendar.current
    let start = calendar.startOfDay(for: Date())
    return calendar.date(byAdding: .minute, value: minutes, to: start) ?? start
  }
  private var mutedBinding: Binding<Set<String>> { binding(\.mutedSessionIDs) }
  private func unmuteAll() {
    preferences.unmuteAll()
    NotificationPreferencesStore.shared.write(preferences)
    push.preferencesDidChange(preferences)
  }

  private var pushFleetStatus: some View {
    Group {
      Button { push.syncAllPairedHostsSoon() } label: {
        DSListRow(
          icon: .bell,
          title: String(localized: "Push on paired devices"),
          subtitle: "\(push.registeredHostPushCount)/\(push.trackedHostPushCount) registered")
      }
      .buttonStyle(.plain).dsListRows()
      .accessibilityIdentifier("settings-push-sync-all")
      ForEach(model.hosts) { host in
        let status = push.hostPushStatuses[host.id]
        DSListRow(
          icon: nil, title: host.alias,
          subtitle: statusText(status))
          .dsListRows()
      }
    }
  }
  private func statusText(_ status: HostPushRegistrationStatus?) -> String {
    guard let status else { return String(localized: "Pending") }
    let base: String
    switch status.state {
    case .pending: base = String(localized: "Pending")
    case .registered: base = String(localized: "Registered")
    case .unsupported: base = String(localized: "Unsupported")
    case .offline: base = String(localized: "Offline")
    case .failed: base = String(localized: "Failed")
    }
    return base + (status.preferencesSynced ? " · prefs synced" : " · prefs not synced")
  }
  private var mutedRows: [MutedSessionRow] {
    var ids = Set(model.store.sessions.map(\.id))
    for summary in model.hostSummaries.values { ids.formUnion(summary.sessions.map(\.sessionID)) }
    ids.formUnion(preferences.mutedSessionIDs)
    return ids
      .map { MutedSessionRow(id: $0, label: label(for: $0)) }
      .sorted { $0.label.localizedCaseInsensitiveCompare($1.label) == .orderedAscending }
  }
  private func label(for sessionID: String) -> String {
    let named = model.store.titles[sessionID] ?? model.store.sessions.first { $0.id == sessionID }?.title ?? ""
    let trimmed = named.trimmingCharacters(in: .whitespacesAndNewlines)
    if !trimmed.isEmpty { return trimmed }
    for summary in model.hostSummaries.values {
      if let row = summary.sessions.first(where: { $0.sessionID == sessionID }), !row.title.isEmpty {
        let alias = model.hosts.first { $0.id == summary.hostID }?.alias
        return alias.map { "\($0) · \(row.title)" } ?? row.title
      }
    }
    return sessionID
  }
  private var canRetryPush: Bool {
    guard model.store.link.isLive, model.store.pushAvailable else { return false }
    if case .registered = push.registration { return false }
    return true
  }
  private var pushState: String {
    guard model.store.link.isLive else { return String(localized: "Offline") }
    guard model.store.pushAvailable else { return String(localized: "Unsupported") }
    switch push.authorization {
    case .unknown, .notDetermined, .denied: return String(localized: "Off")
    case .allowed:
      if case .registered = push.registration { return String(localized: "On") }
      return String(localized: "Not registered")
    }
  }
  private var pushStateIsOff: Bool {
    guard model.store.link.isLive, model.store.pushAvailable else { return false }
    switch push.authorization {
    case .unknown, .notDetermined, .denied: return true
    case .allowed: return false
    }
  }
  private var waitingCards: some View {
    Section {
      DSListFold(
        icon: .chatBubbleQuestion,
        title: "Session page",
        runtimeSubtitle: cardPreferences.opening.sentence,
        isOpen: $showsWaitingCards
      )
      .accessibilityIdentifier("settings-waiting-cards").id(Self.waitingCardsAnchor)
      if showsWaitingCards {
        Picker(selection: cardOpeningBinding) {
          ForEach(WaitingCardPreferences.Opening.allCases, id: \.self) { opening in
            Text(NSLocalizedString(opening.word, comment: "")).tag(opening)
          }
        } label: { Text("Opening") }
        .pickerStyle(.segmented).accessibilityIdentifier("settings-waiting-cards-opening")
        explanation("The strip is on the page in both cases, so a card pushed away waits there until you open it.")
        Picker(selection: contextBlocksBinding) {
          ForEach(HostContextDisplay.allCases, id: \.self) { display in
            Text(NSLocalizedString(display.word, comment: "")).tag(display)
          }
        } label: { Text("Host context") }
        .pickerStyle(.segmented).accessibilityIdentifier("settings-context-blocks")
        explanation(NSLocalizedString(contextBlocks.sentence, comment: ""))
      }
    }
    .dsSettingsRows()
  }
  private var contextBlocks: HostContextDisplay { HostContextDisplay(stored: contextBlocksRaw) }
  private var contextBlocksBinding: Binding<HostContextDisplay> {
    Binding(
      get: { contextBlocks },
      set: { contextBlocksRaw = $0.rawValue })
  }
  private var cardOpeningBinding: Binding<WaitingCardPreferences.Opening> {
    Binding(
      get: { cardPreferences.opening },
      set: { opening in
        cardPreferences = WaitingCardPreferencesStore.shared.update { $0.opening = opening }
      })
  }
  private var team: some View {
    Section {
      DSListFold(icon: .userCircle, title: "Team", runtimeSubtitle: teamSubtitle, isOpen: $showsTeamGroup)
      .accessibilityIdentifier("settings-team-fold")
      if showsTeamGroup {
        Button {
          showingTeam = true
        } label: {
          DSListRow(icon: .userCircle, title: String(localized: "Hub & team sign-in")) { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-team")
        if let notice = teamBindingNotice {
          DSListRow(icon: .warningTriangle, title: notice, tone: .warning)
            .accessibilityIdentifier("settings-team-binding")
        }
      }
    }
    .dsSettingsRows()
  }
  private var teamBindingNotice: String? {
    guard model.team.account.isSignedIn else { return nil }
    return TeamPeopleRow.unboundAccountNotice(members: model.team.store.members, account: model.account.user)
  }
  private var teamSubtitle: String {
    if let member = model.team.account.member {
      return String(
        format: NSLocalizedString("%@ · %@", comment: ""),
        member.displayName,
        NSLocalizedString(model.team.pushState, comment: ""))
    }
    return model.team.account.isSignedIn
      ? String(localized: "Signed in")
      : String(localized: "Not signed in")
  }
  private func switchToPickedHost() {
    guard let id = pendingHostID else { return }
    pendingHostID = nil
    guard id != model.activeHost?.id else { return }
    Task { await model.switchHost(to: id) }
  }

  private var connection: some View {
    Section {
      DSListFold(icon: .network, title: "Connection", runtimeSubtitle: connectionSummary, isOpen: $showsConnectionGroup)
      .accessibilityIdentifier("settings-connection-fold")
      if showsConnectionGroup {
        Button { showingHostSwitcher = true } label: {
          DSListRow(icon: .network, title: "Manage devices") { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-host-switcher")
        Button {
          showingConnection = true
        } label: {
          DSListRow(icon: .server, title: "Connection & diagnostics") { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-connection")
        if let active = model.activeHost {
          Button(role: .destructive) { confirmingRemoteRevoke = true } label: {
            DSListRow(icon: .linkSlash, title: String(localized: "Revoke this phone on the host"), tone: .destructive)
          }
          .accessibilityIdentifier("settings-remote-revoke").accessibilityValue(active.alias)
          .disabled(remoteRevokeInFlight || !model.store.link.isLive)
          Button(role: .destructive) { confirmingUnpair = true } label: {
            DSListRow(icon: .linkSlash, title: String(localized: "Forget on this phone only"), tone: .destructive)
          }
          .accessibilityIdentifier("settings-unpair").accessibilityValue(active.alias)
          explanation("Revoke invalidates this phone's credential on the Mac and closes its sockets. Forget only deletes this phone's local copy and leaves host-side access unchanged.")
        }
        if let settingsActionNotice {
          Text(settingsActionNotice).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
            .accessibilityIdentifier("settings-unpair-result")
        }
        #if DEBUG
          Button {
            showingLog = true
          } label: {
            DSListRow(icon: .docMagnifyingGlass, title: "Event log") { DSListAccessory(kind: .disclosure) }
          }
          .accessibilityIdentifier("settings-log")
        #endif
      }
    }
    .dsSettingsRows()
  }
  private var connectionSummary: String {
    let state = NSLocalizedString(model.store.link.word, comment: "")
    guard let active = model.activeHost else { return state }
    let alias = model.hostDisplayName(active)
    return String(format: NSLocalizedString("%@ · %@", comment: ""), alias, state)
  }
  private var operations: some View {
    Section {
      DSListFold(icon: .cpu, title: "Agent & host operations", runtimeSubtitle: "Workspace tools, schedules and diagnostics", isOpen: $showsOpsGroup)
        .accessibilityIdentifier("settings-ops-fold")
      if showsOpsGroup {
        ForEach(WorkspaceTool.allCases) { tool in
          Button { workspaceTool = tool } label: {
            DSListRow(icon: tool == .files ? .folder : tool == .jobs ? .clock : .terminal, title: tool.title) {
              DSListAccessory(kind: .disclosure)
            }
          }
          .accessibilityIdentifier("settings-ops-\(tool.rawValue)")
        }
        Button { showingOpsDiagnostics = true } label: {
          DSListRow(icon: .cpu, title: String(localized: "Diagnostics & readiness"), subtitle: String(localized: "Host domains, gateway latency and endpoints")) { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-ops-diagnostics")
        Button { showingOpsPlugins = true } label: {
          DSListRow(icon: .settings, title: String(localized: "Plugins"), subtitle: String(localized: "Read-only plugin inventory and preset compositions")) { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-ops-plugins")
        Button { showingOpsDevices = true } label: {
          DSListRow(icon: .user, title: String(localized: "Paired devices"), subtitle: String(localized: "Review paired phones and revoke access remotely")) { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-ops-devices")
        Button { showingOpsSchedules = true } label: {
          DSListRow(icon: .clock, title: String(localized: "Schedules"), subtitle: String(localized: "Host tasks across all sessions")) { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-ops-schedules")
      }
    }
    .dsSettingsRows()
  }
  private var about: some View {
    Section {
      DSListFold(icon: .infoCircle, title: "About", runtimeSubtitle: Self.version, isOpen: $showsAbout)
      .accessibilityIdentifier("settings-version")
      if showsAbout { AccountLegalLinks() }
    }
    .dsSettingsRows()
  }
  private func scrollToFoot(_ proxy: ScrollViewProxy) {
    #if DEBUG
      let foot = UserDefaults.standard.integer(forKey: "WhaleSettingsFoot")
      guard foot != 0 else { return }
      let anchor = foot == 2 ? Self.waitingCardsAnchor : Self.storageAnchor
      Task { @MainActor in
        try? await Task.sleep(for: .milliseconds(700))
        proxy.scrollTo(anchor, anchor: .bottom)
      }
    #endif
  }
  private func explanation(_ text: LocalizedStringKey) -> some View { explanationRow(DSListFooter(text)) }
  @_disfavoredOverload
  private func explanation<S: StringProtocol>(_ text: S) -> some View { explanationRow(DSListFooter(String(text))) }
  private func explanationRow<Footer: View>(_ footer: Footer) -> some View {
    footer
      .padding(.leading, DS.Metric.listIconColumn + DS.Space.m).listRowSeparator(.hidden)
  }
  private static func bytes(_ count: Int) -> String {
    ByteCountFormatter.string(fromByteCount: Int64(count), countStyle: .file)
  }
  private static var version: String {
    let info = Bundle.main.infoDictionary
    let short = info?["CFBundleShortVersionString"] as? String ?? String(localized: "unknown")
    let build = info?["CFBundleVersion"] as? String ?? String(localized: "unknown")
    return "\(short) (\(build))"
  }
}
extension LaunchCacheScope {
  var title: String {
    switch self {
    case .roster: return String(localized: "Sessions")
    case .board: return String(localized: "Tasks")
    }
  }
}
struct MutedSessionRow: Identifiable, Equatable {
  let id: String
  let label: String
}
private struct MutedSessionsSheet: View {
  let rows: [MutedSessionRow]
  @Binding var muted: Set<String>
  let unmuteAll: () -> Void
  var body: some View {
    DSSheetScaffold(title: "Muted sessions") {
      List {
        if rows.isEmpty {
          Section {
            DSListRow(icon: .bellOff, title: "No sessions yet", subtitle: "A session appears here once the host has listed it.")
          } footer: { DSListFooter("Nothing is muted.") }
        } else {
          Section {
            ForEach(rows) { row in
              Toggle(isOn: isOn(row.id)) { DSListRow(icon: .bellOff, title: row.label) }
              .tint(DSColor.accent).accessibilityIdentifier("settings-mute-\(row.id)")
            }
          } footer: { DSListFooter("A muted session sends nothing at all, including a question that is waiting on you.") }
          if !muted.isEmpty {
            Section {
              Button(role: .destructive) {
                unmuteAll()
              } label: { DSListRow(icon: .bell, title: "Unmute all", tone: .destructive) }
              .accessibilityIdentifier("settings-unmute-all")
            }
          }
        }
      }
      .listStyle(.insetGrouped).listRowSeparatorTint(DSColor.separator).scrollContentBackground(.hidden).tint(DSColor.accent)
      .dsCanvas()
    }
  }
  private func isOn(_ sessionID: String) -> Binding<Bool> {
    Binding(
      get: { muted.contains(sessionID) },
      set: { on in
        if on { muted.insert(sessionID) } else { muted.remove(sessionID) }
      })
  }
}

private enum WorkspaceTool: String, CaseIterable, Identifiable {
  case files, terminal, jobs
  var id: String { rawValue }
  var title: String {
    switch self {
    case .files: return String(localized: "Workspace files")
    case .terminal: return String(localized: "Terminals")
    case .jobs: return String(localized: "Background jobs")
    }
  }
}

private struct WorkspaceToolSheet: View {
  @Environment(AppModel.self) private var model
  let tool: WorkspaceTool
  @State private var query = ""
  @State private var jobTarget: JobTarget?
  private struct JobTarget: Identifiable {
    let sessionID: String?
    var id: String { sessionID.map { "session:" + $0 } ?? "unowned" }
  }
  private var groups: [RosterSection] {
    let sessions = model.store.sessions.filter { !$0.isSubagent && $0.archived != true }
    return Roster.sections(sessions, query: RosterQuery(needle: query, grouping: .workspace, names: model.store.titles))
  }
  var body: some View {
    let groups = self.groups
    DSSheetScaffold(title: tool.title) {
      List {
        if tool == .jobs {
          Button { jobTarget = JobTarget(sessionID: nil) } label: {
            DSListRow(icon: .clock, title: String(localized: "Unowned jobs")) { DSListAccessory(kind: .disclosure) }
          }
        }
        if groups.isEmpty { Text("No matching sessions").foregroundStyle(DSColor.secondaryLabel) }
        ForEach(groups) { group in
          Section {
            ForEach(group.rows) { row in
              if tool == .jobs {
                Button { jobTarget = JobTarget(sessionID: row.id) } label: {
                  DSListRow(icon: .chatLines, title: row.label) { DSListAccessory(kind: .disclosure) }
                }
              } else {
                NavigationLink {
                  if tool == .files { FileBrowserView(sessionID: row.id, rootPath: nil) }
                  else { TerminalListSheetView(sessionID: row.id) }
                } label: { DSListRow(icon: .chatLines, title: row.label) }
              }
            }
          } header: {
            if let title = group.header.title { Text(title).textCase(nil) }
          }
        }
      }
      .searchable(text: $query, prompt: "Search sessions")
      .scrollContentBackground(.hidden).dsCanvas()
      .refreshable { await model.store.refreshSessions() }
      .task(id: ObjectIdentifier(model.store)) { await model.store.refreshSessions() }
      .sheet(item: $jobTarget) { target in
        JobsSheet(scope: target.sessionID == nil ? .unowned : .session, sessionID: target.sessionID)
      }
    }
  }
}

// MARK: - Host diagnostics, plugins and paired devices sheets

struct DiagnosticsHubSheet: View {
  @Environment(AppModel.self) private var model
  @State private var store: DiagnosticsOpsStore?
  @State private var storeOwner: ObjectIdentifier?

  var body: some View {
    DSSheetScaffold(title: "Diagnostics & readiness") {
      Group {
        if let store { content(store) }
        else if model.jobs.opsTransport == nil {
          DSEmptyState(icon: .cpu, title: "Diagnostics unavailable", detail: "A live host bridge connection is required.")
        } else { ProgressView() }
      }
      .dsCanvas()
      .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
      .onDisappear { store?.stop() }
    }
  }

  @ViewBuilder private func content(_ store: DiagnosticsOpsStore) -> some View {
    List {
      Section {
        HStack {
          Spacer()
          Button("Refresh") { Task { await store.loadAll() } }
            .font(DS.Typography.l2).foregroundStyle(DSColor.accent)
            .disabled(store.readinessLoading || store.linkLoading)
            .accessibilityIdentifier("diagnostics-refresh")
        }
        .listRowBackground(Color.clear)
      }
      Section("Link diagnostics") {
        if store.linkAvailability.isUnavailable {
          Text("This bridge does not expose diagnostics.link.").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
        } else if let link = store.linkDiagnostics {
          DSListRow(icon: .network, title: link.server, subtitle: "proto \(link.proto).\(link.minor)\(link.hostTag.map { " · " + $0 } ?? "")") {
            Text(link.paired ? "Paired" : "Unpaired").font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
          }
          DSListRow(
            icon: link.gatewayOK ? .checkCircle : .warningTriangle,
            title: link.gatewayOK ? String(localized: "Gateway healthy") : String(localized: "Gateway unreachable"),
            subtitle: "\(link.gatewayLatencyMs) ms\(link.gatewayErrorCode.map { " · " + $0 } ?? "")")
          DSListRow(
            icon: .bell,
            title: "Push route",
            subtitle: "\(link.pushEnabled ? "Enabled" : "Disabled") · \(link.pushMode)")
          if let uptime = link.uptimeMs {
            Text("Bridge socket uptime: \(Int(uptime / 1000))s").font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
          }
          ForEach(link.endpoints) { endpoint in
            HStack {
              Text(endpoint.name).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
              Spacer()
              Text(endpoint.available ? "Available" : "Missing")
                .font(DS.Typography.l3).foregroundStyle(endpoint.available ? DSColor.ok : DSColor.warning)
            }
          }
        } else {
          if let error = store.linkError {
            Text(error).font(DS.Typography.l3).foregroundStyle(DSColor.danger)
          } else { Text(store.linkLoading ? "Reading link diagnostics…" : "No link diagnostics yet.").font(DS.Typography.l2) }
        }
      }
      Section("Long-run readiness preflight") {
        let preflight = LongRunReadinessGate.evaluate(
          readiness: store.readiness, availability: store.readinessAvailability,
          linkIsLive: model.store.link.isLive)
        Text(preflight.summary)
          .font(DS.Typography.l2).foregroundStyle(preflight.canProceed ? DSColor.ok : DSColor.danger)
          .dsMultiline().accessibilityIdentifier("diagnostics-long-run-preflight")
      }
      Section("Host domain readiness") {
        if store.readinessAvailability.isUnavailable {
          Text("This bridge does not expose host.readiness (host.ops.v1).").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
        } else if let readiness = store.readiness {
          Text("Overall ready: \(readiness.ready ? "yes" : "no") · minor \(readiness.minor)").font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
          ForEach(readiness.domains) { domain in
            VStack(alignment: .leading, spacing: DS.Space.xs) {
              HStack {
                Text(domain.key).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
                Spacer()
                Text(domain.available ? "Available" : "Unavailable")
                  .font(DS.Typography.l3).foregroundStyle(domain.available ? DSColor.ok : DSColor.warning)
              }
              Text(domain.summary).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
            }
            .accessibilityIdentifier("readiness-domain-\(domain.key)")
          }
        } else {
          if let error = store.readinessError {
            Text(error).font(DS.Typography.l3).foregroundStyle(DSColor.danger)
          } else { Text("No readiness data yet.").font(DS.Typography.l2) }
        }
      }
    }
    .listStyle(.insetGrouped).scrollContentBackground(.hidden).tint(DSColor.accent)
  }

  @MainActor private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = DiagnosticsOpsStore(transport: transport)
    store = created
    storeOwner = owner
    created.startObserving()
    await created.loadAll()
  }
}

struct PluginsHubSheet: View {
  @Environment(AppModel.self) private var model
  @State private var store: DiagnosticsOpsStore?
  @State private var storeOwner: ObjectIdentifier?

  var body: some View {
    DSSheetScaffold(title: "Plugins") {
      Group {
        if let store { content(store) }
        else { ProgressView() }
      }
      .dsCanvas()
      .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
      .onDisappear { store?.stop() }
    }
  }

  @ViewBuilder private func content(_ store: DiagnosticsOpsStore) -> some View {
    List {
      Section {
        TextField("Filter plugins", text: Binding(
          get: { store.pluginQuery }, set: { store.pluginQuery = $0 }))
          .textFieldStyle(.roundedBorder).accessibilityIdentifier("plugins-filter")
      }
      if store.pluginsAvailability.isUnavailable {
        Section {
          DSEmptyState(icon: .settings, title: "Plugin inventory unavailable", detail: "This host does not serve pluginInventory/list (diagnostics.v1 / plugins-unavailable).")
            .accessibilityIdentifier("plugins-unsupported")
        }
      } else {
        if let error = store.pluginsError {
          Section { DSBanner(kind: .failure, failure: DSFailure(text: error)) }
        }
        Section {
          let entries = store.filteredPluginEntries
          if entries.isEmpty {
            Text(store.pluginsLoading ? "Loading inventory…" : "No plugin entries match.")
              .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          } else {
            ForEach(entries) { entry in
              VStack(alignment: .leading, spacing: DS.Space.xs) {
                HStack {
                  Text(entry.title).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline()
                  Spacer(minLength: DS.Space.s)
                  Text(entry.fiberPhase)
                    .font(DS.Typography.l4)
                    .foregroundStyle(entry.fiberPhase == "active" ? DSColor.ok : (entry.fiberPhase == "failed" ? DSColor.danger : DSColor.secondaryLabel))
                }
                Text(entry.moduleName).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
                if let detail = entry.detail {
                  Text(detail).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
                }
                Text(entry.enabled ? "Enabled" : "Disabled (effective)")
                  .font(DS.Typography.l4).foregroundStyle(entry.enabled ? DSColor.secondaryLabel : DSColor.tertiaryLabel)
                if let diagnostic = entry.diagnostic {
                  Text(diagnostic).font(DS.Typography.l4).foregroundStyle(DSColor.danger).dsMultiline()
                }
              }
              .padding(.vertical, DS.Space.xxs)
              .accessibilityIdentifier("plugin-row-\(entry.entryID)")
            }
          }
        } header: {
          Text("Loader entries")
        } footer: {
          Text("Read-only inventory. Plugin enablement is changed on the host, not from this phone.")
        }
        if let presets = store.pluginInventory?.agentPresets, !presets.isEmpty {
          Section("Agent preset compositions") {
            ForEach(presets) { group in
              DisclosureGroup {
                ForEach(group.rows) { row in
                  VStack(alignment: .leading, spacing: 2) {
                    Text(row.moduleName).font(DS.Typography.l3).foregroundStyle(DSColor.onSurface).dsMultiline()
                    Text("\(row.enabledLabel) · \(row.fiberPhase)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
                  }
                }
              } label: {
                VStack(alignment: .leading) {
                  Text(group.name).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
                  if let broken = group.broken { Text(broken).font(DS.Typography.l4).foregroundStyle(DSColor.danger) }
                }
              }
            }
          }
        }
      }
    }
    .listStyle(.insetGrouped).scrollContentBackground(.hidden).tint(DSColor.accent)
    .refreshable { await store.loadPlugins() }
  }

  private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = DiagnosticsOpsStore(transport: transport)
    store = created
    storeOwner = owner
    await created.loadPlugins()
  }
}

struct DevicesHubSheet: View {
  @Environment(AppModel.self) private var model
  @State private var store: DevicesStore?
  @State private var storeOwner: ObjectIdentifier?
  @State private var revokeTarget: PairedDevice?

  var body: some View {
    DSSheetScaffold(title: "Paired devices") {
      Group {
        if let store { content(store) }
        else { ProgressView() }
      }
      .dsCanvas()
      .task(id: ObjectIdentifier(model.jobs)) { await prepareStore() }
      .alert("Revoke this device?", isPresented: Binding(
        get: { revokeTarget != nil },
        set: { if !$0 { revokeTarget = nil } })) {
        Button("Revoke device", role: .destructive) {
          if let target = revokeTarget, let store {
            Task {
              let ok = await store.revoke(deviceID: target.deviceID)
              if ok, store.selfRevoked { await model.handleSelfRevokedRemotely() }
            }
          }
          revokeTarget = nil
        }
        Button("Cancel", role: .cancel) { revokeTarget = nil }
      } message: {
        if revokeTarget?.isCurrent == true {
          Text("This is THIS phone. Revoking immediately removes its pairing on the host and closes this connection. You will need to pair this phone again.")
        } else {
          Text("The host removes this device's credential and closes its active sockets. The device must pair again to reconnect.")
        }
      }
    }
  }

  @ViewBuilder private func content(_ store: DevicesStore) -> some View {
    List {
      if store.availability.isUnavailable {
        Section {
          DSEmptyState(icon: .user, title: "Device management unavailable", detail: "This bridge does not expose devices.list / devices.revoke (host.ops.v1).")
            .accessibilityIdentifier("devices-unsupported")
        }
      } else {
        if let notice = store.noticeMessage {
          Section { DSBanner(kind: store.selfRevoked ? .action : .notice, text: notice).accessibilityIdentifier("devices-notice") }
        }
        if let error = store.errorMessage {
          Section { DSBanner(kind: .failure, failure: DSFailure(text: error)).accessibilityIdentifier("devices-error") }
        }
        Section {
          if store.devices.isEmpty {
            Text(store.loading ? "Reading device roster…" : "No paired devices in the host roster.")
              .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          } else {
            ForEach(store.devices) { device in
              VStack(alignment: .leading, spacing: DS.Space.xs) {
                HStack {
                  Text(device.isCurrent ? "This phone" : device.shortFingerprint).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
                  Spacer()
                  if device.isCurrent {
                    Text("current").font(DS.Typography.l4).foregroundStyle(DSColor.accent)
                  }
                }
                Text("ID \(device.deviceID) · key \(device.fingerprint.prefix(16))").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
                if let pushPlatform = device.pushPlatform {
                  Text("Push: \(pushPlatform)\(device.pushEnvironment.map { " (\($0))" } ?? "") · \(device.liveActivityCount) Live Activity token(s)").font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel)
                }
                HStack {
                  if let seen = device.lastSeenAt, seen > 0 {
                    Text("Last seen \(DSRelativeTime.string(Date(timeIntervalSince1970: seen / 1000)))")
                      .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
                  }
                  Spacer()
                  Button("Revoke…", role: .destructive) { revokeTarget = device }
                    .font(DS.Typography.l3).disabled(store.revokingDeviceID != nil)
                    .accessibilityIdentifier("device-revoke-\(device.deviceID)")
                }
              }
              .padding(.vertical, DS.Space.xxs)
              .accessibilityIdentifier("device-row-\(device.deviceID)")
            }
          }
        } footer: {
          Text("Revoke is sent once to the host and never retried automatically. Revoke removes a device's access on the host; local 'Forget' in the device switcher only deletes this phone's saved credentials.")
        }
      }
    }
    .listStyle(.insetGrouped).scrollContentBackground(.hidden).tint(DSColor.accent)
    .refreshable { await store.load() }
  }

  private func prepareStore() async {
    let owner = ObjectIdentifier(model.jobs)
    if let existing = store, storeOwner == owner { return }
    guard let transport = model.jobs.opsTransport else { return }
    let created = DevicesStore(transport: transport)
    store = created
    storeOwner = owner
    await created.load()
  }
}
