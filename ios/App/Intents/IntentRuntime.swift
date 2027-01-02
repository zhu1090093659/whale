import Foundation
import RemoteKit
@MainActor
final class IntentRuntime {
  static let shared = IntentRuntime()
  static let connectBudget: Double = 8
  static let questionSettle: Double = 0.6
  private let injectedDescriptor: ConnectionDescriptor?
  private var descriptor: ConnectionDescriptor { injectedDescriptor ?? ConnectionDescriptor.current() }
  private let log: EventLog
  private let secrets: SecretStore
  private var store: SessionStore?
  private var bridgeClient: BridgeClient?
  init(
    descriptor: ConnectionDescriptor? = nil,
    log: EventLog = EventLog(fileStem: "dsh-remote-intents"),
    secrets: SecretStore = SecretStore(service: SecretStore.appService)
  ) {
    self.injectedDescriptor = descriptor
    self.log = log
    self.secrets = secrets
  }
  func running() async -> RunningReport {
    do {
      return try await withStore(action: "在跑什么") { store in
        await store.refreshSessions()
        try Self.requireAnswered(store)
        await self.settleQuestions(store)
        let summary = ShortcutRunning.read(store.sessions, names: store.titles, waitingQuestions: store.questions.count)
        return RunningReport(summary: summary, entities: self.entities(for: summary.rows.map(\.id), in: store))
      }
    } catch let failure as ShortcutFailure {
      return RunningReport(summary: ShortcutRunning(rows: []), entities: [], failure: failure)
    } catch {
      return RunningReport(
        summary: ShortcutRunning(rows: []),
        entities: [],
        failure: .refused(report: error.localizedDescription))
    }
  }
  func sessions() async throws -> [SessionEntity] {
    try await withStore(action: "读会话") { store in
      await store.refreshSessions()
      try Self.requireAnswered(store)
      let running = Roster.runningIDs(store.sessions)
      return store.sessions
        .map { session in self.entity(for: session, in: store, running: running) }
        .sorted { lhs, rhs in
          if lhs.running != rhs.running { return lhs.running }
          return lhs.updatedAt > rhs.updatedAt
        }
    }
  }
  func send(sessionID: String, text: String) async throws -> SessionEntity {
    let draft = try ShortcutDraft.plan(sessionID: sessionID, text: text, requestID: UUID().uuidString).get()
    return try await withStore(action: "发一句话") { store in
      let row = try Self.row(store, draft.sessionID)
      await store.open(sessionID: draft.sessionID)
      self.log.write("INTENT", "prompt requestId=" + draft.requestID + " (\(draft.text.count) char(s))")
      if let transport = bridgeClient {
        let readiness = await LongRunReadinessGate.check(transport: transport, linkIsLive: store.link.isLive)
        log.write("INTENT", "readiness before send: \(readiness.summary)")
        guard readiness.canProceed else { throw ShortcutFailure.refused(report: readiness.summary) }
      }
      let sent = await store.send(draft.text)
      guard sent else { throw ShortcutFailure.refused(report: store.composerError ?? store.errorMessage ?? "宿主没有接受这条消息。") }
      return self.entity(for: row, in: store, running: Roster.runningIDs(store.sessions))
    }
  }
  func interrupt(sessionID: String) async -> ActionReceipt {
    do {
      return try await withStore(action: "停止运行") { store in
        await StopVerifier().stop(
          interrupt: { try await self.stopTurn(sessionID, in: store) },
          readRunning: { await self.isAgentRunning(sessionID, in: store) })
      }
    } catch let failure as ShortcutFailure {
      return .notSent(failure)
    } catch { return .notSent(.refused(report: error.localizedDescription)) }
  }
  private func stopTurn(_ sessionID: String, in store: SessionStore) async throws {
    guard store.sessions.contains(where: { $0.id == sessionID }) else { throw ShortcutFailure.unknownSession(id: sessionID) }
    await store.open(sessionID: sessionID)
    let before = store.errorMessage
    await store.interrupt()
    if store.errorMessage != before, let failure = store.errorMessage { throw ShortcutFailure.refused(report: failure) }
  }
  private func isAgentRunning(_ sessionID: String, in store: SessionStore) async -> Bool? {
    let before = store.errorMessage
    await store.refreshSessions()
    if store.errorMessage != before, store.errorMessage != nil { return nil }
    return store.sessions.first(where: { $0.id == sessionID })?.agentRunning
  }
  func create(workspaceID: String?, cwd: String?, presetID: String?, firstMessage: String?) async throws -> SessionEntity {
    try await withStore(action: "新建会话") { store in
      guard store.hostCapabilities.contains(ProtocolV1.agentsCapability) else {
        throw ShortcutFailure.unsupported(capability: ProtocolV1.agentsCapability)
      }
      let outcome = await store.createSession(workspaceID: workspaceID, cwd: cwd, presetID: presetID)
      guard let sessionID = outcome.sessionID else { throw ShortcutFailure.refused(report: outcome.report ?? "宿主没有回答新会话的 id。") }
      let text = (firstMessage ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      if !text.isEmpty {
        await store.open(sessionID: sessionID)
        if let transport = bridgeClient {
          let readiness = await LongRunReadinessGate.check(transport: transport, linkIsLive: store.link.isLive)
          log.write("INTENT", "readiness before first message: \(readiness.summary)")
          guard readiness.canProceed else { throw ShortcutFailure.refused(report: readiness.summary) }
        }
        guard await store.send(text) else { throw ShortcutFailure.refused(report: store.composerError ?? "会话建好了，但首条消息没有发出去。") }
      }
      if let row = store.sessions.first(where: { $0.id == sessionID }) {
        return self.entity(for: row, in: store, running: Roster.runningIDs(store.sessions))
      }
      return SessionEntity(id: sessionID, name: "新会话", workspaceShort: nil, running: false, updatedAt: 0)
    }
  }
  func questions() async throws -> [ShortcutQuestion] {
    try await withStore(action: "读提问") { store in
      await store.refreshSessions()
      await self.settleQuestions(store)
      return ShortcutQuestion.choices(in: store.questions, names: store.titles, sessions: store.sessions)
    }
  }
  func answer(
    questionID: String,
    picked: [String],
    resolveHost: (@MainActor (String) async -> PairedHost?)? = nil
  ) async throws -> String {
    let parts = questionID.split(separator: "/", maxSplits: 2, omittingEmptySubsequences: false)
    guard parts.count == 3 else { throw ShortcutFailure.invalid(sentence: "这个提问的标识读不出来，请在 App 里回答。") }
    let key = "\(parts[0])/\(parts[1])"
    return try await withHome(
      action: "回答提问",
      session: String(parts[0]),
      notOnThisMac: .questionGone(key: key),
      notOnAnyMac: .invalid(sentence: Self.nowhereToAnswer),
      resolveHost: resolveHost
    ) { store in
      await self.settleQuestions(store)
      guard let request = store.questions.first(where: { $0.key == key }) else { return nil }
      let answers = try ShortcutQuestion.answers(request: request, picked: picked).get()
      let before = store.errorMessage
      await store.answerQuestion(request, answers: answers)
      if store.errorMessage != before, let failure = store.errorMessage { throw ShortcutFailure.refused(report: failure) }
      let chosen = answers.first?.selected ?? []
      return "已回答 \(chosen.joined(separator: "、"))。"
    }
  }
  func answer(
    questionID: String,
    picked: String,
    resolveHost: (@MainActor (String) async -> PairedHost?)? = nil
  ) async throws -> String { try await answer(questionID: questionID, picked: [picked], resolveHost: resolveHost) }
  static let approvalSettle: Double = 1.5
  func resolveApproval(
    sessionID: String,
    decision: ShortcutApproval,
    resolveHost: (@MainActor (String) async -> PairedHost?)? = nil
  ) async throws -> String {
    try await withHome(
      action: "批一次审批",
      session: sessionID,
      notOnThisMac: .invalid(sentence: ShortcutApproval.nothingWaiting),
      notOnAnyMac: .invalid(sentence: Self.nowhereToDecide),
      resolveHost: resolveHost
    ) { store in
      await store.open(sessionID: sessionID)
      let deadline = Date().addingTimeInterval(Self.approvalSettle)
      while store.approval?.sessionID != sessionID, Date() < deadline { try? await Task.sleep(for: .milliseconds(100)) }
      guard let prompt = store.approval, prompt.sessionID == sessionID else { return nil }
      let before = store.errorMessage
      await store.resolveApproval(decision.wireValue)
      if store.errorMessage != before, let failure = store.errorMessage { throw ShortcutFailure.refused(report: failure) }
      log.write("INTENT", "approval.resolve \(sessionID) \(decision.wireValue) id=\(prompt.id)")
      let name = store.sessions.first { $0.id == sessionID }
        .map { Roster.label(for: $0, names: store.titles) }
      return decision.resolved(session: name)
    }
  }
  func workspaces() async throws -> [WorkspaceEntity] {
    try await withStore(action: "读工作区") { store in
      await store.loadWorkspaces()
      guard let list = store.workspaces else { throw ShortcutFailure.refused(report: store.workspaceFailure ?? "宿主没有回答工作区目录。") }
      return list.workspaces.map { WorkspaceEntity(workspace: $0) }
    }
  }
  func presets() async throws -> [AgentPresetEntity] {
    try await withStore(action: "读预设") { store in
      await store.loadAgentPresets()
      guard let roster = store.agentPresets else {
        throw ShortcutFailure.refused(report: store.agentPresetFailure ?? "宿主没有回答预设目录。")
      }
      return roster.presets.filter(\.isUsable).map { AgentPresetEntity(preset: $0) }
    }
  }
  private func withStore<T: Sendable>(action: String, _ body: (SessionStore) async throws -> T) async throws -> T {
    let store = try await connected(action: action)
    defer { disconnect(action: action) }
    return try await body(store)
  }
  private func withStore<T: Sendable>(
    action: String,
    to host: PairedHost,
    at target: ConnectionDescriptor,
    _ body: (SessionStore) async throws -> T
  ) async throws -> T {
    let store = try await connected(action: action, to: host, at: target)
    defer { disconnect(action: action) }
    return try await body(store)
  }
  private func connected(action: String) async throws -> SessionStore {
    if let store, store.link.isLive { return store }
    disconnect(action: "redial")
    return try await dial(action: action, at: descriptor, host: nil)
  }
  private func connected(action: String, to host: PairedHost, at target: ConnectionDescriptor) async throws -> SessionStore {
    disconnect(action: "redial")
    return try await dial(action: action, at: target, host: host)
  }
  private func dial(action: String, at target: ConnectionDescriptor, host: PairedHost?) async throws -> SessionStore {
    guard !target.bindingBlocked else {
      throw ShortcutFailure.needsTheApp(sentence: String(localized: "This personal relay binding is incomplete. Scan a fresh code in the Whale app before running this shortcut."))
    }
    let credentialHostID = host?.id ?? target.credentialHostID
    let vault = HostCredentialVault(hostID: credentialHostID, secrets: secrets)
    if let locked = lockedBeforeFirstUnlock(vault) { throw locked }
    let ledgerHost = credentialHostID.flatMap { HostLedger(secrets: secrets).host(id: $0) }
    let client = BridgeClient(
      configuration: BridgeConfiguration(
        origin: target.origin, lanOrigin: target.lan, pinnedOrigin: target.pinned,
        deviceID: ledgerHost?.deviceID, hostPublicKey: ledgerHost?.hostPublicKey,
        hostIdentity: ledgerHost?.hostIdentity,
        standalone: target.standalone, bindingBlocked: target.bindingBlocked),
      log: log,
      relayTier: .inert,
      secureOptions: ledgerHost.map(SecureBridgeOptions.forHost))
    let credential: (any DeviceCredentialVault)? = vault
    let store = SessionStore(
      client: client,
      log: log,
      secrets: secrets,
      credentialVault: credential,
      cache: nil,
      launchCache: nil)
    self.store = store
    self.bridgeClient = client
    await store.adoptStoredToken()
    log.write("INTENT", action + ": dialling " + target.origin.absoluteString
      + (target.lan.map { ", lan=\($0.absoluteString)" } ?? "")
      + (host.map { " (" + $0.alias + ")" } ?? ""))
    store.start()
    do {
      try await waitForLink(store, action: action)
    } catch {
      disconnect(action: action)
      throw error
    }
    return store
  }
  private func waitForLink(_ store: SessionStore, action: String) async throws {
    let deadline = Date().addingTimeInterval(Self.connectBudget)
    while Date() < deadline {
      if store.link.isLive { break }
      try? await Task.sleep(for: .milliseconds(120))
    }
    if let obstacle = ShortcutFailure.obstacle(link: store.link) {
      log.write("INTENT", action + ": no link (" + store.link.label + ")")
      throw obstacle
    }
  }
  private func disconnect(action: String) {
    guard let store else { return }
    store.stop()
    self.store = nil
    self.bridgeClient = nil
    log.write("INTENT", action + ": socket closed")
  }
  private func lockedBeforeFirstUnlock(_ vault: any DeviceCredentialVault) -> ShortcutFailure? {
    do {
      _ = try vault.loadDeviceToken()
      return nil
    } catch let failure as SecretStoreError where failure.status == errSecInteractionNotAllowed {
      log.write("INTENT", "the device token is protected: no unlock since boot")
      return .locked
    } catch { return nil }
  }
  private static let nowhereToDecide =
    "这台 Mac 上没有这个会话，其它已配对的 Mac 也没能给出它，什么都没批。"
  private static let nowhereToAnswer =
    "这台 Mac 上已经没有这个提问，其它已配对的 Mac 也没能给出它，什么都没做。"
  private func withHome<T: Sendable>(
    action: String,
    session: String,
    notOnThisMac: ShortcutFailure,
    notOnAnyMac: ShortcutFailure,
    resolveHost: (@MainActor (String) async -> PairedHost?)?,
    _ body: (SessionStore) async throws -> T?
  ) async throws -> T {
    var missing = notOnThisMac
    do {
      if let here = try await withStore(action: action, body) { return here }
    } catch let failure as ShortcutFailure {
      switch failure {
      case .locked, .needsTheApp, .invalid, .questionGone: throw failure
      default: missing = failure
      }
    }
    guard let resolveHost else { throw missing }
    log.write("INTENT", action + ": " + session + " could not be read on this Mac ("
      + String(describing: missing) + "); asking which Mac holds it")
    guard let host = await resolveHost(session) else { throw missing }
    guard let target = Self.descriptor(for: host) else {
      log.write("INTENT", action + ": " + host.id + " records no address this phone can dial")
      throw missing
    }
    if let there = try await withStore(action: action, to: host, at: target, body) { return there }
    log.write("INTENT", action + ": " + host.alias + " does not hold " + session + " either")
    throw notOnAnyMac
  }
  private static func descriptor(for host: PairedHost) -> ConnectionDescriptor? {
    ConnectionDescriptor.make(for: host)
  }
  private func settleQuestions(_ store: SessionStore) async {
    guard store.questions.isEmpty else { return }
    let deadline = Date().addingTimeInterval(Self.questionSettle)
    while Date() < deadline {
      if !store.questions.isEmpty { return }
      try? await Task.sleep(for: .milliseconds(100))
    }
  }
  private func entities(for ids: [String], in store: SessionStore) -> [SessionEntity] {
    let rows = Dictionary(uniqueKeysWithValues: store.sessions.map { ($0.id, $0) })
    let running = Roster.runningIDs(store.sessions)
    return ids.compactMap { id in
      guard let row = rows[id] else { return nil }
      return entity(for: row, in: store, running: running)
    }
  }
  private func entity(for session: RemoteSession, in store: SessionStore, running: Set<String>) -> SessionEntity {
    SessionEntity(
      id: session.id,
      name: Roster.label(for: session, names: store.titles),
      workspaceShort: Roster.workspaceShortName(session.workspacePath),
      running: running.contains(session.id),
      updatedAt: session.updatedAt)
  }
  private static func row(_ store: SessionStore, _ id: String) throws -> RemoteSession {
    guard let row = store.sessions.first(where: { $0.id == id }) else { throw ShortcutFailure.unknownSession(id: id) }
    return row
  }
  private static func requireAnswered(_ store: SessionStore) throws {
    if let failure = store.errorMessage { throw ShortcutFailure.refused(report: failure) }
  }
}
struct RunningReport: Sendable {
  let summary: ShortcutRunning
  let entities: [SessionEntity]
  var failure: ShortcutFailure?
  init(summary: ShortcutRunning, entities: [SessionEntity], failure: ShortcutFailure? = nil) {
    self.summary = summary
    self.entities = entities
    self.failure = failure
  }
}
