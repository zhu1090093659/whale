@preconcurrency import ActivityKit
import Foundation
import Observation
import RemoteKit
@MainActor
@Observable
final class ActivityDriver {
  static let shared = ActivityDriver()
  private static let abandonWindow: TimeInterval = 15 * 60
  private struct Slot {
    let card: Card
    var lastState: SessionActivityState
    var needsFreshRender: Bool
    var verified: Bool
    var lastChangeAt: Date
    var leftAt: Date?
    var token: String?
    var tokenTask: Task<Void, Never>?
  }
  private var store: SessionStore?
  private var log = EventLog()
  private var jobsProvider: @MainActor () -> [JobView] = { [] }
  private(set) var reach: SessionActivityReach = .unknown
  private var lastAnsweredAt: Date?
  private var slots: [String: Slot] = [:]
  private var retiring: [String: Card] = [:]
  private struct ReceiptNotice {
    let receipt: ActionReceipt
    let until: Date
  }
  private var receipts: [String: ReceiptNotice] = [:]
  private var receiptTask: Task<Void, Never>?
  private var abandoned: [String: SessionActivityState] = [:]
  private var cardStore: ObjectIdentifier?
  private var watch = WatchBinding()
  private var reconciling = false
  private var pendingReason: String?
  private var abandonTask: Task<Void, Never>?
  private var loggedDisabled = false
  private static let livenessInterval: Duration = .seconds(30)
  private var livenessTask: Task<Void, Never>?
  private var lastTurnRunning = false
  private var turnEdgeReads = 0
  private var turnRetryTask: Task<Void, Never>?
  var liveActivityTokensChanged: (([PushRegistration.LiveActivityToken]) -> Void)?
  private init() {}
  func start(
    store: SessionStore,
    log: EventLog,
    jobs: @escaping @MainActor () -> [JobView] = { [] }
  ) {
    self.store = store
    self.log = log
    self.jobsProvider = jobs
    guard ActivityAuthorizationInfo().areActivitiesEnabled else {
      if !loggedDisabled {
        loggedDisabled = true
        log.write("LIVE", "Live Activities are off for Whale; no card will be started")
      }
      return
    }
    loggedDisabled = false
    adoptKeptCards()
    armWatch()
    publishLiveActivityTokens()
    scheduleReconcile(reason: "start")
  }
  func showStopReceipt(_ receipt: ActionReceipt, for sessionID: String, now: Date = Date()) {
    receipts[sessionID] = ReceiptNotice(receipt: receipt, until: now.addingTimeInterval(ActionReceiptCard.window))
    log.write(
      "LIVE",
      "the read-back of a stop for \(sessionID.suffix(8)) is on the card for " + "\(Int(ActionReceiptCard.window))s")
    scheduleReconcile(reason: "stop read-back")
  }
  func stop() {
    abandonTask?.cancel()
    abandonTask = nil
    turnRetryTask?.cancel()
    turnRetryTask = nil
    livenessTask?.cancel()
    livenessTask = nil
    receiptTask?.cancel()
    receiptTask = nil
    watch.disarm()
    store = nil
    jobsProvider = { [] }
    let ending = slots
    slots.removeAll()
    abandoned.removeAll()
    receipts.removeAll()
    cardStore = nil
    reach = .unknown
    lastAnsweredAt = nil
    for slot in ending.values {
      slot.tokenTask?.cancel()
      Task { await slot.card.end(nil, dismissalPolicy: .immediate) }
    }
    publishLiveActivityTokens()
    guard !ending.isEmpty else { return }
    log.write("LIVE", "ended \(ending.count) card(s) because the driver was stopped")
  }
  private func armWatch() {
    guard let observed = store else { return }
    guard watch.needsArming(for: observed) else { return }
    watch.armed(observed)
    withObservationTracking {
      _ = observed.sessions
      _ = observed.questions
      _ = observed.link
      _ = observed.selectedSessionID
      _ = observed.turnRunning
    } onChange: { [weak self] in
      Task { @MainActor in
        self?.watch.release(observed)
        self?.scheduleReconcile(reason: "facts changed")
      }
    }
  }
  private func scheduleReconcile(reason: String) {
    pendingReason = reason
    guard !reconciling else { return }
    reconciling = true
    Task { @MainActor in
      while let why = self.pendingReason {
        self.pendingReason = nil
        self.armWatch()
        await self.reconcile(reason: why)
      }
      self.armWatch()
      self.reconciling = false
    }
  }
  private func reconcile(reason: String) async {
    guard let store else { return }
    guard ActivityAuthorizationInfo().areActivitiesEnabled else {
      if !loggedDisabled {
        loggedDisabled = true
        log.write("LIVE", "Live Activities were switched off; the cards are left to the system")
      }
      return
    }
    loggedDisabled = false
    var facts = connectionFacts(for: store)
    let runningNow = SessionRun(
      sessions: facts.sessions,
      liveTurnSessionID: facts.liveTurnSessionID,
      subagentRunningChildIDs: facts.subagentRunningChildIDs,
      jobs: facts.jobs
    ).runningIDs.count
    let onCard = slots.keys.sorted().first.map { sessionID in
      String(SessionActivity.state(for: sessionID, from: facts, asOf: Date()).runningCount)
    }
    log.write(
      "LIVE",
      "reconcile \(reason): cards=\(slots.count) live=\(cardedSessions.count) "
        + "oncard=\(onCard ?? "-") running=\(runningNow) link \(facts.link.label)")
    await pullRosterForTurn(store: store, facts: &facts)
    if let cardStore, cardStore != ObjectIdentifier(store) {
      for sessionID in Array(slots.keys) { await finish(sessionID, with: nil, policy: .immediate, reason: "host replaced") }
      reach = .unknown
      lastAnsweredAt = nil
      return
    }
    await pruneCardsTheSystemTookDown()
    await settleRetiring()
    await refreshReach(store: store)
    facts = connectionFacts(for: store)
    verifiedAdoptedCards(store: store)
    let now = Date()
    receipts = receipts.filter { $0.value.until > now }
    for sessionID in Array(slots.keys).sorted() {
      await keepOrEnd(sessionID, facts: facts, store: store, now: now, reason: reason)
    }
    forgetSuppressionsThatAreOver(facts: facts, now: now)
    if facts.link.isLive, retiring.isEmpty, !store.rosterIsCached {
      let starting = SessionActivity.starting(from: facts, existing: cardedSessions, capacity: SessionActivity.cardCapacity)
      for sessionID in starting {
        if let quiet = abandoned[sessionID],
           quiet.saysTheSame(as: SessionActivity.state(for: sessionID, from: facts, asOf: now)) { continue }
        guard let row = facts.sessions.first(where: { $0.id == sessionID }) else { continue }
        await begin(for: row, names: store.titles, facts: facts, now: now)
      }
    }
    rearmAbandonCheck()
    armLivenessCheck()
    rearmReceiptCheck()
  }
  private func pullRosterForTurn(store: SessionStore, facts: inout SessionActivityFacts) async {
    if store.turnRunning != lastTurnRunning {
      lastTurnRunning = store.turnRunning
      turnEdgeReads = 2
    }
    guard turnEdgeReads > 0, facts.link.isLive else { return }
    guard SessionActivity.rosterNeededForTurn(
      turnRunning: store.turnRunning,
      selectedSessionID: store.selectedSessionID,
      sessions: facts.sessions,
      cardedSessions: cardedSessions) else { return }
    turnEdgeReads -= 1
    await store.refreshSessions()
    facts = connectionFacts(for: store)
    log.write("LIVE", "the turn edge asked the roster again: \(facts.sessions.count) row(s)")
    if turnEdgeReads > 0, facts.link.isLive,
       SessionActivity.rosterNeededForTurn(
         turnRunning: store.turnRunning,
         selectedSessionID: store.selectedSessionID,
         sessions: facts.sessions,
         cardedSessions: cardedSessions) { armTurnRetry() }
  }
  private func connectionFacts(for store: SessionStore) -> SessionActivityFacts {
    SessionActivityFacts(
      sessions: store.sessions,
      questions: store.questions,
      link: store.link,
      liveTurnSessionID: store.turnRunning ? store.selectedSessionID : nil,
      subagentRunningChildIDs: Set(
        store.threads.threads.filter { $0.state == .running }.map(\.childID)),
      jobs: jobsProvider(),
      names: store.titles,
      reach: reach)
  }
  private func armTurnRetry() {
    guard turnRetryTask == nil else { return }
    turnRetryTask = Task { @MainActor [weak self] in
      try? await Task.sleep(for: .milliseconds(1200))
      guard let self, !Task.isCancelled else { return }
      self.turnRetryTask = nil
      self.scheduleReconcile(reason: "turn edge retry")
    }
  }
  private func keepOrEnd(
    _ sessionID: String,
    facts: SessionActivityFacts,
    store: SessionStore,
    now: Date,
    reason: String
  ) async {
    guard let card = slots[sessionID]?.card else { return }
    let reading = SessionActivity.state(for: sessionID, from: facts, asOf: now)
    let onRoster = facts.sessions.contains { $0.id == sessionID }
    let receipt = receipts[sessionID]?.receipt
    let state = receipt.map {
      ActionReceiptCard.state(reading, receipt: $0, name: card.attributes.displayName)
    } ?? reading
    let showingReceipt = receipt != nil && state.phase != .unreachable
    if !state.isLiveClaim || !onRoster, !showingReceipt {
      if state.phase == .unreachable {
        log.write(
          "LIVE",
          "ended the card for \(sessionID.suffix(8)): the host stopped answering; it says "
            + "\(state.statusLine) (\(state.phase.rawValue))")
      }
      await finish(
        sessionID, with: state, policy: .immediate,
        reason: state.phase == .unreachable ? "the host stopped answering" : reason)
      return
    }
    guard slots[sessionID]?.verified == true else { return }
    if state.isLiveClaim, onRoster {
      trackPresence(sessionID: sessionID, open: store.selectedSessionID, now: now)
      if isAbandoned(sessionID, now: now) {
        abandoned[sessionID] = slots[sessionID]?.lastState
        await finish(sessionID, with: nil, policy: .immediate, reason: "abandoned")
        return
      }
    }
    if slots[sessionID]?.lastState.saysTheSame(as: state) != true || slots[sessionID]?.needsFreshRender == true {
      slots[sessionID]?.needsFreshRender = false
      slots[sessionID]?.lastState = state
      slots[sessionID]?.lastChangeAt = now
      await card.update(ActivityContent(state: state, staleDate: now.addingTimeInterval(SessionActivity.freshWindow)))
      log.write("LIVE", "card for \(sessionID.suffix(8)) now says \(state.statusLine) (\(state.phase.rawValue))")
    }
  }
  private func forgetSuppressionsThatAreOver(facts: SessionActivityFacts, now: Date) {
    for sessionID in Array(abandoned.keys) {
      let state = SessionActivity.state(for: sessionID, from: facts, asOf: now)
      let onRoster = facts.sessions.contains { $0.id == sessionID }
      if !state.isLiveClaim || !onRoster { abandoned[sessionID] = nil }
    }
  }
  private func refreshReach(store: SessionStore) async {
    let now = Date()
    if store.link.isLive {
      lastAnsweredAt = now
      reach = .answered(now)
      return
    }
    let previous = reach
    reach = HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: lastAnsweredAt, lastRound: previous)
    guard !slots.isEmpty,
          HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: lastAnsweredAt, lastRound: previous)
    else { return }
    let answer = await HostLiveness.round { await self.askByDial(store: store) }
    guard let current = self.store, current === store else { return }
    if let answeredAt = answer.answeredAt { lastAnsweredAt = answeredAt }
    reach = answer
    log.write("LIVE", "host probe: " + answer.label + " after " + String(HostLiveness.attemptsPerRound)
      + " forced dial(s); link " + store.link.label)
  }
  private func askByDial(store: SessionStore) async -> HostAnswer {
    let before = store.linkFailure
    store.reconnect(reason: "host probe")
    let deadline = Date().addingTimeInterval(HostLiveness.handshakeDeadline)
    while Date() < deadline {
      if store.link.isLive { return .answered }
      if Task.isCancelled { return .inconclusive }
      if let failure = store.linkFailure, failure != before {
        log.write("LIVE", "host probe dial failed: \(failure.summary)")
        return HostAnswer(kind: failure.kind)
      }
      try? await Task.sleep(for: .milliseconds(150))
    }
    return store.link.isLive ? .answered : .noAnswer
  }
  private func verifiedAdoptedCards(store: SessionStore) {
    guard case .answered = reach, !store.rosterIsCached else { return }
    for sessionID in Array(slots.keys) where slots[sessionID]?.verified == false {
      slots[sessionID]?.verified = true
      log.write(
        "LIVE",
        "the card for " + sessionID.suffix(8) + " speaks for this process now: "
          + "the host answered and the roster is this connection's own")
    }
  }
  private func begin(for row: RemoteSession, names: [String: String], facts: SessionActivityFacts, now: Date) async {
    let state = SessionActivity.state(for: row.id, from: facts, asOf: now)
    guard state.isLiveClaim, slots[row.id] == nil else { return }
    let attributes = SessionActivity.attributes(for: row, names: names, startedAt: now)
    do {
      let card = try Activity.request(
        attributes: attributes,
        content: ActivityContent(state: state, staleDate: now.addingTimeInterval(SessionActivity.freshWindow)),
        pushType: .token)
      slots[row.id] = Slot(
        card: card,
        lastState: state,
        needsFreshRender: false,
        verified: true,
        lastChangeAt: now,
        leftAt: nil,
        token: nil,
        tokenTask: nil)
      if let store { cardStore = ObjectIdentifier(store) }
      slots[row.id]?.tokenTask = observeTokens(of: card, sessionID: row.id)
      armLivenessCheck()
      log.write(
        "LIVE",
        "started a card for \(row.id.suffix(8)) in \(attributes.workspaceShort ?? "-"): "
          + state.statusLine)
    } catch {
      log.write("LIVE", "could not start a card for \(row.id.suffix(8)): \(error)")
    }
  }
  private func finish(
    _ sessionID: String,
    with state: SessionActivityState?,
    policy: ActivityUIDismissalPolicy,
    reason: String
  ) async {
    guard let slot = slots.removeValue(forKey: sessionID) else { return }
    receipts[sessionID] = nil
    slot.tokenTask?.cancel()
    let final = state.map { ActivityContent(state: $0, staleDate: nil) }
    await slot.card.end(final, dismissalPolicy: policy)
    if slots.isEmpty { cardStore = nil }
    log.write(
      "LIVE",
      "ended the card for \(sessionID.suffix(8)) (\(reason)); \(slots.count) left")
    publishLiveActivityTokens()
    scheduleReconcile(reason: "after end")
  }
  private func trackPresence(sessionID: String, open: String?, now: Date) {
    guard let slot = slots[sessionID] else { return }
    guard open != sessionID else {
      slots[sessionID]?.leftAt = nil
      return
    }
    if slot.leftAt == nil { slots[sessionID]?.leftAt = now }
  }
  private func isAbandoned(_ sessionID: String, now: Date) -> Bool {
    guard let slot = slots[sessionID], let leftAt = slot.leftAt else { return false }
    guard now.timeIntervalSince(leftAt) >= Self.abandonWindow else { return false }
    let quietSince = max(leftAt, slot.lastChangeAt)
    return now.timeIntervalSince(quietSince) >= Self.abandonWindow
  }
  private func rearmAbandonCheck() {
    abandonTask?.cancel()
    abandonTask = nil
    let due = slots.values.compactMap { slot -> Date? in
      guard let leftAt = slot.leftAt else { return nil }
      return max(leftAt, slot.lastChangeAt).addingTimeInterval(Self.abandonWindow)
    }.min()
    guard let due else { return }
    let wait = max(0, due.timeIntervalSinceNow)
    abandonTask = Task { @MainActor [weak self] in
      try? await Task.sleep(for: .seconds(wait))
      guard let self, !Task.isCancelled else { return }
      self.abandonTask = nil
      self.scheduleReconcile(reason: "abandon check")
    }
  }
  private func rearmReceiptCheck() {
    receiptTask?.cancel()
    receiptTask = nil
    guard let due = receipts.values.map(\.until).min() else { return }
    let wait = max(0, due.timeIntervalSinceNow) + 0.5
    receiptTask = Task { @MainActor [weak self] in
      try? await Task.sleep(for: .seconds(wait))
      guard let self, !Task.isCancelled else { return }
      self.receiptTask = nil
      self.scheduleReconcile(reason: "the read-back left the card")
    }
  }
  private func armLivenessCheck() {
    guard livenessTask == nil, !slots.isEmpty else { return }
    livenessTask = Task { @MainActor [weak self] in
      while !Task.isCancelled {
        try? await Task.sleep(for: Self.livenessInterval)
        guard let self, !Task.isCancelled else { return }
        if await self.pruneCardsTheSystemTookDown() { self.scheduleReconcile(reason: "a card the system took down") }
        if let store = self.store,
           HostLiveness.tickNeedsAPass(linkIsLive: store.link.isLive, hasCard: !self.slots.isEmpty) {
          self.scheduleReconcile(reason: "periodic health check: the link is not live, a card is up")
        }
        if self.slots.isEmpty {
          self.livenessTask = nil
          return
        }
      }
    }
  }
  private var slotCards: [SessionActivity.SessionActivityCard] {
    slots.map { sessionID, slot in
      SessionActivity.SessionActivityCard(
        activityId: slot.card.id,
        sessionID: sessionID,
        token: slot.token,
        state: Self.cardState(of: slot.card))
    }
  }
  var liveActivityTokens: [PushRegistration.LiveActivityToken] { SessionActivity.tokensToRegister(slotCards) }
  private var cardedSessions: Set<String> { SessionActivity.cardedSessions(slotCards) }
  private static func cardState(of card: Card) -> SessionActivity.SessionActivityCardState {
    switch card.activityState {
    case .active: .active
    case .stale: .stale
    case .dismissed: .dismissed
    case .ended: .ended
    @unknown default: .dismissed
    }
  }
  @discardableResult
  private func pruneCardsTheSystemTookDown() async -> Bool {
    let dropped = slots.filter { !Self.cardState(of: $0.value.card).isUp }
    for (sessionID, slot) in dropped {
      slot.tokenTask?.cancel()
      slots[sessionID] = nil
      guard Self.cardState(of: slot.card) == .ended else { continue }
      retiring[sessionID] = slot.card
      await slot.card.end(nil, dismissalPolicy: .immediate)
    }
    guard !dropped.isEmpty else { return false }
    if slots.isEmpty { cardStore = nil }
    for sessionID in dropped.keys.sorted() {
      log.write(
        "LIVE",
        "dropped the card for \(sessionID.suffix(8)): the system took it down; \(slots.count) left")
    }
    publishLiveActivityTokens()
    return true
  }
  private func settleRetiring() async {
    guard !retiring.isEmpty else { return }
    let deadline = Date().addingTimeInterval(3)
    while Date() < deadline {
      for sessionID in retiring.filter({ Self.cardState(of: $0.value) == .dismissed }).map(\.key) { retiring[sessionID] = nil }
      if retiring.isEmpty { return }
      try? await Task.sleep(nanoseconds: 100_000_000)
    }
    for sessionID in retiring.keys.sorted() {
      log.write("LIVE", "gave up waiting for the glass of \(sessionID.suffix(8)) to go")
    }
    retiring.removeAll()
  }
  private func observeTokens(of card: Card, sessionID: String) -> Task<Void, Never> {
    let activityID = card.id
    return Task { @MainActor [weak self] in
      for await token in card.pushTokenUpdates {
        guard !Task.isCancelled else { return }
        guard let self, self.slots[sessionID]?.card.id == activityID else { return }
        guard Self.cardState(of: card).isUp else {
          await self.pruneCardsTheSystemTookDown()
          return
        }
        self.slots[sessionID]?.token = PushRegistration.hex(token)
        self.log.write(
          "LIVE", "card for \(sessionID.suffix(8)) has a push token; registering the set again")
        self.publishLiveActivityTokens()
      }
    }
  }
  private func publishLiveActivityTokens() { liveActivityTokensChanged?(liveActivityTokens) }
  private func adoptKeptCards() {
    for kept in Activity<SessionActivityAttributes>.activities {
      let sessionID = kept.attributes.sessionID
      guard slots[sessionID] == nil else { continue }
      let state = Self.cardState(of: kept)
      guard state.isUp else {
        log.write(
          "LIVE",
          "ignored a card the system kept for \(sessionID.suffix(8)): it is \(state.rawValue)")
        continue
      }
      slots[sessionID] = Slot(
        card: kept,
        lastState: kept.content.state,
        needsFreshRender: true,
        verified: false,
        lastChangeAt: Date(),
        leftAt: nil,
        token: nil,
        tokenTask: nil)
      slots[sessionID]?.tokenTask = observeTokens(of: kept, sessionID: sessionID)
      log.write(
        "LIVE",
        "adopted the card the system kept for \(sessionID.suffix(8)); its claim is not re-asserted " + "until the host answers")
    }
    if let store, !slots.isEmpty { cardStore = ObjectIdentifier(store) }
  }
}
private typealias Card = Activity<SessionActivityAttributes>
