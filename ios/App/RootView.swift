import Iconoir
import RemoteKit
import SwiftUI
struct RootView: View {
  @Environment(AppModel.self) private var model
  @State private var tab: AppTab = .launchDefault
  @State private var sessionPath = NavigationPath()
  @State private var shellWidth: CGFloat = 0
  @State private var sessionsBranchIsCompact: Bool?
  @State private var heldPush: String?
  @State private var squadPath = NavigationPath()
  @State private var teamPath = NavigationPath()
  var body: some View {
    TabView(selection: $tab) {
      TabLayout(onBranch: { sessionsBranchIsCompact = $0 }) {
        NavigationStack(path: $sessionPath) {
          SessionListView(openSession: openSession)
            .navigationDestination(for: String.self) { sessionID in
              SessionDetailView(sessionID: sessionID)
                .onAppear { model.log.write("NAV", "compact page appeared \(sessionID.prefix(8))") }
            }
        }
      } columns: { sessionsColumns }
      .readsWidthClass()
      .tabItem { Label { Text(AppTab.sessions.title) } icon: { DSGlyph(AppTab.sessions.symbol, size: 24) } }
      .tag(AppTab.sessions)
      NavigationStack { TaskBoardView() }
      .readsWidthClass()
      .tabItem { Label { Text(AppTab.tasks.title) } icon: { DSGlyph(AppTab.tasks.symbol, size: 24) } }
      .badge(model.boardRunningCount).tag(AppTab.tasks)
      TabLayout {
        NavigationStack(path: $squadPath) {
          SquadsTabView(path: $squadPath)
            .navigationDestination(for: SquadRoute.self) { route in
              SquadDetailView(squadID: route.id)
            }
            .navigationDestination(for: TeamRoute.self) { route in
              cardPage(route)
            }
        }
      } columns: { agentsColumns }
      .readsWidthClass()
      .tabItem { Label { Text(AppTab.agents.title) } icon: { DSGlyph(AppTab.agents.symbol, size: 24) } }.tag(AppTab.agents)
      NavigationStack(path: $teamPath) {
        TeamInboxView(path: $teamPath)
          .navigationDestination(for: TeamRoute.self) { route in
            cardPage(route)
          }
      }
      .readsWidthClass()
      .tabItem { Label { Text(AppTab.team.title) } icon: { DSGlyph(AppTab.team.symbol, size: 24) } }.tag(AppTab.team)
      NavigationStack { SettingsView() }
      .readsWidthClass()
      .tabItem { Label { Text(AppTab.settings.title) } icon: { DSGlyph(AppTab.settings.symbol, size: 24) } }
      .tag(AppTab.settings)
    }
    .tint(DSColor.accent)
    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { shellWidth = $0 }
    .onChange(of: model.pendingSessionPush) { _, sessionID in
      guard let sessionID, !sessionID.isEmpty else { return }
      if tab != .sessions { sessionsBranchIsCompact = nil }
      tab = .sessions
      model.pendingSessionPush = nil
      Task { await holdPush(sessionID) }
    }
    .onChange(of: sessionsBranchIsCompact) { _, _ in flushHeldPush() }
    .onChange(of: shellWidth) { _, _ in flushHeldPush() }
    .onChange(of: sessionPath.count) { old, new in
      model.log.write("NAV", "path \(old) -> \(new)")
    }
    .onChange(of: model.pendingCreateSeed != nil) { _, pending in
      guard pending else { return }
      tab = .sessions
      sessionPath = NavigationPath()
    }
    .onChange(of: model.team.pendingPush) { _, target in
      guard target != nil else { return }
      tab = .team
    }
    .onChange(of: model.deepLinkNotice) { _, notice in
      guard notice != nil else { return }
      tab = .sessions
      sessionPath = NavigationPath()
    }
    .onChange(of: model.showRosterRequest) { _, requested in
      guard requested else { return }
      landOnRoster()
    }
    .onAppear {
      guard model.showRosterRequest else { return }
      landOnRoster()
    }
    .hostSwitchRefusalAlert(model)
  }
  private func holdPush(_ id: String) async {
    if !model.store.sessions.contains(where: { $0.id == id }) {
      await model.store.refreshSessions()
      model.log.write(
        "NAV",
        "roster read before pushing \(id.prefix(8)): "
          + "\(model.store.sessions.contains { $0.id == id } ? "holds" : "no")")
    }
    heldPush = id
    flushHeldPush()
  }
  private func flushHeldPush() {
    guard let sessionID = heldPush else { return }
    let expectedCompact = WidthClass.classify(width: shellWidth) == .compact
    guard let mountedCompact = sessionsBranchIsCompact, mountedCompact == expectedCompact else { return }
    heldPush = nil
    openSession(sessionID)
    model.log.write(
      "NAV",
      "push \(sessionID.prefix(8)) branch=\(expectedCompact ? "compact" : "split") "
        + "path=\(sessionPath.count) roster="
        + "\(model.store.sessions.contains { $0.id == sessionID } ? "holds" : "no")"
    )
  }
  private func openSession(_ id: String) {
    let replaced = !sessionPath.isEmpty
    sessionPath = NavigationPath([id])
    if replaced {
      model.log.write("NAV", "replaced the page under \(id.prefix(8)); stack=\(sessionPath.count)")
    }
  }
  private func landOnRoster() {
    model.showRosterRequest = false
    tab = .sessions
    sessionPath = NavigationPath()
  }
  private var sessionsColumns: some View {
    NavigationSplitView {
      SessionListView(openSession: openSession)
        .readsWidthClass()
    } detail: {
      NavigationStack(path: $sessionPath) {
        SplitPlaceholder(icon: .chatLines, title: "No session open", detail: "Pick a session in the roster to read it here.")
        .onAppear {
          model.log.write("NAV", "split root appeared path=\(sessionPath.count)")
        }
        .navigationDestination(for: String.self) { sessionID in
          SessionDetailView(sessionID: sessionID, inSplitDetail: true)
            .onAppear { model.log.write("NAV", "split page appeared \(sessionID.prefix(8))") }
        }
      }
      .readsWidthClass()
    }
  }
  @ViewBuilder private func cardPage(_ route: TeamRoute) -> some View {
    switch route {
    case .issue(let issueID): TeamIssueDetailView(issueID: issueID, team: model.team)
    }
  }
  private var agentsColumns: some View {
    NavigationSplitView {
      SquadsTabView(path: $squadPath)
        .readsWidthClass()
    } detail: {
      NavigationStack(path: $squadPath) {
        SplitPlaceholder(icon: .group, title: "Nothing open", detail: "Pick an agent's card or a squad to read it here.")
        .navigationDestination(for: SquadRoute.self) { route in
          SquadDetailView(squadID: route.id)
        }
        .navigationDestination(for: TeamRoute.self) { route in
          cardPage(route)
        }
      }
      .readsWidthClass()
    }
  }
}
private struct TabLayout<Compact: View, Columns: View>: View {
  @Environment(\.widthClass) private var widthClass
  @Environment(AppModel.self) private var model
  let compact: Compact
  let columns: Columns
  let onBranch: (Bool) -> Void
  init(
    onBranch: @escaping (Bool) -> Void = { _ in },
    @ViewBuilder compact: () -> Compact,
    @ViewBuilder columns: () -> Columns
  ) {
    self.compact = compact()
    self.columns = columns()
    self.onBranch = onBranch
  }
  var body: some View {
    if widthClass == .compact {
      compact
        .onAppear { report(true) }
    } else {
      columns
        .onAppear { report(false) }
    }
  }
  private func report(_ isCompact: Bool) {
    model.log.write("NAV", "branch \(isCompact ? "compact" : "split") mounted")
    onBranch(isCompact)
  }
}
private struct SplitPlaceholder: View {
  let icon: Iconoir
  let title: LocalizedStringKey
  let detail: LocalizedStringKey
  var body: some View {
    ScrollView {
      DSEmptyState(icon: icon, title: title, detail: detail)
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
    }
    .dsCanvas()
  }
}
enum AppTab: Hashable {
  case sessions
  case tasks
  case agents
  case team
  case settings
  var title: String {
    switch self {
    case .sessions: return String(localized: "Sessions")
    case .tasks: return String(localized: "Tasks")
    case .agents: return String(localized: "Squads")
    case .team: return String(localized: "Team")
    case .settings: return String(localized: "Settings")
    }
  }
  var symbol: Iconoir {
    switch self {
    case .sessions: return .chatLines
    case .tasks: return .taskList
    case .agents: return .group
    case .team: return .userCircle
    case .settings: return .settings
    }
  }
  static var launchDefault: AppTab {
    #if DEBUG
    return UserDefaults.standard.string(forKey: "WhaleTab").flatMap(AppTab.init(rawValue:)) ?? .sessions
    #else
    return .sessions
    #endif
  }
  var rawValue: String {
    switch self {
    case .sessions: return "sessions"
    case .tasks: return "tasks"
    case .agents: return "agents"
    case .team: return "team"
    case .settings: return "settings"
    }
  }
  init?(rawValue: String) {
    guard let match = ([AppTab.sessions, .tasks, .agents, .team, .settings] as [AppTab])
      .first(where: { $0.rawValue == rawValue }) else { return nil }
    self = match
  }
}
extension View {
  func dshChrome(chrome: Chrome? = nil) -> some View { modifier(DSHChrome(injected: chrome)) }
}
@Observable
final class Chrome {
  var showingPairing = false
  var showingLog = false
  var showingOrigin = false
  var showingStatus = false
}
private struct DSHChrome: ViewModifier {
  var injected: Chrome?
  @State private var own = Chrome()
  private var chrome: Chrome { injected ?? own }
  @Environment(AppModel.self) private var model
  func body(content: Content) -> some View {
    content
      .environment(chrome).dsCanvas()
      .toolbar {
        if injected == nil {
          ToolbarItem(placement: .topBarTrailing) { StatusDotControl(model: model, chrome: chrome) }
        }
      }
      .sheet(isPresented: Bindable(chrome).showingStatus) { StatusSheet(chrome: chrome) }
      #if DEBUG
        .onAppear {
          guard UserDefaults.standard.bool(forKey: "WhaleStatus") else { return }
          Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(700))
            chrome.showingStatus = true
          }
        }
      #endif
      .sheet(isPresented: Bindable(chrome).showingPairing) { PairingView() }
      .sheet(isPresented: Bindable(chrome).showingLog) { LogView() }
      .sheet(isPresented: Bindable(chrome).showingOrigin) { OriginView() }
  }
}
struct StatusDotControl: View {
  let model: AppModel
  let chrome: Chrome
  var body: some View {
    let presentation = LinkPresentation(model.store)
    Button {
      chrome.showingStatus = true
    } label: {
      DSStatusDot(
        role: presentation.role,
        label: presentation.label,
        showsLabel: false,
        isSyncing: model.store.aligning,
        isConnecting: model.store.link == .connecting)
        .frame(width: DS.Metric.barGlyphSlot, height: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .simultaneousGesture(
      LongPressGesture(minimumDuration: 0.35)
        .onEnded { _ in chrome.showingStatus = true }).accessibilityLabel(presentation.label)
    .accessibilityHint(String(localized: "Shows the link, the device id and the connection settings"))
    .accessibilityIdentifier("link-mark")
  }
}
struct BarCluster<Controls: View>: View {
  let model: AppModel
  let chrome: Chrome
  @ViewBuilder let controls: Controls
  var body: some View {
    HStack(spacing: 0) {
      controls
      StatusDotControl(model: model, chrome: chrome)
    }
  }
}
struct ChromeBanners: View {
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    VStack(spacing: DS.Space.s) {
      if let error = model.store.errorMessage {
        DSBanner(
          kind: .failure,
          failure: DSFailure(text: error),
          dismiss: DSBanner.Dismiss(
            identifier: "chrome-error-dismiss",
            accessibilityLabel: "Dismiss this error"
          ) { model.store.clearError() }
        )
        .dsBannerTransition(reduceMotion: reduceMotion)
      }
      if let error = model.originError { OriginErrorBanner(text: error) }
    }
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: bannerKey)
  }
  private var bannerKey: String {
    "\(model.store.errorMessage ?? "")|\(model.originError ?? "")"
  }
}
struct OriginErrorBanner: View {
  let text: String
  @Environment(AppModel.self) private var model
  @Environment(Chrome.self) private var chrome: Chrome?
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    DSBanner(
      kind: .action,
      failure: DSFailure(text: text),
      action: chrome.map { chrome in
        DSBanner.Action(title: "Open Connection & diagnostics") { chrome.showingOrigin = true }
      },
      dismiss: DSBanner.Dismiss(
        identifier: "origin-error-dismiss",
        accessibilityLabel: "Dismiss this address error"
      ) { model.clearOriginError() }
    )
    .dsBannerTransition(reduceMotion: reduceMotion)
  }
}
extension View {
  // Shared bilingual prompt for refused standalone-involved switches and forgotten-host deferrals.
  func hostSwitchRefusalAlert(_ model: AppModel) -> some View {
    alert(
      "Switch not completed",
      isPresented: Binding(
        get: { model.hostSwitchNotice != nil },
        set: { presented in if !presented { model.hostSwitchNotice = nil } })
    ) {
      Button("OK", role: .cancel) { model.hostSwitchNotice = nil }
    } message: {
      Text(model.hostSwitchNotice ?? "")
    }
  }
}

private struct StatusSheet: View {
  let chrome: Chrome
  @Environment(AppModel.self) private var model
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    let presentation = LinkPresentation(model.store)
    VStack(alignment: .leading, spacing: DS.Space.xl) {
      VStack(alignment: .leading, spacing: DS.Space.m) {
        DSStatusDot(role: presentation.role, label: presentation.label, showsLabel: false, isSyncing: model.store.aligning)
          .accessibilityHidden(true)
        VStack(alignment: .leading, spacing: DS.Space.s) {
          Text(presentation.label).font(DS.Typography.l1Title).foregroundStyle(presentation.role.textColor).dsMultiline()
            .accessibilityLabel(presentation.label).accessibilityIdentifier("status-title")
          if model.store.paired, let device = model.store.deviceID, !device.isEmpty {
            Text(device).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.secondaryLabel).textSelection(.enabled)
              .dsMultiline().accessibilityLabel(String(localized: "This phone is paired as device \(device)"))
              .accessibilityIdentifier("status-device")
          }
        }
      }
      if model.store.aligning {
        Text("Events that arrived while the socket was down are not replayed.").font(DS.Typography.l3)
          .foregroundStyle(DSColor.secondaryLabel).dsMultiline().accessibilityIdentifier("status-resync")
      }
      VStack(spacing: DS.Space.s) {
        DSActionButton(title: "Pairing & devices", role: .primary, icon: .scanQrCode, isTrackWide: true) {
          handOff { chrome.showingPairing = true }
        }
        DSActionButton(title: "Connection & diagnostics", role: .secondary, icon: .server, isTrackWide: true) {
          handOff { chrome.showingOrigin = true }
        }
      }
    }
    .dsLeading().dsControlTrack().padding(.top, DS.Space.xl).padding(.bottom, DS.Space.l).dsCanvas()
    .presentationDetents(widthClass == .compact ? [.height(320)] : [.medium]).presentationDragIndicator(.visible)
  }
  private func handOff(_ next: @escaping () -> Void) {
    chrome.showingStatus = false
    Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(350))
      next()
    }
  }
}
@MainActor
struct LinkPresentation {
  let role: DSStatusRole
  let word: String
  let label: String
  init(_ store: SessionStore) {
    switch store.link {
    case .live(true): role = .ok
    case .live(false): role = .warning
    case .connecting: role = .accent
    case .retrying: role = .warning
    case .failed: role = .danger
    case .idle, .closed: role = .neutral
    }
    word = NSLocalizedString(store.link.word, comment: "")
    label = String(
      format: NSLocalizedString("%@ · %@", comment: ""),
      word,
      store.paired ? String(localized: "paired") : String(localized: "unpaired"))
  }
}
struct OriginView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  @Environment(\.dismiss) private var dismiss
  @Environment(\.widthClass) private var widthClass
  @State private var showingPairing = false
  @State private var showingLog = false
  @State private var route: RouteDiagnostics?
  @State private var routeError = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    @Bindable var model = model
    DSSheetScaffold(title: "Connection & diagnostics") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.xl) {
          if model.activeHost?.hasRelayBindingMetadata == true {
            standaloneOriginGroup
          } else {
            VStack(alignment: .leading, spacing: DS.Space.s) {
              sectionLabel("origin")
              TextField("wss://<id>.dsh-market.com", text: $model.originDraft)
                .textInputAutocapitalization(.never).autocorrectionDisabled().font(.system(.footnote, design: .monospaced))
                .foregroundStyle(DSColor.onSurface).padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget)
                .dsContentSurface(DS.Radius.chip)
              Text("`/ios/v1` is appended by the client, so enter the origin only.").font(DS.Typography.l4)
                .foregroundStyle(DSColor.tertiaryLabel)
              customStunFields
            }
          }
          VStack(alignment: .leading, spacing: DS.Space.s) {
            sectionLabel("current")
            VStack(spacing: 0) {
              if model.activeHost?.hasRelayBindingMetadata == true {
                field("Configured relay", configuredRelaySummary)
                divider
              }
              field("Current transport", currentTransportSummary)
              divider
              routeRows
              if model.pairingFallbackOrigin != nil {
                field("dialling", model.store.diallingOrigin?.absoluteString ?? model.relayOrigin.absoluteString)
                divider
              }
              field("lan", model.lanOrigin?.absoluteString ?? String(localized: "none"))
              divider
              field("device", model.store.deviceID ?? String(localized: "not paired"))
              divider
              field("signing key", model.store.signerKind?.displayName ?? String(localized: "not created yet"))
              divider
              field("traffic", model.store.trafficSummary)
              divider
              pairingRow
            }
            .dsContentSurface(DS.Radius.card)
            if let line = model.pair.sentence(
              role: model.store.diallingRole,
              failure: model.store.linkFailure,
              live: model.store.link.isLive
            ) {
              DSBanner(
                kind: linkBannerKind,
                failure: linkFailureText(line),
                action: linkBannerAction
              )
              .dsBannerTransition(reduceMotion: reduceMotion)
            }
            if let note = model.pair.lanNote { DSDisclosure(summary: note.summary, detail: note.detail) }
            if model.activeHost?.hasRelayBindingMetadata == true {
              standaloneRecoveryGroup
            }
          }
          #if DEBUG
            VStack(alignment: .leading, spacing: DS.Space.s) {
              sectionLabel("diagnostics")
              Button {
                showingLog = true
              } label: {
                HStack(spacing: DS.Space.s) {
                  DSGlyph(.docMagnifyingGlass, size: DS.Metric.iconGlyph)
                  Text("Open the event log").font(DS.Typography.l2)
                  Spacer(minLength: DS.Space.s)
                  DSGlyph(.navArrowRight, size: 13)
                }
                .foregroundStyle(DSColor.accent).padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget)
                .contentShape(Rectangle())
              }
              .buttonStyle(.plain).dsContentSurface(DS.Radius.chip)
              .accessibilityHint(String(localized: "Frames, refusals and automation steps this app wrote"))
            }
          #endif
          if shouldShowApplyOriginButton {
            DSActionButton(
              title: applyOriginTitle,
              role: model.activeHost?.hasRelayBindingMetadata == true ? .secondary : .primary,
              icon: .refresh
            ) {
              Task {
                await model.applyOrigin()
                dismiss()
              }
            }
          }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
      .task(id: ObjectIdentifier(model.store)) {
        let store = model.store
        route = nil; routeError = false
        while !Task.isCancelled {
          let snapshot = await store.routeDiagnostics()
          guard !Task.isCancelled, store === model.store else { return }
          if route != snapshot { route = snapshot }
          do { try await Task.sleep(for: .seconds(2)) } catch { return }
        }
      }
      .sheet(isPresented: $showingPairing) { PairingView() }
      #if DEBUG
        .sheet(isPresented: $showingLog) { LogView() }
      #endif
    }
  }
  private func modeName(_ mode: RouteMode) -> String {
    switch mode {
    case .automatic: String(localized: "Automatic")
    case .directOnly: String(localized: "Direct only")
    case .lanOnly: String(localized: "LAN only")
    case .relayOnly: String(localized: "Relay only")
    case .currentOnly: String(localized: "Keep this address")
    }
  }

  @ViewBuilder private var routeRows: some View {
    if let route, model.store.paired {
      Menu {
        ForEach(RouteMode.allCases, id: \.rawValue) { option in
          Button {
            let store = model.store
            Task {
              let changed = await store.selectRouteMode(option)
              guard store === model.store else { return }
              routeError = !changed
              self.route = await store.routeDiagnostics()
            }
          } label: {
            if route.mode == option { Text(modeName(option)).bold().accessibilityAddTraits(.isSelected) }
            else { Text(modeName(option)) }
          }
          .disabled(route.tier == nil && option != .automatic)
        }
      } label: {
        HStack {
          Text("Route for this connection").foregroundStyle(DSColor.tertiaryLabel)
          Spacer()
          Text(modeName(route.mode)).foregroundStyle(DSColor.accent)
        }.font(DS.Typography.l3).padding(DS.Space.m)
      }
      if route.mode != .automatic {
        Text("Restricted modes never fall back to other routes. Choose Automatic to restore failover.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).padding(.horizontal, DS.Space.m)
      }
      if routeError {
        Text("No eligible address or a write is in progress. Try again or choose Automatic.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.danger).padding(DS.Space.m)
      }
      divider
      if let tier = route.tier, model.store.link.isLive {
        let name: String = switch route.carrier {
        case "quic": String(localized: "QUIC direct")
        case "webrtc": String(localized: "WebRTC direct")
        case "udp": String(localized: "UDP direct")
        case "tcp": String(localized: "TCP direct")
        case "region": String(localized: "Regional relay")
        default: tier == .relay ? String(localized: "Relay") : (tier == .lan ? String(localized: "Local network") : String(localized: "Direct via WSS"))
        }
        let protection = route.encrypted ? String(localized: "Encrypted session") : String(localized: "No session encryption")
        field("Active route", name + " · " + protection)
        divider
        if let ms = route.roundTripMs { field("Round trip", "\(ms) ms") }
        else { field("Connection setup", "\(route.handshakeMs) ms") }
        divider
        if let diag = route.directDiagnostic {
          field("Direct status", directStatusLabel(diag))
          divider
        }
        field("Direct addresses", String(route.directCandidates))
        divider
      }
    }
  }

  private func directStatusLabel(_ diagnostic: DirectDiagnostic) -> String {
    let text: String = switch diagnostic.code {
    case .udpActive: String(localized: "UDP active")
    case .probing: String(localized: "Probing direct paths")
    case .capabilityMissing: String(localized: "Host bridge lacks direct support")
    case .hostPolicyOff: String(localized: "Disabled by host")
    case .hostPolicyLanOnly: String(localized: "Host allows LAN only")
    case .backgroundPaused: String(localized: "Paused in background")
    case .lowPowerPaused: String(localized: "Paused in low-power mode")
    case .routeModeRestricted: String(localized: "Restricted by route policy")
    case .noSignalingPath: String(localized: "No reliable signaling path")
    case .noLanCandidate: String(localized: "No same-subnet host")
    case .noPublicIpv6: String(localized: "No public IPv6")
    case .stunDnsFailed: String(localized: "STUN lookup failed")
    case .stunTimeout: String(localized: "STUN timed out")
    case .stunUnroutable: String(localized: "Unroutable NAT address")
    case .symmetricNatBackoff: String(localized: "Symmetric NAT backoff")
    case .exchangeFailed: String(localized: "Address exchange failed")
    case .udpSendFailed: String(localized: "UDP send failed")
    case .probeTimeout: String(localized: "UDP probe timed out")
    case .authRejected: String(localized: "Direct auth rejected")
    case .mappingExpired: String(localized: "Direct mapping expired")
    case .udpCongested: String(localized: "UDP congested, using fallback")
    }
    let nat: String? = switch diagnostic.natBehavior {
    case .cone: String(localized: "Cone NAT")
    case .linearSymmetric: String(localized: "Linear symmetric NAT")
    case .randomSymmetric: String(localized: "Random symmetric NAT")
    case .unknown, .singleSample: nil
    }
    return nat.map { "\(text) · \($0)" } ?? text
  }

  private func linkFailureText(_ line: String) -> DSFailure {
    if model.store.linkFailure?.standaloneFailure != nil {
      return .relayDetail("Personal relay connection", line)
    }
    return DSFailure(
      text: line,
      raw: model.pair.diagnostic(
        role: model.store.diallingRole,
        failure: model.store.linkFailure,
        live: model.store.link.isLive))
  }
  private var applyOriginTitle: LocalizedStringKey {
    model.activeHost?.hasRelayBindingMetadata == true ? "Apply STUN and reconnect" : "Apply and reconnect"
  }
  private var shouldShowApplyOriginButton: Bool {
    guard model.activeHost?.hasRelayBindingMetadata == true else { return true }
    return model.activeHost?.standaloneGroup.isInvalid != true && model.store.link.isLive
  }
  private var linkNeedsPairing: Bool {
    model.store.diallingRole == .relay && model.store.linkFailure?.kind == .unauthorized
      && model.store.linkFailure?.standaloneFailure == nil
  }
  private var linkBannerAction: DSBanner.Action? {
    if model.store.linkFailure?.standaloneFailure != nil {
      return DSBanner.Action(title: "Scan a new code") { showingPairing = true }
    }
    return linkNeedsPairing ? DSBanner.Action(title: "Pair this phone") { showingPairing = true } : nil
  }
  private var customStunFields: some View {
    @Bindable var model = model
    return VStack(alignment: .leading, spacing: DS.Space.s) {
      Text("Custom STUN servers (optional)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      TextField("stun.example.com:3478", text: $model.customStunServersDraft)
        .textInputAutocapitalization(.never).autocorrectionDisabled().font(.system(.footnote, design: .monospaced))
        .foregroundStyle(DSColor.onSurface).padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget)
        .dsContentSurface(DS.Radius.chip)
      Text("Comma-separated host:port list tried before public defaults. Leave blank for automatic defaults.")
        .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
    }
  }
  private var standaloneOriginGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionLabel("Configured relay")
      VStack(spacing: 0) {
        field("Provider", model.activeHost?.relayProvider == StandaloneRelay.provider
          ? String(localized: "Personal relay") : String(localized: "Unknown"))
        if let binding = model.activeHost?.standaloneBinding {
          divider
          field("Relay address", binding.publicOrigin)
          divider
          field("Route ID", binding.routeId)
          divider
          field("TLS trust", binding.pin == nil
            ? String(localized: "System certificate trust")
            : String(localized: "Pinned IP certificate key"))
          if let pin = binding.pin {
            divider
            field("Key fingerprint", pin)
          }
          if let lan = model.activeHost?.standaloneLANOrigin {
            divider
            field("LAN hint", lan.absoluteString)
          }
        }
      }
      .dsContentSurface(DS.Radius.card)
      if model.activeHost?.standaloneGroup.isInvalid == true {
        DSBanner(
          kind: .action,
          failure: DSFailure(
            title: "Personal relay binding incomplete",
            detail: "Saved fields are kept on this phone. Scan a fresh code from the host to restore this binding; no route or server identity is guessed."))
      } else {
        Text("Personal relay settings come from its pairing code. Scan a new code from that host to change its address, route, or certificate fingerprint. Manual URL edits never rebind or merge routes.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
      customStunFields
    }
  }
  private var configuredRelaySummary: String {
    if model.activeHost?.standaloneBinding != nil { return String(localized: "Personal relay") }
    if model.activeHost?.standaloneGroup.isInvalid == true {
      return String(localized: "Personal relay (binding incomplete)")
    }
    return model.relayOrigin.absoluteString
  }
  private var currentTransportSummary: String {
    guard model.store.link.isLive else { return String(localized: "Not connected") }
    guard let route else { return String(localized: "Reading…") }
    switch StandaloneRelay.transportDisplay(
      route: route,
      standaloneConfigured: model.activeHost?.standaloneBinding != nil) {
    case .udpDirect: return String(localized: "UDP direct")
    case .quicDirect: return String(localized: "QUIC direct")
    case .webRTCDirect: return String(localized: "WebRTC direct")
    case .tcpDirect: return String(localized: "TCP direct")
    case .localNetwork: return String(localized: "Local network")
    case .directWSS: return String(localized: "Direct via WSS")
    case .personalRelayWSS: return String(localized: "Personal relay WSS")
    case .officialRelay: return String(localized: "Relay")
    case .regionalRelay: return String(localized: "Regional relay")
    case .notConnected: return String(localized: "Not connected")
    }
  }
  private var standaloneRecoveryGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      if !model.store.link.isLive || model.activeHost?.standaloneGroup.isInvalid == true {
        if model.activeHost?.standaloneGroup.isInvalid != true {
          DSActionButton(title: "Reconnect", role: .primary, icon: .refresh, isTrackWide: true) {
            model.store.reconnect(reason: "connection & diagnostics")
          }
          .accessibilityIdentifier("standalone-reconnect")
        }
        DSActionButton(
          title: "Scan a new code",
          role: model.activeHost?.standaloneGroup.isInvalid == true ? .primary : .secondary,
          icon: .scanQrCode,
          isTrackWide: true
        ) {
          showingPairing = true
        }
        .accessibilityIdentifier("standalone-rescan")
        Text("Personal relay failures never switch to an official relay. Return to Settings or try Reconnect while the host's connector recovers.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
      } else {
        Text("Switching between direct paths and Personal relay WSS does not change which relay this host belongs to. If the personal relay is unreachable, use Reconnect or scan a new code; traffic never falls back to an official relay.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
      }
      Text("Direct discovery follows existing LAN / IPv6 / UDP policy and may query configured or public STUN servers, which can see network metadata only.")
        .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
    }
  }
  private var linkBannerKind: DSBanner.Kind {
    if model.store.diallingRole == .lan { return .notice }
    return linkNeedsPairing ? .action : .failure
  }
  private var pairingRow: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.m) {
      Text("pairing").font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.controlTrack(for: widthClass), alignment: .leading)
      Text(model.store.paired ? String(localized: "paired with this host") : String(localized: "not paired"))
        .font(DS.Typography.l3).foregroundStyle(DSColor.onSurface).dsLeading()
      Button(model.store.paired ? "Unpair" : "Pair") { showingPairing = true }
      .font(DS.Typography.l3.weight(.semibold)).foregroundStyle(DSColor.accent).buttonStyle(.plain)
      .accessibilityHint(
        model.store.paired
          ? String(localized: "Opens the pairing screen, where this phone can be unpaired")
          : String(localized: "Opens the pairing screen"))
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m)
  }
  private func sectionLabel(_ text: LocalizedStringKey) -> some View {
    Text(text).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
  }
  private func field(_ key: LocalizedStringKey, _ value: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.m) {
      Text(key).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.controlTrack(for: widthClass), alignment: .leading)
      Text(value).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface)
        .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 2).truncationMode(.middle).textSelection(.enabled).dsLeading()
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m)
  }
  private var divider: some View {
    Rectangle()
      .fill(DSColor.separator).frame(height: DS.Metric.hairline).padding(.leading, DS.Space.m)
  }
}
