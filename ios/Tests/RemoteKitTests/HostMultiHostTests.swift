import Foundation
import Testing
@testable import RemoteKit

private final class MHFrameLog: @unchecked Sendable {
  private let lock = NSLock()
  private var items: [(String, JSONValue)] = []
  func append(_ method: String, _ payload: JSONValue) { lock.withLock { items.append((method, payload)) } }
  var all: [(String, JSONValue)] { lock.withLock { items } }
  var methods: [String] { lock.withLock { items.map(\.0) } }
}

private final class MHOpsFake: OpsTransport, @unchecked Sendable {
  let log = MHFrameLog()
  private let capsValue: Set<String>?
  private let handler: @Sendable (String, JSONValue) throws -> JSONValue
  init(caps: Set<String>? = nil, handler: @escaping @Sendable (String, JSONValue) throws -> JSONValue) {
    self.capsValue = caps; self.handler = handler
  }
  func opsRequest(_ method: String, payload: JSONValue) async throws -> JSONValue {
    log.append(method, payload)
    return try handler(method, payload)
  }
  func opsCapabilities() async -> Set<String>? { capsValue }
}

private actor MHLightFake: HostLightTransport {
  private var stateValue: LinkState = .idle
  private let caps: Set<String>
  private let stream: AsyncStream<BridgeSignal>
  private let continuation: AsyncStream<BridgeSignal>.Continuation
  private var starts = 0
  private var stops = 0
  private var methods: [String] = []
  private let tag: String
  init(caps: Set<String> = [ProtocolV1.pushCapability, ProtocolV1.pushPrefsCapability, ProtocolV1.hostOpsCapability, ProtocolV1.approvalsQueryCapability, ProtocolV1.questionListCapability, ProtocolV1.jobsCapability], tag: String = "studio") {
    self.caps = caps; self.tag = tag
    let pair = AsyncStream<BridgeSignal>.makeStream()
    self.stream = pair.stream; self.continuation = pair.continuation
  }
  func startLink() async { starts += 1 }
  func stopLink() async { stops += 1; stateValue = .closed }
  func linkState() async -> LinkState { stateValue }
  func setStateSilently(_ state: LinkState) { stateValue = state }
  func opsCapabilities() async -> Set<String>? { caps }
  func opsEventStream() async -> AsyncStream<BridgeSignal> { stream }
  func snapshot() -> (starts: Int, stops: Int, methods: [String]) { (starts, stops, methods) }
  func opsRequest(_ method: String, payload: JSONValue) async throws -> JSONValue {
    methods.append(method)
    switch method {
    case ProtocolV1.Method.sessionList:
      return .object(["sessions": .array([
        .object(["id": .string("s-running"), "title": .string("Build"), "agentRunning": .bool(true), "updatedAt": .int(100)]),
        .object(["id": .string("s-wait"), "title": .string("Review"), "agentRunning": .bool(false), "updatedAt": .int(90)]),
      ])])
    case ProtocolV1.Method.approvalList:
      return .object(["complete": .bool(true), "approvals": .array([
        .object(["id": .string("aid-b"), "sessionId": .string("s-wait"), "toolName": .string("bash"), "summary": .string("run build")]),
      ])])
    case ProtocolV1.Method.questionList:
      return .object(["complete": .bool(true), "questions": .array([])])
    case ProtocolV1.Method.jobsList:
      return .object(["scope": .string("unowned"), "jobs": .array([
        .object(["id": .string("job-fail"), "kind": .string("test"), "status": .string("failed"), "label": .string("suite")]),
      ])])
    case ProtocolV1.Method.hostReadiness:
      return .object(["ready": .bool(true), "proto": .int(1), "minor": .int(23), "hostTag": .string(tag),
        "domains": .object(["session": .object(["available": .bool(true)])])])
    default:
      return .object(["ok": .bool(true)])
    }
  }
}

private func mhHost(_ id: String, origin: String = "ws://127.0.0.1:19395") -> PairedHost {
  let now = Date(timeIntervalSince1970: 1_000)
  return PairedHost(id: id, alias: "Mac " + String(id.suffix(2)), origin: origin, deviceID: "dev-" + id,
    pairedAt: now, lastUsedAt: now)
}

private func mhQuestionPayload(session: String, call: String, questions: [(String, [String])]) -> JSONValue {
  .object([
    "sessionId": .string(session), "callId": .string(call), "state": .string("open"),
    "questions": .array(questions.map { id, options in
      .object([
        "id": .string(id), "question": .string("Pick " + id),
        "options": .array(options.map { .object(["label": .string($0)]) }),
      ])
    }),
  ])
}

@Suite("multi-host aggregation, deep links, strict notification actions, and readiness")
struct HostMultiHostTests {
  @Test func hostLedgerHostTagMappingUniquenessAndCleanup() throws {
    let suite = "mh-ledger-" + UUID().uuidString
    let ud = try #require(UserDefaults(suiteName: suite))
    defer { ud.removePersistentDomain(forName: suite) }
    let secrets = InMemSecrets()
    let ledger = HostLedger(suiteName: suite, secrets: secrets)
    try ledger.add(mhHost("h-aaaaaaaa"), token: "tok-a")
    try ledger.add(mhHost("h-bbbbbbbb"), token: "tok-b")
    ledger.recordHostTag("studio", for: "h-aaaaaaaa")
    #expect(ledger.hostID(forTag: "studio") == "h-aaaaaaaa")
    #expect(ledger.hostID(forTag: " studio ") == "h-aaaaaaaa")
    ledger.recordHostTag("studio", for: "h-bbbbbbbb")
    #expect(ledger.hostID(forTag: "studio") == nil)
    ledger.recordHostTag("workshop", for: "h-bbbbbbbb")
    let reopened = HostLedger(suiteName: suite, secrets: secrets)
    #expect(reopened.hostTag(for: "h-aaaaaaaa") == "studio")
    #expect(reopened.hostID(forTag: "workshop") == "h-bbbbbbbb")
    try ledger.forget("h-bbbbbbbb")
    #expect(ledger.hostTag(for: "h-bbbbbbbb") == nil)
    #expect(ledger.hostID(forTag: "studio") == "h-aaaaaaaa")
  }

  @Test func hostDeepLinkRoundTripAndStripping() throws {
    let url = try #require(HostDeepLink.sessionURL(
      sessionID: "s-42", hostID: "h-aaaaaaaa", approvalID: "aid_99"))
    #expect(HostDeepLink.hostID(from: url) == "h-aaaaaaaa")
    #expect(HostDeepLink.approvalID(from: url) == "aid_99")
    let link = try DeepLink.parse(url)
    #expect(link == .session(id: "s-42"))
    #expect(DeepLink.consumeApprovalID(sessionID: "s-42") == "aid_99")
    let stripped = HostDeepLink.urlRemovingApprovalAndHost(url)
    #expect(HostDeepLink.hostID(from: stripped) == nil)
    #expect(HostDeepLink.approvalID(from: stripped) == nil)
    #expect(try DeepLink.parse(stripped) == .session(id: "s-42"))
    #expect(HostDeepLink.sessionURL(sessionID: "bad/id") == nil)
    #expect(HostDeepLink.sessionURL(sessionID: "s", approvalID: "a b") == nil)
  }

  @Test func pureOverviewPrioritizesAcrossHosts() {
    let a = HostAggregateSummary.build(
      hostID: "h-a", isLive: true, linkWord: "live",
      sessions: [RemoteSession(id: "s1", title: "One", updatedAt: 10, agentRunning: true)],
      approvals: [SessionStore.ApprovalPrompt(id: "aid1", sessionID: "s1", summary: "Allow?", toolName: "bash")],
      questions: [], jobs: [])
    let b = HostAggregateSummary.build(
      hostID: "h-b", isLive: true, linkWord: "live",
      sessions: [RemoteSession(id: "s2", title: "Two", updatedAt: 20, agentRunning: true)],
      approvals: [],
      questions: [QuestionRequest(sessionID: "s2", callID: "c1", state: "open", questions: [
        RemoteQuestion(id: "q1", question: "Choose", options: [QuestionOption(label: "Yes")])])],
      jobs: [JobView(id: "j1", kind: "build", label: "CI", status: .failed, ownerSessionID: "s2")])
    let overview = MultiHostAggregator.overview(
      summaries: [b, a], aliases: ["h-a": "Laptop", "h-b": "Studio"], preferredOrder: ["h-a", "h-b"])
    #expect(overview.hostCount == 2 && overview.liveHostCount == 2)
    #expect(overview.runningCount == 2 && overview.waitingCount == 2 && overview.failureCount == 1)
    #expect(overview.todos.map(\.kind) == [.approval, .question, .failedJob])
    #expect(overview.todos.first?.hostAlias == "Laptop")
    #expect(overview.todos[2].deepLinkURL != nil)
  }

  @Test func refreshPolicyAvoidsShortIntervalPolling() {
    let policy = HostRefreshPolicy(autoInterval: 20, eventMinimumGap: 10)
    let t0 = Date(timeIntervalSince1970: 1_000)
    #expect(policy.shouldAutoRefresh(now: t0, lastAttempt: nil))
    #expect(!policy.shouldAutoRefresh(now: t0.addingTimeInterval(3), lastAttempt: t0))
    #expect(policy.shouldAutoRefresh(now: t0.addingTimeInterval(20), lastAttempt: t0))
    #expect(!policy.shouldRefreshForEvent(now: t0.addingTimeInterval(2), lastEventRefresh: t0))
    #expect(policy.shouldRefreshForEvent(now: t0.addingTimeInterval(10), lastEventRefresh: t0))
  }

  @Test func actionResolverBindsExactApprovalIDAndDegradesUnknownQuestion() throws {
    let allowID = NotificationDecision.approval(decision: ProtocolV1.ApprovalDecision.allowedOnce).identifier
    let info: [AnyHashable: Any] = [
      "s": "s-1", "st": "approval", "approvalId": "aid-7", "hostTag": "studio",
      "url": "whale://session/s-1",
    ]
    let resolved = NotificationActionResolver.resolve(
      actionIdentifier: allowID, categoryIdentifier: NotificationCategories.approvalIdentifier, userInfo: info)
    #expect(resolved == .approval(
      sessionID: "s-1", approvalID: "aid-7", decision: ProtocolV1.ApprovalDecision.allowedOnce, hostID: nil, hostTag: "studio"))
    let noAid = NotificationActionResolver.resolve(
      actionIdentifier: allowID, categoryIdentifier: NotificationCategories.approvalIdentifier,
      userInfo: ["s": "s-1"])
    guard case .ignore = noAid else { Issue.record("missing aid must never resolve to an approval"); return }
    let exact = try #require(ApprovalNotificationAction(
      approvalID: "aid-v2", decision: ProtocolV1.ApprovalDecision.rejected))
    let okV2 = NotificationActionResolver.resolve(actionIdentifier: exact.identifier, userInfo: ["s": "s-1", "approvalId": "aid-v2"])
    #expect(okV2 == .approval(
      sessionID: "s-1", approvalID: "aid-v2", decision: ProtocolV1.ApprovalDecision.rejected, hostID: nil, hostTag: nil))
    if case .ignore = NotificationActionResolver.resolve(
      actionIdentifier: exact.identifier, userInfo: ["s": "s-1", "approvalId": "different"]) {} else {
      Issue.record("mismatched approval id must be refused")
    }
    let banner = NotificationActionResolver.resolve(
      actionIdentifier: NotificationActionResolver.defaultActionIdentifier, userInfo: info.merging(["hostId": "h-aaaaaaaa"]) { _, new in new })
    guard case .openSession(let url, _, _) = banner else { Issue.record("banner should open session"); return }
    #expect(url.absoluteString.hasPrefix("whale://session/s-1?"))
    #expect(HostDeepLink.approvalID(from: url) == "aid-7")
    #expect(HostDeepLink.hostID(from: url) == "h-aaaaaaaa")
    #expect(HostDeepLink.hostTag(from: url) == "studio")
    let qInfo: [AnyHashable: Any] = ["s": "s-q", "st": "question", "questionKey": "s-q/call-9", "url": "whale://session/s-q"]
    for action in [NotificationActionResolver.defaultActionIdentifier, "stale.unknown.option.button"] {
      let fallback = NotificationActionResolver.resolve(
        actionIdentifier: action,
        categoryIdentifier: NotificationCategories.questionCategoryPrefix + "abc123", userInfo: qInfo)
      guard case .openSession(let openURL, _, _) = fallback else { Issue.record("unknown question category must open session"); continue }
      #expect(HostDeepLink.hostID(from: openURL) == nil)
      #expect(HostDeepLink.questionKey(from: openURL) == "s-q/call-9")
    }
    if case .ignore = NotificationActionResolver.resolve(actionIdentifier: "unknown.custom", categoryIdentifier: "other", userInfo: info) {} else {
      Issue.record("unknown custom action must be ignored")
    }
    if case .ignore = NotificationActionResolver.resolve(
      actionIdentifier: NotificationActionResolver.dismissActionIdentifier, userInfo: info) {} else {
      Issue.record("dismiss must be ignored")
    }
  }

  @Test func approvalSettlerReReadsApprovalListAndNeverFallsBack() async throws {
    let allow = ProtocolV1.ApprovalDecision.allowedOnce
    let fake = MHOpsFake { method, _ in
      switch method {
      case ProtocolV1.Method.approvalList:
        return .object(["complete": .bool(true), "approvals": .array([
          .object(["id": .string("other-aid"), "sessionId": .string("s1"), "summary": .string("other"), "toolName": .string("bash")]),
          .object(["id": .string("wanted-aid"), "sessionId": .string("s1"), "summary": .string("wanted"), "toolName": .string("edit")]),
        ])])
      case ProtocolV1.Method.approvalResolve: return .object(["ok": .bool(true)])
      default: throw BridgeFailure(code: ProtocolV1.Code.internalError, message: "unexpected")
      }
    }
    let ok = await NotificationApprovalSettler.settle(
      transport: fake, sessionID: "s1", approvalID: "wanted-aid", decision: allow)
    #expect(ok == .resolved)
    #expect(fake.log.methods == [ProtocolV1.Method.approvalList, ProtocolV1.Method.approvalResolve])
    #expect(fake.log.all.last?.1["id"] == .string("wanted-aid"))
    #expect(fake.log.all.last?.1["decision"] == .string(allow))
    let absent = await NotificationApprovalSettler.settle(
      transport: fake, sessionID: "s1", approvalID: "absent-aid", decision: allow)
    #expect(absent == .notOpen)
    #expect(fake.log.methods.filter { $0 == ProtocolV1.Method.approvalResolve }.count == 1)
    let wrongSession = await NotificationApprovalSettler.settle(
      transport: fake, sessionID: "s2", approvalID: "wanted-aid", decision: allow)
    #expect(wrongSession == .notOpen)
  }

  @Test func approvalSettlerNeverBlindlyRetriesTimeoutOrLinkDown() async {
    let timeoutFake = MHOpsFake { method, _ in
      if method == ProtocolV1.Method.approvalList {
        return .object(["complete": .bool(true), "approvals": .array([
          .object(["id": .string("aid-t"), "sessionId": .string("s1"), "summary": .string("s"), "toolName": .string("t")]),
        ])])
      }
      throw BridgeRequestFailure.timeout(method: method)
    }
    let outcome = await NotificationApprovalSettler.settle(
      transport: timeoutFake, sessionID: "s1", approvalID: "aid-t", decision: ProtocolV1.ApprovalDecision.rejected)
    guard case .uncertain = outcome else { Issue.record("timeout must be uncertain, not retried"); return }
    #expect(timeoutFake.log.methods.filter { $0 == ProtocolV1.Method.approvalResolve }.count == 1)
    let downFake = MHOpsFake { _, _ in .object([:]) }
    let down = await NotificationApprovalSettler.settle(
      transport: downFake, sessionID: "s1", approvalID: "aid-t", decision: ProtocolV1.ApprovalDecision.rejected, linkIsLive: false)
    #expect(down == .notSent("host link is not live"))
    #expect(downFake.log.methods.isEmpty)
  }

  @Test func questionSettlerTargetsExactSubQuestionOption() async {
    let payload = mhQuestionPayload(session: "s-q", call: "c-1", questions: [("q1", ["A", "B"]), ("q2", ["X", "Y"])])
    let fake = MHOpsFake { method, _ in
      if method == ProtocolV1.Method.questionList {
        return .object([
          "complete": .bool(true),
          "questions": .array([
            .object([
              "key": .string("s-q/c-1"), "sessionId": .string("s-q"), "payload": payload,
            ]),
          ]),
        ])
      }
      return .object(["ok": .bool(true)])
    }
    let ok = await NotificationQuestionSettler.settle(
      transport: fake, sessionID: "s-q", key: "s-q/c-1", questionID: "q2", option: "Y")
    #expect(ok == .resolved)
    #expect(fake.log.methods == [ProtocolV1.Method.questionList, ProtocolV1.Method.questionAnswer])
    let answers = fake.log.all.last?.1["answers"]?.arrayValue
    #expect(answers?.first?["id"] == .string("q2"))
    #expect(answers?.first?["selected"] == .array([.string("Y")]))
    let bad = await NotificationQuestionSettler.settle(
      transport: fake, sessionID: "s-q", key: "s-q/c-1", questionID: "q2", option: "A")
    #expect(bad == .notOpen)
    #expect(fake.log.methods.filter { $0 == ProtocolV1.Method.questionAnswer }.count == 1)
  }

  @Test func pushPreferencesWireMatchesBridgePolicyAndSyncsPerDevice() async throws {
    var prefs = NotificationPreferences(tier: .decisionsOnly, quietHours: .init(isEnabled: true, startMinute: 22 * 60, endMinute: 7 * 60))
    prefs.setMuted(true, sessionID: "s-b"); prefs.setMuted(true, sessionID: "s-a")
    prefs.setMuted(true, sessionID: "bad\u{0007}id")
    prefs.setMuted(true, sessionID: String(repeating: "x", count: 201))
    let payload = PushPreferencesWire.payload(prefs, timeZone: "UTC")
    #expect(payload["tier"] == .string("decisions"))
    #expect(payload["quietHours"]?["enabled"] == .bool(true))
    #expect(payload["quietHours"]?["isEnabled"] == nil)
    #expect(payload["mutedSessions"] == .array([.string("s-a"), .string("s-b")]))
    #expect(payload["timeZone"] == .string("UTC"))
    let roundTrip = try #require(PushPreferencesWire.parsePreferences(.object(["preferences": payload])))
    #expect(roundTrip.tier == prefs.tier && roundTrip.quietHours == prefs.quietHours)
    #expect(roundTrip.mutedSessionIDs == Set(["s-a", "s-b"]))
    var huge = NotificationPreferences()
    for i in 0..<700 { huge.setMuted(true, sessionID: String(format: "s-%04d", i)) }
    #expect(PushPreferencesWire.cleanMutedSessions(huge.mutedSessionIDs).count == 512)
    let oldFake = MHOpsFake(caps: [ProtocolV1.pushCapability]) { _, _ in .object([:]) }
    #expect(await PushPreferencesSync.send(transport: oldFake, preferences: prefs) == .unsupported)
    #expect(oldFake.log.methods.isEmpty)
    let newFake = MHOpsFake(caps: [ProtocolV1.pushPrefsCapability]) { method, body in
      #expect(method == ProtocolV1.Method.pushPrefs)
      return .object(["preferences": body])
    }
    let cleanExpected = NotificationPreferences(tier: .decisionsOnly, mutedSessionIDs: ["s-a", "s-b"], quietHours: prefs.quietHours)
    #expect(await PushPreferencesSync.send(transport: newFake, preferences: prefs, timeZone: "UTC") == .synced(cleanExpected))
    #expect(newFake.log.methods == [ProtocolV1.Method.pushPrefs])
  }

  @Test func readinessGateBlocksUnreadyDomainsAndDegradesLegacyHost() async {
    let notReady = HostReadiness.parse(.object([
      "ready": .bool(false),
      "domains": .object([
        "session": .object(["available": .bool(false)]),
        "push": .object(["available": .bool(false)]),
      ]),
    ]))
    let blocked = LongRunReadinessGate.evaluate(readiness: notReady, linkIsLive: true)
    #expect(!blocked.canProceed && !blocked.blockers.isEmpty)
    let noLink = LongRunReadinessGate.evaluate(readiness: nil, linkIsLive: false)
    #expect(!noLink.canProceed)
    let legacyFake = MHOpsFake(caps: [ProtocolV1.pushCapability]) { _, _ in .object([:]) }
    let legacy = await LongRunReadinessGate.check(transport: legacyFake, linkIsLive: true)
    #expect(legacy.canProceed && !legacy.checked)
    #expect(legacyFake.log.methods.isEmpty)
    let pushOnlyOff = HostReadiness.parse(.object([
      "ready": .bool(true), "domains": .object([
        "session": .object(["available": .bool(true)]), "push": .object(["available": .bool(false)]),
      ]),
    ]))
    #expect(LongRunReadinessGate.evaluate(readiness: pushOnlyOff, linkIsLive: true).canProceed)
    #expect(!LongRunReadinessGate.evaluate(readiness: pushOnlyOff, linkIsLive: true, requirePush: true).canProceed)
  }

  @MainActor @Test func poolNeverConnectsActiveHostAndReusesPersistentSockets() async throws {
    let hostA = mhHost("h-aaaa0001"), hostB = mhHost("h-bbbb0002"), hostC = mhHost("h-cccc0003")
    let fakeA = MHLightFake(tag: "alpha")
    let fakeB = MHLightFake(tag: "beta")
    let fakeC = MHLightFake(tag: "gamma")
    let pool = HostAggregationStore(log: EventLog(fileStem: "mh-pool-tests")) { host in
      switch host.id {
      case hostA.id: return fakeA
      case hostB.id: return fakeB
      default: return fakeC
      }
    }
    await pool.sync(hosts: [hostA, hostB, hostC], activeID: hostA.id)
    #expect(await fakeA.snapshot().starts == 0)
    #expect(await fakeB.snapshot().starts == 1)
    #expect(pool.transport(for: hostA.id) == nil)
    #expect(pool.transport(for: hostB.id) != nil)
    await fakeB.setStateSilently(.live(paired: true))
    await pool.refresh(hostID: hostB.id, manual: true)
    var snapB = await fakeB.snapshot()
    let readsAfterFirst = snapB.methods.filter { $0 == ProtocolV1.Method.sessionList }.count
    #expect(readsAfterFirst == 1)
    #expect(pool.summary(for: hostB.id)?.isLive == true)
    #expect(pool.summary(for: hostB.id)?.runningCount == 1)
    #expect(pool.summary(for: hostB.id)?.waitingCount == 1)
    #expect(pool.summary(for: hostB.id)?.failureCount == 1)
    await pool.refresh(hostID: hostB.id, manual: false)
    snapB = await fakeB.snapshot()
    #expect(snapB.methods.filter { $0 == ProtocolV1.Method.sessionList }.count == readsAfterFirst)
    await pool.refresh(hostID: hostB.id, manual: true)
    snapB = await fakeB.snapshot()
    #expect(snapB.methods.filter { $0 == ProtocolV1.Method.sessionList }.count == readsAfterFirst + 1)
    #expect(snapB.starts == 1 && snapB.stops == 0)
    await pool.sync(hosts: [hostA, hostB, hostC], activeID: hostB.id)
    #expect(pool.transport(for: hostB.id) == nil)
    #expect(pool.transport(for: hostA.id) != nil)
    #expect(await fakeB.snapshot().stops == 1)
    await pool.stop()
  }
}