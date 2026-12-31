import CryptoKit
import Foundation
import Testing
@testable import RemoteKit

private func makeCandidate(
  _ id: String,
  _ origin: String,
  tier: RouteTier,
  hostIdentity: String? = nil
) -> RouteCandidate {
  RouteCandidate(
    candidateId: id,
    origin: URL(string: origin)!,
    tier: tier,
    role: tier == .relay ? .relay : .lan,
    expectedHostIdentity: hostIdentity
  )
}

private func launchActions(_ actions: [RouteRaceAction]) -> [RouteProbeLaunch] {
  actions.compactMap { action -> RouteProbeLaunch? in
    if case .launch(let launch) = action { return launch }
    return nil
  }
}

private func cancelActions(_ actions: [RouteRaceAction]) -> [(probeId: UInt64, reason: RouteProbeCancelReason)] {
  actions.compactMap { action -> (probeId: UInt64, reason: RouteProbeCancelReason)? in
    if case .cancelProbe(let id, _, let reason) = action { return (id, reason) }
    return nil
  }
}

private func applyHealthActions(_ actions: [RouteRaceAction], to book: RouteBook) {
  for action in actions {
    switch action {
    case .recordHealthSuccess(let id, let rtt, let gen, let mono):
      book.recordProbeSuccess(candidateId: id, rttMs: rtt, networkGeneration: gen, nowMonotonicMs: mono)
    case .recordAddressFailure(let id, let gen, let mono):
      book.recordAddressFailure(candidateId: id, networkGeneration: gen, nowMs: mono)
    case .recordCredentialFailure(let id):
      book.recordCredentialFailure(candidateId: id)
    default:
      break
    }
  }
}

struct RouteBookTests {
  private let ctxA = "network-context-a"
  private let ctxB = "network-context-b"

  @Test("recent-success requires verified paired success and matches exact networkContextKey")
  func recentSuccessScopeAndEvidence() {
    let book = RouteBook(jitter: { $0 })
    let lan = makeCandidate("lan-1", "ws://192.168.31.220:50813", tier: .lan)
    let wan = makeCandidate("wan-1", "wss://direct.example.com:8443", tier: .wanTcp)
    let relay = makeCandidate("relay-1", "wss://0123456789abcdef.dsh-market.com", tier: .relay)

    let insecure = RouteSuccessEvidence(
      helloOk: true, authPaired: true, secureSessionRequired: true, secureSessionActive: false
    )
    #expect(!book.recordSuccess(candidate: lan, hostKey: "hostA", networkContextKey: ctxA, rttMs: 20, evidence: insecure, networkGeneration: 1, nowMs: 1_000))
    #expect(!book.recordSuccess(candidate: lan, hostKey: "hostA", networkContextKey: ctxA, rttMs: 20, evidence: RouteSuccessEvidence(helloOk: true, authPaired: false), networkGeneration: 1, nowMs: 1_000))
    #expect(!book.recordSuccess(candidate: lan, hostKey: "hostA", networkContextKey: ctxA, rttMs: 20, evidence: RouteSuccessEvidence(helloOk: true, authPaired: true, identityMatched: false), networkGeneration: 1, nowMs: 1_000))
    #expect(!book.recordSuccess(candidate: relay, hostKey: "hostA", networkContextKey: ctxA, rttMs: 10, evidence: .pairedLegacy, networkGeneration: 1, nowMs: 1_000))
    #expect(book.allRecentSuccessEntries(hostKey: "hostA", nowMs: 1_500).isEmpty)

    #expect(book.recordSuccess(candidate: lan, hostKey: "hostA", networkContextKey: ctxA, rttMs: 30, evidence: .pairedLegacy, networkGeneration: 1, nowMs: 1_000))
    #expect(book.recordSuccess(candidate: wan, hostKey: "hostA", networkContextKey: ctxA, rttMs: 5, evidence: .pairedLegacy, networkGeneration: 1, nowMs: 2_000))

    let inContext = book.recentSuccessCandidates(hostKey: "hostA", networkContextKey: ctxA, networkGeneration: 1, nowMs: 2_500)
    #expect(inContext.map(\.candidateId) == ["lan-1", "wan-1"])
    #expect(book.recentSuccessCandidates(hostKey: "hostA", networkContextKey: ctxB, networkGeneration: 1, nowMs: 2_500).isEmpty)
    #expect(book.recentSuccessCandidates(hostKey: "hostB", networkContextKey: ctxA, networkGeneration: 1, nowMs: 2_500).isEmpty)
    #expect(book.allRecentSuccessEntries(hostKey: "hostA", nowMs: 2_500).count == 2)

    let structuredLan = makeCandidate("lan-structured", "ws://192.168.31.220:50813", tier: .lan, hostIdentity: "pinned-host")
    let merged = book.mergeCandidates(
      structured: [structuredLan], discovered: [],
      includeRecentSuccess: true, hostKey: "hostA", networkContextKey: ctxA,
      networkGeneration: 1, nowMs: 2_500
    )
    #expect(merged.filter { $0.origin == lan.origin }.count == 1)
    #expect(merged.first(where: { $0.origin == lan.origin })?.expectedHostIdentity == "pinned-host")
  }

  @Test("recent-success enforces 24h TTL, 64 per host retention and 8 active pool cap")
  func recentSuccessCapsAndTTL() {
    let book = RouteBook(jitter: { $0 })
    for i in 0..<70 {
      let c = makeCandidate("cand-\(i)", "ws://192.168.31.\(i + 1):52000", tier: .lan)
      #expect(book.recordSuccess(candidate: c, hostKey: "hostA", networkContextKey: ctxA, rttMs: 20, evidence: .pairedLegacy, networkGeneration: 1, nowMs: 10_000 + Int64(i)))
    }
    #expect(book.allRecentSuccessEntries(hostKey: "hostA", nowMs: 20_000).count == RouteBook.recentSuccessMaxPerHost)
    let active = book.recentSuccessCandidates(hostKey: "hostA", networkContextKey: ctxA, networkGeneration: 1, nowMs: 20_000)
    #expect(active.count == RouteBook.recentSuccessMaxActive)
    #expect(Set(active.map(\.candidateId)) == Set(["cand-69", "cand-68", "cand-67", "cand-66", "cand-65", "cand-64", "cand-63", "cand-62"]))
    let retainedAll = book.allRecentSuccessEntries(hostKey: "hostA", nowMs: 20_000)
    #expect(!retainedAll.contains(where: { $0.candidateId == "cand-0" }))

    let ttlBook = RouteBook(jitter: { $0 })
    let ttlCandidate = makeCandidate("ttl-lan", "ws://192.168.31.230:50813", tier: .lan)
    #expect(ttlBook.recordSuccess(candidate: ttlCandidate, hostKey: "hostT", networkContextKey: ctxA, rttMs: 12, evidence: .pairedLegacy, networkGeneration: 1, nowMs: 1_000))
    #expect(ttlBook.recentSuccessCandidates(hostKey: "hostT", networkContextKey: ctxA, networkGeneration: 1, nowMs: 1_000 + RouteBook.recentSuccessTTLMs - 1).count == 1)
    #expect(ttlBook.recentSuccessCandidates(hostKey: "hostT", networkContextKey: ctxA, networkGeneration: 1, nowMs: 1_000 + RouteBook.recentSuccessTTLMs).isEmpty)
  }

  @Test("three same-generation address failures evict recent-success and network change resets them")
  func recentSuccessFailureThresholdAndReset() {
    let book = RouteBook(jitter: { $0 })
    let lan = makeCandidate("lan-reset", "ws://192.168.31.221:50813", tier: .lan)
    #expect(book.recordSuccess(candidate: lan, hostKey: "hostA", networkContextKey: ctxA, rttMs: 20, evidence: .pairedLegacy, networkGeneration: 1, nowMs: 10_000))
    #expect(book.wasProbedOnNetwork(candidateId: "lan-reset", networkGeneration: 1))

    let first = book.recordAddressFailure(candidateId: "lan-reset", networkGeneration: 1, nowMs: 10_100)
    #expect(first == 11_100)
    book.recordAddressFailure(candidateId: "lan-reset", networkGeneration: 1, nowMs: 10_200)
    book.recordAddressFailure(candidateId: "lan-reset", networkGeneration: 1, nowMs: 10_300)
    #expect(book.recentSuccessCandidates(hostKey: "hostA", networkContextKey: ctxA, networkGeneration: 1, nowMs: 20_000).isEmpty)

    book.recordCredentialFailure(candidateId: "lan-reset")
    book.onNetworkGenerationChanged(newNetworkGeneration: 2)
    #expect(book.healthOf(candidateId: "lan-reset")?.consecutiveAddressFailures == 0)
    #expect(book.recentSuccessCandidates(hostKey: "hostA", networkContextKey: ctxA, networkGeneration: 2, nowMs: 20_000).count == 1)
    #expect(!book.wasProbedOnNetwork(candidateId: "lan-reset", networkGeneration: 2))
    #expect(book.credentialFailedIds() == ["lan-reset"])
    book.clearCredentialFailure(candidateId: "lan-reset")
    #expect(book.credentialFailedIds().isEmpty)
  }

  @Test("health score formula and EWMA match frozen contract")
  func healthScoreFormula() {
    #expect(RouteBook.updateEwma(old: nil, sample: 100) == 100)
    #expect(RouteBook.updateEwma(old: 100, sample: 200) == 120)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: nil, consecutiveAddressFailures: 0, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 300)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: 40, consecutiveAddressFailures: 0, lastSuccessAgeMs: 10_000, isActiveAndHealthy: true) == 1_000)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: 225, consecutiveAddressFailures: 0, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 550)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: 400, consecutiveAddressFailures: 0, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 400)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: 401, consecutiveAddressFailures: 0, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 300)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: nil, consecutiveAddressFailures: 1, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 200)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: nil, consecutiveAddressFailures: 2, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 100)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: nil, consecutiveAddressFailures: 3, lastSuccessAgeMs: nil, isActiveAndHealthy: false) == 0)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: nil, consecutiveAddressFailures: 0, lastSuccessAgeMs: 75_000, isActiveAndHealthy: false) == 400)
    #expect(RouteBook.computeHealthScore(rttEwmaMs: nil, consecutiveAddressFailures: 0, lastSuccessAgeMs: 120_000, isActiveAndHealthy: false) == 300)
    #expect(RouteBook.shouldPreferChallengerWithinSameTier(challengerScore: 549, activeScore: 500, activeHeartbeatHealthy: true) == false)
    #expect(RouteBook.shouldPreferChallengerWithinSameTier(challengerScore: 550, activeScore: 500, activeHeartbeatHealthy: true) == true)
    #expect(RouteBook.shouldPreferChallengerWithinSameTier(challengerScore: 100, activeScore: 900, activeHeartbeatHealthy: false) == true)
  }

  @Test("exponential backoff caps at 30s and network change keeps credential failures")
  func backoffCurveAndNetworkReset() {
    let book = RouteBook(backoffBaseMs: 1_000, backoffMaxMs: 30_000, jitter: { $0 })
    let expectedDelays: [Int64] = [1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000]
    for (index, expected) in expectedDelays.enumerated() {
      let now = 50_000 + Int64(index * 10_000)
      let until = book.recordAddressFailure(candidateId: "peer-1", networkGeneration: 1, nowMs: now)
      #expect(until == now + expected)
      #expect(book.isBackoffActive(candidateId: "peer-1", nowMs: now))
      #expect(!book.isBackoffActive(candidateId: "peer-1", nowMs: until))
    }
    let peerScoreBefore = book.healthScore(candidateId: "peer-1", nowMonotonicMs: 200_000)
    book.recordCredentialFailure(candidateId: "peer-1")
    #expect(book.healthScore(candidateId: "peer-1", nowMonotonicMs: 200_000) == peerScoreBefore)

    let active = book.recordAddressFailure(candidateId: "active-1", networkGeneration: 1, nowMs: 200_000)
    #expect(active == 201_000)
    book.recordAddressFailure(candidateId: "active-1", networkGeneration: 1, nowMs: 200_100)
    book.onNetworkGenerationChanged(newNetworkGeneration: 2, activeCandidateId: "active-1")
    #expect(book.healthOf(candidateId: "peer-1")?.consecutiveAddressFailures == 0)
    #expect(book.healthOf(candidateId: "peer-1")?.backoffUntilMs == 0)
    #expect(book.healthOf(candidateId: "active-1")?.consecutiveAddressFailures == 2)
    #expect(book.credentialFailedIds() == ["peer-1"])
  }
}

struct RouteRacerTests {
  private func lanTargets(_ count: Int) -> [RouteRaceTarget] {
    (0..<count).map { i in
      RouteRaceTarget(candidate: makeCandidate("lan-\(i)", "ws://192.168.31.\(i + 10):51000", tier: .lan))
    }
  }

  @Test("same-tier probes stagger by 250 ms and never exceed 4 in-flight or repeat an attempt")
  func staggerAndInFlightBudget() {
    var racer = RouteRacer()
    #expect(racer.config.staggerMs == 250)
    #expect(racer.config.maxInFlightProbes == 4)
    #expect(racer.config.tierGraceMs >= 1_000 && racer.config.tierGraceMs <= 1_500)

    let targets = lanTargets(7)
    let initial = launchActions(racer.start(candidates: targets, networkGeneration: 1, catalogEpoch: 1, nowMs: 0))
    #expect(initial.map(\.target.candidateId) == ["lan-0"])
    #expect(racer.inFlightCount == 1)
    #expect(racer.nextDeadlineMs(nowMs: 0) == 250)

    #expect(launchActions(racer.tick(nowMs: 249)).isEmpty)
    #expect(launchActions(racer.tick(nowMs: 250)).map(\.target.candidateId) == ["lan-1"])
    #expect(launchActions(racer.tick(nowMs: 500)).map(\.target.candidateId) == ["lan-2"])
    #expect(launchActions(racer.tick(nowMs: 750)).map(\.target.candidateId) == ["lan-3"])
    #expect(racer.inFlightCount == 4)
    #expect(launchActions(racer.tick(nowMs: 1_000)).isEmpty)
    #expect(launchActions(racer.tick(nowMs: 2_000)).isEmpty)
    #expect(racer.inFlightCount == 4)

    let failed = racer.completeProbe(
      .failure(probeId: initial[0].probeId, networkGeneration: 1, catalogEpoch: 1, kind: .address),
      nowMs: 2_100
    )
    let followUp = launchActions(failed.actions)
    #expect(followUp.map(\.target.candidateId) == ["lan-4"])
    #expect(racer.inFlightCount == 4)
  }

  @Test("tier grace gates tier 1 and Relay cold dial only after direct failure or budget timeout")
  func tierGraceAndRelayLastResort() {
    let lan = RouteRaceTarget(candidate: makeCandidate("lan-0", "ws://192.168.31.220:51000", tier: .lan))
    let wan = RouteRaceTarget(candidate: makeCandidate("wan-0", "wss://direct.example.com:8443", tier: .wanTcp))
    let relay = RouteRaceTarget(candidate: makeCandidate("relay-0", "wss://0123456789abcdef.dsh-market.com", tier: .relay))
    var racer = RouteRacer()
    let startActions = racer.start(candidates: [relay, wan, lan], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    #expect(launchActions(startActions).map(\.target.candidateId) == ["lan-0"])
    #expect(launchActions(racer.tick(nowMs: 1_199)).isEmpty)
    #expect(launchActions(racer.tick(nowMs: 1_200)).map(\.target.candidateId) == ["wan-0"])
    #expect(launchActions(racer.tick(nowMs: 3_000)).isEmpty)

    let lanFail = racer.completeProbe(
      .failure(probeId: 1, networkGeneration: 1, catalogEpoch: 1, kind: .address), nowMs: 3_100
    )
    #expect(launchActions(lanFail.actions).isEmpty)
    let timedOut = racer.tick(nowMs: 9_200)
    #expect(cancelActions(timedOut).contains(where: { $0.probeId == 2 && $0.reason == .dialBudgetExpired }))
    #expect(launchActions(timedOut).map(\.target.candidateId) == ["relay-0"])

    var fastRacer = RouteRacer()
    _ = fastRacer.start(candidates: [lan, relay], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    let fastFallback = fastRacer.completeProbe(
      .failure(probeId: 1, networkGeneration: 1, catalogEpoch: 1, kind: .address), nowMs: 30
    )
    #expect(launchActions(fastFallback.actions).map(\.target.candidateId) == ["relay-0"])
  }

  @Test("unique winner commits once, cancels losers and ignores late higher-tier completions")
  func uniqueWinnerAndLateLosers() {
    let lan = RouteRaceTarget(candidate: makeCandidate("lan-0", "ws://192.168.31.220:51000", tier: .lan))
    let wan = RouteRaceTarget(candidate: makeCandidate("wan-0", "wss://direct.example.com:8443", tier: .wanTcp))
    var racer = RouteRacer()
    _ = racer.start(candidates: [wan, lan], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    _ = racer.tick(nowMs: 1_200)
    #expect(racer.inFlightProbeIds == [1, 2])

    let wanReady = racer.completeProbe(
      .ready(probeId: 2, networkGeneration: 1, catalogEpoch: 1, rttMs: 35), nowMs: 1_210
    )
    #expect(wanReady.accepted && wanReady.isReady && wanReady.becameWinner)
    #expect(wanReady.actions.contains(.commitColdWriter(candidate: wan.candidate, probeId: 2, writerGeneration: 1)))
    #expect(cancelActions(wanReady.actions).contains(where: { $0.probeId == 1 && $0.reason == .lostRace }))
    #expect(!cancelActions(wanReady.actions).contains(where: { $0.probeId == 2 }))
    #expect(racer.activeCandidate?.candidateId == "wan-0")
    #expect(racer.activeWriterGeneration == 1)
    #expect(!racer.roundActive)

    let lateLan = racer.completeProbe(
      .ready(probeId: 1, networkGeneration: 1, catalogEpoch: 1, rttMs: 5), nowMs: 1_250
    )
    #expect(!lateLan.accepted && !lateLan.becameWinner && lateLan.actions.isEmpty)
    let duplicateWinner = racer.completeProbe(
      .ready(probeId: 2, networkGeneration: 1, catalogEpoch: 1), nowMs: 1_260
    )
    #expect(!duplicateWinner.accepted && duplicateWinner.actions.isEmpty)
    #expect(racer.activeCandidate?.candidateId == "wan-0")
    #expect(racer.activeWriterGeneration == 1)
  }

  @Test("priority, healthScore and candidateId order launch preference and first ready LAN wins")
  func preferenceOrderAndSameTierWinner() {
    let lowHealth = RouteRaceTarget(
      candidate: makeCandidate("lan-b", "ws://192.168.31.12:51000", tier: .lan),
      priority: 1, healthScore: 600
    )
    let highHealth = RouteRaceTarget(
      candidate: makeCandidate("lan-c", "ws://192.168.31.13:51000", tier: .lan),
      priority: 1, healthScore: 800
    )
    let explicitPriority = RouteRaceTarget(
      candidate: makeCandidate("lan-a", "ws://192.168.31.11:51000", tier: .lan),
      priority: 0, healthScore: 100
    )
    var racer = RouteRacer()
    let actions = racer.start(
      candidates: [lowHealth, highHealth, explicitPriority],
      networkGeneration: 1, catalogEpoch: 1, nowMs: 0
    )
    #expect(launchActions(actions).map(\.target.candidateId) == ["lan-a"])
    #expect(launchActions(racer.tick(nowMs: 250)).map(\.target.candidateId) == ["lan-c"])
    #expect(launchActions(racer.tick(nowMs: 500)).map(\.target.candidateId) == ["lan-b"])

    let readyC = racer.completeProbe(
      .ready(probeId: 2, networkGeneration: 1, catalogEpoch: 1), nowMs: 550
    )
    #expect(readyC.becameWinner)
    #expect(racer.winnerCandidateId == "lan-c")
    #expect(cancelActions(readyC.actions).map(\.probeId).sorted() == [1, 3])
  }

  @Test("secure session Active and paired hello are required for readiness")
  func readinessGates() {
    let secureTarget = RouteRaceTarget(
      candidate: makeCandidate("sec-lan", "ws://192.168.31.50:51000", tier: .lan),
      requiresSecureSession: true
    )
    var racer = RouteRacer()
    _ = racer.start(candidates: [secureTarget], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    let notActiveYet = RouteProbeOutcome(
      probeId: 1, networkGeneration: 1, catalogEpoch: 1,
      secureSessionRequired: true, secureSessionActive: false
    )
    let incomplete = racer.completeProbe(notActiveYet, nowMs: 20)
    #expect(incomplete.accepted && !incomplete.isReady && !incomplete.becameWinner)
    let hadCommitOrAddressFailure = incomplete.actions.contains { action in
      if case .commitColdWriter = action { return true }
      if case .recordAddressFailure = action { return true }
      return false
    }
    #expect(!hadCommitOrAddressFailure)
    #expect(racer.activeCandidate == nil)

    var second = RouteRacer()
    _ = second.start(candidates: [secureTarget], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    let secureActive = second.completeProbe(
      .ready(probeId: 1, networkGeneration: 1, catalogEpoch: 1, secureSessionRequired: true, secureSessionActive: true),
      nowMs: 25
    )
    #expect(secureActive.isReady && secureActive.becameWinner)

    let plain = RouteRaceTarget(candidate: makeCandidate("plain-lan", "ws://192.168.31.51:51000", tier: .lan))
    var unpairedRacer = RouteRacer()
    _ = unpairedRacer.start(candidates: [plain], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    let unpaired = unpairedRacer.completeProbe(
      RouteProbeOutcome(probeId: 1, networkGeneration: 1, catalogEpoch: 1, helloOk: true, authPaired: false),
      nowMs: 10
    )
    #expect(unpaired.accepted && !unpaired.isReady && unpairedRacer.activeCandidate == nil)
    #expect(unpaired.actions.contains(.raceHalted(.unpairedHello)))
    #expect(unpaired.actions.contains(.recordCredentialFailure(candidateId: "plain-lan")))
    let unpairedHasAddressFailure = unpaired.actions.contains { if case .recordAddressFailure = $0 { return true }; return false }
    #expect(!unpairedHasAddressFailure)
  }

  @Test("networkGeneration change cancels in-flight work and discards late callbacks")
  func networkGenerationLateCallbackIsolation() {
    var racer = RouteRacer()
    _ = racer.start(candidates: lanTargets(3), networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    _ = racer.tick(nowMs: 250)
    #expect(racer.inFlightProbeIds == [1, 2])

    let changeActions = racer.handleNetworkGenerationChanged(newNetworkGeneration: 2, nowMs: 300)
    let cancels = cancelActions(changeActions)
    #expect(cancels.contains(where: { $0.probeId == 1 && $0.reason == .networkGenerationChanged }))
    #expect(cancels.contains(where: { $0.probeId == 2 && $0.reason == .networkGenerationChanged }))
    #expect(racer.networkGeneration == 2)
    #expect(racer.inFlightProbeIds == [3])
    #expect(launchActions(changeActions).allSatisfy { $0.networkGeneration == 2 })

    let lateOldProbe = racer.completeProbe(
      .ready(probeId: 1, networkGeneration: 1, catalogEpoch: 1), nowMs: 350
    )
    #expect(!lateOldProbe.accepted && lateOldProbe.actions.isEmpty)
    let wrongGenOnLiveProbe = racer.completeProbe(
      .ready(probeId: 3, networkGeneration: 1, catalogEpoch: 1), nowMs: 360
    )
    #expect(!wrongGenOnLiveProbe.accepted && wrongGenOnLiveProbe.actions.isEmpty)
    #expect(racer.inFlightProbeIds == [3])
    #expect(racer.handleNetworkGenerationChanged(newNetworkGeneration: 2, nowMs: 400).isEmpty)
    #expect(racer.activeCandidate == nil)

    let relay = makeCandidate("relay-bg", "wss://0123456789abcdef.dsh-market.com", tier: .relay)
    var bg = RouteRacer()
    _ = bg.start(candidates: lanTargets(2), networkGeneration: 1, catalogEpoch: 1, activeCandidate: relay, initialWriterGeneration: 4, nowMs: 0)
    #expect(bg.inFlightCount == 1)
    let bgChange = bg.handleNetworkGenerationChanged(newNetworkGeneration: 2, nowMs: 100)
    #expect(bg.inFlightCount == 0)
    #expect(cancelActions(bgChange).count == 1)
    #expect(bg.activeCandidate?.candidateId == "relay-bg" && bg.activeWriterGeneration == 4)
  }

  @Test("background Relay upgrade gates on pending writes and cooldown then commits one writer")
  func backgroundUpgradeSingleWriter() {
    let lan = RouteRaceTarget(candidate: makeCandidate("lan-up", "ws://192.168.31.220:51000", tier: .lan))
    let wan = RouteRaceTarget(candidate: makeCandidate("wan-up", "wss://direct.example.com:8443", tier: .wanTcp))
    let relay = makeCandidate("relay-up", "wss://0123456789abcdef.dsh-market.com", tier: .relay)
    var racer = RouteRacer()
    _ = racer.start(candidates: [wan, lan, RouteRaceTarget(candidate: relay)], networkGeneration: 1, catalogEpoch: 1, activeCandidate: relay, initialWriterGeneration: 7, nowMs: 0)
    _ = racer.tick(nowMs: 1_200)
    #expect(racer.inFlightProbeIds == [1, 2])

    let ready = racer.completeProbe(.ready(probeId: 1, networkGeneration: 1, catalogEpoch: 1), nowMs: 1_300)
    #expect(ready.isReady && !ready.becameWinner)
    let hasUpgradeCommit = ready.actions.contains { if case .commitUpgrade = $0 { return true }; return false }
    #expect(!hasUpgradeCommit)
    #expect(racer.activeCandidate?.candidateId == "relay-up" && racer.activeWriterGeneration == 7)

    #expect(racer.evaluateUpgrade(candidateId: "lan-up", nowMs: 1_300, pendingBusinessWrites: 1) == .hold(.pendingWrites))
    #expect(racer.commitUpgrade(candidateId: "lan-up", nowMs: 1_300, pendingBusinessWrites: 1).isEmpty)
    #expect(racer.evaluateUpgrade(candidateId: "lan-up", nowMs: 1_300, pendingBusinessWrites: 0) == .upgrade(lan.candidate))

    let committed = racer.commitUpgrade(candidateId: "lan-up", nowMs: 1_310, pendingBusinessWrites: 0)
    let expectedCommit = RouteRaceAction.commitUpgrade(candidate: lan.candidate, probeId: 1, oldWriterGeneration: 7, newWriterGeneration: 8)
    #expect(committed.first == expectedCommit)
    #expect(cancelActions(committed).map(\.probeId) == [2])
    #expect(racer.activeCandidate?.candidateId == "lan-up")
    #expect(racer.activeWriterGeneration == 8)
    #expect(racer.inFlightCount == 0)

    let wanActive = makeCandidate("wan-active", "wss://wan.example.com:9443", tier: .wanTcp)
    _ = racer.start(candidates: [lan], networkGeneration: 1, catalogEpoch: 1, activeCandidate: wanActive, initialWriterGeneration: 8, nowMs: 2_000)
    let lanReadyProbe = racer.inFlightProbeIds[0]
    _ = racer.completeProbe(.ready(probeId: lanReadyProbe, networkGeneration: 1, catalogEpoch: 1), nowMs: 2_500)
    #expect(racer.evaluateUpgrade(candidateId: "lan-up", nowMs: 2_500, pendingBusinessWrites: 0) == .hold(.cooldown))
    #expect(racer.commitUpgrade(candidateId: "lan-up", nowMs: 2_500, pendingBusinessWrites: 0).isEmpty)
  }

  @Test("credential failure never walks candidate pool or counts as address backoff")
  func credentialAndUnpairedHandling() {
    let book = RouteBook(jitter: { $0 })
    let a = RouteRaceTarget(candidate: makeCandidate("lan-a", "ws://192.168.31.61:51000", tier: .lan))
    let b = RouteRaceTarget(candidate: makeCandidate("lan-b", "ws://192.168.31.62:51000", tier: .lan))
    var racer = RouteRacer()
    _ = racer.start(candidates: [a, b], networkGeneration: 1, catalogEpoch: 1, nowMs: 0)
    let result = racer.completeProbe(
      .failure(probeId: 1, networkGeneration: 1, catalogEpoch: 1, kind: .credential), nowMs: 50
    )
    #expect(result.accepted && !result.isReady)
    #expect(result.actions.contains(.recordCredentialFailure(candidateId: "lan-a")))
    #expect(result.actions.contains(.raceHalted(.credentialFailure)))
    #expect(launchActions(result.actions).isEmpty)
    #expect(racer.inFlightCount == 0 && !racer.roundActive)

    applyHealthActions(result.actions, to: book)
    #expect(book.credentialFailedIds() == ["lan-a"])
    #expect((book.healthOf(candidateId: "lan-a")?.consecutiveAddressFailures ?? 0) == 0)
    let nextStart = racer.start(
      candidates: [a, b], networkGeneration: 1, catalogEpoch: 1,
      excludedCandidateIds: book.credentialFailedIds(), nowMs: 500
    )
    #expect(launchActions(nextStart).map(\.target.candidateId) == ["lan-b"])

    let relay = makeCandidate("relay-auth", "wss://0123456789abcdef.dsh-market.com", tier: .relay)
    var bg = RouteRacer()
    _ = bg.start(candidates: [a, b], networkGeneration: 1, catalogEpoch: 1, activeCandidate: relay, initialWriterGeneration: 3, nowMs: 0)
    let unpaired = bg.completeProbe(
      RouteProbeOutcome(probeId: 1, networkGeneration: 1, catalogEpoch: 1, failureClass: .unpairedHello, authPaired: false),
      nowMs: 40
    )
    #expect(unpaired.actions.contains(.raceHalted(.unpairedHello)))
    let hasAddressFailure = unpaired.actions.contains { if case .recordAddressFailure = $0 { return true }; return false }
    #expect(!hasAddressFailure)
    #expect(bg.activeCandidate?.candidateId == "relay-auth" && bg.activeWriterGeneration == 3)
    #expect(!bg.roundActive && bg.inFlightCount == 0)
    #expect(unpaired.actions.contains(.recordCredentialFailure(candidateId: "lan-a")))
    let unpairedBook = RouteBook(jitter: { $0 })
    applyHealthActions(unpaired.actions, to: unpairedBook)
    #expect(unpairedBook.credentialFailedIds() == ["lan-a"])
    var restarted = RouteRacer()
    let nextUnpairedStart = restarted.start(
      candidates: [a, b], networkGeneration: 1, catalogEpoch: 1,
      excludedCandidateIds: unpairedBook.credentialFailedIds(), nowMs: 500
    )
    #expect(launchActions(nextUnpairedStart).map(\.target.candidateId) == ["lan-b"])
  }
}

struct ConnectivityModuleSmokeTests {
  @Test("network generation debouncer and Bonjour hint helpers pass smoke checks")
  func networkAndBonjourSmoke() {
    let fp1 = NetworkEnvironmentFingerprint(
      statusSatisfied: true, defaultInterfaceName: "en0", defaultInterfaceType: "wifi",
      availableInterfaceTypes: ["wifi"], nonLinkLocalPrefixes: ["192.168.31.0/24"]
    )
    let fp2 = NetworkEnvironmentFingerprint(
      statusSatisfied: true, defaultInterfaceName: "en0", defaultInterfaceType: "wifi",
      availableInterfaceTypes: ["wifi"], nonLinkLocalPrefixes: ["192.168.50.0/24"]
    )
    var debouncer = NetworkGenerationDebouncer(debounceMs: 300)
    #expect(debouncer.ingest(fp1, nowMs: 0) == 1)
    #expect(debouncer.ingest(fp1, nowMs: 200) == nil)
    #expect(debouncer.ingest(fp2, nowMs: 100) == nil)
    #expect(debouncer.flush(nowMs: 399) == nil)
    #expect(debouncer.flush(nowMs: 400) == 2)
    #expect(fp1.networkContextKey != fp2.networkContextKey)
    let offline = NetworkEnvironmentFingerprint(
      statusSatisfied: false, defaultInterfaceName: "en0", defaultInterfaceType: "wifi",
      availableInterfaceTypes: ["wifi"], nonLinkLocalPrefixes: fp1.nonLinkLocalPrefixes
    )
    #expect(!fp1.offersNewPath(after: nil))
    #expect(!fp1.offersNewPath(after: fp1))
    #expect(!offline.offersNewPath(after: fp1))
    #expect(fp1.networkContextKey == offline.networkContextKey)
    #expect(fp1.offersNewPath(after: offline))
    #expect(fp2.offersNewPath(after: fp1))

    let prefix = SubnetPrefix(cidr: "192.168.31.0/24")
    let snapshot = NetworkPathSnapshot(
      generation: 1, fingerprint: fp1, subnets: prefix.map { [$0] } ?? [],
      usesWiFi: true, usesCellular: false, usesWiredEthernet: false
    )
    #expect(snapshot.supportsLANContext(host: "192.168.31.220"))
    #expect(!snapshot.supportsLANContext(host: "10.0.0.5"))

    let bonjour = BonjourDiscovery.makeCandidate(
      host: "192.168.31.220", port: 64302, networkGeneration: 1, networkContextKey: fp1.networkContextKey
    )
    #expect(bonjour?.originSource == "bonjour")
    #expect(bonjour?.candidate.tier == .lan)
    #expect(bonjour?.originString == "ws://192.168.31.220:64302")
    #expect(BonjourDiscovery.makeCandidate(host: "192.168.31.220", port: 0, networkGeneration: 1, networkContextKey: fp1.networkContextKey) == nil)
    #expect(BonjourDiscovery.makeCandidate(host: "fe80::1%en0", port: 8080, networkGeneration: 1, networkContextKey: fp1.networkContextKey) == nil)
    #expect(BonjourTXTHint.parse(["hostIdentity": "not-a-valid-identity"]).hostIdentityHint == nil)
  }

  @Test("Rendezvous client validation and signed bundle verify/tracker smoke")
  func rendezvousSmoke() throws {
    #expect(RendezvousClient.validatedBaseURL(URL(string: "https://rendezvous.example.com")!) != nil)
    #expect(RendezvousClient.validatedBaseURL(URL(string: "http://rendezvous.example.com")!) == nil)
    #expect(RendezvousClient.validatedBaseURL(URL(string: "http://127.0.0.1:8099")!) != nil)
    let readToken = Base64URL.encode(Data(repeating: 7, count: 32))
    #expect(RendezvousClient.isValidReadToken(readToken))
    #expect(!RendezvousClient.isValidReadToken("short"))

    let key = P256.Signing.PrivateKey()
    let spki = key.publicKey.derRepresentation
    let hostIdentity = Base64URL.encode(Data(SHA256.hash(data: spki)))
    #expect(RendezvousBundleVerifier.isValidHostIdentity(hostIdentity))
    #expect(RendezvousClient.requestURL(
      baseURL: URL(string: "https://rendezvous.example.com")!, hostIdentity: hostIdentity
    )?.path == "/rendezvous/v1/bundles/\(hostIdentity)")

    let nowMs: Int64 = 1_800_000_000_000
    let candidateJSON: JSONValue = .object([
      "candidateId": .string("c-lan-1"),
      "candidateType": .string("host"),
      "addressFamily": .string("ipv4"),
      "transport": .string("tcp"),
      "carrier": .string("websocket"),
      "tcpMode": .string("passive"),
      "tier": .int(0),
      "origin": .string("ws://192.168.31.220:50813"),
    ])
    var unsigned: [String: JSONValue] = [
      "version": .int(1),
      "hostIdentity": .string(hostIdentity),
      "hostPublicKey": .string(Base64URL.encode(spki)),
      "bootId": .string(Base64URL.encode(Data(repeating: 1, count: 16))),
      "generation": .int(1),
      "issuedAt": .int(Int(nowMs)),
      "expiresAt": .int(Int(nowMs + 60_000)),
      "capabilities": .array([.string(TransportCapabilityName.p2pV1)]),
      "candidates": .array([candidateJSON]),
      "nonce": .string(Base64URL.encode(Data(repeating: 2, count: 16))),
    ]
    var signingInput = Data(RendezvousBundleVerifier.signingPrefix.utf8)
    signingInput.append(try RendezvousBundleVerifier.canonicalJCS(.object(unsigned)))
    unsigned["sig"] = .string(Base64URL.encode(try key.signature(for: signingInput).rawRepresentation))
    let data = try JSONEncoder().encode(JSONValue.object(unsigned))

    let verified = try RendezvousBundleVerifier.verify(data: data, expectedHostIdentity: hostIdentity, nowMs: nowMs)
    #expect(verified.generation == 1 && verified.candidates.count == 1)
    #expect(verified.candidates[0].routeCandidate.tier == .lan)
    #expect(verified.dialEligibleCandidates(nowMs: nowMs).map(\.candidateId) == ["c-lan-1"])

    let tracker = RendezvousBundleTracker(expectedHostIdentity: hostIdentity)
    let first = try tracker.apply(data: data, nowMs: nowMs)
    #expect(first.advancesCatalogEpoch && tracker.catalogEpoch == 1)
    let replay = try tracker.apply(data: data, nowMs: nowMs + 1_000)
    #expect(!replay.advancesCatalogEpoch && tracker.catalogEpoch == 1)

    let otherIdentity = Base64URL.encode(Data(SHA256.hash(data: Data("other-spki".utf8))))
    var threw = false
    do {
      _ = try RendezvousBundleVerifier.verify(data: data, expectedHostIdentity: otherIdentity, nowMs: nowMs)
    } catch {
      threw = true
    }
    #expect(threw)
  }
}
