import Foundation
import Testing
@testable import RemoteKit
// MARK: - PF-04: Pending Cards, Cache & NotificationDecisions
@Suite("PF-04 Pending Cards, Cache & Notification Decisions")
struct PropertyTestsPF04 {
  @Test("PF-04 cross-session pending questions/approvals/UISurfaces cache retention & parseList") func pendingCardsCrossSessionRetention() throws {
    let cache = try TranscriptCache(inMemory: true)
    checkProperty("PF-04.pendingCards", seed: 0x0401, iterations: 30, generate: { rng in
      let sessions = ["sA", "sB", "sC"]
      let qCount = rng.nextInt(in: 1...6)
      let qs = (0..<qCount).map { i -> CachedPendingQuestion in
        let sid = rng.pick(sessions)
        let cid = "q\(i)"
        let payload: JSONValue = .object(["sessionId": .string(sid), "callId": .string(cid), "state": .string("open"), "questions": .array([.object(["id": .string("id\(i)"), "question": .string("Q\(i)?"), "options": .array([.object(["label": .string("Yes")])])])])])
        return CachedPendingQuestion(key: "\(sid)/\(cid)", payload: payload)
      }
      let aCount = rng.nextInt(in: 1...5)
      let apps = (0..<aCount).map { i in
        CachedPendingApproval(id: "ap-\(i)", sessionID: rng.pick(sessions), summary: "run", toolName: "bash", arrivedAt: Double(i))
      }
      let uCount = rng.nextInt(in: 1...4)
      let surfs = (0..<uCount).map { i -> CachedUISurface in
        let sid = rng.pick(sessions)
        let cid = "u\(i)"
        return CachedUISurface(key: "\(sid)/\(cid)", payload: .object(["sessionId": .string(sid), "callId": .string(cid), "state": .string("open"), "html": .string("<p>\(i)</p>")]))
      }
      return (qs, apps, surfs)
    }) { qs, apps, surfs in
      do {
        try cache.removeAllPendingCards()
        for q in qs { try cache.savePending(question: q) }
        for a in apps { try cache.savePending(approval: a) }
        for s in surfs { try cache.saveUISurface(s) }
        let loaded = try cache.loadPendingCards()
        let loadedSurfs = try cache.loadUISurfaces()
        guard Set(loaded.questions.map(\.key)) == Set(qs.map(\.key)) else { return "questions mismatch" }
        guard Set(loaded.approvals.map(\.id)) == Set(apps.map(\.id)) else { return "approvals mismatch" }
        guard Set(loadedSurfs.map(\.key)) == Set(surfs.map(\.key)) else { return "surfaces mismatch" }
        for s in surfs { try cache.removeUISurface(key: s.key) }
        let wrapped = qs.map { JSONValue.object(["key": .string($0.key), "payload": $0.payload]) }
        let listPayload: JSONValue = .object(["questions": .array(wrapped), "complete": .bool(true)])
        guard let parsed = Questions.parseList(listPayload), parsed.isUsableForReconciliation, parsed.keys == Set(qs.map(\.key)) else { return "Questions.parseList mismatch" }
        return nil
      } catch { return "cache error: \(error)" }
    }
  }
  @Test("PF-04 NotificationDecision canonical encoding & 1..16 lowercase unpadded hex digest") func notificationDecisionEncodingAndDigest() {
    checkProperty("PF-04.notificationDecisions", seed: 0x0402, iterations: 120, generate: { rng in
      let key = "\(rng.nextASCII(length: 1...10))/\(rng.nextASCII(length: 1...10))"
      let qid = rng.nextASCII(length: 1...10)
      let opt = rng.nextASCII(length: 1...20)
      let approval = rng.pick([ProtocolV1.ApprovalDecision.allowedOnce, ProtocolV1.ApprovalDecision.rejected])
      return (key, qid, opt, approval)
    }) { key, qid, opt, approval in
      let d1 = NotificationDecision.answer(key: key, questionID: qid, option: opt)
      let id1 = d1.identifier
      guard id1 == d1.identifier else { return "non-deterministic encoding" }
      guard NotificationDecision.parse(id1) == d1 else { return "answer roundtrip failed" }
      let d2 = NotificationDecision.approval(decision: approval)
      guard NotificationDecision.parse(d2.identifier) == d2 else { return "approval roundtrip failed" }
      let dig = NotificationCategories.digest(key)
      guard (1...16).contains(dig.count) else { return "digest length out of 1..16: \(dig)" }
      if dig.count > 1 && dig.first == "0" { return "digest has leading zero padding: \(dig)" }
      let hexSet = CharacterSet(charactersIn: "0123456789abcdef")
      guard dig.unicodeScalars.allSatisfy({ hexSet.contains($0) }) else { return "digest not lowercase hex: \(dig)" }
      guard dig == NotificationCategories.digest(key) else { return "digest non-deterministic" }
      return nil
    }
  }
}
// MARK: - PF-06: SessionActivity, CompactName & HostLiveness
@Suite("PF-06 SessionActivity, CompactName & HostLiveness")
struct PropertyTestsPF06 {
  @Test("PF-06 SessionActivity lenient JSON decode preserves valid rows & roundtrips states") func sessionActivityLenientDecode() {
    let phases: [SessionActivityState.Phase] = [.running, .waitingForAnswer, .failed, .ended, .unreachable]
    checkProperty("PF-06.activityDecode", seed: 0x0601, iterations: 80, generate: { rng in
      let phase = rng.pick(phases)
      let status = rng.nextASCII(length: 0...20)
      let validCount = rng.nextInt(in: 0...4)
      let rows = (0..<validCount).map { i in
        SessionActivityRow(name: "S\(i)", status: "ok", phase: rng.pick(phases))
      }
      return (phase, status, rows, rng.nextInt(in: -2...10))
    }) { phase, status, rows, count in
      let state = SessionActivityState(phase: phase, statusLine: status, asOf: Date(timeIntervalSince1970: 1_700_000_000), runningCount: count, rows: rows)
      do {
        let data = try JSONEncoder().encode(state)
        let decoded = try JSONDecoder().decode(SessionActivityState.self, from: data)
        guard decoded == state && decoded.runningCount >= 1 else { return "roundtrip mismatch" }
        let validJSON = rows.map { "{\"name\":\"\($0.name)\",\"status\":\"\($0.status)\",\"phase\":\"\($0.phase.rawValue)\"}" }
        let mixed = validJSON + ["{\"bad\":123}", "{\"name\":\"x\",\"status\":\"y\",\"phase\":\"bogus-phase\"}"]
        let raw = "{\"phase\":\"\(phase.rawValue)\",\"statusLine\":\"\(status)\",\"asOf\":\"not-a-date\",\"rows\":[\(mixed.joined(separator: ","))]}"
        let lenient = try JSONDecoder().decode(SessionActivityState.self, from: Data(raw.utf8))
        guard lenient.rows.count == min(rows.count, SessionActivity.rowLimit) else { return "lenient decode lost valid rows: got \(lenient.rows.count) vs \(rows.count)" }
        return nil
      } catch { return "decode error: \(error)" }
    }
  }
  @Test("PF-06 compactName and DisplayName bounded & crash-free on arbitrary Unicode/paths") func compactNameUnicodeSafety() {
    checkProperty("PF-06.compactName", seed: 0x0602, iterations: 120, generate: { rng in
      (rng.nextUnicode(length: 0...40), rng.nextBool() ? rng.nextUnicode(length: 0...25) : nil as String?)
    }) { raw, ws in
      if let compact = SessionActivityAttributes.compactName(raw) {
        if compact.isEmpty || compact.count > SessionActivityAttributes.compactNameLimit + 1 { return "compactName out of bounds: '\(compact)'" }
      }
      let shown = SessionActivityDisplayName.display(raw, workspaceShort: ws)
      if shown.isEmpty || shown.count > SessionActivityDisplayName.limit + 1 { return "displayName invalid: '\(shown)'" }
      return nil
    }
  }
  @Test("PF-06 HostLiveness probe-before-retire state machine") @MainActor func hostLivenessProbeBeforeRetire() async {
    let now = Date(timeIntervalSince1970: 10_000)
    let firstAns = await HostLiveness.round(now: now) { .answered }
    #expect(firstAns == .answered(now))
    checkProperty("PF-06.livenessRules", seed: 0x0603, iterations: 120, generate: { rng in
      (rng.pick(LinkFailure.Kind.allCases), rng.nextDouble(in: 0...60), rng.nextBool(), rng.nextBool())
    }) { kind, age, linkLive, hasCard in
      let ans = HostAnswer(kind: kind)
      switch kind {
      case .unauthorized, .refused:
        guard ans == .answered else { return "host-level refusal \(kind) must count as answered" }
      case .dns, .tls:
        guard ans == .inconclusive else { return "dns/tls \(kind) must be inconclusive" }
      default:
        guard ans == .noAnswer else { return "transport fault \(kind) must be noAnswer" }
      }
      let answeredAt = now.addingTimeInterval(-age)
      let needs = HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: answeredAt, lastRound: .answered(answeredAt))
      if age < HostLiveness.freshFor && needs { return "fresh answer triggered redundant round at age=\(age)" }
      let tick = HostLiveness.tickNeedsAPass(linkIsLive: linkLive, hasCard: hasCard)
      guard tick == (!linkLive && hasCard) else { return "tickNeedsAPass mismatch" }
      return nil
    }
  }
}
// MARK: - PF-07: HostMatch, PairingVault, HostLedger & AccountAPI
@Suite("PF-07 HostMatch, PairingVault, HostLedger & AccountAPI")
struct PropertyTestsPF07 {
  @Test("PF-07 HostMatch reflexivity, symmetry & unknown/empty deviceID guard") func hostMatchInvariants() {
    checkProperty("PF-07.hostMatch", seed: 0x0701, iterations: 100, generate: { rng in
      let h1 = "ws://192.168.1.\(rng.nextInt(in: 1...20)):8099"
      let h2 = "ws://192.168.1.\(rng.nextInt(in: 21...40)):8099"
      let badID = rng.pick(["", "unknown"])
      let goodID = "dev-\(rng.nextASCII(length: 4...8))"
      return (h1, h2, badID, goodID)
    }) { h1, h2, badID, goodID in
      let t0 = Date(timeIntervalSince1970: 1_700_000_000)
      let a = PairedHost(id: "h-1", alias: "a", origin: h1, deviceID: badID, pairedAt: t0, lastUsedAt: t0)
      guard HostMatch.sameHost(a, as: URL(string: h1), relay: nil, deviceID: badID) else { return "not reflexive" }
      if HostMatch.sameHost(a, as: URL(string: h2), relay: nil, deviceID: badID) { return "bad deviceID '\(badID)' matched distinct hosts" }
      let p1 = PairedHost(id: "h-1", alias: "a", origin: h1, deviceID: goodID, pairedAt: t0, lastUsedAt: t0)
      let p2 = PairedHost(id: "h-2", alias: "b", origin: h2, deviceID: goodID, pairedAt: t0, lastUsedAt: t0)
      let ab = HostMatch.sameHost(p1, as: URL(string: p2.origin), relay: nil, deviceID: p2.deviceID)
      let ba = HostMatch.sameHost(p2, as: URL(string: p1.origin), relay: nil, deviceID: p1.deviceID)
      guard ab && ba else { return "sameHost not symmetric for matching deviceID" }
      return nil
    }
  }
  @Test("PF-07 PairingVault tombstone non-resurrection & cross-account isolation") func pairingVaultTombstoneAndAccountIsolation() async {
    await checkAsyncProperty("PF-07.vaultTombstone", seed: 0x0702, iterations: 16, generate: { rng in
      "h-\(rng.nextASCII(length: 8...8, alphabet: Array("0123456789abcdef")))"
    }) { hostID in
      let transport = InMemVaultTransport()
      let deletions = InMemDeletions()
      let key = InMemVaultKey()
      let vaultA = PairingVault(transport: transport, keys: key, deletions: deletions, accountScope: { "acct-A" })
      let entry = PairingEntry(hostID: hostID, origin: URL(string: "ws://192.168.1.9:8099")!, relayOrigin: nil, token: "tok-1", deviceID: "dev-1", alias: "Mac", savedAt: Date())
      do {
        try await vaultA.save(entry)
        let snapshot = await transport.records
        deletions.rememberDeletion(PairingDeletion(hostID: hostID, rowCiphertext: snapshot.first?.ciphertext, accountID: "acct-A", deletedAt: Date()))
        let vaultB = PairingVault(transport: transport, keys: key, deletions: deletions, accountScope: { "acct-B" })
        let restoredB = try await vaultB.restoreAll()
        if !restoredB.contains(where: { $0.hostID == hostID }) { return "Account A tombstone suppressed Account B host" }
        let restoredA = try await vaultA.restoreAll()
        if restoredA.contains(where: { $0.hostID == hostID }) { return "tombstoned host resurrected for same account" }
        return nil
      } catch { return "vault error: \(error)" }
    }
  }
  @Test("PF-07 HostLedger mutation invariants & AccountAPI error layer classification") func hostLedgerAndAccountAPILayers() {
    checkProperty("PF-07.ledgerMutations", seed: 0x0703, iterations: 30, generate: { rng in
      (0..<rng.nextInt(in: 2...8)).map { _ in (rng.nextInt(in: 0...4), rng.nextInt(in: 0...3)) }
    }) { ops in
      let suite = "dev.dsh.Whale.pf07." + UUID().uuidString
      defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
      final class Clock: @unchecked Sendable {
        var t: Double = 1000
        func next() -> Date { t += 1; return Date(timeIntervalSince1970: t) }
      }
      let clock = Clock()
      let ledger = HostLedger(suiteName: suite, secrets: InMemSecrets(), origins: InMemOrigin(), now: { clock.next() })
      do {
        for (op, idx) in ops {
          let id = "h-0000000\(idx)"
          switch op {
          case 0, 1:
            let now = clock.next()
            let h = PairedHost(id: id, alias: "Mac", origin: "ws://10.0.0.\(idx + 1):8099", deviceID: "d\(idx)", pairedAt: now, lastUsedAt: now)
            try ledger.add(h, token: "tok-\(idx)")
          case 2:
            ledger.rename(id, to: "Mac")
          case 3:
            if ledger.host(id: id) != nil { try ledger.setActive(id) }
          default:
            try ledger.forget(id)
          }
          let hosts = ledger.hosts
          if Set(hosts.map(\.alias)).count != hosts.count { return "duplicate alias after op \(op)" }
          if let aid = ledger.activeID, !hosts.contains(where: { $0.id == aid }) { return "dangling activeID \(aid)" }
          if hosts.isEmpty && ledger.activeID != nil { return "activeID non-nil on empty ledger" }
        }
        return nil
      } catch { return "ledger error: \(error)" }
    }
    let wrongKey = InMemVaultKey(Data(repeating: 0x99, count: 32))
    let badVault = PairingVault(transport: InMemVaultTransport(), keys: wrongKey, deletions: InMemDeletions())
    _ = badVault
    let tlsErr = AccountAPI.failure(of: URLError(.serverCertificateUntrusted))
    if case .tlsRejected = tlsErr {} else { Issue.record("TLS error misclassified: \(tlsErr)") }
    let netErr = AccountAPI.failure(of: URLError(.cannotFindHost))
    if case .unreachable = netErr {} else { Issue.record("DNS error misclassified: \(netErr)") }
  }
}
// MARK: - PF-10: Composer, TurnWatch, Outbox & Banner Dismissal
@Suite("PF-10 Composer, TurnWatch, Outbox & Banners")
struct PropertyTestsPF10 {
  @Test("PF-10 TurnWatch 720s monotonic boundary across all phases and flags") func turnWatch720sBoundary() {
    let phases: [TurnWatch.Phase] = [.writing, .waitingForFirstOutput, .waitingOnOperator, .runningTool(name: "bash")]
    checkProperty("PF-10.turnWatch", seed: 0x1001, iterations: 120, generate: { rng in
      (rng.nextBool(), rng.nextBool(), rng.nextBool(), rng.pick(phases), rng.nextInt(in: 0...1440), rng.nextBool())
    }) { live, open, realign, phase, secs, ack in
      let facts = TurnWatch.Facts(linkLive: live, turnOpen: open, realigning: realign, phase: phase, silence: .seconds(secs), acknowledged: ack, interval: TurnWatch.silenceInterval)
      let v = TurnWatch.verdict(facts)
      let stallable = live && open && !realign && !ack && (phase == .writing || phase == .waitingForFirstOutput)
      if stallable && secs >= 720 {
        guard case .stalled = v else { return "expected .stalled at \(secs)s, got \(v)" }
      } else if case .stalled = v { return "unexpected .stalled for live=\(live) open=\(open) realign=\(realign) phase=\(phase) secs=\(secs) ack=\(ack)" }
      return nil
    }
  }
  @Test("PF-10 ReasoningEffort lookup, OutboxEntry FIFO/Codable & banner dismiss non-stickiness") @MainActor func composerOutboxAndBanner() async {
    checkProperty("PF-10.outbox", seed: 0x1002, iterations: 60, generate: { rng in
      (0..<rng.nextInt(in: 1...6)).map { i in
        OutboxEntry(id: "e-\(i)", sessionID: "s1", text: rng.nextASCII(length: 1...30), attachments: [], requestID: "req-\(i)", queuedAt: Double(i))
      }
    }) { entries in
      do {
        let data = try JSONEncoder().encode(entries)
        let decoded = try JSONDecoder().decode([OutboxEntry].self, from: data)
        guard decoded == entries && decoded.map(\.id) == entries.map(\.id) else { return "FIFO/Codable mismatch" }
        let reasoning = ModelReasoning(efforts: [ReasoningEffort(id: "high", name: "High")], defaultEffort: "high")
        guard reasoning.name(of: "high") == "High" && reasoning.name(of: "missing") == nil else { return "effort lookup failed" }
        return nil
      } catch { return "encode/decode failed: \(error)" }
    }
    struct FailPrompt: SessionPromptTransport {
      func sendPrompt(_ payload: JSONValue) async throws -> JSONValue { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.internalError, message: "boom")) }
    }
    let store = makeTestStore(stem: "pf10", promptTransport: FailPrompt())
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(await store.send("one") == false)
    #expect(store.composerError != nil && store.errorMessage != nil)
    store.clearComposerError()
    #expect(store.composerError == nil && store.errorMessage != nil)
    #expect(await store.send("two") == false)
    #expect(store.composerError != nil)
    let permsJSON: JSONValue = .object(["current": .object(["id": .string("auto"), "name": .string("Auto")]), "options": .array([.object(["id": .string("auto"), "name": .string("Auto")])]), "custom": .bool(false)])
    let perms = SessionPermissions.parse(permsJSON)
    #expect(perms?.current.id == "auto" && perms?.options.count == 1)
    let promptReq = SessionPromptRequest.payload(sessionID: "s1", text: "hi", requestID: "r1", attachments: [])
    #expect(promptReq["sessionId"]?.stringValue == "s1" && promptReq["text"]?.stringValue == "hi")
  }
}
// MARK: - PF-11: TeamPeopleRow, TeamHubStore & BoardStore Coherence
@Suite("PF-11 TeamPeopleRow, TeamHubStore & BoardStore Coherence")
struct PropertyTestsPF11 {
  @Test("PF-11 TeamPeopleRow isMe strictly by accountUserID & handle never bare @") func teamPeopleRowIdentityAndHandle() {
    checkProperty("PF-11.peopleRow", seed: 0x1101, iterations: 100, generate: { rng in
      let uid1 = "u-\(rng.nextASCII(length: 4...6))"
      let uid2 = "u-\(rng.nextASCII(length: 4...6))"
      let name = rng.pick(["Alice", "", "   ", "@", "@@", "@bob", "Bob Smith"])
      let email = rng.pick(["a@b.com", "  ", "@x", "user@example.com"])
      return (uid1, uid2, name, email)
    }) { uid1, uid2, name, email in
      let t0 = Date(timeIntervalSince1970: 1_700_000_000)
      let member = TeamMember(id: "m1", teamID: "t1", githubUserID: 1, githubUsername: name, mentionHandle: name, displayName: name, avatarURL: nil, accountUserID: uid1, role: "member", status: "active", createdAt: t0, updatedAt: t0)
      let account = AccountUser(id: uid2, email: email, displayName: name, createdAt: t0)
      let isMe = TeamPeopleRow.isMe(member, account: account)
      guard isMe == (uid1 == uid2) else { return "isMe=\(isMe) did not match accountUserID equality" }
      if let h = TeamPeopleRow.handle(of: member) {
        if h == "@" || h.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || h.hasPrefix("@") { return "invalid mention handle '\(h)'" }
      }
      return nil
    }
  }
  @Test("PF-11 TeamHubStore review write updates local issue immediately") @MainActor func teamHubStoreReviewImmediateUpdate() async {
    let tokens = TeamHubTokens(accessToken: "tok", refreshToken: TeamHubFixture.refreshToken, expiresIn: 7_200, issuedAt: TeamHubFixture.now)
    let done = TeamHubFixture.issue(status: "done")
    let transport = RecordingTeamHubTransport(
      TeamHubHTTPResponse(status: 200, body: TeamHubFixture.json(TeamHubFixture.inbox)),
      TeamHubHTTPResponse(status: 200, body: TeamHubFixture.json(TeamHubFixture.reviewApproved)),
      TeamHubHTTPResponse(status: 200, body: TeamHubFixture.json(TeamHubFixture.issueBody(done))),
      TeamHubHTTPResponse(status: 200, body: TeamHubFixture.json(TeamHubFixture.activityPage("issue.approved"))),
      TeamHubHTTPResponse(status: 200, body: TeamHubFixture.json(TeamHubFixture.inbox(assigned: [])))
    )
    let account = TeamHubAccount(baseURL: TeamHubFixture.baseURL, transport: transport, vault: MemoryTeamHubCredential(tokens), now: { TeamHubFixture.now })
    account.restoreFromVault()
    let store = TeamHubStore(account: account)
    store.setTeam(TeamHubFixture.teamID)
    await store.refreshInbox()
    #expect(store.issue(id: TeamHubFixture.issueID)?.status == "in_review")
    let outcome = await store.approve(issueID: TeamHubFixture.issueID)
    #expect(outcome == .accepted)
    #expect(store.issue(id: TeamHubFixture.issueID)?.status == "done")
  }
  @Test("PF-11 BoardStore RowMerge + WireRows coherence across random reset/delta sequences") func boardRowMergeAndWireRowsCoherence() {
    struct MiniTask: Identifiable, Equatable { let id: String; let title: String }
    checkProperty("PF-11.wireRowsCoherence", seed: 0x1102, iterations: 60, generate: { rng in
      (0..<rng.nextInt(in: 2...15)).map { step -> (Bool, [(String, String)], [String]) in
        let isReset = step == 0 || rng.nextInt(in: 0...4) == 0
        let changed = (0..<rng.nextInt(in: 0...5)).map { _ in ("t\(rng.nextInt(in: 0...7))", "v\(step)-\(rng.nextInt(in: 0...9))") }
        let removed = (0..<rng.nextInt(in: 0...3)).map { _ in "t\(rng.nextInt(in: 0...7))" }
        return (isReset, changed, removed)
      }
    }) { steps in
      var rows: [MiniTask] = []
      var wire = WireRows([])
      var oracle: [String: String] = [:]
      for (isReset, changedPairs, removed) in steps {
        var dedupChanged: [MiniTask] = []
        var dedupWire: [JSONValue] = []
        var seen: Set<String> = []
        for (id, title) in changedPairs where seen.insert(id).inserted {
          dedupChanged.append(MiniTask(id: id, title: title))
          dedupWire.append(.object(["id": .string(id), "title": .string(title)]))
        }
        if isReset {
          rows = dedupChanged
          wire = WireRows(dedupWire)
          oracle = Dictionary(uniqueKeysWithValues: dedupChanged.map { ($0.id, $0.title) })
        } else {
          let validRemoved = removed.filter { oracle[$0] != nil }
          let merged = RowMerge.applyDelta(cached: rows, changed: dedupChanged, removed: validRemoved)
          rows = merged.rows
          wire.fold(changed: dedupWire, removed: validRemoved)
          for t in dedupChanged { oracle[t.id] = t.title }
          for r in validRemoved { oracle.removeValue(forKey: r) }
        }
        let ids = rows.map(\.id)
        guard let wireArray = wire.array(ordered: ids), wireArray.count == oracle.count else { return "WireRows count/order diverged from RowMerge" }
        for (row, w) in zip(rows, wireArray) {
          if oracle[row.id] != row.title || w["title"]?.stringValue != row.title { return "row \(row.id) diverged from oracle" }
        }
      }
      return nil
    }
  }
}
// MARK: - PF-12: PushRegistration, WatchBinding, DebugHooks & DeepLink
@Suite("PF-12 PushRegistration, WatchBinding, DebugHooks & DeepLink")
struct PropertyTestsPF12 {
  @Test("PF-12 PushRegistration.Ledger single-link idempotency & token normalisation idempotency") func pushLedgerAndTokenNormalisation() {
    checkProperty("PF-12.pushLedger", seed: 0x1201, iterations: 80, generate: { rng in
      let rawHex = rng.nextASCII(length: 64...64, alphabet: SplitMix64.hex)
      let padded = "  \(rawHex) \n"
      let ops = (0..<rng.nextInt(in: 2...16)).map { _ in rng.nextInt(in: 0...4) }
      return (padded, ops)
    }) { padded, ops in
      guard let req1 = PushRegistration.Request(deviceToken: padded, environment: .sandbox, bundle: "dev.dsh.Whale"), let req2 = PushRegistration.Request(deviceToken: req1.deviceToken, environment: .sandbox, bundle: "dev.dsh.Whale"), req1.deviceToken == req2.deviceToken else { return "normalisedToken not idempotent" }
      var ledger = PushRegistration.Ledger()
      _ = ledger.nextEpoch()
      var registered = false
      var inFlight = false
      for op in ops {
        switch op {
        case 0:
          let d = ledger.begin(epoch: ledger.epoch, request: req1)
          let expected: PushRegistration.Ledger.Decision = registered ? .skip : (inFlight ? .join : .send)
          guard d == expected else { return "begin returned \(d), expected \(expected)" }
          if d == .send { inFlight = true }
        case 1:
          if inFlight {
            let ok = ledger.settle(epoch: ledger.epoch, request: req1, outcome: .registered)
            guard ok else { return "current-epoch settle returned false" }
            inFlight = false; registered = true
          }
        case 2:
          if inFlight {
            _ = ledger.settle(epoch: ledger.epoch, request: req1, outcome: .failed(code: "err", retryable: true))
            inFlight = false
          }
        case 3:
          let staleOk = ledger.settle(epoch: ledger.epoch - 1, request: req1, outcome: .registered)
          if staleOk { return "stale-epoch settle mutated ledger" }
        default:
          _ = ledger.nextEpoch()
          registered = false; inFlight = false
        }
      }
      return nil
    }
  }
  @Test("PF-12 WatchBinding identity isolation: late release(old) never disarms new") func watchBindingIdentityIsolation() {
    final class Subject {}
    checkProperty("PF-12.watchBinding", seed: 0x1202, iterations: 80, generate: { rng in
      (0..<rng.nextInt(in: 2...20)).map { _ in (rng.nextInt(in: 0...3), rng.nextInt(in: 0...2)) }
    }) { ops in
      let pool = [Subject(), Subject(), Subject()]
      var binding = WatchBinding()
      var current: Subject?
      for (op, idx) in ops {
        let s = pool[idx]
        switch op {
        case 0:
          binding.armed(s); current = s
        case 1:
          binding.release(s)
          if current === s { current = nil }
        case 2:
          binding.disarm(); current = nil
        default: break
        }
        for candidate in pool {
          let expectedNeeds = !(current === candidate)
          if binding.needsArming(for: candidate) != expectedNeeds { return "WatchBinding identity violation after op \(op)" }
        }
      }
      return nil
    }
  }
  @Test("PF-12 DebugLaunchHooks consume-once & DeepLink parse safety") func debugHooksAndDeepLinkSafety() {
    for sheet in DebugSheetHook.Sheet.allCases {
      #expect(DebugSheetHook.resolve(raw: sheet.rawValue, alreadyOpened: false) == sheet)
      #expect(DebugSheetHook.resolve(raw: sheet.rawValue, alreadyOpened: true) == nil)
    }
    #expect(DebugForkHook.resolve(armed: true, alreadyOpened: false) == true)
    #expect(DebugForkHook.resolve(armed: true, alreadyOpened: true) == false)
    checkProperty("PF-12.deepLink", seed: 0x1203, iterations: 120, generate: { rng in
      let sid = rng.nextASCII(length: 1...16)
      let key = "\(sid)/\(rng.nextASCII(length: 1...12))"
      let junk = rng.nextUnicode(length: 0...30)
      return (sid, key, junk)
    }) { sid, key, junk in
      _ = try? DeepLink.parse(junk)
      _ = try? DeepLink.parse("whale://\(junk)")
      do {
        guard try DeepLink.parse("whale://") == .root else { return "root failed" }
        guard try DeepLink.parse("whale://session/\(sid)") == .session(id: sid) else { return "session roundtrip failed" }
        guard try DeepLink.parse("whale://answer?session=\(sid)&key=\(key)") == .answer(sessionID: sid, key: key) else { return "answer roundtrip failed" }
        guard try DeepLink.parse("whale://new?workspace=\(sid)") == .new(workspace: sid, preset: nil) else { return "new failed" }
        guard try DeepLink.parse("whale://running?focus=\(sid)") == .running(focus: sid) else { return "running failed" }
        return nil
      } catch { return "valid deep link failed: \(error)" }
    }
  }
}
