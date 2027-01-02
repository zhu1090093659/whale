import Combine
import Iconoir
import PhotosUI
import RemoteKit
import SwiftUI
import UniformTypeIdentifiers

/// Scroll bookkeeping the scroll observers mutate. Holding it outside `@State` keeps a scroll
/// phase change, a tail threshold crossing or a turn boundary from re-evaluating the whole
/// session page (and with it the transcript layout) on the main thread.
@MainActor private final class TranscriptScrollState {
  var follow = ScrollFollow()
  var atTail = true
  var passedTopReach = false
  var operatorScrolling = false
  var scrollTurnIndex = 0
  var transcriptIsScrollable: Bool?
}
/// What the session page derives from the transcript and the thread lists. Rebuilding this is
/// linear in the transcript, so it is memoised on the transcript revision plus the small inputs
/// that shape the layout. The cache lives in a plain reference type: updating it during a body
/// evaluation must not invalidate the view.
@MainActor private final class SessionPageDerived {
  struct Key: Equatable {
    let store: ObjectIdentifier
    let sessionID: String
    let revision: UInt64
    let root: String?
    let context: HostContextDisplay
    let selected: Bool
    let turnActive: Bool
    let questions: [String]
    let threads: [SubagentThread]
    let topics: [TopicThread]
  }
  struct Value {
    let work: SessionWork
    let layout: ActivityLayout
    let headPlacements: [TopicThreadPlacement]
    let heads: [UUID: [TopicThreadPlacement]]
    let attached: [UUID]
    let threadByCallID: [String: SubagentThread]
    let rowCount: Int
  }
  private var key: Key?
  private var cached: Value?
  func resolve(_ key: Key, build: () -> Value) -> Value {
    if key == self.key, let cached { return cached }
    let value = build()
    self.key = key
    self.cached = value
    return value
  }
}
private struct SlashPanelHeightPreference: PreferenceKey {
  static let defaultValue: CGFloat = 0
  static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
}
private struct SlashCommandGroup: Identifiable {
  let heading: String
  let items: [SlashCommandItem]
  var id: String { heading }
}
private struct SlashCommandPanel: View {
  let catalog: SlashCommandCatalog?
  let failure: String?
  let height: CGFloat
  let query: String
  let onPick: (SlashCommandItem) -> Void
  @State private var contentHeight: CGFloat = 0
  private static let contentHeightKey = "slash-panel-content-height"
  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: 0) {
        ForEach(groups) { group in
          Text(NSLocalizedString(group.heading, comment: "")).font(DS.Typography.l4.weight(.semibold))
            .foregroundStyle(DSColor.tertiaryLabel).padding(.horizontal, DS.Space.m).padding(.top, DS.Space.m)
            .padding(.bottom, DS.Space.xs).accessibilityAddTraits(.isHeader)
          ForEach(group.items) { item in
            Button {
              onPick(item)
            } label: { row(item) }
            .buttonStyle(.plain).accessibilityIdentifier("slash-item-\(item.name)").accessibilityLabel(spoken(item))
          }
        }
        notice
      }
      .padding(.bottom, DS.Space.s)
      .background(
        GeometryReader { proxy in
          Color.clear.preference(key: SlashPanelHeightPreference.self, value: proxy.size.height)
        }
      )
    }
    .onPreferenceChange(SlashPanelHeightPreference.self) { measured in
      contentHeight = measured
    }
    .frame(height: min(height, max(contentHeight, DS.Metric.tapTarget))).scrollIndicators(.visible)
    .dsContentSurface(DS.Radius.panel).accessibilityElement(children: .contain).accessibilityIdentifier("slash-panel")
  }
  private var allGroups: [SlashCommandGroup] {
    guard let catalog else { return [] }
    var groups: [SlashCommandGroup] = []
    if !catalog.commands.isEmpty {
      groups.append(SlashCommandGroup(heading: SlashCommandItem.Kind.command.heading, items: catalog.commands))
    }
    if !catalog.skills.isEmpty {
      groups.append(SlashCommandGroup(heading: SlashCommandItem.Kind.skill.heading, items: catalog.skills))
    }
    var headings: [String] = []
    var others: [String: [SlashCommandItem]] = [:]
    for item in catalog.others {
      guard case .other(let raw) = item.kind else { continue }
      if others[raw] == nil { headings.append(raw) }
      others[raw, default: []].append(item)
    }
    for heading in headings { groups.append(SlashCommandGroup(heading: heading, items: others[heading] ?? [])) }
    return groups
  }
  private var groups: [SlashCommandGroup] {
    let all = allGroups
    guard !query.isEmpty else { return all }
    return all.compactMap { group in
      let items = group.items.filter { $0.name.localizedCaseInsensitiveContains(query) }
      return items.isEmpty ? nil : SlashCommandGroup(heading: group.heading, items: items)
    }
  }
  @ViewBuilder private var notice: some View {
    if let failure {
      line(failure)
    } else if catalog == nil {
      line(String(localized: "Reading this host's catalog"))
    } else if groups.isEmpty, !allGroups.isEmpty {
      line(String(format: NSLocalizedString("Nothing here matches “%@”.", comment: ""), query))
    } else if groups.isEmpty { line(String(localized: "This host lists no commands or skills for this session.")) }
  }
  private func line(_ text: String) -> some View {
    Text(text).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).dsMultiline().dsLeading()
      .padding(.horizontal, DS.Space.m).padding(.top, DS.Space.m)
  }
  private func row(_ item: SlashCommandItem) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      Text(item.name).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.tail)
      if !item.description.isEmpty {
        Text(item.description).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.tail)
      }
    }
    .dsLeading().padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.s).contentShape(Rectangle())
  }
  private func spoken(_ item: SlashCommandItem) -> String {
    item.description.isEmpty ? item.name
      : "\(item.name), \(NSLocalizedString(item.description, comment: ""))"
  }
}
@MainActor
@Observable
final class ComposerDraft {
  var text = ""
  var cursorUTF16 = 0
}
struct SessionDetailView: View {
  @Environment(AppModel.self) private var model
  @State private var chrome = Chrome()
  @State private var derivedCache = SessionPageDerived()
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  @Environment(\.widthClass) private var widthClass
  let sessionID: String
  var inSplitDetail = false
  @State private var draft = ComposerDraft()
  @State private var draftFocus = ComposerDraftFocus()
  @State private var sheet: ComposerSheet?
  @State private var pendingSource: AttachmentSource?
  private static let photoSelectionLimit = 3
  @State private var photoItems: [PhotosPickerItem] = []
  @State private var showingPhotos = false
  @State private var showingFiles = false
  @State private var showingCamera = false
  @State private var showingPairing = false
  @State private var prependSeen = 0
  @State private var scrollState = TranscriptScrollState()
  @State private var showsJump = false
  @State private var showingTurns = false
  @State private var jumpRequest = 0
  @State private var questionStackIndex = 0
  @State private var automaticOlderPages = 0
  @State private var openThreadSessionID: String?
  @State private var threadReport: SessionForkRefusal?
  @State private var quotes: [ProseQuote] = []
  @State private var quotesOpenThread = false
  @State private var showingThreads = false
  @State private var showingTopicThreads = false
  @State private var showingJobs = false
  @State private var showingWorkspaceFiles = false
  @State private var workPanel: SessionWorkPanel?
  @State private var activityChoices: [String: Bool] = [:]
  @AppStorage("WhaleContextBlocks") private var contextDisplay = HostContextDisplay.standard.rawValue
  @State private var showingTerminals = false
  @State private var showingUsage = false
  @State private var pendingThreadOpen: String?
  @State private var pendingTopicThreadOpen: String?
  @State private var pageHeight: CGFloat = 0
  @State private var waitingSheet: WaitingSheet?
  @State private var lastOpenedSheet: WaitingSheet?
  @State private var opener = WaitingCardOpener()
  @State private var cardOpening = WaitingCardPreferences.standard.opening
  @State private var cardOpeningIsRead = false
  @State private var approvalCardHeight: CGFloat = 0
  @State private var linkedApprovalNotice: String?
  @State private var draftHostID: String?
  @State private var loadedDraftSessionID: String?
  @State private var draftSaveTask: Task<Void, Never>?
  @State private var showingQueue = false
  @State private var showingGlobalSearch = false
  @State private var pendingSearchOpen: String?
  @State private var anchors: [TurnAnchor] = []
  @State private var turnExcerpts: [UUID: String] = [:]
  @State private var anchorsBuiltFrom = AnchorShape()
  @State private var viewportHeight: CGFloat = 0
  @State private var headerHeight: CGFloat = 0
  private struct AnchorShape: Equatable {
    var count = 0
    var firstID: UUID?
    var lastTurn: Int?
  }
  @ViewBuilder private var questionSheet: some View {
    let open = waitingQuestions
    if !open.isEmpty {
      let index = min(questionStackIndex, open.count - 1)
      VStack(spacing: DS.Space.s) {
        if open.count > 1 { questionStackBar(count: open.count, index: index) }
        QuestionCard(request: open[index], maxHeight: questionCardCeiling(showingStackBar: open.count > 1))
          .id(open[index].key)
      }
      .padding(.horizontal, DS.Space.l).padding(.top, DS.Space.m)
      .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top).dsCanvas().presentationDetents(questionDetents)
      .presentationDragIndicator(.visible).accessibilityIdentifier("question-sheet")
    }
  }
  private var waitingQuestions: [QuestionRequest] {
    model.store.questions.filter { $0.sessionID == sessionID && !model.store.isQuestionHidden($0) }
  }
  private var questionKeysOnThisPage: [String] { waitingQuestions.map(\.key) }
  private func revealLinkedQuestion() {
    guard let key = model.pendingAnswerKey else { return }
    if !bringQuestionToFront(key) {
      guard let closed = model.store.questions.first(where: {
        $0.key == key && $0.sessionID == sessionID && model.store.isQuestionHidden($0)
      }) else { return }
      _ = model.store.reopenHiddenQuestions(sessionID: sessionID, callID: closed.callID)
      guard bringQuestionToFront(key) else { return }
    }
    if waitingSheet == .question {
      model.pendingAnswerKey = nil
      opener.note(.init(.question, key))
      return
    }
    guard !anotherSheetIsPresenting else { return }
    model.pendingAnswerKey = nil
    opener.note(.init(.question, key))
    openWaitingSheet(.question)
  }
  @discardableResult
  private func bringQuestionToFront(_ key: String) -> Bool {
    guard let index = waitingQuestions.firstIndex(where: { $0.key == key }) else { return false }
    questionStackIndex = index
    return true
  }
  private func questionStackBar(count: Int, index: Int) -> some View {
    HStack(spacing: DS.Space.xs) {
      Text("Waiting on you \(index + 1) of \(count)").font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel)
        .monospacedDigit().accessibilityIdentifier("question-stack-count")
      Spacer(minLength: 0)
      DSIconButton(icon: .navArrowLeft, accessibilityLabel: "Previous waiting question") {
        questionStackIndex = max(0, index - 1)
      }
      .disabled(index == 0)
      DSIconButton(icon: .navArrowRight, accessibilityLabel: "Next waiting question") {
        questionStackIndex = min(count - 1, index + 1)
      }
      .disabled(index >= count - 1)
    }
    .frame(minHeight: DS.Metric.tapTarget)
  }
  private enum WaitingSheet: String, Identifiable {
    case approval
    case question
    var id: String { rawValue }
  }
  private func openWaitingSheet(_ which: WaitingSheet) {
    lastOpenedSheet = which
    waitingSheet = which
  }
  @ViewBuilder private var waitingStrip: some View {
    let approvals = approvalsOnThisPage.count
    let questions = waitingQuestions.count
    if waitingSheet == nil, approvals + questions > 0 {
      DSBanner(
        kind: .action,
        failure: DSFailure(title: waitingStripTitle(approvals: approvals, questions: questions)),
        action: DSBanner.Action(title: "Open", identifier: "waiting-strip-open") { presentWaitingCards() }
      )
      .dsBannerTransition(reduceMotion: reduceMotion).accessibilityIdentifier("waiting-strip")
    }
  }
  private func waitingStripTitle(approvals: Int, questions: Int) -> String {
    guard approvals > 0 else {
      return questions == 1
        ? String(localized: "A question is waiting")
        : String(format: NSLocalizedString("%lld questions are waiting", comment: ""), questions)
    }
    if questions == 0 {
      return approvals == 1
        ? String(localized: "An approval is waiting")
        : String(format: NSLocalizedString("%lld approvals are waiting", comment: ""), approvals)
    }
    return String(format: NSLocalizedString("%1$lld approval(s) and %2$lld question(s) are waiting", comment: ""), approvals, questions)
  }
  private func presentWaitingCards() {
    if let approval = approvalsOnThisPage.first {
      opener.note(.init(.approval, approval.id))
      openWaitingSheet(.approval)
      return
    }
    guard let index = presentedQuestionIndex else { return }
    questionStackIndex = index
    opener.note(.init(.question, waitingQuestions[index].key))
    openWaitingSheet(.question)
  }
  private var presentedQuestionIndex: Int? {
    guard !waitingQuestions.isEmpty else { return nil }
    return min(questionStackIndex, waitingQuestions.count - 1)
  }
  private struct WaitingShape: Equatable {
    var approvals: [String]
    var questions: [String]
  }
  private var waitingShape: WaitingShape { WaitingShape(approvals: approvalsOnThisPage.map(\.id), questions: questionKeysOnThisPage) }
  private func presentArrivingCards() {
    guard cardOpeningIsRead, !pageIsPresenting else { return }
    guard
      let next = opener.arrival(approval: approvalsOnThisPage.first?.id, questions: questionKeysOnThisPage, opening: cardOpening)
    else { return }
    switch next.kind {
    case .approval: openWaitingSheet(.approval)
    case .question:
      guard let index = waitingQuestions.firstIndex(where: { $0.key == next.name }) else { return }
      questionStackIndex = index
      openWaitingSheet(.question)
    }
  }
  private func waitingCardsChanged() {
    if waitingSheet == .approval, let id = approvalsOnThisPage.first?.id { opener.note(.init(.approval, id)) }
    if waitingSheet == .question, let index = presentedQuestionIndex {
      opener.note(.init(.question, waitingQuestions[index].key))
    }
    if waitingSheet == .approval, approvalsOnThisPage.isEmpty { waitingSheet = nil }
    if waitingSheet == .question, waitingQuestions.isEmpty { waitingSheet = nil }
    presentArrivingCards()
  }
  private func waitingSheetDismissed(_ dismissed: WaitingSheet) {
    switch dismissed {
    case .approval:
      if let approval = approvalsOnThisPage.first { opener.dismiss(.init(.approval, approval.id)) }
    case .question:
      if let index = presentedQuestionIndex {
        let card = waitingQuestions[index]
        opener.dismiss(.init(.question, card.key))
        model.store.hideQuestion(card)
      }
    }
    presentArrivingCards()
  }
  private var pageIsPresenting: Bool { waitingSheet != nil || anotherSheetIsPresenting }
  private var anotherSheetIsPresenting: Bool {
    workPanel != nil || sheet != nil || showingPairing || showingThreads || showingTopicThreads || showingJobs || showingWorkspaceFiles || showingTerminals || showingUsage || showingTurns || showingQueue || showingGlobalSearch
  }
  private var approvalsOnThisPage: [SessionStore.ApprovalPrompt] {
    model.store.pendingApprovalPrompts.filter { $0.sessionID == sessionID }
  }
  @ViewBuilder private var approvalSheet: some View {
    if !approvalsOnThisPage.isEmpty {
      ApprovalSheet(approvals: approvalsOnThisPage)
        .presentationDetents(approvalDetents).presentationDragIndicator(.visible).accessibilityIdentifier("approval-sheet")
    } else {
      Color.clear.task { waitingSheet = nil }
    }
  }
  private var questionDetents: Set<PresentationDetent> {
    guard pageHeight > 0 else { return [.medium] }
    return [.height(pageHeight * 0.5)]
  }
  private func questionCardCeiling(showingStackBar: Bool) -> CGFloat? {
    guard pageHeight > 0 else { return nil }
    let bar = showingStackBar ? DS.Metric.tapTarget + DS.Space.s : 0
    return pageHeight * 0.5 - Self.questionSheetAir - bar
  }
  private static let questionSheetAir = DS.Space.xxl + DS.Space.l
  private var approvalDetents: Set<PresentationDetent> {
    if approvalsOnThisPage.count > 1 { return [.medium, .large] }
    guard approvalCardHeight > 0 else { return [.medium] }
    return [.height(approvalCardHeight + Self.approvalHead + Self.approvalSheetAir)]
  }
  private static let approvalHead = DS.Space.m + DS.Metric.tapTarget + DS.Space.s
  private static let approvalSheetAir = DS.Space.xl
  @ViewBuilder private var approvalMeasure: some View {
    if let approval = approvalsOnThisPage.first {
      ApprovalCard(prompt: approval)
        .padding(.horizontal, DS.Space.l).frame(maxWidth: DS.Metric.contentColumn(for: widthClass))
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height in
          if approvalCardHeight != height { approvalCardHeight = height }
        }
        .hidden().allowsHitTesting(false).accessibilityHidden(true)
    }
  }
  private static let olderPageReach: CGFloat = 120
  private static let tailReach: CGFloat = 240
  private struct ChildTitleRequest: Equatable {
    let owner: ObjectIdentifier
    let parent: String
    let ids: [String]
  }
  private var childTitleRequest: ChildTitleRequest? {
    let store = model.store
    guard store.link.isLive, store.selectedSessionID == sessionID, !store.threads.isEmpty else { return nil }
    return ChildTitleRequest(owner: ObjectIdentifier(store), parent: sessionID, ids: store.threads.threads.map(\.childID))
  }
  private var sessionPage: some View {
    let run = model.sessionRun
    let request = childTitleRequest
    let derived = derivedCache.resolve(derivedKey()) { buildDerived() }

    return VStack(spacing: 0) {
      if model.store.link.isLive, model.store.transcriptGap == nil, let note = model.store.olderHistoryNote {
        DSBanner(kind: model.store.olderHistoryFailed ? .failure : .notice, text: NSLocalizedString(note, comment: ""))
          .dsBannerChrome(reduceMotion: reduceMotion)
      }
      if let notice = model.shareNotice {
        DSBanner(kind: notice.kind, failure: notice.failure).dsBannerChrome(reduceMotion: reduceMotion)
          .accessibilityIdentifier("share-notice")
      }
      if let notice = model.questionNotice {
        DSBanner(kind: notice.kind, failure: notice.failure).dsBannerChrome(reduceMotion: reduceMotion)
          .accessibilityIdentifier("question-notice")
      }
      if let note = linkedApprovalNotice {
        DSBanner(kind: .notice, text: note).dsBannerChrome(reduceMotion: reduceMotion)
          .accessibilityIdentifier("linked-approval-notice")
      }
      transcript(runningChildIDs: run.runningIDs, derived: derived)
      composer(steps: derived.work.steps)
    }
    .task(id: request) {
      guard let request, request == childTitleRequest else { return }
      await model.store.loadTitles(request.ids)
    }
    .ignoresSafeArea(.container, edges: .bottom)
    .background(alignment: .topLeading) { approvalMeasure }
    .onGeometryChange(for: CGSize.self) { $0.size } action: { pageHeight = $0.height }
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: transientKey).dshChrome(chrome: chrome)
    .navigationTitle(sessionTitle).navigationBarTitleDisplayMode(.inline).toolbarBackground(.visible, for: .navigationBar)
    .toolbar(widthClass == .compact ? .hidden : .automatic, for: .tabBar)
    .toolbar {
      ToolbarItem(placement: .principal) {
        HStack(spacing: 0) {
          titleBlock(runningWord: run.word(sessionID))
          if inSplitDetail { readoutsCluster(run: run, fileCount: derived.work.files.count) }
        }
        .frame(idealWidth: 100_000, maxWidth: .infinity, alignment: .leading)
      }
      if !inSplitDetail {
        ToolbarItem(placement: .topBarTrailing) { readoutsCluster(run: run, fileCount: derived.work.files.count) }
      }
    }
  }
  private func derivedKey() -> SessionPageDerived.Key {
    let store = model.store
    let selected = store.selectedSessionID == sessionID
    let remoteRunning = !store.rosterIsCached && store.sessions.contains { $0.id == sessionID && $0.agentRunning }
    return SessionPageDerived.Key(
      store: ObjectIdentifier(store),
      sessionID: sessionID,
      revision: store.transcriptRevision,
      root: store.sessions.first { $0.id == sessionID }?.workspacePath,
      context: HostContextDisplay(stored: contextDisplay),
      selected: selected,
      turnActive: store.link.isLive && selected && (store.turnRunning || remoteRunning),
      questions: store.questions.filter { $0.sessionID == sessionID }.map(\.callID),
      threads: store.threads.threads,
      topics: selected ? store.topicThreads(for: sessionID) : [])
  }
  private func buildDerived() -> SessionPageDerived.Value {
    let store = model.store
    let selected = store.selectedSessionID == sessionID
    let rows = selected ? store.transcript : []
    let root = store.sessions.first { $0.id == sessionID }?.workspacePath
    let topics = selected ? store.topicThreads(for: sessionID) : []
    var threadByCallID: [String: SubagentThread] = [:]
    for thread in store.threads.threads {
      guard let callID = thread.callID, !callID.isEmpty, threadByCallID[callID] == nil else { continue }
      threadByCallID[callID] = thread
    }
    let headPlacements = TopicThreadAnchors.place(topics, in: rows)
    let heads = TopicThreadAnchors.byRowID(headPlacements, of: rows)
    let attached = rows.compactMap { threadByCallID[$0.callID] == nil ? nil : $0.id }
    let boundaries = Set(heads.keys).union(attached)
    let questionCalls = Set(store.questions.filter { $0.sessionID == sessionID }.map(\.callID))
    let remoteRunning = !store.rosterIsCached && store.sessions.contains { $0.id == sessionID && $0.agentRunning }
    return SessionPageDerived.Value(
      work: SessionWork(rows: rows, root: root),
      layout: ActivityLayout(
        rows: rows, boundaries: boundaries, context: HostContextDisplay(stored: contextDisplay),
        turnActive: store.link.isLive && selected && (store.turnRunning || remoteRunning),
        questionCalls: questionCalls),
      headPlacements: headPlacements,
      heads: heads,
      attached: attached,
      threadByCallID: threadByCallID,
      rowCount: rows.count)
  }
  private func syncShowsJump() {
    let wants = !scrollState.follow.followsTail && model.store.transcript.last != nil
    if showsJump != wants { showsJump = wants }
  }
  private var observedSessionPage: some View {
    sessionPage.task(id: sessionID) {
      draftSaveTask?.cancel()
      if let previous = loadedDraftSessionID, previous != sessionID, let hostID = draftHostID {
        model.store.saveDraft(sessionID: previous, hostID: hostID, text: draft.text)
      }
      loadedDraftSessionID = sessionID
      linkedApprovalNotice = nil
      let hostID = await model.store.draftScopeHostID()
      draftHostID = hostID
      draft.text = model.store.loadDraft(sessionID: sessionID, hostID: hostID)
      draft.cursorUTF16 = draft.text.utf16.count
      scrollState.passedTopReach = false
      scrollState.follow.follow()
      scrollState.atTail = true
      scrollState.operatorScrolling = false
      scrollState.scrollTurnIndex = 0
      scrollState.transcriptIsScrollable = nil
      syncShowsJump()
      automaticOlderPages = 0
      cardOpening = WaitingCardPreferencesStore.shared.read().opening
      cardOpeningIsRead = true
      await model.store.open(sessionID: sessionID)
      revealLinkedQuestion()
      await revealLinkedApproval()
      await model.jobs.load(scope: .session, sessionID: sessionID)
      syncShowsJump()
      presentArrivingCards()
    }
    .onChange(of: model.pendingAnswerKey) { _, _ in revealLinkedQuestion() }
    .onChange(of: draft.text) { _, newText in scheduleDraftSave(newText) }
    .onReceive(NotificationCenter.default.publisher(for: DeepLink.approvalNotificationName)) { _ in
      Task { await revealLinkedApproval() }
    }
    .onChange(of: sessionID) {
      activityChoices.removeAll()
      workPanel = nil
    }
    .onChange(of: ObjectIdentifier(model.store)) {
      activityChoices.removeAll()
      workPanel = nil
    }
    .onChange(of: model.store.selectedSessionID) { _, selected in
      guard selected != sessionID else { return }
      workPanel = nil
      quotes = []
      quotesOpenThread = false
    }
    .onChange(of: questionKeysOnThisPage) { _, _ in revealLinkedQuestion() }
    .onChange(of: waitingShape) { _, _ in waitingCardsChanged() }
    .onChange(of: pageIsPresenting) { _, presenting in
      guard !presenting else { return }
      if model.pendingAnswerKey != nil {
        revealLinkedQuestion()
      } else { presentArrivingCards() }
    }
    .onDisappear {
      draftSaveTask?.cancel()
      if let hostID = draftHostID, let loaded = loadedDraftSessionID {
        model.store.saveDraft(sessionID: loaded, hostID: hostID, text: draft.text)
      }
      model.shareNotice = nil
      model.questionNotice = nil
    }
    .onDisappear {
      if openThreadSessionID == nil { model.store.closeSession(sessionID: sessionID) }
    }
  }
  var body: some View {
    observedSessionPage.sheet(item: $sheet, onDismiss: runPendingSource) { which in
      sheetContent(which)
    }
    .sheet(isPresented: $showingPairing) { PairingView() }
    .sheet(isPresented: $showingThreads, onDismiss: openPendingThread) {
      ThreadsSheet(sessionID: sessionID) { childID in
        pendingThreadOpen = childID
        showingThreads = false
      }
    }
    .sheet(isPresented: $showingTopicThreads, onDismiss: openPendingTopicThread) {
      TopicThreadsSheet(sessionID: sessionID) { childID in
        pendingTopicThreadOpen = childID
        showingTopicThreads = false
      }
    }
    .sheet(isPresented: $showingWorkspaceFiles) {
      DSSheetScaffold(title: "Workspace files") { FileBrowserView(sessionID: sessionID, rootPath: nil) }
    }
    .sheet(isPresented: $showingTerminals) {
      DSSheetScaffold(title: "Terminals") { TerminalListSheetView(sessionID: sessionID) }
    }
    .sheet(isPresented: $showingJobs) { JobsSheet(scope: .session, sessionID: sessionID) }
    .sheet(isPresented: $showingQueue) { SessionQueueSheet(sessionID: sessionID) }
    .sheet(isPresented: $showingGlobalSearch, onDismiss: openPendingSearchSession) {
      GlobalSearchSheet { targetID in
        pendingSearchOpen = targetID
        showingGlobalSearch = false
      }
    }
    .sheet(isPresented: $showingUsage) { UsageCardSheet(sessionID: sessionID, totals: usageReadings) }
    .sheet(item: $waitingSheet, onDismiss: {
      if let closed = lastOpenedSheet { waitingSheetDismissed(closed) }
    }) { which in
      switch which {
      case .approval: approvalSheet
      case .question: questionSheet
      }
    }
    .navigationDestination(item: $openThreadSessionID) { childID in
      SessionDetailView(sessionID: childID, inSplitDetail: inSplitDetail)
    }
    .photosPicker(
      isPresented: $showingPhotos,
      selection: $photoItems,
      maxSelectionCount: Self.photoSelectionLimit,
      selectionBehavior: .ordered,
      matching: .images
    )
    .onChange(of: photoItems) { _, items in
      guard !items.isEmpty else { return }
      Task { await importPhotos(items) }
    }
    .fileImporter(
      isPresented: $showingFiles,
      allowedContentTypes: [.item],
      allowsMultipleSelection: true
    ) { result in
      switch result {
      case .success(let urls):
        for url in urls { importFile(url) }
      case .failure(let error):
        model.store.reportComposerFailure(String(
          format: NSLocalizedString("file picker: %@", comment: ""), error.localizedDescription))
      }
    }
    .fullScreenCover(isPresented: $showingCamera) {
      CameraPicker { image in
        if let jpeg = image.jpegData(compressionQuality: 0.9),
           let draft = AttachmentLoader.draft(fromImage: jpeg, mediaTypeHint: "image/jpeg", name: "camera.jpg") {
          if let refusal = AttachmentSizeGate.refusal(draft) {
            model.store.reportComposerFailure(refusal)
          } else { model.store.addAttachment(draft) }
        } else { model.store.reportComposerFailure(String(localized: "the camera's picture could not be encoded")) }
      }
      .ignoresSafeArea()
    }
  }
  private func titleBlock(runningWord: String?) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      Text(sessionTitle).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.tail)
      if workspaceShort != nil || runningWord != nil {
        HStack(spacing: DS.Space.xs) {
          if let workspaceShort {
            Text(workspaceShort).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
              .truncationMode(.tail)
          }
          if let runningWord {
            HStack(spacing: DS.Space.xxs) {
              DSStatusDot(role: .running, label: NSLocalizedString(runningWord, comment: ""), showsLabel: false, size: .small)
              Text(NSLocalizedString(runningWord, comment: "")).font(DS.Typography.l4)
                .foregroundStyle(DSStatusRole.running.textColor).lineLimit(1)
            }
            .fixedSize()
          }
        }
      }
    }
    .frame(idealWidth: 100_000, maxWidth: .infinity, alignment: .leading).accessibilityElement(children: .combine)
    .accessibilityLabel(sessionAccessibilityTitle(runningWord))
  }
  private func readoutsCluster(run: SessionRun, fileCount: Int) -> some View {
    BarCluster(model: model, chrome: chrome) {
      if fileCount > 0 {
        Button { workPanel = .files } label: {
          HStack(spacing: DS.Space.xs) {
            DSGlyph(.bookStack, size: 16)
            Text(verbatim: String(fileCount)).font(DS.Typography.l2).monospacedDigit()
          }
          .padding(.horizontal, DS.Space.s).padding(.vertical, DS.Space.xs)
          .background(DSColor.surface2, in: Capsule()).frame(minHeight: DS.Metric.tapTarget)
        }
        .accessibilityLabel(Text("Session files: \(fileCount)"))
      }
      Menu {
        Button { workPanel = .changes } label: {
          Label { Text("Review changes") } icon: { DSGlyph(.editPencil, size: 15) }
        }
        Button {
          showingTopicThreads = true
        } label: {
          Label { Text(topicThreadsMenuTitle) } icon: { DSGlyph(.gitFork, size: 15) }
        }
        Button {
          showingThreads = true
        } label: {
          Label { Text(threadsMenuTitle(run)) } icon: { DSGlyph(.group, size: 15) }
        }
        if !model.jobs.availability.isUnavailable {
          Button {
            showingJobs = true
          } label: {
            Label { Text(jobsMenuTitle) } icon: { DSGlyph(.terminal, size: 15) }
          }
        }
        Menu {
          Button { workPanel = .files } label: {
            Label { Text("Session files") } icon: { DSGlyph(.bookStack, size: 15) }
          }
          if model.store.globalSearchAvailable {
            Button {
              showingGlobalSearch = true
            } label: {
              Label { Text("Search all sessions") } icon: { DSGlyph(.search, size: 15) }
            }
            .accessibilityIdentifier("session-menu-global-search")
          }
          if model.store.queueAvailable {
            Button {
              showingQueue = true
            } label: {
              Label { Text("Message queue") } icon: { DSGlyph(.list, size: 15) }
            }
            .accessibilityIdentifier("session-menu-queue")
          }
          Button { showingWorkspaceFiles = true } label: {
            Label { Text("Workspace files") } icon: { DSGlyph(.folder, size: 15) }
          }
          Button { showingTerminals = true } label: {
            Label { Text("Terminals") } icon: { DSGlyph(.terminal, size: 15) }
          }
        } label: {
          Label { Text("Tools") } icon: { DSGlyph(.terminal, size: 15) }
        }
        Button {
          startTopicThread(atSeq: nil, summary: nil, entry: .sessionMenu)
        } label: {
          Label { Text("Start a topic thread") } icon: { DSGlyph(.gitFork, size: 15) }
        }
        .disabled(model.store.forkRefusal != nil).accessibilityIdentifier("session-start-topic-thread")
        .accessibilityHint(
          model.store.forkRefusal?.localizedSentence ?? String(localized: "Forks this conversation into a session of its own")
        )
      } label: {
        DSGlyph(.moreHorizCircle, size: 17).foregroundStyle(DSColor.accent)
          .frame(width: DS.Metric.barGlyphSlot, height: DS.Metric.tapTarget).contentShape(Rectangle())
      }
      .accessibilityLabel(String(localized: "Session readouts")).accessibilityIdentifier("session-readouts")
    }
  }
  @ViewBuilder private func sheetContent(_ which: ComposerSheet) -> some View {
    switch which {
    case .permissions:
      PermissionSheet(
        state: model.store.permissions ?? SessionPermissions(
          current: PermissionCurrent(id: "", name: ""),
          options: [],
          custom: false
        ),
        isEnabled: permissionControlsEnabled,
        isRunning: model.store.turnRunning
      ) { id in
        Task { await model.store.setPermission(id: id) }
      } onClose: { sheet = nil }
    case .models:
      ModelSheet(
        catalog: model.store.models ?? ModelCatalog(current: ModelSelection(provider: "", model: "")),
        isEnabled: modelControlsEnabled,
        isRunning: model.store.turnRunning,
        effortSupport: model.store.effortSaveSupport,
        composerError: model.store.composerError
      ) { provider, modelID, effort in
        Task { await model.store.setModel(provider: provider, model: modelID, effort: effort) }
      } onSetEffort: { provider, modelID, effort in
        Task { await model.store.setEffort(provider: provider, model: modelID, effort: effort) }
      } onClearError: { model.store.clearComposerError() }
    case .attachments:
      AttachmentSourceSheet(
        cameraAvailable: CameraPicker.isAvailable,
        pasteAvailable: UIPasteboard.general.hasImages,
        isEnabled: attachmentsEnabled,
        filesEnabled: filesSourceEnabled,
        allowsNonImageFiles: model.store.promptFilesAvailable
      ) { source in
        pendingSource = source
        sheet = nil
      }
    }
  }
  private func scheduleDraftSave(_ text: String) {
    draftSaveTask?.cancel()
    guard let hostID = draftHostID else { return }
    draftSaveTask = Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(250))
      guard !Task.isCancelled else { return }
      model.store.saveDraft(sessionID: sessionID, hostID: hostID, text: text)
    }
  }
  private func revealLinkedApproval() async {
    guard let aid = DeepLink.consumeApprovalID(sessionID: sessionID) else { return }
    linkedApprovalNotice = nil
    let open = await model.store.approvalStillOpen(sessionID: sessionID, approvalID: aid)
    if open, approvalsOnThisPage.contains(where: { $0.id == aid }) {
      opener.note(.init(.approval, aid))
      openWaitingSheet(.approval)
    } else {
      linkedApprovalNotice = String(localized: "That approval is no longer waiting on the host.")
    }
  }
  private func openPendingSearchSession() {
    guard let target = pendingSearchOpen else { return }
    pendingSearchOpen = nil
    openThreadSessionID = target
  }
  private func openPendingThread() {
    guard let childID = pendingThreadOpen else { return }
    pendingThreadOpen = nil
    openThreadSessionID = childID
  }
  private func openPendingTopicThread() {
    guard let childID = pendingTopicThreadOpen else { return }
    pendingTopicThreadOpen = nil
    openThreadSessionID = childID
  }
  private func runPendingSource() {
    guard let source = pendingSource else { return }
    pendingSource = nil
    switch source {
    case .photos: showingPhotos = true
    case .files: showingFiles = true
    case .camera: showingCamera = true
    case .paste: pasteFromClipboard()
    }
  }
  private enum PhotoDraft {
    case draft(DraftAttachment)
    case refused(String)
  }
  private func importPhotos(_ items: [PhotosPickerItem]) async {
    defer { photoItems = [] }
    var refusals: [String] = []
    for item in items {
      switch await photoDraft(from: item) {
      case .draft(let attachment): model.store.addAttachment(attachment)
      case .refused(let line): refusals.append(line)
      }
    }
    guard let first = refusals.first else { return }
    if refusals.count == 1 {
      model.store.reportComposerFailure(first)
    } else {
      model.store.reportComposerFailure(String(
        format: NSLocalizedString("%1$lld of the %2$lld chosen photos were not added: %3$@", comment: ""),
        refusals.count,
        items.count,
        first))
    }
  }
  private func photoDraft(from item: PhotosPickerItem) async -> PhotoDraft {
    do {
      guard let data = try await item.loadTransferable(type: Data.self) else {
        return .refused(String(localized: "the chosen photo could not be read"))
      }
      let hint = item.supportedContentTypes
        .first { $0.conforms(to: .image) }?
        .preferredMIMEType
      guard let attachment = AttachmentLoader.draft(fromImage: data, mediaTypeHint: hint, name: nil) else {
        return .refused(String(localized: "that photo is in a format this app cannot convert"))
      }
      if let refusal = AttachmentSizeGate.refusal(attachment) { return .refused(refusal) }
      return .draft(attachment)
    } catch {
      return .refused(String(
        format: NSLocalizedString("the chosen photo could not be read: %@", comment: ""),
        error.localizedDescription))
    }
  }
  private func addPasted(_ images: [UIImage]) {
    let result = PasteboardImport.drafts(from: images)
    for draft in result.drafts { model.store.addAttachment(draft) }
    if let refusal = result.refusal { model.store.reportComposerFailure(refusal) }
  }
  private func pasteFromClipboard() {
    guard UIPasteboard.general.hasImages else {
      model.store.reportComposerFailure(String(localized: "the clipboard holds no picture"))
      return
    }
    addPasted(UIPasteboard.general.images ?? [])
  }
  private func importFile(_ url: URL) {
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    if AttachmentMedia.mediaType(for: url) != nil {
      guard let attachment = AttachmentLoader.draft(fromFile: url) else {
        model.store.reportComposerFailure(
        String(
          format: NSLocalizedString("%@ could not be read as an image", comment: ""),
          url.lastPathComponent))
        return
      }
      if let refusal = AttachmentSizeGate.refusal(attachment) {
        model.store.reportComposerFailure(refusal)
        return
      }
      model.store.addAttachment(attachment)
      return
    }
    let size = (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize
    if let size, size > FileAttachmentLimits.maxRawBytes {
      model.store.reportComposerFailure(FileAttachmentError.overSizeLimit.localizedDescription)
      return
    }
    guard let data = try? Data(contentsOf: url) else {
      model.store.reportComposerFailure(String(format: NSLocalizedString("%@ could not be read.", comment: ""), url.lastPathComponent))
      return
    }
    let mime = UTType(filenameExtension: url.pathExtension.lowercased())?.preferredMIMEType ?? "application/octet-stream"
    _ = model.store.addFile(data: data, name: url.lastPathComponent, mediaType: mime)
  }
  private func transcript(runningChildIDs: Set<String>, derived: SessionPageDerived.Value) -> some View {
    let headPlacements = derived.headPlacements
    let heads = derived.heads
    let threadByCallID = derived.threadByCallID
    let layout = derived.layout
    let trailingCards = UISurfaceRowSource.orphanSurfaces(
      store: model.store,
      sessionID: sessionID,
      rows: model.store.transcript)
    let trailingCardKeys = trailingCards.map(\.key)
    return ScrollViewReader { scroll in
      let proxy = TranscriptProxy(scroll: scroll, anchors: layout.anchors)
      let scrollContent = ScrollView {
        ChromeBanners()
          .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { headerHeight = $0 }
        LazyVStack(alignment: .leading, spacing: DS.Space.m) {
          if let provenance = model.store.openSessionProvenance, model.store.historyExplanation == nil {
            Text(provenance).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline().dsLeading()
          }
          if let refusal = model.store.forkRefusal { TopicThreadBlockedLine(reason: refusal.localizedSentence) }
          if let report = threadReport {
            Text(report.localizedSentence).font(DS.Typography.l4).foregroundStyle(DSColor.danger).dsMultiline().dsLeading()
              .accessibilityIdentifier("topic-thread-failed")
          }
          switch TranscriptRender.body(
            rowCount: derived.rowCount,
            status: model.store.historyStatus,
            explanation: model.store.historyExplanation,
            emptyByDesign: model.store.emptyByDesign
          ) {
          case .rows: EmptyView()
          case .empty where !model.store.link.isLive:
            DSEmptyState(icon: .flash, title: "Not connected", detail: "Messages will sync when the host reconnects.") {
              DSActionButton(title: "Reconnect now", role: .primary, icon: .refresh) { model.store.reconnect() }
            }
          case .empty(.loading):
            DSEmptyState(
              icon: .arrowDownCircle,
              title: "Reading this session's history",
              detail: "The host is sending this session's baseline.")
              .accessibilityIdentifier("transcript-loading")
          case .empty(.nothingYet):
            DSEmptyState(icon: .chatLines, title: "No history in this session yet", detail: "Send something below.")
          case .empty(.emptyByDesign):
            DSEmptyState(
              icon: .chatLines,
              title: "No history in this session",
              detail: "This session stored no history of its own.")
          case .empty(.unreadable(let explanation)):
            DSEmptyState(icon: .eyeClosed, title: String(localized: "History is not readable from here"), detail: explanation)
          case .empty(.didNotArrive):
            DSEmptyState(
              icon: .xmarkCircle,
              title: "This session's history did not arrive",
              detail: "Nothing of it is on this phone, so there is nothing to draw here."
            ) {
              DSActionButton(title: "Try again", role: .primary, icon: .refresh) {
                Task { await model.store.refreshTranscript() }
              }
              .disabled(model.store.aligning)
            }
            .accessibilityIdentifier("transcript-unavailable")
          }
          ForEach(layout.visible) { item in
            if let activity = layout.runs[item.id] {
              ActivitySummary(activity: activity, sessionID: sessionID, choices: $activityChoices) {
                workPanel = .activity(activity.id)
              }
              .id(item.id).transition(rowTransition)
            } else {
              TranscriptRow(
                item: item,
                thread: rowThread(for: threadByCallID[item.callID]),
                onToggleThread: { childID in model.store.toggleThread(childID: childID) },
                onOpenPeer: { openThreadSessionID = $0 },
                onDiscardQueued: { row in discardQueuedRow(row) },
                onQuote: { action, selection in
                  addQuote(action, selection, seq: item.seq)
                },
                sessionID: sessionID,
                runningChildIDs: runningChildIDs,
                toolActive: layout.liveIDs.contains(item.id)
              )
              .id(item.id).transition(rowTransition)
              .modifier(
                ForkAtRowMenu(item: item, refusal: model.store.forkRefusal) { seq, summary in
                  startTopicThread(atSeq: seq, summary: summary, entry: .messageRow)
                }
              )
            }
            if let rowHeads = heads[item.id] {
              ForEach(rowHeads) { placement in
                topicThreadHead(placement)
                  .transition(rowTransition)
              }
            }
          }
          ForEach(model.store.queuedBehindTurn) { item in
            TranscriptRow(
              item: item,
              onOpenPeer: { openThreadSessionID = $0 },
              sessionID: sessionID,
              runningChildIDs: runningChildIDs,
              waitsForTurn: true
            )
            .id(item.id).transition(rowTransition)
          }
          ForEach(TopicThreadAnchors.trailing(in: headPlacements)) { placement in
            topicThreadHead(placement)
              .transition(rowTransition)
          }
          ForEach(model.store.unanchoredThreads) { thread in
            SubagentThreadView(
              thread: thread,
              isExpanded: model.store.isThreadExpanded(thread.childID),
              notice: model.store.threadNotice(for: thread.childID),
              isKnownRunning: runningChildIDs.contains(thread.childID),
              onOpenPeer: { openThreadSessionID = $0 },
              onToggle: { model.store.toggleThread(childID: thread.childID) }
            )
            .transition(rowTransition)
          }
          if !trailingCards.isEmpty {
            VStack(alignment: .leading, spacing: DS.Space.m) {
              ForEach(
                trailingCards.map { TailCardAnchor(id: Self.trailingCardAnchor($0.key), card: $0) }
              ) { entry in
                UISurfaceCardView(callID: entry.card.callId, sessionID: sessionID)
                  .id(entry.id)
              }
            }
            .accessibilityElement(children: .contain).accessibilityIdentifier("ui-surface-trailing").transition(rowTransition)
          }
          if !model.store.link.isLive, !model.store.transcript.isEmpty {
            Text("Showing saved messages until the host reconnects.")
              .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline().dsLeading()
          } else if let gap = model.store.transcriptGap, !model.store.aligning {
            TranscriptGapLine(gap: gap)
              .accessibilityIdentifier("transcript-gap").transition(rowTransition)
          }
          if let stall = model.store.turnStall {
            TurnSilenceLine(stall: stall)
              .accessibilityIdentifier("turn-silence").id(Self.turnSilenceAnchor).transition(rowTransition)
          }
        }
        .padding(.horizontal, DS.Metric.contentInset)
        .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .center).padding(.top, DS.Space.m).padding(.bottom, DS.Space.xs)
        .contentShape(Rectangle())
        .simultaneousGesture(TapGesture().onEnded { draftFocus.resign() })
        .frame(minHeight: model.store.transcript.isEmpty ? max(0, viewportHeight - headerHeight) : 0, alignment: .center)
        .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: model.store.transcript.count)
      }
      .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { viewportHeight = $0 }.defaultScrollAnchor(.bottom)
      .scrollDismissesKeyboard(.interactively).accessibilityIdentifier("transcript")
        .sheet(item: $workPanel) { panel in
          switch panel {
          case .files, .changes:
            SessionFilesView(work: derived.work, sessionID: sessionID, initialPanel: panel)
          case .activity(let key):
            if let activity = layout.activity(matching: key) {
              ActivitySheet(activity: activity, sessionID: sessionID) { seq, summary in
                workPanel = nil
                startTopicThread(atSeq: seq, summary: summary, entry: .messageRow)
              }
            } else { Color.clear.onAppear { workPanel = nil } }
          }
        }
      let tracked = applyTranscriptScrollTracking(scrollContent)
      let observed = applyTranscriptHistoryObservers(tracked, proxy: proxy)
      let tailObserved = applyTranscriptTailObservers(observed, proxy: proxy, trailingCardKeys: trailingCardKeys)
      applyTranscriptTurnSheet(tailObserved, proxy: proxy)
    }
  }
  private func applyTranscriptScrollTracking<Content: View>(_ content: Content) -> some View {
    let anchored = content
      .onChange(of: model.store.transcript.count) { _, _ in refreshAnchorsIfNeeded(); syncShowsJump() }
      .onChange(of: model.store.transcript.first?.id) { _, _ in refreshAnchorsIfNeeded() }
      .task { refreshAnchorsIfNeeded() }
      .onScrollPhaseChange { _, phase in
        let moving = phase == .interacting || phase == .decelerating
        if scrollState.operatorScrolling != moving { scrollState.operatorScrolling = moving }
        scrollState.follow.reconcile(atTail: scrollState.atTail, operatorMoving: moving)
        syncShowsJump()
      }
    let tailTracked = anchored
      .onScrollGeometryChange(for: Bool.self) { geometry in
        geometry.contentSize.height - geometry.containerSize.height - geometry.contentOffset.y
          <= Self.tailReach
      } action: { _, value in
        scrollState.atTail = value
        scrollState.follow.reconcile(atTail: value, operatorMoving: scrollState.operatorScrolling)
        syncShowsJump()
      }
      .onScrollGeometryChange(for: Int.self) { geometry in
        let travel = max(1, geometry.contentSize.height - geometry.containerSize.height)
        let progress = min(1, max(0, geometry.contentOffset.y / travel))
        guard !anchors.isEmpty else { return 0 }
        return min(anchors.count - 1, Int(progress * Double(anchors.count)))
      } action: { _, index in
        if scrollState.scrollTurnIndex != index { scrollState.scrollTurnIndex = index }
      }
    return tailTracked
      .onScrollGeometryChange(for: Bool.self) { geometry in
        geometry.contentSize.height > geometry.containerSize.height + 1 && geometry.contentOffset.y <= Self.olderPageReach
      } action: { _, atTop in
        guard atTop, scrollState.passedTopReach else { return }
        Task { await model.store.loadOlderHistory() }
      }
      .onScrollGeometryChange(for: Bool.self) { geometry in
        geometry.contentSize.height > geometry.containerSize.height + 1
      } action: { _, scrollable in
        scrollState.transcriptIsScrollable = scrollable
        if !scrollable { autoLoadEarlierIfNeeded() }
      }
  }
  private func applyTranscriptHistoryObservers<Content: View>(_ content: Content, proxy: TranscriptProxy) -> some View {
    content
      .onChange(of: model.store.historyPrepend) { _, _ in autoLoadEarlierIfNeeded() }
      .onChange(of: model.store.canLoadOlderHistory) { _, _ in autoLoadEarlierIfNeeded() }
      .onScrollGeometryChange(for: Bool.self) { geometry in
        geometry.contentOffset.y > Self.olderPageReach + 200
      } action: { _, belowTop in
        if belowTop, !scrollState.passedTopReach { scrollState.passedTopReach = true }
      }
      .onChange(of: model.store.transcript.count) { oldCount, newCount in
        if model.store.historyPrepend != prependSeen {
          prependSeen = model.store.historyPrepend
          restoreAnchor(proxy)
        } else if newCount > oldCount { scrollToTail(proxy) }
      }
  }
  private func applyTranscriptTailObservers<Content: View>(
    _ content: Content, proxy: TranscriptProxy, trailingCardKeys: [String]
  ) -> some View {
    let primary = content
      .onChange(of: tailPinKey) { previous, current in
        pinTail(proxy, animated: previous.row != current.row)
      }
      .onChange(of: trailingCardKeys) { previous, current in
        guard let added = current.last(where: { !previous.contains($0) }) else { return }
        revealTailCard(added, proxy: proxy)
      }
      .onChange(of: model.store.aligning) { _, _ in
        scrollToTail(proxy)
      }
    return primary
      .onChange(of: approvalPresent) { _, _ in scrollToTail(proxy) }
      .onChange(of: viewportHeight) { _, _ in scrollToTail(proxy) }
      .onChange(of: jumpRequest) { _, _ in scrollToTail(proxy) }
      .onChange(of: showingTurns) { _, showing in
        guard showing else { return }
        turnExcerpts = Self.excerpts(of: anchors, in: model.store.transcript)
        Task { await model.store.loadEntireHistory() }
      }
  }
  private func applyTranscriptTurnSheet<Content: View>(_ content: Content, proxy: TranscriptProxy) -> some View {
    content
      .sheet(isPresented: $showingTurns) {
        TurnListSheet(
          turns: turnAnchors,
          excerpts: turnExcerpts,
          current: currentTurn,
          isLoadingOlder: model.store.loadingEntireHistory,
          canLoadOlder: model.store.canLoadOlderHistory
        ) { anchor in
          showingTurns = false
          scrollState.follow.leave()
          syncShowsJump()
          proxy.scrollTo(anchor.rowID, anchor: .top)
          Task { @MainActor in
            proxy.scrollTo(anchor.rowID, anchor: .top)
            try? await Task.sleep(for: .milliseconds(250))
            proxy.scrollTo(anchor.rowID, anchor: .top)
          }
        }
      }
  }
  private func restoreAnchor(_ proxy: TranscriptProxy) {
    guard let anchor = model.store.historyAnchor else { return }
    proxy.scrollTo(anchor, anchor: .top)
  }
  private struct TailPinKey: Equatable {
    var row: UUID?
    var bytes: Int
    var queued: Int
    var silence: Bool
  }
  private var tailPinKey: TailPinKey {
    let last = model.store.transcript.last
    return TailPinKey(
      row: last?.id,
      bytes: last?.text.utf8.count ?? 0,
      queued: model.store.queuedBehindTurn.count,
      silence: model.store.turnStall != nil)
  }
  private static let turnSilenceAnchor = "turn-silence-tail"
  private func pinTail(_ proxy: TranscriptProxy, animated: Bool) {
    guard model.store.turnStall != nil, scrollState.follow.followsTail, !scrollState.operatorScrolling else {
      scrollToTail(proxy, animated: animated)
      return
    }
    let lastRow = model.store.transcript.last?.id
    revealPageEnd(lastRow: lastRow, card: Self.turnSilenceAnchor, proxy: proxy)
    Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(350))
      guard scrollState.follow.followsTail, !scrollState.operatorScrolling,
            model.store.turnStall != nil else { return }
      revealPageEnd(lastRow: lastRow, card: Self.turnSilenceAnchor, proxy: proxy)
    }
  }
  private func scrollToTail(_ proxy: TranscriptProxy, animated: Bool = true) {
    guard scrollState.follow.followsTail else { return }
    guard let last = model.store.queuedBehindTurn.last ?? model.store.transcript.last else { return }
    if animated {
      withAnimation(DS.Motion.softCross(reduceMotion: reduceMotion)) { proxy.scrollTo(last.id, anchor: .bottom) }
    } else {
      var transaction = Transaction()
      transaction.animation = nil
      transaction.disablesAnimations = true
      withTransaction(transaction) { proxy.scrollTo(last.id, anchor: .bottom) }
    }
  }
  private func revealTailCard(_ key: String, proxy: TranscriptProxy) {
    guard scrollState.follow.followsTail, !scrollState.operatorScrolling else { return }
    let anchor = Self.trailingCardAnchor(key)
    let lastRow = model.store.transcript.last?.id
    revealPageEnd(lastRow: lastRow, card: anchor, proxy: proxy)
    Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(350))
      guard scrollState.follow.followsTail, !scrollState.operatorScrolling else { return }
      revealPageEnd(lastRow: lastRow, card: anchor, proxy: proxy)
    }
  }
  private func revealPageEnd(lastRow: UUID?, card: String, proxy: TranscriptProxy) {
    let ask = {
      if let lastRow { proxy.scrollTo(lastRow, anchor: .bottom) }
      proxy.scrollTo(card, anchor: .top)
    }
    if reduceMotion {
      ask()
    } else {
      withAnimation(DS.Motion.softCross(reduceMotion: false)) { ask() }
    }
  }
  private struct TailCardAnchor: Identifiable {
    let id: String
    let card: UISurfaceRowSource.TailCard
  }
  private static func trailingCardAnchor(_ key: String) -> String { "tail-surface:" + key }
  private var rowTransition: AnyTransition { reduceMotion ? .opacity : .opacity.combined(with: .offset(y: DS.Space.s)) }
  private var approvalPresent: Bool { !approvalsOnThisPage.isEmpty }
  private var transientKey: String {
    "\(model.store.aligning)|\(approvalPresent)|\(waitingQuestions.isEmpty)"
      + "|\(model.store.historyExplanation ?? "")|\(model.store.olderHistoryNote ?? "")"
  }
  private func composer(steps: [PlanStep]) -> some View {
    VStack(spacing: DS.Space.xs) {
      waitingStrip
      transcriptControls
      if let failure = model.store.composerError {
        DSBanner(
          kind: .failure,
          failure: DSFailure(text: failure),
          dismiss: DSBanner.Dismiss(
            identifier: "composer-error-dismiss",
            accessibilityLabel: "Dismiss this error"
          ) { model.store.clearComposerError() }
        )
        .dsBannerTransition(reduceMotion: reduceMotion)
      }
      VStack(spacing: DS.Space.xs) {
        if !steps.isEmpty { SessionChecklist(steps: steps).id(sessionID) }
        if !quotes.isEmpty {
          ProseQuoteStrip(
            quotes: quotes,
            goesToNewThread: quotesOpenThread,
            onRemove: { id in
              quotes.removeAll { $0.id == id }
              if quotes.isEmpty { quotesOpenThread = false }
            },
            onToggleTarget: { quotesOpenThread = false }
          )
        }
        if !model.store.pendingAttachments.isEmpty {
          DraftAttachmentStrip(
            attachments: model.store.pendingAttachments,
            isEnabled: attachmentsEnabled
          ) { id in
            model.store.removeAttachment(id: id)
          }
        }
        if !model.store.pendingFiles.isEmpty {
          DraftFileStrip(
            files: model.store.pendingFiles,
            isEnabled: !model.store.stagingFiles
          ) { id in
            model.store.removeFile(id: id)
          }
        }
        ComposerDraftArea(
          box: draft,
          isEditable: model.store.selectedSessionID != nil,
          focus: draftFocus,
          onPasteImages: { images in
            guard attachmentsEnabled else {
              model.store.reportComposerFailure(String(localized: "attachments wait for the running turn to end"))
              return
            }
            addPasted(images)
          }
        )
        controlBar
      }
      .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.xs).dsGlass(.composer, cornerRadius: DS.Radius.panel)
      .overlay(alignment: .topLeading) {
        ZStack(alignment: .topLeading) {
          ComposerSlashOverlay(
            box: draft,
            commandsAvailable: model.store.commandsAvailable,
            cap: slashPanelCap,
            reduceMotion: reduceMotion,
            onPick: { item in completeDraft(with: item) }
          )
          ComposerReferenceOverlay(
            sessionID: sessionID,
            workspaceRoot: referenceWorkspaceRoot,
            box: draft,
            cap: slashPanelCap,
            reduceMotion: reduceMotion
          )
        }
      }
      statusLine
    }
    .dsControlTrack().frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .frame(maxWidth: .infinity, alignment: .center).padding(.top, 0).padding(.bottom, DS.Space.l).layoutPriority(1)
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: model.store.turnRunning)
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: model.store.pendingAttachments.count)
  }
  private var controlBar: some View {
    ComposerControlBar(
      permission: permissionChip,
      model: modelChip,
      permissionEnabled: permissionControlsEnabled,
      modelEnabled: modelControlsEnabled,
      onAdd: { sheet = .attachments },
      onPermission: { sheet = .permissions },
      onModel: { sheet = .models }
    ) {
      DSIconButton(
        icon: .plus,
        accessibilityLabel: "Attach an image",
        slot: DS.Metric.composerSlot,
        glyph: DS.Metric.composerGlyph
      ) { sheet = .attachments }
      .disabled(!attachmentsEnabled)
    } trailing: {
      HStack(spacing: DS.Space.xxs) {
        if draftFocus.isEditing {
          DSIconButton(
            icon: .arrowDown,
            accessibilityLabel: "Hide the keyboard",
            tint: DSColor.supporting,
            slot: DS.Metric.composerSlot,
            glyph: DS.Metric.composerGlyph
          ) { draftFocus.resign() }
          .transition(stopTransition)
        }
        if model.store.turnRunning {
          DSActionButton(
            title: "Stop",
            role: .destructive,
            icon: .square,
            iconOnly: true,
            onGlass: true,
            accessibilityLabel: "Interrupt turn",
            glyph: DS.Metric.composerGlyph,
            slot: DS.Metric.composerSlot
          ) {
            Task { await model.store.interrupt() }
          }
          .transition(stopTransition)
        }
        ComposerSendKey(
          box: draft,
          sessionSelected: model.store.selectedSessionID != nil,
          carriesOtherContent: !model.store.pendingAttachments.isEmpty || !model.store.pendingFiles.isEmpty || !quotes.isEmpty,
          running: model.store.turnRunning,
          staging: model.store.stagingFiles,
          onSend: { send() }
        )
      }
    }
    .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: draftFocus.isEditing)
  }
  private var statusLine: some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      if showsPairingNote {
        Button {
          showingPairing = true
        } label: {
          HStack(spacing: DS.Space.xs) {
            Text("This phone is not paired. Mode changes stay locked until it pairs; a draft and the pictures pasted into it are kept on this phone.")
              .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).multilineTextAlignment(.leading).dsMultiline()
            Spacer(minLength: DS.Space.xs)
            Text("Pair").font(DS.Typography.l4.weight(.semibold)).foregroundStyle(DSColor.accentText).fixedSize()
          }
          .dsLeading().contentShape(Rectangle())
        }
        .buttonStyle(.plain).accessibilityLabel(String(localized: "This phone is not paired. Pair it to control the host."))
        .accessibilityHint(String(localized: "Opens the pairing screen"))
      }
      UsageLine(totals: usageReadings) { showingUsage = true }
    }
    .padding(.horizontal, DS.Space.m)
  }
  private static let unsupportedPermissionChip = PermissionChipData(name: String(localized: "Mode"), isCustom: false)
  private static let unsupportedModelChip = ModelChipData(shortName: String(localized: "Model"), effortName: nil)
  private var permissionChip: PermissionChipData {
    guard !model.store.permissionSupport.isRefused,
          let permissions = model.store.permissions else { return Self.unsupportedPermissionChip }
    return PermissionChipData(name: permissions.current.displayName, isCustom: permissions.current.isCustom)
  }
  private var modelChip: ModelChipData {
    guard !model.store.modelSupport.isRefused, let catalog = model.store.models else { return Self.unsupportedModelChip }
    return ModelChipData(shortName: catalog.current.shortName, effortName: catalog.currentEffortName)
  }
  private var sessionTitle: String { SessionHeader.name(hostName) }
  private func runningSubagents(_ run: SessionRun) -> Int { run.runningSubagentIDs(of: sessionID).count }
  private var usageReadings: UsageTotals {
    let history = model.store.transcriptUsage
    return history.isEmpty ? model.store.usage : history
  }
  private func threadsMenuTitle(_ run: SessionRun) -> String {
    let running = runningSubagents(run)
    return running > 0 ? String(localized: "Subagent runs (\(running))") : String(localized: "Subagent runs")
  }
  private var jobsMenuTitle: String {
    let active = model.jobs.activeCount
    return active > 0 ? String(localized: "Background jobs (\(active))") : String(localized: "Background jobs")
  }
  private var topicThreadsMenuTitle: String {
    let count = model.store.topicThreads(for: sessionID).count
    return count > 0 ? String(localized: "Topic threads (\(count))") : String(localized: "Topic threads")
  }
  private func topicThreadHead(_ placement: TopicThreadPlacement) -> some View {
    TopicThreadHead(thread: placement.thread, label: threadLabel(placement.thread), anchorMissing: placement.anchorMissing) {
      openThreadSessionID = placement.thread.id
    }
  }
  private func threadLabel(_ thread: TopicThread) -> String? {
    if let named = model.store.titles[thread.id]?.trimmingCharacters(in: .whitespacesAndNewlines),
       !named.isEmpty
    { return named }
    return thread.title
  }
  private struct ForkAtRowMenu: ViewModifier {
    let item: TranscriptItem
    let refusal: SessionForkRefusal?
    let fork: (Int, String?) -> Void
    @ViewBuilder func body(content: Content) -> some View {
      if item.kind == .assistant {
        content
      } else {
        content.contextMenu {
          if let seq = item.seq {
            Button("Start a thread from here") { fork(seq, item.text) }
              .disabled(refusal != nil)
            if let refusal { Text(refusal.localizedSentence) }
          }
        }
      }
    }
  }
  private func addQuote(_ action: ProseQuoteAction, _ selection: String, seq: Int?) {
    let passage = selection.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !passage.isEmpty else { return }
    quotes.append(ProseQuote(seq: seq, text: passage))
    quotesOpenThread = (action == .newThread)
    draftFocus.focus()
  }
  private func startTopicThread(atSeq: Int?, summary: String?, entry: SessionForkEntry) {
    threadReport = nil
    Task { @MainActor in
      let outcome = await model.store.startTopicThread(atSeq: atSeq, summary: summary, entry: entry)
      switch outcome {
      case .forked(let thread): openThreadSessionID = thread.id
      case .notForked(let refusal): threadReport = refusal
      }
    }
  }
  private var hostName: String? {
    let named = model.store.titles[sessionID]?.trimmingCharacters(in: .whitespacesAndNewlines)
    guard let named, !named.isEmpty else { return nil }
    return named
  }
  private var workspaceShort: String? {
    let path = model.store.sessions.first { $0.id == sessionID }?.workspacePath
    return Roster.workspaceShortName(path)
  }
  private func sessionAccessibilityTitle(_ running: String?) -> String {
    let identity = String(format: NSLocalizedString("%1$@, session %2$@", comment: ""), sessionTitle, sessionID)
    guard let running else { return identity }
    return String(format: NSLocalizedString("%@, %@", comment: ""), identity, NSLocalizedString(running, comment: ""))
  }
  private var isLocked: Bool { !model.store.link.isLive || !model.store.paired || model.store.selectedSessionID == nil }
  private var attachmentsEnabled: Bool { model.store.selectedSessionID != nil && !model.store.turnRunning }
  private var filesSourceEnabled: Bool {
    model.store.selectedSessionID != nil && !model.store.stagingFiles && (attachmentsEnabled || model.store.promptFilesAvailable)
  }
  private var referenceWorkspaceRoot: String? {
    model.store.sessions.first(where: { $0.id == sessionID })?.workspacePath
  }
  private var permissionControlsEnabled: Bool {
    !isLocked && !model.store.turnRunning && !model.store.permissionSupport.isRefused
  }
  private var modelControlsEnabled: Bool { !isLocked && !model.store.modelSupport.isRefused }
  private func send() {
    let text = draft.text
    if !quotes.isEmpty, model.store.selectedSessionID != sessionID {
      model.store.reportComposerFailure(
        String(localized: "this page is no longer the open session; send again from the conversation it shows"))
      return
    }
    guard quotesOpenThread, !quotes.isEmpty else {
      Task {
        let composed = ProseQuoteComposition.prompt(quotes, question: text) ?? text
        if await model.store.send(composed) {
          draftSaveTask?.cancel()
          draft.text = ""
          draft.cursorUTF16 = 0
          if let hostID = draftHostID { model.store.clearDraft(sessionID: sessionID, hostID: hostID) }
          quotes = []
          quotesOpenThread = false
        }
      }
      return
    }
    guard model.store.pendingAttachments.isEmpty else {
      model.store.reportComposerFailure(String(localized: "a new thread's first question carries no attachments"))
      return
    }
    let pending = quotes
    Task { @MainActor in
      let outcome = await model.store.startProseQuoteThread(
        pending,
        question: text,
        summary: TopicThread.summary(from: pending.first?.text),
        entry: .proseQuote
      )
      switch outcome {
      case .started(let thread):
        draft.text = ""
        quotes = []
        quotesOpenThread = false
        openThreadSessionID = thread.id
      case .promptRefused(let thread, let report):
        draft.text = ""
        quotes = []
        quotesOpenThread = false
        openThreadSessionID = thread.id
        model.store.reportComposerFailure(report)
      case .notForked(let refusal): threadReport = refusal
      case .nothingToSend: break
      }
    }
  }
  private func discardQueuedRow(_ row: TranscriptItem) {
    guard let entry = model.store.outbox.last(where: {
      $0.text == row.text && ($0.failure != nil) == (row.delivery == .failed)
    }) else { return }
    withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { model.store.discardOutboxEntry(id: entry.id) }
  }
  private var showsPairingNote: Bool { !model.store.paired }
  private var stopTransition: AnyTransition { reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.9)) }
  @ViewBuilder private func earlierEntry(_ entry: EarlierHistory.Entry) -> some View {
    HStack(spacing: DS.Space.s) {
      switch entry {
      case .nothingToLoad: EmptyView()
      case .loading:
        ProgressView().controlSize(.mini)
        if !dynamicTypeSize.isAccessibilitySize {
          Text("Loading earlier messages").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
        }
      case .loadEarlier:
        if !dynamicTypeSize.isAccessibilitySize {
          Text("Earlier messages").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
            .accessibilityHidden(true)
        }
        Button("Load earlier") {
          Task { await model.store.loadOlderHistory() }
        }
        .font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.accent).buttonStyle(.plain).lineLimit(1)
        .accessibilityLabel(String(localized: "Load earlier messages"))
        .accessibilityHint(String(localized: "The messages above the ones on screen are not loaded"))
        .accessibilityIdentifier("load-earlier")
      }
    }
    .accessibilityIdentifier("earlier-messages")
  }
  private func autoLoadEarlierIfNeeded() {
    guard EarlierHistory.shouldAutoLoad(
      canLoadOlder: model.store.canLoadOlderHistory,
      isLoading: model.store.loadingOlderHistory,
      isScrollable: scrollState.transcriptIsScrollable ?? true,
      automaticPages: automaticOlderPages) else { return }
    automaticOlderPages += 1
    Task { await model.store.loadOlderHistory() }
  }
  @ViewBuilder private var transcriptControls: some View {
    let earlier = EarlierHistory.entry(
      canLoadOlder: model.store.canLoadOlderHistory,
      isLoading: model.store.loadingOlderHistory)
    let showsEarlier = earlier != .nothingToLoad
    let showsTurns = !turnAnchors.isEmpty
    let showsCommands = model.store.commandsAvailable
    if showsEarlier || showsTurns || showsJump || showsCommands {
      HStack(spacing: DS.Space.xs) {
        if showsEarlier { earlierEntry(earlier) }
        Spacer(minLength: 0)
        if showsTurns {
          DSIconButton(icon: .list, accessibilityLabel: "Jump to a turn") { showingTurns = true }
        }
        if showsJump {
          DSIconButton(icon: .navArrowDown, accessibilityLabel: "Jump to the latest") {
            scrollState.follow.follow()
            showsJump = false
            jumpRequest += 1
          }
          .transition(.opacity)
        }
      }
      .frame(minHeight: DS.Metric.tapTarget)
      .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: showsJump)
      .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: turnAnchors.count)
    }
  }
  private var slashPanelCap: CGFloat { DS.Metric.commandPanelHeight(for: widthClass) }
  private var slashQuery: String? {
    ComposerSlashOverlay.query(in: draft.text, commandsAvailable: model.store.commandsAvailable)
  }
  private func completeDraft(with item: SlashCommandItem) {
    if slashQuery != nil {
      draft.text = item.line + " "
      return
    }
    if draft.text.isEmpty || draft.text.hasSuffix(" ") || draft.text.hasSuffix("\n") {
      draft.text += item.line
    } else { draft.text += " " + item.line }
  }
  private static func excerpts(of anchors: [TurnAnchor], in rows: [TranscriptItem]) -> [UUID: String] {
    guard !anchors.isEmpty, !rows.isEmpty else { return [:] }
    var result: [UUID: String] = [:]
    var anchorIndex = 0
    var current: TurnAnchor?
    var personText: String?
    var anyText: String?
    result.reserveCapacity(anchors.count)
    for rowIndex in rows.indices {
      if anchorIndex < anchors.count, anchors[anchorIndex].rowIndex == rowIndex {
        if let current { result[current.rowID] = personText ?? anyText ?? "" }
        current = anchors[anchorIndex]
        personText = nil
        anyText = nil
        anchorIndex += 1
      }
      if personText != nil { continue }
      let row = rows[rowIndex]
      if anyText != nil, row.author != .person { continue }
      let trimmed = row.displayText.prefix(240).trimmingCharacters(in: .whitespacesAndNewlines)
      guard !trimmed.isEmpty else { continue }
      if anyText == nil { anyText = trimmed }
      if row.author == .person { personText = trimmed }
    }
    if let current { result[current.rowID] = personText ?? anyText ?? "" }
    return result
  }
  private var turnAnchors: [TurnAnchor] { anchors }
  private func refreshAnchorsIfNeeded() {
    let rows = model.store.transcript
    let shape = AnchorShape(count: rows.count, firstID: rows.first?.id, lastTurn: rows.last?.turn)
    let shrank = shape.count < anchorsBuiltFrom.count
    let rebased = shape.firstID != anchorsBuiltFrom.firstID
    let gainedPrompt = shape.count > anchorsBuiltFrom.count && rows[anchorsBuiltFrom.count...].contains { $0.kind == .user }
    let gainedTurn = shape.count > anchorsBuiltFrom.count && shape.lastTurn != anchorsBuiltFrom.lastTurn
    guard shrank || rebased || gainedPrompt || gainedTurn else { return }
    anchorsBuiltFrom = shape
    let built = TurnAnchors.anchors(of: rows)
    anchors = built
    turnExcerpts = showingTurns ? Self.excerpts(of: built, in: rows) : [:]
  }
  private var currentTurn: TurnAnchor? {
    guard !anchors.isEmpty else { return nil }
    return anchors[min(anchors.count - 1, max(0, scrollState.scrollTurnIndex))]
  }
}
private struct ComposerDraftArea: View {
  let box: ComposerDraft
  let isEditable: Bool
  let focus: ComposerDraftFocus
  let onPasteImages: ([UIImage]) -> Void
  var body: some View {
    let text = box.text
    ZStack(alignment: .topLeading) {
      if text.isEmpty {
        Text("Send a message or create a task; enter / to call commands and skills").font(DS.Typography.l1)
          .foregroundStyle(DSColor.tertiaryLabel).lineLimit(2).dsMultiline().padding(.horizontal, DS.Space.m)
          .padding(.top, ComposerDraftField.textInset).allowsHitTesting(false).accessibilityHidden(true)
      }
      ComposerDraftField(
        text: Binding(get: { text }, set: { box.text = $0 }),
        placeholder: "Send a message or create a task; enter / to call commands and skills",
        isEditable: isEditable,
        focus: focus,
        cursorUTF16: box.cursorUTF16,
        onCursorChange: { offset in
          if box.cursorUTF16 != offset { box.cursorUTF16 = offset }
        },
        onPasteImages: onPasteImages
      )
    }
  }
}
private struct ComposerSlashOverlay: View {
  @Environment(AppModel.self) private var model
  let box: ComposerDraft
  let commandsAvailable: Bool
  let cap: CGFloat
  let reduceMotion: Bool
  let onPick: (SlashCommandItem) -> Void
  var body: some View {
    let query = Self.query(in: box.text, commandsAvailable: commandsAvailable)
    Group {
      if let query {
        SlashCommandPanel(
          catalog: model.store.commands,
          failure: model.store.commandFailure,
          height: cap,
          query: query
        ) { item in
          onPick(item)
        }
        .frame(height: cap, alignment: .bottom).offset(y: -cap - DS.Space.xxs)
        .transition(reduceMotion ? .opacity : .opacity.combined(with: .offset(y: DS.Space.s)))
      }
    }
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: query != nil)
    .task(id: query != nil) {
      guard query != nil else { return }
      await model.store.loadCommands()
    }
  }
  static func query(in text: String, commandsAvailable: Bool) -> String? {
    guard commandsAvailable, text.hasPrefix("/") else { return nil }
    let term = text.dropFirst()
    guard !term.contains(where: { $0 == " " || $0.isNewline }) else { return nil }
    return String(term)
  }
}
private struct ComposerSendKey: View {
  let box: ComposerDraft
  let sessionSelected: Bool
  let carriesOtherContent: Bool
  let running: Bool
  var staging: Bool = false
  let onSend: () -> Void
  var body: some View {
    DSActionButton(
      title: "Send",
      role: .primary,
      icon: running ? .clock : .send,
      iconOnly: true,
      onGlass: true,
      glyph: DS.Metric.composerGlyph,
      slot: DS.Metric.composerSlot,
      bare: true
    ) { onSend() }
    .accessibilityValue(running ? String(localized: "Queued after this turn") : "").disabled(!canSend || staging)
  }
  private var canSend: Bool {
    Self.canSend(text: box.text, sessionSelected: sessionSelected, carriesOther: carriesOtherContent)
  }
  static func canSend(text: String, sessionSelected: Bool, carriesOther: Bool) -> Bool {
    guard sessionSelected else { return false }
    return !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || carriesOther
  }
}
struct ApprovalCard: View {
  @Environment(AppModel.self) private var model
  let prompt: SessionStore.ApprovalPrompt
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      HStack(spacing: DS.Space.s) {
        DSGlyph(.handBrake, size: 15).foregroundStyle(DSStatusRole.warning.color).accessibilityHidden(true)
        Text(prompt.toolName.isEmpty ? String(localized: "Approval requested") : prompt.toolName).font(DS.Typography.l1Title)
          .foregroundStyle(DSColor.onSurface)
      }
      Text(prompt.summary).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).dsMultiline()
      if let reason = prompt.reason?.trimmingCharacters(in: .whitespacesAndNewlines), !reason.isEmpty, reason != prompt.summary {
        Text(reason).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
      }
      if prompt.callID != nil || prompt.createdAt != nil {
        HStack(spacing: DS.Space.s) {
          if let callID = prompt.callID {
            Text(callID).font(DS.Typography.l4.monospaced()).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
          }
          Spacer(minLength: 0)
          if let createdAt = prompt.createdAt {
            Text(DSRelativeTime.string(Date(timeIntervalSince1970: createdAt / 1000))).font(DS.Typography.l4)
              .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
          }
        }
      }
      HStack(spacing: DS.Space.s) {
        DSActionButton(title: "Allow once", role: .primary, onGlass: true) {
          Task { await model.store.resolveApproval(ProtocolV1.ApprovalDecision.allowedOnce, id: prompt.id) }
        }
        .accessibilityIdentifier("approval-allow-" + prompt.id)
        DSActionButton(title: "Reject", role: .secondary, onGlass: true) {
          Task { await model.store.resolveApproval(ProtocolV1.ApprovalDecision.rejected, id: prompt.id) }
        }
        .accessibilityIdentifier("approval-reject-" + prompt.id)
      }
    }
    .padding(DS.Space.m).dsLeading().dsContentSurface(DS.Radius.card)
    .accessibilityIdentifier("approval-card-" + prompt.id)
  }
}
struct ApprovalSheet: View {
  let approvals: [SessionStore.ApprovalPrompt]
  @Environment(\.dismiss) private var dismiss
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    VStack(spacing: DS.Space.s) {
      HStack(spacing: DS.Space.s) {
        Text("Approval").font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
        if approvals.count > 1 {
          DSBadge(text: String(approvals.count), role: .accent).accessibilityIdentifier("approval-sheet-count")
        }
        Spacer(minLength: DS.Space.s)
        DSIconButton(icon: .xmark, accessibilityLabel: "Close the approval") { dismiss() }
      }
      ScrollView {
        LazyVStack(spacing: DS.Space.m) {
          ForEach(approvals) { prompt in
            ApprovalCard(prompt: prompt)
          }
        }
        .frame(maxWidth: DS.Metric.contentColumn(for: widthClass)).frame(maxWidth: .infinity)
      }
      .scrollBounceBehavior(.basedOnSize)
    }
    .padding(.horizontal, DS.Space.l).padding(.top, DS.Space.m)
    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top).dsCanvas().accessibilityElement(children: .contain)
  }
}
extension SessionDetailView {
  func rowThread(for thread: SubagentThread?) -> RowThread? {
    guard let thread else { return nil }
    return RowThread(
      thread: thread,
      isExpanded: model.store.isThreadExpanded(thread.childID),
      notice: model.store.threadNotice(for: thread.childID)
    )
  }
}
struct TranscriptRow: View {
  let item: TranscriptItem
  var thread: RowThread?
  var onToggleThread: (String) -> Void = { _ in }
  var onOpenPeer: ((String) -> Void)?
  var onDiscardQueued: (TranscriptItem) -> Void = { _ in }
  var onQuote: (ProseQuoteAction, String) -> Void = { _, _ in }
  var isCompact: Bool = false
  var sessionID: String = ""
  var runningChildIDs: Set<String> = []
  var waitsForTurn: Bool = false
  var toolActive = true
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  @State private var expandedByHand: Bool?
  @State private var follows = ScrollFollow()
  var body: some View {
    if let task = item.task {
      TaskMessageRow(task: task, text: item.text, time: item.time, onOpenPeer: onOpenPeer)
    } else if let notice = item.jobNotice {
      JobNoticeRow(notice: notice, time: item.time)
    } else if let card = item.card {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        if let thread {
          SubagentThreadView(
            thread: thread.thread,
            isExpanded: thread.isExpanded,
            notice: thread.notice,
            isKnownRunning: runningChildIDs.contains(thread.thread.childID),
            onOpenPeer: onOpenPeer,
            onToggle: { onToggleThread(thread.thread.childID) }
          )
        }
        // Keep the spawning tool accessible without a second card while its run is folded.
        if thread?.isExpanded ?? true {
          ToolCallRowCard(card: card, callID: item.callID, sessionID: sessionID, active: toolActive)
        }
      }
    } else if let context = InjectedContext.parse(item.text, sourceKind: item.sourceKind) {
      ContextBlockRow(context: context)
    } else {
      let author: TranscriptItem.Author =
        item.task == nil && (item.sourceKind == "user" || item.sourceKind == "user-approval")
        ? .person
        : item.author
      if item.kind == .user && author == .person {
        HStack(spacing: 0) {
          Spacer(minLength: DS.Space.xl)
          prose(author: author, isPersonBubble: true)
            .frame(maxWidth: DS.Metric.bubbleMaxWidth(for: widthClass), alignment: .trailing)
        }
      } else {
        prose(author: author, isPersonBubble: false)
          .frame(maxWidth: DS.Metric.readableMeasure(for: widthClass), alignment: .leading)
      }
    }
  }
  private func prose(author: TranscriptItem.Author, isPersonBubble: Bool) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      if isCompact {
        metaLine(author: author)
      } else if isCollapsible {
        Button {
          expandedByHand = !isExpanded
        } label: { header(showsChevron: true, author: author, isPersonBubble: isPersonBubble) }
        .buttonStyle(.plain)
        .accessibilityHint(
          isExpanded
            ? String(localized: "Collapses the reasoning")
            : String(localized: "Expands the reasoning"))
      } else { header(showsChevron: false, author: author, isPersonBubble: isPersonBubble) }
      if !item.attachmentList.isEmpty { MessageAttachmentRow(attachments: item.attachmentList) }
      if !item.displayText.isEmpty, isExpanded {
        if item.isLiveThought {
          ActivityWindow(running: true, follows: $follows) { bodyText }
            .accessibilityIdentifier("live-thought-window")
        } else { bodyText }
      }
      if let delivery = item.delivery {
        deliveryLine(delivery)
      } else if waitsForTurn { waitingBehindTurnLine }
    }
    .padding(.horizontal, isPersonBubble ? DS.Space.m : 0)
    .padding(.vertical, isCompact && isOneShortLine ? DS.Space.s : DS.Space.m)
    .background {
      if isPersonBubble {
        RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous).fill(DSColor.accentSoft)
      }
    }
  }
  private var bodyText: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      ForEach(Array(OffloadedImages.segments(of: item.displayText).enumerated()), id: \.offset) { _, segment in
        switch segment {
        case .text(let run): prose(run)
        case .image(let image): OffloadedImageCard(image: image)
        }
      }
    }
  }
  private func deliveryLine(_ delivery: TranscriptItem.Delivery) -> some View {
    let isRefusal = delivery == .failed
    return queueLine(
      glyph: isRefusal ? DSStatusRole.danger.symbol : .clock,
      tint: isRefusal ? DSStatusRole.danger.textColor : DSColor.secondaryLabel,
      sentence: deliveryText(delivery),
      spoken: deliveryAccessibilityText(delivery)
    ) {
      if isRefusal {
        DSIconButton(
          icon: .trash,
          accessibilityLabel: "Discard this prompt from the queue",
          tint: DSStatusRole.danger.textColor
        ) { onDiscardQueued(item) }
        .accessibilityIdentifier("outbox-discard")
      }
    }
  }
  private var waitingBehindTurnLine: some View {
    queueLine(
      glyph: .clock,
      tint: DSColor.secondaryLabel,
      sentence: Self.waitsForTurnText,
      spoken: Self.waitsForTurnText,
      identifier: "queued-behind-turn"
    ) { EmptyView() }
  }
  static let waitsForTurnText = String(localized: "Queued. It goes after this turn.")
  private func queueLine<Trailing: View>(
    glyph: Iconoir,
    tint: Color,
    sentence: String,
    spoken: String,
    identifier: String = "",
    @ViewBuilder trailing: () -> Trailing
  ) -> some View {
    HStack(alignment: .center, spacing: DS.Space.xs) {
      HStack(alignment: .firstTextBaseline, spacing: DS.Space.xs) {
        DSGlyph(glyph, size: 13).foregroundStyle(tint).dsOpticalMark(.l4).accessibilityHidden(true)
        Text(sentence).font(DS.Typography.l4.weight(.semibold)).foregroundStyle(tint).dsMultiline().accessibilityLabel(spoken)
          .accessibilityIdentifier(identifier)
      }
      .dsLeading()
      trailing()
    }
  }
  private func deliveryText(_ delivery: TranscriptItem.Delivery) -> String {
    switch delivery {
    case .queued: return String(localized: "Queued. It goes out when the link comes back.")
    case .failed: return item.deliveryFailure ?? String(localized: "The host refused this prompt.")
    }
  }
  private func deliveryAccessibilityText(_ delivery: TranscriptItem.Delivery) -> String {
    switch delivery {
    case .queued: return String(localized: "Queued. It goes out when the link comes back.")
    case .failed: return String(localized: "Not sent.") + " " + deliveryText(delivery)
    }
  }
  private var isCollapsible: Bool { item.kind == .reasoning }
  private var isOneShortLine: Bool { !item.text.contains("\n") && item.text.count <= 72 }
  private func metaLine(author: TranscriptItem.Author) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      roleTag(author: author)
      if let stamp = item.time, stamp > 0 {
        Text(DSRelativeTime.string(Date(timeIntervalSince1970: stamp / 1000))).font(DS.Typography.l4)
          .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      }
      if item.streaming { ProgressView().controlSize(.mini).dsOpticalMark(.l4) }
      Spacer(minLength: DS.Space.xs)
      if isCollapsible {
        Button {
          expandedByHand = !isExpanded
        } label: {
          DSFoldChevron(isOpen: isExpanded)
            .frame(minWidth: DS.Metric.tapTarget, minHeight: DS.Metric.tapTarget, alignment: .trailing)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(isExpanded ? String(localized: "Hide this reasoning") : String(localized: "Show this reasoning"))
      }
    }
  }
  private var isExpanded: Bool { item.isExpanded(byOperator: expandedByHand) }
  private func header(showsChevron: Bool, author: TranscriptItem.Author, isPersonBubble: Bool) -> some View {
    HStack(spacing: DS.Space.s) {
      if isPersonBubble { Spacer(minLength: 0) }
      roleTag(author: author)
      streamMarker
      if !item.header.isEmpty {
        Text(item.header).font(DS.Typography.l2.monospaced()).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      }
      if showsChevron {
        Spacer(minLength: DS.Space.s)
        DSFoldChevron(isOpen: isExpanded).animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: isExpanded)
          .accessibilityHidden(true)
      }
    }
    .contentShape(Rectangle())
  }
  private var streamMarker: some View {
    ProgressView().controlSize(.mini).opacity(item.streaming ? 1 : 0).accessibilityHidden(true)
  }
  @ViewBuilder private func roleTag(author: TranscriptItem.Author) -> some View {
    switch item.kind {
    case .user, .assistant:
      HStack(spacing: DS.Space.xs) {
        DSGlyph(author.glyph, size: 13)
        Text(NSLocalizedString(author.label, comment: "")).font(DS.Typography.meta.weight(.semibold)).tracking(0.4)
      }
      .foregroundStyle(author == .person ? DSStatusRole.accent.textColor : DSColor.supporting).padding(.horizontal, DS.Space.s)
      .padding(.vertical, DS.Space.xxs + 1).background(author == .person ? DSColor.accentSoft : DSColor.surface2, in: Capsule())
      .accessibilityLabel(NSLocalizedString(author.label, comment: ""))
    default:
      if let mark = roleMark { DSGlyph(mark.symbol, size: 13).foregroundStyle(mark.color).accessibilityHidden(true) }
      Text(label).font(DS.Typography.l2).foregroundStyle(roleColor)
    }
  }
  private var label: String {
    switch item.kind {
    case .user: return String(localized: "you")
    case .assistant: return String(localized: "agent")
    case .reasoning: return String(localized: "reasoning")
    case .toolCall: return String(localized: "tool call")
    case .toolResult: return String(localized: "tool result")
    case .notice: return String(localized: "notice")
    }
  }
  private var roleColor: Color {
    switch item.kind {
    case .user: return DSStatusRole.accent.textColor
    case .assistant: return DSColor.onSurface
    case .reasoning: return DSColor.tertiaryLabel
    case .toolCall: return DSColor.supporting
    case .toolResult: return item.isError ? DSStatusRole.danger.textColor : DSColor.supporting
    case .notice: return DSStatusRole.warning.textColor
    }
  }
  private var roleMark: (symbol: Iconoir, color: Color)? {
    switch item.kind {
    case .reasoning: return (.atom, DSColor.tertiaryLabel)
    case .toolResult where item.isError: return (DSStatusRole.danger.symbol, DSStatusRole.danger.color)
    default: return nil
    }
  }
  @ViewBuilder private func prose(_ text: String) -> some View {
    if item.kind == .assistant {
      markdownProse(text)
    } else {
      Text(text).font(bodyFont)
        .foregroundStyle(item.kind == .reasoning ? DSColor.secondaryLabel : DSColor.onSurface)
        .textSelection(.enabled).dsLeading()
    }
  }
  private func markdownProse(_ text: String) -> some View {
    DSProseBlocksView(text, level: .l1, streaming: item.streaming) { action, selection in
      onQuote(action, selection)
    }
  }
  private var bodyFont: Font {
    switch item.kind {
    case .user, .assistant, .notice: return DS.Typography.l1
    case .toolCall, .toolResult: return DS.Typography.l2.monospaced()
    case .reasoning: return DS.Typography.l3
    }
  }
}
struct ContextBlockRow: View {
  let context: InjectedContext
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @AppStorage("WhaleContextBlocks") private var displayRaw = HostContextDisplay.standard.rawValue
  @State private var isExpanded = false
  private var display: HostContextDisplay { HostContextDisplay(stored: displayRaw) }
  var body: some View {
    Group {
      if display.drawsSurface {
        if display.allowsBody { foldable } else { summary }
      }
    }
    .onChange(of: display) { isExpanded = false }
  }
  private var foldable: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Button {
        isExpanded.toggle()
      } label: { foldedLine }
      .buttonStyle(.plain).accessibilityIdentifier(context.accessibilityIdentifier).accessibilityLabel(readableLabel)
      .accessibilityValue(isExpanded ? String(localized: "expanded") : String(localized: "collapsed"))
      .accessibilityHint(
        isExpanded
          ? String(localized: "Host context. Collapses it.")
          : String(localized: "Host context. Expands it in full.")
      )
      if isExpanded {
        Text(context.body).font(DS.Typography.l2.monospaced()).foregroundStyle(DSColor.supporting).textSelection(.enabled)
          .dsLeading()
      }
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m).dsContentSurface(DS.Radius.card)
  }
  private var summary: some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
        DSGlyph(context.kind.glyph, size: 13).foregroundStyle(DSColor.tertiaryLabel).dsOpticalMark(.l3)
        Text(NSLocalizedString(context.title, comment: "")).font(DS.Typography.l2).foregroundStyle(DSColor.supporting)
          .lineLimit(1).layoutPriority(1)
        Spacer(minLength: DS.Space.s)
      }
      if let line = display.secondaryLine(for: context) {
        Text(line).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(2).dsLeading()
      }
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m).dsContentSurface(DS.Radius.card)
    .accessibilityElement(children: .ignore).accessibilityIdentifier(context.accessibilityIdentifier)
    .accessibilityLabel(readableLabel).accessibilityValue(display.secondaryLine(for: context) ?? "")
    .accessibilityAddTraits(.isStaticText)
  }
  private var foldedLine: some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      header
      if let skill = context.skill, !skill.description.isEmpty {
        Text(skill.description).font(DS.Typography.meta).foregroundStyle(DSColor.tertiaryLabel).lineLimit(2).dsLeading()
      }
    }
    .contentShape(Rectangle())
  }
  private var header: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      DSGlyph(context.kind.glyph, size: 13).foregroundStyle(DSColor.tertiaryLabel).dsOpticalMark(.l3)
      Text(NSLocalizedString(context.title, comment: "")).font(DS.Typography.chip).foregroundStyle(DSColor.supporting)
        .lineLimit(1).layoutPriority(1)
      if context.skill == nil {
        Text(context.summary).font(DS.Typography.meta).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      }
      Spacer(minLength: DS.Space.s)
      if display.showsChevron {
        DSFoldChevron(isOpen: isExpanded, tone: .tertiaryLabel).dsOpticalMark(.l3)
          .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: isExpanded).accessibilityHidden(true)
      }
    }
    .contentShape(Rectangle())
  }
  private var readableLabel: String {
    guard let skill = context.skill, !skill.description.isEmpty else { return NSLocalizedString(context.title, comment: "") }
    return String(
      format: NSLocalizedString("%1$@. %2$@", comment: ""),
      NSLocalizedString(context.title, comment: ""),
      skill.description)
  }
}
private extension InjectedContext.Kind {
  var glyph: Iconoir {
    switch self {
    case .workspaceInstructions: return .folder
    case .runtimeContext, .modelSelection: return .cpu
    case .skillsCatalog, .skillContent: return .sparks
    case .toolList: return .terminal
    case .workingContext: return .clock
    case .workingDirectory: return .mapPin
    case .compactionCheckpoint: return .bookStack
    case .repeatToolReminder: return .repeatIcon
    case .planMode: return .list
    case .systemReminder: return .settings
    }
  }
}
private struct TaskMessageRow: View {
  let task: TaskMessage
  let text: String
  let time: Double?
  var onOpenPeer: ((String) -> Void)?
  @State private var expanded = false
  @Environment(AppModel.self) private var model
  var body: some View {
    SubagentDisclosure(
      isExpanded: expanded, identifier: "task-row-\(task.kind.rawValue)",
      peerID: task.peerSessionID, onOpenPeer: onOpenPeer, onToggle: { expanded.toggle() }
    ) {
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.xs) {
          DSGlyph(direction.symbol, size: 13).dsOpticalMark(.l4).accessibilityHidden(true)
          Text(direction.label).lineLimit(1)
          if task.isMerged {
            DSBadge(text: "\(task.count) messages", role: .accent)
              .accessibilityLabel(String(localized: "\(task.count) messages folded into one row"))
              .accessibilityIdentifier("task-row-count")
          }
          Spacer(minLength: DS.Space.xs)
          if let stamp = time, stamp > 0 {
            Text(DSRelativeTime.string(Date(timeIntervalSince1970: stamp / 1000))).lineLimit(1)
          }
        }
        .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
        if let peer = task.peerSessionID, !peer.isEmpty {
          Text(subagentTitle(peer, in: model.store)).font(DS.Typography.l2)
            .foregroundStyle(DSColor.supporting).lineLimit(1).truncationMode(.middle)
        }
      }
    } details: {
      DSMarkdown(task.isNotice ? SubagentClosingPreview.closingMessage(in: text) : text, level: .l3)
        .foregroundStyle(DSColor.onSurface)
    }
  }
  private var direction: (label: String, symbol: Iconoir) {
    switch task.kind {
    case .relay: return (String(localized: "From a subagent"), .arrowDownLeft)
    case .sent: return (String(localized: "To a subagent"), .arrowUpRight)
    case .notice: return (String(localized: "Subagent stopped"), .checkCircle)
    }
  }
}
private struct JobNoticeRow: View {
  let notice: JobNotice
  let time: Double?
  private enum Layout {
    static let padding = DS.Space.m
    static let headToSubject = DS.Space.s
    static let subjectToState = DS.Space.xs
  }
  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      head
      Text(notice.subject).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).textSelection(.enabled)
        .dsMultiline().dsLeading().padding(.top, Layout.headToSubject)
      if showsState {
        state
          .padding(.top, Layout.subjectToState)
      }
    }
    .padding(Layout.padding).dsLeading().dsContentSurface(DS.Radius.card).accessibilityIdentifier("job-notice-row")
  }
  private var head: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.xs) {
      DSGlyph(.terminal, size: 13).foregroundStyle(DSColor.tertiaryLabel).dsOpticalMark(.l4).accessibilityHidden(true)
      Text("Background job").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      Spacer(minLength: DS.Space.s)
      if let stamp = time, stamp > 0 {
        Text(DSRelativeTime.string(Date(timeIntervalSince1970: stamp / 1000))).font(DS.Typography.l4)
          .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      }
    }
  }
  private var showsState: Bool { notice.status != nil || !(notice.detail ?? "").isEmpty }
  private var state: some View {
    DSMetaLine {
      if let status = notice.status {
        DSStatusDot(
          role: status.statusRole,
          label: NSLocalizedString(status.word, comment: ""),
          showsLabel: false,
          size: .small)
          .accessibilityHidden(true)
        Text(NSLocalizedString(status.word, comment: "")).foregroundStyle(status.statusRole.textColor)
      }
      if let detail = notice.detail, !detail.isEmpty { Text(detail).foregroundStyle(DSColor.secondaryLabel) }
    }
    .font(DS.Typography.l3).accessibilityElement(children: .combine)
  }
}
private struct OffloadedImageCard: View {
  let image: OffloadedImage
  var body: some View {
    HStack(alignment: .top, spacing: DS.Space.s) {
      DSGlyph(.mediaImage, size: 13).foregroundStyle(DSColor.supporting)
        .frame(width: DS.Metric.lineNumberColumn, height: DS.Metric.lineNumberColumn)
        .background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous))
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(image.fileName).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.middle)
        if !image.detailText.isEmpty { Text(image.detailText).font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel) }
        Text(image.directory).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.middle)
      }
      Spacer(minLength: DS.Space.s)
    }
    .padding(DS.Space.s).dsLeading()
    .background(DSColor.surface2.opacity(0.55), in: RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous))
    .accessibilityElement(children: .combine)
    .accessibilityLabel(String(localized: "Image \(image.fileName), \(image.detailText)"))
  }
}
private struct TurnListSheet: View {
  let turns: [TurnAnchor]
  let excerpts: [UUID: String]
  let current: TurnAnchor?
  let isLoadingOlder: Bool
  let canLoadOlder: Bool
  let onPick: (TurnAnchor) -> Void
  var body: some View {
    NavigationStack {
      ScrollViewReader { proxy in
        ScrollView {
          LazyVStack(spacing: 0) {
            ForEach(turns, id: \.rowID) { turn in
              let excerpt = excerpts[turn.rowID] ?? ""
              Button {
                onPick(turn)
              } label: {
                HStack(alignment: .top, spacing: DS.Space.m) {
                  Text("\(turn.turn + 1)").font(DS.Typography.l4.monospaced()).foregroundStyle(DSColor.tertiaryLabel)
                    .frame(width: DS.Metric.turnColumn, alignment: .trailing).padding(.top, DS.Space.xxs)
                  VStack(alignment: .leading, spacing: DS.Space.xxs) {
                    Text(excerpt.isEmpty ? String(localized: "Turn \(turn.turn + 1)") : excerpt).font(DS.Typography.l1)
                      .foregroundStyle(DSColor.onSurface).lineLimit(2).multilineTextAlignment(.leading)
                    if isCurrent(turn) { Text("Reading now").font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel) }
                  }
                  Spacer(minLength: 0)
                }
                .padding(.vertical, DS.Space.m).frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
              }
              .buttonStyle(.plain).accessibilityLabel(String(localized: "Turn \(turn.turn + 1)"))
              .accessibilityValue(isCurrent(turn) ? String(localized: "Reading now") : "")
              if turn.rowID != turns.last?.rowID { Divider().padding(.leading, DS.Metric.turnColumn + DS.Space.m) }
            }
            if isLoadingOlder {
              HStack(spacing: DS.Space.s) {
                ProgressView().controlSize(.small)
                Text("Reading older turns…").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
              }
              .dsLeading().padding(.vertical, DS.Space.m).accessibilityElement(children: .combine)
            } else if canLoadOlder {
              Text("Older turns are still on the host.").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
                .dsLeading().padding(.vertical, DS.Space.m)
            }
          }
          .padding(.horizontal, DS.Metric.contentInset)
        }
        .task { openOnCurrent(proxy) }
      }
      .navigationTitle(turns.count == 1 ? "1 turn" : "\(turns.count) turns")
      .navigationBarTitleDisplayMode(.inline)
    }
    .presentationDetents([.medium, .large])
  }
  private func isCurrent(_ turn: TurnAnchor) -> Bool { turn.rowID == current?.rowID }
  private func openOnCurrent(_ proxy: ScrollViewProxy) {
    guard let current, current.rowID != turns.first?.rowID else { return }
    proxy.scrollTo(current.rowID, anchor: .center)
    Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(60))
      proxy.scrollTo(current.rowID, anchor: .center)
    }
  }
}
private struct TurnSilenceLine: View {
  let stall: TurnWatch.TurnStall
  @Environment(AppModel.self) private var model
  var body: some View {
    let line = TurnWatchText.line(stall)
    DSBanner(
      kind: .action,
      failure: DSFailure(title: NSLocalizedString(line.title, comment: ""), detail: Self.detail(stall)),
      action: DSBanner.Action(title: NSLocalizedString(line.interrupt, comment: ""), identifier: "turn-silence-interrupt") {
        Task { await model.store.interrupt() }
      },
      secondaryAction: DSBanner.Action(
        title: NSLocalizedString(line.reconnect, comment: ""),
        identifier: "turn-silence-reconnect"
      ) { model.store.reconnect() },
      dismiss: DSBanner.Dismiss(
        identifier: "turn-silence-dismiss",
        accessibilityLabel: NSLocalizedString(line.dismiss, comment: "")
      ) { model.store.acknowledgeTurnSilence() }
    )
  }
  private static func detail(_ stall: TurnWatch.TurnStall) -> String {
    let silence = clock(stall.silence)
    switch stall.phase {
    case .waitingForFirstOutput:
      return String(format: NSLocalizedString("The turn was accepted and nothing has come back for %@.", comment: ""), silence)
    default:
      return String(
        format: NSLocalizedString("Nothing has arrived for %@, and the host has not ended this turn.", comment: ""),
        silence)
    }
  }
  private static func clock(_ duration: Duration) -> String {
    let total = Int(duration.components.seconds)
    return String(format: "%d:%02d", total / 60, total % 60)
  }
}
private struct TranscriptGapLine: View {
  let gap: SessionStore.TranscriptGap
  @Environment(AppModel.self) private var model
  var body: some View {
    let text = TranscriptRender.gap(gap)
    DSBanner(
      kind: text.action == nil ? .notice : .action,
      failure: DSFailure(
        title: NSLocalizedString(text.title, comment: ""),
        detail: NSLocalizedString(text.detail, comment: "")),
      action: text.action.map { label in
        DSBanner.Action(title: NSLocalizedString(label, comment: "")) {
          Task { await model.store.refreshTranscript() }
        }
      }
    )
  }
}
private extension TranscriptItem.Author {
  var glyph: Iconoir {
    switch self {
    case .person: return .user
    case .agent: return .sparks
    case .tool: return .terminal
    case .host: return .settings
    }
  }
}
private extension SessionForkRefusal {
  var localizedSentence: String {
    guard let template else { return sentence }
    return String(
      format: NSLocalizedString(template, comment: ""),
      arguments: arguments.map { NSLocalizedString($0, comment: "") as CVarArg }
    )
  }
}

private struct ComposerReferenceOverlay: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  let workspaceRoot: String?
  let box: ComposerDraft
  let cap: CGFloat
  let reduceMotion: Bool

  var body: some View {
    let token = FileMentionGrammar.activeToken(in: box.text, cursorUTF16: box.cursorUTF16)
    Group {
      if let token, model.store.fileReferencesAvailable {
        panel(token: token)
          .frame(height: cap, alignment: .bottom)
          .offset(y: -cap - DS.Space.xxs)
          .transition(reduceMotion ? .opacity : .opacity.combined(with: .offset(y: DS.Space.s)))
          .task(id: taskKey(token: token)) {
            _ = await model.store.loadFileReferences(query: token.query, sessionID: sessionID)
          }
      }
    }
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: token != nil)
  }

  private func taskKey(token: ActiveMentionToken) -> String {
    sessionID + "|" + (token.quoted ? "q" : "u") + "|" + token.query
  }

  @ViewBuilder private func panel(token: ActiveMentionToken) -> some View {
    VStack(alignment: .leading, spacing: 0) {
      HStack(spacing: DS.Space.s) {
        Text(headerTitle(token: token)).font(DS.Typography.l4.monospaced())
          .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
        if model.store.fileReferencesLoading { ProgressView().controlSize(.mini).accessibilityHidden(true) }
        Spacer(minLength: 0)
      }
      .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.s)
      if let error = model.store.fileReferencesError, !model.store.fileReferencesLoading {
        Text(error).font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).lineLimit(2)
          .padding(.horizontal, DS.Space.m).padding(.bottom, DS.Space.xs)
      } else if model.store.fileReferenceCandidates.isEmpty && !model.store.fileReferencesLoading {
        Text("No matching files in this workspace").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
          .padding(.horizontal, DS.Space.m).padding(.bottom, DS.Space.s)
      }
      ScrollView {
        LazyVStack(spacing: 0) {
          ForEach(Array(model.store.fileReferenceCandidates.enumerated()), id: \.offset) { entry in
            candidateRow(candidate: entry.element, index: entry.offset, token: token)
          }
        }
      }
      .scrollIndicators(.visible)
    }
    .frame(maxHeight: cap, alignment: .top)
    .dsContentSurface(DS.Radius.panel)
    .accessibilityElement(children: .contain).accessibilityIdentifier("reference-panel")
  }

  private func headerTitle(token: ActiveMentionToken) -> String {
    token.quoted ? "@\"" + token.query : "@" + token.query
  }

  private func candidateRow(candidate: FileReferenceCandidate, index: Int, token: ActiveMentionToken) -> some View {
    HStack(spacing: DS.Space.xs) {
      Button { choose(candidate) } label: {
        HStack(spacing: DS.Space.s) {
          DSGlyph(candidate.kind == .directory ? .folder : .page, size: 15)
            .foregroundStyle(DSColor.supporting).frame(width: DS.Metric.iconGlyph)
          VStack(alignment: .leading, spacing: DS.Space.xxs) {
            Text(candidate.kind == .directory ? candidate.name + "/" : candidate.name)
              .font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.middle)
            if !candidate.parentPath.isEmpty {
              Text(candidate.parentPath).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.middle)
            }
          }
          Spacer(minLength: 0)
        }
        .contentShape(Rectangle())
      }
      .buttonStyle(.plain)
      if candidate.kind == .directory {
        Button { settle(candidate) } label: {
          Text("Insert").font(DS.Typography.l4.weight(.semibold)).foregroundStyle(DSColor.accentText)
            .frame(minWidth: DS.Metric.tapTarget, minHeight: DS.Metric.tapTarget)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(String(localized: "Insert folder path into the draft"))
        .accessibilityIdentifier("reference-folder-insert-" + String(index))
      }
    }
    .padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.tapTarget)
    .accessibilityIdentifier("reference-item-" + String(index))
  }

  private func choose(_ candidate: FileReferenceCandidate) {
    if candidate.kind == .directory {
      guard let result = FileMentionGrammar.drill(candidate: candidate, in: box.text, cursorUTF16: box.cursorUTF16) else { return }
      box.cursorUTF16 = result.cursorUTF16
      box.text = result.text
    } else {
      settle(candidate)
    }
  }

  private func settle(_ candidate: FileReferenceCandidate) {
    guard let result = FileMentionGrammar.insertAbsoluteMention(
      candidate: candidate, workspaceRoot: workspaceRoot, in: box.text, cursorUTF16: box.cursorUTF16
    ) else {
      model.store.reportComposerFailure(String(localized: "That path cannot be written as a mention."))
      return
    }
    box.cursorUTF16 = result.cursorUTF16
    box.text = result.text
  }
}

private struct SessionQueueSheet: View {
  @Environment(AppModel.self) private var model
  let sessionID: String
  @State private var editingItemID: String?
  @State private var editingText = ""
  @State private var actingItemID: String?

  private var items: [SessionQueueItem] {
    model.store.sessionQueue?.sessionID == sessionID ? model.store.sessionQueue?.items ?? [] : []
  }

  var body: some View {
    DSSheetScaffold(title: "Message queue") {
      List {
        if let snapshot = model.store.sessionQueue, snapshot.sessionID == sessionID {
          Section {
            HStack {
              Text(snapshot.running ? "Session is running" : "Session is idle").foregroundStyle(DSColor.secondaryLabel)
              Spacer()
              if model.store.queueEditAvailable {
                Button("Resume queue") {
                  Task { _ = await model.store.resumeSessionQueue(sessionID: sessionID) }
                }
                .accessibilityIdentifier("queue-resume")
              }
            }
          }
        }
        if let error = model.store.queueError {
          Section { Text(error).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel) }
        }
        Section {
          if model.store.queueLoading && items.isEmpty {
            ProgressView().accessibilityIdentifier("queue-loading")
          } else if items.isEmpty {
            Text("No queued messages for this session.").foregroundStyle(DSColor.tertiaryLabel)
          } else {
            ForEach(Array(items.enumerated()), id: \.offset) { entry in
              queueRow(entry.element)
            }
          }
        }
      }
      .task { _ = await model.store.refreshSessionQueue(sessionID: sessionID) }
    }
    .accessibilityIdentifier("session-queue-sheet")
  }

  @ViewBuilder private func queueRow(_ item: SessionQueueItem) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      if editingItemID == item.itemID {
        TextField("Message text", text: $editingText, axis: .vertical).lineLimit(2...8)
        HStack(spacing: DS.Space.m) {
          Button("Save") {
            let newText = editingText
            Task {
              let ok = await model.store.updateQueueItem(sessionID: sessionID, itemID: item.itemID, action: .edit(text: newText))
              if ok { editingItemID = nil; editingText = "" }
            }
          }
          .disabled(editingText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || actingItemID != nil)
          .accessibilityIdentifier("queue-edit-save")
          Button("Cancel", role: .cancel) { editingItemID = nil; editingText = "" }
        }
      } else {
        Text(item.text).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline()
        HStack(spacing: DS.Space.m) {
          Text(item.placement).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
          Spacer(minLength: DS.Space.s)
          if model.store.queueEditAvailable {
            Button("Edit") { editingItemID = item.itemID; editingText = item.text }
              .font(DS.Typography.l3)
              .disabled(actingItemID != nil)
              .accessibilityIdentifier("queue-edit")
            Button("Remove", role: .destructive) {
              actingItemID = item.itemID
              Task {
                _ = await model.store.updateQueueItem(sessionID: sessionID, itemID: item.itemID, action: .remove)
                actingItemID = nil
              }
            }
            .font(DS.Typography.l3).disabled(actingItemID != nil)
            .accessibilityIdentifier("queue-remove")
          }
        }
      }
    }
    .padding(.vertical, DS.Space.xxs)
  }
}

private struct GlobalSearchSheet: View {
  @Environment(AppModel.self) private var model
  let onOpen: (String) -> Void
  @State private var query = ""
  @State private var archived: GlobalSearchArchived = .exclude
  @State private var page: GlobalSearchPage?
  @State private var loading = false
  @State private var searchError: String?
  @State private var generation = 0
  @State private var searchTask: Task<Void, Never>?

  var body: some View {
    DSSheetScaffold(title: "Search all sessions") {
      VStack(spacing: 0) {
        HStack(spacing: DS.Space.s) {
          TextField("Search sessions", text: $query)
            .textFieldStyle(.roundedBorder).autocorrectionDisabled()
            .accessibilityIdentifier("global-search-input")
          Picker("Archived", selection: $archived) {
            Text("Active").tag(GlobalSearchArchived.exclude)
            Text("All").tag(GlobalSearchArchived.include)
            Text("Archived only").tag(GlobalSearchArchived.only)
          }
          .pickerStyle(.menu).accessibilityIdentifier("global-search-archived")
        }
        .padding(.horizontal, DS.Space.l).padding(.bottom, DS.Space.s)
        if let searchError {
          Text(searchError).font(DS.Typography.l4).foregroundStyle(DSStatusRole.danger.textColor)
            .dsLeading().padding(.horizontal, DS.Space.l).padding(.bottom, DS.Space.xs)
        }
        if let page, !page.available {
          Text("Search index is not enabled on this host.").font(DS.Typography.l4)
            .foregroundStyle(DSColor.secondaryLabel).dsLeading().padding(.horizontal, DS.Space.l)
        }
        List {
          if let results = page?.items, !results.isEmpty {
            ForEach(Array(results.enumerated()), id: \.offset) { entry in
              Button { onOpen(entry.element.sessionID) } label: {
                VStack(alignment: .leading, spacing: DS.Space.xxs) {
                  Text(entry.element.title ?? model.store.titles[entry.element.sessionID] ?? String(localized: "Untitled session"))
                    .font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1)
                  Text(entry.element.snippet).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).lineLimit(3).dsMultiline()
                }
              }
              .accessibilityIdentifier("global-search-result-" + String(entry.offset))
            }
          }
          if let page, page.hasMore, page.nextCursor != nil {
            Button(loading ? "Searching…" : "Load more") { runSearch(reset: false) }
              .disabled(loading).accessibilityIdentifier("global-search-more")
          } else if loading {
            ProgressView()
          }
        }
        .listStyle(.plain)
      }
      .onChange(of: query) { _, _ in runSearch(reset: true, debounce: true) }
      .onChange(of: archived) { _, _ in runSearch(reset: true) }
      .onDisappear { searchTask?.cancel() }
    }
  }

  private func runSearch(reset: Bool, debounce: Bool = false) {
    searchTask?.cancel()
    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { page = nil; searchError = nil; loading = false; generation &+= 1; return }
    let cursor = reset ? nil : page?.nextCursor
    if reset { page = nil }
    loading = true
    searchError = nil
    searchTask = Task { @MainActor in
      if debounce { try? await Task.sleep(for: .milliseconds(300)) }
      guard !Task.isCancelled else { return }
      generation &+= 1
      let token = generation
      do {
        let result = try await model.store.globalSearch(
          query: trimmed, archived: archived == .exclude ? nil : archived, limit: GlobalSearchRequest.defaultLimit, cursor: cursor)
        guard !Task.isCancelled, token == generation else { return }
        if reset || page == nil {
          page = result
        } else if let existing = page {
          page = GlobalSearchPage(
            items: existing.items + result.items, hasMore: result.hasMore, available: result.available,
            complete: result.complete, nextCursor: result.nextCursor)
        }
        loading = false
      } catch {
        guard !Task.isCancelled, token == generation else { return }
        searchError = error.localizedDescription
        loading = false
      }
    }
  }
}
