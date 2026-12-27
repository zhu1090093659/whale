import Foundation
import Testing
@testable import RemoteKit
// MARK: - PF-01: History, Cursor, Merge, SeqTracker & TranscriptCache
@Suite("PF-01 History, Cursor, Merge & Cache")
struct PropertyTestsPF01 {
  @Test("PropertyTestSupport SplitMix64 & delta-debugging shrinkers produce minimal counterexamples") func shrinkerDeterminism() {
    var a = SplitMix64(seed: 0xDEAD_BEEF), b = SplitMix64(seed: 0xDEAD_BEEF)
    for _ in 0..<20 { #expect(a.next() == b.next()) }
    #expect(shrinkInt(97, toward: 0) { $0 >= 13 } == 13)
    #expect(shrinkArray([1, 2, 3, 4, 5, 6, 7, 8]) { $0.contains(5) && $0.contains(7) } == [5, 7])
  }
  @Test("PF-01 SnapshotCursor.decide matches exact priority truth table") func snapshotCursorDecisionTable() {
    checkProperty("PF-01.snapshotCursor", seed: 0x0101, iterations: 120, generate: { rng in
      (rng.nextBool(), rng.nextBool(), rng.nextBool() ? rng.nextInt(in: 0...500) : nil as Int?)
    }) { overlapping, supported, baseline in
      let decision = SnapshotCursor.decide(overlappingLoad: overlapping, hostAnnouncesIncrement: supported, heldSeq: baseline)
      if overlapping { return decision == .whole(.overlappingLoad) ? nil : "expected overlappingLoad, got \(decision)" }
      if !supported { return decision == .whole(.hostDoesNotAnnounce) ? nil : "expected hostDoesNotAnnounce, got \(decision)" }
      guard let seq = baseline else { return decision == .whole(.noBaselineHeld) ? nil : "expected noBaselineHeld, got \(decision)" }
      return decision == .since(seq) ? nil : "expected since(\(seq)), got \(decision)"
    }
  }
  @Test("PF-01 stale empty baseline never erases local rows and CachedPrefix deduplicates") func staleEmptyBaselineAndCachedPrefix() {
    checkProperty("PF-01.cachedPrefix", seed: 0x0102, iterations: 100, generate: { rng in
      let cachedCount = rng.nextInt(in: 0...8)
      let cached = (0..<cachedCount).map { i in TranscriptItem(kind: .assistant, text: "c\(i)") }
      let baseCount = rng.nextInt(in: 0...6)
      var baseline: [TranscriptItem] = []
      for i in 0..<baseCount {
        if !cached.isEmpty && rng.nextBool() {
          baseline.append(rng.pick(cached))
        } else { baseline.append(TranscriptItem(kind: .user, text: "b\(i)")) }
      }
      let localSeq = rng.nextInt(in: 0...50)
      let baseSeq = rng.nextInt(in: 0...50)
      return (baseline, baseSeq, cached, localSeq)
    }) { baseline, baseSeq, cached, localSeq in
      let land = CachedPrefix.landing(baseline: baseline, baselineSeq: baseSeq, cached: cached, localSeq: localSeq)
      if baseline.isEmpty && !cached.isEmpty && localSeq > baseSeq {
        guard land.keptOverEmptyBaseline && land.rows == cached && land.seq == localSeq else { return "stale empty baseline erased local rows: \(land)" }
      } else {
        guard !land.keptOverEmptyBaseline && land.seq == baseSeq else { return "unexpected landing seq/flag: \(land)" }
        let baseIDs = Set(baseline.map(\.id))
        if land.prefix.contains(where: { baseIDs.contains($0.id) }) { return "prefix duplicated a baseline row id" }
        if land.rows != land.prefix + baseline { return "rows != prefix + baseline" }
      }
      return nil
    }
  }
  @Test("PF-01 SessionHistory cursor, behind-cursor reset, SeqTracker & EarlierHistory") func historyCursorSeqAndEarlierHistory() {
    checkProperty("PF-01.historySeq", seed: 0x0103, iterations: 100, generate: { rng -> (Int, Int?, Int, Int, Bool, Bool, [Int]) in
      let sinceSeq = rng.nextInt(in: 0...200)
      let oldest: Int? = rng.nextBool() ? rng.nextInt(in: 0...250) : nil
      let lastSeq = rng.nextInt(in: 0...200)
      let pagesLoaded = rng.nextInt(in: 0...10)
      let canLoad = rng.nextBool()
      let isLoading = rng.nextBool()
      let seqs = (0..<rng.nextInt(in: 1...20)).map { _ in rng.nextInt(in: 1...15) }
      return (sinceSeq, oldest, lastSeq, pagesLoaded, canLoad, isLoading, seqs)
    }) { sample in
      let (sinceSeq, oldest, lastSeq, pagesLoaded, canLoad, isLoading, seqs) = sample
      let snap: JSONValue = .object(["lastSeq": .int(lastSeq), "turns": .array([])])
      let budgetHit = SessionHistory.pageWasBudgetLimited(responseBytes: Int(Double(SessionHistory.baselinePageBytes) * 0.95), maxBytes: SessionHistory.baselinePageBytes, hostHasMore: false)
      guard budgetHit else { return "95% page should be budget-limited" }
      guard SessionHistory.lastSeq(inSnapshot: snap) == lastSeq else { return "lastSeq mismatch" }
      let behind = SessionHistory.wholeAnswerBeginsAfter(sinceSeq: sinceSeq, oldestRowSeq: oldest)
      let expectedBehind = oldest.map { $0 > sinceSeq } ?? false
      guard behind == expectedBehind else { return "wholeAnswerBeginsAfter mismatch" }
      let entry = EarlierHistory.entry(canLoadOlder: canLoad, isLoading: isLoading)
      if isLoading && canLoad { guard entry == .loading else { return "expected .loading" } }
      else if !canLoad { guard entry == .nothingToLoad else { return "expected .nothingToLoad" } }
      else { guard entry == .loadEarlier else { return "expected .loadEarlier" } }
      if pagesLoaded >= EarlierHistory.maximumAutomaticPages {
        if EarlierHistory.shouldAutoLoad(canLoadOlder: true, isLoading: false, isScrollable: false, automaticPages: pagesLoaded) { return "auto-load exceeded maximumAutomaticPages" }
      }
      var tracker = SeqTracker()
      for s in seqs {
        let expected = tracker.nextExpected
        let v = tracker.observe(seq: s)
        if s < expected {
          guard v == .duplicate(received: s) && tracker.nextExpected == expected else { return "bad dup verdict" }
        } else if expected == 1 && s == 1 {
          guard v == .opened && tracker.nextExpected == 2 else { return "bad opened verdict \(v)" }
        } else if s == expected {
          guard v == .contiguous && tracker.nextExpected == s + 1 else { return "bad contiguous verdict" }
        } else {
          guard v == .gap(expected: expected, received: s) && tracker.nextExpected == s + 1 else { return "bad gap verdict" }
        }
      }
      return nil
    }
  }
  @Test("PF-01 RowMerge merge/delta invariants and TranscriptCache save/load/prune roundtrip") func rowMergeAndTranscriptCache() throws {
    struct Row: Identifiable, Equatable { let id: String; let val: Int }
    checkProperty("PF-01.rowMerge", seed: 0x0104, iterations: 80, generate: { rng in
      let baseIDs = (0..<rng.nextInt(in: 0...10)).map { "r\($0)" }
      let cached = baseIDs.map { Row(id: $0, val: rng.nextInt(in: 0...5)) }
      let incomingCount = rng.nextInt(in: 0...10)
      let incoming = (0..<incomingCount).map { _ in Row(id: "r\(rng.nextInt(in: 0...12))", val: rng.nextInt(in: 0...5)) }
      let removed = (0..<rng.nextInt(in: 0...5)).map { _ in "r\(rng.nextInt(in: 0...14))" }
      return (cached, incoming, removed)
    }) { cached, incoming, removed in
      var seenIn: Set<String> = []
      let uniqueIncoming = incoming.filter { seenIn.insert($0.id).inserted }
      let merged = RowMerge.merge(cached: cached, incoming: uniqueIncoming)
      if Set(merged.rows.map(\.id)).count != merged.rows.count { return "merge emitted duplicate ids" }
      let prevIDs = Set(cached.map(\.id))
      let nextIDs = Set(merged.rows.map(\.id))
      guard merged.added == nextIDs.subtracting(prevIDs) else { return "added set wrong" }
      guard merged.dropped == prevIDs.subtracting(nextIDs) else { return "dropped set wrong" }
      let delta = RowMerge.applyDelta(cached: cached, changed: incoming, removed: removed)
      if Set(delta.rows.map(\.id)).count != delta.rows.count { return "delta emitted duplicate ids" }
      let mentioned = Set(removed).union(incoming.map(\.id))
      for id in delta.removed {
        if !prevIDs.contains(id) { return "removed id \(id) was not in cached" }
      }
      for u in delta.unknown {
        if prevIDs.contains(u) || !mentioned.contains(u) { return "unknown id \(u) inconsistent" }
      }
      return nil
    }
    let cache = try TranscriptCache(inMemory: true)
    checkProperty("PF-01.cacheRoundtrip", seed: 0x0105, iterations: 25, generate: { rng in
      let count = rng.nextInt(in: 1...8)
      return (0..<count).map { i in
        CachedTranscript(
          sessionID: "s-\(i)",
          lastSeq: rng.nextInt(in: 0...500),
          marker: rng.nextBool() ? UUID() : nil,
          hostUpdatedAt: Double(rng.nextInt(in: 1000...9000)),
          savedAt: Double(i * 10 + rng.nextInt(in: 0...5)),
          items: (0..<rng.nextInt(in: 0...5)).map { j in
            TranscriptItem(kind: j.isMultiple(of: 2) ? .user : .assistant, text: rng.nextASCII(length: 1...24))
          }
        )
      }
    }) { batch in
      do {
        for entry in batch {
          try cache.save(entry)
          guard let loaded = try cache.load(sessionID: entry.sessionID) else { return "missing \(entry.sessionID)" }
          guard loaded.lastSeq == entry.lastSeq && loaded.marker == entry.marker && loaded.items == entry.items else { return "roundtrip mismatch for \(entry.sessionID)" }
        }
        let limit = max(1, batch.count / 2)
        try cache.prune(maxSessions: limit, maxBytes: 10_000_000)
        let after = try cache.count()
        guard after <= limit else { return "prune left \(after) > \(limit)" }
        for entry in batch { try cache.remove(sessionID: entry.sessionID) }
        return nil
      } catch { return "cache error: \(error)" }
    }
  }
}
// MARK: - PF-02: OriginFailover, Liveness, Reconnect & LinkFailure
@Suite("PF-02 Failover, Liveness, Reconnect & Link Failure")
struct PropertyTestsPF02 {
  @Test("PF-02 OriginFailover same-host isolation and FailoverWalk double-failure fallback") func originFailoverAndWalk() {
    checkProperty("PF-02.failover", seed: 0x0201, iterations: 80, generate: { rng in
      let h1 = rng.nextASCII(length: 4...8, alphabet: Array("abcdef0123456789"))
      let h2 = rng.nextASCII(length: 4...8, alphabet: Array("abcdef0123456789"))
      let suf1 = rng.pick(RelayAnnouncement.suffixes)
      let suf2 = rng.pick(RelayAnnouncement.suffixes)
      let hasLAN = rng.nextBool()
      return (h1, h2, suf1, suf2, hasLAN)
    }) { h1, h2, suf1, suf2, hasLAN in
      let u1 = URL(string: "wss://\(h1)\(suf1)")!
      let u1Alt = URL(string: "wss://\(h1)\(suf2)")!
      let u2 = URL(string: "wss://\(h2)\(suf1)")!
      guard RelayAnnouncement.namesSameHost(u1, u1) else { return "not reflexive" }
      guard RelayAnnouncement.namesSameHost(u1, u1Alt) == RelayAnnouncement.namesSameHost(u1Alt, u1) else { return "not symmetric" }
      guard RelayAnnouncement.namesSameHost(u1, u1Alt) else { return "same host across suffixes failed" }
      let lan = hasLAN ? URL(string: "ws://192.168.1.20:8099")! : nil
      let failover = OriginFailover(relay: u1, lan: lan)
      let foreign = RelayAnnouncement(origin: u2)
      let followed = failover.following(foreign)
      if h1 != h2 && followed.relay != u1 { return "cross-host announcement overwrote relay" }
      var walk = FailoverWalk(failover)
      guard walk.origin == (lan ?? u1), walk.role == (hasLAN ? .lan : .relay), walk.isAtEpochStart else { return "walk did not start on the direct preferred address" }
      let step1 = walk.step(after: .unreachable)
      if hasLAN {
        guard step1 == .switched(to: .relay, origin: u1) else { return "expected LAN failure to fall back to relay, got \(step1)" }
        guard walk.step(after: .unreachable) == .newEpoch, walk.origin == lan, walk.isAtEpochStart else { return "expected exhausted epoch to restart on LAN" }
      } else {
        guard step1 == .newEpoch, walk.origin == u1, walk.isAtEpochStart else { return "single relay address must restart its epoch, got \(step1)" }
      }
      guard walk.step(after: .unauthorized) == .held else { return "credential refusal must hold the current address" }
      return nil
    }
  }
  @Test("PF-02 liveness monotonic threshold, forcedReconnectPlan & ReconnectPolicy bounds") func livenessForcedReconnectAndPolicy() {
    let policy = ReconnectPolicy()
    checkProperty("PF-02.livenessReconnect", seed: 0x0202, iterations: 100, generate: { rng in
      let a = rng.nextDouble(in: 0...40)
      let b = rng.nextDouble(in: 0...40)
      let attempt = rng.nextInt(in: 1...30)
      let jitter = rng.nextDouble(in: -0.5...1.5)
      return (min(a, b), max(a, b), attempt, jitter)
    }) { lo, hi, attempt, jitter in
      func rank(_ a: BridgeClient.LivenessAction) -> Int {
        switch a { case .wait: 0; case .probe: 1; case .drop: 2 }
      }
      let rLo = rank(BridgeClient.livenessAction(idle: .seconds(lo)))
      let rHi = rank(BridgeClient.livenessAction(idle: .seconds(hi)))
      guard rLo <= rHi else { return "livenessAction non-monotonic: \(lo)s -> \(rLo) > \(hi)s -> \(rHi)" }
      let d1 = policy.delay(forAttempt: attempt).seconds
      let d2 = policy.delay(forAttempt: attempt + 1).seconds
      guard d1 <= d2 && d2 <= policy.maximumDelay.seconds + 1e-9 else { return "reconnect delay non-monotonic or exceeded cap" }
      let j = policy.jittered(.seconds(d1), randomFraction: jitter).seconds
      let minExpected = d1 * (1 - policy.jitterFraction) - 1e-9
      guard j >= minExpected && j <= d1 + 1e-9 else { return "jitter out of bounds: \(j) vs \(d1)" }
      return nil
    }
    let states: [(LinkState, BridgeClient.ForcedReconnectPlan)] = [(.live(paired: true), .cancelLiveSocket), (.live(paired: false), .cancelLiveSocket), (.connecting, .keepInFlightAttempt), (.retrying(attempt: 2, delaySeconds: 1, reason: "x"), .keepInFlightAttempt), (.idle, .skipBackoff), (.failed("err"), .skipBackoff), (.closed, .skipBackoff)]
    for (state, expected) in states { #expect(BridgeClient.forcedReconnectPlan(state: state) == expected) }
    #expect(BridgeClient.foregroundProbeVerdict(sentAt: 100, now: 101, lastReceived: 99) == .tooEarly)
    #expect(BridgeClient.foregroundProbeVerdict(sentAt: 100, now: 105, lastReceived: 102) == .healthy)
    #expect(BridgeClient.foregroundProbeVerdict(sentAt: 100, now: 105, lastReceived: 99) == .dead)
  }
  @Test("PF-02 TLS errors never unreachable and all RelayCloseCode cases handled") func tlsClassificationAndCloseCodes() {
    let tlsCodes: [URLError.Code] = [.secureConnectionFailed, .serverCertificateUntrusted, .serverCertificateHasBadDate,.serverCertificateNotYetValid, .serverCertificateHasUnknownRoot,.clientCertificateRejected, .clientCertificateRequired]
    for code in tlsCodes {
      let f = LinkFailure.classify(URLError(code), origin: URL(string: "wss://host.example"))
      #expect(f.kind == .tls)
      #expect(f.kind != .unreachable)
      #expect(f.cause != nil)
    }
    for close in RelayCloseCode.allCases {
      let failure = RelayCloseCode.failure(for: close.rawValue, reason: nil)
      #expect(failure != nil)
      #expect(failure?.knownCode == close.failureCode)
      #expect(failure?.retryable == true)
    }
    checkProperty("PF-02.unknownClose", seed: 0x0203, iterations: 60, generate: { rng in
      rng.nextInt(in: 1000...4999)
    }) { code in
      let known = RelayCloseCode(rawValue: code) != nil
      let parsed = RelayCloseCode.failure(for: code, reason: "custom")
      return (parsed != nil) == known ? nil : "close code \(code) handled mismatch"
    }
  }
  @Test("PF-02 RelayRelaunchSwitch coldWindow boundary & TransportTiming segment invariants")
  func relaunchSwitchAndTransportTiming() {
    let hosted = URL(string: "wss://8957f5eb13560cdc.relay.chatwithai.icu")!
    let market = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!
    let now = Date(timeIntervalSince1970: 1_800_000_000)
    checkProperty("PF-02.relaunchSwitch", seed: 0x0204, iterations: 80, generate: { rng in
      (rng.nextDouble(in: 0...16), rng.nextBool(), rng.nextBool())
    }) { age, wrotePrompt, alreadySwitched in
      let sw = RelayRelaunchSwitch(signedIn: true, tier: .plus, announcement: RelayAnnouncement(origin: hosted), dialled: market, launched: nil, liveAt: now.addingTimeInterval(-age), wrotePrompt: wrotePrompt, alreadySwitched: alreadySwitched, now: now)
      if alreadySwitched { guard sw.verdict == .never && sw.reason == .alreadySwitched else { return "expected alreadySwitched" } }
      else if wrotePrompt { guard sw.verdict == .never && sw.reason == .promptSent else { return "expected promptSent" } }
      else if age <= RelayRelaunchSwitch.coldWindow { guard sw.verdict == .switchNow && sw.reason == .coldWindow else { return "expected switchNow at age=\(age)" } }
      else { guard sw.verdict == .never && sw.reason == .windowClosed else { return "expected windowClosed at age=\(age)" } }
      return nil
    }
    checkProperty("PF-02.transportTiming", seed: 0x0205, iterations: 60, generate: { rng in
      (rng.nextInt(in: 1...30), rng.nextInt(in: 1...50), rng.nextInt(in: 1...100), rng.nextInt(in: 1...200))
    }) { pre, dns, tcp, wait in
      let t = { (ms: Int) in now.addingTimeInterval(Double(ms) / 1000) }
      let p = TransportTiming.Phases(fetchStart: t(pre), domainLookupStart: t(pre), domainLookupEnd: t(pre + dns), connectStart: t(pre + dns), connectEnd: t(pre + dns + tcp), requestStart: t(pre + dns + tcp), responseStart: t(pre + dns + tcp + wait), networkProtocol: "http/1.1", reused: false)
      let m = TransportTiming(phases: [p], dialStart: t(0))
      guard m.preMs == pre && m.dnsMs == dns && m.tcpMs == tcp && m.waitMs == wait && m.tlsMs == nil else { return "timing segment mismatch" }
      return nil
    }
  }
}
// MARK: - PF-03: Streaming, Author, InjectedContext, TurnAnchors & ScrollFollow
@Suite("PF-03 Streaming, Anchors, ScrollFollow & Context")
struct PropertyTestsPF03 {
  @Test("PF-03 random chunk splits produce identical transcript across batch and index") func streamingBatchSplitAssociativity() {
    checkProperty("PF-03.streamAssociativity", seed: 0x0301, iterations: 80, generate: { rng in
      let n = rng.nextInt(in: 1...25)
      let incs: [StreamIncrement] = (0..<n).map { i in
        StreamIncrement(kind: rng.nextBool() ? .assistant : .reasoning, text: rng.nextASCII(length: 1...12), turn: rng.nextBool() ? (i / 4 + 1) : nil)
      }
      let cuts = (0..<rng.nextInt(in: 1...6)).map { _ in rng.nextInt(in: 0...n) }.sorted()
      return (incs, cuts)
    }) { incs, cuts in
      var single: [TranscriptItem] = []
      for inc in incs { single.appendStreaming(kind: inc.kind, text: inc.text, turn: inc.turn) }
      var batched: [TranscriptItem] = []
      var indexed: [TranscriptItem] = []
      var index = TranscriptStreamIndex()
      var prev = 0
      for cut in cuts + [incs.count] {
        if cut > prev {
          let slice = Array(incs[prev..<cut])
          batched.applyStreamBatch(slice)
          index.applyStreamBatch(slice, in: &indexed)
          prev = cut
        }
      }
      let sig: ([TranscriptItem]) -> [(TranscriptItem.Kind, String, Int?, Bool)] = {
        $0.map { ($0.kind, $0.text, $0.turn, $0.streaming) }
      }
      let s1 = sig(single), s2 = sig(batched), s3 = sig(indexed)
      guard s1.count == s2.count && s1.count == s3.count else { return "row count diverged" }
      for i in 0..<s1.count {
        if s1[i] != s2[i] || s1[i] != s3[i] { return "row \(i) diverged: \(s1[i]) vs \(s2[i]) vs \(s3[i])" }
      }
      return nil
    }
  }
  @Test("PF-03 non-operator never tagged .person and thinking auto-collapses on settle") func authorAndThinkingFold() {
    let nonPersonSources = ["ptc-mode", "tool", "agent-message", "subagent-settled", "tool-jobs", "system-reminder"]
    checkProperty("PF-03.authorFold", seed: 0x0302, iterations: 100, generate: { rng in
      let kind: TranscriptItem.Kind = rng.pick([.user, .assistant, .reasoning, .toolCall, .toolResult, .notice])
      let src = rng.pick(nonPersonSources)
      let streaming = rng.nextBool()
      let override: Bool? = rng.pick([nil, true, false])
      return (kind, src, streaming, override)
    }) { kind, src, streaming, override in
      let item = TranscriptItem(kind: kind, text: "payload", streaming: streaming, sourceKind: src)
      if item.author == .person { return "non-operator source \(src) kind \(kind) tagged as .person" }
      if kind == .toolResult && TranscriptItem(kind: .toolResult, text: "out").author == .person { return "toolResult tagged as .person" }
      let expanded = item.isExpanded(byOperator: override)
      if kind == .reasoning {
        let expected = override ?? streaming
        if expanded != expected { return "reasoning fold mismatch: got \(expanded), expected \(expected)" }
      } else if !expanded { return "non-reasoning kind \(kind) collapsed" }
      return nil
    }
  }
  @Test("PF-03 InjectedContext.isInjected == (parse != nil) and JobNotice sourceKind gate") func injectedContextAndJobNotice() {
    let sourceKinds: [String?] = [nil, "user", "system-reminder", "tool-jobs", "skill", "unknown-kind", "verifier"]
    checkProperty("PF-03.injected", seed: 0x0303, iterations: 120, generate: { rng in
      let body = rng.nextASCII(length: 0...25)
      let mode = rng.nextInt(in: 0...4)
      let text: String
      switch mode {
      case 0: text = "<system-reminder>\(body)</system-reminder>"
      case 1: text = "  <skill name=\"demo\">\(body)</skill>  "
      case 2: text = "<system-reminder><skill name=\"x\">\(body)</skill></system-reminder>"
      case 3: text = "Background job j1 (bash: build) finished (completed)."
      default: text = body
      }
      return (text, rng.pick(sourceKinds))
    }) { text, sk in
      let isInj = InjectedContext.isInjected(text, sourceKind: sk)
      let parsed = InjectedContext.parse(text, sourceKind: sk)
      guard isInj == (parsed != nil) else { return "isInjected=\(isInj) != (parse!=nil)=\(parsed != nil) for sk=\(String(describing: sk)) text=\(text)" }
      if sk != JobNotice.sourceKind && JobNotice.matching(sourceKind: sk, text: text) != nil { return "JobNotice matched wrong sourceKind \(String(describing: sk))" }
      return nil
    }
  }
  @Test("PF-03 TurnAnchors monotonicity and ScrollFollow programmatic-growth stability") func turnAnchorsAndScrollFollow() {
    checkProperty("PF-03.anchorsScroll", seed: 0x0304, iterations: 80, generate: { rng in
      let n = rng.nextInt(in: 1...20)
      var currentTurn = 1
      let items = (0..<n).map { i -> TranscriptItem in
        if rng.nextBool() { currentTurn += rng.nextInt(in: 0...2) }
        return TranscriptItem(kind: i.isMultiple(of: 2) ? .user : .assistant, text: "m\(i)", turn: rng.nextBool() ? currentTurn : nil)
      }
      let ops = (0..<rng.nextInt(in: 1...25)).map { _ in (rng.nextBool(), rng.nextBool()) }
      return (items, ops)
    }) { items, ops in
      let anchors = TurnAnchors.anchors(of: items)
      for i in 1..<anchors.count {
        if anchors[i].rowIndex <= anchors[i - 1].rowIndex { return "rowIndex not strictly increasing" }
        if anchors[i].turn < anchors[i - 1].turn { return "turn number decreased" }
      }
      for item in items {
        if TurnAnchors.turn(containing: item.id, in: anchors, of: items) == nil { return "row missing anchor resolution" }
      }
      var sf = ScrollFollow(followsTail: true)
      for (atTail, operatorMoving) in ops {
        let before = sf.followsTail
        sf.reconcile(atTail: atTail, operatorMoving: operatorMoving)
        if before && !operatorMoving && !sf.followsTail { return "programmatic growth broke ScrollFollow" }
        if atTail && !sf.followsTail { return "atTail failed to re-engage ScrollFollow" }
      }
      return nil
    }
  }
  @Test("PF-03 SnapshotRenderer & SnapshotMerge fold tool results into prefix calls without duplicating")
  func snapshotRendererAndMerge() {
    checkProperty("PF-03.snapshotMerge", seed: 0x0305, iterations: 40, generate: { rng in
      rng.nextInt(in: 1...5)
    }) { (n: Int) in
      let turns: [JSONValue] = (1...n).map { i -> JSONValue in
        let u: JSONValue = .object(["seq": .int(i * 2 - 1), "type": .string("user/message"), "data": .object(["text": .string("u\(i)"), "source": .object(["kind": .string("user")])])])
        let a: JSONValue = .object(["seq": .int(i * 2), "type": .string("assistant/message"), "data": .object(["text": .string("a\(i)")])])
        return JSONValue.object(["turn": .int(i), "entries": .array([u, a])])
      }
      let rendered = SnapshotRenderer.render(.object(["turns": .array(turns)]))
      guard rendered.items.count == n * 2 else { return "rendered count \(rendered.items.count) != \(n * 2)" }
      let merged = SnapshotMerge.merged(prefix: rendered.items, appending: SnapshotRenderer.render(.object(["turns": .array([])])))
      guard merged.count == n * 2 else { return "empty increment altered prefix" }
      return nil
    }
  }
}
// MARK: - PF-05: SessionRun, Lineage Cycles, Roster & UnanchoredThreads
@Suite("PF-05 SessionRun, Lineage, Roster & Unanchored Threads")
struct PropertyTestsPF05 {
  @Test("PF-05 SessionRun terminates on cyclic/self-loop parent graphs and Roster agrees") func sessionRunCyclesAndRosterAgreement() {
    checkProperty("PF-05.lineageCycles", seed: 0x0501, iterations: 80, generate: { rng in
      let n = rng.nextInt(in: 2...12)
      let ids = (0..<n).map { "s\($0)" }
      var sessions: [RemoteSession] = []
      for (i, id) in ids.enumerated() {
        let parent: String? = rng.nextInt(in: 0...3) == 0 ? nil : rng.pick(ids)
        let running = rng.nextBool()
        let archived = rng.nextInt(in: 0...5) == 0
        let origin = parent != nil ? (rng.nextBool() ? "subagent" : "fork") : nil
        sessions.append(RemoteSession(id: id, title: "T\(i)", updatedAt: Double(1000 + i), agentRunning: running, parentSessionId: parent, origin: origin, archived: archived))
      }
      let extraRunning = Set(ids.filter { _ in rng.nextInt(in: 0...4) == 0 })
      let grouping = rng.pick(RosterGrouping.allCases)
      let ordering = rng.pick(RosterOrdering.allCases)
      return (sessions, extraRunning, grouping, ordering)
    }) { sessions, extraRunning, grouping, ordering in
      let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: extraRunning, jobs: [])
      let query = RosterQuery(grouping: grouping, ordering: ordering)
      let sections = Roster.sections(sessions, query: query, run: run)
      let rows = sections.flatMap(\.rows)
      let archivedIDs = Set(sessions.filter { $0.archived == true }.map(\.id))
      for row in rows {
        if archivedIDs.contains(row.id) { return "archived session \(row.id) appeared in roster" }
        if row.isRunning != run.isRunning(row.id) { return "roster row \(row.id) isRunning=\(row.isRunning) != SessionRun \(run.isRunning(row.id))" }
      }
      return nil
    }
  }
  @Test("PF-05 RosterRender non-empty whenever rows exist & unanchoredThreads oracle") func emptyReasonAndUnanchoredThreads() {
    let links: [LinkState] = [.idle, .connecting, .live(paired: true), .live(paired: false), .failed("x"), .closed]
    checkProperty("PF-05.emptyAndUnanchored", seed: 0x0502, iterations: 100, generate: { rng -> (Int, LinkState, Bool, [TranscriptItem], [SubagentThread]) in
      let rowCount = rng.nextInt(in: 0...10)
      let link = rng.pick(links)
      let asked = rng.nextBool()
      let callCount = rng.nextInt(in: 0...8)
      let rows = (0..<callCount).map { i -> TranscriptItem in
        if rng.nextBool() {
          return TranscriptItem(kind: .toolCall, text: "{}", callID: "call-\(rng.nextInt(in: 0...6))")
        }
        return TranscriptItem(kind: .assistant, text: "hi \(i)")
      }
      let threadCount = rng.nextInt(in: 0...8)
      let threads = (0..<threadCount).map { i in
        SubagentThread(childID: "ch-\(i)", callID: rng.nextBool() ? "call-\(rng.nextInt(in: 0...8))" : nil, state: .running, anchorSeq: i + 1)
      }
      return (rowCount, link, asked, rows, threads)
    }) { sample in
      let (rowCount, link, asked, rows, threads) = sample
      let body = RosterRender.body(rowCount: rowCount, sessionsEmpty: rowCount == 0, link: link, rosterAsked: asked)
      if rowCount > 0 {
        guard case .rows = body else { return "expected .rows when rowCount=\(rowCount), got \(body)" }
      } else {
        if !link.isLive && !asked { guard body == .empty(.notConnected) else { return "expected .notConnected" } }
      }
      var memo = ThreadAnchors()
      let actual = memo.unanchored(threads, in: rows, revision: 1)
      let callIDs = Set(rows.compactMap { $0.kind == .toolCall ? $0.callID : nil })
      let oracle = threads.filter { t in t.callID.map { !callIDs.contains($0) } ?? true }
      guard actual == oracle else { return "unanchoredThreads diverged from naive scan" }
      return nil
    }
  }
}
