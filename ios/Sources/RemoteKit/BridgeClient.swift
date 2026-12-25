import Foundation

public struct BridgeConfiguration: Sendable, Equatable {
  public var origin: URL
  public var token: String?
  public var lanOrigin: URL?
  public var dialTimeout: Duration
  public var pinnedOrigin: Bool
  public init(origin: URL, token: String? = nil, lanOrigin: URL? = nil, dialTimeout: Duration = .seconds(8), pinnedOrigin: Bool = false) {
    self.origin = origin; self.token = token; self.lanOrigin = lanOrigin; self.dialTimeout = dialTimeout
    self.pinnedOrigin = pinnedOrigin
  }
  public var socketURL: URL { origin.appending(path: ProtocolV1.wsPath) }
}

public struct RelayTierPolicy: Sendable {
  public let follows: @Sendable () async -> Bool
  public let grant: @Sendable () async -> String?
  public static let inert = RelayTierPolicy(follows: { false }, grant: { nil })
  public init(follows: @escaping @Sendable () async -> Bool, grant: @escaping @Sendable () async -> String?) {
    self.follows = follows; self.grant = grant
  }
}

public enum BridgeSignal: Sendable {
  case link(LinkState), event(seq: Int, topic: String, payload: JSONValue), gap(expected: Int, received: Int)
  case notice(String), dialling(origin: URL, role: BridgeAddressRole), linkFailure(LinkFailure)
}

public enum BridgeRequestFailure: Error, Sendable, LocalizedError {
  case refused(BridgeFailure), timeout(method: String), disconnected(method: String), notConnected
  public var bridgeFailure: BridgeFailure? { if case .refused(let f) = self { return f }; return nil }
  public var errorDescription: String? {
    switch self {
    case .refused(let f): f.errorDescription
    case .timeout: "The host didn't answer in time"
    case .disconnected: "The connection dropped before the host answered"
    case .notConnected: "This phone isn't connected to the host"
    }
  }
  public var diagnostic: String {
    switch self {
    case .refused(let f): f.errorDescription ?? f.code
    case .timeout(let m): "\(m) timed out"
    case .disconnected(let m): "\(m) was cut off by a dropped connection"
    case .notConnected: "the bridge is not connected"
    }
  }
}

public actor BridgeClient {
  public static let transportMessageBytes = ProtocolV1.maxFrameBytes
  public static let relayTierCapability = "relay.tier.v1"
  public static let relayGrantMethod = "relay.grant"

  // MARK: - Liveness thresholds
  static let livenessTickInterval: Duration = .seconds(2)
  static let livenessProbeInterval: Duration = .seconds(8)
  static let livenessDropInterval: Duration = .seconds(20)
  static let foregroundProbeDeadline: Duration = .seconds(3)
  enum LivenessAction: Equatable { case wait, probe, drop }
  enum ForcedReconnectPlan: Equatable { case cancelLiveSocket, keepInFlightAttempt, skipBackoff }
  enum ForegroundProbeVerdict: Equatable { case tooEarly, healthy, dead }
  enum RetryVerdict: Equatable { case backOff(Duration), dialNow }
  enum RelayGrantVerdict: Equatable { case send(String), notAsked(String), unanswered(String) }
  private struct SentFrame { let bytes: Int; let writtenAtNanos: UInt64 }
  nonisolated static func livenessAction(idle: Duration) -> LivenessAction {
    idle > livenessDropInterval ? .drop : (idle > livenessProbeInterval ? .probe : .wait)
  }
  nonisolated static func foregroundProbeVerdict(sentAt: Double, now: Double, lastReceived: Double) -> ForegroundProbeVerdict {
    guard now - sentAt >= foregroundProbeDeadline.seconds else { return .tooEarly }
    return lastReceived > sentAt ? .healthy : .dead
  }
  private nonisolated static func monotonicSeconds(_ nanos: UInt64) -> Double { Double(nanos) / 1_000_000_000 }
  private let configuration: BridgeConfiguration
  private let log: EventLog
  private let policy: ReconnectPolicy
  private let requestTimeout: Duration
  private let session: URLSession
  private let transport: TransportMetricsDelegate?
  private let relayTier: RelayTierPolicy
  private let socketFactory: (@Sendable (URLRequest) -> any BridgeSocket)?
  private let upgradeCheckInterval: Duration
  private var upgradePolicy: RouteUpgradePolicy
  private var socket: (any BridgeSocket)?
  private var activeReader: Task<Void, Error>?
  private var activeOrigin: URL?
  private var activeRole: BridgeAddressRole = .relay
  private var activeWriterGeneration: UInt64 = 0
  private var connectionGeneration: UInt64 = 0
  private var activeSocketPairedAuth = false
  private var activeHostIdentity: String?
  private var token: String?
  private var runLoop, watchdog, foregroundProbe, retrySleep: Task<Void, Never>?
  private var upgradeLoop: Task<Void, Never>?
  private var skipBackoffArmed = false, stopped = false, gaveUp = false, sessionPromptWritten = false
  private var consecutiveFailures = 0, nextRequestID = 1
  private var signalsContinuation: AsyncStream<BridgeSignal>.Continuation?
  private var signalsStreamID: UInt64 = 0
  private var pending: [Int: CheckedContinuation<Result<WireAnswer, BridgeRequestFailure>, Never>] = [:]
  private var pendingGenerations: [Int: UInt64] = [:]
  private var pendingBusinessWriteIDs: Set<Int> = []
  private var timeoutTasks: [Int: Task<Void, Never>] = [:]
  private var sequence = SeqTracker()
  private var lastReceivedAtNanos = MonotonicClock.now()
  private var startedAtNanos: UInt64 = 0
  private var sentFrames: [Int: SentFrame] = [:]
  private var settledWriteNanos: UInt64?
  private var currentState: LinkState = .idle
  private var walk: FailoverWalk
  private var dialHTTPStatus: Int?
  private var dialRelayFailure: RelayFailure?
  private var socketFailure: (any Error)?
  private var declaredCapabilities: Set<String> = []
  private var basePair: OriginFailover
  private var adoptedAnnouncement: RelayAnnouncement?
  private var liveHandler: (@Sendable (Date) -> Void)?
  private struct SupervisedSocket {
    let reader: Task<Void, Error>
    let generation: UInt64
    let role: BridgeAddressRole
    let origin: URL
  }
  struct ProbedDirectConnection {
    let socket: any BridgeSocket
    let capabilities: Set<String>
  }
  private enum ConnectionSupersededError: Error { case superseded }
  public init(
    configuration: BridgeConfiguration, log: EventLog, policy: ReconnectPolicy = ReconnectPolicy(),
    requestTimeout: Duration = .seconds(15), relayTier: RelayTierPolicy = .inert
  ) {
    let transport = TransportMetricsDelegate(log: log)
    self.init(
      configuration: configuration, log: log, policy: policy, requestTimeout: requestTimeout, relayTier: relayTier,
      sessionFactory: { BridgeClient.makeSession(transport: transport) }, transport: transport)
  }
  init(
    configuration: BridgeConfiguration, log: EventLog, policy: ReconnectPolicy = ReconnectPolicy(),
    requestTimeout: Duration = .seconds(15), relayTier: RelayTierPolicy = .inert,
    sessionFactory: @Sendable () -> URLSession, transport: TransportMetricsDelegate? = nil,
    socketFactory: (@Sendable (URLRequest) -> any BridgeSocket)? = nil,
    upgradeCheckInterval: Duration = .seconds(5),
    upgradePolicy: RouteUpgradePolicy = RouteUpgradePolicy()
  ) {
    self.configuration = configuration; self.log = log; self.policy = policy; self.requestTimeout = requestTimeout
    self.relayTier = relayTier; self.token = configuration.token
    self.socketFactory = socketFactory; self.upgradeCheckInterval = upgradeCheckInterval
    var policyState = upgradePolicy; policyState.pinnedOverride = configuration.pinnedOrigin
    self.upgradePolicy = policyState
    let base = OriginFailover(relay: configuration.origin, lan: configuration.lanOrigin, pinned: configuration.pinnedOrigin)
    self.basePair = base; self.adoptedAnnouncement = nil; self.walk = FailoverWalk(base)
    self.session = sessionFactory(); self.transport = transport
    transport?.setCloseHandler { [weak self] task, close in await self?.peerClosed(task: task, close: close) }
  }
  func sessionIdentity() -> ObjectIdentifier { ObjectIdentifier(session) }
  static func makeSession() -> URLSession { makeSession(transport: nil) }
  static func makeSession(transport: TransportMetricsDelegate?) -> URLSession {
    let cfg = URLSessionConfiguration.ephemeral; cfg.waitsForConnectivity = false
    return URLSession(configuration: cfg, delegate: transport, delegateQueue: nil)
  }

  // MARK: - Observation & lifecycle
  public func signals() -> AsyncStream<BridgeSignal> {
    signalsStreamID &+= 1; let streamID = signalsStreamID
    return AsyncStream { continuation in
      signalsContinuation = continuation
      continuation.onTermination = { [weak self] _ in Task { await self?.clearSignals(id: streamID) } }
    }
  }
  public func state() -> LinkState { currentState }
  public func hostCapabilities() -> Set<String> { declaredCapabilities }
  public func hasWrittenPrompt() -> Bool { sessionPromptWritten }
  func currentConnectionOrigin() -> URL? { activeOrigin }
  func currentWriterGeneration() -> UInt64 { activeWriterGeneration }
  func pendingBusinessWriteCount() -> Int { pendingBusinessWriteIDs.count }
  static let readOnlyMethods: Set<String> = [
    ProtocolV1.Method.hello, ProtocolV1.Method.sessionList, ProtocolV1.Method.sessionTitles,
    ProtocolV1.Method.sessionSnapshot, ProtocolV1.Method.sessionHistory, ProtocolV1.Method.sessionHistoryDeep,
    ProtocolV1.Method.sessionPermissions, ProtocolV1.Method.sessionModels, ProtocolV1.Method.sessionAttachment,
    ProtocolV1.Method.sessionAttachmentPath, ProtocolV1.Method.workspaceList, ProtocolV1.Method.presetsList,
    ProtocolV1.Method.questionList, ProtocolV1.Method.boardSnapshot, ProtocolV1.Method.boardOptions,
    ProtocolV1.Method.jobsList, ProtocolV1.Method.sessionCommands, ProtocolV1.Method.squadsState,
    ProtocolV1.Method.squadsList, ProtocolV1.Method.squadsRuns, ProtocolV1.Method.usageSession,
    ProtocolV1.Method.usageBalance, ProtocolV1.Method.usageStats, ProtocolV1.Method.uiList,
  ]
  nonisolated static func isBusinessWrite(_ method: String) -> Bool { !readOnlyMethods.contains(method) }
  static let preAuthMethods: Set<String> = [
    ProtocolV1.Method.hello, ProtocolV1.Method.pairBegin, ProtocolV1.Method.pairFinish,
  ]
  nonisolated static func isPreAuthMethod(_ method: String) -> Bool { preAuthMethods.contains(method) }
  public func onBecomeLive(_ handler: (@Sendable (Date) -> Void)?) { liveHandler = handler }
  nonisolated static func parseHostCapabilities(_ reply: JSONValue) -> Set<String> {
    Set(reply.array("capabilities").compactMap(\.stringValue))
  }
  public func start() {
    guard runLoop == nil else { return }
    stopped = false; skipBackoffArmed = false; gaveUp = false; consecutiveFailures = 0
    walk.beginEpoch(); startedAtNanos = MonotonicClock.now()
    log.write("LINK", "start \(configuration.socketURL.absoluteString)" + (configuration.lanOrigin.map { " lan=\($0.absoluteString)" } ?? ""))
    runLoop = Task { await self.connectionLoop() }
    if upgradeCheckInterval > .zero {
      upgradeLoop?.cancel()
      upgradeLoop = Task { [weak self] in await self?.runUpgradeLoop() }
    }
  }
  public func stop() {
    stopped = true
    runLoop?.cancel(); runLoop = nil; upgradeLoop?.cancel(); upgradeLoop = nil; retrySleep?.cancel(); retrySleep = nil
    watchdog?.cancel(); watchdog = nil; teardownSocket(); setState(.closed)
  }
  public func setToken(_ value: String?) { token = value }
  public func setLANAddress(_ url: URL?) {
    basePair = OriginFailover(relay: configuration.origin, lan: url, pinned: basePair.pinned)
    // RK-05: defer walk rebuild to rearmWalkIfNeeded() at epoch start.
    log.write("LINK", "lan address " + (url?.absoluteString ?? "cleared"))
  }
  public func adoptAnnouncement(_ announcement: RelayAnnouncement?, record: Bool = false) {
    if let announcement, !RelayAnnouncement.namesSameHost(configuration.origin, announcement.origin) {
      log.write("LINK", "rendezvous \(announcement.origin.absoluteString) names another host than \(configuration.origin.absoluteString); not adopted")
      return
    }
    if record, OriginLedger.announcement() != announcement { OriginLedger.setAnnouncement(announcement) }
    guard announcement != adoptedAnnouncement else { return }
    adoptedAnnouncement = announcement
    log.write("LINK", "rendezvous " + Self.describe(announcement) + "; taking effect at the next connection epoch")
  }
  public func notePaired() { setState(.live(paired: true)) }
  nonisolated static func forcedReconnectPlan(state: LinkState) -> ForcedReconnectPlan {
    switch state {
    case .live: .cancelLiveSocket
    case .connecting, .retrying: .keepInFlightAttempt
    case .idle, .failed, .closed: .skipBackoff
    }
  }
  nonisolated static func retryVerdict(
    attempt: Int, skipBackoff: Bool, policy: ReconnectPolicy, randomFraction: Double, relayFailure: RelayFailure? = nil
  ) -> RetryVerdict {
    if skipBackoff || relayFailure?.disposition == .reconnectNow { return .dialNow }
    return .backOff(policy.jittered(policy.delay(forAttempt: attempt), randomFraction: randomFraction))
  }
  public func reconnectNow(reason: String) {
    if gaveUp {
      log.write("LINK", "forced reconnect (\(reason)) after a give-up: dialling from a fresh loop")
      start(); return
    }
    let plan = Self.forcedReconnectPlan(state: currentState)
    log.write("LINK", "forced reconnect (\(reason))" + (plan == .keepInFlightAttempt ? ", keeping the attempt already in flight" : ""))
    stopForegroundProbe()
    if plan != .keepInFlightAttempt { walk.beginEpoch() }
    if plan == .cancelLiveSocket, let socket {
      activeSocketPairedAuth = false; activeWriterGeneration = upgradePolicy.rotateWriter()
      socket.cancel(with: .goingAway, reason: nil); self.socket = nil; skipBackoffArmed = true
    }
    retrySleep?.cancel(); retrySleep = nil
  }

  // MARK: - Requests
  @discardableResult
  public func request(_ method: String, payload: JSONValue = .object([:])) async throws -> JSONValue {
    try await requestMeasured(method, payload: payload).payload
  }
  public func requestMeasured(_ method: String, payload: JSONValue = .object([:])) async throws -> WireAnswer {
    guard let currentSocket = socket else { throw BridgeRequestFailure.notConnected }
    let preAuth = Self.isPreAuthMethod(method)
    let writerLease = activeWriterGeneration
    guard preAuth || activeSocketPairedAuth,
          upgradePolicy.allowsWrite(writerGeneration: writerLease)
    else { throw BridgeRequestFailure.notConnected }
    let id = nextRequestID; nextRequestID += 1
    let generation = connectionGeneration
    let text = try Envelope.request(id: id, method: method, payload: payload)
    let businessWrite = Self.isBusinessWrite(method)
    let outcome = await withCheckedContinuation { (c: CheckedContinuation<Result<WireAnswer, BridgeRequestFailure>, Never>) in
      pending[id] = c
      pendingGenerations[id] = generation
      if businessWrite { pendingBusinessWriteIDs.insert(id) }
      Task { await self.transmit(text, id: id, method: method, socket: currentSocket, generation: generation, writerLease: writerLease) }
    }
    switch outcome {
    case .success(let answer): return answer
    case .failure(let failure): throw failure
    }
  }
  public func sessionList(since: String?) async throws -> WireAnswer { try await requestMeasured(ProtocolV1.Method.sessionList, payload: SincePayload.make(since)) }
  public func createSession(request: JSONValue) async throws -> JSONValue { try await self.request(ProtocolV1.Method.sessionCreate, payload: request) }
  public func listPresets() async throws -> JSONValue { try await request(ProtocolV1.Method.presetsList) }
  public func forkSession(sessionID: String, atSeq: Int?) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionFork, payload: SessionFork.payload(sessionID: sessionID, atSeq: atSeq))
  }
  public func sessionCommands(sessionID: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionCommands, payload: SessionCommandsRequest.listPayload(sessionID: sessionID))
  }
  public func runSessionCommand(sessionID: String, line: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionCommand, payload: SessionCommandsRequest.commandPayload(sessionID: sessionID, line: line))
  }
  public func sessionPermissions(_ sessionID: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionPermissions, payload: SessionPermissions.request(sessionID: sessionID))
  }
  public func setPermission(sessionID: String, id: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionSetPermission, payload: SessionPermissions.setRequest(sessionID: sessionID, id: id))
  }
  public func sessionModels(_ sessionID: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionModels, payload: ModelCatalog.request(sessionID: sessionID))
  }
  public func setModel(sessionID: String, provider: String, model: String, effort: String?) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionSetModel, payload: ModelCatalog.setRequest(sessionID: sessionID, provider: provider, model: model, effort: effort))
  }
  public func sessionAttachment(sessionID: String, attachmentID: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionAttachment, payload: SessionAttachment.request(sessionID: sessionID, attachmentID: attachmentID))
  }
  public func sessionAttachmentPath(sessionID: String, path: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionAttachmentPath, payload: ToolImageReply.request(sessionID: sessionID, path: path))
  }
  private func transmit(_ text: String, id: Int, method: String, socket expectedSocket: any BridgeSocket, generation: UInt64, writerLease: UInt64) async {
    let preAuth = Self.isPreAuthMethod(method)
    guard pending[id] != nil, socket === expectedSocket, connectionGeneration == generation,
          writerLease == activeWriterGeneration, upgradePolicy.allowsWrite(writerGeneration: writerLease),
          preAuth || activeSocketPairedAuth
    else { fail(id: id, with: .notConnected); return }
    do {
      try await expectedSocket.send(.string(text))
      // CE-18 (RK-04): abort if settled/failed while socket.send was suspended.
      guard pending[id] != nil else { return }
      sentFrames[id] = SentFrame(bytes: text.utf8.count, writtenAtNanos: MonotonicClock.now())
      if method == ProtocolV1.Method.sessionPrompt {
        sessionPromptWritten = true
      }
      log.writeSent(text, detail: "req id=\(id) m=\(method)")
      let budget = requestTimeout
      timeoutTasks[id] = Task { [weak self] in
        try? await Task.sleep(for: budget)
        await self?.fail(id: id, with: .timeout(method: method))
      }
    } catch {
      if connectionGeneration == generation, socket === expectedSocket { noteSocketFailure(error) }
      log.write("WARN", "send failed for \(method): \(error.localizedDescription)")
      fail(id: id, with: .disconnected(method: method))
    }
  }
  private func fail(id: Int, with failure: BridgeRequestFailure) { settle(id: id, with: .failure(failure)) }
  private func settle(id: Int, with outcome: Result<WireAnswer, BridgeRequestFailure>) {
    timeoutTasks.removeValue(forKey: id)?.cancel()
    if let frame = sentFrames.removeValue(forKey: id) { settledWriteNanos = frame.writtenAtNanos }
    pendingGenerations.removeValue(forKey: id)
    pendingBusinessWriteIDs.remove(id)
    pending.removeValue(forKey: id)?.resume(returning: outcome)
  }
  private func failAllPending(reason: BridgeRequestFailure) {
    for (id, c) in pending { timeoutTasks.removeValue(forKey: id)?.cancel(); c.resume(returning: .failure(reason)) }
    pending.removeAll(); sentFrames.removeAll(); pendingGenerations.removeAll(); pendingBusinessWriteIDs.removeAll()
  }

  // MARK: - Connection loop
  private func connectionLoop() async {
    var supervised: SupervisedSocket?
    while !stopped, !Task.isCancelled {
      if supervised == nil {
        rearmWalkIfNeeded()
        let role = walk.role, origin = walk.origin ?? configuration.origin
        do {
          supervised = try await dialAndHandshake(origin: origin, role: role)
        } catch is ConnectionSupersededError {
          supervised = activeReader.map {
            SupervisedSocket(reader: $0, generation: connectionGeneration, role: activeRole, origin: activeOrigin ?? origin)
          }
          continue
        } catch {
          let keepGoing = await recoverFromConnectionFailure(error, role: role, origin: origin)
          guard keepGoing else { break }
          continue
        }
      }
      guard let current = supervised else { continue }
      do {
        try await current.reader.value
        throw BridgeClientError.disconnected
      } catch {
        if stopped || Task.isCancelled { break }
        if connectionGeneration != current.generation {
          supervised = activeReader.map {
            SupervisedSocket(reader: $0, generation: connectionGeneration, role: activeRole, origin: activeOrigin ?? current.origin)
          }
          continue
        }
        supervised = nil
        let keepGoing = await recoverFromConnectionFailure(error, role: current.role, origin: current.origin)
        guard keepGoing else { break }
      }
    }
    if stopped || Task.isCancelled { setState(.closed) }
  }
  private func recoverFromConnectionFailure(_ error: any Error, role: BridgeAddressRole, origin: URL) async -> Bool {
    stopWatchdog()
    let status = dialHTTPStatus; dialHTTPStatus = nil
    let relayFailure = dialRelayFailure; dialRelayFailure = nil
    let socketError = socketFailure; socketFailure = nil
    teardownSocket()
    guard !stopped, !Task.isCancelled else { return false }
    let failure = LinkFailure.classify(error, httpStatus: status, origin: origin, socketError: socketError, relayFailure: relayFailure)
    let forced = skipBackoffArmed; skipBackoffArmed = false
    if !forced {
      emit(.linkFailure(failure))
      switch walk.step(after: failure.kind) {
      case .switched(let next, let nextOrigin):
        log.write("LINK", "address \(role.rawValue) failed (\(failure.summary)); switching to the \(next.rawValue) \(nextOrigin.absoluteString)")
        emit(.notice("dialling the \(next.rawValue) address \(nextOrigin.absoluteString)"))
        return true
      case .newEpoch:
        log.write("LINK", "address \(role.rawValue) failed (\(failure.summary)); epoch over, the next dial is the \(walk.role.rawValue) again")
      case .held:
        log.write("LINK", "address \(role.rawValue) failed (\(failure.summary)); keeping it, \(failure.kind.rawValue) is not about the address")
      }
    }
    consecutiveFailures += 1
    guard policy.shouldRetry(afterAttempts: consecutiveFailures) else {
      log.write("LINK", "gave up after \(consecutiveFailures) attempts: \(failure.summary)")
      setState(.failed(failure.summary)); gaveUp = true; runLoop = nil
      return false
    }
    switch Self.retryVerdict(attempt: consecutiveFailures, skipBackoff: forced, policy: policy, randomFraction: Double.random(in: 0...1), relayFailure: relayFailure) {
    case .dialNow:
      log.write("LINK", "retry #\(consecutiveFailures) now, no backoff: \(forced ? "a forced reconnect ended this socket" : "the relay named a retryable cause") (\(failure.summary))")
    case .backOff(let delay):
      log.write("LINK", String(format: "retry #%d in %.2fs (%@)", consecutiveFailures, delay.seconds, failure.summary))
      setState(.retrying(attempt: consecutiveFailures, delaySeconds: delay.seconds, reason: failure.summary))
      let sleep = Task { _ = try? await Task.sleep(for: delay) }
      retrySleep = sleep; await sleep.value; retrySleep = nil
    }
    return true
  }
  private func dialAndHandshake(origin: URL, role: BridgeAddressRole) async throws -> SupervisedSocket {
    connectionGeneration &+= 1
    let generation = connectionGeneration
    activeWriterGeneration = upgradePolicy.rotateWriter()
    sequence.reset(); declaredCapabilities = []; settledWriteNanos = nil; socketFailure = nil
    activeOrigin = origin; activeRole = role; activeSocketPairedAuth = false
    activeHostIdentity = nil
    setState(.connecting); emit(.dialling(origin: origin, role: role))
    var urlRequest = URLRequest(url: origin.appending(path: ProtocolV1.wsPath))
    urlRequest.timeoutInterval = configuration.dialTimeout.seconds
    if let token, !token.isEmpty { urlRequest.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
    let socket: any BridgeSocket
    if let socketFactory { socket = socketFactory(urlRequest) } else { socket = session.webSocketTask(with: urlRequest) }
    socket.maximumMessageSize = Self.transportMessageBytes
    self.socket = socket; lastReceivedAtNanos = MonotonicClock.now()
    let dialStartedAt = lastReceivedAtNanos
    transport?.noteDialStart(task: socket.taskIdentifier)
    log.write("LINK", "dial \(origin.appending(path: ProtocolV1.wsPath).absoluteString) auth=\(token?.isEmpty == false ? "bearer" : "none") task=\(socket.taskIdentifier) role=\(role.rawValue)")
    socket.resume()
    let reader = Task { try await self.receiveLoop(socket: socket, generation: generation) }
    activeReader = reader
    do {
      let reply = try await request(ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
      guard generation == connectionGeneration, !stopped, !Task.isCancelled else { throw ConnectionSupersededError.superseded }
      let helloWrittenAt = settledWriteNanos ?? dialStartedAt
      let paired = reply.string("auth") == "paired"
      declaredCapabilities = Self.parseHostCapabilities(reply)
      activeSocketPairedAuth = paired
      activeHostIdentity = reply["transport"]?.string("hostIdentity")
      log.write("LINK", "hello ok server=\(reply.string("server") ?? "?") minor=\(reply.int("minor") ?? -1) auth=\(reply.string("auth") ?? "?") resume=\(reply.string("resume") ?? "?") capabilities=\(declaredCapabilities.sorted().joined(separator: ",")) dial=\(MonotonicClock.milliseconds(since: dialStartedAt))ms hello=\(MonotonicClock.milliseconds(since: helloWrittenAt))ms")
      setState(.live(paired: paired)); consecutiveFailures = 0; startWatchdog()
      await adoptRelayAnnouncement(from: reply, paired: paired)
      offerRelayGrant(paired: paired, hostServes: declaredCapabilities)
      return SupervisedSocket(reader: reader, generation: generation, role: role, origin: origin)
    } catch {
      reader.cancel()
      guard generation == connectionGeneration else { throw ConnectionSupersededError.superseded }
      dialHTTPStatus = transport?.takeHTTPStatus(task: socket.taskIdentifier) ?? (socket.response as? HTTPURLResponse)?.statusCode
      noteRelayClose(of: socket); throw error
    }
  }

  // MARK: - Relay rendezvous & grant
  nonisolated static func relayAnnouncement(in reply: JSONValue) -> RelayAnnouncement? {
    guard let text = reply["relay"]?.string("origin"), let origin = URL(string: text),
          let scheme = origin.scheme?.lowercased(), ["ws", "wss", "http", "https"].contains(scheme),
          let host = origin.host(), !host.isEmpty else { return nil }
    return RelayAnnouncement(origin: origin)
  }
  nonisolated static func describe(_ announcement: RelayAnnouncement?) -> String {
    guard let announcement else { return "none, the relay this client was built with" }
    return announcement.origin.absoluteString + (announcement.secondary.map { " (second candidate \($0.absoluteString))" } ?? " (no second candidate)")
  }
  private var pair: OriginFailover { adoptedAnnouncement.map(basePair.following) ?? basePair }
  private func rearmWalkIfNeeded() {
    guard walk.isAtEpochStart, walk.pair != pair else { return }
    walk = FailoverWalk(pair)
    log.write("LINK", "dialling the host's rendezvous " + Self.describe(adoptedAnnouncement))
  }
  private func adoptRelayAnnouncement(from reply: JSONValue, paired: Bool) async {
    guard paired else { return }
    guard let announced = Self.relayAnnouncement(in: reply) else { adoptAnnouncement(nil, record: true); return }
    guard await relayTier.follows() else { return }
    adoptAnnouncement(announced, record: true)
  }
  nonisolated static func relayGrantVerdict(paired: Bool, capabilities: Set<String>, grant: @Sendable () async -> String?) async -> RelayGrantVerdict {
    guard capabilities.contains(relayTierCapability) else { return .notAsked("the host doesn't advertise \(relayTierCapability)") }
    guard paired else { return .unanswered("this connection isn't paired") }
    guard let value = await grant(), !value.isEmpty else { return .unanswered("this phone has no relay grant to hand over") }
    return .send(value)
  }
  nonisolated static func relayGrantPayload(_ grant: String) -> JSONValue { .object(["grant": .string(grant)]) }
  private func offerRelayGrant(paired: Bool, hostServes capabilities: Set<String>) {
    Task { [weak self] in
      guard let self else { return }
      let tier = self.relayTier
      switch await BridgeClient.relayGrantVerdict(paired: paired, capabilities: capabilities, grant: { await tier.grant() }) {
      case .send(let value): await self.writeRelayGrant(value)
      case .unanswered(let why): await self.log.write("LINK", "relay grant nothing sent: " + why)
      case .notAsked: break
      }
    }
  }
  private func writeRelayGrant(_ grant: String) async {
    do {
      let answer = try await request(Self.relayGrantMethod, payload: Self.relayGrantPayload(grant))
      log.write("LINK", "relay grant " + (answer.bool("ok") == true ? "handed over, the host took it" : "handed over, the host answered without ok:true"))
    } catch { log.write("LINK", "relay grant refused: " + Self.describe(error)) }
  }

  // MARK: - Direct upgrade from a live fallback
  private func runUpgradeLoop() async {
    while !Task.isCancelled, !stopped {
      do { try await Task.sleep(for: upgradeCheckInterval) } catch { return }
      if Task.isCancelled || stopped { return }
      _ = await attemptDirectUpgrade()
    }
  }
  private func activeRouteTier() -> RouteTier? {
    if activeRole == .relay { return .relay }
    guard let activeOrigin else { return .lan }
    return RouteCandidate.legacyDirect(origin: activeOrigin)?.tier ?? .lan
  }
  @discardableResult
  func attemptDirectUpgrade(now: Date = Date()) async -> Bool {
    upgradePolicy.pinnedOverride = basePair.pinned || configuration.pinnedOrigin
    guard !stopped, currentState.isLive, let activeSocket = socket,
          let activeTier = activeRouteTier(),
          let token, !token.isEmpty,
          let targetOrigin = pair.orderedTargets.first(where: { $0.role == .lan })?.origin,
          let baseTarget = RouteCandidate.legacyDirect(origin: targetOrigin),
          targetOrigin != activeOrigin
    else { return false }
    let target = RouteCandidate(
      candidateId: baseTarget.candidateId, origin: baseTarget.origin, tier: baseTarget.tier, role: baseTarget.role,
      expectedHostIdentity: baseTarget.expectedHostIdentity ?? activeHostIdentity)
    let probeContext = RouteUpgradeContext(
      activeOrigin: activeOrigin, activeTier: activeTier, activeLive: currentState.isLive,
      activeAuthenticated: activeSocketPairedAuth, target: target, targetReady: false,
      hasDeviceToken: true, pendingBusinessWrites: pendingBusinessWriteIDs.count)
    guard upgradePolicy.beginProbe(for: probeContext, at: now) else { return false }
    log.write("LINK", "probing direct upgrade \(target.origin.absoluteString) while keeping \(activeOrigin?.absoluteString ?? "current") live")
    guard let probed = await probeDirectCandidate(target, token: token) else {
      upgradePolicy.failProbe(target: target, at: Date())
      return false
    }
    let sameActive = self.socket === activeSocket && currentState.isLive && !stopped
    let decision = upgradePolicy.decision(for: RouteUpgradeContext(
      activeOrigin: self.activeOrigin, activeTier: activeRouteTier(), activeLive: sameActive,
      activeAuthenticated: activeSocketPairedAuth, target: target, targetReady: true,
      hasDeviceToken: token.isEmpty == false, pendingBusinessWrites: pendingBusinessWriteIDs.count), at: Date(), holdingProbeSlot: true)
    guard sameActive, decision == .upgrade(target) else {
      probed.socket.cancel(with: .goingAway, reason: nil)
      upgradePolicy.cancelAttempt()
      log.write("LINK", "direct upgrade to \(target.origin.absoluteString) aborted after probe (\(sameActive ? "policy hold" : "active link changed")); keeping current connection")
      return false
    }
    commitDirectUpgrade(probed: probed, target: target, at: Date())
    return true
  }
  func probeDirectCandidate(_ candidate: RouteCandidate, token: String) async -> ProbedDirectConnection? {
    var urlRequest = URLRequest(url: candidate.origin.appending(path: ProtocolV1.wsPath))
    urlRequest.timeoutInterval = configuration.dialTimeout.seconds
    urlRequest.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    let task: any BridgeSocket
    if let socketFactory { task = socketFactory(urlRequest) } else { task = session.webSocketTask(with: urlRequest) }
    task.maximumMessageSize = Self.transportMessageBytes
    task.resume()
    let helloID = 1, timeout = configuration.dialTimeout
    let reply: JSONValue
    do {
      let text = try Envelope.request(id: helloID, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
      try await task.send(.string(text))
      reply = try await withThrowingTaskGroup(of: JSONValue.self) { group -> JSONValue in
        group.addTask {
          while !Task.isCancelled {
            let message = try await task.receive()
            guard let text = try? BridgeClient.jsonText(from: message),
                  let frame = try? Envelope.decode(text) else { continue }
            if case .response(let id, let ok, let result, let failure) = frame, id == helloID {
              guard ok, let result else {
                if let failure { throw BridgeRequestFailure.refused(failure) }
                throw BridgeClientError.disconnected
              }
              return result
            }
          }
          throw BridgeClientError.disconnected
        }
        group.addTask {
          try await Task.sleep(for: timeout)
          throw BridgeRequestFailure.timeout(method: ProtocolV1.Method.hello)
        }
        do {
          guard let first = try await group.next() else { throw BridgeClientError.disconnected }
          group.cancelAll()
          return first
        } catch {
          task.cancel(with: .goingAway, reason: nil)
          group.cancelAll()
          throw error
        }
      }
    } catch {
      task.cancel(with: .goingAway, reason: nil)
      log.write("LINK", "direct probe failed \(candidate.origin.absoluteString): \(Self.describe(error))")
      return nil
    }
    let protoOK = reply.int("proto") == ProtocolV1.proto
    let identityOK = candidate.expectedHostIdentity.map { reply["transport"]?.string("hostIdentity") == $0 } ?? true
    guard protoOK, reply.string("auth") == "paired", identityOK else {
      task.cancel(with: .goingAway, reason: nil)
      log.write("LINK", "direct probe refused \(candidate.origin.absoluteString): protoOK=\(protoOK) auth=\(reply.string("auth") ?? "?") identityOK=\(identityOK)")
      return nil
    }
    log.write("LINK", "direct probe ready \(candidate.origin.absoluteString) auth=paired")
    return ProbedDirectConnection(socket: task, capabilities: Self.parseHostCapabilities(reply))
  }
  private func commitDirectUpgrade(probed: ProbedDirectConnection, target: RouteCandidate, at now: Date) {
    let oldSocket = self.socket, oldReader = activeReader
    let oldWriter = activeWriterGeneration
    let newWriter = upgradePolicy.completeSwitch(to: target, at: now)
    connectionGeneration &+= 1
    let generation = connectionGeneration
    sequence.reset(); declaredCapabilities = probed.capabilities; settledWriteNanos = nil; socketFailure = nil
    dialHTTPStatus = nil; dialRelayFailure = nil; lastReceivedAtNanos = MonotonicClock.now()
    activeOrigin = target.origin; activeRole = target.role; activeWriterGeneration = newWriter
    activeSocketPairedAuth = true
    failAllPending(reason: .disconnected(method: "connection"))
    self.socket = probed.socket
    activeReader = Task { try await self.receiveLoop(socket: probed.socket, generation: generation) }
    stopWatchdog(); startWatchdog()
    oldSocket?.cancel(with: .goingAway, reason: nil); oldReader?.cancel()
    log.write("LINK", "direct upgrade committed \(target.origin.absoluteString) writer=\(oldWriter)->\(newWriter) task=\(probed.socket.taskIdentifier)")
    emit(.dialling(origin: target.origin, role: target.role))
    emit(.link(currentState))
    emit(.gap(expected: 1, received: 1))
  }

  // MARK: - Receive & frame dispatch
  nonisolated static func jsonText(from message: URLSessionWebSocketTask.Message) throws -> String {
    switch message {
    case .string(let v): return v
    case .data(let v): return try Envelope.inflate(v)
    @unknown default: throw EnvelopeError.malformed("unsupported WebSocket message kind")
    }
  }
  private func receiveLoop(socket: any BridgeSocket, generation: UInt64) async throws {
    while !stopped, !Task.isCancelled {
      let message: URLSessionWebSocketTask.Message
      do { message = try await socket.receive() }
      catch {
        if !Task.isCancelled, !stopped, generation == connectionGeneration {
          noteSocketFailure(error)
          log.write("LINK", "socket died: \(Self.describe(error)) (since=\(String(format: "%.1f", MonotonicClock.seconds(since: lastReceivedAtNanos)))s)")
          noteRelayClose(of: socket); failAllPending(reason: .disconnected(method: "connection"))
        }
        throw error
      }
      guard generation == connectionGeneration, !Task.isCancelled else { throw BridgeClientError.disconnected }
      lastReceivedAtNanos = MonotonicClock.now()
      switch message {
      case .string(let text):
        do { let frame = try Envelope.decode(text); dispatchFrame(frame, byteCount: text.utf8.count, socket: socket) { log.writeReceived(text, detail: $0) } }
        catch { log.write("WARN", "undecodable frame: \(error.localizedDescription)") }
      case .data(let compressed):
        do { let d = try Envelope.decodeDeflated(compressed); dispatchFrame(d.frame, byteCount: d.utf8Data.count, socket: socket) { log.writeReceived(utf8Data: d.utf8Data, detail: $0) } }
        catch { log.write("WARN", "undecodable frame: \(error.localizedDescription)") }
      @unknown default: log.write("WARN", "undecodable frame: unsupported WebSocket message kind")
      }
    }
  }
  private func noteSocketFailure(_ error: any Error) { if socketFailure == nil { socketFailure = error } }
  func peerClosed(task: Int, close: WebSocketClose) {
    guard let socket, socket.taskIdentifier == task, !stopped else { return }
    noteRelayClose(of: socket, close: close); failAllPending(reason: .disconnected(method: "connection"))
  }
  private func noteRelayClose(of socket: any BridgeSocket, close: WebSocketClose? = nil) {
    guard dialRelayFailure == nil else { return }
    let record = close ?? transport?.takeClose(task: socket.taskIdentifier)
    let raw = record?.code ?? (socket.closeCode == .invalid ? nil : socket.closeCode.rawValue)
    let reason = record?.reason ?? socket.closeReason.flatMap { String(data: $0, encoding: .utf8) }
    guard let failure = RelayCloseCode.failure(for: raw, reason: reason) else { return }
    dialRelayFailure = failure
    log.write("LINK", "socket ended by the relay (\(close != nil ? "delegate" : (record == nil ? "task" : "record"))): \(failure.summary)")
  }
  private func dispatchFrame(_ frame: ServerFrame, byteCount: Int, socket: any BridgeSocket, recordLog: (String) -> Void) {
    switch frame {
    case .response(let id, let ok, let result, let failure):
      if let sent = sentFrames[id] {
        recordLog("res id=\(id) ok=\(ok) rtt=\(MonotonicClock.milliseconds(since: sent.writtenAtNanos))ms req=\(sent.bytes)B res=\(byteCount)B")
      } else { recordLog("res id=\(id) ok=\(ok)") }
      guard pendingGenerations[id] == connectionGeneration else { return }
      if ok { settle(id: id, with: .success(WireAnswer(payload: result ?? .null, bytes: byteCount))) }
      else { settle(id: id, with: .failure(.refused(failure ?? BridgeFailure(code: ProtocolV1.Code.internalError, message: "the bridge refused without a detail block")))) }
    case .event(let seq, let topic, let payload):
      let verdict = sequence.observe(seq: seq)
      recordLog("ev seq=\(seq) m=\(topic) [\(Self.describe(verdict))]")
      // CE-12 (RK-03): drop duplicate events without re-emitting.
      if case .duplicate = verdict { return }
      if case .gap(let expected, let received) = verdict { emit(.gap(expected: expected, received: received)) }
      emit(.event(seq: seq, topic: topic, payload: payload))
    case .ping(let ts): recordLog("ping"); Task { await self.answerPing(ts: ts, socket: socket) }
    case .pong: recordLog("pong")
    }
  }
  private func answerPing(ts: Double, socket: any BridgeSocket) async {
    guard let text = try? Envelope.pong(ts: ts) else { return }
    do { try await socket.send(.string(text)); log.writeSent(text, detail: "pong") }
    catch { log.write("WARN", "pong failed: \(error.localizedDescription)") }
  }

  // MARK: - Watchdog & foreground probe
  private func startWatchdog() {
    watchdog?.cancel()
    watchdog = Task { [weak self] in
      while !Task.isCancelled {
        try? await Task.sleep(for: Self.livenessTickInterval)
        guard let self else { return }
        await self.watchdogTick()
      }
    }
  }
  private func stopWatchdog() { watchdog?.cancel(); watchdog = nil }
  private func stopForegroundProbe() { foregroundProbe?.cancel(); foregroundProbe = nil }
  private func watchdogTick() {
    guard currentState.isLive, let socket else { return }
    let idle = MonotonicClock.seconds(since: lastReceivedAtNanos)
    switch Self.livenessAction(idle: .seconds(idle)) {
    case .wait: return
    case .drop:
      log.write("LINK", String(format: "watchdog: no frame for %.1fs, dropping the socket since=%.1fs", idle, idle))
      self.socket = nil; activeSocketPairedAuth = false; activeWriterGeneration = upgradePolicy.rotateWriter()
      socket.cancel(with: .goingAway, reason: nil)
    case .probe:
      guard let text = try? Envelope.ping(ts: Date().timeIntervalSince1970 * 1000) else { return }
      Task { [weak self] in
        if (try? await socket.send(.string(text))) != nil { self?.log.writeSent(text, detail: "ping idle=\(Int(idle))s") }
      }
    }
  }
  public func probeOnForeground() async {
    guard currentState.isLive, let socket else { return }
    stopForegroundProbe()
    let sentAt = Self.monotonicSeconds(MonotonicClock.now())
    guard let text = try? Envelope.ping(ts: Date().timeIntervalSince1970 * 1000) else { return }
    guard (try? await socket.send(.string(text))) != nil else { return }
    // CE-18 (RK-06): re-check socket identity and cancel any concurrent probe started during await.
    guard currentState.isLive, let currentSocket = self.socket, currentSocket === socket else { return }
    stopForegroundProbe(); log.writeSent(text, detail: "ping foreground")
    foregroundProbe = Task { [weak self] in
      try? await Task.sleep(for: Self.foregroundProbeDeadline)
      guard !Task.isCancelled else { return }
      await self?.foregroundProbeExpired(sentAt: sentAt)
    }
  }
  private func foregroundProbeExpired(sentAt: Double) {
    guard !Task.isCancelled else { return }
    foregroundProbe = nil
    guard currentState.isLive, let socket else { return }
    let now = Self.monotonicSeconds(MonotonicClock.now()), lastReceived = Self.monotonicSeconds(lastReceivedAtNanos)
    guard Self.foregroundProbeVerdict(sentAt: sentAt, now: now, lastReceived: lastReceived) == .dead else { return }
    log.write("LINK", String(format: "foreground probe: no frame in %.1fs, dropping the socket since=%.1fs", Self.foregroundProbeDeadline.seconds, now - lastReceived))
    self.socket = nil; activeSocketPairedAuth = false; activeWriterGeneration = upgradePolicy.rotateWriter()
    socket.cancel(with: .goingAway, reason: nil)
  }

  // MARK: - Plumbing
  private func teardownSocket() {
    stopForegroundProbe(); failAllPending(reason: .disconnected(method: "connection"))
    connectionGeneration &+= 1
    activeSocketPairedAuth = false; activeHostIdentity = nil
    activeWriterGeneration = upgradePolicy.rotateWriter()
    activeReader?.cancel(); activeReader = nil
    if let socket { socket.cancel(with: .goingAway, reason: nil); self.socket = nil }
  }
  private func setState(_ next: LinkState) {
    guard next != currentState else { return }
    let becameLive = next.isLive && !currentState.isLive
    currentState = next
    let sinceStart = next.isLive && startedAtNanos != 0 ? String(format: " +%.3fs", MonotonicClock.seconds(since: startedAtNanos)) : ""
    log.write("LINK", "state=\(next.label)\(sinceStart)")
    emit(.link(next))
    if becameLive { liveHandler?(Date()) }
  }
  private func emit(_ signal: BridgeSignal) { signalsContinuation?.yield(signal) }
  private func clearSignals(id: UInt64) {
    // CE-18: only clear active continuation when this termination belongs to current stream.
    guard signalsStreamID == id else { return }
    signalsContinuation = nil
  }
  private static func describe(_ verdict: SeqTracker.Verdict) -> String {
    switch verdict {
    case .opened: "seq-open"
    case .contiguous: "seq-ok"
    case .gap(let e, let r): "seq-GAP expected=\(e) got=\(r)"
    case .duplicate(let r): "seq-dup=\(r)"
    }
  }
  private static func describe(_ error: any Error) -> String {
    (error as? EnvelopeError)?.localizedDescription ?? (error as? BridgeRequestFailure)?.diagnostic
      ?? (error as? BridgeClientError)?.localizedDescription ?? error.localizedDescription
  }
}

public enum BridgeClientError: Error, Sendable, LocalizedError {
  case disconnected, upgradeRejected(status: Int)
  public var errorDescription: String? {
    switch self {
    case .disconnected: "the connection ended"
    case .upgradeRejected(let status): "the origin answered HTTP \(status) instead of a WebSocket upgrade"
    }
  }
}
