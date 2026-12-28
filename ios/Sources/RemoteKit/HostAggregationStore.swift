import Foundation

public protocol HostLightTransport: OpsTransport {
  func startLink() async
  func stopLink() async
  func linkState() async -> LinkState
}

public extension HostLightTransport {
  func eventStream() async -> AsyncStream<BridgeSignal> { await opsEventStream() }
}

extension BridgeClient: HostLightTransport {
  public func startLink() async { start() }
  public func stopLink() async { stop() }
  public func linkState() async -> LinkState { state() }
}

public extension SessionStore {
  /// Rebinds a main SessionStore to a BridgeClient that is already live (pool → active handoff).
  func adoptExternalLink(_ state: LinkState) async { await adoptLink(state) }
}

// MARK: - Persistent foreground pool for non-active hosts
@MainActor
public final class HostAggregationStore {
  public typealias TransportFactory = @Sendable (PairedHost) async throws -> any HostLightTransport

  @MainActor private final class PoolEntry {
    let host: PairedHost
    let transport: any HostLightTransport
    var signalTask: Task<Void, Never>?
    var debounceTask: Task<Void, Never>?
    var refreshing = false
    var queuedRefresh = false
    var lastAttemptAt: Date?
    var lastEventRefreshAt: Date?
    var tagRead = false
    init(host: PairedHost, transport: any HostLightTransport) { self.host = host; self.transport = transport }
    func cancelTasks() { signalTask?.cancel(); debounceTask?.cancel(); signalTask = nil; debounceTask = nil }
  }

  public static let defaultAutoInterval: TimeInterval = 20
  public static let handoffBudgetSeconds: TimeInterval = 6
  private static let refreshTopics: Set<String> = [
    ProtocolV1.Topic.sessionDelta, ProtocolV1.Topic.approvalRequest,
    ProtocolV1.Topic.questionRequest, ProtocolV1.Topic.jobsChanged,
  ]

  public private(set) var summaries: [String: HostAggregateSummary] = [:]
  public var onSummariesChanged: (@MainActor ([String: HostAggregateSummary]) -> Void)?
  public var onHostTag: (@MainActor (String, String) -> Void)?
  public var onLinksBecameLive: (@MainActor () -> Void)?

  private let policy: HostRefreshPolicy
  private let log: EventLog
  private let factory: TransportFactory
  private var entries: [String: PoolEntry] = [:]
  private var loopTask: Task<Void, Never>?
  private var foreground = true

  public init(
    policy: HostRefreshPolicy = HostRefreshPolicy(
      autoInterval: HostAggregationStore.defaultAutoInterval, eventMinimumGap: 10),
    log: EventLog,
    factory: @escaping TransportFactory
  ) {
    self.policy = policy; self.log = log; self.factory = factory
  }

  public func start() {
    guard loopTask == nil else { return }
    loopTask = Task { [weak self] in
      while !Task.isCancelled {
        try? await Task.sleep(for: .seconds(5))
        guard let self, !Task.isCancelled else { return }
        if self.foreground { await self.refreshAll(manual: false) }
      }
    }
  }

  public func setForeground(_ value: Bool) {
    guard foreground != value else { return }
    foreground = value
    if value { Task { [weak self] in await self?.refreshAll(manual: false) } }
  }

  public func stop() async {
    loopTask?.cancel(); loopTask = nil
    let held = Array(entries.values)
    entries.removeAll(); summaries.removeAll()
    publish()
    for entry in held {
      entry.cancelTasks()
      await entry.transport.stopLink()
    }
  }

  public func summary(for hostID: String) -> HostAggregateSummary? { summaries[hostID] }

  public func sync(hosts: [PairedHost], activeID: String?) async {
    let desired = Dictionary(uniqueKeysWithValues: hosts.filter { $0.id != activeID }.map { ($0.id, $0) })
    for id in entries.keys.filter({ desired[$0] == nil }).sorted() {
      if let entry = entries.removeValue(forKey: id) { await retire(entry) }
      summaries.removeValue(forKey: id)
    }
    var created = false
    for (id, host) in desired.sorted(by: { $0.key < $1.key }) where entries[id] == nil {
      await createEntry(for: host)
      created = created || entries[id] != nil
    }
    publish()
    if created { start() }
  }

  /// Prepares pool links before main socket teardown and hands target B's live socket to main Store without closing it.
  public func prepareForSwitch(targetActiveID: String, outgoingHost: PairedHost?, hosts: [PairedHost]) async -> BridgeClient? {
    let otherHosts = hosts.filter { $0.id != targetActiveID }
    // Keep non-target entries aligned, but do not touch target B's live socket until we can adopt it.
    let otherIDs = Set(otherHosts.map(\.id))
    for id in entries.keys.filter({ !otherIDs.contains($0) && $0 != targetActiveID }).sorted() {
      if let entry = entries.removeValue(forKey: id) { await retire(entry) }
      summaries.removeValue(forKey: id)
    }
    for host in otherHosts where entries[host.id] == nil { await createEntry(for: host) }
    let handed: BridgeClient? = await takeTargetClient(targetID: targetActiveID)
    publish()
    if let outgoingHost, outgoingHost.id != targetActiveID {
      _ = await transportIfLive(for: outgoingHost.id, within: Self.handoffBudgetSeconds)
    }
    return handed
  }

  public func removeHost(_ hostID: String) async {
    if let entry = entries.removeValue(forKey: hostID) { await retire(entry) }
    summaries.removeValue(forKey: hostID)
    publish()
  }

  public func transport(for hostID: String) -> (any OpsTransport)? { entries[hostID]?.transport }

  public func transportIfLive(for hostID: String, within seconds: TimeInterval = 0) async -> (any OpsTransport)? {
    guard let entry = entries[hostID] else { return nil }
    let deadline = Date().addingTimeInterval(max(0, seconds))
    while Date() <= deadline {
      if await entry.transport.linkState().isLive { return entry.transport }
      if seconds == 0 { return nil }
      try? await Task.sleep(for: .milliseconds(120))
      if Task.isCancelled { return nil }
    }
    return nil
  }

  public func refreshAll(manual: Bool) async {
    let ids = entries.keys.sorted()
    for id in ids {
      if Task.isCancelled { return }
      await refresh(hostID: id, manual: manual)
    }
  }

  public func refresh(hostID: String, manual: Bool = true) async {
    guard let entry = entries[hostID] else { return }
    if !manual, !policy.shouldAutoRefresh(now: Date(), lastAttempt: entry.lastAttemptAt) { return }
    if entry.refreshing {
      if manual { entry.queuedRefresh = true }
      return
    }
    entry.refreshing = true
    defer { entry.refreshing = false }
    repeat {
      entry.queuedRefresh = false
      await performRefresh(entry)
    } while entry.queuedRefresh && !Task.isCancelled
  }

  // MARK: - Private pool mechanics
  private func createEntry(for host: PairedHost) async {
    guard entries[host.id] == nil else { return }
    do {
      let transport = try await factory(host)
      let entry = PoolEntry(host: host, transport: transport)
      entries[host.id] = entry
      summaries[host.id] = HostAggregateSummary(
        hostID: host.id, isLive: false, linkWord: "connecting",
        hostTag: nil)
      await transport.startLink()
      entry.signalTask = Task { [weak self, weak entry] in
        guard let entry else { return }
        let stream = await entry.transport.eventStream()
        var wasLive = await entry.transport.linkState().isLive
        for await signal in stream {
          guard !Task.isCancelled, let self else { break }
          switch signal {
          case .link(let state):
            let becameLive = state.isLive && !wasLive
            wasLive = state.isLive
            self.noteLink(state, hostID: host.id)
            if becameLive {
              self.onLinksBecameLive?()
              Task { await self.refresh(hostID: host.id, manual: true) }
            }
          case .event(_, let topic, _):
            if Self.refreshTopics.contains(topic) { self.scheduleEventRefresh(hostID: host.id) }
          default: break
          }
        }
      }
      Task { [weak self] in
        try? await Task.sleep(for: .milliseconds(1_200))
        guard let self, !Task.isCancelled else { return }
        await self.checkInitialLive(hostID: host.id)
      }
    } catch {
      summaries[host.id] = HostAggregateSummary(
        hostID: host.id, isLive: false, linkWord: "unavailable",
        failureText: error.localizedDescription)
      log.write("HOST", "pool link for \(host.alias) not started: \(error.localizedDescription)")
    }
  }

  private func checkInitialLive(hostID: String) async {
    guard let entry = entries[hostID] else { return }
    let link = await entry.transport.linkState()
    guard link.isLive else { return }
    if !(summaries[hostID]?.isLive ?? false) { onLinksBecameLive?() }
    await refresh(hostID: hostID, manual: true)
  }

  private func retire(_ entry: PoolEntry) async {
    entry.cancelTasks()
    await entry.transport.stopLink()
  }

  private func takeTargetClient(targetID: String) async -> BridgeClient? {
    guard let entry = entries[targetID] else { return nil }
    entries.removeValue(forKey: targetID)
    summaries.removeValue(forKey: targetID)
    entry.cancelTasks()
    if let client = entry.transport as? BridgeClient, await client.linkState().isLive {
      log.write("HOST", "adopting pool socket for \(targetID) as the single active main link")
      return client
    }
    await entry.transport.stopLink()
    return nil
  }

  private func noteLink(_ state: LinkState, hostID: String) {
    if var summary = summaries[hostID] {
      summary.isLive = state.isLive
      summary.linkWord = state.word
      if !state.isLive {
        summary.approvals = []; summary.questions = []
      }
      summaries[hostID] = summary
    }
    publish()
  }

  private func scheduleEventRefresh(hostID: String) {
    guard let entry = entries[hostID] else { return }
    entry.debounceTask?.cancel()
    entry.debounceTask = Task { [weak self, weak entry] in
      try? await Task.sleep(for: .milliseconds(1_500))
      guard let self, let entry, !Task.isCancelled else { return }
      let now = Date()
      guard self.policy.shouldRefreshForEvent(now: now, lastEventRefresh: entry.lastEventRefreshAt) else { return }
      entry.lastEventRefreshAt = now
      await self.refresh(hostID: hostID, manual: true)
    }
  }

  private func performRefresh(_ entry: PoolEntry) async {
    entry.lastAttemptAt = Date()
    let link = await entry.transport.linkState()
    guard link.isLive else {
      noteLink(link, hostID: entry.host.id)
      return
    }
    let caps = await entry.transport.opsCapabilities() ?? []
    let transport = entry.transport
    let hostID = entry.host.id
    let sessionsBody: JSONValue
    do {
      sessionsBody = try await transport.opsRequest(ProtocolV1.Method.sessionList, payload: .object([:]))
    } catch {
      let message = OpsErrorInfo.from(error).message
      var summary = summaries[hostID] ?? HostAggregateSummary(hostID: hostID, isLive: true, linkWord: link.word)
      summary.isLive = link.isLive; summary.linkWord = link.word; summary.failureText = message
      summary.lastUpdatedAt = Date()
      summaries[hostID] = summary
      publish()
      return
    }
    let sessions = RemoteSession.list(from: sessionsBody)
    var approvals: [SessionStore.ApprovalPrompt]? = nil
    if caps.isEmpty || caps.contains(ProtocolV1.approvalsQueryCapability) {
      if let body = try? await transport.opsRequest(ProtocolV1.Method.approvalList, payload: .object([:])),
         let page = SessionStore.ApprovalListPage.parse(body) {
        approvals = page.prompts
      }
    } else { approvals = [] }
    var questions: [QuestionRequest]? = nil
    if caps.isEmpty || caps.contains(ProtocolV1.questionListCapability) {
      if let body = try? await transport.opsRequest(ProtocolV1.Method.questionList, payload: Questions.listRequest),
         let list = Questions.parseList(body) {
        questions = list.rows.map(\.request)
      }
    } else { questions = [] }
    var jobs: [JobView]? = nil
    if caps.isEmpty || caps.contains(ProtocolV1.jobsCapability) {
      if let body = try? await transport.opsRequest(ProtocolV1.Method.jobsList, payload: .object([:])) {
        jobs = body.array("jobs").compactMap(JobView.parse)
      }
    } else { jobs = [] }

    let wasLive = summaries[hostID]?.isLive ?? false
    var hostTag = summaries[hostID]?.hostTag
    if !entry.tagRead, caps.isEmpty || caps.contains(ProtocolV1.hostOpsCapability) {
      if let body = try? await transport.opsRequest(ProtocolV1.Method.hostReadiness, payload: .object([:])),
         let readiness = HostReadiness.parse(body) {
        entry.tagRead = true
        if let tag = readiness.hostTag, !tag.isEmpty {
          hostTag = tag
          onHostTag?(hostID, tag)
        }
      }
    }
    let previous = summaries[hostID]
    summaries[hostID] = HostAggregateSummary.build(
      hostID: hostID, isLive: link.isLive, linkWord: link.word,
      sessions: sessions,
      approvals: approvals ?? previousApprovals(for: hostID),
      questions: questions ?? previousQuestions(for: hostID),
      jobs: jobs ?? previousJobs(for: hostID),
      hostTag: hostTag, lastUpdatedAt: Date(), failureText: nil)
    if !wasLive, link.isLive { onLinksBecameLive?() }
    publish()
  }

  private func previousApprovals(for id: String) -> [SessionStore.ApprovalPrompt] {
    (summaries[id]?.approvals ?? []).map {
      SessionStore.ApprovalPrompt(
        id: $0.approvalID, sessionID: $0.sessionID, summary: $0.summary, toolName: $0.toolName,
        createdAt: $0.createdAt)
    }
  }
  private func previousQuestions(for id: String) -> [QuestionRequest] {
    // Summary rows do not keep option payloads; keep no stale options when a partial read omits questions.
    _ = id
    return []
  }
  private func previousJobs(for id: String) -> [JobView] {
    (summaries[id]?.failedJobs ?? []).map {
      JobView(id: $0.jobID, kind: "job", label: $0.label, status: .failed, ownerSessionID: $0.sessionID, finishedAt: $0.finishedAt)
    }
  }

  private func publish() { onSummariesChanged?(summaries) }
}