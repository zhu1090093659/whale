import Iconoir
import RemoteKit
import SwiftUI
import UIKit
struct SessionListView: View {
  let openSession: (String) -> Void
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @ScaledMetric(relativeTo: .body) private var chromeGap: CGFloat = DS.Space.s
  @State private var chrome = Chrome()
  @State private var rosterMemo = RosterMemo()
  @State private var query = ""
  @State private var showingSearch = false
  @FocusState private var searchFocused: Bool
  @State private var runningOnly = false
  @State private var focusRowID: String?
  @State private var scope = RosterScope.stored()
  @State private var groupingOverride = RosterGrouping.debugOverride
  @State private var folds = RosterFoldState()
  @State private var editMode: EditMode = .inactive
  @State private var rosterAsked = false
  @State private var creatingSession: CreateSession?
  @State private var createdSessionID: String?
  @State private var renaming: RenameSession?
  @State private var archiving: ArchiveTarget?
  @State private var showingArchived = false
  @State private var menuNotice: AppNotice?
  @State private var showingInbox = false
  @State private var pendingInboxItem: PendingInbox.Item?
  @State private var showingHostSwitcher = false
  @State private var pickedHost: HostPick?
  @State private var switchingHost: HostPick?
  @State private var failedHostSwitch: HostPick?
  @State private var switchedNotice: HostSwitch?
  private struct ArchiveTarget: Identifiable {
    let id: String
    let name: String
    let isRunning: Bool
    let descendants: Set<String>
    let store: SessionStore
  }
  @AppStorage("WhaleManualRosterOrder") private var manualOrderRaw = ""
  var body: some View {
    let run = model.sessionRun
    let all = rosterSessions(run)
    let visible = all.filter { $0.archived != true && (!filters.hideSubagent || !$0.isSubagent) }
    let inbox = RosterInbox.read(model: model, sessions: all, run: run)
    let memo = rosterMemo.resolve(sessions: all, query: rosterQuery, run: run, inbox: inbox)
    let sections = memo.sections
    let flat = memo.flat
    let positions = memo.positions
    let displayed = memo.displayed
    let list = List {
      Section {
        Color.clear.frame(height: 0).listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
          .accessibilityHidden(true)
        if let phase = hostSwitchPhase {
          HostSwitchBanner(phase: phase, retry: { retryHostSwitch(phase) }) { failedHostSwitch = nil }
          .dsBannerTransition(reduceMotion: reduceMotion).listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
          .listRowSeparator(.hidden)
        } else if !visible.isEmpty, let failure = gatewayFailure {
          DSBanner(
            kind: .action, failure: DSFailure(text: failure.sentence, raw: failure.summary),
            action: DSBanner.Action(title: "Reconnect now") { model.store.reconnect() }
          )
          .dsBannerTransition(reduceMotion: reduceMotion).listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
          .listRowSeparator(.hidden)
        }
        if model.store.credential != .absent,
           model.store.errorMessage != nil || model.originError != nil {
          ChromeBanners()
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        } else if model.store.credential == .absent, let originError = model.originError {
          OriginErrorBanner(text: originError)
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
        if let menuNotice {
          noticeStrip(menuNotice, dismissIdentifier: "menu-notice-dismiss") { self.menuNotice = nil }
        }
        if let notice = model.deepLinkNotice {
          noticeStrip(notice, dismissIdentifier: "deep-link-notice-dismiss") { model.deepLinkNotice = nil }
          .accessibilityIdentifier("deep-link-notice")
        }
        if model.store.credential == .absent {
          PairPromptRow()
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
        if showingSearch {
          searchRow
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        } else if RosterRender.showsControls(rowCount: all.count, link: model.store.link) || !model.hosts.isEmpty
        {
          RosterControls(
            count: Roster.topLevelRowCount(sections),
            total: Roster.topLevelSessionCount(visible),
            runningCount: visible.filter { run.isRunning($0.id) }.count,
            runningOnly: runningChip,
            grouping: groupingSelection,
            ordering: orderingSelection,
            filters: filtersSelection,
            editMode: $editMode,
            canReorder: canReorder,
            menuValue: menuValue,
            onSearch: {
              showingSearch = true
              searchFocused = true
            },
            onShowArchived: { showingArchived = true },
            onShowHosts: {
              pickedHost = nil
              showingHostSwitcher = true
            }
          )
          .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
        if !inbox.isEmpty {
          attentionBand(inbox)
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
      }
      switch RosterRender.body(
        rowCount: flat.count,
        sessionsEmpty: visible.isEmpty,
        link: model.store.link,
        rosterAsked: rosterAsked
      ) {
      case .rows:
        ForEach(sections) { section in
          let open = isSectionOpen(section)
          let parents = open ? parentRowIDs(in: section) : []
          let shown = open ? visibleRows(in: section, parentIDs: parents) : []
          Section {
            ForEach(shown) { row in
              HStack(spacing: 0) {
                if parents.contains(row.id) { treeFoldControl(row, in: section, parentIDs: parents) }
                Button {
                  focusRowID = nil
                  openSession(row.id)
                } label: { SessionRow(row: row) }
                .buttonStyle(.plain).accessibilityIdentifier("roster-row-" + row.id)
                .contextMenu { rowMenu(row) }
              }
              .listRowInsets(EdgeInsets()).listRowBackground(DSColor.surface1)
              .onAppear {
                guard let index = positions[row.id] else { return }
                Task { await model.store.pageTitles(displayed, appearedAt: index) }
              }
            }
            .onMove(perform: moveRows)
          } header: {
            if grouping != .single, let title = section.header.title {
              RosterGroupHeader(
                title: title,
                count: section.rows.count,
                isOpen: isSectionOpen(section),
                canToggle: !foldOverride,
                identifier: "roster-group-\(section.id)",
                toggle: { toggleSection(section) }
              )
              .listRowInsets(EdgeInsets(top: DS.Space.xs, leading: 0, bottom: DS.Space.xs, trailing: 0))
            }
          }
        }
      case .empty(let reason):
        if model.store.credential != .absent {
          Section {
            emptyState(reason)
              .listRowInsets(EdgeInsets()).listRowBackground(DSColor.surface1).listRowSeparator(.hidden)
          }
        }
      }
    }
    return screens(list)
    .listStyle(.insetGrouped).contentMargins(.top, 0, for: .scrollContent).listSectionSpacing(.custom(chromeGap))
    .environment(\.defaultMinListRowHeight, 0).contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent)
    .listRowSeparatorTint(DSColor.separator).scrollContentBackground(.hidden).environment(\.editMode, $editMode)
    .dshChrome(chrome: chrome).dsRootBar("Sessions", identifier: "root-title-sessions")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        BarCluster(model: model, chrome: chrome) {
          if model.store.hostCapabilities.contains(ProtocolV1.agentsCapability) {
            DSIconButton(icon: .plus, accessibilityLabel: "New session", slot: DS.Metric.barGlyphSlot) {
              creatingSession = CreateSession()
            }
            .disabled(createBlockedReason != nil)
            .accessibilityHint(
              createBlockedReason ?? String(localized: "Picks a workspace and a preset, then creates the session"))
            .accessibilityIdentifier("roster-create-session")
          }
        }
      }
    }
    .onChange(of: model.pendingCreateSeed) { _, _ in openLinkedCreateSheet() }
    .onChange(of: model.runningRequest) { _, _ in openRunningList() }
    .onChange(of: model.lastHostSwitch) { _, next in takeHostSwitch(next) }
    .task(id: switchedNotice?.id) {
      guard switchedNotice != nil else { return }
      try? await Task.sleep(for: .seconds(4))
      guard !Task.isCancelled else { return }
      withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { switchedNotice = nil }
    }
    .onAppear {
      openRunningList()
      openLinkedCreateSheet()
      takeHostSwitch(model.lastHostSwitch)
    }
    .refreshable {
      guard model.store.credential != .absent else { return }
      if !model.store.link.isLive {
        model.store.reconnect()
        try? await Task.sleep(for: .seconds(2))
      }
      await model.store.refreshSessions()
      await model.store.refreshWorkspaces()
      await pageFirstTitles()
    }
    .task {
      await loadRoster()
      #if DEBUG
        applySearchHook()
      #endif
    }
    .onChange(of: model.store.link.isLive) { _, live in
      guard live else {
        rosterAsked = false
        return
      }
      withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { failedHostSwitch = nil }
      Task { await loadRoster() }
    }
    .onChange(of: model.store.paired) { _, isPaired in
      guard isPaired else {
        rosterAsked = false
        return
      }
      Task { await loadRoster() }
    }
    .onChange(of: grouping) { _, _ in leaveReorderingIfItCannotMove() }
    .onChange(of: ordering) { _, _ in leaveReorderingIfItCannotMove() }
  }
  private func screens<Content: View>(_ content: Content) -> some View {
    content
      .sheet(item: $creatingSession, onDismiss: openCreatedSession) { _ in
        CreateSessionSheet { sessionID in
          createdSessionID = sessionID
          creatingSession = nil
        }
      }
      .sheet(item: $renaming) { target in
        RenameSessionSheet(target: target)
      }
      .sheet(item: $archiving) { target in
        ArchiveSessionSheet(name: target.name, isRunning: target.isRunning, count: target.descendants.count) { include in
          archive(target, includeChildren: include)
        }
        .presentationDetents([.medium, .large])
      }
      .sheet(isPresented: $showingArchived) { ArchivedSessionsSheet(store: model.store) }
      .sheet(isPresented: $showingInbox, onDismiss: landPendingInboxItem) {
        PendingInboxSheet { item in
          pendingInboxItem = item
          showingInbox = false
        }
      }
      .sheet(isPresented: $showingHostSwitcher, onDismiss: switchToPickedHost) {
        HostSwitcherSheet { host in
          pickedHost = HostPick(id: host.id, alias: model.hostDisplayName(host))
          showingHostSwitcher = false
        }
      }
  }
  private var hostSwitchPhase: HostSwitchPhase? {
    if let failedHostSwitch, !model.store.link.isLive { return .unreachable(failedHostSwitch) }
    if let switchingHost { return .switching(switchingHost) }
    if let switchedNotice { return .switched(from: switchedNotice.from, to: switchedNotice.to) }
    return nil
  }
  private func switchToPickedHost() {
    guard let target = pickedHost else { return }
    pickedHost = nil
    performHostSwitch(to: target)
  }
  private func performHostSwitch(to target: HostPick) {
    guard target.id != model.activeHost?.id else { return }
    failedHostSwitch = nil
    switchedNotice = nil
    withAnimation(DS.Motion.enter(reduceMotion: reduceMotion)) { switchingHost = target }
    Task { @MainActor in
      let switched = await model.switchHost(to: target.id)
      guard switched, model.activeHost?.id == target.id else {
        // Refused (e.g. unconfirmed business writes): clear switching badge immediately and never
        // run settle on the old store that is still live.
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) {
          switchingHost = nil
        }
        failedHostSwitch = nil
        return
      }
      let store = model.store
      let deadline = Date().addingTimeInterval(10)
      while !Task.isCancelled {
        if model.activeHost?.id != target.id {
          if switchingHost?.id == target.id { switchingHost = nil }
          return
        }
        if model.store !== store { return }
        if store.link.isLive {
          guard model.activeHost?.id == target.id else { return }
          settle(target, reached: true)
          return
        }
        if Self.hostRefused(store.link) || Date() >= deadline {
          settle(target, reached: false)
          return
        }
        try? await Task.sleep(for: .milliseconds(150))
      }
    }
  }
  private static func hostRefused(_ link: LinkState) -> Bool {
    switch link {
    case .failed: return true
    case .retrying(let attempt, _, _): return attempt >= 2
    default: return false
    }
  }
  private func settle(_ target: HostPick, reached: Bool) {
    guard switchingHost?.id == target.id else { return }
    withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) {
      switchingHost = nil
      guard !reached else { return }
      failedHostSwitch = target
      switchedNotice = nil
    }
  }
  private func retryHostSwitch(_ phase: HostSwitchPhase) {
    guard case .unreachable(let target) = phase else { return }
    guard target.id != model.activeHost?.id else {
      model.store.reconnect()
      return
    }
    performHostSwitch(to: target)
  }
  private func takeHostSwitch(_ next: HostSwitch?) {
    guard let next else { return }
    model.lastHostSwitch = nil
    withAnimation(DS.Motion.enter(reduceMotion: reduceMotion)) { switchedNotice = next }
  }
  private func openCreatedSession() {
    guard let sessionID = createdSessionID else { return }
    createdSessionID = nil
    openSession(sessionID)
  }
  private func landPendingInboxItem() {
    guard let item = pendingInboxItem else { return }
    pendingInboxItem = nil
    if item.kind == .question { model.pendingAnswerKey = item.key }
    openSession(item.sessionID)
  }
  private func openLinkedCreateSheet() {
    guard model.pendingCreateSeed != nil else { return }
    if creatingSession != nil {
      model.pendingCreateSeed = nil
      return
    }
    guard createBlockedReason == nil else { return }
    model.pendingCreateSeed = nil
    creatingSession = CreateSession()
  }
  private func openRunningList() {
    guard let request = model.runningRequest else { return }
    model.runningRequest = nil
    runningOnly = true
    focusRowID = request.focus
  }
  private var createBlockedReason: String? {
    if !model.store.link.isLive {
      return String(
        localized:
          "The link is \(NSLocalizedString(model.store.link.word, comment: "")), so there is no host to create a session on."
      )
    }
    if !model.store.paired {
      return String(localized: "This phone is on the host and not paired to it, so a session created here would be refused. Pair from the status mark in the bar; this button comes back with the pairing.")
    }
    return nil
  }
  @ViewBuilder
  private func rowMenu(_ row: RosterRow) -> some View {
    let items = RosterRowMenu.items(
      capabilities: model.store.hostCapabilities,
      pinnedSessionIDs: model.store.workspaces?.pinnedSessionIDs,
      sessionID: row.id,
      isRunning: row.isRunning
    )
    ForEach(items) { item in
      Button {
        perform(item.action, on: row)
      } label: {
        Label { Text(item.title) } icon: { DSGlyph(glyph(for: item.action), size: 15) }
      }
      .accessibilityIdentifier("roster-menu-" + item.action.rawValue)
    }
  }
  private func glyph(for action: RosterRowAction) -> Iconoir {
    switch action {
    case .pin, .unpin: return .pin
    case .rename: return .editPencil
    case .fork: return .gitFork
    case .archive: return .archive
    case .copySessionID: return .copy
    }
  }
  private func perform(_ action: RosterRowAction, on row: RosterRow) {
    menuNotice = nil
    switch action {
    case .pin:
      Task { await reportMenu(await model.store.pinSession(row.id)) }
    case .unpin:
      Task { await reportMenu(await model.store.unpinSession(row.id)) }
    case .rename: renaming = RenameSession(id: row.id, current: model.store.titles[row.id] ?? "")
    case .fork:
      Task { await fork(row) }
    case .archive:
      let children: [String] = model.store.rosterIsCached ? [] : Roster.subagentDescendants(model.store.sessions, of: row.id)
      archiving = ArchiveTarget(id: row.id, name: row.label, isRunning: row.isRunning,
                                descendants: Set(children), store: model.store)
    case .copySessionID:
      UIPasteboard.general.string = row.id
      BoardHaptics.notify(succeeded: true)
      menuNotice = AppNotice(kind: .notice, failure: DSFailure(title: "Session ID copied"))
    }
  }
  private func reportMenu(_ outcome: SessionAdminOutcome) {
    if let text = outcome.report { menuNotice = Self.refusal(text, raw: model.store.sessionAdminUnavailableDiagnostic) }
  }
  private func fork(_ row: RosterRow) async {
    let outcome = await model.store.forkSession(row.id, entry: .rosterRow)
    if let text = outcome.report {
      menuNotice = Self.refusal(text, raw: nil)
      return
    }
    guard let childID = outcome.thread?.id else { return }
    await model.store.refreshSessions()
    openSession(childID)
  }
  private func archive(_ target: ArchiveTarget, includeChildren: Bool) {
    archiving = nil
    Task {
      guard target.store === model.store else { return }
      let outcome = await target.store.archiveSession(target.id, stopActivity: target.isRunning,
        subagentIDs: includeChildren ? target.descendants : [])
      if target.store === model.store { reportMenu(outcome) }
    }
  }
  private static func refusal(_ text: String, raw: String?) -> AppNotice {
    AppNotice(kind: .failure, failure: DSFailure(text: text, raw: raw))
  }
  private func attentionBand(_ inbox: PendingInbox) -> some View {
    waitingFact(inbox)
      .frame(maxWidth: .infinity, minHeight: DS.Metric.tapTarget, alignment: .leading)
  }
  @ViewBuilder
  private func waitingFact(_ inbox: PendingInbox) -> some View {
    if !inbox.isEmpty {
      Button {
        showingInbox = true
      } label: {
        HStack(spacing: DS.Space.xs) {
          DSGlyph(.chatBubbleQuestion, size: 15).foregroundStyle(DSColor.accent).accessibilityHidden(true)
          Text("\(inbox.waitingCount) waiting on you").font(DS.Typography.l2).foregroundStyle(DSColor.accentText).lineLimit(1)
            .monospacedDigit()
          DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true)
        }
        .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
      }
      .buttonStyle(.plain)
      .accessibilityLabel(
        inbox.waitingCount == 1
          ? String(localized: "1 session waiting on you")
          : String(localized: "\(inbox.waitingCount) sessions waiting on you"))
      .accessibilityHint(String(localized: "Opens the questions and approvals waiting on you"))
      .accessibilityIdentifier("roster-waiting")
    }
  }
  private func noticeStrip(_ notice: AppNotice, dismissIdentifier: String, dismiss: @escaping () -> Void) -> some View {
    DSBanner(
      kind: notice.kind,
      failure: notice.failure,
      dismiss: DSBanner.Dismiss(identifier: dismissIdentifier, accessibilityLabel: "Dismiss this notice", perform: dismiss)
    )
    .dsBannerTransition(reduceMotion: reduceMotion).listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
    .listRowSeparator(.hidden)
  }
  private var rosterQuery: RosterQuery {
    RosterQuery(
      needle: query,
      runningOnly: runningOnly,
      filters: filters,
      grouping: grouping,
      ordering: ordering,
      manualOrder: manualOrder,
      names: model.store.titles,
      pinned: pinnedForThisPass,
      hostReach: ActivityDriver.shared.reach
    )
  }
  private var pinnedForThisPass: [String]? {
    let stored = model.store.workspaces?.pinnedSessionIDs
    guard let focusRowID else { return stored }
    return [focusRowID] + (stored ?? [])
  }
  private var manualOrder: [String] {
    manualOrderRaw.split(separator: "\n").map(String.init).filter { !$0.isEmpty }
  }
  private var grouping: RosterGrouping { groupingOverride ?? scope.grouping }
  private var ordering: RosterOrdering { scope.ordering }
  private var filters: RosterFilters { scope.filters }
  private var groupingSelection: Binding<RosterGrouping> {
    Binding(
      get: { grouping },
      set: { picked in
        groupingOverride = nil
        setScope { $0.grouping = picked }
      }
    )
  }
  private var orderingSelection: Binding<RosterOrdering> {
    Binding(get: { ordering }, set: { picked in setScope { $0.ordering = picked } })
  }
  private var filtersSelection: Binding<RosterFilters> {
    Binding(get: { filters }, set: { picked in setScope { $0.filters = picked } })
  }
  private var runningChip: Binding<Bool> {
    Binding(
      get: { runningOnly },
      set: { isOn in
        runningOnly = isOn
        if !isOn { focusRowID = nil }
      })
  }
  private func setScope(_ change: (inout RosterScope) -> Void) {
    var next = scope
    change(&next)
    guard next != scope else { return }
    scope = next
    focusRowID = nil
    next.save()
  }
  private func rosterSessions(_ run: SessionRun) -> [RemoteSession] {
    let store = model.store
    let waiting = Set(store.questions.map(\.sessionID)).union(store.pendingApprovalPrompts.map(\.sessionID))
    return Roster.displaySessions(store.sessions, workspaces: store.workspaces, names: store.titles,
                                  run: run, waiting: waiting, selectedID: store.selectedSessionID)
  }
  private var foldOverride: Bool { !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || runningOnly }
  private func isSectionOpen(_ section: RosterSection) -> Bool {
    grouping == .single || foldOverride || folds.isSectionOpen(section.id, grouping: grouping)
  }
  private func toggleSection(_ section: RosterSection) {
    withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { folds.toggleSection(section.id, grouping: grouping) }
  }
  private func rowKey(_ row: RosterRow, in section: RosterSection) -> String { "\(section.id)/\(row.id)" }
  private func parentRowIDs(in section: RosterSection) -> Set<String> {
    guard section.rows.count > 1 else { return [] }
    var parents: Set<String> = []
    parents.reserveCapacity(section.rows.count / 4)
    for index in 0..<(section.rows.count - 1) {
      if section.rows[index + 1].depth > section.rows[index].depth { parents.insert(section.rows[index].id) }
    }
    return parents
  }
  private func visibleRows(in section: RosterSection, parentIDs: Set<String>) -> [RosterRow] {
    guard !foldOverride else { return section.rows }
    var ancestors: [(depth: Int, folded: Bool)] = []
    var visible: [RosterRow] = []
    for row in section.rows {
      while let last = ancestors.last, row.depth <= last.depth { ancestors.removeLast() }
      if !ancestors.contains(where: \.folded) { visible.append(row) }
      if parentIDs.contains(row.id) {
        ancestors.append((row.depth, !folds.isRowOpen(rowKey(row, in: section), grouping: grouping)))
      }
    }
    return visible
  }
  @ViewBuilder
  private func treeFoldControl(_ row: RosterRow, in section: RosterSection, parentIDs: Set<String>) -> some View {
    if parentIDs.contains(row.id) {
      let isOpen = foldOverride || folds.isRowOpen(rowKey(row, in: section), grouping: grouping)
      Button {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) {
          folds.toggleRow(rowKey(row, in: section), grouping: grouping)
        }
      } label: {
        DSFoldChevron(isOpen: isOpen, tone: .tertiaryLabel)
          .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: isOpen)
          .frame(width: DS.Metric.statusSlot + DS.Space.s, height: DS.Metric.tapTarget).contentShape(Rectangle())
      }
      .buttonStyle(.plain).disabled(foldOverride).accessibilityLabel(String(localized: "\(row.label), subtree"))
      .accessibilityValue(isOpen ? String(localized: "expanded") : String(localized: "collapsed"))
      .accessibilityIdentifier("roster-subtree-\(row.id)")
    } else { Color.clear.frame(width: DS.Metric.statusSlot + DS.Space.s, height: 1).accessibilityHidden(true) }
  }
  private var canReorder: Bool { ordering == .manual && grouping == .single }
  private func moveRows(_ source: IndexSet, _ destination: Int) {
    guard canReorder else { return }
    let run = model.sessionRun
    let sessions = rosterSessions(run)
    let sections = Roster.sections(sessions, query: rosterQuery, run: run)
    let displayed = sections.flatMap { section -> [RosterRow] in
      guard isSectionOpen(section) else { return [] }
      return visibleRows(in: section, parentIDs: parentRowIDs(in: section))
    }.map(\.id)
    let moved = Roster.moved(displayed, fromOffsets: source, toOffset: destination)
    let whole = Roster.ordered(model.store.sessions, ordering: .manual, manualOrder: manualOrder).map(\.id)
    manualOrderRaw = Roster.spliced(whole, visible: moved).joined(separator: "\n")
  }
  private func leaveReorderingIfItCannotMove() {
    if !canReorder { editMode = .inactive }
  }
  private func loadRoster() async {
    guard model.store.link.isLive else { return }
    await model.store.refreshSessions()
    await model.store.loadWorkspaces()
    if model.store.errorMessage == nil { rosterAsked = true }
    await pageFirstTitles()
    openLinkedCreateSheet()
  }
  #if DEBUG
    private func applySearchHook() {
      guard let value = UserDefaults.standard.string(forKey: "WhaleSearch"),
            !value.isEmpty else { return }
      if value != "1" { query = value }
      showingSearch = true
    }
  #endif
  @ViewBuilder private var searchRow: some View {
    HStack(spacing: DS.Space.s) {
      HStack(spacing: DS.Space.s) {
        DSGlyph(.search, size: 13).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
        TextField("Search sessions", text: $query)
          .textFieldStyle(.plain).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).focused($searchFocused)
          .submitLabel(.search).autocorrectionDisabled().textInputAutocapitalization(.never)
          .accessibilityLabel(String(localized: "Search sessions"))
      }
      .padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget).dsContentSurface(DS.Radius.chip)
      Button("Cancel") {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) {
          query = ""
          searchFocused = false
          showingSearch = false
        }
      }
      .font(DS.Typography.l2).foregroundStyle(DSColor.accent).buttonStyle(.plain).frame(minHeight: DS.Metric.tapTarget)
      .accessibilityHint(String(localized: "Clears the search and closes the field"))
    }
    .onAppear {
      Task { @MainActor in
        try? await Task.sleep(for: .milliseconds(150))
        searchFocused = true
      }
    }
  }
  private func pageFirstTitles() async {
    let run = model.sessionRun
    let displayed = Roster.sections(rosterSessions(run), query: rosterQuery, run: run)
      .flatMap(\.rows).map(\.id)
    guard !displayed.isEmpty else { return }
    await model.store.pageTitles(displayed, appearedAt: 0)
  }
  private var menuValue: String {
    var parts = [
      String(format: NSLocalizedString("grouping: %@", comment: ""), grouping.title),
      String(format: NSLocalizedString("sorting: %@", comment: ""), ordering.title),
    ]
    let hidden = activeFilterNames
    parts.append(
      hidden.isEmpty
        ? String(localized: "no filters")
        : String(format: NSLocalizedString("hiding %@", comment: ""), hidden.joined(separator: ", ")))
    return parts.joined(separator: ", ")
  }
  private var activeFilterNames: [String] {
    var names: [String] = []
    if filters.hideBlank { names.append(String(localized: "blank sessions")) }
    if filters.hideSubagent { names.append(String(localized: "subagent sessions")) }
    return names
  }
  private var gatewayFailure: LinkFailure? {
    guard model.store.credential == .present, let failure = model.store.linkFailure, failure.gatewayStatus != nil else { return nil }
    switch model.store.link {
    case .failed: return failure
    case .retrying(let attempt, _, _) where attempt >= 3: return failure
    default: return nil
    }
  }
  @ViewBuilder private func emptyState(_ reason: RosterRender.Empty) -> some View {
    switch reason {
    case .notConnected:
      DSEmptyState(
        icon: .flash,
        title: String(localized: "Not connected"),
        detail: gatewayFailure?.sentence ?? String(localized:
          "Link is \(NSLocalizedString(model.store.link.word, comment: "")). The host must be running with the remote bridge loaded before it can list anything.")
      ) {
        DSActionButton(title: "Reconnect now", role: .primary, icon: .refresh) { model.store.reconnect() }
      }
    case .listing:
      DSEmptyState(
        icon: .refresh,
        title: "Listing sessions",
        detail: "The host is connected, and its session roster has not come back yet."
      )
    case .noSessions:
      DSEmptyState(
        icon: .archive,
        title: "No sessions on the host",
        detail: "The host answered, and its session roster is empty. Start a session on the Mac and pull to refresh."
      )
    case .noMatches:
      DSEmptyState(icon: .filterList, title: String(localized: "No matching sessions"), detail: filteredDetail) {
        DSActionButton(title: "Clear search and filters", role: .primary, icon: .xmarkCircle) {
          withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) {
            query = ""
            runningOnly = false
            focusRowID = nil
            setScope { $0.filters = RosterFilters(hideSubagent: true) }
            searchFocused = false
            showingSearch = false
          }
        }
      }
    }
  }
  private var filteredDetail: String {
    let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
    var causes: [String] = []
    if !needle.isEmpty { causes.append(String(format: NSLocalizedString("the search for “%@”", comment: ""), needle)) }
    if runningOnly { causes.append(String(localized: "the running-only filter")) }
    if !activeFilterNames.isEmpty { causes.append(String(localized: "the roster filters")) }
    return String(
      format: NSLocalizedString("%1$lld sessions are on the host; none match %2$@.", comment: ""),
      model.store.sessions.count,
      listPhrase(causes))
  }
  private func listPhrase(_ parts: [String]) -> String {
    switch parts.count {
    case 0: return String(localized: "the current filter")
    case 1: return parts[0]
    default:
      return String(
        format: NSLocalizedString("%1$@ and %2$@", comment: ""),
        parts.dropLast().joined(separator: ", "),
        parts.last ?? "")
    }
  }
}
private struct PairPromptRow: View {
  @Environment(Chrome.self) private var chrome
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    Button {
      chrome.showingPairing = true
    } label: {
      HStack(spacing: DS.Space.s) {
        DSGlyph(.scanQrCode, size: 17).accessibilityHidden(true)
        Text("This phone is not paired — pair it to control the host").font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
          .dsMultiline().dsLeading()
        Text("Pair").font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.accentText)
      }
      .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.s).frame(minHeight: DS.Metric.tapTarget)
      .background(DSColor.accentField, in: RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous))
      .overlay {
        RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous)
          .strokeBorder(DSColor.tintBorder, lineWidth: DS.Metric.hairline)
      }
      .contentShape(Rectangle())
    }
    .buttonStyle(.plain).animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: chrome.showingPairing)
    .accessibilityLabel(String(localized: "This phone is not paired. Pair it to control the host."))
    .accessibilityHint(String(localized: "Opens the pairing screen"))
  }
}
private struct ArchiveSessionSheet: View {
  let name: String
  let isRunning: Bool
  let count: Int
  let confirm: (Bool) -> Void
  @State private var includeChildren = true
  var body: some View {
    DSSheetScaffold(title: "Archive this session?") {
      Form {
        Text(RosterRowMenu.archiveMessage(isRunning: isRunning, name: name))
        if count > 0 {
          Toggle("Also archive subagent runs (\(count))", isOn: $includeChildren).tint(DSColor.accent)
            .accessibilityIdentifier("archive-subagents")
        }
        Button("Archive", role: .destructive) { confirm(includeChildren) }
      }
      .scrollContentBackground(.hidden).dsCanvas()
    }
  }
}

private struct ArchivedSessionsSheet: View {
  let store: SessionStore
  @State private var restoring: String?
  @State private var error: String?
  private var ids: [String] {
    let archived = store.sessions.filter { $0.archived == true }.map(\.id)
    let children = Set(store.sessions.filter(\.isSubagent).map(\.id))
    var seen = Set<String>()
    return (archived + (store.workspaces?.archivedSessionIDs ?? [])).filter { !children.contains($0) && seen.insert($0).inserted }
  }
  var body: some View {
    DSSheetScaffold(title: "Archived sessions") {
      List {
        if let error { Text(error).foregroundStyle(DSColor.danger) }
        if ids.isEmpty { Text("No archived sessions").foregroundStyle(DSColor.secondaryLabel) }
        ForEach(ids, id: \.self) { id in
          let session = store.sessions.first { $0.id == id }
          let label = session.map { Roster.label(for: $0, names: store.titles) } ?? store.titles[id] ?? id
          HStack {
            Text(label).lineLimit(2)
            Spacer()
            Button("Restore") {
              restoring = id
              Task {
                let result = await store.unarchiveSession(id)
                error = result.report
                restoring = nil
              }
            }
            .disabled(restoring != nil || !store.link.isLive)
          }
        }
      }
      .scrollContentBackground(.hidden).dsCanvas()
      .task { await store.loadWorkspaces() }
    }
  }
}

private struct RosterControls: View {
  let count: Int
  let total: Int
  let runningCount: Int
  @Binding var runningOnly: Bool
  @Binding var grouping: RosterGrouping
  @Binding var ordering: RosterOrdering
  @Binding var filters: RosterFilters
  @Binding var editMode: EditMode
  let canReorder: Bool
  let menuValue: String
  let onSearch: () -> Void
  let onShowArchived: () -> Void
  let onShowHosts: () -> Void
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      HStack(spacing: DS.Space.s) {
        hostChip
        countLabel
      }
      if dynamicTypeSize.isAccessibilitySize, runningCount > 0 {
        VStack(alignment: .leading, spacing: DS.Space.xxs) {
          HStack(spacing: DS.Space.s) {
            RunningFilterChip(isOn: $runningOnly)
            Spacer(minLength: DS.Space.s)
            iconPair
          }
          runningCountLabel
        }
      } else {
        HStack(spacing: DS.Space.s) {
          RunningFilterChip(isOn: $runningOnly)
          runningCountLabel
          Spacer(minLength: DS.Space.s)
          iconPair
        }
      }
    }
  }
  @ViewBuilder private var hostChip: some View {
    if !model.hosts.isEmpty { HostChip(model: model, action: onShowHosts) }
  }
  private var iconPair: some View {
    HStack(spacing: 0) {
      searchButton
      menu
    }
  }
  private var searchButton: some View {
    DSIconButton(icon: .search, accessibilityLabel: "Search", tint: DSColor.accent, slot: DS.Metric.barGlyphSlot) { onSearch() }
    .accessibilityHint(String(localized: "Opens the search field"))
  }
  private var countLabel: some View {
    Text(countText).font(DS.Typography.l2.monospacedDigit()).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      .contentTransition(reduceMotion ? .opacity : .numericText())
      .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: count).layoutPriority(1)
  }
  @ViewBuilder private var runningCountLabel: some View {
    if runningCount > 0 {
      Text("\(runningCount) running").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).monospacedDigit()
        .lineLimit(1)
        .accessibilityLabel(
          runningCount == 1
            ? String(localized: "1 session running")
            : String(localized: "\(runningCount) sessions running"))
        .accessibilityIdentifier("roster-running-count")
    }
  }
  private var menu: some View {
    RosterMenu(
      grouping: $grouping,
      ordering: $ordering,
      filters: $filters,
      editMode: $editMode,
      canReorder: canReorder,
      value: menuValue,
      onShowArchived: onShowArchived
    )
  }
  private var countText: String {
    if count == total {
      return total == 1
        ? String(localized: "\(count) session")
        : String(localized: "\(count) sessions")
    }
    return total == 1
      ? String(localized: "\(count) of \(total) session")
      : String(localized: "\(count) of \(total) sessions")
  }
}
private struct RosterMenu: View {
  @Binding var grouping: RosterGrouping
  @Binding var ordering: RosterOrdering
  @Binding var filters: RosterFilters
  @Binding var editMode: EditMode
  let canReorder: Bool
  let value: String
  let onShowArchived: () -> Void
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    Menu {
      Picker("Group", selection: $grouping) {
        ForEach(RosterGrouping.allCases, id: \.self) { option in
          Text(option.title).tag(option)
        }
      }
      Picker("Sort", selection: $ordering) {
        ForEach(RosterOrdering.allCases, id: \.self) { option in
          Text(option.title).tag(option)
        }
      }
      if canReorder {
        Button(editMode.isEditing ? "Done reordering" : "Reorder sessions") {
          withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) {
            editMode = editMode.isEditing ? .inactive : .active
          }
        }
      }
      Button("Archived sessions", action: onShowArchived)
      Section("Filter") {
        Toggle("Hide blank sessions", isOn: $filters.hideBlank)
        Toggle("Hide subagent sessions", isOn: $filters.hideSubagent)
      }
    } label: {
      DSGlyph(.settings, size: 15).foregroundStyle(DSColor.accent)
        .frame(width: DS.Metric.barGlyphSlot, height: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .accessibilityLabel(String(localized: "Roster options")).accessibilityValue(value).accessibilityIdentifier("roster-options")
  }
}
private struct RunningFilterChip: View {
  @Binding var isOn: Bool
  var body: some View {
    Button {
      isOn.toggle()
    } label: {
      DSBadge(text: "running only", role: isOn ? .accent : .neutral, icon: .filterList, isFilled: isOn).fixedSize()
      .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityLabel(String(localized: "Show only running sessions"))
    .accessibilityValue(isOn ? String(localized: "on") : String(localized: "off"))
    .accessibilityAddTraits(isOn ? [.isSelected] : [])
  }
}
@MainActor
private final class RosterMemo {
  struct Key: Equatable {
    let sessions: [RemoteSession]
    let query: RosterQuery
    let run: SessionRun
    let inbox: PendingInbox
  }
  struct Value {
    let sections: [RosterSection]
    let flat: [RosterRow]
    let positions: [String: Int]
    let displayed: [String]
  }
  private var lastKey: Key?
  private var lastValue: Value?
  func resolve(sessions: [RemoteSession], query: RosterQuery, run: SessionRun, inbox: PendingInbox) -> Value {
    let key = Key(sessions: sessions, query: query, run: run, inbox: inbox)
    if lastKey == key, let lastValue { return lastValue }
    let sections = Roster.sections(sessions, query: query, run: run, pending: inbox)
    let flat = sections.flatMap(\.rows)
    var positions: [String: Int] = [:]
    positions.reserveCapacity(flat.count)
    var displayed: [String] = []
    displayed.reserveCapacity(flat.count)
    for (index, row) in flat.enumerated() {
      positions[row.id] = index
      displayed.append(row.id)
    }
    let value = Value(sections: sections, flat: flat, positions: positions, displayed: displayed)
    lastKey = key
    lastValue = value
    return value
  }
}
@MainActor
private enum RosterInbox {
  static func read(model: AppModel, sessions: [RemoteSession], run: SessionRun) -> PendingInbox {
    PendingInbox.build(
      sessions: sessions,
      questions: model.store.questions,
      approvals: model.store.pendingApprovalPrompts,
      names: model.store.titles,
      run: run
    )
  }
}
private struct PendingInboxSheet: View {
  let open: (PendingInbox.Item) -> Void
  @Environment(AppModel.self) private var model
  var body: some View {
    let inbox = RosterInbox.read(model: model, sessions: model.store.sessions, run: model.sessionRun)
    DSSheetScaffold(title: "Waiting on you") {
      List {
        Section {
          if inbox.questions.isEmpty {
            emptyRow("No question is waiting", identifier: "pending-empty-questions")
          } else {
            ForEach(inbox.questions) { item in cardRow(item) }
          }
        } header: { DSListHeader("Questions") }
        Section {
          if inbox.approvals.isEmpty {
            emptyRow("No tool is waiting for approval", identifier: "pending-empty-approvals")
          } else {
            ForEach(inbox.approvals) { item in cardRow(item) }
          }
        } header: { DSListHeader("Approvals") }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden).dsCanvas().accessibilityIdentifier("pending-inbox")
    }
  }
  private func cardRow(_ item: PendingInbox.Item) -> some View {
    Button {
      open(item)
    } label: {
      DSListRow(
        icon: item.kind == .question ? .chatBubbleQuestion : .handBrake,
        title: item.headline,
        subtitle: subtitle(item)
      ) { DSListAccessory(kind: .disclosure) }
    }
    .buttonStyle(.plain).dsListRows().accessibilityIdentifier("pending-item-" + item.id)
    .accessibilityLabel(accessibilityText(item))
  }
  private func subtitle(_ item: PendingInbox.Item) -> String {
    [item.sessionLabel, item.detail].compactMap { $0 }.joined(separator: " · ")
  }
  private func accessibilityText(_ item: PendingInbox.Item) -> String {
    var parts = [
      item.headline,
      String(format: NSLocalizedString("in %@", comment: ""), item.sessionLabel),
    ]
    if let detail = item.detail { parts.append(detail) }
    parts.append(item.kind == .question
      ? String(localized: "question waiting on you")
      : String(localized: "approval waiting on you"))
    return parts.joined(separator: ", ")
  }
  private func emptyRow(_ title: LocalizedStringKey, identifier: String) -> some View {
    DSListRow(icon: .checkCircle, title: title)
      .dsListRows().accessibilityIdentifier(identifier)
  }
}
private struct SessionRow: View {
  let row: RosterRow
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    HStack(spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          if row.depth > 0 {
            DSGlyph(.cornerBottomRight, size: 13).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
              .dsOpticalMark(row.hasName ? .l1Title : .l1)
          }
          Text(primaryText).font(primaryFont).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.tail)
        }
        HStack(spacing: DS.Space.s) {
          if let updated = row.updatedDate {
            Text(DSRelativeTime.string(updated)).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
          }
          if row.waitingOnYou {
            HStack(spacing: DS.Space.xxs) {
              DSGlyph(.chatBubbleQuestion, size: 11).foregroundStyle(DSColor.accent).accessibilityHidden(true)
              Text("waiting on you").font(DS.Typography.l2).foregroundStyle(DSColor.accentText).lineLimit(1)
            }
          }
        }
      }
      .dsLeading()
      DSBadge(text: badgeText, role: badgeRole).fixedSize().opacity(row.runClaim == .idle ? 0 : 1)
        .scaleEffect(row.runClaim == .idle && !reduceMotion ? 0.9 : 1).accessibilityHidden(row.runClaim == .idle)
        .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: row.runClaim)
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true)
    }
    .padding(.leading, CGFloat(row.depth) * DS.Space.l).frame(minHeight: DS.Metric.rowMinHeight, alignment: .leading)
    .contentShape(Rectangle()).accessibilityElement(children: .combine).accessibilityLabel(accessibilityText)
  }
  private var primaryText: String { row.label }
  private var primaryFont: Font { row.hasName ? DS.Typography.l1Title : DS.Typography.l1 }
  private var badgeText: LocalizedStringKey {
    row.runClaim == .unreachable ? LocalizedStringKey(SessionPhaseWord.unreachable.word) : "running"
  }
  private var badgeRole: DSStatusRole { row.runClaim == .running ? .running : .neutral }
  private var accessibilityText: String {
    var parts = [primaryText]
    if let workspace = row.workspaceShort, row.hasName {
      parts.append(String(format: NSLocalizedString("in %@", comment: ""), workspace))
    }
    parts.append(String(format: NSLocalizedString("session %@", comment: ""), row.id))
    parts.append(row.runningWord.map { NSLocalizedString($0, comment: "") } ?? String(localized: "not running"))
    if row.waitingOnYou { parts.append(String(localized: "waiting on you")) }
    if let updated = row.updatedDate {
      parts.append(String(format: NSLocalizedString("updated %@", comment: ""), DSRelativeTime.string(updated)))
    }
    return parts.joined(separator: ", ")
  }
}
extension RosterGrouping {
  var title: String {
    switch self {
    case .single: return String(localized: "Single list")
    case .workspace: return String(localized: "By workspace")
    case .workspaceTree: return String(localized: "By workspace tree")
    }
  }
}
extension RosterOrdering {
  var title: String {
    switch self {
    case .recent: return String(localized: "Recently updated")
    case .manual: return String(localized: "Manual order")
    }
  }
}
