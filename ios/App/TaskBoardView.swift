import RemoteKit
import SwiftUI
struct TaskBoardView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  @ScaledMetric(relativeTo: .body) private var chromeGap: CGFloat = DS.Space.s
  @State private var chrome = Chrome()
  @State private var filter: BoardFilter = .all
  @AppStorage("WhaleBoardShowsSubtasks") private var showsSubtasks = true
  @State private var childCounts: [String: Int] = [:]
  @State private var cards: [BoardTask] = []
  @State private var items: [WorkItem] = []
  @State private var counts: [BoardFilter: Int] = [:]
  @State private var openIssue: String?
  @State private var openTask: BoardTarget? = BoardTarget.launchTarget
  @State private var newTaskParent: String?
  @State private var showingNewTask = false
  @State private var writingTasks: Set<String> = []
  private var board: BoardStore { model.board }
  var body: some View {
    Group {
      if widthClass == .compact {
        singleColumnBoard
      } else { boardLanes }
    }
    .navigationDestination(item: $openIssue) { issueID in
      TeamIssueDetailView(issueID: issueID, team: model.team)
    }
  }
  private var singleColumnBoard: some View {
    List {
      Section {
        if model.store.errorMessage != nil || model.originError != nil {
          ChromeBanners()
            .listRowInsets(EdgeInsets(top: 0, leading: DS.Metric.contentInset, bottom: 0, trailing: DS.Metric.contentInset))
            .listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
        chromeRow
          .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
        if let error = board.errorMessage {
          BoardFailureBanner(text: error) { board.clearError() }
            .listRowInsets(EdgeInsets(top: 0, leading: DS.Metric.contentInset, bottom: 0, trailing: DS.Metric.contentInset))
            .listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
      }
      Section {
        if items.isEmpty {
          emptyState
            .listRowBackground(DSColor.surface1).listRowSeparator(.hidden)
        } else {
          ForEach(items) { item in
            itemRow(item)
              .listRowInsets(
                EdgeInsets(
                  top: DS.Space.xs,
                  leading: DS.Metric.contentInset,
                  bottom: DS.Space.xs,
                  trailing: DS.Metric.contentInset
                )
              )
              .listRowBackground(Color.clear).listRowSeparator(.hidden)
          }
        }
      }
    }
    .listStyle(.plain).listSectionSpacing(.custom(chromeGap)).environment(\.defaultMinListRowHeight, 0)
    .scrollContentBackground(.hidden).contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent)
    .dshChrome(chrome: chrome).dsRootBar("Tasks", identifier: "root-title-tasks")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        BarCluster(model: model, chrome: chrome) {
          DSIconButton(icon: .plus, accessibilityLabel: "New task", slot: DS.Metric.barGlyphSlot) { beginNewTask(parent: nil) }
        }
      }
    }
    .refreshable { await reload() }
    .task { await reload() }
    .task(id: rebuildKey) { await rebuildAfterBurst() }
    .onChange(of: model.store.link.isLive) { _, live in
      guard live else { return }
      Task { await reload() }
    }
    .onChange(of: model.store.paired) { _, isPaired in
      guard isPaired else { return }
      Task { await reload() }
    }
    .sheet(item: $openTask) { target in
      TaskDetailView(taskID: target.id) { subtaskID in
        openTask = BoardTarget(id: subtaskID)
      }
      .presentationDetents([.large]).id(target.id)
    }
    .sheet(isPresented: $showingNewTask) { NewTaskSheet(parentID: newTaskParent) }
  }
  private var boardLanes: some View {
    VStack(spacing: 0) {
      if model.store.errorMessage != nil || model.originError != nil {
        ChromeBanners()
          .padding(.horizontal, DS.Metric.contentInset)
      }
      chromeRow
      if let error = board.errorMessage {
        BoardFailureBanner(text: error) { board.clearError() }
          .padding(.horizontal, DS.Metric.contentInset)
      }
      if items.isEmpty {
        emptyState
          .padding(.horizontal, DS.Metric.contentInset)
          .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
          .frame(maxWidth: .infinity, alignment: .center)
      } else {
        GeometryReader { proxy in
          let laneWidth = AdaptiveLayout.boardLaneWidth(available: proxy.size.width, for: widthClass, gap: DS.Space.s)
          ScrollView(.horizontal) {
            HStack(alignment: .top, spacing: DS.Space.s) {
              ForEach(BoardColumn.displayOrder, id: \.self) { column in
                lane(column, width: laneWidth)
              }
            }
            .scrollTargetLayout().padding(.vertical, DS.Space.s)
          }
          .scrollTargetBehavior(.viewAligned)
        }
        .padding(.trailing, DS.Metric.tabBarClearance + DS.Metric.contentInset)
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top).dshChrome(chrome: chrome)
    .dsRootBar("Tasks", identifier: "root-title-tasks")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        BarCluster(model: model, chrome: chrome) {
          DSIconButton(icon: .plus, accessibilityLabel: "New task", slot: DS.Metric.barGlyphSlot) { beginNewTask(parent: nil) }
        }
      }
    }
    .task { await reload() }
    .task(id: rebuildKey) { await rebuildAfterBurst() }
    .onChange(of: model.store.link.isLive) { _, live in
      guard live else { return }
      Task { await reload() }
    }
    .onChange(of: model.store.paired) { _, isPaired in
      guard isPaired else { return }
      Task { await reload() }
    }
    .sheet(item: $openTask) { target in
      TaskDetailView(taskID: target.id) { subtaskID in
        openTask = BoardTarget(id: subtaskID)
      }
      .presentationDetents([.large]).id(target.id)
    }
    .sheet(isPresented: $showingNewTask) { NewTaskSheet(parentID: newTaskParent) }
  }
  private func lane(_ column: BoardColumn, width: CGFloat) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      laneHeader(column)
      laneList(column)
    }
    .frame(width: width)
  }
  private func laneHeader(_ column: BoardColumn) -> some View {
    HStack(spacing: DS.Space.xs) {
      DSGlyph(BoardFacts.role(column).symbol, size: 13).foregroundStyle(BoardFacts.role(column).color)
      Text(NSLocalizedString(column.title, comment: "")).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
        .lineLimit(1)
      Spacer(minLength: 0)
    }
    .padding(.horizontal, DS.Metric.contentInset).accessibilityAddTraits(.isHeader)
  }
  private func laneList(_ column: BoardColumn) -> some View {
    let laneCards = items.filter { Self.column(of: $0) == column }
    return List {
      if laneCards.isEmpty {
        laneEmptyState(column)
          .padding(.horizontal, DS.Metric.contentInset).listRowBackground(DSColor.surface1).listRowSeparator(.hidden)
      } else {
        ForEach(laneCards) { item in
          itemRow(item)
            .listRowInsets(
              EdgeInsets(
                top: DS.Space.xs,
                leading: DS.Metric.contentInset,
                bottom: DS.Space.xs,
                trailing: DS.Metric.contentInset
              )
            )
            .listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
      }
    }
    .listStyle(.plain).environment(\.defaultMinListRowHeight, 0).scrollContentBackground(.hidden)
    .contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent)
    .refreshable { await reload() }
  }
  private func laneEmptyState(_ column: BoardColumn) -> some View {
    DSEmptyState(
      icon: BoardFacts.role(column).symbol,
      title: "No \(NSLocalizedString(column.title, comment: "").lowercased()) cards",
      detail: "This column holds no cards in this slice of the board."
    )
  }
  private var canReachBoard: Bool { model.store.link.isLive && model.store.paired }
  private func reload() async {
    if model.team.account.isSignedIn { await model.team.store.refreshIssues() }
    guard canReachBoard else { return }
    await board.load()
  }
  private var rebuildKey: String {
    "\(board.revision ?? -1)|\(filter.rawValue)|\(board.applying)|\(board.snapshot == nil)|\(showsSubtasks)|\(teamSignature)"
  }
  private var teamSignature: String {
    let issues = model.joinableIssues
    let latest = issues.map(\.updatedAt.timeIntervalSince1970).max() ?? 0
    return "\(issues.count)-\(latest)-\(model.team.store.agents.count)-\(model.team.store.members.count)"
  }
  private func rebuildAfterBurst() async {
    do { try await Task.sleep(for: .milliseconds(120)) } catch { return }
    rebuild()
  }
  private func rebuild() {
    if board.query.includeArchived != filter.includesArchive { board.query.includeArchived = filter.includesArchive }
    cards = BoardFacts.cards(groups: board.groups, filter: filter, showsSubtasks: showsSubtasks)
    let sliced = Set(cards.map(\.id))
    let joined = WorkItems.build(
      cards: cards + model.boardTasks.filter { !sliced.contains($0.id) },
      issues: model.joinableIssues,
      members: model.team.store.members,
      agents: model.team.store.agents,
      boardKnown: board.snapshot != nil
    )
    let teamOnly = joined.filter { $0.card == nil }
    items = Self.interleave(
      cards: joined.filter { $0.card.map { sliced.contains($0.id) } ?? false },
      team: teamOnly.filter { Self.matches(filter, $0) }
    )
    var tally = BoardFacts.counts(board.snapshot, showsSubtasks: showsSubtasks)
    for item in teamOnly {
      tally[.all, default: 0] += 1
      if let column = WorkItems.column(for: item.hubStatus),
         let slice = BoardFilter.allCases.first(where: { $0.column == column }) { tally[slice, default: 0] += 1 }
    }
    counts = tally
    childCounts = BoardFacts.childCounts(board.snapshot)
  }
  static func column(of item: WorkItem) -> BoardColumn? {
    if let card = item.card { return card.column }
    return WorkItems.column(for: item.hubStatus)
  }
  static func interleave(cards: [WorkItem], team: [WorkItem]) -> [WorkItem] {
    var result: [WorkItem] = []
    for column in BoardColumn.displayOrder {
      var local = cards.filter { Self.column(of: $0) == column }
      var remote = team.filter { Self.column(of: $0) == column }
      while let next = remote.first {
        if let card = local.first, (card.updatedAt ?? .distantPast) > (next.updatedAt ?? .distantPast) {
          result.append(local.removeFirst())
        } else { result.append(remote.removeFirst()) }
      }
      result.append(contentsOf: local)
    }
    result.append(contentsOf: cards.filter { card in
      Self.column(of: card).map { !BoardColumn.displayOrder.contains($0) } ?? true
    })
    return result
  }
  private static func matches(_ filter: BoardFilter, _ item: WorkItem) -> Bool {
    switch filter {
    case .archived: return false
    case .all: return true
    default: return filter.column != nil && filter.column == WorkItems.column(for: item.hubStatus)
    }
  }
  private var chromeRow: some View {
    BoardFilterFlow(spacing: DS.Space.s, rowSpacing: DS.Space.xs) {
      ForEach(BoardFilter.allCases) { option in
        BoardFilterChip(filter: option, count: counts[option] ?? 0, isOn: filter == option) {
          withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { filter = option }
        }
      }
      BoardSubtasksChip(isOn: showsSubtasks) {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { showsSubtasks.toggle() }
      }
    }
    .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.s)
  }
  @ViewBuilder private func itemRow(_ item: WorkItem) -> some View {
    let task = item.card
    Button {
      BoardHaptics.impact()
      if let issue = item.issue {
        openIssue = issue.id
      } else if let task { openTask = BoardTarget(id: task.id) }
    } label: {
      WorkCardRow(
        item: item,
        isWriting: task.map { writingTasks.contains($0.id) } ?? false,
        hiddenSubtasks: task.map { showsSubtasks ? 0 : (childCounts[$0.id] ?? 0) } ?? 0,
        opensPage: item.issue != nil
      )
    }
    .buttonStyle(.plain)
    .accessibilityIdentifier(task.map { "board-card-\($0.id)" } ?? "board-issue-\(item.issueID ?? "")")
    .swipeActions(edge: .leading, allowsFullSwipe: true) {
      if let task, let action = BoardFacts.launch(task) {
        Button {
          perform(action, on: task)
        } label: {
          Label { Text(BoardFacts.launchTitle(task)) } icon: { DSGlyph(.play, size: 15) }
        }
        .tint(DSColor.ok)
      }
    }
    .swipeActions(edge: .trailing, allowsFullSwipe: true) {
      if let task, task.isArchived {
        Button {
          perform(.restore(taskID: task.id), on: task)
        } label: {
          Label { Text("Restore") } icon: { DSGlyph(.undo, size: 15) }
        }
        .tint(DSColor.accentFill)
      } else if let task {
        Button {
          perform(.archive(taskID: task.id), on: task)
        } label: {
          Label { Text("Archive") } icon: { DSGlyph(.archive, size: 15) }
        }
        .tint(DSColor.warning)
      }
    }
    .contextMenu {
      if let task {
        ForEach(BoardColumn.displayOrder, id: \.self) { column in
          Button {
            perform(.move(taskID: task.id, status: column), on: task)
          } label: {
            Label { Text("Move to \(NSLocalizedString(column.title, comment: ""))") } icon: {
              DSGlyph(BoardFacts.role(column).symbol, size: 15)
            }
          }
          .disabled(task.column == column)
        }
      }
    }
  }
  private func perform(_ action: BoardAction, on task: BoardTask) {
    BoardHaptics.impact()
    writingTasks.insert(task.id)
    Task {
      let took = await board.apply(action)
      writingTasks.remove(task.id)
      BoardHaptics.notify(succeeded: took)
    }
  }
  private func beginNewTask(parent: String?) {
    newTaskParent = parent
    showingNewTask = true
  }
  @ViewBuilder private var emptyState: some View {
    switch BoardRules.emptyReason(
      unavailable: board.availability.isUnavailable,
      canReach: canReachBoard,
      linkLive: model.store.link.isLive,
      hasSnapshot: board.snapshot != nil,
      hiddenSubtasks: hiddenSubtasksInSlice,
      totalCards: totalCards
    ) {
    case .unavailable:
      DSEmptyState(
        icon: .minusSquare,
        title: "This host has no task board",
        detail: "This host answered, and it has no task board: its board plugin is not mounted. Nothing is wrong with the link: there is simply no board on that Mac to read."
      )
      .accessibilityIdentifier("board-no-board")
    case .notConnected:
      DSEmptyState(
        icon: .flash,
        title: "Not connected",
        detail: "The link is \(NSLocalizedString(model.store.link.word, comment: "")). The board is read over the same connection as the session roster, so it comes back with the link."
      ) {
        DSActionButton(title: "Reconnect now", role: .primary, icon: .refresh) { model.store.reconnect() }
      }
    case .notPaired:
      DSEmptyState(
        icon: .key,
        title: "Not paired yet",
        detail: "This phone is on the host and not paired to it, so the host will not answer for a board yet. Pair it from the link mark in the bar; the board comes back on its own once the pairing lands."
      )
    case .reading:
      DSEmptyState(
        icon: .refresh,
        title: "Reading the board",
        detail: "The host is connected and has not answered with its board yet."
      )
    case .hiddenSubtasks:
      DSEmptyState(
        icon: .eyeClosed,
        title: hiddenSubtasksInSlice == 1
          ? String(localized: "This card is a subtask")
          : String(localized: "These cards are subtasks"),
        detail: hiddenSubtasksInSlice == 1
          ? String(
            localized:
              "This slice of the board holds one card that is a subtask, and subtasks are hidden right now. Open a parent card to read it inside it, or show subtasks on the board."
          )
          : String(
            localized:
              "This slice of the board holds \(hiddenSubtasksInSlice) cards that are subtasks, and subtasks are hidden right now. Open a parent card to read them inside it, or show subtasks on the board."
          )
      ) {
        DSActionButton(title: "Show subtasks", role: .primary, icon: .eye) {
          withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { showsSubtasks = true }
        }
        .accessibilityIdentifier("board-show-subtasks")
      }
    case .noCards:
      DSEmptyState(
        icon: .archive,
        title: "No cards yet",
        detail: "Cards you create here or on the Mac land here, and so do team issues once your team hub is connected."
      ) {
        DSActionButton(title: "New task", role: .primary, icon: .plus) { beginNewTask(parent: nil) }
      }
    case .emptySlice:
      DSEmptyState(
        icon: .filterList,
        title: String(
          format: NSLocalizedString("No %@ tasks", comment: ""),
          NSLocalizedString(filter.title, comment: "").lowercased()),
        detail: totalCards == 1
          ? String(localized: "This board holds one card, and it is not in this slice of it.")
          : String(localized: "This board holds \(totalCards) cards, and none of them is in this slice of it.")
      ) {
        DSActionButton(title: "Show all tasks", role: .primary, icon: .xmarkCircle) {
          withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { filter = .all }
        }
      }
    }
  }
  private var totalCards: Int { (counts[.all] ?? 0) + (counts[.archived] ?? 0) }
  private var hiddenSubtasksInSlice: Int {
    guard !showsSubtasks else { return 0 }
    return BoardFacts.hiddenSubtaskCount(groups: board.groups, filter: filter)
  }
}
struct BoardTarget: Identifiable, Equatable {
  let id: String
  static var launchTarget: BoardTarget? {
    #if DEBUG
    guard let id = UserDefaults.standard.string(forKey: "WhaleBoardOpen"),
          !id.isEmpty else { return nil }
    return BoardTarget(id: id)
    #else
    return nil
    #endif
  }
}
private struct BoardFilterChip: View {
  let filter: BoardFilter
  let count: Int
  let isOn: Bool
  let action: () -> Void
  var body: some View {
    Button(action: action) {
      DSBadge(text: filter.title, role: .accent, icon: .filterList, count: count, isFilled: isOn).fixedSize()
      .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityLabel(String(localized: "\(filter.title) filter"))
    .accessibilityValue(count == 1
      ? String(localized: "1 task")
      : String(localized: "\(count) tasks"))
    .accessibilityAddTraits(isOn ? [.isSelected] : []).accessibilityIdentifier("board-filter-\(filter.rawValue)")
  }
}
private struct BoardSubtasksChip: View {
  let isOn: Bool
  let action: () -> Void
  var body: some View {
    Button(action: action) {
      DSBadge(text: "subtasks", role: .accent, icon: isOn ? .eye : .eyeClosed, isFilled: isOn).fixedSize()
      .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityLabel(String(localized: "Show subtasks"))
    .accessibilityValue(isOn ? String(localized: "Shown") : String(localized: "Hidden"))
    .accessibilityAddTraits(isOn ? [.isSelected] : []).accessibilityIdentifier("board-toggle-subtasks")
  }
}
private struct BoardFilterFlow: Layout {
  let spacing: CGFloat
  let rowSpacing: CGFloat
  private struct Row {
    var indices: [Int] = []
    var width: CGFloat = 0
    var height: CGFloat = 0
  }
  func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
    let limit = proposal.width ?? .infinity
    let rows = arrange(subviews: subviews, width: limit)
    let height = rows.reduce(0) { $0 + $1.height } + rowSpacing * CGFloat(max(0, rows.count - 1))
    return CGSize(width: proposal.width ?? (rows.map(\.width).max() ?? 0), height: height)
  }
  func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
    var y = bounds.minY
    for row in arrange(subviews: subviews, width: bounds.width) {
      var x = bounds.minX
      for index in row.indices {
        let size = subviews[index].sizeThatFits(.unspecified)
        subviews[index].place(at: CGPoint(x: x, y: y + (row.height - size.height) / 2), proposal: ProposedViewSize(size))
        x += size.width + spacing
      }
      y += row.height + rowSpacing
    }
  }
  private func arrange(subviews: Subviews, width: CGFloat) -> [Row] {
    var rows: [Row] = []
    var current = Row()
    for index in subviews.indices {
      let size = subviews[index].sizeThatFits(.unspecified)
      let needed = current.indices.isEmpty ? size.width : current.width + spacing + size.width
      if !current.indices.isEmpty, needed > width {
        rows.append(current)
        current = Row(indices: [index], width: size.width, height: size.height)
      } else {
        current.indices.append(index)
        current.width = needed
        current.height = max(current.height, size.height)
      }
    }
    if !current.indices.isEmpty { rows.append(current) }
    return rows
  }
}
struct BoardFailureBanner: View {
  let text: String
  let onDismiss: () -> Void
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    DSBanner(
      kind: .failure,
      failure: DSFailure(text: text),
      dismiss: DSBanner.Dismiss(identifier: "board-error-dismiss", accessibilityLabel: "Dismiss this error", perform: onDismiss)
    )
    .dsBannerTransition(reduceMotion: reduceMotion)
  }
}
struct NewTaskSheet: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @Environment(\.widthClass) private var widthClass
  let parentID: String?
  @State private var title = ""
  @State private var prompt = ""
  @State private var description = ""
  @State private var modelChoice = ""
  @State private var effortChoice = ""
  @State private var creating = false
  private var trimmedTitle: String { title.trimmingCharacters(in: .whitespacesAndNewlines) }
  private var trimmedPrompt: String { prompt.trimmingCharacters(in: .whitespacesAndNewlines) }
  private var canCreate: Bool { !creating && !trimmedTitle.isEmpty && !trimmedPrompt.isEmpty }
  private var selectedModelRoute: (provider: String, model: String)? {
    let parts = modelChoice.split(separator: "/", maxSplits: 1).map(String.init)
    guard parts.count == 2, !parts[0].isEmpty, !parts[1].isEmpty else { return nil }
    return (parts[0], parts[1])
  }
  private var effortChoices: [BoardEffortOption] {
    guard let route = selectedModelRoute else { return [] }
    return model.board.effortOptions(provider: route.provider, model: route.model)
  }
  private var modelMenuLabel: String {
    guard let route = selectedModelRoute else { return String(localized: "Board default") }
    let match = model.board.modelOptions.first { $0.provider == route.provider && $0.model == route.model }
    return match.map { "\($0.name) · \($0.providerName)" } ?? modelChoice
  }
  private var effortMenuLabel: String {
    guard !effortChoice.isEmpty else { return String(localized: "Model default") }
    return effortChoices.first { $0.id == effortChoice }?.name ?? effortChoice
  }
  var body: some View {
    DSSheetScaffold(title: parentID == nil ? String(localized: "New task") : String(localized: "New subtask")) {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          if let error = model.board.errorMessage {
            BoardFailureBanner(text: error) { model.board.clearError() }
          }
          field("Title", prompt: "What has to happen, in one line", text: $title)
          field("Prompt", prompt: "What the agent is asked to do", text: $prompt, axis: .vertical)
          field("Description", prompt: "Anything worth knowing before it runs (optional)", text: $description, axis: .vertical)
          targetPickers
          DSActionButton(title: "Create", role: .primary, icon: .plus, isLoading: creating) { create() }
          .disabled(!canCreate).accessibilityIdentifier("board-create")
          Text("The new card lands in the backlog. Model and effort are optional here; other targets and the schedule can be set on the card.")
            .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
        .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .center)
      }
      .dsCanvas()
    }
    .task { await model.board.loadOptions() }
    .presentationDetents([.large])
  }
  @ViewBuilder private var targetPickers: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Text("Execution target").font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
      Menu {
        Button { modelChoice = "" } label: {
          HStack { Text("Board default"); if modelChoice.isEmpty { DSGlyph(.check, size: 13) } }
        }
        ForEach(model.board.modelOptions) { option in
          Button {
            modelChoice = option.id
            reconcileEffort()
          } label: {
            HStack { Text("\(option.name) · \(option.providerName)"); if modelChoice == option.id { DSGlyph(.check, size: 13) } }
          }
        }
      } label: {
        targetRow(title: String(localized: "Model"), value: modelMenuLabel)
      }
      .accessibilityIdentifier("board-new-model-menu")
      Menu {
        Button { effortChoice = "" } label: {
          HStack { Text("Model default"); if effortChoice.isEmpty { DSGlyph(.check, size: 13) } }
        }
        ForEach(effortChoices) { option in
          Button { effortChoice = option.id } label: {
            HStack { Text(option.name); if effortChoice == option.id { DSGlyph(.check, size: 13) } }
          }
        }
      } label: {
        targetRow(title: String(localized: "Reasoning effort"), value: effortMenuLabel)
      }
      .disabled(selectedModelRoute == nil)
      .accessibilityIdentifier("board-new-effort-menu")
      if selectedModelRoute == nil {
        Text("Choose a specific model to also pin a reasoning effort; left on defaults, the board catalog default applies.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
    }
  }
  private func targetRow(title: String, value: String) -> some View {
    HStack(spacing: DS.Space.s) {
      Text(title).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
      Spacer(minLength: DS.Space.s)
      Text(value).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1).truncationMode(.middle)
      DSGlyph(.navArrowDown, size: 12).foregroundStyle(DSColor.tertiaryLabel)
    }
    .padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget, alignment: .leading)
    .dsContentSurface(DS.Radius.chip).contentShape(Rectangle())
  }
  private func reconcileEffort() {
    guard !effortChoice.isEmpty, let route = selectedModelRoute else { return }
    if !BoardRules.supportsEffort(effortChoice, provider: route.provider, model: route.model, catalog: model.board.catalog) {
      effortChoice = ""
    }
  }
  @ViewBuilder private func field(
    _ label: LocalizedStringKey,
    prompt: LocalizedStringKey,
    text: Binding<String>,
    axis: Axis = .horizontal
  ) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Text(label).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
      TextField(prompt, text: text, axis: axis)
        .lineLimit(axis == .vertical ? 3...8 : 1...1).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
        .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.s)
        .frame(minHeight: DS.Metric.tapTarget, alignment: .leading).dsContentSurface(DS.Radius.chip).accessibilityLabel(label)
    }
  }
  private func create() {
    guard canCreate else { return }
    let input = BoardNewTaskInput(
      title: trimmedTitle, description: description, prompt: trimmedPrompt, parentID: parentID,
      model: selectedModelRoute == nil ? nil : modelChoice,
      reasoningEffort: effortChoice.isEmpty ? nil : effortChoice)
    BoardHaptics.impact()
    creating = true
    Task {
      let took = await model.board.apply(.createTask(input: input))
      creating = false
      BoardHaptics.notify(succeeded: took)
      if took { dismiss() }
    }
  }
}
