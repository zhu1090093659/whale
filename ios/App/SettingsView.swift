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
  @State private var showingConnection = false
  @State private var showingTeam = false
  @State private var showingLog = false
  @State private var showsStorage = false
  @State private var showsNotifications = false
  @State private var showsWaitingCards = false
  @State private var showsTeamGroup = false
  @State private var showsConnectionGroup = false
  @State private var showsAbout = false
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
    .sheet(isPresented: $showingMuted) { MutedSessionsSheet(rows: mutedRows, muted: mutedBinding, unmuteAll: unmuteAll) }
    .sheet(isPresented: $showingTeam) {
      DSSheetScaffold(title: "Team") { TeamSignInView(team: model.team) }
    }
    .onChange(of: model.connectionSheetRequest) { _, requested in
      guard requested else { return }
      model.connectionSheetRequest = false
      showingConnection = true
    }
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
    } message: { Text("Its credential is removed from this phone, and its record is removed from your account.") }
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
  }
  private var mutedRows: [MutedSessionRow] {
    var ids = Set(model.store.sessions.map(\.id))
    ids.formUnion(preferences.mutedSessionIDs)
    return ids
      .map { MutedSessionRow(id: $0, label: label(for: $0)) }
      .sorted { $0.label.localizedCaseInsensitiveCompare($1.label) == .orderedAscending }
  }
  private func label(for sessionID: String) -> String {
    let named = model.store.titles[sessionID] ?? model.store.sessions.first { $0.id == sessionID }?.title ?? ""
    let trimmed = named.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? sessionID : trimmed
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
  private var connection: some View {
    Section {
      DSListFold(icon: .network, title: "Connection", runtimeSubtitle: connectionSummary, isOpen: $showsConnectionGroup)
      .accessibilityIdentifier("settings-connection-fold")
      if showsConnectionGroup {
        Button {
          showingConnection = true
        } label: {
          DSListRow(icon: .server, title: "Connection & diagnostics") { DSListAccessory(kind: .disclosure) }
        }
        .accessibilityIdentifier("settings-connection")
        if let active = model.activeHost {
          Button(role: .destructive) {
            confirmingUnpair = true
          } label: { DSListRow(icon: .linkSlash, title: String(localized: "Unpair this phone"), tone: .destructive) }
          .accessibilityIdentifier("settings-unpair").accessibilityValue(active.alias)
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
    guard let alias = model.activeHost?.alias else { return state }
    return String(format: NSLocalizedString("%@ · %@", comment: ""), alias, state)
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
