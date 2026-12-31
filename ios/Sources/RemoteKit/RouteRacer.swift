import Foundation

public struct RouteRaceConfig: Sendable, Equatable {
  public var maxInFlightProbes: Int
  public var maxSameOriginInFlight: Int
  public var staggerMs: Int64
  public var tierGraceMs: Int64
  public var dialBudgetMs: Int64
  public var cooldownMs: Int64
  public var relayFallbackAfterMs: Int64?

  public init(
    maxInFlightProbes: Int = 4,
    maxSameOriginInFlight: Int = 1,
    staggerMs: Int64 = 250,
    tierGraceMs: Int64 = 1_200,
    dialBudgetMs: Int64 = 8_000,
    cooldownMs: Int64 = 15_000,
    relayFallbackAfterMs: Int64? = nil
  ) {
    self.maxInFlightProbes = max(1, maxInFlightProbes)
    self.maxSameOriginInFlight = max(1, maxSameOriginInFlight)
    self.staggerMs = max(0, staggerMs)
    self.tierGraceMs = max(0, tierGraceMs)
    self.dialBudgetMs = max(1, dialBudgetMs)
    self.cooldownMs = max(0, cooldownMs)
    self.relayFallbackAfterMs = relayFallbackAfterMs.map { max(0, $0) }
  }
}

public struct RouteRaceTarget: Sendable, Equatable {
  public let candidate: RouteCandidate
  public var priority: Int
  public var isPreferred: Bool
  public var healthScore: Int?
  public var bundleGeneration: Int64
  public var expiresAtMonotonicMs: Int64?
  public var requiresSecureSession: Bool

  public init(
    candidate: RouteCandidate,
    priority: Int = 0,
    isPreferred: Bool = false,
    healthScore: Int? = nil,
    bundleGeneration: Int64 = 0,
    expiresAtMonotonicMs: Int64? = nil,
    requiresSecureSession: Bool = false
  ) {
    self.candidate = candidate
    self.priority = priority
    self.isPreferred = isPreferred
    self.healthScore = healthScore
    self.bundleGeneration = bundleGeneration
    self.expiresAtMonotonicMs = expiresAtMonotonicMs
    self.requiresSecureSession = requiresSecureSession
  }

  public var candidateId: String { candidate.candidateId }
  public var tier: RouteTier { candidate.tier }
  public var canonicalOrigin: String { candidate.canonicalOriginString }
}

public enum RouteProbeFailureClass: String, Sendable, Equatable, CaseIterable {
  case address
  case credential
  case capability
  case unpairedHello
  case cancelled
}

public struct RouteProbeOutcome: Sendable, Equatable {
  public let probeId: UInt64
  public let networkGeneration: UInt64
  public let catalogEpoch: UInt64
  public let failureClass: RouteProbeFailureClass?
  public let proto: Int
  public let helloOk: Bool
  public let authPaired: Bool
  public let identityMatched: Bool
  public let metadataMatched: Bool
  public let capabilityMatched: Bool
  public let secureSessionRequired: Bool
  public let secureSessionActive: Bool
  public let rttMs: Int64
  public let healthScore: Int?

  public init(
    probeId: UInt64,
    networkGeneration: UInt64,
    catalogEpoch: UInt64,
    failureClass: RouteProbeFailureClass? = nil,
    proto: Int = 1,
    helloOk: Bool = true,
    authPaired: Bool = true,
    identityMatched: Bool = true,
    metadataMatched: Bool = true,
    capabilityMatched: Bool = true,
    secureSessionRequired: Bool = false,
    secureSessionActive: Bool = false,
    rttMs: Int64 = 20,
    healthScore: Int? = nil
  ) {
    self.probeId = probeId
    self.networkGeneration = networkGeneration
    self.catalogEpoch = catalogEpoch
    self.failureClass = failureClass
    self.proto = proto
    self.helloOk = helloOk
    self.authPaired = authPaired
    self.identityMatched = identityMatched
    self.metadataMatched = metadataMatched
    self.capabilityMatched = capabilityMatched
    self.secureSessionRequired = secureSessionRequired
    self.secureSessionActive = secureSessionActive
    self.rttMs = rttMs
    self.healthScore = healthScore
  }

  public var isVerifiedReady: Bool {
    failureClass == nil && proto == 1 && helloOk && authPaired
      && identityMatched && metadataMatched && capabilityMatched
      && (!secureSessionRequired || secureSessionActive)
  }

  public static func ready(
    probeId: UInt64,
    networkGeneration: UInt64,
    catalogEpoch: UInt64,
    rttMs: Int64 = 20,
    secureSessionRequired: Bool = false,
    secureSessionActive: Bool? = nil,
    healthScore: Int? = nil
  ) -> RouteProbeOutcome {
    RouteProbeOutcome(
      probeId: probeId, networkGeneration: networkGeneration, catalogEpoch: catalogEpoch,
      secureSessionRequired: secureSessionRequired,
      secureSessionActive: secureSessionActive ?? secureSessionRequired,
      rttMs: rttMs, healthScore: healthScore
    )
  }

  public static func failure(
    probeId: UInt64,
    networkGeneration: UInt64,
    catalogEpoch: UInt64,
    kind: RouteProbeFailureClass
  ) -> RouteProbeOutcome {
    RouteProbeOutcome(
      probeId: probeId, networkGeneration: networkGeneration, catalogEpoch: catalogEpoch,
      failureClass: kind, helloOk: kind != .credential, authPaired: kind != .credential
    )
  }
}

public struct RouteProbeLaunch: Sendable, Equatable {
  public let probeId: UInt64
  public let target: RouteRaceTarget
  public let networkGeneration: UInt64
  public let catalogEpoch: UInt64

  public init(probeId: UInt64, target: RouteRaceTarget, networkGeneration: UInt64, catalogEpoch: UInt64) {
    self.probeId = probeId
    self.target = target
    self.networkGeneration = networkGeneration
    self.catalogEpoch = catalogEpoch
  }
}

public enum RouteProbeCancelReason: String, Sendable, Equatable {
  case lostRace
  case networkGenerationChanged
  case catalogRefreshed
  case dialBudgetExpired
  case credentialBlocked
  case roundCancelled
}

public enum RouteRaceHaltReason: String, Sendable, Equatable {
  case allCandidatesExhausted
  case noEligibleCandidates
  case credentialFailure
  case unpairedHello
  case cancelled
}

public enum RouteRaceAction: Sendable, Equatable {
  case launch(RouteProbeLaunch)
  case cancelProbe(probeId: UInt64, candidateId: String, reason: RouteProbeCancelReason)
  case commitColdWriter(candidate: RouteCandidate, probeId: UInt64, writerGeneration: UInt64)
  case commitUpgrade(candidate: RouteCandidate, probeId: UInt64, oldWriterGeneration: UInt64, newWriterGeneration: UInt64)
  case revokeActiveWriter(candidateId: String, writerGeneration: UInt64)
  case candidateReady(candidate: RouteCandidate, probeId: UInt64)
  case recordHealthSuccess(candidateId: String, rttMs: Int64, networkGeneration: UInt64, nowMonotonicMs: Int64)
  case recordAddressFailure(candidateId: String, networkGeneration: UInt64, nowMonotonicMs: Int64)
  case recordCredentialFailure(candidateId: String)
  case raceHalted(RouteRaceHaltReason)
}

public enum RouteRaceUpgradeHoldReason: String, Sendable, Equatable {
  case activeUnavailable
  case targetNotReady
  case staleGeneration
  case targetNotPreferred
  case pendingWrites
  case cooldown
}

public enum RouteRaceUpgradeDecision: Sendable, Equatable {
  case upgrade(RouteCandidate)
  case hold(RouteRaceUpgradeHoldReason)
}

public struct RouteProbeCompletion: Sendable, Equatable {
  public let accepted: Bool
  public let isReady: Bool
  public let becameWinner: Bool
  public let actions: [RouteRaceAction]

  public init(accepted: Bool, isReady: Bool, becameWinner: Bool, actions: [RouteRaceAction]) {
    self.accepted = accepted
    self.isReady = isReady
    self.becameWinner = becameWinner
    self.actions = actions
  }
}

private struct RouteInFlightProbe: Sendable, Equatable {
  let probeId: UInt64
  let target: RouteRaceTarget
  let startedAtMs: Int64
  let networkGeneration: UInt64
  let catalogEpoch: UInt64
}

private struct RouteReadyProbe: Sendable, Equatable {
  let probeId: UInt64
  let target: RouteRaceTarget
  let networkGeneration: UInt64
  let catalogEpoch: UInt64
  let rttMs: Int64
}

private struct RouteAttemptKey: Hashable, Sendable {
  let candidateId: String
  let bundleGeneration: Int64
  let networkGeneration: UInt64
}

public struct RouteRacer: Sendable, Equatable {
  public let config: RouteRaceConfig
  public private(set) var networkGeneration: UInt64
  public private(set) var catalogEpoch: UInt64
  public private(set) var activeCandidate: RouteCandidate?
  public private(set) var activeWriterGeneration: UInt64
  public private(set) var cooldownUntilMs: Int64 = 0
  public private(set) var roundActive: Bool = false
  public private(set) var winnerCandidateId: String?

  private var eligibleTargets: [RouteRaceTarget] = []
  private var roundStartedAtMs: Int64 = 0
  private var attempted: Set<RouteAttemptKey> = []
  private var inFlight: [UInt64: RouteInFlightProbe] = [:]
  private var readyPool: [UInt64: RouteReadyProbe] = [:]
  private var tierOpenedAtMs: [RouteTier: Int64] = [:]
  private var tierLastLaunchAtMs: [RouteTier: Int64] = [:]
  private var nextProbeId: UInt64 = 1

  public init(
    config: RouteRaceConfig = RouteRaceConfig(),
    networkGeneration: UInt64 = 1,
    catalogEpoch: UInt64 = 1,
    initialActiveCandidate: RouteCandidate? = nil,
    initialWriterGeneration: UInt64 = 0
  ) {
    self.config = config
    self.networkGeneration = networkGeneration
    self.catalogEpoch = catalogEpoch
    self.activeCandidate = initialActiveCandidate
    self.activeWriterGeneration = initialWriterGeneration
  }

  public var inFlightCount: Int { inFlight.count }
  public var inFlightProbeIds: [UInt64] { inFlight.keys.sorted() }
  public var readyProbeIds: [UInt64] { readyPool.keys.sorted() }
  public var activeTier: RouteTier? { activeCandidate?.tier }

  @discardableResult
  public mutating func start(
    candidates: [RouteRaceTarget],
    networkGeneration: UInt64,
    catalogEpoch: UInt64,
    activeCandidate: RouteCandidate? = nil,
    initialWriterGeneration: UInt64? = nil,
    excludedCandidateIds: Set<String> = [],
    nowMs: Int64
  ) -> [RouteRaceAction] {
    var actions = closeAllTrackedProbes(reason: .roundCancelled)
    self.networkGeneration = networkGeneration
    self.catalogEpoch = catalogEpoch
    self.activeCandidate = activeCandidate
    if let initialWriterGeneration { self.activeWriterGeneration = initialWriterGeneration }
    roundStartedAtMs = nowMs
    attempted = []
    tierOpenedAtMs = [:]
    tierLastLaunchAtMs = [:]
    winnerCandidateId = nil

    let activeId = activeCandidate?.candidateId
    let sorted = candidates.sorted { Self.orderedBefore($0, $1, activeId: activeId) }
    var seenIds = Set<String>()
    var seenOrigins = Set<String>()
    var filtered: [RouteRaceTarget] = []
    for target in sorted {
      guard !excludedCandidateIds.contains(target.candidateId) else { continue }
      if let activeCandidate {
        guard target.tier < activeCandidate.tier, target.candidateId != activeCandidate.candidateId else { continue }
      }
      guard seenIds.insert(target.candidateId).inserted else { continue }
      guard seenOrigins.insert(target.canonicalOrigin).inserted else { continue }
      filtered.append(target)
    }
    eligibleTargets = filtered
    roundActive = !filtered.isEmpty
    guard roundActive else {
      actions.append(.raceHalted(.noEligibleCandidates))
      return actions
    }
    openInitialTier(nowMs: nowMs)
    actions.append(contentsOf: advance(nowMs: nowMs))
    return actions
  }

  @discardableResult
  public mutating func tick(nowMs: Int64) -> [RouteRaceAction] {
    advance(nowMs: nowMs)
  }

  public func nextDeadlineMs(nowMs: Int64) -> Int64? {
    guard roundActive else { return nil }
    var deadlines: [Int64] = inFlight.values.map { $0.startedAtMs + config.dialBudgetMs }
    for tier in directTiersPresent() where tierOpenedAtMs[tier] == nil {
      if let prev = previousDirectTier(before: tier), let opened = tierOpenedAtMs[prev] {
        deadlines.append(opened + config.tierGraceMs)
      }
    }
    if inFlight.count < config.maxInFlightProbes {
      for tier in directTiersPresent() where isTierWindowOpen(tier) {
        if hasUnattemptedCandidate(inTier: tier) {
          let last = tierLastLaunchAtMs[tier]
          let due = last.map { $0 + config.staggerMs } ?? nowMs
          deadlines.append(max(nowMs, due))
        }
      }
      if activeCandidate == nil, let fallbackMs = config.relayFallbackAfterMs,
         eligibleTargets.contains(where: { $0.tier == .relay && !attempted.contains(attemptKey(for: $0)) }) {
        deadlines.append(max(nowMs, roundStartedAtMs + fallbackMs))
      }
    }
    return deadlines.min().map { max(nowMs, $0) }
  }

  public mutating func completeProbe(
    _ outcome: RouteProbeOutcome,
    nowMs: Int64
  ) -> RouteProbeCompletion {
    guard roundActive, let probe = inFlight[outcome.probeId] else {
      return RouteProbeCompletion(accepted: false, isReady: false, becameWinner: false, actions: [])
    }
    guard probe.networkGeneration == networkGeneration,
          outcome.networkGeneration == networkGeneration,
          probe.catalogEpoch == catalogEpoch,
          outcome.catalogEpoch == catalogEpoch else {
      return RouteProbeCompletion(accepted: false, isReady: false, becameWinner: false, actions: [])
    }
    inFlight.removeValue(forKey: outcome.probeId)

    let secureRequired = probe.target.requiresSecureSession || outcome.secureSessionRequired
    let verifiedReady = outcome.isVerifiedReady && (!secureRequired || outcome.secureSessionActive)
    let candidateId = probe.target.candidateId

    if verifiedReady {
      var updatedTarget = probe.target
      if let score = outcome.healthScore { updatedTarget.healthScore = score }
      readyPool[outcome.probeId] = RouteReadyProbe(
        probeId: outcome.probeId, target: updatedTarget,
        networkGeneration: networkGeneration, catalogEpoch: catalogEpoch, rttMs: outcome.rttMs
      )
      var actions: [RouteRaceAction] = [
        .recordHealthSuccess(
          candidateId: candidateId, rttMs: outcome.rttMs,
          networkGeneration: networkGeneration, nowMonotonicMs: nowMs
        )
      ]
      actions.append(contentsOf: advance(nowMs: nowMs))
      if readyPool[outcome.probeId] != nil {
        actions.append(.candidateReady(candidate: updatedTarget.candidate, probeId: outcome.probeId))
      }
      return RouteProbeCompletion(
        accepted: true, isReady: true,
        becameWinner: winnerCandidateId == candidateId, actions: actions
      )
    }

    let failure = outcome.failureClass ?? Self.defaultFailureClass(outcome, secureRequired: secureRequired)
    switch failure {
    case .address:
      var actions: [RouteRaceAction] = [
        .recordAddressFailure(candidateId: candidateId, networkGeneration: networkGeneration, nowMonotonicMs: nowMs)
      ]
      actions.append(contentsOf: advance(nowMs: nowMs))
      return RouteProbeCompletion(accepted: true, isReady: false, becameWinner: false, actions: actions)
    case .capability, .cancelled:
      let actions = advance(nowMs: nowMs)
      return RouteProbeCompletion(accepted: true, isReady: false, becameWinner: false, actions: actions)
    case .credential:
      var actions: [RouteRaceAction] = [.recordCredentialFailure(candidateId: candidateId)]
      actions.append(contentsOf: closeAllTrackedProbes(reason: .credentialBlocked))
      roundActive = false
      actions.append(.raceHalted(.credentialFailure))
      return RouteProbeCompletion(accepted: true, isReady: false, becameWinner: false, actions: actions)
    case .unpairedHello:
      var actions: [RouteRaceAction] = [.recordCredentialFailure(candidateId: candidateId)]
      actions.append(contentsOf: closeAllTrackedProbes(reason: .roundCancelled))
      roundActive = false
      actions.append(.raceHalted(.unpairedHello))
      return RouteProbeCompletion(accepted: true, isReady: false, becameWinner: false, actions: actions)
    }
  }

  public func evaluateUpgrade(
    candidateId: String,
    nowMs: Int64,
    pendingBusinessWrites: Int
  ) -> RouteRaceUpgradeDecision {
    guard let activeCandidate else { return .hold(.activeUnavailable) }
    guard let ready = readyPool.values.first(where: { $0.target.candidateId == candidateId }) else {
      return .hold(.targetNotReady)
    }
    guard ready.networkGeneration == networkGeneration, ready.catalogEpoch == catalogEpoch else {
      return .hold(.staleGeneration)
    }
    guard ready.target.tier < activeCandidate.tier else { return .hold(.targetNotPreferred) }
    guard pendingBusinessWrites == 0 else { return .hold(.pendingWrites) }
    guard nowMs >= cooldownUntilMs else { return .hold(.cooldown) }
    return .upgrade(ready.target.candidate)
  }

  @discardableResult
  public mutating func commitUpgrade(
    candidateId: String,
    nowMs: Int64,
    pendingBusinessWrites: Int
  ) -> [RouteRaceAction] {
    guard case .upgrade(let candidate) = evaluateUpgrade(
      candidateId: candidateId, nowMs: nowMs, pendingBusinessWrites: pendingBusinessWrites
    ), let readyEntry = readyPool.values.first(where: { $0.target.candidateId == candidateId }) else {
      return []
    }
    let oldGeneration = activeWriterGeneration
    let newGeneration = oldGeneration &+ 1
    let winnerProbeId = readyEntry.probeId
    let otherProbes = allTrackedProbes().filter { $0.probeId != winnerProbeId }
    inFlight = [:]
    readyPool = [:]
    activeCandidate = candidate
    activeWriterGeneration = newGeneration
    cooldownUntilMs = nowMs + config.cooldownMs
    winnerCandidateId = candidate.candidateId
    roundActive = false

    var actions: [RouteRaceAction] = [
      .commitUpgrade(
        candidate: candidate, probeId: winnerProbeId,
        oldWriterGeneration: oldGeneration, newWriterGeneration: newGeneration
      )
    ]
    for probe in otherProbes {
      actions.append(.cancelProbe(probeId: probe.probeId, candidateId: probe.candidateId, reason: .lostRace))
    }
    return actions
  }

  @discardableResult
  public mutating func cancelProbe(probeId: UInt64, nowMs: Int64) -> [RouteRaceAction] {
    var removed: RouteInFlightProbe?
    if let p = inFlight.removeValue(forKey: probeId) { removed = p }
    if let r = readyPool.removeValue(forKey: probeId), removed == nil {
      let actions = [RouteRaceAction.cancelProbe(probeId: probeId, candidateId: r.target.candidateId, reason: .roundCancelled)]
      return actions + advance(nowMs: nowMs)
    }
    guard let removed else { return [] }
    return [
      .cancelProbe(probeId: probeId, candidateId: removed.target.candidateId, reason: .roundCancelled)
    ] + advance(nowMs: nowMs)
  }

  @discardableResult
  public mutating func cancelRound() -> [RouteRaceAction] {
    let actions = closeAllTrackedProbes(reason: .roundCancelled)
    guard roundActive else { return actions }
    roundActive = false
    return actions + [.raceHalted(.cancelled)]
  }

  @discardableResult
  public mutating func handleNetworkGenerationChanged(
    newNetworkGeneration: UInt64,
    nowMs: Int64
  ) -> [RouteRaceAction] {
    guard newNetworkGeneration != networkGeneration else { return [] }
    networkGeneration = newNetworkGeneration
    let cancels = closeAllTrackedProbes(reason: .networkGenerationChanged)
    attempted = []
    tierOpenedAtMs = [:]
    tierLastLaunchAtMs = [:]
    roundStartedAtMs = nowMs
    guard roundActive, activeCandidate == nil else {
      roundActive = false
      return cancels
    }
    openInitialTier(nowMs: nowMs)
    return cancels + advance(nowMs: nowMs)
  }

  @discardableResult
  public mutating func handleCatalogEpochChanged(
    newCatalogEpoch: UInt64,
    nowMs: Int64
  ) -> [RouteRaceAction] {
    guard newCatalogEpoch != catalogEpoch else { return [] }
    catalogEpoch = newCatalogEpoch
    var actions = closeAllTrackedProbes(reason: .catalogRefreshed)
    attempted = []
    tierOpenedAtMs = [:]
    tierLastLaunchAtMs = [:]
    roundStartedAtMs = nowMs
    if let activeCandidate {
      actions.append(.revokeActiveWriter(candidateId: activeCandidate.candidateId, writerGeneration: activeWriterGeneration))
      self.activeCandidate = nil
      activeWriterGeneration &+= 1
      roundActive = !eligibleTargets.isEmpty
      winnerCandidateId = nil
    }
    guard roundActive else { return actions }
    openInitialTier(nowMs: nowMs)
    actions.append(contentsOf: advance(nowMs: nowMs))
    return actions
  }

  private mutating func advance(nowMs: Int64) -> [RouteRaceAction] {
    guard roundActive else { return [] }
    var actions: [RouteRaceAction] = []

    for (probeId, ready) in readyPool where ready.networkGeneration != networkGeneration || ready.catalogEpoch != catalogEpoch {
      readyPool.removeValue(forKey: probeId)
      actions.append(.cancelProbe(probeId: probeId, candidateId: ready.target.candidateId, reason: .networkGenerationChanged))
    }

    let timedOut = inFlight.values.filter { nowMs - $0.startedAtMs >= config.dialBudgetMs }.sorted { $0.probeId < $1.probeId }
    for probe in timedOut {
      inFlight.removeValue(forKey: probe.probeId)
      actions.append(.cancelProbe(probeId: probe.probeId, candidateId: probe.target.candidateId, reason: .dialBudgetExpired))
      actions.append(.recordAddressFailure(candidateId: probe.target.candidateId, networkGeneration: networkGeneration, nowMonotonicMs: nowMs))
    }

    actions.append(contentsOf: attemptColdWinnerCommit(nowMs: nowMs))
    guard roundActive else { return actions }

    openEligibleTierWindows(nowMs: nowMs)

    let ordered = eligibleTargets
    for target in ordered {
      guard isTierWindowOpen(target.tier) else { continue }
      let key = attemptKey(for: target)
      if let expiry = target.expiresAtMonotonicMs, nowMs >= expiry {
        attempted.insert(key)
        continue
      }
      guard !attempted.contains(key) else { continue }
      if target.tier == .relay, !readyForRelayLaunch(nowMs: nowMs) { continue }
      guard inFlight.count < config.maxInFlightProbes else { continue }
      let sameOrigin = inFlight.values.filter { $0.target.canonicalOrigin == target.canonicalOrigin }.count
      guard sameOrigin < config.maxSameOriginInFlight else { continue }
      if let last = tierLastLaunchAtMs[target.tier], nowMs - last < config.staggerMs { continue }

      let probeId = nextProbeId
      nextProbeId &+= 1
      attempted.insert(key)
      inFlight[probeId] = RouteInFlightProbe(
        probeId: probeId, target: target, startedAtMs: nowMs,
        networkGeneration: networkGeneration, catalogEpoch: catalogEpoch
      )
      tierLastLaunchAtMs[target.tier] = nowMs
      actions.append(.launch(RouteProbeLaunch(
        probeId: probeId, target: target,
        networkGeneration: networkGeneration, catalogEpoch: catalogEpoch
      )))
    }

    if inFlight.isEmpty, readyPool.isEmpty, !hasAnyUnattemptedTarget() {
      roundActive = false
      actions.append(.raceHalted(.allCandidatesExhausted))
    }
    return actions
  }

  private mutating func attemptColdWinnerCommit(nowMs: Int64) -> [RouteRaceAction] {
    guard activeCandidate == nil, !readyPool.isEmpty else { return [] }
    let activeId = activeCandidate?.candidateId
    let readyCandidates = readyPool.values.filter {
      $0.networkGeneration == networkGeneration && $0.catalogEpoch == catalogEpoch
    }.sorted { Self.orderedBefore($0.target, $1.target, activeId: activeId) }
    guard let best = readyCandidates.first else { return [] }

    for higher in orderedDirectTiers(below: best.target.tier) {
      if isTierExhausted(higher) { continue }
      let grace = (best.target.tier == .relay ? config.relayFallbackAfterMs : nil) ?? config.tierGraceMs
      guard let opened = tierOpenedAtMs[higher], nowMs - opened >= grace else { return [] }
    }

    let newGeneration = activeWriterGeneration &+ 1
    activeCandidate = best.target.candidate
    activeWriterGeneration = newGeneration
    cooldownUntilMs = nowMs + config.cooldownMs
    winnerCandidateId = best.target.candidate.candidateId
    roundActive = false
    var actions: [RouteRaceAction] = [
      .commitColdWriter(candidate: best.target.candidate, probeId: best.probeId, writerGeneration: newGeneration)
    ]
    let losers = allTrackedProbes().filter { $0.probeId != best.probeId }
    inFlight = [:]
    readyPool = [:]
    for probe in losers {
      actions.append(.cancelProbe(probeId: probe.probeId, candidateId: probe.candidateId, reason: .lostRace))
    }
    return actions
  }

  private mutating func openInitialTier(nowMs: Int64) {
    if let first = directTiersPresent().first {
      tierOpenedAtMs[first] = nowMs
    }
  }

  private mutating func openEligibleTierWindows(nowMs: Int64) {
    for tier in directTiersPresent() where tierOpenedAtMs[tier] == nil {
      guard let prev = previousDirectTier(before: tier), let prevOpened = tierOpenedAtMs[prev] else { continue }
      if nowMs - prevOpened >= config.tierGraceMs || directTiersBefore(tier).allSatisfy({ isTierExhausted($0) }) {
        tierOpenedAtMs[tier] = nowMs
      }
    }
  }

  private func isTierWindowOpen(_ tier: RouteTier) -> Bool {
    tier == .relay || tierOpenedAtMs[tier] != nil
  }

  private func isTierExhausted(_ tier: RouteTier) -> Bool {
    if inFlight.values.contains(where: { $0.target.tier == tier }) { return false }
    if readyPool.values.contains(where: { $0.target.tier == tier }) { return false }
    let targetsInTier = eligibleTargets.filter { $0.tier == tier }
    return targetsInTier.allSatisfy { attempted.contains(attemptKey(for: $0)) }
  }

  private func readyForRelayLaunch(nowMs: Int64) -> Bool {
    guard activeCandidate == nil else { return false }
    if let fallbackMs = config.relayFallbackAfterMs, nowMs - roundStartedAtMs >= fallbackMs {
      return true
    }
    if inFlight.values.contains(where: { $0.target.tier != .relay }) { return false }
    if readyPool.values.contains(where: { $0.target.tier != .relay }) { return false }
    let directTargets = eligibleTargets.filter { $0.tier != .relay }
    return directTargets.allSatisfy { attempted.contains(attemptKey(for: $0)) }
  }

  private func directTiersPresent() -> [RouteTier] {
    Array(Set(eligibleTargets.filter { $0.tier != .relay }.map(\.tier))).sorted()
  }

  private func directTiersBefore(_ tier: RouteTier) -> [RouteTier] {
    directTiersPresent().filter { $0 < tier }
  }

  private func previousDirectTier(before tier: RouteTier) -> RouteTier? {
    directTiersBefore(tier).last
  }

  private func orderedDirectTiers(below tier: RouteTier) -> [RouteTier] {
    directTiersBefore(tier)
  }

  private func hasUnattemptedCandidate(inTier tier: RouteTier) -> Bool {
    eligibleTargets.contains { $0.tier == tier && !attempted.contains(attemptKey(for: $0)) }
  }

  private func hasAnyUnattemptedTarget() -> Bool {
    eligibleTargets.contains { !attempted.contains(attemptKey(for: $0)) }
  }

  private func attemptKey(for target: RouteRaceTarget) -> RouteAttemptKey {
    RouteAttemptKey(
      candidateId: target.candidateId, bundleGeneration: target.bundleGeneration,
      networkGeneration: networkGeneration
    )
  }

  private func allTrackedProbes() -> [(probeId: UInt64, candidateId: String)] {
    let a = inFlight.values.map { (probeId: $0.probeId, candidateId: $0.target.candidateId) }
    let b = readyPool.values.map { (probeId: $0.probeId, candidateId: $0.target.candidateId) }
    return (a + b).sorted { $0.probeId < $1.probeId }
  }

  private mutating func closeAllTrackedProbes(reason: RouteProbeCancelReason) -> [RouteRaceAction] {
    let tracked = allTrackedProbes()
    inFlight = [:]
    readyPool = [:]
    return tracked.map {
      .cancelProbe(probeId: $0.probeId, candidateId: $0.candidateId, reason: reason)
    }
  }

  private static func orderedBefore(_ a: RouteRaceTarget, _ b: RouteRaceTarget, activeId: String?) -> Bool {
    if a.tier != b.tier { return a.tier < b.tier }
    if a.priority != b.priority { return a.priority < b.priority }
    let aPref = (a.isPreferred || a.candidateId == activeId) ? 0 : 1
    let bPref = (b.isPreferred || b.candidateId == activeId) ? 0 : 1
    if aPref != bPref { return aPref < bPref }
    switch (a.healthScore, b.healthScore) {
    case let (lhs?, rhs?) where lhs != rhs: return lhs > rhs
    case (nil, _?): return false
    case (_?, nil): return true
    default: break
    }
    return a.candidateId < b.candidateId
  }

  private static func defaultFailureClass(
    _ outcome: RouteProbeOutcome,
    secureRequired: Bool
  ) -> RouteProbeFailureClass {
    if outcome.proto != 1 || !outcome.capabilityMatched { return .capability }
    if !outcome.helloOk || !outcome.authPaired {
      return outcome.helloOk ? .unpairedHello : .credential
    }
    if secureRequired && !outcome.secureSessionActive { return .capability }
    return .address
  }
}
