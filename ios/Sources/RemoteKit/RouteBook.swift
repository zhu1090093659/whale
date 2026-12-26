import Foundation

public struct RecentSuccessKey: Sendable, Hashable, Equatable {
  public let hostKey: String
  public let networkContextKey: String
  public let canonicalOrigin: String

  public init(hostKey: String, networkContextKey: String, canonicalOrigin: String) {
    self.hostKey = hostKey
    self.networkContextKey = networkContextKey
    self.canonicalOrigin = canonicalOrigin
  }
}

public struct RecentSuccessEntry: Sendable, Equatable {
  public let key: RecentSuccessKey
  public let candidate: RouteCandidate
  public let lastSuccessAtMs: Int64
  public let lastRttMs: Int64
  public let hostIdentity: String?

  public init(
    key: RecentSuccessKey,
    candidate: RouteCandidate,
    lastSuccessAtMs: Int64,
    lastRttMs: Int64,
    hostIdentity: String?
  ) {
    self.key = key
    self.candidate = candidate
    self.lastSuccessAtMs = lastSuccessAtMs
    self.lastRttMs = lastRttMs
    self.hostIdentity = hostIdentity
  }

  public var candidateId: String { candidate.candidateId }
  public var tier: RouteTier { candidate.tier }
}

public struct RouteSuccessEvidence: Sendable, Equatable {
  public let helloOk: Bool
  public let authPaired: Bool
  public let identityMatched: Bool
  public let secureSessionRequired: Bool
  public let secureSessionActive: Bool

  public init(
    helloOk: Bool,
    authPaired: Bool,
    identityMatched: Bool = true,
    secureSessionRequired: Bool = false,
    secureSessionActive: Bool = false
  ) {
    self.helloOk = helloOk
    self.authPaired = authPaired
    self.identityMatched = identityMatched
    self.secureSessionRequired = secureSessionRequired
    self.secureSessionActive = secureSessionActive
  }

  public static let pairedLegacy = RouteSuccessEvidence(helloOk: true, authPaired: true)

  public var isVerifiedPairedSuccess: Bool {
    helloOk && authPaired && identityMatched && (!secureSessionRequired || secureSessionActive)
  }
}

public struct CandidateHealth: Sendable, Equatable {
  public let candidateId: String
  public var consecutiveAddressFailures: Int
  public var rttEwmaMs: Double?
  public var lastSuccessMonotonicMs: Int64?
  public var backoffUntilMs: Int64
  public var lastFailureNetworkGeneration: UInt64
  public var probeNetworkGeneration: UInt64?

  public init(
    candidateId: String,
    consecutiveAddressFailures: Int = 0,
    rttEwmaMs: Double? = nil,
    lastSuccessMonotonicMs: Int64? = nil,
    backoffUntilMs: Int64 = 0,
    lastFailureNetworkGeneration: UInt64 = 1,
    probeNetworkGeneration: UInt64? = nil
  ) {
    self.candidateId = candidateId
    self.consecutiveAddressFailures = consecutiveAddressFailures
    self.rttEwmaMs = rttEwmaMs
    self.lastSuccessMonotonicMs = lastSuccessMonotonicMs
    self.backoffUntilMs = backoffUntilMs
    self.lastFailureNetworkGeneration = lastFailureNetworkGeneration
    self.probeNetworkGeneration = probeNetworkGeneration
  }
}

public final class RouteBook: @unchecked Sendable {
  public static let recentSuccessTTLMs: Int64 = 24 * 60 * 60 * 1_000
  public static let recentSuccessMaxPerHost = 64
  public static let recentSuccessMaxActive = 8
  public static let recentSuccessFailureThreshold = 3
  public static let healthHysteresisMargin = 50

  private let lock = NSLock()
  private let backoffBaseMs: Int64
  private let backoffMaxMs: Int64
  private let jitter: @Sendable (Int64) -> Int64
  private var recent: [RecentSuccessKey: RecentSuccessEntry] = [:]
  private var health: [String: CandidateHealth] = [:]
  private var credentialFailures: Set<String> = []
  private var storedNetworkGeneration: UInt64 = 1

  public init(
    backoffBaseMs: Int64 = 1_000,
    backoffMaxMs: Int64 = 30_000,
    jitter: @escaping @Sendable (Int64) -> Int64 = { base in
      Int64((Double(base) * Double.random(in: 0.8...1.2)).rounded())
    }
  ) {
    self.backoffBaseMs = max(1, backoffBaseMs)
    self.backoffMaxMs = max(1, backoffMaxMs)
    self.jitter = jitter
  }

  public var currentNetworkGeneration: UInt64 {
    lock.withLock { storedNetworkGeneration }
  }

  @discardableResult
  public func recordSuccess(
    candidate: RouteCandidate,
    hostKey: String,
    networkContextKey: String,
    rttMs: Int64,
    evidence: RouteSuccessEvidence,
    networkGeneration: UInt64,
    nowMs: Int64,
    nowMonotonicMs: Int64? = nil
  ) -> Bool {
    guard evidence.isVerifiedPairedSuccess, rttMs >= 0,
          candidate.tier != .relay, !hostKey.isEmpty, !networkContextKey.isEmpty,
          let canonicalOrigin = Self.canonicalOriginKey(candidate) else { return false }
    return lock.withLock {
      pruneRecentLocked(nowMs: nowMs)
      let key = RecentSuccessKey(
        hostKey: hostKey, networkContextKey: networkContextKey, canonicalOrigin: canonicalOrigin
      )
      recent[key] = RecentSuccessEntry(
        key: key,
        candidate: candidate,
        lastSuccessAtMs: nowMs,
        lastRttMs: rttMs,
        hostIdentity: candidate.expectedHostIdentity
      )
      enforcePerHostLimitLocked(hostKey: hostKey)
      var h = health[candidate.candidateId] ?? CandidateHealth(candidateId: candidate.candidateId)
      h.consecutiveAddressFailures = 0
      h.rttEwmaMs = Self.updateEwma(old: h.rttEwmaMs, sample: Double(rttMs))
      h.lastSuccessMonotonicMs = nowMonotonicMs ?? nowMs
      h.backoffUntilMs = 0
      h.lastFailureNetworkGeneration = networkGeneration
      h.probeNetworkGeneration = networkGeneration
      health[candidate.candidateId] = h
      return true
    }
  }

  public func recentSuccessEntries(
    hostKey: String,
    networkContextKey: String,
    networkGeneration: UInt64,
    nowMs: Int64,
    nowMonotonicMs: Int64? = nil
  ) -> [RecentSuccessEntry] {
    lock.withLock { () -> [RecentSuccessEntry] in
      pruneRecentLocked(nowMs: nowMs)
      let mono = nowMonotonicMs ?? nowMs
      let matching = recent.values.filter { entry in
        guard entry.key.hostKey == hostKey, entry.key.networkContextKey == networkContextKey else { return false }
        guard let h = health[entry.candidateId] else { return true }
        let failures = h.lastFailureNetworkGeneration == networkGeneration ? h.consecutiveAddressFailures : 0
        return failures < Self.recentSuccessFailureThreshold && h.backoffUntilMs <= nowMs
      }
      return matching.sorted { lhs, rhs in
        if lhs.tier != rhs.tier { return lhs.tier < rhs.tier }
        let ls = healthScoreLocked(
          candidateId: lhs.candidateId, nowMonotonicMs: mono,
          activeCandidateId: nil, activeHeartbeatHealthy: false
        )
        let rs = healthScoreLocked(
          candidateId: rhs.candidateId, nowMonotonicMs: mono,
          activeCandidateId: nil, activeHeartbeatHealthy: false
        )
        if ls != rs { return ls > rs }
        if lhs.lastSuccessAtMs != rhs.lastSuccessAtMs { return lhs.lastSuccessAtMs > rhs.lastSuccessAtMs }
        return lhs.candidateId < rhs.candidateId
      }.prefix(Self.recentSuccessMaxActive).map { $0 }
    }
  }

  public func recentSuccessCandidates(
    hostKey: String,
    networkContextKey: String,
    networkGeneration: UInt64,
    nowMs: Int64,
    nowMonotonicMs: Int64? = nil
  ) -> [RouteCandidate] {
    recentSuccessEntries(
      hostKey: hostKey, networkContextKey: networkContextKey,
      networkGeneration: networkGeneration, nowMs: nowMs, nowMonotonicMs: nowMonotonicMs
    ).map(\.candidate)
  }

  public func allRecentSuccessEntries(hostKey: String? = nil, nowMs: Int64) -> [RecentSuccessEntry] {
    lock.withLock { () -> [RecentSuccessEntry] in
      pruneRecentLocked(nowMs: nowMs)
      return recent.values
        .filter { hostKey == nil || $0.key.hostKey == hostKey }
        .sorted {
          if $0.lastSuccessAtMs != $1.lastSuccessAtMs { return $0.lastSuccessAtMs > $1.lastSuccessAtMs }
          return $0.key.canonicalOrigin < $1.key.canonicalOrigin
        }
    }
  }

  public func mergeCandidates(
    structured: [RouteCandidate],
    discovered: [RouteCandidate],
    includeRecentSuccess: Bool = true,
    hostKey: String? = nil,
    networkContextKey: String? = nil,
    networkGeneration: UInt64 = 1,
    nowMs: Int64 = 0
  ) -> [RouteCandidate] {
    let recentCandidates: [RouteCandidate]
    if includeRecentSuccess, let hostKey, let networkContextKey {
      recentCandidates = recentSuccessCandidates(
        hostKey: hostKey, networkContextKey: networkContextKey,
        networkGeneration: networkGeneration, nowMs: nowMs
      )
    } else {
      recentCandidates = []
    }
    var seenOrigins = Set<String>()
    var seenIDs = Set<String>()
    var merged: [RouteCandidate] = []
    for candidate in structured + discovered + recentCandidates {
      let key = Self.canonicalOriginKey(candidate) ?? candidate.origin.absoluteString
      guard !seenOrigins.contains(key), !seenIDs.contains(candidate.candidateId) else { continue }
      seenOrigins.insert(key)
      seenIDs.insert(candidate.candidateId)
      merged.append(candidate)
    }
    return merged
  }

  public func recordRttSample(candidateId: String, rttMs: Int64) {
    guard rttMs >= 0 else { return }
    lock.withLock {
      var h = health[candidateId] ?? CandidateHealth(candidateId: candidateId)
      h.rttEwmaMs = Self.updateEwma(old: h.rttEwmaMs, sample: Double(rttMs))
      health[candidateId] = h
    }
  }

  public func recordProbeSuccess(
    candidateId: String,
    rttMs: Int64,
    networkGeneration: UInt64,
    nowMonotonicMs: Int64
  ) {
    guard rttMs >= 0 else { return }
    lock.withLock {
      var h = health[candidateId] ?? CandidateHealth(candidateId: candidateId)
      h.consecutiveAddressFailures = 0
      h.rttEwmaMs = Self.updateEwma(old: h.rttEwmaMs, sample: Double(rttMs))
      h.lastSuccessMonotonicMs = nowMonotonicMs
      h.backoffUntilMs = 0
      h.lastFailureNetworkGeneration = networkGeneration
      h.probeNetworkGeneration = networkGeneration
      health[candidateId] = h
    }
  }

  @discardableResult
  public func recordAddressFailure(
    candidateId: String,
    networkGeneration: UInt64,
    nowMs: Int64
  ) -> Int64 {
    lock.withLock {
      var h = health[candidateId] ?? CandidateHealth(candidateId: candidateId)
      let previous = h.lastFailureNetworkGeneration == networkGeneration ? h.consecutiveAddressFailures : 0
      let failures = previous + 1
      let shift = min(max(failures - 1, 0), 20)
      let rawDelay = min(backoffMaxMs, backoffBaseMs * (Int64(1) << shift))
      let jittered = max(0, jitter(rawDelay))
      let until = nowMs + jittered
      h.consecutiveAddressFailures = failures
      h.backoffUntilMs = until
      h.lastFailureNetworkGeneration = networkGeneration
      health[candidateId] = h
      return until
    }
  }

  public func recordCredentialFailure(candidateId: String) {
    lock.withLock { credentialFailures.insert(candidateId) }
  }

  public func clearCredentialFailure(candidateId: String) {
    lock.withLock { credentialFailures.remove(candidateId) }
  }

  public func credentialFailedIds() -> Set<String> {
    lock.withLock { credentialFailures }
  }

  public func isCredentialFailed(_ candidateId: String) -> Bool {
    lock.withLock { credentialFailures.contains(candidateId) }
  }

  public func onNetworkGenerationChanged(
    newNetworkGeneration: UInt64,
    activeCandidateId: String? = nil
  ) {
    lock.withLock {
      storedNetworkGeneration = newNetworkGeneration
      for (id, var h) in health where id != activeCandidateId {
        h.consecutiveAddressFailures = 0
        h.backoffUntilMs = 0
        h.lastFailureNetworkGeneration = newNetworkGeneration
        health[id] = h
      }
    }
  }

  public func wasProbedOnNetwork(candidateId: String, networkGeneration: UInt64) -> Bool {
    lock.withLock {
      guard let h = health[candidateId] else { return false }
      return h.probeNetworkGeneration == networkGeneration && h.lastSuccessMonotonicMs != nil
    }
  }

  public func healthOf(candidateId: String) -> CandidateHealth? {
    lock.withLock { health[candidateId] }
  }

  public func healthScore(
    candidateId: String,
    nowMonotonicMs: Int64,
    activeCandidateId: String? = nil,
    activeHeartbeatHealthy: Bool = false
  ) -> Int {
    lock.withLock {
      healthScoreLocked(
        candidateId: candidateId, nowMonotonicMs: nowMonotonicMs,
        activeCandidateId: activeCandidateId, activeHeartbeatHealthy: activeHeartbeatHealthy
      )
    }
  }

  public func isBackoffActive(candidateId: String, nowMs: Int64) -> Bool {
    lock.withLock {
      (health[candidateId]?.backoffUntilMs ?? 0) > nowMs
    }
  }

  public func backoffUntilMap(nowMs: Int64) -> [String: Int64] {
    lock.withLock {
      health.compactMapValues { $0.backoffUntilMs > nowMs ? $0.backoffUntilMs : nil }
    }
  }

  public static func updateEwma(old: Double?, sample: Double) -> Double {
    guard let old else { return sample }
    return 0.8 * old + 0.2 * sample
  }

  public static func computeHealthScore(
    rttEwmaMs: Double?,
    consecutiveAddressFailures: Int,
    lastSuccessAgeMs: Int64?,
    isActiveAndHealthy: Bool
  ) -> Int {
    let rttScore: Int
    if let rttEwmaMs {
      if rttEwmaMs <= 50 {
        rttScore = 400
      } else if rttEwmaMs <= 400 {
        rttScore = Int((400.0 - 300.0 * (rttEwmaMs - 50.0) / 350.0).rounded())
      } else {
        rttScore = 0
      }
    } else {
      rttScore = 0
    }
    let f = max(0, consecutiveAddressFailures)
    let failureRatio = min(1.0, Double(f) / 3.0)
    let stabilityScore = Int((300.0 * max(0.0, 1.0 - failureRatio)).rounded())
    let freshnessScore: Int
    if let age = lastSuccessAgeMs {
      let clamped = max(0, age)
      if clamped <= 30_000 {
        freshnessScore = 200
      } else if clamped < 120_000 {
        freshnessScore = Int((200.0 * Double(120_000 - clamped) / 90_000.0).rounded())
      } else {
        freshnessScore = 0
      }
    } else {
      freshnessScore = 0
    }
    return rttScore + stabilityScore + freshnessScore + (isActiveAndHealthy ? 100 : 0)
  }

  public static func shouldPreferChallengerWithinSameTier(
    challengerScore: Int,
    activeScore: Int,
    activeHeartbeatHealthy: Bool
  ) -> Bool {
    !activeHeartbeatHealthy || challengerScore >= activeScore + healthHysteresisMargin
  }

  private func healthScoreLocked(
    candidateId: String,
    nowMonotonicMs: Int64,
    activeCandidateId: String?,
    activeHeartbeatHealthy: Bool
  ) -> Int {
    guard let h = health[candidateId] else {
      return Self.computeHealthScore(
        rttEwmaMs: nil, consecutiveAddressFailures: 0,
        lastSuccessAgeMs: nil, isActiveAndHealthy: false
      )
    }
    let age = h.lastSuccessMonotonicMs.map { max(0, nowMonotonicMs - $0) }
    return Self.computeHealthScore(
      rttEwmaMs: h.rttEwmaMs,
      consecutiveAddressFailures: h.consecutiveAddressFailures,
      lastSuccessAgeMs: age,
      isActiveAndHealthy: candidateId == activeCandidateId && activeHeartbeatHealthy
    )
  }

  private func pruneRecentLocked(nowMs: Int64) {
    recent = recent.filter { nowMs - $0.value.lastSuccessAtMs < Self.recentSuccessTTLMs }
  }

  private func enforcePerHostLimitLocked(hostKey: String) {
    let hostEntries = recent.values.filter { $0.key.hostKey == hostKey }.sorted {
      if $0.lastSuccessAtMs != $1.lastSuccessAtMs { return $0.lastSuccessAtMs > $1.lastSuccessAtMs }
      if $0.key.networkContextKey != $1.key.networkContextKey {
        return $0.key.networkContextKey < $1.key.networkContextKey
      }
      return $0.key.canonicalOrigin < $1.key.canonicalOrigin
    }
    guard hostEntries.count > Self.recentSuccessMaxPerHost else { return }
    for stale in hostEntries.dropFirst(Self.recentSuccessMaxPerHost) {
      recent.removeValue(forKey: stale.key)
    }
  }

  private static func canonicalOriginKey(_ candidate: RouteCandidate) -> String? {
    let url = candidate.origin
    guard let scheme = url.scheme?.lowercased(), scheme == "ws" || scheme == "wss",
          url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
          url.path.isEmpty || url.path == "/",
          let host = url.host, !host.isEmpty else { return nil }
    if let port = url.port, !(1...65535).contains(port) { return nil }
    return candidate.canonicalOriginString
  }
}
