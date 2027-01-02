import Foundation
@preconcurrency import WebRTC

public struct BridgeConfiguration: Sendable, Equatable {
  public var origin: URL
  public var token: String?
  public var lanOrigin: URL?
  public var dialTimeout: Duration
  public var pinnedOrigin: Bool
  public var deviceID: String?
  public var hostPublicKey: String?
  public var hostIdentity: String?
  public var customStunServers: [StunEndpoint]
  public var standalone: StandaloneRelayBinding?
  public var bindingBlocked: Bool
  public init(
    origin: URL, token: String? = nil, lanOrigin: URL? = nil, dialTimeout: Duration = .seconds(8), pinnedOrigin: Bool = false,
    deviceID: String? = nil, hostPublicKey: String? = nil, hostIdentity: String? = nil,
    customStunServers: [StunEndpoint] = [],
    standalone: StandaloneRelayBinding? = nil, bindingBlocked: Bool = false
  ) {
    self.origin = origin; self.token = token; self.lanOrigin = lanOrigin; self.dialTimeout = dialTimeout
    self.pinnedOrigin = pinnedOrigin
    self.deviceID = deviceID; self.hostPublicKey = hostPublicKey; self.hostIdentity = hostIdentity
    self.customStunServers = customStunServers
    self.standalone = standalone; self.bindingBlocked = bindingBlocked
  }
  public var socketURL: URL { origin.appending(path: ProtocolV1.wsPath) }
}

public struct SecureBridgeOptions: Sendable {
  public var deviceID: String?
  public var hostPublicKey: String?
  public var hostIdentity: String?
  public var deviceSigner: (any DeviceSigner)?
  public var securePinned: Bool
  public var autoDiscoverPairing: Bool
  public var trustStore: (any HostTrustStoring)?
  public init(
    deviceID: String? = nil,
    hostPublicKey: String? = nil,
    hostIdentity: String? = nil,
    deviceSigner: (any DeviceSigner)? = nil,
    securePinned: Bool = false,
    autoDiscoverPairing: Bool = true,
    trustStore: (any HostTrustStoring)? = nil
  ) {
    self.deviceID = deviceID; self.hostPublicKey = hostPublicKey; self.hostIdentity = hostIdentity
    self.deviceSigner = deviceSigner; self.securePinned = securePinned
    self.autoDiscoverPairing = autoDiscoverPairing; self.trustStore = trustStore
  }
}

public enum SecureBridgeError: Error, Sendable, LocalizedError, Equatable {
  case prerequisitesMissing
  case invalidHostPin
  case hostIdentityMismatch
  case securePinnedRequiresSecureSession
  case handshakeFailed(String)
  case handshakeTimeout
  case secureSessionRequired
  case sessionIdReused
  case invalidReadTokenGrant

  public var errorDescription: String? {
    switch self {
    case .prerequisitesMissing: "secure.session.v1 prerequisites are not held"
    case .invalidHostPin: "host public key pin is invalid"
    case .hostIdentityMismatch: "host identity does not match the pinned host identity"
    case .securePinnedRequiresSecureSession: "this pairing is securePinned and the host did not offer secure.session.v1"
    case .handshakeFailed(let reason): "secure.session.v1 handshake failed: \(reason)"
    case .handshakeTimeout: "secure.session.v1 handshake timed out"
    case .secureSessionRequired: "this method requires an Active secure.session.v1 connection"
    case .sessionIdReused: "secure.session.v1 sessionId was reused"
    case .invalidReadTokenGrant: "rendezvous readToken response failed validation"
    }
  }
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
  static let policyViolationClose: URLSessionWebSocketTask.CloseCode = .policyViolation

  // MARK: - Liveness thresholds
  static let livenessTickInterval: Duration = .seconds(2)
  static let livenessProbeInterval: Duration = .seconds(8)
  static let livenessDropInterval: Duration = .seconds(30)
  static let foregroundProbeDeadline: Duration = .seconds(5)
  static let bondFailureCooldownMs: Int64 = 15_000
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
  private let configurationBindingBlocked: Bool
  private let log: EventLog
  private let policy: ReconnectPolicy
  private let requestTimeout: Duration
  private let session: URLSession
  private let transport: TransportMetricsDelegate?
  private let relayTier: RelayTierPolicy
  private let socketFactory: (@Sendable (URLRequest) -> any BridgeSocket)?
  private let upgradeCheckInterval: Duration
  private let secureOptions: SecureBridgeOptions
  private let readTokenStore: any RendezvousReadTokenStoring
  private let injectedHostLedger: HostLedger?
  private lazy var defaultTrustStore: any HostTrustStoring =
    secureOptions.trustStore ?? (secureOptions.autoDiscoverPairing ? KeychainHostTrustStore() : InMemoryHostTrustStore())
  private lazy var defaultHostLedger: HostLedger = injectedHostLedger ?? HostLedger()
  private let fallbackReadTokens = InMemoryRendezvousReadTokenStore()
  private var autoSignerLoaded = false
  private var autoSigner: (any DeviceSigner)?
  private var lastSecureSessionID: String?
  private var upgradePolicy: RouteUpgradePolicy
  private var socket: (any BridgeSocket)?
  private var activeReader: Task<Void, Error>?
  private var bond: RouteBond?
  private var webRtc: WebRtcDirect?
  private var bondFailureNanos: UInt64?
  private var bondPump: Task<Void, Never>?
  private var bondNegotiatingGeneration: UInt64?
  private var bondUnavailableGeneration: UInt64?
  private var pendingEarlyBondFrames: [String] = []
  private var plainAeadSendInFlight = 0
  private var plainAeadSendDrainWaiters: [CheckedContinuation<Void, Never>] = []
  private var directForeground = true
  private var directDiagnostic: DirectDiagnostic?
  private var customStunServers: [StunEndpoint]
  private let lowPowerMode: @Sendable () -> Bool
  private var activeOrigin: URL?
  private var routeMode = RouteMode.automatic
  private var lockedOrigin: URL?
  private var routeHandshakeMs: Int64 = 0
  private var routeRoundTripMs: Int64?
  private var nextRouteRefreshAtMs: Int64 = 0
  private var activeRole: BridgeAddressRole = .relay
  private var activeWriterGeneration: UInt64 = 0
  private var activeCatalogEpoch: UInt64 = 1
  private var connectionGeneration: UInt64 = 0
  private var activeSocketPairedAuth = false
  private var activeHostIdentity: String?
  private var token: String?
  private var runLoop, watchdog, foregroundProbe, retrySleep: Task<Void, Never>?
  private var upgradeLoop: Task<Void, Never>?
  private var skipBackoffArmed = false, stopped = false, gaveUp = false, sessionPromptWritten = false
  private var consecutiveFailures = 0, nextRequestID = 1
  private var signalsContinuations: [UInt64: AsyncStream<BridgeSignal>.Continuation] = [:]
  private var signalsStreamID: UInt64 = 0
  private var pending: [Int: CheckedContinuation<Result<WireAnswer, BridgeRequestFailure>, Never>] = [:]
  private var pendingGenerations: [Int: UInt64] = [:]
  private var pendingBusinessWriteIDs: Set<Int> = []
  private var timeoutTasks: [Int: Task<Void, Never>] = [:]
  private var imageReaders: Set<UUID> = []
  private var imageWaiters: [(ticket: UUID, continuation: CheckedContinuation<Bool, Never>)] = []
  private var sequence = SeqTracker()
  private var lastReceivedAtNanos = MonotonicClock.now()
  private var lastProbeSentAtNanos: UInt64 = 0
  private var startedAtNanos: UInt64 = 0
  private var sentFrames: [Int: SentFrame] = [:]
  private var settledWriteNanos: UInt64?
  private var currentState: LinkState = .idle
  private var walk: FailoverWalk
  private var dialHTTPStatus: Int?
  private var waitingForGateway = false
  private var dialRelayFailure: RelayFailure?
  private var socketFailure: (any Error)?
  private var connectionFailure: BridgeRequestFailure?
  private var lastEmittedLinkFailure: LinkFailure?
  private var pairingBootstrapToken: String?
  private var aeadSession: BridgeAeadSession?
  private var framePackets = FramePacketAssembler()
  private var uplinkScheduler = RelayUplinkScheduler()
  private var uplinkContinuations: [UUID: CheckedContinuation<Void, any Error>] = [:]
  private var activeUplinkPumpID: UUID?
  private var aeadFailure: (any Error)?
  private var aeadConfirmSent = false
  private var declaredCapabilities: Set<String> = []
  private var clientHelloCapabilities: Set<String> = []
  private struct HelloSecureMaterial {
    let pin: HostTrustPin
    let deviceID: String
    let signer: any DeviceSigner
  }
  private var helloSecureMaterial: HelloSecureMaterial?
  private struct NegotiatingSecure {
    let generation: UInt64
    let handshake: ClientSecureHandshake
    let material: HelloSecureMaterial
    let hostRecordID: String?
  }
  private var negotiatingSecure: NegotiatingSecure?
  private var secureHandshakeContinuation: CheckedContinuation<Bool, Never>?
  private var secureHandshakeTimeoutTask: Task<Void, Never>?
  private var secureCodec: SecureRecordCodec?
  private var secureCodecGeneration: UInt64 = 0
  private var secureSendTail: Task<Void, Never>?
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
    var catalogEpoch: UInt64 = 0
    var secureCodec: SecureRecordCodec? = nil
    var aead: BridgeAeadSession? = nil
    var clientHelloCapabilities: Set<String> = []
    var hostIdentity: String? = nil
    var trustPin: HostTrustPin? = nil
    var helloReply: JSONValue = .null
  }
  private struct DetailedProbeResult {
    let connection: ProbedDirectConnection?
    let failureClass: RouteProbeFailureClass?
    let proto: Int
    let helloOk: Bool
    let authPaired: Bool
    let identityMatched: Bool
    let metadataMatched: Bool
    let capabilityMatched: Bool
    let secureSessionRequired: Bool
    let secureSessionActive: Bool
    let rttMs: Int64
    let httpStatus: Int?
  }
  private struct RaceActionSummary {
    var committed: SupervisedSocket? = nil
    var halt: RouteRaceHaltReason? = nil
    var failedCandidateIds: [String] = []
  }
  private enum ColdRaceOutcome {
    case committed(SupervisedSocket)
    case credentialFailure(role: BridgeAddressRole, origin: URL, httpStatus: Int?)
    case fallbackToWalk
    case failed(role: BridgeAddressRole, origin: URL, httpStatus: Int?)
  }
  private enum ConnectionSupersededError: Error { case superseded }
  private let routeBook: RouteBook
  private let routeRaceConfig: RouteRaceConfig
  private var routeRacer: RouteRacer
  private var catalogEpoch: UInt64 = 1
  private var networkMonitor: NetworkGenerationMonitor?
  private var networkSnapshot: NetworkPathSnapshot?
  private var networkGeneration: UInt64 = 1
  private var networkContextKey: String = "initial"
  private var bonjourDiscovery: BonjourDiscovery?
  private var bonjourCandidates: [RouteCandidate] = []
  private var externalDiscoveredCandidates: [RouteCandidate] = []
  private var activeRouteCandidate: RouteCandidate?
  private var learnedHostIdentity: String?
  private var learnedBootId: String?
  private var learnedBundleGeneration: Int64 = 0
  private var learnedExpiresAt: Int64 = 0
  private var learnedCandidates: [RouteCandidate] = []
  private var learnedRawCandidates: [JSONValue]?
  private var learnedImmutableJCS: Data?
  private var catalogImmutableJCS: Data?
  private var structuredP2PNegotiated = false
  private var lastP2PPeerCapabilities: Set<String>?
  private var rendezvousLoopTask: Task<Void, Never>?
  private var rendezvousTracker: RendezvousBundleTracker?
  private var rendezvousTrackerIdentity: String?
  private var rendezvousCandidates: [RouteCandidate] = []
  private var rendezvousFailures = 0
  private var nextRendezvousFetchAtMs: Int64 = 0
  private var lastReadTokenRPCAtMs: Int64 = 0
  private var probeTasks: [UInt64: Task<Void, Never>] = [:]
  private var raceProbeSockets: [UInt64: any BridgeSocket] = [:]
  private var probedConnections: [UInt64: ProbedDirectConnection] = [:]
  private var readyTargetsByProbe: [UInt64: RouteRaceTarget] = [:]
  private var routeRaceSignalContinuation: CheckedContinuation<Void, Never>?
  private var raceCommittedSocket: SupervisedSocket?
  private var probeRTTs: [UInt64: Int64] = [:]
  private var routeRaceSignalGeneration: UInt64 = 0
  private var coldRaceHalt: RouteRaceHaltReason?
  private var failedRaceCandidateIds: [String] = []
  private var coldRaceRestartRequested = false
  private var lastProbeFailureRole: BridgeAddressRole = .relay
  private var lastProbeFailureOrigin: URL?
  private var lastProbeHTTPStatus: Int?
  public init(
    configuration: BridgeConfiguration, log: EventLog, policy: ReconnectPolicy = ReconnectPolicy(),
    requestTimeout: Duration = .seconds(15), relayTier: RelayTierPolicy = .inert,
    secureOptions: SecureBridgeOptions? = nil, readTokenStore: (any RendezvousReadTokenStoring)? = nil,
    hostLedger: HostLedger? = nil,
    routeBook: RouteBook = RouteBook(), routeRaceConfig: RouteRaceConfig = RouteRaceConfig(),
    lowPowerMode: @escaping @Sendable () -> Bool = { ProcessInfo.processInfo.isLowPowerModeEnabled }
  ) {
    let transport = TransportMetricsDelegate(log: log)
    self.init(
      configuration: configuration, log: log, policy: policy, requestTimeout: requestTimeout, relayTier: relayTier,
      sessionFactory: { BridgeClient.makeSession(transport: transport) }, transport: transport,
      secureOptions: secureOptions, readTokenStore: readTokenStore, hostLedger: hostLedger,
      routeBook: routeBook, routeRaceConfig: routeRaceConfig, lowPowerMode: lowPowerMode)
  }
  init(
    configuration: BridgeConfiguration, log: EventLog, policy: ReconnectPolicy = ReconnectPolicy(),
    requestTimeout: Duration = .seconds(15), relayTier: RelayTierPolicy = .inert,
    sessionFactory: @Sendable () -> URLSession, transport: TransportMetricsDelegate? = nil,
    socketFactory: (@Sendable (URLRequest) -> any BridgeSocket)? = nil,
    upgradeCheckInterval: Duration = .seconds(5),
    upgradePolicy: RouteUpgradePolicy = RouteUpgradePolicy(),
    secureOptions: SecureBridgeOptions? = nil,
    readTokenStore: (any RendezvousReadTokenStoring)? = nil,
    hostLedger: HostLedger? = nil,
    routeBook: RouteBook = RouteBook(), routeRaceConfig: RouteRaceConfig = RouteRaceConfig(),
    lowPowerMode: @escaping @Sendable () -> Bool = { ProcessInfo.processInfo.isLowPowerModeEnabled }
  ) {
    self.configuration = configuration; self.log = log; self.policy = policy; self.requestTimeout = requestTimeout
    self.customStunServers = configuration.customStunServers
    self.lowPowerMode = lowPowerMode
    self.relayTier = relayTier; self.token = configuration.token
    self.socketFactory = socketFactory; self.upgradeCheckInterval = upgradeCheckInterval
    self.secureOptions = secureOptions ?? SecureBridgeOptions()
    self.readTokenStore = readTokenStore ?? KeychainRendezvousReadTokenStore()
    self.injectedHostLedger = hostLedger
    var policyState = upgradePolicy; policyState.pinnedOverride = configuration.pinnedOrigin
    self.upgradePolicy = policyState
    self.routeBook = routeBook
    self.routeRaceConfig = routeRaceConfig
    self.routeRacer = RouteRacer(config: routeRaceConfig)
    let standaloneLAN: URL? = {
      guard configuration.standalone != nil, let lan = configuration.lanOrigin,
            let canonical = StandaloneRelay.normalizeLANHint(lan.absoluteString) else { return nil }
      return URL(string: canonical)
    }()
    let base = configuration.standalone != nil
      ? OriginFailover(relay: configuration.origin, lan: standaloneLAN, pinned: false)
      : OriginFailover(relay: configuration.origin, lan: configuration.lanOrigin, pinned: configuration.pinnedOrigin)
    let bindingMismatch = configuration.standalone.map {
      StandaloneRelay.publicOrigin(of: configuration.origin) != $0.publicOrigin
    } ?? false
    self.configurationBindingBlocked = configuration.bindingBlocked || bindingMismatch
    self.basePair = base; self.adoptedAnnouncement = nil; self.walk = FailoverWalk(base)
    self.session = sessionFactory(); self.transport = transport
    transport?.setCloseHandler { [weak self] task, close in await self?.peerClosed(task: task, close: close) }
    if let binding = configuration.standalone, !self.configurationBindingBlocked {
      transport?.setStandaloneTLS(StandaloneTLSContext(binding: binding))
    } else {
      transport?.setStandaloneTLS(nil)
    }
    transport?.setForbidRedirects(configuration.standalone != nil || self.configurationBindingBlocked)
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
      signalsContinuations[streamID] = continuation
      continuation.onTermination = { [weak self] _ in Task { await self?.clearSignals(id: streamID) } }
    }
  }
  public func draftHostKey() -> String {
    if let binding = configuration.standalone {
      return "standalone:\(binding.publicOrigin)#\(binding.routeId)"
    }
    return pinnedHostIdentityForRouting() ?? configuration.origin.absoluteString
  }
  public func state() -> LinkState { currentState }
  public func hostCapabilities() -> Set<String> { declaredCapabilities }
  public func hasWrittenPrompt() -> Bool { sessionPromptWritten }
  public func hasPendingBusinessWrite() -> Bool { !pendingBusinessWriteIDs.isEmpty }
  public func currentConnectionOrigin() -> URL? { activeOrigin }
  public func observedHostIdentity() -> String? { activeHostIdentity ?? learnedHostIdentity }
  public func lastLinkFailure() -> LinkFailure? { lastEmittedLinkFailure }
  func currentWriterGeneration() -> UInt64 { activeWriterGeneration }
  func pendingBusinessWriteCount() -> Int { pendingBusinessWriteIDs.count }
  func queuedImageCount() -> Int { imageWaiters.count }
  private func recordDirectDiagnostic(_ diagnostic: DirectDiagnostic) {
    guard directDiagnostic != diagnostic else { return }
    directDiagnostic = diagnostic
    log.write("LINK", diagnostic.logLine)
  }

  public func updateCustomStunServers(_ servers: [StunEndpoint]) {
    customStunServers = servers
    bond?.updateCustomStunServers(servers)
    refreshAutomaticDirect()
  }

  public func routeDiagnostics() -> RouteDiagnostics {
    let live = activeSocketPairedAuth && currentState.isLive && socket != nil
    return RouteDiagnostics(
      mode: routeMode, tier: live ? activeRouteTier() : nil,
      encrypted: live && (aeadSession?.ready == true || isSecureActive(generation: connectionGeneration)),
      handshakeMs: routeHandshakeMs, roundTripMs: routeRoundTripMs,
      carrier: bond?.lastKind.rawValue ?? "websocket",
      directCandidates: learnedCandidates.filter { candidate in
        guard (candidate.expiresAt ?? .max) > currentTimeMs() else { return false }
        if let binding = configuration.standalone {
          return candidate.tier != .relay
            && StandaloneRelay.allowsStandaloneCandidate(
              candidate, binding: binding,
              pinnedHostIdentity: pinnedHostIdentityForRouting(), nowMs: currentTimeMs())
        }
        return true
      }.count,
      directDiagnostic: live ? directDiagnostic : nil)
  }

  public func selectRouteMode(_ next: RouteMode) -> Bool {
    guard !stopped, pendingBusinessWriteIDs.isEmpty else { return false }
    let locked = next == .currentOnly ? activeRouteCandidate?.origin : nil
    let canStay = activeRouteCandidate.map { next.allows($0, lockedOrigin: locked) } == true
    if next != .automatic {
      guard !configuration.pinnedOrigin, currentState.isLive, activeSocketPairedAuth,
            canStay || makeRouteCandidatePool(ignoreMode: true).contains(where: { next.allows($0, lockedOrigin: locked) })
      else { return false }
    }
    routeMode = next
    lockedOrigin = locked
    if next != .automatic { recordDirectDiagnostic(DirectDiagnostic(code: .routeModeRestricted)) }
    if !canStay || !currentState.isLive || (bond != nil && next != .automatic) { reconnectNow(reason: "route policy") }
    signalRouteRace()
    return true
  }

  private func allowsRoute(_ candidate: RouteCandidate) -> Bool {
    routeMode.allows(candidate, lockedOrigin: lockedOrigin)
  }

  private func allowedFallback() -> OriginFailover.Target? {
    if let binding = configuration.standalone, pairingBootstrapToken != nil {
      // Initial personal-relay pairing always handshakes through the bound standalone WSS origin.
      return OriginFailover.Target(role: .relay, origin: binding.originURL)
    }
    let planned = OriginFailover.Target(role: walk.role, origin: walk.origin ?? configuration.origin)
    if routeMode == .automatic {
      if planned.role == .lan, let snapshot = networkSnapshot, !snapshot.hasLANInterface,
         let relay = pair.orderedTargets.first(where: { $0.role == .relay }) { return relay }
      return planned
    }
    return ([planned] + pair.orderedTargets).first { target in
      guard let candidate = legacyCandidate(forOrigin: target.origin, role: target.role) else { return false }
      return allowsRoute(candidate)
    }
  }

  private static let progressReads: Set<String> = [
    ProtocolV1.Method.sessionList, ProtocolV1.Method.sessionSnapshot,
    ProtocolV1.Method.sessionHistory, ProtocolV1.Method.sessionHistoryDeep,
    ProtocolV1.Method.sessionAttachment, ProtocolV1.Method.sessionAttachmentPath,
    ProtocolV1.Method.filesRead, ProtocolV1.Method.filesReadBytes,
  ]
  static let readOnlyMethods: Set<String> = [
    ProtocolV1.Method.transportRoutes,
    ProtocolV1.Method.transportBond,
    ProtocolV1.Method.transportWebRtc,
    ProtocolV1.Method.hello, ProtocolV1.Method.sessionList, ProtocolV1.Method.sessionTitles,
    ProtocolV1.Method.sessionSnapshot, ProtocolV1.Method.sessionHistory, ProtocolV1.Method.sessionHistoryDeep,
    ProtocolV1.Method.sessionPermissions, ProtocolV1.Method.sessionModels, ProtocolV1.Method.sessionAttachment,
    ProtocolV1.Method.sessionAttachmentPath, ProtocolV1.Method.workspaceList, ProtocolV1.Method.presetsList,
    ProtocolV1.Method.questionList, ProtocolV1.Method.boardSnapshot, ProtocolV1.Method.boardOptions,
    ProtocolV1.Method.jobsList, ProtocolV1.Method.sessionCommands, ProtocolV1.Method.squadsState,
    ProtocolV1.Method.squadsList, ProtocolV1.Method.squadsRuns, ProtocolV1.Method.usageSession,
    ProtocolV1.Method.usageBalance, ProtocolV1.Method.usageStats, ProtocolV1.Method.uiList,
    ProtocolV1.Method.approvalList, ProtocolV1.Method.hostReadiness, ProtocolV1.Method.devicesList,
    ProtocolV1.Method.jobsOutput, ProtocolV1.Method.scheduleDeliveryLimits,
    ProtocolV1.Method.scheduleCatalog, ProtocolV1.Method.scheduleList, ProtocolV1.Method.scheduleView,
    ProtocolV1.Method.scheduleHistory, ProtocolV1.Method.sessionQueue, ProtocolV1.Method.searchGlobal,
    ProtocolV1.Method.sessionFileReferences, ProtocolV1.Method.filesList, ProtocolV1.Method.filesRead,
    ProtocolV1.Method.filesStat, ProtocolV1.Method.filesReadBytes, ProtocolV1.Method.filesSearch,
    ProtocolV1.Method.diagnosticsLink, ProtocolV1.Method.pluginsList,
  ]
  nonisolated static func isBusinessWrite(_ method: String) -> Bool {
    method != ProtocolV1.Method.transportRendezvous && !readOnlyMethods.contains(method)
  }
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
    if configurationBindingBlocked {
      let failure = LinkFailure(
        kind: .refused, detail: "personal relay binding incomplete or mismatched",
        standaloneFailure: .bindingIncomplete)
      log.write("LINK", "standalone binding blocked; no socket opened")
      emit(.linkFailure(failure))
      gaveUp = true; setState(.failed(failure.summary)); runLoop = nil
      return
    }
    stopped = false; skipBackoffArmed = false; gaveUp = false; consecutiveFailures = 0
    waitingForGateway = false
    walk.beginEpoch(); startedAtNanos = MonotonicClock.now()
    log.write("LINK", "start \(configuration.socketURL.absoluteString)" + (configuration.lanOrigin.map { " lan=\($0.absoluteString)" } ?? ""))
    runLoop = Task { await self.connectionLoop() }
    startConnectivityServices()
    if upgradeCheckInterval > .zero {
      upgradeLoop?.cancel()
      upgradeLoop = Task { [weak self] in await self?.runUpgradeLoop() }
    }
  }
  public func stop() {
    bondFailureNanos = nil
    routeMode = .automatic; lockedOrigin = nil
    stopped = true
    runLoop?.cancel(); runLoop = nil; upgradeLoop?.cancel(); upgradeLoop = nil; retrySleep?.cancel(); retrySleep = nil
    watchdog?.cancel(); watchdog = nil
    stopConnectivityServices()
    teardownSocket(); setState(.closed)
  }
  public func setToken(_ value: String?) { token = value }
  public func setPairingBootstrapToken(_ value: String?) { pairingBootstrapToken = value }

  // MARK: - Endpoint & AEAD secret policy (pure)
  nonisolated static func isLocalOrLanHost(_ host: String) -> Bool {
    var value = host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    if value.hasPrefix("[") && value.hasSuffix("]") { value = String(value.dropFirst().dropLast()) }
    if value == "localhost" || value == "0.0.0.0" || value == "::1" || value.hasSuffix(".local") { return true }
    guard let address = IPAddressInfo.parseAddress(host: value) else { return false }
    return address.isLoopback || address.isLANRange
  }
  nonisolated static func isPublicAEADOrigin(_ origin: URL) -> Bool {
    guard let host = origin.host(percentEncoded: false), !host.isEmpty else { return false }
    return !isLocalOrLanHost(host)
  }
  nonisolated static func cleanSocketURL(origin: URL) -> URL {
    var components = URLComponents(url: origin, resolvingAgainstBaseURL: false) ?? URLComponents()
    components.percentEncodedPath = ProtocolV1.wsPath
    components.query = nil; components.fragment = nil
    components.user = nil; components.password = nil
    return components.url ?? origin.appending(path: ProtocolV1.wsPath)
  }
  nonisolated static func makeDialRequest(
    origin: URL, token: String?, useAead: Bool, dialTimeout: Duration,
    routeId: String? = nil, forceAEAD: Bool = false
  ) throws -> URLRequest {
    if origin.scheme?.lowercased() == "ws", isPublicAEADOrigin(origin) {
      throw BridgeClientError.aeadFailed("cleartext ws is only allowed for loopback, LAN or .local hosts")
    }
    if forceAEAD, !useAead {
      throw BridgeClientError.aeadFailed("standalone sessions require AEAD on every path")
    }
    var request = URLRequest(url: cleanSocketURL(origin: origin))
    request.httpMethod = "GET"
    request.timeoutInterval = dialTimeout.seconds
    if !useAead, let token, !token.isEmpty {
      request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    }
    if let routeId {
      guard StandaloneRelay.isValidRouteId(routeId), origin.scheme?.lowercased() == "wss" else {
        throw BridgeClientError.aeadFailed("invalid standalone route header scope")
      }
      request.setValue(routeId, forHTTPHeaderField: StandaloneRelay.routeHeaderField)
    }
    return request
  }
  nonisolated static func standaloneRouteHeader(
    origin: URL, role: BridgeAddressRole, tier: RouteTier? = nil, configuration: BridgeConfiguration
  ) -> String? {
    guard let binding = configuration.standalone, !configuration.bindingBlocked else { return nil }
    if let tier, tier != .relay { return nil }
    return StandaloneRelay.routeHeaderValue(origin: origin, role: role, binding: binding)
  }
  nonisolated static func aeadSecret(pairingBootstrapToken: String?, deviceToken: String?) throws -> String {
    if let raw = pairingBootstrapToken {
      let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
      if !trimmed.isEmpty { return trimmed }
    }
    if let token = deviceToken, !token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      return BridgeAeadSession.tokenHash(token)
    }
    throw BridgeAeadError.pairingRequired
  }
  public func setLANAddress(_ url: URL?) {
    if configuration.standalone != nil {
      let lan = url.flatMap { StandaloneRelay.normalizeLANHint($0.absoluteString) }.flatMap(URL.init(string:))
      basePair = OriginFailover(relay: configuration.origin, lan: lan, pinned: false)
      signalRouteRace()
      return
    }
    basePair = OriginFailover(relay: configuration.origin, lan: url, pinned: basePair.pinned)
    // RK-05: defer walk rebuild to rearmWalkIfNeeded() at epoch start.
    log.write("LINK", "lan address " + (url?.absoluteString ?? "cleared"))
    nextRendezvousFetchAtMs = 0
    signalRouteRace()
  }
  public func adoptAnnouncement(_ announcement: RelayAnnouncement?, record: Bool = false) {
    guard configuration.standalone == nil, !configurationBindingBlocked else { return }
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
      clearSecureSessionState()
      socket.cancel(with: .goingAway, reason: nil); self.socket = nil; skipBackoffArmed = true
    }
    retrySleep?.cancel(); retrySleep = nil
  }

  // MARK: - Requests
  private var activeWriterCatalogCurrent: Bool {
    (activeRouteCandidate?.isLegacyHint ?? true) || activeCatalogEpoch == catalogEpoch
  }

  // Reserve before assigning a wire id. A queued image cannot occupy a write or heartbeat deadline.
  private func reserveImage(_ ticket: UUID) async -> Bool {
    guard !Task.isCancelled else { return false }
    if imageReaders.count < ToolImageBook.maxConcurrent {
      imageReaders.insert(ticket)
      return true
    }
    return await withTaskCancellationHandler {
      await withCheckedContinuation { c in imageWaiters.append((ticket, c)) }
    } onCancel: {
      Task { await self.cancelImageWaiter(ticket) }
    }
  }
  private func cancelImageWaiter(_ ticket: UUID) {
    guard let index = imageWaiters.firstIndex(where: { $0.ticket == ticket }) else { return }
    imageWaiters.remove(at: index).continuation.resume(returning: false)
  }
  private func releaseImage(_ ticket: UUID) {
    guard imageReaders.remove(ticket) != nil, !imageWaiters.isEmpty else { return }
    let next = imageWaiters.removeFirst()
    imageReaders.insert(next.ticket)
    next.continuation.resume(returning: true)
  }
  private func allowReadGrace(id: Int, method: String, generation: UInt64, sentAt: UInt64) -> Bool {
    Self.progressReads.contains(method) && !Self.isBusinessWrite(method) && pendingGenerations[id] == generation
      && connectionGeneration == generation && socket != nil && lastReceivedAtNanos > sentAt
  }

  @discardableResult
  public func request(_ method: String, payload: JSONValue = .object([:])) async throws -> JSONValue {
    try await requestMeasured(method, payload: payload).payload
  }
  public func requestMeasured(_ method: String, payload: JSONValue = .object([:])) async throws -> WireAnswer {
    guard let currentSocket = socket else { throw BridgeRequestFailure.notConnected }
    let preAuth = Self.isPreAuthMethod(method)
    let writerLease = activeWriterGeneration
    guard preAuth || activeSocketPairedAuth, activeWriterCatalogCurrent,
          upgradePolicy.allowsWrite(writerGeneration: writerLease)
    else { throw BridgeRequestFailure.notConnected }
    let generation = connectionGeneration
    if method == ProtocolV1.Method.transportRoutes || method == ProtocolV1.Method.transportBond ||
       method == ProtocolV1.Method.transportWebRtc {
      guard activeSocketPairedAuth, aeadSession?.ready == true,
            declaredCapabilities.contains(method), clientHelloCapabilities.contains(method)
      else { throw SecureBridgeError.secureSessionRequired }
    }
    if method == ProtocolV1.Method.transportRendezvous {
      guard isSecureActive(generation: generation), activeSocketPairedAuth,
            declaredCapabilities.contains(ProtocolV1.Method.transportRendezvous),
            clientHelloCapabilities.contains(ProtocolV1.transportRendezvousCapability)
      else { throw SecureBridgeError.secureSessionRequired }
    }
    let image = method == ProtocolV1.Method.sessionAttachment || method == ProtocolV1.Method.sessionAttachmentPath
    let ticket = image ? UUID() : nil
    if let ticket {
      guard await reserveImage(ticket) else {
        try Task.checkCancellation()
        throw BridgeRequestFailure.notConnected
      }
    }
    defer { if let ticket { releaseImage(ticket) } }
    if let ticket {
      try Task.checkCancellation()
      guard imageReaders.contains(ticket), socket === currentSocket, generation == connectionGeneration,
            writerLease == activeWriterGeneration else { throw BridgeRequestFailure.notConnected }
    }
    let id = nextRequestID; nextRequestID += 1
    let text = try Envelope.request(id: id, method: method, payload: payload)
    if method == ProtocolV1.Method.sessionPrompt {
      let bytes = text.utf8.count
      let singleSealed = aeadSession != nil && !isSecureActive(generation: generation) && !isUplinkScheduleActive(for: generation)
      if bytes > ProtocolV1.maxFrameBytes || (singleSealed && BridgeAeadSession.wireBytes(plainBytes: bytes, bonded: bond != nil) > Self.transportMessageBytes) {
        throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.frameTooLarge, message: "Message too large for this connection"))
      }
    }
    let businessWrite = Self.isBusinessWrite(method)
    let outcome = await withCheckedContinuation { (c: CheckedContinuation<Result<WireAnswer, BridgeRequestFailure>, Never>) in
      pending[id] = c
      pendingGenerations[id] = generation
      if businessWrite { pendingBusinessWriteIDs.insert(id) }
      Task { await self.transmit(text, id: id, method: method, socket: currentSocket, generation: generation, writerLease: writerLease, payload: payload) }
    }
    switch outcome {
    case .success(let answer): return answer
    case .failure(let failure):
      if let specific = connectionFailure {
        switch failure {
        case .disconnected, .notConnected, .timeout: throw specific
        case .refused: break
        }
      }
      throw failure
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
  private func transmit(_ text: String, id: Int, method: String, socket expectedSocket: any BridgeSocket, generation: UInt64, writerLease: UInt64, payload: JSONValue = .object([:])) async {
    let preAuth = Self.isPreAuthMethod(method)
    guard pending[id] != nil, socket === expectedSocket, connectionGeneration == generation,
          writerLease == activeWriterGeneration, activeWriterCatalogCurrent,
          upgradePolicy.allowsWrite(writerGeneration: writerLease),
          preAuth || activeSocketPairedAuth
    else { fail(id: id, with: .notConnected); return }
    let sentAt = MonotonicClock.now()
    do {
      if secureCodec != nil, secureCodecGeneration == generation {
        let recordBytes = try await sendSecureText(text, socket: expectedSocket, generation: generation)
        guard pending[id] != nil else { return }
        sentFrames[id] = SentFrame(bytes: recordBytes, writtenAtNanos: MonotonicClock.now())
        if method == ProtocolV1.Method.sessionPrompt { sessionPromptWritten = true }
        log.write("SEND", "encrypted req id=\(id) m=\(method) record=\(recordBytes)B")
      } else {
        guard negotiatingSecure?.generation != generation,
              method != ProtocolV1.Method.transportRendezvous else { fail(id: id, with: .notConnected); return }
        if isUplinkScheduleActive(for: generation) {
          try await sendScheduledText(text, method: method, payload: payload, socket: expectedSocket, generation: generation)
        } else {
          try await sendInnerText(text, on: expectedSocket)
        }
        // CE-18 (RK-04): abort if settled/failed while socket.send was suspended.
        guard pending[id] != nil else { return }
        sentFrames[id] = SentFrame(bytes: text.utf8.count, writtenAtNanos: MonotonicClock.now())
        if method == ProtocolV1.Method.sessionPrompt { sessionPromptWritten = true }
        if method == Self.relayGrantMethod {
          log.write("SEND", "req id=\(id) m=\(method) bytes=\(text.utf8.count)")
        } else {
          log.write("SEND", "req id=\(id) m=\(method) bytes=\(text.utf8.count)")
        }
      }
      let budget = requestTimeout
      timeoutTasks[id] = Task { [weak self] in
        do {
          try await Task.sleep(for: budget)
          // Wait for the original response once more, never resend a request or extend a write.
          if await self?.allowReadGrace(id: id, method: method, generation: generation, sentAt: sentAt) == true {
            try await Task.sleep(for: budget)
          }
        } catch { return }
        await self?.fail(id: id, with: .timeout(method: method))
      }
    } catch {
      if connectionGeneration == generation, socket === expectedSocket { noteSocketFailure(error) }
      log.write("WARN", "send failed for \(method): \(error.localizedDescription)")
      fail(id: id, with: connectionFailure ?? .disconnected(method: method))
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
    for waiter in imageWaiters { waiter.continuation.resume(returning: false) }
    imageWaiters.removeAll(); imageReaders.removeAll()
    for (id, c) in pending { timeoutTasks.removeValue(forKey: id)?.cancel(); c.resume(returning: .failure(reason)) }
    pending.removeAll(); sentFrames.removeAll(); pendingGenerations.removeAll(); pendingBusinessWriteIDs.removeAll()
  }

  // MARK: - Connection loop
  private func connectionLoop() async {
    var supervised: SupervisedSocket?
    while !stopped, !Task.isCancelled {
      if supervised == nil {
        rearmWalkIfNeeded()
        var useLegacyWalk = false
        switch await runColdRouteRaceIfUseful() {
        case .committed(let raced):
          supervised = raced
        case .fallbackToWalk:
          useLegacyWalk = true
        case .credentialFailure(let role, let origin, let status):
          teardownSocket()
          let failure = LinkFailure(kind: .unauthorized, detail: "candidate credential was refused", origin: origin, httpStatus: status)
          log.write("LINK", "candidate \(role.rawValue) refused the credential; stopping address failover")
          emit(.linkFailure(failure))
          setState(.failed(failure.summary)); gaveUp = true; runLoop = nil
          return
        case .failed(let role, let origin, let status):
          dialHTTPStatus = status
          let keepGoing = await recoverFromConnectionFailure(BridgeClientError.disconnected, role: role, origin: origin)
          guard keepGoing else { break }
          continue
        }
        if supervised == nil, useLegacyWalk, !stopped, !Task.isCancelled {
          guard let fallback = allowedFallback() else {
            let retry = await recoverFromConnectionFailure(BridgeClientError.disconnected, role: walk.role, origin: configuration.origin)
            if retry { continue }
            break
          }
          let role = fallback.role, origin = fallback.origin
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
    let classified = LinkFailure.classify(error, httpStatus: status, origin: origin, socketError: socketError, relayFailure: relayFailure)
    let failure: LinkFailure
    if let binding = configuration.standalone {
      let onBoundRelay = role == .relay && StandaloneRelay.publicOrigin(of: origin) == binding.publicOrigin
      failure = StandaloneRelay.normalizedLinkFailure(
        classified, httpStatus: status, onBoundRelay: onBoundRelay, hasPin: binding.pin != nil)
    } else {
      failure = classified
    }
    // A locally cancelled live socket is an intentional epoch change, not a peer refusal.
    let forced = skipBackoffArmed; skipBackoffArmed = false
    if !forced, configuration.standalone != nil, !failure.kind.isAddressFault {
      emit(.linkFailure(failure))
      log.write("LINK", "standalone link stopped on non-address failure (\(failure.kind.rawValue)); no other relay or route guessed")
      setState(.failed(failure.summary)); gaveUp = true; runLoop = nil
      return false
    }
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
    waitingForGateway = !forced && failure.gatewayStatus != nil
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
    waitingForGateway = false
    return true
  }
  private func dialAndHandshake(origin: URL, role: BridgeAddressRole) async throws -> SupervisedSocket {
    connectionGeneration &+= 1
    let generation = connectionGeneration
    activeWriterGeneration = upgradePolicy.rotateWriter()
    sequence.reset(); declaredCapabilities = []; framePackets.reset(); settledWriteNanos = nil; socketFailure = nil
    activeOrigin = origin; activeRole = role; activeSocketPairedAuth = false
    activeRouteCandidate = legacyCandidate(forOrigin: origin, role: role)
    activeHostIdentity = nil
    clearSecureSessionState()
    clientHelloCapabilities = []; helloSecureMaterial = nil
    connectionFailure = nil; lastEmittedLinkFailure = nil; aeadFailure = nil; aeadSession = nil; aeadConfirmSent = false
    let useAead = useSealedTransport(origin, hasSecret: pairingBootstrapToken != nil || token?.isEmpty == false)
    let urlRequest = try Self.makeDialRequest(
      origin: origin, token: token, useAead: useAead, dialTimeout: configuration.dialTimeout,
      routeId: Self.standaloneRouteHeader(origin: origin, role: role, configuration: configuration),
      forceAEAD: configuration.standalone != nil)
    let secret = useAead
      ? try Self.aeadSecret(pairingBootstrapToken: pairingBootstrapToken, deviceToken: token)
      : nil
    setState(.connecting); emit(.dialling(origin: origin, role: role))
    let socket: any BridgeSocket
    if let socketFactory { socket = socketFactory(urlRequest) } else { socket = session.webSocketTask(with: urlRequest) }
    socket.maximumMessageSize = Self.transportMessageBytes
    self.socket = socket; lastReceivedAtNanos = MonotonicClock.now()
    let dialStartedAt = lastReceivedAtNanos
    transport?.noteDialStart(task: socket.taskIdentifier)
    log.write("LINK", "dial \(urlRequest.url?.absoluteString ?? "") auth=\(useAead ? "aead" : (token?.isEmpty == false ? "bearer" : "none")) task=\(socket.taskIdentifier) role=\(role.rawValue)")
    var aead: BridgeAeadSession?
    var hiFrame: String?
    if let secret {
      let session = BridgeAeadSession(secret: secret)
      aeadSession = session; aead = session
      hiFrame = try session.start()
    }
    socket.resume()
    let reader = Task { try await self.receiveLoop(socket: socket, generation: generation) }
    activeReader = reader
    do {
      if let aead, let hiFrame {
        do { try await socket.send(.string(hiFrame)) }
        catch { noteSocketFailure(error); throw error }
        log.write("LINK", "aead hi sent role=\(role.rawValue) task=\(socket.taskIdentifier)")
        try await waitForAeadReady(session: aead, socket: socket)
        log.write("LINK", "aead ready role=\(role.rawValue) task=\(socket.taskIdentifier)")
      }
      let offer = useAead ? sealedHelloOffer(relay: role == .relay || !isVerifiedDirectOrigin(origin)) : makeSecureHelloOffer()
      clientHelloCapabilities = offer.capabilities
      helloSecureMaterial = offer.material
      let reply = try await request(ProtocolV1.Method.hello, payload: offer.payload)
      guard generation == connectionGeneration, !stopped, !Task.isCancelled else { throw ConnectionSupersededError.superseded }
      let helloWrittenAt = settledWriteNanos ?? dialStartedAt
      let paired = reply.string("auth") == "paired"
      declaredCapabilities = Self.parseHostCapabilities(reply)
      activeHostIdentity = reply["transport"]?.string("hostIdentity")
      try verifyPinnedIdentity(inHelloReply: reply)
      let material = currentSecureMaterial(hostIdentityHint: activeHostIdentity)
      let securePinnedForPair = material.securePinned
      if declaredCapabilities.contains(ProtocolV1.transportRoutesCapability) {
        guard useAead, paired, declaredCapabilities.contains(TransportCapabilityName.p2pV1) else {
          throw SecureBridgeError.secureSessionRequired
        }
        let bundle = try verifiedDirectory(reply, expected: material.pinnedIdentity ?? learnedHostIdentity)
        if material.deviceID != nil, material.pinnedIdentity == nil {
          _ = try pinHostTrust(hostPublicKey: bundle.hostPublicKey, hostIdentity: bundle.hostIdentity)
        }
        nextRouteRefreshAtMs = min(currentTimeMs() + 45_000, bundle.expiresAt - 20_000)
      }
      routeHandshakeMs = Int64(MonotonicClock.milliseconds(since: dialStartedAt))
      routeRoundTripMs = nil
      if paired {
        let secureIntersection = clientHelloCapabilities.contains(ProtocolV1.secureSessionCapability)
          && declaredCapabilities.contains(SecureSessionSpec.capability)
          && helloSecureMaterial != nil
        if secureIntersection, let secureMaterial = helloSecureMaterial {
          try await performMainSecureHandshake(socket: socket, generation: generation, material: secureMaterial)
        } else if securePinnedForPair && !useAead {
          socket.cancel(with: Self.policyViolationClose, reason: nil)
          throw SecureBridgeError.securePinnedRequiresSecureSession
        } else {
          activeSocketPairedAuth = true
        }
      } else {
        activeSocketPairedAuth = false
      }
      log.write("LINK", "hello ok server=\(reply.string("server") ?? "?") minor=\(reply.int("minor") ?? -1) auth=\(reply.string("auth") ?? "?") resume=\(reply.string("resume") ?? "?") capabilities=\(declaredCapabilities.sorted().joined(separator: ",")) secure=\(isSecureActive(generation: generation)) dial=\(MonotonicClock.milliseconds(since: dialStartedAt))ms hello=\(MonotonicClock.milliseconds(since: helloWrittenAt))ms")
      setState(.live(paired: paired)); consecutiveFailures = 0; startWatchdog()
      updateStructuredNegotiation(paired: paired, capabilities: declaredCapabilities)
      learnInbandTransport(from: reply, paired: paired, capabilities: declaredCapabilities)
      if let activeRouteCandidate {
        recordRouteSuccess(
          candidate: activeRouteCandidate, rttMs: Int64(MonotonicClock.milliseconds(since: dialStartedAt)),
          secureRequired: configuration.standalone != nil ? false : securePinnedForPair, secureActive: isSecureActive(generation: generation))
      }
      await adoptRelayAnnouncement(from: reply, paired: paired)
      offerRelayGrant(paired: paired, hostServes: declaredCapabilities)
      if paired, useAead, declaredCapabilities.contains(ProtocolV1.Method.transportBond) {
        Task { [weak self] in await self?.activateBondIfNeeded() }
      }
      return SupervisedSocket(reader: reader, generation: generation, role: role, origin: origin)
    } catch {
      reader.cancel()
      guard generation == connectionGeneration else { throw ConnectionSupersededError.superseded }
      if negotiatingSecure?.generation == generation || isSecureActive(generation: generation) || error is SecureBridgeError || error is SecureSessionError {
        clearSecureSessionState()
        socket.cancel(with: Self.policyViolationClose, reason: nil)
      }
      dialHTTPStatus = transport?.takeHTTPStatus(task: socket.taskIdentifier) ?? (socket.response as? HTTPURLResponse)?.statusCode
      noteRelayClose(of: socket); throw error
    }
  }

  // MARK: - Secure session state, trust pinning & readToken
  private struct SecureContextSummary {
    let pin: HostTrustPin?
    let pinnedIdentity: String?
    let deviceID: String?
    let signer: (any DeviceSigner)?
    let securePinned: Bool
    let hostRecordID: String?
  }

  private func isSecureActive(generation: UInt64) -> Bool {
    secureCodec != nil && secureCodecGeneration == generation && secureCodec?.closed == false
  }

  public func isSecureSessionActive() -> Bool {
    activeSocketPairedAuth && secureCodec != nil && secureCodec?.closed == false
  }

  public func secureSessionID() -> String? { secureCodec?.sessionId }

  public func setSecurePinnedForCurrentPair(_ pinned: Bool = true) {
    guard pinned else { return }
    let ctx = currentSecureMaterial(hostIdentityHint: activeHostIdentity)
    guard let pin = ctx.pin else { return }
    recordSecureActive(pin: pin, deviceID: pin.deviceID ?? ctx.deviceID, hostRecordID: ctx.hostRecordID)
  }

  private nonisolated static func normalizedOrigin(_ raw: String?) -> String? {
    guard let raw, !raw.isEmpty, let components = URLComponents(string: raw),
          let scheme = components.scheme?.lowercased(), let host = components.host?.lowercased(), !host.isEmpty
    else { return nil }
    let defaultPort: Int? = switch scheme { case "ws", "http": 80; case "wss", "https": 443; default: nil }
    let port = components.port ?? defaultPort
    return "\(scheme)://\(host)\(port.map { ":\($0)" } ?? "")"
  }

  private func matchingHostRecord() -> PairedHost? {
    guard secureOptions.autoDiscoverPairing || injectedHostLedger != nil else { return nil }
    let ledger = defaultHostLedger
    if let binding = configuration.standalone {
      let candidates = ledger.hosts.filter { HostMatch.sameStandaloneBinding($0, binding) }
      let wantedDevice = configuration.deviceID ?? secureOptions.deviceID
      if let wantedDevice, !wantedDevice.isEmpty, wantedDevice != "unknown",
         let exact = candidates.first(where: { $0.deviceID == wantedDevice }) {
        return exact
      }
      if let active = ledger.active, candidates.contains(where: { $0.id == active.id }) { return active }
      return candidates.first
    }
    if configurationBindingBlocked { return nil }
    let wanted = Set([configuration.origin.absoluteString, configuration.lanOrigin?.absoluteString].compactMap { Self.normalizedOrigin($0) })
    guard !wanted.isEmpty else { return nil }
    let matches = ledger.hosts.filter { host in
      if host.hasRelayBindingMetadata { return false }
      if let deviceID = configuration.deviceID, !deviceID.isEmpty, deviceID != "unknown",
         !host.deviceID.isEmpty, host.deviceID != deviceID { return false }
      if let lan = configuration.lanOrigin {
        return HostMatch.sameHost(host, as: lan, relay: configuration.origin, deviceID: nil)
      }
      let origins = [host.origin, host.relayOrigin].compactMap { Self.normalizedOrigin($0) }
      return !Set(origins).isDisjoint(with: wanted)
    }
    if let active = ledger.active, matches.contains(where: { $0.id == active.id }) { return active }
    return matches.first
  }

  private func currentSecureMaterial(hostIdentityHint: String?) -> SecureContextSummary {
    let hostRecord = matchingHostRecord()
    var recordDeviceID: String?
    if let storedDeviceID = hostRecord?.deviceID, !storedDeviceID.isEmpty {
      recordDeviceID = storedDeviceID
    }
    var discoveredDeviceID: String?
    if secureOptions.autoDiscoverPairing {
      let vault = HostCredentialVault(hostID: hostRecord?.id, secrets: SecretStore(service: SecretStore.appService))
      discoveredDeviceID = try? vault.loadDeviceID()
    }
    let deviceID = secureOptions.deviceID ?? configuration.deviceID ?? recordDeviceID ?? discoveredDeviceID
    let explicitKey = secureOptions.hostPublicKey ?? configuration.hostPublicKey
    let explicitIdentity = secureOptions.hostIdentity ?? configuration.hostIdentity
    let lookupIdentity = explicitIdentity ?? hostRecord?.hostIdentity
    let storePin = deviceID == nil && lookupIdentity == nil ? nil
      : defaultTrustStore.load(deviceID: deviceID, hostIdentity: lookupIdentity)
        ?? defaultTrustStore.load(deviceID: deviceID, hostIdentity: nil)
    let recordPin: HostTrustPin?
    if let hostRecord, let publicKey = hostRecord.hostPublicKey {
      recordPin = HostTrustPin(
        hostPublicKey: publicKey, hostIdentity: hostRecord.hostIdentity,
        deviceID: deviceID, securePinned: hostRecord.securePinned ?? false)
    } else {
      recordPin = nil
    }
    let pin: HostTrustPin?
    if let explicitKey {
      pin = HostTrustPin(hostPublicKey: explicitKey, hostIdentity: explicitIdentity, deviceID: deviceID)
    } else {
      pin = recordPin ?? storePin
    }
    let pinnedIdentity = pin?.hostIdentity ?? lookupIdentity
    var securePinned = secureOptions.securePinned
    if pin?.securePinned == true || storePin?.securePinned == true || hostRecord?.securePinned == true {
      securePinned = true
    }
    if let pinnedIdentity,
       defaultTrustStore.load(deviceID: deviceID, hostIdentity: pinnedIdentity)?.securePinned == true {
      securePinned = true
    }
    let signer: (any DeviceSigner)?
    if let injected = secureOptions.deviceSigner {
      signer = injected
    } else if secureOptions.autoDiscoverPairing, deviceID != nil, pin != nil {
      if !autoSignerLoaded {
        autoSignerLoaded = true
        autoSigner = try? DeviceIdentity.loadOrCreate(
          store: SecretStore(service: SecretStore.appService), log: log)
      }
      signer = autoSigner
    } else {
      signer = nil
    }
    return SecureContextSummary(
      pin: pin, pinnedIdentity: pinnedIdentity, deviceID: deviceID, signer: signer,
      securePinned: securePinned, hostRecordID: hostRecord?.id)
  }

  private struct SecureHelloOffer {
    let payload: JSONValue
    let capabilities: Set<String>
    let material: HelloSecureMaterial?
  }

  private func useSealedTransport(_ origin: URL, hasSecret: Bool) -> Bool {
    if configuration.standalone != nil { return true }
    if Self.isPublicAEADOrigin(origin) { return true }
    guard hasSecret, let host = origin.host(percentEncoded: false)?.lowercased(),
          host != "localhost", IPAddressInfo.parseAddress(host: host)?.isLoopback != true else { return false }
    if pairingBootstrapToken != nil { return true }
    // A previously negotiated binary WSEC session cannot be nested inside the text envelope.
    return secureOptions.hostPublicKey == nil && !currentSecureMaterial(hostIdentityHint: nil).securePinned
  }

  private func sealedHelloOffer(relay: Bool) -> SecureHelloOffer {
    var caps = ProtocolV1.clientCapabilities + [TransportCapabilityName.p2pV1, ProtocolV1.transportRoutesCapability,
                                                ProtocolV1.Method.transportBond, ProtocolV1.directQUICCapability,
                                                ProtocolV1.webRtcCapability, ProtocolV1.framePacketCapability]
    if configuration.standalone != nil, !caps.contains(ProtocolV1.relayScheduleCapability) {
      caps.append(ProtocolV1.relayScheduleCapability)
    }
    if relay, !configuration.pinnedOrigin, !basePair.pinned { caps.append(ProtocolV1.autoDirectCapability) }
    return SecureHelloOffer(payload: ProtocolV1.helloPayload(capabilities: caps), capabilities: Set(caps), material: nil)
  }

  private func verifiedDirectory(_ reply: JSONValue, expected: String?) throws -> VerifiedRendezvousBundle {
    guard let directory = reply["transport"], let identity = expected ?? directory.string("hostIdentity")
    else { throw SecureBridgeError.hostIdentityMismatch }
    return try RendezvousBundleVerifier.verify(
      data: RendezvousJCS.data(for: directory), expectedHostIdentity: identity, nowMs: currentTimeMs())
  }

  private func isVerifiedDirectOrigin(_ origin: URL) -> Bool {
    guard let candidate = RouteCandidate.legacyDirect(origin: origin) else { return false }
    return candidate.tier == .lan
  }

  private func isVerifiedDirectCandidate(_ candidate: RouteCandidate) -> Bool {
    candidate.tier == .lan || (candidate.tier == .wanTcp && !candidate.isLegacyHint)
  }

  private func activateBondIfNeeded() async {
    // After a bond failure, keep the replacement AEAD socket stable during recovery cooldown and bulk reads.
    if let last = bondFailureNanos, MonotonicClock.milliseconds(since: last) < Self.bondFailureCooldownMs { return }
    if bondFailureNanos != nil && !pending.isEmpty { return }
    guard !stopped, bond == nil, bondNegotiatingGeneration != connectionGeneration,
          bondUnavailableGeneration != connectionGeneration, currentState.isLive, activeSocketPairedAuth,
          aeadSession?.ready == true, let current = socket else { return }
    if !directForeground {
      recordDirectDiagnostic(DirectDiagnostic(code: .backgroundPaused))
      return
    }
    if configuration.pinnedOrigin || basePair.pinned || routeMode != .automatic {
      recordDirectDiagnostic(DirectDiagnostic(code: .routeModeRestricted))
      return
    }
    guard declaredCapabilities.contains(ProtocolV1.Method.transportBond),
          declaredCapabilities.contains(ProtocolV1.transportRoutesCapability) else {
      recordDirectDiagnostic(DirectDiagnostic(code: .capabilityMissing))
      return
    }
    let generation = connectionGeneration, network = networkGeneration
    let standby = activeRouteCandidate.map(isVerifiedDirectCandidate) ?? (activeRole != .relay)
    guard !standby || makeRouteCandidatePool().contains(where: { $0.tier == .relay }) else { return }
    let direct = declaredCapabilities.contains(ProtocolV1.directQUICCapability)
    let discover = !standby && clientHelloCapabilities.contains(ProtocolV1.autoDirectCapability)
      && declaredCapabilities.contains(ProtocolV1.autoDirectCapability)
    bondNegotiatingGeneration = generation
    pendingEarlyBondFrames.removeAll()
    defer {
      if bondNegotiatingGeneration == generation {
        bondNegotiatingGeneration = nil
        pendingEarlyBondFrames.removeAll()
      }
    }
    let relayHost = activeOrigin?.host(percentEncoded: false)
    let stunServers = customStunServers
    let lowPower = lowPowerMode
    do {
      var options: [String: JSONValue] = ["standby": .bool(standby), "direct": .bool(direct)]
      if discover { options["auto"] = .bool(true) }
      let offer = try await request(ProtocolV1.Method.transportBond, payload: .object(options))
      let webRtcAllowed = offer.bool("webrtc") == true &&
        declaredCapabilities.contains(ProtocolV1.webRtcCapability) &&
        clientHelloCapabilities.contains(ProtocolV1.webRtcCapability)
      if !standby && !discover && !webRtcAllowed {
        recordDirectDiagnostic(DirectDiagnostic(code: .capabilityMissing))
      }
      if !standby {
        switch offer.string("auto") {
        case nil, "off": recordDirectDiagnostic(DirectDiagnostic(code: .hostPolicyOff))
        case "lan": recordDirectDiagnostic(DirectDiagnostic(code: .hostPolicyLanOnly))
        default:
          if lowPower() { recordDirectDiagnostic(DirectDiagnostic(code: .lowPowerPaused)) }
        }
      }
      while plainAeadSendInFlight > 0, !Task.isCancelled, !stopped, socket === current, connectionGeneration == generation {
        await waitForPlainAeadSendDrain()
      }
      // The offer belongs to the AEAD session. Automatic endpoints are exchanged separately on the current network.
      guard !Task.isCancelled, !stopped, socket === current, connectionGeneration == generation,
            bond == nil, (discover || networkGeneration == network), routeMode == .automatic, activeSocketPairedAuth else { return }
      guard let route = RouteBond(
        offer: offer, socket: current, standby: standby, allowDirect: direct,
        allowAuto: discover, allowWebRtc: webRtcAllowed, relayStunHost: relayHost,
        customStunServers: stunServers, lowPowerMode: lowPower,
        onDiagnostic: { [weak self] diag in Task { await self?.recordDirectDiagnostic(diag) } }
      ) else {
        bondUnavailableGeneration = generation
        return
      }
      bond = route
      let earlyFrames = pendingEarlyBondFrames
      pendingEarlyBondFrames.removeAll()
      bondNegotiatingGeneration = nil
      for packet in earlyFrames { route.primaryReceive(packet) }
      refreshAutomaticDirect()
      let events = route.stream
      bondPump = Task { [weak self] in
        for await event in events {
          guard !Task.isCancelled, let self, await self.consumeBond(event, generation: generation) else { return }
        }
      }
      if webRtcAllowed, self.webRtc == nil {
        let directWebRtc = WebRtcDirect(iceServers: Self.webRtcIceServers(custom: stunServers))
        directWebRtc.onLaneOpened = { lane in route.adopt(lane) }
        directWebRtc.onLaneClosed = { id in route.drop(id) }
        directWebRtc.onLaneMessage = { id, packet in route.receiveLane(id, packet) }
        self.webRtc = directWebRtc
        directWebRtc.start { [weak self] (payload: JSONValue) in
          guard let self else { throw BridgeClientError.disconnected }
          guard await self.canSignalWebRtc(generation: generation, network: network) else {
            throw BridgeClientError.disconnected
          }
          return try await self.request(ProtocolV1.Method.transportWebRtc, payload: payload)
        }
      }
    } catch {
      recordDirectDiagnostic(DirectDiagnostic(code: .exchangeFailed))
      log.write("LINK", "alternate paths unavailable; keeping relay")
    }
  }

  func setDirectForeground(_ visible: Bool) {
    guard visible != directForeground else { return }
    directForeground = visible
    if bond?.hasRecentAutomatic == true { return }
    if visible {
      refreshAutomaticDirect()
    } else {
      recordDirectDiagnostic(DirectDiagnostic(code: .backgroundPaused))
      bond?.pauseAutomatic()
    }
  }

  func resumeForeground(afterSuspension suspended: Bool) async {
    setDirectForeground(true)
    if suspended, bond?.hasRecentAutomatic != true, bond?.hasRecentDirectActivity() != true { reconnectNow(reason: "foreground") }
    else { await probeOnForeground() }
  }

  private func refreshAutomaticDirect() {
    guard let bond, routeMode == .automatic else { return }
    guard directForeground else {
      recordDirectDiagnostic(DirectDiagnostic(code: .backgroundPaused))
      bond.pauseAutomatic()
      return
    }
    let network = networkGeneration, generation = connectionGeneration
    let subnets = networkSnapshot.flatMap { $0.hasLANInterface && $0.fingerprint.statusSatisfied ? $0.subnets : nil } ?? []
    bond.refreshAutomatic(subnets: subnets, networkGeneration: network, allowed: { [weak self] in
      await self?.mayDiscoverDirect(network: network, generation: generation) == true
    }) { [weak self] query in
      guard let self else { throw BridgeClientError.disconnected }
      return try await self.exchangeDirect(query, network: network, generation: generation)
    }
  }

  private func mayDiscoverDirect(network: UInt64, generation: UInt64) -> Bool {
    guard !Task.isCancelled, !stopped, activeSocketPairedAuth, network == networkGeneration,
          generation == connectionGeneration, routeMode == .automatic else { return false }
    if !directForeground {
      recordDirectDiagnostic(DirectDiagnostic(code: .backgroundPaused))
      return false
    }
    guard let bond else { return false }
    if bond.detached && !bond.hasReliableSignalingPath {
      recordDirectDiagnostic(DirectDiagnostic(code: .noSignalingPath))
      return false
    }
    return true
  }

  private func exchangeDirect(_ query: JSONValue, network: UInt64, generation: UInt64) async throws -> JSONValue {
    guard mayDiscoverDirect(network: network, generation: generation) else { throw BridgeClientError.disconnected }
    return try await request(ProtocolV1.Method.transportBond, payload: .object(["exchange": query]))
  }

  private func canSignalWebRtc(generation: UInt64, network: UInt64) -> Bool {
    !stopped && generation == connectionGeneration && network == networkGeneration &&
      activeSocketPairedAuth && socket != nil && bond != nil && aeadSession?.ready == true
  }

  private static func webRtcIceServers(custom: [StunEndpoint]) -> [RTCIceServer] {
    var seen = Set<String>()
    var unique: [StunEndpoint] = []
    let defaults = AutoDirectConfig.defaultStunServers.map {
      StunEndpoint(host: $0.host, port: $0.port)
    }
    for endpoint in defaults + custom {
      let key = endpoint.host.lowercased() + ":" + String(endpoint.port)
      if seen.insert(key).inserted {
        unique.append(endpoint)
        if unique.count == 12 { break }
      }
    }
    var servers: [RTCIceServer] = []
    for endpoint in unique {
      servers.append(RTCIceServer(urlStrings: ["stun:\(endpoint.host):\(endpoint.port)"]))
    }
    return servers
  }

  private func consumeBond(_ event: BondEvent, generation: UInt64) -> Bool {
    guard !stopped, generation == connectionGeneration, let socket, let bond, let session = aeadSession else { return false }
    do {
      let previousActivity = bond.lastVerifiedInboundAt
      for wire in try bond.process(event) {
        let opened = try session.handleWireText(wire)
        for inner in opened.innerTexts {
          lastReceivedAtNanos = MonotonicClock.now()
          guard let complete = unpackFrame(inner) else { continue }
          do {
            let frame = try Envelope.decode(complete)
            dispatchFrame(frame, byteCount: complete.utf8.count, socket: socket) { detail in log.write("RECV", detail) }
          } catch {
            log.write("WARN", "undecodable bonded inner frame: \(error.localizedDescription)")
          }
        }
      }
      if bond.lastVerifiedInboundAt != previousActivity {
        lastReceivedAtNanos = MonotonicClock.now()
      }
      if bond.lastRTT > 0 { routeRoundTripMs = bond.lastRTT }
      return true
    } catch {
      log.write("WARN", "bond failed: \(bond.lastFailureReason ?? Self.describe(error))")
      bondFailureNanos = MonotonicClock.now()
      bond.stop(); socket.cancel(with: .goingAway, reason: nil)
      return false
    }
  }

  private func refreshRouteDirectoryIfDue() async {
    guard activeSocketPairedAuth, aeadSession?.ready == true, let currentSocket = socket,
          declaredCapabilities.contains(ProtocolV1.transportRoutesCapability),
          let identity = learnedHostIdentity, currentTimeMs() >= nextRouteRefreshAtMs else { return }
    let generation = connectionGeneration, network = networkGeneration, start = MonotonicClock.now()
    nextRouteRefreshAtMs = currentTimeMs() + 15_000
    do {
      let reply = try await request(ProtocolV1.Method.transportRoutes)
      guard !stopped, !Task.isCancelled, generation == connectionGeneration, network == networkGeneration,
            socket === currentSocket, activeSocketPairedAuth, identity == learnedHostIdentity else { return }
      let elapsed = Int64(MonotonicClock.milliseconds(since: start))
      let bundle = try verifiedDirectory(reply, expected: identity)
      nextRouteRefreshAtMs = max(currentTimeMs() + 5000, min(currentTimeMs() + 45_000, bundle.expiresAt - 20_000))
      routeRoundTripMs = elapsed
      learnInbandTransport(from: reply, paired: true, capabilities: declaredCapabilities)
    } catch {
      if generation == connectionGeneration { log.write("LINK", "route refresh unavailable; keeping authenticated link") }
    }
  }

  private func makeSecureHelloOffer() -> SecureHelloOffer {
    var capabilities = ProtocolV1.clientCapabilities
    if !capabilities.contains(ProtocolV1.framePacketCapability) {
      capabilities.append(ProtocolV1.framePacketCapability)
    }
    if !capabilities.contains(TransportCapabilityName.p2pV1) {
      capabilities.append(TransportCapabilityName.p2pV1)
    }
    if !capabilities.contains(ProtocolV1.webRtcCapability) {
      capabilities.append(ProtocolV1.webRtcCapability)
    }
    let material = currentSecureMaterial(hostIdentityHint: nil)
    var secureMaterial: HelloSecureMaterial?
    if let pin = material.pin, let deviceID = material.deviceID, let signer = material.signer,
       (try? SecureSessionPrimitives.validateDeviceId(deviceID)) != nil,
       (try? signer.publicKeySPKI()) != nil,
       let spki = Base64URL.decode(pin.hostPublicKey),
       (try? SecureSessionPrimitives.parseP256PublicKeySPKI(spki, expectedIdentity: pin.hostIdentity)) != nil {
      capabilities.append(ProtocolV1.secureSessionCapability)
      capabilities.append(ProtocolV1.transportRendezvousCapability)
      secureMaterial = HelloSecureMaterial(pin: pin, deviceID: deviceID, signer: signer)
    }
    return SecureHelloOffer(
      payload: ProtocolV1.helloPayload(capabilities: capabilities),
      capabilities: Set(capabilities), material: secureMaterial)
  }

  private func verifyPinnedIdentity(inHelloReply reply: JSONValue) throws {
    guard let replyIdentity = reply["transport"]?.string("hostIdentity"), !replyIdentity.isEmpty else { return }
    let pinnedIdentity = currentSecureMaterial(hostIdentityHint: replyIdentity).pinnedIdentity
    if let pinnedIdentity, pinnedIdentity != replyIdentity { throw SecureBridgeError.hostIdentityMismatch }
  }

  private func performMainSecureHandshake(
    socket: any BridgeSocket, generation: UInt64, material: HelloSecureMaterial
  ) async throws {
    guard let spki = Base64URL.decode(material.pin.hostPublicKey) else { throw SecureBridgeError.invalidHostPin }
    let handshake = try ClientSecureHandshake(
      deviceId: material.deviceID, deviceSigner: material.signer,
      hostPublicKeySPKI: spki, hostIdentity: material.pin.hostIdentity)
    let flight1 = try handshake.makeFlight1()
    negotiatingSecure = NegotiatingSecure(
      generation: generation, handshake: handshake, material: material, hostRecordID: currentSecureMaterial(hostIdentityHint: material.pin.hostIdentity).hostRecordID)
    let ok: Bool = await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
      secureHandshakeContinuation = continuation
      secureHandshakeTimeoutTask = Task { [weak self] in
        try? await Task.sleep(for: .seconds(SecureSessionSpec.handshakeTimeoutSeconds))
        guard !Task.isCancelled else { return }
        await self?.failSecureNegotiation(generation: generation, cancelSocket: true)
      }
      Task { [weak self] in
        do { try await socket.send(.data(flight1)) }
        catch { await self?.failSecureNegotiation(generation: generation, cancelSocket: true) }
      }
    }
    guard ok, isSecureActive(generation: generation) else {
      throw SecureBridgeError.handshakeFailed("secure.session.v1 did not reach Active")
    }
  }

  private func completeSecureNegotiation(generation: UInt64, codec: SecureRecordCodec) {
    guard let pending = negotiatingSecure, pending.generation == generation else {
      codec.close(); return
    }
    negotiatingSecure = nil
    secureHandshakeTimeoutTask?.cancel(); secureHandshakeTimeoutTask = nil
    secureCodec?.close()
    secureCodec = codec; secureCodecGeneration = generation
    lastSecureSessionID = codec.sessionId
    recordSecureActive(pin: pending.material.pin, deviceID: pending.material.deviceID, hostRecordID: pending.hostRecordID)
    activeSocketPairedAuth = true
    let continuation = secureHandshakeContinuation
    secureHandshakeContinuation = nil
    continuation?.resume(returning: true)
  }

  private func failSecureNegotiation(generation: UInt64, cancelSocket: Bool) {
    guard negotiatingSecure?.generation == generation || (negotiatingSecure == nil && secureHandshakeContinuation != nil && connectionGeneration == generation) else { return }
    negotiatingSecure?.handshake.abort()
    negotiatingSecure = nil
    secureHandshakeTimeoutTask?.cancel(); secureHandshakeTimeoutTask = nil
    secureCodec?.close(); secureCodec = nil; secureCodecGeneration = 0
    activeSocketPairedAuth = false
    let continuation = secureHandshakeContinuation
    secureHandshakeContinuation = nil
    if cancelSocket, let socket { socket.cancel(with: Self.policyViolationClose, reason: nil) }
    continuation?.resume(returning: false)
  }

  private func waitForPlainAeadSendDrain() async {
    guard plainAeadSendInFlight > 0 else { return }
    await withCheckedContinuation { continuation in
      plainAeadSendDrainWaiters.append(continuation)
    }
  }

  private func clearSecureSessionState() {
    failAllScheduledContinuations(BridgeRequestFailure.disconnected(method: "connection"))
    webRtc?.close(); webRtc = nil
    bond?.stop(); bond = nil; bondPump?.cancel(); bondPump = nil
    bondNegotiatingGeneration = nil
    bondUnavailableGeneration = nil
    pendingEarlyBondFrames.removeAll()
    let waiters = plainAeadSendDrainWaiters
    plainAeadSendDrainWaiters.removeAll()
    for waiter in waiters { waiter.resume() }
    negotiatingSecure?.handshake.abort()
    negotiatingSecure = nil
    secureHandshakeTimeoutTask?.cancel(); secureHandshakeTimeoutTask = nil
    let continuation = secureHandshakeContinuation
    secureHandshakeContinuation = nil
    continuation?.resume(returning: false)
    secureCodec?.close(); secureCodec = nil; secureCodecGeneration = 0
    secureSendTail = nil
  }

  private func recordSecureActive(pin: HostTrustPin, deviceID: String?, hostRecordID: String?) {
    let pinned = pin.with(deviceID: deviceID, securePinned: true)
    try? defaultTrustStore.save(pinned)
    if secureOptions.autoDiscoverPairing || injectedHostLedger != nil {
      let targetID = hostRecordID ?? matchingHostRecord()?.id
      if let targetID {
        defaultHostLedger.updateSecurityPin(
          for: targetID, hostPublicKey: pinned.hostPublicKey, hostIdentity: pinned.hostIdentity, securePinned: true)
      }
    }
  }

  @discardableResult
  public func pinHostTrust(hostPublicKey: String, hostIdentity: String? = nil) throws -> HostTrustPin {
    guard let base = HostTrustPin(hostPublicKey: hostPublicKey, hostIdentity: hostIdentity),
          let resolvedDevice = currentSecureMaterial(hostIdentityHint: base.hostIdentity).deviceID
    else {
      guard let base = HostTrustPin(hostPublicKey: hostPublicKey, hostIdentity: hostIdentity) else { throw SecureBridgeError.invalidHostPin }
      let existing = defaultTrustStore.load(deviceID: base.deviceID, hostIdentity: base.hostIdentity)
      let pin = base.with(securePinned: existing?.securePinned)
      try defaultTrustStore.save(pin)
      return pin
    }
    let existing = defaultTrustStore.load(deviceID: resolvedDevice, hostIdentity: base.hostIdentity)
    let pin = base.with(deviceID: resolvedDevice, securePinned: existing?.securePinned)
    try defaultTrustStore.save(pin)
    if let hostRecordID = currentSecureMaterial(hostIdentityHint: base.hostIdentity).hostRecordID {
      defaultHostLedger.updateSecurityPin(
        for: hostRecordID, hostPublicKey: pin.hostPublicKey, hostIdentity: pin.hostIdentity, securePinned: pin.securePinned)
    }
    return pin
  }

  public func pinPairingCode(_ raw: String) throws {
    guard let parsed = SecurePairingTrust.hostPin(fromPairingCode: raw) else { throw SecureBridgeError.invalidHostPin }
    _ = try pinHostTrust(hostPublicKey: parsed.hostPublicKey, hostIdentity: parsed.hostIdentity)
  }

  public func pinVerifiedTransportBundle(_ bundle: VerifiedRendezvousBundle) throws {
    let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
    let ctx = currentSecureMaterial(hostIdentityHint: bundle.hostIdentity)
    let pin = try SecurePairingTrust.hostPin(fromVerifiedBundle: bundle, deviceID: ctx.deviceID, nowMs: nowMs)
    try applyVerifiedBundlePin(pin, explicitExpectedIdentity: bundle.hostIdentity)
  }

  public func pinVerifiedTransportBundle(data: Data, expectedHostIdentity: String) throws {
    let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
    let ctx = currentSecureMaterial(hostIdentityHint: expectedHostIdentity)
    let pin = try SecurePairingTrust.hostPin(fromBundleData: data, expectedHostIdentity: expectedHostIdentity, deviceID: ctx.deviceID, nowMs: nowMs)
    try applyVerifiedBundlePin(pin, explicitExpectedIdentity: expectedHostIdentity)
  }

  private func applyVerifiedBundlePin(_ pin: HostTrustPin, explicitExpectedIdentity: String) throws {
    let ctx = currentSecureMaterial(hostIdentityHint: explicitExpectedIdentity)
    if let existingIdentity = ctx.pinnedIdentity, existingIdentity != pin.hostIdentity {
      throw SecureBridgeError.hostIdentityMismatch
    }
    if let activeHostIdentity, !activeHostIdentity.isEmpty, activeHostIdentity != pin.hostIdentity {
      throw SecureBridgeError.hostIdentityMismatch
    }
    let merged = pin.with(deviceID: ctx.deviceID ?? pin.deviceID, securePinned: ctx.securePinned)
    try defaultTrustStore.save(merged)
    if let hostRecordID = ctx.hostRecordID {
      defaultHostLedger.updateSecurityPin(
        for: hostRecordID, hostPublicKey: merged.hostPublicKey, hostIdentity: merged.hostIdentity, securePinned: merged.securePinned)
    }
  }

  private func currentTimeMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

  public func cachedRendezvousReadToken(minRemainingMs: Int64 = 60_000) -> RendezvousReadTokenGrant? {
    guard let identity = helloSecureMaterial?.pin.hostIdentity
      ?? currentSecureMaterial(hostIdentityHint: activeHostIdentity).pin?.hostIdentity else { return nil }
    let nowMs = currentTimeMs()
    let grant = readTokenStore.load(forHostIdentity: identity) ?? fallbackReadTokens.load(forHostIdentity: identity)
    guard let grant, grant.isReusable(nowMs: nowMs, minRemainingMs: minRemainingMs) else { return nil }
    return grant
  }

  public func discardRendezvousReadToken() {
    guard let identity = helloSecureMaterial?.pin.hostIdentity
      ?? currentSecureMaterial(hostIdentityHint: activeHostIdentity).pin?.hostIdentity else { return }
    readTokenStore.remove(forHostIdentity: identity)
    fallbackReadTokens.remove(forHostIdentity: identity)
  }

  public func rendezvousReadToken(rotate: Bool = false, forceRefresh: Bool = false) async throws -> RendezvousReadTokenGrant {
    let generation = connectionGeneration
    guard activeSocketPairedAuth, isSecureActive(generation: generation),
          declaredCapabilities.contains(ProtocolV1.Method.transportRendezvous),
          clientHelloCapabilities.contains(ProtocolV1.transportRendezvousCapability)
    else { throw SecureBridgeError.secureSessionRequired }
    let expectedIdentity = helloSecureMaterial?.pin.hostIdentity
      ?? currentSecureMaterial(hostIdentityHint: activeHostIdentity).pin?.hostIdentity
    guard let expectedIdentity else { throw SecureBridgeError.secureSessionRequired }
    if !rotate, !forceRefresh, let cached = cachedRendezvousReadToken() { return cached }
    let payload = JSONValue.object([
      "version": .int(1), "hostIdentity": .string(expectedIdentity), "rotate": .bool(rotate),
    ])
    lastReadTokenRPCAtMs = currentTimeMs()
    let reply = try await request(ProtocolV1.Method.transportRendezvous, payload: payload)
    guard isSecureActive(generation: generation), activeSocketPairedAuth,
          generation == connectionGeneration else { throw SecureBridgeError.secureSessionRequired }
    guard let version = reply.int("version"),
          let identity = reply.string("hostIdentity"),
          let token = reply.string("readToken"),
          let expires = reply.int("readTokenExpiresAt"),
          let grant = RendezvousReadTokenGrant(
            version: version, hostIdentity: identity, expectedHostIdentity: expectedIdentity,
            readToken: token, readTokenExpiresAt: Int64(expires), nowMs: currentTimeMs())
    else { throw SecureBridgeError.invalidReadTokenGrant }
    do { try readTokenStore.save(grant) } catch { }
    try? fallbackReadTokens.save(grant)
    log.write("LINK", "rendezvous readToken received over secure.session.v1 expiresAt=\(grant.readTokenExpiresAt)")
    return grant
  }

  private func sendSecureText(_ text: String, socket expected: any BridgeSocket, generation: UInt64) async throws -> Int {
    guard let codec = secureCodec, secureCodecGeneration == generation, socket === expected, !codec.closed else {
      throw BridgeRequestFailure.notConnected
    }
    let previous = secureSendTail
    let task = Task { () throws -> Int in
      if let previous { await previous.value }
      let frame = try codec.sealJSONText(text)
      try await expected.send(.data(frame))
      return frame.count
    }
    secureSendTail = Task { _ = try? await task.value }
    return try await task.value
  }

  private func sendProtocolText(
    _ text: String, method: String = "ping", socket expected: any BridgeSocket, generation: UInt64
  ) async throws {
    if secureCodec != nil, secureCodecGeneration == generation {
      _ = try await sendSecureText(text, socket: expected, generation: generation)
      return
    }
    guard negotiatingSecure?.generation != generation else { throw BridgeClientError.disconnected }
    if isUplinkScheduleActive(for: generation) {
      try await sendScheduledText(text, method: method, payload: .object([:]), socket: expected, generation: generation)
    } else {
      try await sendInnerText(text, on: expected)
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
  private var pair: OriginFailover { configuration.standalone != nil ? basePair : (adoptedAnnouncement.map(basePair.following) ?? basePair) }
  private func rearmWalkIfNeeded() {
    guard walk.isAtEpochStart, walk.pair != pair else { return }
    walk = FailoverWalk(pair)
    log.write("LINK", "dialling the host's rendezvous " + Self.describe(adoptedAnnouncement))
  }
  private func adoptRelayAnnouncement(from reply: JSONValue, paired: Bool) async {
    guard configuration.standalone == nil, !configurationBindingBlocked, paired else { return }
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
    guard configuration.standalone == nil, !configurationBindingBlocked else { return }
    Task { [weak self] in
      guard let self, configuration.standalone == nil else { return }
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

  // MARK: - Connectivity services, candidate pool & route race
  private func monotonicNowMs() -> Int64 {
    Int64(clamping: MonotonicClock.now() / 1_000_000)
  }

  private func startConnectivityServices() {
    // Tests injecting a fake socketFactory must not subscribe to the host runner's live
    // NWPathMonitor or Bonjour traffic, which otherwise cancels in-flight cold races and filters
    // synthetic LAN fixtures out whenever the runner is on a different subnet.
    if socketFactory == nil, networkMonitor == nil {
      let monitor = NetworkGenerationMonitor { [weak self] snapshot in
        Task { [weak self] in
          guard let self else { return }
          await self.applyNetworkSnapshot(snapshot)
        }
      }
      networkMonitor = monitor
      monitor.start()
    }
    if socketFactory == nil, bonjourDiscovery == nil, configuration.standalone == nil {
      let pinned = pinnedHostIdentityForRouting()
      let discovery = BonjourDiscovery(
        pinnedHostIdentity: pinned,
        networkGeneration: networkGeneration,
        networkContextKey: networkContextKey
      ) { [weak self] items in
        Task { [weak self] in
          guard let self else { return }
          await self.applyBonjourCandidates(items)
        }
      }
      bonjourDiscovery = discovery
      discovery.start()
    }
    if rendezvousLoopTask == nil, configuration.standalone == nil {
      rendezvousLoopTask = Task { [weak self] in
        guard let self else { return }
        await self.runRendezvousLoop()
      }
    }
  }

  private func stopConnectivityServices() {
    networkMonitor?.stop()
    networkMonitor = nil
    bonjourDiscovery?.stop()
    bonjourDiscovery = nil
    bonjourCandidates = []
    rendezvousLoopTask?.cancel()
    rendezvousLoopTask = nil
    rendezvousFailures = 0
    nextRendezvousFetchAtMs = 0
    cleanupUncommittedProbes()
    routeRaceSignalContinuation?.resume()
    routeRaceSignalContinuation = nil
  }

  private func applyNetworkSnapshot(_ snapshot: NetworkPathSnapshot) async {
    guard !stopped else { return }
    let previousContext = networkContextKey
    let previous = networkSnapshot?.fingerprint
    networkSnapshot = snapshot
    networkContextKey = snapshot.networkContextKey
    if previous == nil || previousContext != networkContextKey {
      networkGeneration &+= 1
      bondFailureNanos = nil
      routeBook.onNetworkGenerationChanged(newNetworkGeneration: networkGeneration, activeCandidateId: activeRouteCandidate?.candidateId)
      bonjourDiscovery?.updateNetworkContext(networkGeneration: networkGeneration, networkContextKey: networkContextKey)
      _ = executeRaceActions(routeRacer.handleNetworkGenerationChanged(
        newNetworkGeneration: networkGeneration, nowMs: monotonicNowMs()))
      cleanupUncommittedProbes()
      nextRendezvousFetchAtMs = 0
      nextRouteRefreshAtMs = 0
      coldRaceRestartRequested = true
      signalRouteRace()
      refreshAutomaticDirect()
      if previous != nil, activeSocketPairedAuth { await probeOnForeground() }
    }
    if canResumeAfterFailure, snapshot.fingerprint.offersNewPath(after: previous) {
      reconnectNow(reason: "new network after failure")
    }
  }

  private var canResumeGateway: Bool {
    !stopped && directForeground && waitingForGateway && token?.isEmpty == false && pairingBootstrapToken == nil
  }

  private var canResumeAfterFailure: Bool {
    !stopped && directForeground && (waitingForGateway || gaveUp) && token?.isEmpty == false && pairingBootstrapToken == nil
  }

  private func wakeForNewDirectRoute(previous: [RouteCandidate], current: [RouteCandidate]) {
    guard canResumeGateway, !configuration.pinnedOrigin else { return }
    let added = Set(current.map(\.canonicalOriginString)).subtracting(previous.map(\.canonicalOriginString))
    guard !added.isEmpty, makeRouteCandidatePool().contains(where: { candidate in
      candidate.tier != .relay && added.contains(candidate.canonicalOriginString) &&
        !routeBook.isBackoffActive(candidateId: candidate.candidateId, nowMs: currentTimeMs())
    }) else { return }
    reconnectNow(reason: "new direct route after gateway failure")
  }

  private func applyBonjourCandidates(_ items: [BonjourDiscoveredCandidate]) {
    guard !stopped else { return }
    let identity = pinnedHostIdentityForRouting()
    let previous = bonjourCandidates
    bonjourCandidates = items.compactMap { item in
      guard let identity, item.txtHint.hostIdentityHint == identity,
            item.networkGeneration == networkGeneration, item.networkContextKey == networkContextKey else { return nil }
      return item.candidate.withRoutingMetadata(source: "bonjour", expectedHostIdentity: identity)
    }
    wakeForNewDirectRoute(previous: previous, current: bonjourCandidates)
    signalRouteRace()
  }

  private func pinnedHostIdentityForRouting() -> String? {
    let candidate = currentSecureMaterial(hostIdentityHint: activeHostIdentity ?? learnedHostIdentity).pinnedIdentity
      ?? configuration.hostIdentity
    guard let candidate, RendezvousBundleVerifier.isValidHostIdentity(candidate) else { return nil }
    return candidate
  }

  private func routeBookHostKey() -> String {
    if let pinned = pinnedHostIdentityForRouting() { return pinned }
    if let deviceID = secureOptions.deviceID ?? configuration.deviceID, !deviceID.isEmpty {
      return "device:\(deviceID)"
    }
    return "origin:\(configuration.origin.absoluteString)"
  }

  private func legacyCandidate(forOrigin origin: URL, role: BridgeAddressRole) -> RouteCandidate? {
    if role == .lan || RouteCandidate.isLocalDirectHost(origin) || origin == basePair.lan {
      return RouteCandidate.legacyDirect(origin: origin)
    }
    return RouteCandidate.relay(origin: origin)
  }

  private func isLANCandidateEligible(_ candidate: RouteCandidate) -> Bool {
    guard candidate.tier == .lan else { return true }
    guard let snapshot = networkSnapshot, let host = candidate.origin.host else { return true }
    return snapshot.supportsLANContext(host: host, allowLoopback: true)
  }

  private func isConfiguredLAN(_ candidate: RouteCandidate) -> Bool {
    guard let lan = pair.lan ?? configuration.lanOrigin,
          let direct = RouteCandidate.legacyDirect(origin: lan) else { return false }
    return candidate.canonicalOriginString == direct.canonicalOriginString
  }

  private func makeRouteCandidatePool(ignoreMode: Bool = false) -> [RouteCandidate] {
    let nowMs = currentTimeMs()
    let pinned = pinnedHostIdentityForRouting()
    var legacy: [RouteCandidate] = []
    if let lan = pair.lan, let candidate = RouteCandidate.legacyDirect(origin: lan) {
      legacy.append(candidate)
    }
    for url in pair.relayCandidates {
      if url == configuration.origin || url == pair.relay || pair.lan == nil {
        if let direct = RouteCandidate.legacyDirect(origin: url), RouteCandidate.isLocalDirectHost(direct.origin) {
          legacy.append(direct)
        } else if let relay = RouteCandidate.relay(origin: url, expectedHostIdentity: nil) {
          legacy.append(relay)
        }
      } else if let relay = RouteCandidate.relay(origin: url, expectedHostIdentity: nil) {
        legacy.append(relay)
      }
    }
    if let origin = configuration.lanOrigin, let candidate = RouteCandidate.legacyDirect(origin: origin),
       !legacy.contains(where: { $0.canonicalOriginString == candidate.canonicalOriginString }) {
      legacy.append(candidate)
    }
    let peerCaps = lastP2PPeerCapabilities
    let learnedFresh = learnedCandidates.filter {
      ($0.expiresAt == nil || $0.expiresAt! > nowMs) && $0.expectedHostIdentity != nil
        && (pinned == nil || $0.expectedHostIdentity == pinned)
    }
    let rendezvousFresh = rendezvousCandidates.filter {
      ($0.expiresAt == nil || $0.expiresAt! > nowMs) && $0.expectedHostIdentity != nil
        && (pinned == nil || $0.expectedHostIdentity == pinned)
    }
    let discovered = (bonjourCandidates + externalDiscoveredCandidates).filter {
      ($0.expiresAt == nil || $0.expiresAt! > nowMs) && isLANCandidateEligible($0)
        && $0.tier != .relay && $0.tier != .wanUdp
    }
    let hostKey = routeBookHostKey()
    let merged = routeBook.mergeCandidates(
      structured: rendezvousFresh + learnedFresh + legacy,
      discovered: discovered,
      includeRecentSuccess: true,
      hostKey: hostKey,
      networkContextKey: networkContextKey,
      networkGeneration: networkGeneration,
      nowMs: nowMs
    )
    let healthy = merged.filter { candidate in
      guard candidate.tier != .wanUdp, ignoreMode || allowsRoute(candidate) else { return false }
      if let expiry = candidate.expiresAt, expiry <= nowMs { return false }
      if !isLANCandidateEligible(candidate) { return false }
      if candidate.requiresP2PCapability, let peerCaps, !peerCaps.contains(TransportCapabilityName.p2pV1) {
        return false
      }
      if let binding = configuration.standalone {
        if pairingBootstrapToken != nil {
          guard candidate.tier == .relay, candidate.role == .relay,
                StandaloneRelay.publicOrigin(of: candidate.origin) == binding.publicOrigin else { return false }
        } else {
          guard StandaloneRelay.allowsStandaloneCandidate(
            candidate, binding: binding, pinnedHostIdentity: pinned, nowMs: nowMs) else { return false }
        }
      }
      return true
    }
    let activeID = activeRouteCandidate?.candidateId
    return healthy.sorted { lhs, rhs in
      if lhs.tier != rhs.tier { return lhs.tier < rhs.tier }
      let ls = routeBook.healthScore(candidateId: lhs.candidateId, nowMonotonicMs: monotonicNowMs(), activeCandidateId: activeID, activeHeartbeatHealthy: currentState.isLive)
      let rs = routeBook.healthScore(candidateId: rhs.candidateId, nowMonotonicMs: monotonicNowMs(), activeCandidateId: activeID, activeHeartbeatHealthy: currentState.isLive)
      if ls != rs { return ls > rs }
      if lhs.isLegacyHint != rhs.isLegacyHint { return lhs.isLegacyHint }
      let lhsConfiguredLAN = isConfiguredLAN(lhs)
      let rhsConfiguredLAN = isConfiguredLAN(rhs)
      if lhsConfiguredLAN != rhsConfiguredLAN { return lhsConfiguredLAN }
      return lhs.candidateId < rhs.candidateId
    }
  }

  private func activeCandidateForRacing(tier: RouteTier) -> RouteCandidate {
    if tier == .relay, bond?.detached == true, let relay = RouteCandidate.relay(origin: pair.relay) { return relay }
    if let activeRouteCandidate, activeRouteCandidate.tier == tier { return activeRouteCandidate }
    if let activeOrigin, let legacy = legacyCandidate(forOrigin: activeOrigin, role: activeRole), legacy.tier == tier {
      return legacy
    }
    if tier == .relay, let relay = RouteCandidate.relay(origin: activeOrigin ?? pair.relay) { return relay }
    if let activeRouteCandidate { return activeRouteCandidate }
    return RouteCandidate.relay(origin: pair.relay) ?? RouteCandidate(
      candidateId: "active-unknown", origin: pair.relay, tier: .relay, role: .relay)
  }

  private static func raceTargetOrderedBefore(_ lhs: RouteRaceTarget, _ rhs: RouteRaceTarget) -> Bool {
    if lhs.tier != rhs.tier { return lhs.tier < rhs.tier }
    if lhs.priority != rhs.priority { return lhs.priority < rhs.priority }
    if lhs.isPreferred != rhs.isPreferred { return lhs.isPreferred }
    switch (lhs.healthScore, rhs.healthScore) {
    case let (a?, b?) where a != b: return a > b
    case (_?, nil): return true
    case (nil, _?): return false
    default: break
    }
    return lhs.candidateId < rhs.candidateId
  }

  private func makeRaceTargets(from pool: [RouteCandidate], activeCandidate: RouteCandidate?) -> [RouteRaceTarget] {
    let nowMono = monotonicNowMs(), nowWall = currentTimeMs()
    let activeID = activeCandidate?.candidateId
    let configuredLANExists = pool.contains(where: { isConfiguredLAN($0) })
    return pool.map { candidate in
      let expiryMono: Int64? = candidate.expiresAt.map { max(0, nowMono + ($0 - nowWall)) }
      return RouteRaceTarget(
        candidate: candidate,
        priority: 0,
        isPreferred: candidate.isLegacyHint && (!configuredLANExists || isConfiguredLAN(candidate)),
        healthScore: routeBook.healthScore(
          candidateId: candidate.candidateId, nowMonotonicMs: nowMono,
          activeCandidateId: activeID, activeHeartbeatHealthy: currentState.isLive),
        bundleGeneration: candidate.bundleGeneration,
        expiresAtMonotonicMs: expiryMono,
        requiresSecureSession: false)
    }
  }

  private func signalRouteRace() {
    routeRaceSignalGeneration &+= 1
    routeRaceSignalContinuation?.resume()
    routeRaceSignalContinuation = nil
  }

  private func resumeRouteRaceSignal(token: UInt64) {
    guard token == routeRaceSignalGeneration, routeRaceSignalContinuation != nil else { return }
    routeRaceSignalGeneration &+= 1
    routeRaceSignalContinuation?.resume()
    routeRaceSignalContinuation = nil
  }

  private func waitForRouteRaceSignal(timeoutMs: Int64) async {
    routeRaceSignalGeneration &+= 1
    let token = routeRaceSignalGeneration
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      routeRaceSignalContinuation?.resume()
      routeRaceSignalContinuation = continuation
      Task { [weak self] in
        try? await Task.sleep(for: .milliseconds(max(10, timeoutMs)))
        guard let self else { return }
        await self.resumeRouteRaceSignal(token: token)
      }
    }
  }

  private func closeProbedConnection(_ connection: ProbedDirectConnection) {
    if connection.socket === socket { return }
    connection.secureCodec?.close()
    connection.socket.cancel(with: .goingAway, reason: nil)
  }

  private func cleanupUncommittedProbes() {
    for task in probeTasks.values { task.cancel() }
    probeTasks.removeAll()
    for socket in raceProbeSockets.values { socket.cancel(with: .goingAway, reason: nil) }
    raceProbeSockets.removeAll()
    for connection in probedConnections.values { closeProbedConnection(connection) }
    probedConnections.removeAll()
    probeRTTs.removeAll()
    readyTargetsByProbe.removeAll()
    signalRouteRace()
  }

  @discardableResult
  private func executeRaceActions(_ actions: [RouteRaceAction]) -> RaceActionSummary {
    var summary = RaceActionSummary()
    for action in actions {
      switch action {
      case .launch(let launch):
        guard probeTasks[launch.probeId] == nil, !stopped, launch.target.tier != .wanUdp else { continue }
        probeTasks[launch.probeId] = Task { [weak self] in
          guard let self else { return }
          await self.runProbeLaunch(launch)
        }
      case .cancelProbe(let probeId, _, _):
        probeTasks.removeValue(forKey: probeId)?.cancel()
        raceProbeSockets.removeValue(forKey: probeId)?.cancel(with: .goingAway, reason: nil)
        if let ready = probedConnections.removeValue(forKey: probeId) { closeProbedConnection(ready) }
        probeRTTs.removeValue(forKey: probeId)
        readyTargetsByProbe.removeValue(forKey: probeId)
      case .commitColdWriter(let candidate, let probeId, _):
        if let probed = probedConnections.removeValue(forKey: probeId) {
          let rtt = probeRTTs.removeValue(forKey: probeId) ?? 0
          readyTargetsByProbe.removeValue(forKey: probeId)
          guard let committed = commitPreparedDirectConnection(probed: probed, target: candidate, at: Date(), isCold: true, rttMs: rtt) else { continue }
          summary.committed = committed
          raceCommittedSocket = committed
          finishCommittedRace(winnerSocket: probed.socket)
          signalRouteRace()
        }
      case .commitUpgrade(let candidate, let probeId, _, _):
        if let probed = probedConnections.removeValue(forKey: probeId) {
          let rtt = probeRTTs.removeValue(forKey: probeId) ?? 0
          readyTargetsByProbe.removeValue(forKey: probeId)
          guard let committed = commitPreparedDirectConnection(probed: probed, target: candidate, at: Date(), isCold: false, rttMs: rtt) else { continue }
          summary.committed = committed
          finishCommittedRace(winnerSocket: probed.socket)
          signalRouteRace()
        }
      case .revokeActiveWriter:
        break
      case .candidateReady(let candidate, let probeId):
        if readyTargetsByProbe[probeId] == nil {
          readyTargetsByProbe[probeId] = RouteRaceTarget(
            candidate: candidate, priority: 0, isPreferred: candidate.isLegacyHint,
            healthScore: routeBook.healthScore(candidateId: candidate.candidateId, nowMonotonicMs: monotonicNowMs()),
            bundleGeneration: candidate.bundleGeneration)
        }
        probeTasks.removeValue(forKey: probeId)
      case .recordHealthSuccess(let candidateId, let rttMs, let networkGeneration, let nowMonotonicMs):
        routeBook.recordProbeSuccess(candidateId: candidateId, rttMs: rttMs, networkGeneration: networkGeneration, nowMonotonicMs: nowMonotonicMs)
      case .recordAddressFailure(let candidateId, let networkGeneration, _):
        _ = routeBook.recordAddressFailure(candidateId: candidateId, networkGeneration: networkGeneration, nowMs: currentTimeMs())
        if !failedRaceCandidateIds.contains(candidateId) { failedRaceCandidateIds.append(candidateId) }
        summary.failedCandidateIds = failedRaceCandidateIds
      case .recordCredentialFailure(let candidateId):
        routeBook.recordCredentialFailure(candidateId: candidateId)
      case .raceHalted(let reason):
        summary.halt = reason
        coldRaceHalt = reason
        summary.failedCandidateIds = failedRaceCandidateIds
      }
    }
    summary.failedCandidateIds = failedRaceCandidateIds
    return summary
  }

  private func finishCommittedRace(winnerSocket: any BridgeSocket) {
    probeTasks.values.forEach { $0.cancel() }
    probeTasks.removeAll()
    for candidateSocket in raceProbeSockets.values where candidateSocket !== winnerSocket {
      candidateSocket.cancel(with: .goingAway, reason: nil)
    }
    raceProbeSockets.removeAll()
    let leftovers = probedConnections.values.filter { $0.socket !== winnerSocket }
    probedConnections.removeAll()
    leftovers.forEach { closeProbedConnection($0) }
    probeRTTs.removeAll()
    readyTargetsByProbe.removeAll()
    failedRaceCandidateIds = []
    coldRaceRestartRequested = false
    coldRaceHalt = nil
  }

  private func runProbeLaunch(_ launch: RouteProbeLaunch) async {
    guard !stopped, !Task.isCancelled,
          launch.networkGeneration == networkGeneration, launch.catalogEpoch == catalogEpoch,
          launch.target.tier != .wanUdp else {
      _ = executeRaceActions(routeRacer.cancelProbe(probeId: launch.probeId, nowMs: monotonicNowMs()))
      return
    }
    guard let token, !token.isEmpty else {
      let outcome = RouteProbeOutcome.failure(
        probeId: launch.probeId, networkGeneration: launch.networkGeneration,
        catalogEpoch: launch.catalogEpoch, kind: .credential)
      let completion = routeRacer.completeProbe(outcome, nowMs: monotonicNowMs())
      _ = executeRaceActions(completion.actions)
      signalRouteRace()
      return
    }
    let result = await probeDirectCandidateDetailed(launch.target.candidate, token: token, probeID: launch.probeId)
    probeTasks.removeValue(forKey: launch.probeId)
    guard !Task.isCancelled, !stopped,
          launch.networkGeneration == networkGeneration, launch.catalogEpoch == catalogEpoch else {
      if let connection = result.connection { closeProbedConnection(connection) }
      return
    }
    if result.failureClass != nil {
      lastProbeFailureRole = launch.target.candidate.role
      lastProbeFailureOrigin = launch.target.candidate.origin
      lastProbeHTTPStatus = result.httpStatus
    }
    if let connection = result.connection {
      probedConnections[launch.probeId] = connection
      probeRTTs[launch.probeId] = result.rttMs
    }
    let secureRequired = launch.target.requiresSecureSession || result.secureSessionRequired
    let outcome = RouteProbeOutcome(
      probeId: launch.probeId,
      networkGeneration: launch.networkGeneration,
      catalogEpoch: launch.catalogEpoch,
      failureClass: result.failureClass,
      proto: result.proto,
      helloOk: result.helloOk,
      authPaired: result.authPaired,
      identityMatched: result.identityMatched,
      metadataMatched: result.metadataMatched,
      capabilityMatched: result.capabilityMatched,
      secureSessionRequired: secureRequired,
      secureSessionActive: result.secureSessionActive,
      rttMs: result.rttMs,
      healthScore: routeBook.healthScore(candidateId: launch.target.candidateId, nowMonotonicMs: monotonicNowMs()))
    let completion = routeRacer.completeProbe(outcome, nowMs: monotonicNowMs())
    if !completion.accepted, let connection = probedConnections.removeValue(forKey: launch.probeId) {
      closeProbedConnection(connection)
    }
    _ = executeRaceActions(completion.actions)
    signalRouteRace()
  }

  private func coldRaceCandidates() -> [RouteCandidate] {
    let pool = makeRouteCandidatePool()
    if routeRaceConfig.relayFallbackAfterMs != nil {
      return pool.filter { $0.tier == .lan || $0.tier == .wanTcp || $0.tier == .relay }
    }
    return pool.filter { $0.tier == .lan || $0.tier == .wanTcp }
  }

  private func runColdRouteRaceIfUseful() async -> ColdRaceOutcome {
    guard !stopped, !configuration.pinnedOrigin, let token, !token.isEmpty else { return .fallbackToWalk }
    if configuration.standalone != nil, pairingBootstrapToken != nil { return .fallbackToWalk }
    var directPool = coldRaceCandidates()
    guard !directPool.isEmpty else { return .fallbackToWalk }
    cleanupUncommittedProbes()
    raceCommittedSocket = nil
    failedRaceCandidateIds = []
    coldRaceRestartRequested = false
    coldRaceHalt = nil
    var racedNetworkGeneration = networkGeneration
    let racedCatalogEpoch = catalogEpoch

    routeRacer = RouteRacer(config: routeRaceConfig, networkGeneration: racedNetworkGeneration, catalogEpoch: racedCatalogEpoch)
    var summary = executeRaceActions(routeRacer.start(
      candidates: makeRaceTargets(from: directPool, activeCandidate: nil),
      networkGeneration: racedNetworkGeneration, catalogEpoch: racedCatalogEpoch,
      activeCandidate: nil, initialWriterGeneration: activeWriterGeneration,
      excludedCandidateIds: routeBook.credentialFailedIds(), nowMs: monotonicNowMs()))

    while !stopped, !Task.isCancelled {
      if let halt = summary.halt ?? coldRaceHalt {
        cleanupUncommittedProbes()
        if halt == .credentialFailure {
          return .credentialFailure(
            role: lastProbeFailureRole,
            origin: lastProbeFailureOrigin ?? configuration.origin,
            httpStatus: lastProbeHTTPStatus)
        }
        return .fallbackToWalk
      }
      if let committed = summary.committed ?? raceCommittedSocket {
        raceCommittedSocket = nil
        cleanupUncommittedProbes()
        return .committed(committed)
      }
      if coldRaceRestartRequested || racedNetworkGeneration != networkGeneration {
        coldRaceRestartRequested = false
        _ = executeRaceActions(routeRacer.cancelRound())
        cleanupUncommittedProbes()
        racedNetworkGeneration = networkGeneration
        directPool = coldRaceCandidates()
        guard !directPool.isEmpty else { return .fallbackToWalk }
        routeRacer = RouteRacer(config: routeRaceConfig, networkGeneration: racedNetworkGeneration, catalogEpoch: racedCatalogEpoch)
        summary = executeRaceActions(routeRacer.start(
          candidates: makeRaceTargets(from: directPool, activeCandidate: nil),
          networkGeneration: racedNetworkGeneration, catalogEpoch: racedCatalogEpoch,
          activeCandidate: nil, initialWriterGeneration: activeWriterGeneration,
          excludedCandidateIds: routeBook.credentialFailedIds(), nowMs: monotonicNowMs()))
        continue
      }
      if !routeRacer.roundActive && routeRacer.inFlightCount == 0 {
        cleanupUncommittedProbes()
        return .fallbackToWalk
      }
      let nowMono = monotonicNowMs()
      let deadline = routeRacer.nextDeadlineMs(nowMs: nowMono)
      let delayMs = deadline.map { max(20, min(1_000, $0 - nowMono)) } ?? 250
      await waitForRouteRaceSignal(timeoutMs: delayMs)
      if Task.isCancelled || stopped { break }
      if let committed = raceCommittedSocket {
        raceCommittedSocket = nil
        cleanupUncommittedProbes()
        return .committed(committed)
      }
      summary = executeRaceActions(routeRacer.tick(nowMs: monotonicNowMs()))
    }
    cleanupUncommittedProbes()
    return .fallbackToWalk
  }

  private func updateStructuredNegotiation(paired: Bool, capabilities: Set<String>) {
    structuredP2PNegotiated = paired && capabilities.contains(TransportCapabilityName.p2pV1)
    lastP2PPeerCapabilities = paired ? capabilities : nil
    if !paired {
      learnedCandidates = []
      learnedHostIdentity = nil
      learnedBootId = nil
      learnedBundleGeneration = 0
      learnedExpiresAt = 0
      learnedRawCandidates = nil
    }
  }

  private func inbandRouteCandidate(
    _ raw: JSONValue, hostIdentity: String, bootId: String,
    generation: Int64, bundleExpiresAt: Int64, nowMs: Int64
  ) -> RouteCandidate? {
    guard let id = raw.string("candidateId"), !id.isEmpty,
          raw.string("candidateType") == "host",
          raw.string("transport") == "tcp", raw.string("carrier") == "websocket",
          raw.string("tcpMode") == "passive",
          let tierNumber = raw.int("tier"), tierNumber == 0 || tierNumber == 1,
          let originText = raw.string("origin"), let url = URL(string: originText),
          let base = RouteCandidate.legacyDirect(origin: url), base.tier.rawValue == tierNumber else { return nil }
    let candidateExpiry = raw.int("expiresAt").map { min(Int64($0), bundleExpiresAt) } ?? bundleExpiresAt
    guard candidateExpiry > nowMs else { return nil }
    return RouteCandidate(
      candidateId: id, origin: base.origin, tier: base.tier, role: .lan,
      expectedHostIdentity: hostIdentity, source: "inband", bootId: bootId,
      bundleGeneration: generation, expiresAt: candidateExpiry)
  }

  func learnInbandTransport(from reply: JSONValue, paired: Bool, capabilities: Set<String>) {
    guard paired, capabilities.contains(TransportCapabilityName.p2pV1),
          let transport = reply["transport"], transport.objectValue != nil,
          transport.int("version") == 1,
          let hostIdentity = transport.string("hostIdentity"),
          RendezvousBundleVerifier.isValidHostIdentity(hostIdentity),
          let bootId = transport.nonEmpty("bootId"),
          let generationInt = transport.int("generation"), generationInt >= 1,
          let expiresInt = transport.int("expiresAt") else { return }
    let nowMs = currentTimeMs()
    let generation = Int64(generationInt), bundleExpiresAt = Int64(expiresInt)
    guard bundleExpiresAt > nowMs else { return }
    if let issued = transport.int("issuedAt"), Int64(issued) > nowMs + 30_000 { return }
    if let pinned = currentSecureMaterial(hostIdentityHint: hostIdentity).pinnedIdentity, pinned != hostIdentity {
      log.write("LINK", "ignored hello transport whose hostIdentity differs from pinned identity")
      return
    }
    if let known = learnedHostIdentity, known != hostIdentity {
      log.write("LINK", "ignored hello transport with unexpected hostIdentity")
      return
    }
    let rawCandidates = transport.array("candidates")
    let immutableProjection = JSONValue.object(transport.objectValue?.filter {
      !["issuedAt", "expiresAt", "nonce", "sig"].contains($0.key)
    } ?? [:])
    guard let immutableJCS = try? RendezvousJCS.data(for: immutableProjection) else { return }
    var candidates: [RouteCandidate] = []
    var seenIDs = Set<String>(), seenOrigins = Set<String>()
    for raw in rawCandidates.prefix(32) {
      guard let candidate = inbandRouteCandidate(
        raw, hostIdentity: hostIdentity, bootId: bootId,
        generation: generation, bundleExpiresAt: bundleExpiresAt, nowMs: nowMs
      ), seenIDs.insert(candidate.candidateId).inserted,
        seenOrigins.insert(candidate.canonicalOriginString).inserted else { continue }
      candidates.append(candidate)
    }
    if learnedHostIdentity == hostIdentity, learnedBootId == bootId {
      guard generation >= learnedBundleGeneration else { return }
      if generation == learnedBundleGeneration {
        guard learnedRawCandidates == rawCandidates, learnedImmutableJCS == immutableJCS,
              bundleExpiresAt > learnedExpiresAt else { return }
        learnedExpiresAt = bundleExpiresAt
        learnedCandidates = candidates
        return
      }
    }
    if capabilities.contains(ProtocolV1.transportRoutesCapability), aeadSession?.ready == true,
       let key = transport.string("hostPublicKey") {
      let context = currentSecureMaterial(hostIdentityHint: hostIdentity)
      if context.deviceID != nil, context.pinnedIdentity == nil {
        do { _ = try pinHostTrust(hostPublicKey: key, hostIdentity: hostIdentity) }
        catch { log.write("WARN", "route identity could not be saved"); return }
      }
    }
    learnedHostIdentity = hostIdentity
    learnedBootId = bootId
    learnedBundleGeneration = generation
    learnedExpiresAt = bundleExpiresAt
    learnedRawCandidates = rawCandidates
    learnedImmutableJCS = immutableJCS
    learnedCandidates = candidates
    advanceCatalogEpochIfNewDirectory(immutableJCS)
    nextRendezvousFetchAtMs = 0
  }

  private func advanceCatalogEpochIfNewDirectory(_ immutableJCS: Data) {
    if catalogImmutableJCS == immutableJCS { return }
    let hadDirectory = catalogImmutableJCS != nil
    catalogImmutableJCS = immutableJCS
    catalogEpoch &+= 1
    if hadDirectory, activeRouteCandidate?.isLegacyHint == false, activeCatalogEpoch != catalogEpoch {
      activeSocketPairedAuth = false
      activeWriterGeneration = upgradePolicy.rotateWriter()
      clearSecureSessionState()
      socket?.cancel(with: .goingAway, reason: nil)
      self.socket = nil
      failAllPending(reason: .disconnected(method: "catalog epoch changed"))
    } else if !hadDirectory, activeRouteCandidate != nil {
      activeCatalogEpoch = catalogEpoch
    }
    signalRouteRace()
  }

  struct InbandLearningTestSnapshot: Equatable {
    let hostIdentity: String?
    let bootId: String?
    let generation: Int64
    let expiresAt: Int64
    let catalogEpoch: UInt64
    let activeCatalogEpoch: UInt64
    let activeWriterGeneration: UInt64
    let activeSocketPairedAuth: Bool
    let socketPresent: Bool
    let pendingWrites: Int
    let candidates: [RouteCandidate]
    let rawCandidates: [JSONValue]?
  }

  func inbandLearningTestSnapshot() -> InbandLearningTestSnapshot {
    InbandLearningTestSnapshot(
      hostIdentity: learnedHostIdentity, bootId: learnedBootId,
      generation: learnedBundleGeneration, expiresAt: learnedExpiresAt,
      catalogEpoch: catalogEpoch, activeCatalogEpoch: activeCatalogEpoch,
      activeWriterGeneration: activeWriterGeneration, activeSocketPairedAuth: activeSocketPairedAuth,
      socketPresent: socket != nil, pendingWrites: pendingBusinessWriteIDs.count,
      candidates: learnedCandidates, rawCandidates: learnedRawCandidates)
  }

  struct DirectProbeTestResult: Equatable {
    let failureClass: RouteProbeFailureClass?
    let secureSessionRequired: Bool
    let secureSessionActive: Bool
    let connectedPlaintext: Bool
    let committedLive: Bool
    let recordedSuccess: Bool
  }

  func probeDirectForTesting(
    _ candidate: RouteCandidate, token: String, commit: Bool
  ) async -> DirectProbeTestResult {
    let result = await probeDirectCandidateDetailed(candidate, token: token, probeID: nil)
    guard let probed = result.connection else {
      return DirectProbeTestResult(
        failureClass: result.failureClass, secureSessionRequired: result.secureSessionRequired,
        secureSessionActive: result.secureSessionActive, connectedPlaintext: false,
        committedLive: false, recordedSuccess: false)
    }
    let connectedPlaintext = probed.secureCodec == nil && probed.aead == nil
    guard commit else {
      closeProbedConnection(probed)
      return DirectProbeTestResult(
        failureClass: result.failureClass, secureSessionRequired: result.secureSessionRequired,
        secureSessionActive: result.secureSessionActive, connectedPlaintext: connectedPlaintext,
        committedLive: false, recordedSuccess: false)
    }
    let committed = commitPreparedDirectConnection(
      probed: probed, target: candidate, at: Date(), isCold: true, rttMs: result.rttMs)
    let recorded = routeBook.healthOf(candidateId: candidate.candidateId)?.lastSuccessMonotonicMs != nil
    return DirectProbeTestResult(
      failureClass: result.failureClass, secureSessionRequired: result.secureSessionRequired,
      secureSessionActive: result.secureSessionActive, connectedPlaintext: connectedPlaintext,
      committedLive: committed?.generation == connectionGeneration && currentState.isLive,
      recordedSuccess: recorded)
  }

  private func recordRouteSuccess(candidate: RouteCandidate, rttMs: Int64, secureRequired: Bool, secureActive: Bool) {
    let identityMatched = candidate.expectedHostIdentity.map { $0 == activeHostIdentity } ?? true
    let evidence = RouteSuccessEvidence(
      helloOk: true, authPaired: activeSocketPairedAuth, identityMatched: identityMatched,
      secureSessionRequired: secureRequired, secureSessionActive: secureActive)
    guard evidence.isVerifiedPairedSuccess else { return }
    routeBook.clearCredentialFailure(candidateId: candidate.candidateId)
    _ = routeBook.recordSuccess(
      candidate: candidate, hostKey: routeBookHostKey(), networkContextKey: networkContextKey,
      rttMs: max(0, rttMs), evidence: evidence, networkGeneration: networkGeneration,
      nowMs: currentTimeMs(), nowMonotonicMs: monotonicNowMs())
  }

  private func rendezvousBaseURL() -> URL? {
    guard var components = URLComponents(url: configuration.origin, resolvingAgainstBaseURL: false) else { return nil }
    switch components.scheme?.lowercased() {
    case "wss", "https": components.scheme = "https"
    case "ws", "http": components.scheme = "http"
    default: return nil
    }
    components.path = ""; components.query = nil; components.fragment = nil
    guard let url = components.url, let validated = RendezvousClient.validatedBaseURL(url) else { return nil }
    return validated
  }

  private func rendezvousHostIdentity() -> String? {
    if let pinned = pinnedHostIdentityForRouting() { return pinned }
    if let learned = learnedHostIdentity, RendezvousBundleVerifier.isValidHostIdentity(learned) { return learned }
    return nil
  }

  private func publishRendezvousCandidates(from bundle: VerifiedRendezvousBundle, nowMs: Int64) {
    guard bundle.expiresAt > nowMs else { rendezvousCandidates = []; return }
    let previous = rendezvousCandidates
    rendezvousCandidates = bundle.candidates.compactMap { wire in
      guard wire.isDirectExecutable, wire.candidateType != "relay",
            wire.tier == 0 || wire.tier == 1,
            wire.isDialEligible(nowMs: nowMs, bundleExpiresAt: bundle.expiresAt) else { return nil }
      let expiry = wire.effectiveExpiresAt(bundleExpiresAt: bundle.expiresAt)
      return wire.routeCandidate.withRoutingMetadata(
        source: "rendezvous", expectedHostIdentity: bundle.hostIdentity,
        bootId: bundle.bootId, bundleGeneration: bundle.generation, expiresAt: expiry)
    }
    wakeForNewDirectRoute(previous: previous, current: rendezvousCandidates)
  }

  private static func rendezvousBackoffMs(failures: Int) -> Int64 {
    let shift = min(max(failures - 1, 0), 4)
    return min(60_000, 5_000 * Int64(1 << shift))
  }

  private static func rendezvousRefreshDelayMs(expiresAt: Int64, nowMs: Int64) -> Int64 {
    let ttl = expiresAt - nowMs
    if ttl <= 20_000 { return 5_000 }
    return min(25_000, max(5_000, ttl - 20_000))
  }

  private func handleRendezvousFailure(_ error: any Error) {
    rendezvousFailures = min(6, rendezvousFailures + 1)
    let delayMs: Int64
    if case let RendezvousClientError.http(status, _, retryAfterMs) = error {
      if status == 401 || status == 403 {
        discardRendezvousReadToken()
        delayMs = max(10_000, Self.rendezvousBackoffMs(failures: rendezvousFailures))
      } else if let retryAfterMs, retryAfterMs > 0 {
        delayMs = min(120_000, max(5_000, retryAfterMs))
      } else {
        delayMs = Self.rendezvousBackoffMs(failures: rendezvousFailures)
      }
    } else {
      delayMs = Self.rendezvousBackoffMs(failures: rendezvousFailures)
    }
    nextRendezvousFetchAtMs = currentTimeMs() + delayMs
  }

  private func runRendezvousLoop() async {
    var client: RendezvousClient?
    var clientBaseURL: URL?
    while !stopped, !Task.isCancelled {
      if configuration.standalone != nil || configurationBindingBlocked { return }
      let now = currentTimeMs()
      if now < nextRendezvousFetchAtMs {
        let sleepMs = min(30_000, max(500, nextRendezvousFetchAtMs - now))
        do { try await Task.sleep(for: .milliseconds(sleepMs)) } catch { return }
        continue
      }
      guard let baseURL = rendezvousBaseURL(), let identity = rendezvousHostIdentity() else {
        nextRendezvousFetchAtMs = now + 15_000
        continue
      }
      if rendezvousTracker == nil || rendezvousTrackerIdentity != identity {
        rendezvousTracker = RendezvousBundleTracker(expectedHostIdentity: identity)
        rendezvousTrackerIdentity = identity
        rendezvousCandidates = []
      }
      guard let tracker = rendezvousTracker else { return }
      if let current = tracker.current, current.expiresAt - now > 20_000, rendezvousFailures == 0 {
        nextRendezvousFetchAtMs = now + Self.rendezvousRefreshDelayMs(expiresAt: current.expiresAt, nowMs: now)
        continue
      }
      do {
        let grant = try await rendezvousReadToken()
        try Task.checkCancellation()
        if client == nil || clientBaseURL != baseURL {
          client = try RendezvousClient(baseURL: baseURL, timeoutInterval: 15)
          clientBaseURL = baseURL
        }
        guard let client else { continue }
        let bundle = try await client.fetch(
          hostIdentity: identity, readToken: grant.readToken,
          readTokenExpiresAt: grant.readTokenExpiresAt, nowMs: currentTimeMs())
        try Task.checkCancellation()
        guard rendezvousTrackerIdentity == identity, !stopped else { continue }
        let outcome = try tracker.apply(verifiedBundle: bundle, nowMs: currentTimeMs())
        guard let accepted = tracker.current else { continue }
        if outcome.advancesCatalogEpoch { advanceCatalogEpochIfNewDirectory(accepted.immutableJCS) }
        publishRendezvousCandidates(from: accepted, nowMs: currentTimeMs())
        rendezvousFailures = 0
        nextRendezvousFetchAtMs = currentTimeMs() + Self.rendezvousRefreshDelayMs(
          expiresAt: accepted.expiresAt, nowMs: currentTimeMs())
        signalRouteRace()
      } catch is CancellationError {
        return
      } catch {
        if Task.isCancelled || stopped { return }
        handleRendezvousFailure(error)
      }
    }
  }

  // MARK: - Direct upgrade from a live fallback
  private func runUpgradeLoop() async {
    while !Task.isCancelled, !stopped {
      do { try await Task.sleep(for: upgradeCheckInterval) } catch { return }
      if Task.isCancelled || stopped { return }
      await refreshRouteDirectoryIfDue()
      _ = await attemptDirectUpgrade()
      await activateBondIfNeeded()
    }
  }
  private func activeRouteTier() -> RouteTier? {
    if activeRole == .relay || bond?.detached == true { return .relay }
    guard let activeOrigin else { return .lan }
    return RouteCandidate.legacyDirect(origin: activeOrigin)?.tier ?? .lan
  }
  @discardableResult
  func attemptDirectUpgrade(now: Date = Date()) async -> Bool {
    upgradePolicy.pinnedOverride = basePair.pinned || configuration.pinnedOrigin
    guard !stopped, currentState.isLive, let activeSocket = socket,
          let activeTier = activeRouteTier(),
          let token, !token.isEmpty,
          activeSocketPairedAuth
    else { return false }
    let wallNowMs = currentTimeMs()
    let currentOrigin = bond?.detached == true ? pair.relay : activeOrigin
    let pool = makeRouteCandidatePool()
      .filter {
        $0.tier < activeTier && ($0.tier == .lan || $0.tier == .wanTcp) && $0.origin != currentOrigin
          && !routeBook.isBackoffActive(candidateId: $0.candidateId, nowMs: wallNowMs)
      }
      .map {
        $0.expectedHostIdentity == nil && $0.isLegacyHint
          ? $0.withRoutingMetadata(expectedHostIdentity: activeHostIdentity) : $0
      }
    guard let best = pool.first else { return false }
    let target = best
    let startGeneration = connectionGeneration
    let probeContext = RouteUpgradeContext(
      activeOrigin: currentOrigin, activeTier: activeTier, activeLive: currentState.isLive,
      activeAuthenticated: activeSocketPairedAuth, target: target, targetReady: false,
      hasDeviceToken: true, pendingBusinessWrites: pendingBusinessWriteIDs.count)
    guard upgradePolicy.beginProbe(for: probeContext, at: now) else { return false }
    var committed = false
    defer { if !committed { upgradePolicy.cancelAttempt() } }
    log.write("LINK", "probing direct upgrade pool (\(pool.count) target(s), best \(target.origin.absoluteString)) while keeping \(activeOrigin?.absoluteString ?? "current") live")
    routeRacer = RouteRacer(
      config: routeRaceConfig, networkGeneration: networkGeneration,
      catalogEpoch: catalogEpoch)
    let activeCandidate = activeCandidateForRacing(tier: activeTier)
    let raceTargets = makeRaceTargets(from: pool, activeCandidate: activeCandidate)
    let poolById = Dictionary(pool.map { ($0.candidateId, $0) }, uniquingKeysWith: { first, _ in first })
    var summary = executeRaceActions(routeRacer.start(
      candidates: raceTargets, networkGeneration: networkGeneration, catalogEpoch: catalogEpoch,
      activeCandidate: activeCandidate, initialWriterGeneration: activeWriterGeneration,
      excludedCandidateIds: routeBook.credentialFailedIds(), nowMs: monotonicNowMs()))
    while !stopped, !Task.isCancelled {
      if summary.committed != nil {
        committed = true
        return true
      }
      guard self.socket === activeSocket, connectionGeneration == startGeneration,
            currentState.isLive else {
        log.write("LINK", "direct upgrade aborted because the active link changed; keeping current connection")
        _ = executeRaceActions(routeRacer.cancelRound())
        cleanupUncommittedProbes()
        return false
      }
      if let halt = summary.halt {
        abortRouteUpgradeRound(
          failedIds: halt == .allCandidatesExhausted ? summary.failedCandidateIds : [],
          poolById: poolById, fallbackTarget: target)
        return false
      }
      let readyIds = routeRacer.readyProbeIds.filter { readyTargetsByProbe[$0] != nil }
      if !readyIds.isEmpty {
        let readyTargets = readyIds.compactMap { readyTargetsByProbe[$0] }.sorted(by: Self.raceTargetOrderedBefore)
        for readyTarget in readyTargets {
          let candidate = readyTarget.candidate
          let context = RouteUpgradeContext(
            activeOrigin: currentOrigin, activeTier: activeRouteTier(), activeLive: currentState.isLive,
            activeAuthenticated: activeSocketPairedAuth, target: candidate, targetReady: true,
            hasDeviceToken: true, pendingBusinessWrites: pendingBusinessWriteIDs.count)
          guard pending.isEmpty, case .upgrade = upgradePolicy.decision(for: context, at: Date(), holdingProbeSlot: true) else { continue }
          let commitActions = routeRacer.commitUpgrade(
            candidateId: candidate.candidateId, nowMs: monotonicNowMs(),
            pendingBusinessWrites: pendingBusinessWriteIDs.count)
          summary = executeRaceActions(commitActions)
          if summary.committed != nil {
            committed = true
            return true
          }
        }
        log.write("LINK", "direct upgrade probe ready but policy holds handover; keeping current connection")
        _ = executeRaceActions(routeRacer.cancelRound())
        cleanupUncommittedProbes()
        return false
      }
      if !routeRacer.roundActive && routeRacer.inFlightCount == 0 {
        abortRouteUpgradeRound(
          failedIds: summary.failedCandidateIds, poolById: poolById, fallbackTarget: target)
        return false
      }
      let nowMono = monotonicNowMs()
      let deadline = routeRacer.nextDeadlineMs(nowMs: nowMono)
      let delayMs = deadline.map { max(10, min(1_000, $0 - nowMono)) } ?? 250
      await waitForRouteRaceSignal(timeoutMs: delayMs)
      summary = executeRaceActions(routeRacer.tick(nowMs: monotonicNowMs()))
    }
    abortRouteUpgradeRound(failedIds: [], poolById: poolById, fallbackTarget: target)
    return false
  }
  private func abortRouteUpgradeRound(
    failedIds: [String], poolById: [String: RouteCandidate], fallbackTarget: RouteCandidate
  ) {
    _ = executeRaceActions(routeRacer.cancelRound())
    cleanupUncommittedProbes()
    for id in failedIds {
      if let candidate = poolById[id] { upgradePolicy.failProbe(target: candidate, at: Date()) }
    }
    if failedIds.isEmpty { upgradePolicy.failProbe(target: fallbackTarget, at: Date()) }
  }
  func probeDirectCandidate(_ candidate: RouteCandidate, token: String) async
    -> (socket: any BridgeSocket, capabilities: Set<String>, secureCodec: SecureRecordCodec?)? {
    guard let probe = await probeDirectCandidateDetailed(candidate, token: token, probeID: nil).connection else { return nil }
    return (probe.socket, probe.capabilities, probe.secureCodec)
  }

  private func probeHello(
    socket: any BridgeSocket, aead: BridgeAeadSession?, offer: SecureHelloOffer, timeout: Duration
  ) async throws -> JSONValue {
    let watchdog = Task {
      do { try await Task.sleep(for: timeout) } catch { return }
      if !Task.isCancelled { socket.cancel(with: .goingAway, reason: nil) }
    }
    defer { watchdog.cancel() }
    let hello = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: offer.payload)
    if let aead {
      try await socket.send(.string(try aead.start()))
    } else {
      try await socket.send(.string(hello))
    }
    while true {
      try Task.checkCancellation()
      let message = try await socket.receive()
      let texts: [String]
      if let aead {
        guard case .string(let text) = message else { throw BridgeAeadError.frameInvalid("binary AEAD probe frame") }
        let opened = try aead.handleWireText(text)
        for control in opened.outboundControl { try await socket.send(.string(control)) }
        if opened.becameReady { try await socket.send(.string(try aead.sealInner(hello))) }
        texts = opened.innerTexts
      } else {
        texts = [try Self.jsonText(from: message)]
      }
      for text in texts {
        if case .response(let id, let ok, let result, let failure) = try Envelope.decode(text), id == 1 {
          guard ok, let result else {
            if let failure { throw BridgeRequestFailure.refused(failure) }
            throw BridgeClientError.disconnected
          }
          return result
        }
      }
    }
  }


  private func probeDirectCandidateDetailed(
    _ candidate: RouteCandidate, token: String, probeID: UInt64?
  ) async -> DetailedProbeResult {
    let startNanos = MonotonicClock.now()
    let probeStartedInstant = ContinuousClock.now
    func failure(
      _ kind: RouteProbeFailureClass,
      proto: Int = 1, helloOk: Bool = false, authPaired: Bool = false,
      identityMatched: Bool = true, metadataMatched: Bool = true, capabilityMatched: Bool = true,
      secureRequired: Bool = false, secureActive: Bool = false, httpStatus: Int? = nil
    ) -> DetailedProbeResult {
      DetailedProbeResult(
        connection: nil, failureClass: kind, proto: proto, helloOk: helloOk, authPaired: authPaired,
        identityMatched: identityMatched, metadataMatched: metadataMatched,
        capabilityMatched: capabilityMatched, secureSessionRequired: secureRequired,
        secureSessionActive: secureActive, rttMs: Int64(MonotonicClock.milliseconds(since: startNanos)),
        httpStatus: httpStatus)
    }
    if let expiry = candidate.expiresAt, currentTimeMs() >= expiry {
      return failure(.address)
    }
    if candidate.tier == .lan, !isLANCandidateEligible(candidate) {
      return failure(.address)
    }
    let useAead = useSealedTransport(candidate.origin, hasSecret: !token.isEmpty)
    guard let urlRequest = try? Self.makeDialRequest(
      origin: candidate.origin, token: token, useAead: useAead, dialTimeout: configuration.dialTimeout,
      routeId: Self.standaloneRouteHeader(origin: candidate.origin, role: candidate.role, tier: candidate.tier, configuration: configuration),
      forceAEAD: configuration.standalone != nil)
    else { return failure(.address) }
    let probeAead = useAead ? BridgeAeadSession(secret: BridgeAeadSession.tokenHash(token)) : nil
    let task: any BridgeSocket
    if let socketFactory { task = socketFactory(urlRequest) } else { task = session.webSocketTask(with: urlRequest) }
    task.maximumMessageSize = Self.transportMessageBytes
    if let probeID { raceProbeSockets[probeID] = task }
    defer {
      if let probeID, raceProbeSockets[probeID] === task {
        raceProbeSockets.removeValue(forKey: probeID)
      }
    }
    task.resume()
    let offer = useAead ? sealedHelloOffer(relay: candidate.tier == .relay || !isVerifiedDirectCandidate(candidate)) : makeSecureHelloOffer()
    let reply: JSONValue
    do {
      reply = try await probeHello(socket: task, aead: probeAead, offer: offer, timeout: configuration.dialTimeout)
    } catch {
      let status = (task.response as? HTTPURLResponse)?.statusCode
      let refusedCode = (error as? BridgeRequestFailure)?.bridgeFailure?.code
      task.cancel(with: .goingAway, reason: nil)
      let kind: RouteProbeFailureClass
      if Task.isCancelled { kind = .cancelled }
      else if status == 401 || status == 403 || (refusedCode.map { LinkFailure.isAuthorizationCode($0) } ?? false) {
        kind = .credential
      } else { kind = .address }
      log.write("LINK", "direct probe failed \(candidate.origin.absoluteString): \(Self.describe(error))")
      return failure(
        kind, helloOk: kind != .credential, authPaired: kind != .credential,
        secureRequired: currentSecureMaterial(hostIdentityHint: candidate.expectedHostIdentity).securePinned, httpStatus: status)
    }
    let proto = reply.int("proto") ?? 0
    let protoOK = proto == ProtocolV1.proto
    let paired = reply.string("auth") == "paired"
    guard paired else {
      task.cancel(with: .goingAway, reason: nil)
      log.write("LINK", "direct probe refused \(candidate.origin.absoluteString): auth=\(reply.string("auth") ?? "?")")
      return failure(.unpairedHello, proto: proto, helloOk: protoOK, authPaired: false)
    }
    guard protoOK else {
      task.cancel(with: .goingAway, reason: nil)
      return failure(.capability, proto: proto, helloOk: true, authPaired: true, capabilityMatched: false)
    }
    let capabilities = Self.parseHostCapabilities(reply)
    let replyIdentity = reply["transport"]?.string("hostIdentity")
    let identityOK = candidate.expectedHostIdentity.map { replyIdentity == $0 } ?? true
    let pinnedIdentity = currentSecureMaterial(hostIdentityHint: replyIdentity).pinnedIdentity
    let pinOK = pinnedIdentity.map { replyIdentity == $0 } ?? true
    let identityMatched = identityOK && pinOK
    var metadataOK = true
    let transportInfo = reply["transport"]
    if let expectedBoot = candidate.bootId, transportInfo?.string("bootId") != expectedBoot {
      metadataOK = false
    }
    if candidate.bundleGeneration > 0 {
      guard let generation = transportInfo?.int("generation"), Int64(generation) == candidate.bundleGeneration else {
        task.cancel(with: .goingAway, reason: nil)
        metadataOK = false
        return failure(
          .address, proto: proto, helloOk: true, authPaired: true,
          identityMatched: identityMatched, metadataMatched: false)
      }
    }
    if let serverExpiry = transportInfo?.int("expiresAt"), Int64(serverExpiry) <= currentTimeMs() {
      metadataOK = false
    }
    let capabilityOK = !candidate.requiresP2PCapability
      || (capabilities.contains(TransportCapabilityName.p2pV1)
          && offer.capabilities.contains(TransportCapabilityName.p2pV1))
    guard identityMatched, metadataOK, capabilityOK else {
      task.cancel(with: .goingAway, reason: nil)
      log.write("LINK", "direct probe refused \(candidate.origin.absoluteString): identityOK=\(identityMatched) metadataOK=\(metadataOK) p2pOK=\(capabilityOK)")
      return failure(
        capabilityOK ? .address : .capability, proto: proto, helloOk: true, authPaired: true,
        identityMatched: identityMatched, metadataMatched: metadataOK, capabilityMatched: capabilityOK)
    }
    if capabilities.contains(ProtocolV1.transportRoutesCapability) {
      guard probeAead?.ready == true, capabilities.contains(TransportCapabilityName.p2pV1),
            (try? verifiedDirectory(reply, expected: pinnedIdentity ?? candidate.expectedHostIdentity ?? learnedHostIdentity)) != nil
      else {
        task.cancel(with: Self.policyViolationClose, reason: nil)
        return failure(.capability, helloOk: true, authPaired: true, capabilityMatched: false)
      }
    }
    let securePinned = currentSecureMaterial(hostIdentityHint: replyIdentity).securePinned
      || (candidate.expectedHostIdentity.flatMap {
        defaultTrustStore.load(deviceID: offer.material?.deviceID ?? secureOptions.deviceID, hostIdentity: $0)?.securePinned
      } ?? false)
    let secureRequired = configuration.standalone != nil ? false : securePinned
    let secureIntersection = offer.material != nil
      && offer.capabilities.contains(ProtocolV1.secureSessionCapability)
      && capabilities.contains(SecureSessionSpec.capability)
    if secureIntersection, let material = offer.material {
      let remaining = configuration.dialTimeout - (ContinuousClock.now - probeStartedInstant)
      guard remaining > .zero else {
        task.cancel(with: Self.policyViolationClose, reason: nil)
        return failure(.capability, proto: proto, helloOk: true, authPaired: true, secureRequired: true)
      }
      let budget = min(remaining, .seconds(SecureSessionSpec.handshakeTimeoutSeconds))
      do {
        let codec = try await performProbeSecureHandshake(
          socket: task, material: material, timeout: budget, previousSessionID: lastSecureSessionID)
        log.write("LINK", "direct probe secure Active \(candidate.origin.absoluteString) auth=paired")
        return DetailedProbeResult(
          connection: ProbedDirectConnection(
            socket: task, capabilities: capabilities, catalogEpoch: catalogEpoch, secureCodec: codec,
            clientHelloCapabilities: offer.capabilities, hostIdentity: replyIdentity,
            trustPin: material.pin, helloReply: reply),
          failureClass: nil, proto: proto, helloOk: true, authPaired: true,
          identityMatched: true, metadataMatched: true, capabilityMatched: true,
          secureSessionRequired: secureRequired, secureSessionActive: true,
          rttMs: Int64(MonotonicClock.milliseconds(since: startNanos)), httpStatus: nil)
      } catch {
        task.cancel(with: Self.policyViolationClose, reason: nil)
        log.write("LINK", "direct probe secure handshake failed \(candidate.origin.absoluteString): \(Self.describe(error))")
        return failure(
          .capability, proto: proto, helloOk: true, authPaired: true,
          secureRequired: true, httpStatus: (task.response as? HTTPURLResponse)?.statusCode)
      }
    }
    if secureRequired {
      task.cancel(with: Self.policyViolationClose, reason: nil)
      log.write("LINK", "direct probe refused \(candidate.origin.absoluteString): secure session required but unavailable")
      return failure(
        .capability, proto: proto, helloOk: true, authPaired: true, secureRequired: true)
    }
    log.write("LINK", "direct probe ready \(candidate.origin.absoluteString) auth=paired aead=\(useAead)")
    return DetailedProbeResult(
      connection: ProbedDirectConnection(
        socket: task, capabilities: capabilities, catalogEpoch: catalogEpoch, secureCodec: nil, aead: probeAead,
        clientHelloCapabilities: offer.capabilities, hostIdentity: replyIdentity,
        helloReply: reply),
      failureClass: nil, proto: proto, helloOk: true, authPaired: true,
      identityMatched: true, metadataMatched: true, capabilityMatched: true,
      secureSessionRequired: false, secureSessionActive: false,
      rttMs: Int64(MonotonicClock.milliseconds(since: startNanos)), httpStatus: nil)
  }

  private func performProbeSecureHandshake(
    socket: any BridgeSocket,
    material: HelloSecureMaterial,
    timeout: Duration,
    previousSessionID: String?
  ) async throws -> SecureRecordCodec {
    guard let spki = Base64URL.decode(material.pin.hostPublicKey) else { throw SecureBridgeError.invalidHostPin }
    let handshake = try ClientSecureHandshake(
      deviceId: material.deviceID, deviceSigner: material.signer,
      hostPublicKeySPKI: spki, hostIdentity: material.pin.hostIdentity)
    let flight1 = try handshake.makeFlight1()
    do {
      return try await withThrowingTaskGroup(of: SecureRecordCodec.self) { group in
        group.addTask {
          try await socket.send(.data(flight1))
          while true {
            try Task.checkCancellation()
            let message = try await socket.receive()
            guard case .data(let data) = message, data.count == SecureSessionSpec.flight2ByteCount else {
              throw SecureBridgeError.handshakeFailed("probe expected Flight 2 binary frame")
            }
            let result = try handshake.receiveFlight2(data)
            do {
              if result.codec.sessionId == previousSessionID {
                result.codec.close()
                throw SecureBridgeError.sessionIdReused
              }
              try await socket.send(.data(result.flight3))
            } catch {
              result.codec.close()
              throw error
            }
            return result.codec
          }
          throw SecureBridgeError.handshakeFailed("probe handshake loop ended")
        }
        group.addTask {
          try await Task.sleep(for: timeout)
          try Task.checkCancellation()
          socket.cancel(with: Self.policyViolationClose, reason: nil)
          throw SecureBridgeError.handshakeTimeout
        }
        do {
          guard let codec = try await group.next() else {
            socket.cancel(with: Self.policyViolationClose, reason: nil)
            throw SecureBridgeError.handshakeFailed("probe handshake produced no result")
          }
          group.cancelAll()
          return codec
        } catch {
          socket.cancel(with: Self.policyViolationClose, reason: nil)
          group.cancelAll()
          throw error
        }
      }
    } catch {
      socket.cancel(with: Self.policyViolationClose, reason: nil)
      throw error
    }
  }

  private func commitDirectUpgrade(probed: ProbedDirectConnection, target: RouteCandidate, at now: Date) {
    _ = commitPreparedDirectConnection(probed: probed, target: target, at: now, isCold: false)
  }

  private func commitPreparedDirectConnection(
    probed: ProbedDirectConnection, target: RouteCandidate, at now: Date, isCold: Bool,
    rttMs: Int64 = 0
  ) -> SupervisedSocket? {
    guard isCold || pending.isEmpty, allowsRoute(target), target.isLegacyHint || probed.catalogEpoch == catalogEpoch else {
      closeProbedConnection(probed)
      return nil
    }
    if let binding = configuration.standalone,
       !StandaloneRelay.allowsStandaloneCandidate(
         target, binding: binding, pinnedHostIdentity: pinnedHostIdentityForRouting(), nowMs: currentTimeMs()) {
      closeProbedConnection(probed)
      return nil
    }
    stopForegroundProbe()
    let oldSocket = self.socket, oldReader = activeReader
    let oldWriter = activeWriterGeneration
    let newWriter = isCold
      ? upgradePolicy.rotateWriter()
      : upgradePolicy.completeSwitch(to: target, at: now)
    connectionGeneration &+= 1
    let generation = connectionGeneration
    clearSecureSessionState()
    connectionFailure = nil; aeadFailure = nil; aeadSession = probed.aead; aeadConfirmSent = probed.aead?.ready == true
    routeHandshakeMs = rttMs; routeRoundTripMs = nil
    nextRouteRefreshAtMs = min(currentTimeMs() + 45_000, Int64(probed.helloReply["transport"]?.int("expiresAt") ?? 0) - 20_000)
    sequence.reset(); framePackets.reset(); declaredCapabilities = probed.capabilities; settledWriteNanos = nil; socketFailure = nil
    dialHTTPStatus = nil; dialRelayFailure = nil; lastReceivedAtNanos = MonotonicClock.now()
    activeOrigin = target.origin; activeRole = target.role; activeWriterGeneration = newWriter
    activeCatalogEpoch = probed.catalogEpoch
    activeRouteCandidate = target
    clientHelloCapabilities = probed.clientHelloCapabilities
    activeHostIdentity = probed.hostIdentity
    secureCodec = probed.secureCodec
    secureCodecGeneration = probed.secureCodec != nil ? generation : 0
    lastSecureSessionID = probed.secureCodec?.sessionId ?? lastSecureSessionID
    if let pin = probed.trustPin {
      recordSecureActive(pin: pin, deviceID: pin.deviceID ?? secureOptions.deviceID, hostRecordID: matchingHostRecord()?.id)
    }
    activeSocketPairedAuth = true
    failAllPending(reason: .disconnected(method: "connection"))
    self.socket = probed.socket
    let reader = Task { try await self.receiveLoop(socket: probed.socket, generation: generation) }
    activeReader = reader
    stopWatchdog(); startWatchdog()
    oldSocket?.cancel(with: .goingAway, reason: nil); oldReader?.cancel()
    if isCold { walk.beginEpoch() }
    emit(.dialling(origin: target.origin, role: target.role))
    let wasLive = currentState.isLive
    setState(.live(paired: true)); consecutiveFailures = 0
    if wasLive { emit(.link(currentState)) }
    if !isCold { emit(.gap(expected: 1, received: 1)) }
    updateStructuredNegotiation(paired: true, capabilities: probed.capabilities)
    learnInbandTransport(from: probed.helloReply, paired: true, capabilities: probed.capabilities)
    recordRouteSuccess(
      candidate: target, rttMs: rttMs,
      secureRequired: probed.secureCodec != nil, secureActive: probed.secureCodec != nil)
    if target.role == .relay || Self.relayAnnouncement(in: probed.helloReply) != nil {
      Task { await adoptRelayAnnouncement(from: probed.helloReply, paired: true) }
    }
    offerRelayGrant(paired: true, hostServes: probed.capabilities)
    if probed.aead?.ready == true, probed.capabilities.contains(ProtocolV1.Method.transportBond) {
      Task { [weak self] in await self?.activateBondIfNeeded() }
    }
    log.write("LINK", "\(isCold ? "route race cold" : "direct upgrade") committed \(target.origin.absoluteString) writer=\(oldWriter)->\(newWriter) secure=\(probed.secureCodec != nil) task=\(probed.socket.taskIdentifier)")
    return SupervisedSocket(reader: reader, generation: generation, role: target.role, origin: target.origin)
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
        let closeRecord = transport?.takeClose(task: socket.taskIdentifier)
        let peerCloseCode = closeRecord?.code ?? (socket.closeCode == .invalid ? nil : socket.closeCode.rawValue)
        if !Task.isCancelled, !stopped, generation == connectionGeneration, self.socket === socket,
           primaryCloseAllowsAlternatePath(peerCloseCode), let bondPump, bond?.primaryLost() == true {
          await bondPump.value
        }
        if !Task.isCancelled, !stopped, generation == connectionGeneration {
          noteSocketFailure(error)
          if aeadSession != nil, aeadFailure == nil { aeadFailure = error }
          if connectionFailure == nil,
             let specific = policyCloseFailure(code: socket.closeCode == .invalid ? nil : socket.closeCode.rawValue, reason: socket.closeReason.flatMap { String(data: $0, encoding: .utf8) }) {
            connectionFailure = specific; socketFailure = specific; aeadFailure = aeadFailure ?? specific
          }
          log.write("LINK", "socket died: \(Self.describe(error)) (since=\(String(format: "%.1f", MonotonicClock.seconds(since: lastReceivedAtNanos)))s)")
          noteRelayClose(of: socket, close: closeRecord)
          failAllPending(reason: connectionFailure ?? .disconnected(method: "connection"))
        }
        if negotiatingSecure?.generation == generation {
          failSecureNegotiation(generation: generation, cancelSocket: false)
        } else if secureCodec != nil, secureCodecGeneration == generation {
          clearSecureSessionState()
        }
        throw aeadFailure ?? error
      }
      guard generation == connectionGeneration, self.socket === socket, !Task.isCancelled else { throw BridgeClientError.disconnected }
      if case .string(let packet) = message, packet.hasPrefix("W1.") {
        if let bond {
          bond.primaryReceive(packet); continue
        } else if bondNegotiatingGeneration == generation, pendingEarlyBondFrames.count < 32 {
          pendingEarlyBondFrames.append(packet); continue
        }
      }
      lastReceivedAtNanos = MonotonicClock.now()
      if isSecureActive(generation: generation), let codec = secureCodec {
        do {
          switch message {
          case .string:
            let inspection = SecureSessionPrimitives.inspectActiveInboundText()
            throw SecureSessionError(.directionMismatch, "plaintext text frame after secure.session.v1 Active", closeCode: inspection.closeCode)
          case .data(let data):
            let inspection = SecureSessionPrimitives.inspectActiveInbound(data: data, isTextFrame: false)
            guard inspection.allowed else {
              throw SecureSessionError(.invalidFrame, "non-encrypted frame after secure.session.v1 Active", closeCode: inspection.closeCode)
            }
            let text = try codec.openText(data)
            guard let complete = unpackFrame(text) else { continue }
            let frame = try Envelope.decode(complete)
            dispatchFrame(frame, byteCount: complete.utf8.count, socket: socket) { _ in }
          @unknown default:
            throw SecureSessionError(.invalidFrame, "unsupported WebSocket message kind after secure.session.v1 Active")
          }
        } catch {
          let closeCode = (error as? SecureSessionError)?.closeCode ?? SecureSessionSpec.closePolicyViolation
          abortSecureSocket(socket: socket, generation: generation, closeCode: closeCode, error: error)
          throw error
        }
        continue
      }
      if negotiatingSecure?.generation == generation {
        do {
          guard case .data(let data) = message, data.count == SecureSessionSpec.flight2ByteCount else {
            throw SecureBridgeError.handshakeFailed("expected Flight 2 binary frame during secure.session.v1 negotiation")
          }
          guard let pending = negotiatingSecure else {
            throw SecureBridgeError.handshakeFailed("secure.session.v1 negotiation state lost")
          }
          let result = try pending.handshake.receiveFlight2(data)
          if result.codec.sessionId == lastSecureSessionID {
            result.codec.close()
            throw SecureBridgeError.sessionIdReused
          }
          try await socket.send(.data(result.flight3))
          guard generation == connectionGeneration, socket === self.socket,
                negotiatingSecure?.generation == generation, !Task.isCancelled else {
            result.codec.close()
            throw ConnectionSupersededError.superseded
          }
          completeSecureNegotiation(generation: generation, codec: result.codec)
        } catch {
          if generation == connectionGeneration {
            failSecureNegotiation(generation: generation, cancelSocket: false)
            noteSocketFailure(error)
            failAllPending(reason: .disconnected(method: "connection"))
            socket.cancel(with: Self.policyViolationClose, reason: nil)
          }
          throw error
        }
        continue
      }
      switch message {
      case .string(let text):
        if let session = aeadSession {
          let outcome: BridgeAeadWireOutcome
          do { outcome = try session.handleWireText(text) }
          catch {
            let aeadError = (error as? BridgeAeadError) ?? BridgeAeadError.handshakeFailed(error.localizedDescription)
            failAead(aeadError, on: socket)
            throw aeadError
          }
          do {
            for outbound in outcome.outboundControl { try await socket.send(.string(outbound)) }
          } catch {
            noteSocketFailure(error)
            aeadFailure = aeadFailure ?? error
            failAllPending(reason: connectionFailure ?? .disconnected(method: "connection"))
            throw error
          }
          if outcome.becameReady, self.socket === socket { aeadConfirmSent = true }
          for inner in outcome.innerTexts {
            guard let complete = unpackFrame(inner) else { continue }
            do { let frame = try Envelope.decode(complete); dispatchFrame(frame, byteCount: complete.utf8.count, socket: socket) { detail in log.write("RECV", detail) } }
            catch { log.write("WARN", "undecodable inner frame: \(error.localizedDescription)") }
          }
        } else {
          guard let complete = unpackFrame(text) else { continue }
          do { let frame = try Envelope.decode(complete); dispatchFrame(frame, byteCount: complete.utf8.count, socket: socket) { detail in log.write("RECV", detail) } }
          catch { log.write("WARN", "undecodable frame: \(error.localizedDescription)") }
        }
      case .data(let compressed):
        if aeadSession != nil {
          let error = BridgeAeadError.frameInvalid("AEAD frame binary message is not allowed on a sealed connection")
          failAead(error, on: socket)
          throw error
        }
        do {
          let inflated = try Envelope.inflate(compressed)
          guard let complete = unpackFrame(inflated) else { continue }
          let frame = try Envelope.decode(complete)
          dispatchFrame(frame, byteCount: complete.utf8.count, socket: socket) { detail in log.write("RECV", "bytes=\(complete.utf8.count) " + detail) }
        } catch { log.write("WARN", "undecodable frame: \(error.localizedDescription)") }
      @unknown default: log.write("WARN", "undecodable frame: unsupported WebSocket message kind")
      }
    }
  }
  private func abortSecureSocket(socket: any BridgeSocket, generation: UInt64, closeCode: Int, error: any Error) {
    if connectionGeneration == generation {
      activeSocketPairedAuth = false
    }
    clearSecureSessionState()
    noteSocketFailure(error)
    failAllPending(reason: .disconnected(method: "connection"))
    socket.cancel(with: URLSessionWebSocketTask.CloseCode(rawValue: closeCode) ?? .policyViolation, reason: nil)
  }
  private func noteSocketFailure(_ error: any Error) { if socketFailure == nil { socketFailure = error } }
  private func waitForAeadReady(session: BridgeAeadSession, socket: any BridgeSocket) async throws {
    let startedAt = MonotonicClock.now()
    while true {
      if let aeadFailure { throw aeadFailure }
      if session.ready, aeadConfirmSent, self.socket === socket { return }
      if MonotonicClock.seconds(since: startedAt) >= 10 {
        let error = BridgeAeadError.timedOut
        aeadFailure = error
        connectionFailure = error.requestFailure
        socketFailure = error
        socket.cancel(with: .policyViolation, reason: nil)
        throw error
      }
      if stopped || Task.isCancelled || self.socket !== socket {
        throw BridgeRequestFailure.disconnected(method: "aead handshake")
      }
      try? await Task.sleep(for: .milliseconds(25))
    }
  }
  private func sendInnerText(_ text: String, on target: any BridgeSocket) async throws {
    guard self.socket === target else { throw BridgeRequestFailure.disconnected(method: "send") }
    try await sendSealedFrameNow(text, on: target)
  }
  // One complete inner JSON frame (either original text or one pkt piece) sealed and numbered now.
  private func sendSealedFrameNow(_ text: String, on target: any BridgeSocket) async throws {
    guard self.socket === target else { throw BridgeRequestFailure.disconnected(method: "send") }
    if let aeadSession {
      guard aeadSession.ready else { throw BridgeAeadError.handshakeFailed("inner send before AEAD ready") }
      let sealed = try aeadSession.sealInner(text)
      if let bond {
        do { try bond.send(sealed) }
        catch {
          log.write("WARN", "bond send failed: \(bond.lastFailureReason ?? Self.describe(error))")
          bondFailureNanos = MonotonicClock.now()
          bond.stop(); target.cancel(with: .goingAway, reason: nil); throw error
        }
      } else {
        plainAeadSendInFlight += 1
        defer {
          plainAeadSendInFlight -= 1
          if plainAeadSendInFlight == 0 {
            let waiters = plainAeadSendDrainWaiters
            plainAeadSendDrainWaiters.removeAll()
            for waiter in waiters { waiter.resume() }
          }
        }
        try await target.send(.string(sealed))
      }
      return
    }
    try await target.send(.string(text))
  }
  private func isUplinkScheduleActive(for generation: UInt64) -> Bool {
    configuration.standalone != nil && !configurationBindingBlocked
      && generation == connectionGeneration
      && aeadSession?.ready == true
      && clientHelloCapabilities.contains(ProtocolV1.framePacketCapability)
      && clientHelloCapabilities.contains(ProtocolV1.relayScheduleCapability)
      && declaredCapabilities.contains(ProtocolV1.framePacketCapability)
      && declaredCapabilities.contains(ProtocolV1.relayScheduleCapability)
  }
  private func sendScheduledText(
    _ text: String, method: String, payload: JSONValue,
    socket expected: any BridgeSocket, generation: UInt64
  ) async throws {
    guard isUplinkScheduleActive(for: generation), socket === expected else {
      throw BridgeRequestFailure.disconnected(method: method)
    }
    let ticketID = UUID()
    do {
      try uplinkScheduler.enqueue(
        ticketID: ticketID, text: text, method: method, payload: payload,
        isBusinessWrite: Self.isBusinessWrite(method))
    } catch {
      throw BridgeRequestFailure.notConnected
    }
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
      uplinkContinuations[ticketID] = continuation
      if activeUplinkPumpID == nil {
        let runID = UUID()
        activeUplinkPumpID = runID
        Task { [weak self] in
          await self?.drainScheduledUplink(socket: expected, generation: generation, runID: runID)
        }
      }
    }
  }
  private func drainScheduledUplink(socket expected: any BridgeSocket, generation: UInt64, runID: UUID) async {
    while activeUplinkPumpID == runID, !Task.isCancelled {
      guard generation == connectionGeneration, socket === expected,
            isUplinkScheduleActive(for: generation) else {
        failAllScheduledContinuations(
          BridgeRequestFailure.disconnected(method: "scheduled uplink"), expectedPumpID: runID)
        return
      }
      guard let next = uplinkScheduler.next() else {
        if activeUplinkPumpID == runID { activeUplinkPumpID = nil }
        return
      }
      do {
        try await sendSealedFrameNow(next.text, on: expected)
      } catch {
        failAllScheduledContinuations(error, expectedPumpID: runID)
        expected.cancel(with: .goingAway, reason: nil)
        return
      }
      guard activeUplinkPumpID == runID, generation == connectionGeneration else { return }
      if next.finishedItem, let continuation = uplinkContinuations.removeValue(forKey: next.ticketID) {
        continuation.resume()
      }
    }
  }
  private func failAllScheduledContinuations(_ error: any Error, expectedPumpID: UUID? = nil) {
    if let expectedPumpID, activeUplinkPumpID != expectedPumpID { return }
    activeUplinkPumpID = nil
    uplinkScheduler.reset()
    let held = Array(uplinkContinuations.values)
    uplinkContinuations.removeAll()
    for continuation in held { continuation.resume(throwing: error) }
  }
  private func failAead(_ error: BridgeAeadError, on socket: any BridgeSocket) {
    aeadFailure = error
    connectionFailure = error.requestFailure
    socketFailure = error
    log.write("WARN", "AEAD failed: \(error.errorDescription ?? "error")")
    failAllPending(reason: error.requestFailure)
    socket.cancel(with: .policyViolation, reason: nil)
  }
  private func policyCloseFailure(code: Int?, reason: String?) -> BridgeRequestFailure? {
    guard aeadSession != nil, let reason, !reason.isEmpty else { return nil }
    let codeValue = code ?? (socket?.closeCode == .invalid ? nil : socket?.closeCode.rawValue)
    guard codeValue == 1008 else { return nil }
    let codeName = reason == "aead-required" || reason == "handshake-failed" ? reason : "handshake-failed"
    return .refused(BridgeFailure(code: codeName, message: "WebSocket closed (code 1008): \(reason)"))
  }
  func peerClosed(task: Int, close: WebSocketClose) {
    guard let socket, socket.taskIdentifier == task, !stopped else { return }
    if connectionFailure == nil, let specific = policyCloseFailure(code: close.code, reason: close.reason) {
      connectionFailure = specific; socketFailure = specific; aeadFailure = aeadFailure ?? specific
    }
    noteRelayClose(of: socket, close: close)
    if bond == nil || !primaryCloseAllowsAlternatePath(close.code) {
      failAllPending(reason: connectionFailure ?? .disconnected(method: "connection"))
    }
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
  /// A negotiated host may split or compress one JSON frame before AEAD. Reassemble only
  /// authenticated plaintext here; the original envelope decoder still owns every field.
  private func unpackFrame(_ text: String) -> String? {
    do { return try framePackets.accept(text) }
    catch {
      log.write("WARN", "packet frame rejected: \(error.localizedDescription)")
      return nil
    }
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
    guard socket === self.socket, let text = try? Envelope.pong(ts: ts) else { return }
    do { try await sendProtocolText(text, socket: socket, generation: connectionGeneration) }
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
      clearSecureSessionState()
      socket.cancel(with: .goingAway, reason: nil)
    case .probe:
      let nowNanos = MonotonicClock.now()
      let lastPing = max(lastReceivedAtNanos, lastProbeSentAtNanos)
      if MonotonicClock.seconds(since: lastPing) < Self.livenessProbeInterval.seconds { return }
      lastProbeSentAtNanos = nowNanos
      guard let text = try? Envelope.ping(ts: Date().timeIntervalSince1970 * 1000) else { return }
      let generation = connectionGeneration
      Task { [weak self] in
        guard let self else { return }
        do {
          try await self.sendProtocolText(text, socket: socket, generation: generation)
          self.log.write("SEND", "ping idle=\(Int(idle))s")
        } catch { }
      }
    }
  }
  public func probeOnForeground() async {
    guard currentState.isLive, let socket else { return }
    stopForegroundProbe()
    let sentAt = Self.monotonicSeconds(MonotonicClock.now())
    guard let text = try? Envelope.ping(ts: Date().timeIntervalSince1970 * 1000) else { return }
    do { try await sendProtocolText(text, socket: socket, generation: connectionGeneration) } catch { return }
    // CE-18 (RK-06): re-check socket identity and cancel any concurrent probe started during await.
    guard currentState.isLive, let currentSocket = self.socket, currentSocket === socket else { return }
    stopForegroundProbe(); log.write("SEND", "ping foreground")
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
    clearSecureSessionState()
    socket.cancel(with: .goingAway, reason: nil)
  }

  // MARK: - Plumbing
  private func teardownSocket() {
    stopForegroundProbe(); failAllPending(reason: connectionFailure ?? .disconnected(method: "connection"))
    connectionGeneration &+= 1
    activeSocketPairedAuth = false; activeHostIdentity = nil
    clearSecureSessionState()
    activeWriterGeneration = upgradePolicy.rotateWriter()
    activeReader?.cancel(); activeReader = nil
    if let socket { socket.cancel(with: .goingAway, reason: nil); self.socket = nil }
    aeadSession = nil; aeadConfirmSent = false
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
  private func emit(_ signal: BridgeSignal) {
    if case .linkFailure(let failure) = signal { lastEmittedLinkFailure = failure }
    for continuation in signalsContinuations.values { continuation.yield(signal) }
  }
  private func clearSignals(id: UInt64) {
    // CE-18: terminating one subscriber never touches any other subscriber's stream.
    signalsContinuations.removeValue(forKey: id)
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
  case disconnected, upgradeRejected(status: Int), aeadFailed(String)
  public var errorDescription: String? {
    switch self {
    case .disconnected: "the connection ended"
    case .upgradeRejected(let status): "the origin answered HTTP \(status) instead of a WebSocket upgrade"
    case .aeadFailed(let detail): detail
    }
  }
}
