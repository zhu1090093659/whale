import Foundation
import Testing
@testable import RemoteKit

final class OpsCallRecorder: SessionOpsTransport, @unchecked Sendable {
  typealias Handler = @Sendable (String, JSONValue) async throws -> JSONValue
  private let lock = NSLock()
  private var callsStorage: [(String, JSONValue)] = []
  private let handler: Handler
  init(_ handler: @escaping Handler) { self.handler = handler }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    lock.withLock { callsStorage.append((method, payload)) }
    return try await handler(method, payload)
  }
  var calls: [(String, JSONValue)] { lock.lock(); defer { lock.unlock() }; return callsStorage }
  func payloads(_ method: String) -> [JSONValue] { calls.filter { $0.0 == method }.map { $0.1 } }
  func count(_ method: String) -> Int { payloads(method).count }
}

private final class ApprovalListBox: @unchecked Sendable {
  private let lock = NSLock()
  private var value: JSONValue
  private var gate: Bool
  private var enteredFlag = false
  init(_ value: JSONValue, gated: Bool = false) { self.value = value; self.gate = gated }
  func get() -> JSONValue { lock.lock(); defer { lock.unlock() }; return value }
  func set(_ newValue: JSONValue) { lock.lock(); value = newValue; lock.unlock() }
  func enter() { lock.lock(); enteredFlag = true; lock.unlock() }
  var entered: Bool { lock.lock(); defer { lock.unlock() }; return enteredFlag }
  var released: Bool { lock.lock(); defer { lock.unlock() }; return !gate }
  func release() { lock.lock(); gate = false; lock.unlock() }
}

private func approvalPromptJSON(
  id: String, session: String, summary: String = "run tests", reason: String? = nil,
  callID: String? = nil, createdAt: Double? = nil
) -> JSONValue {
  var obj: [String: JSONValue] = [
    "id": .string(id), "sessionId": .string(session), "summary": .string(summary),
    "toolName": .string("bash"),
  ]
  if let reason { obj["reason"] = .string(reason) }
  if let callID { obj["callId"] = .string(callID) }
  if let createdAt { obj["createdAt"] = .double(createdAt) }
  return .object(obj)
}

@Suite("v23 capability and transport contracts") struct V23ProtocolContractTests {
  @Test("all bridge v23 capabilities are declared once in hello and minor stays 1") func capabilitiesDeclared() {
    let expected = [
      "approvals.query.v1", "push.prefs.v1", "push.fcm.v1", "host.ops.v1",
      "jobs.output.v1", "jobs.kill.v1", "schedule.v1", "queue.v1",
      "queue.edit.v1", "search.v1", "session.file-references.v1", "prompt.file.v1",
      "files.read.v1", "diagnostics.v1",
    ]
    #expect(ProtocolV1.proto == 1 && ProtocolV1.minor == 1)
    #expect(ProtocolV1.clientCapabilities.count == 39)
    #expect(Set(ProtocolV1.clientCapabilities).count == ProtocolV1.clientCapabilities.count)
    for cap in expected {
      #expect(ProtocolV1.clientCapabilities.filter { $0 == cap }.count == 1)
    }
  }

  @Test("method and error codes match bridge-core and readOnlyMethods separates reads from writes") func methodAndReadOnlyTables() {
    #expect(ProtocolV1.Method.approvalList == "approval.list")
    #expect(ProtocolV1.Method.sessionQueue == "session.queue")
    #expect(ProtocolV1.Method.sessionQueueUpdate == "session.queue.update")
    #expect(ProtocolV1.Method.sessionQueueResume == "session.queue.resume")
    #expect(ProtocolV1.Method.searchGlobal == "search.global")
    #expect(ProtocolV1.Method.sessionFileReferences == "session.fileReferences")
    #expect(ProtocolV1.Method.sessionFileStage == "session.fileStage")
    #expect(ProtocolV1.Code.queueUnavailable == "queue-unavailable")
    #expect(ProtocolV1.Code.fileStageUnavailable == "file-stage-unavailable")
    let readOnly = [
      ProtocolV1.Method.approvalList, ProtocolV1.Method.sessionQueue, ProtocolV1.Method.searchGlobal,
      ProtocolV1.Method.sessionFileReferences, ProtocolV1.Method.hostReadiness, ProtocolV1.Method.devicesList,
      ProtocolV1.Method.jobsOutput, ProtocolV1.Method.scheduleCatalog, ProtocolV1.Method.scheduleList,
      ProtocolV1.Method.filesList, ProtocolV1.Method.filesRead, ProtocolV1.Method.diagnosticsLink,
      ProtocolV1.Method.pluginsList,
    ]
    for method in readOnly { #expect(!BridgeClient.isBusinessWrite(method), "expected read-only: \(method)") }
    let writes = [
      ProtocolV1.Method.sessionFileStage, ProtocolV1.Method.sessionQueueUpdate,
      ProtocolV1.Method.sessionQueueResume, ProtocolV1.Method.pushPrefs,
      ProtocolV1.Method.devicesRevoke, ProtocolV1.Method.jobsKill, ProtocolV1.Method.scheduleCreate,
    ]
    for method in writes { #expect(BridgeClient.isBusinessWrite(method), "expected write: \(method)") }
  }

  @Test("BridgeClient.signals() multicasts to independent subscribers") func signalsMulticast() async {
    let client = BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: EventLog())
    let first = await client.signals()
    let second = await client.signals()
    let a = Task { () -> Bool in
      for await signal in first { if case .link(.closed) = signal { return true } }
      return false
    }
    let b = Task { () -> Bool in
      for await signal in second { if case .link(.closed) = signal { return true } }
      return false
    }
    await client.stop()
    #expect(await a.value)
    #expect(await b.value)
  }
}

@Suite("approval multi-card and approval.list reconciliation") @MainActor struct ApprovalCoreV23Tests {
  private func makeStore(
    ops: SessionOpsTransport, answers: PendingCardAnswerTransport? = nil
  ) -> SessionStore {
    let store = makeTestStore(
      answerTransport: answers ?? FnAnswerTransport(), topicThreadDefaults: scratchDefaults("approval-v23"),
      opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.approvalsQueryCapability])
    return store
  }

  @Test("multiple approvals on one session keep context and reconcile by id") func multiCardContextAndList() async {
    let box = ApprovalListBox(.object([
      "approvals": .array([
        approvalPromptJSON(id: "ap1", session: "s1", summary: "Run A", reason: "First reason", callID: "c1", createdAt: 1_760_000_000_000),
        approvalPromptJSON(id: "ap2", session: "s1", summary: "Run B", reason: "Second reason", callID: "c2", createdAt: 1_760_000_001_000),
      ]), "complete": .bool(true),
    ]))
    let store = makeStore(ops: OpsCallRecorder { _, _ in box.get() }, answers: FnAnswerTransport())
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approvalPromptJSON(id: "ap1", session: "s1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approvalPromptJSON(id: "ap2", session: "s1"))
    #expect(store.pendingApprovalPrompts.map(\.id) == ["ap1", "ap2"])
    #expect(store.pendingApprovals(for: "s1").count == 2)

    await store.refreshPendingApprovals(reason: "unit")
    #expect(store.pendingApprovalPrompts.count == 2)
    #expect(store.pendingApprovalPrompts.first?.reason == "First reason")
    #expect(store.pendingApprovalPrompts.first?.callID == "c1")
    #expect(store.pendingApprovalPrompts.last?.createdAt == 1_760_000_001_000)

    // Host list now holds only ap2: reconcile retires ap1 and keeps ap2.
    box.set(.object([
      "approvals": .array([approvalPromptJSON(id: "ap2", session: "s1", reason: "Updated reason", callID: "c2")]),
      "complete": .bool(true),
    ]))
    await store.refreshPendingApprovals(reason: "unit-update")
    #expect(store.heldApprovalIDs == ["ap2"])
    #expect(store.pendingApprovalPrompts.first?.reason == "Updated reason")

    let resolved = await store.resolveApproval(ProtocolV1.ApprovalDecision.rejected, id: "ap2")
    #expect(resolved)
    #expect(store.heldApprovalIDs.isEmpty)
  }

  @Test("resolveApproval by id sends only that id and approval.list partial result never retires") func resolveExactIDAndPartialList() async {
    let spy = LockAnswerSpy()
    let box = ApprovalListBox(.object([
      "approvals": .array([approvalPromptJSON(id: "b1", session: "s1")]), "complete": .bool(false),
    ]))
    let store = makeStore(ops: OpsCallRecorder { _, _ in box.get() }, answers: spy)
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "b1", session: "s1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "b2", session: "s1"))
    await store.refreshPendingApprovals(reason: "partial")
    #expect(store.heldApprovalIDs == ["b1", "b2"])
    await store.resolveApproval(ProtocolV1.ApprovalDecision.allowedOnce, id: "b1")
    #expect(store.heldApprovalIDs == ["b2"])
    #expect(spy.sent.last?["id"]?.stringValue == "b1")
    #expect(spy.sent.last?["decision"]?.stringValue == ProtocolV1.ApprovalDecision.allowedOnce)
  }

  @Test("approval.list never retires a card announced after the list request started") func approvalListCE13Guard() async {
    let box = ApprovalListBox(.object(["approvals": .array([]), "complete": .bool(true)]), gated: true)
    let store = makeStore(ops: OpsCallRecorder { _, _ in
      box.enter()
      while !box.released { try? await Task.sleep(for: .milliseconds(5)) }
      return box.get()
    })
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "old", session: "s1"))
    let task = Task { await store.refreshPendingApprovals(reason: "gated") }
    #expect(await waitUntil { box.entered })
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "late", session: "s1"))
    box.release()
    _ = await task.value
    #expect(store.heldApprovalIDs == ["late"])
  }

  @Test("new socket automatically reads approval.list when approvals.query.v1 is served") func autoApprovalListOnLiveLink() async {
    let box = ApprovalListBox(.object([
      "approvals": .array([approvalPromptJSON(id: "host-ap", session: "s9", reason: "from list")]), "complete": .bool(true),
    ]))
    let ops = OpsCallRecorder { method, _ in
      if method == ProtocolV1.Method.approvalList { return box.get() }
      return .object([:])
    }
    let store = makeTestStore(topicThreadDefaults: scratchDefaults("auto-ap-list"), opsTransport: ops)
    store.hostCapabilitiesFixture = [ProtocolV1.approvalsQueryCapability]
    await store.adoptLink(.live(paired: true))
    #expect(await waitUntil { await store.heldApprovalIDs == ["host-ap"] })
    #expect(store.pendingApprovalPrompts.first?.reason == "from list")
  }

  @Test("deep links and notification actions carry aid and never fall back to another approval") func aidLinksAndNotificationAction() async throws {
    ApprovalDeepLinkInbox.shared.clear()
    let url = try #require(DeepLink.approvalURL(sessionID: "s1", approvalID: "aid_1-x"))
    let link = try DeepLink.parse(url)
    #expect(link == .session(id: "s1"))
    #expect(DeepLink.consumeApprovalID(sessionID: "s1") == "aid_1-x")
    #expect(DeepLink.consumeApprovalID(sessionID: "s1") == nil)
    let target = DeepLink.approvalTarget(userInfo: ["s": "s2", "approvalId": "aid-2"])
    #expect(target?.sessionID == "s2" && target?.approvalID == "aid-2")
    let aliasTarget = DeepLink.approvalTarget(userInfo: ["s": "s2", "aid": "aid-3"])
    #expect(aliasTarget?.approvalID == "aid-3")

    let action = try #require(ApprovalNotificationAction(approvalID: "aid_1-x", decision: ProtocolV1.ApprovalDecision.allowedOnce))
    let parsed = ApprovalNotificationAction.parse(action.identifier)
    #expect(parsed == action)
    #expect(ApprovalNotificationAction.parse(action.identifier.replacingOccurrences(of: ".allow.", with: ".maybe.")) == nil)
    #expect(ApprovalNotificationAction(approvalID: "", decision: ProtocolV1.ApprovalDecision.allowedOnce) == nil)
    #expect(ApprovalNotificationAction(approvalID: "ok", decision: "maybe") == nil)

    let answerSpy = AnswerCounter()
    let box = ApprovalListBox(.object([
      "approvals": .array([approvalPromptJSON(id: "other-id", session: "s1")]), "complete": .bool(true),
    ]))
    let store = makeTestStore(answerTransport: answerSpy, topicThreadDefaults: scratchDefaults("notif-ap"), opsTransport: OpsCallRecorder { _, _ in box.get() })
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.approvalsQueryCapability])
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "wanted-id", session: "s1"))
    // Host list does not have wanted-id: reconcile drops stale card and never resolves other-id.
    let denied = await store.resolveNotificationApproval(sessionID: "s1", approvalID: "wanted-id", decision: ProtocolV1.ApprovalDecision.allowedOnce)
    #expect(!denied)
    #expect(answerSpy.count == 0)
    #expect(store.heldApprovalIDs == ["other-id"])
    let approved = await store.resolveNotificationApproval(sessionID: "s1", approvalID: "other-id", decision: ProtocolV1.ApprovalDecision.allowedOnce)
    #expect(approved)
    #expect(answerSpy.ids == ["other-id"])
  }
}

private final class LockAnswerSpy: PendingCardAnswerTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var storage: [JSONValue] = []
  var sent: [JSONValue] { lock.lock(); defer { lock.unlock() }; return storage }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    lock.withLock { storage.append(payload) }
    return .object(["ok": .bool(true)])
  }
}

private final class AnswerCounter: PendingCardAnswerTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var payloads: [JSONValue] = []
  var count: Int { lock.lock(); defer { lock.unlock() }; return payloads.count }
  var ids: [String] { lock.lock(); defer { lock.unlock() }; return payloads.compactMap { $0["id"]?.stringValue } }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    lock.withLock { payloads.append(payload) }
    return .object(["ok": .bool(true)])
  }
}

@Suite("session queue and global search") @MainActor struct QueueAndSearchV23Tests {
  @Test("queue read works with queue.v1 and edits require queue.edit.v1") func queueCapabilitySeparation() async {
    let ops = OpsCallRecorder { method, _ in
      switch method {
      case ProtocolV1.Method.sessionQueue:
        return .object([
          "sessionId": .string("s1"), "running": .bool(true), "cursor": .int(4),
          "items": .array([.object([
            "itemId": .string("q1"), "placement": .string("queued"), "rpcId": .string("req-queue-1"),
            "text": .string("queued prompt"), "content": .array([.object(["type": .string("text"), "text": .string("queued prompt")])]),
          ])]),
        ])
      case ProtocolV1.Method.sessionQueueUpdate, ProtocolV1.Method.sessionQueueResume:
        return .object(["ok": .bool(true)])
      default: return .object([:])
      }
    }
    let store = makeTestStore(topicThreadDefaults: scratchDefaults("queue-v23"), opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.queueCapability])
    let snap = await store.refreshSessionQueue(sessionID: "s1")
    #expect(snap?.items.map(\.itemID) == ["q1"])
    #expect(snap?.items.first?.rpcId == "req-queue-1")
    #expect(SessionQueueItem(itemID: "legacy", placement: "queued", text: "t").rpcId == nil)
    #expect(SessionQueueSnapshot.parse(.object(["sessionId": .string("s1"), "items": .array([.object(["itemId": .string("q2"), "text": .string("x")])])]))?.items.first?.rpcId == nil)
    #expect(store.queueAvailable && !store.queueEditAvailable)
    let denied = await store.updateQueueItem(itemID: "q1", action: .edit(text: "changed"))
    #expect(!denied && ops.count(ProtocolV1.Method.sessionQueueUpdate) == 0)
    let deniedResume = await store.resumeSessionQueue(sessionID: "s1")
    #expect(!deniedResume)

    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.queueCapability, ProtocolV1.queueEditCapability])
    #expect(await store.updateQueueItem(sessionID: "s1", itemID: "q1", action: .edit(text: "changed")))
    #expect(await store.updateQueueItem(sessionID: "s1", itemID: "q1", action: .remove))
    #expect(await store.resumeSessionQueue(sessionID: "s1"))
    let updatePayloads = ops.payloads(ProtocolV1.Method.sessionQueueUpdate)
    #expect(updatePayloads[0]["action"]?.stringValue == "edit")
    #expect(updatePayloads[0]["text"]?.stringValue == "changed")
    #expect(updatePayloads[1]["action"]?.stringValue == "remove")
    #expect(updatePayloads[1]["text"] == nil)
    #expect(QueueUpdateAction.edit(text: "   ").payload(sessionID: "s1", itemID: "q1") == nil)
  }

  @Test("unavailable queue endpoint degrades capability instead of retrying") func queueUnavailableDegrades() async {
    let ops = OpsCallRecorder { _, _ in
      throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.queueUnavailable, message: "no state"))
    }
    let store = makeTestStore(topicThreadDefaults: scratchDefaults("queue-degrade"), opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.queueCapability])
    _ = await store.refreshSessionQueue(sessionID: "s1")
    #expect(!store.queueAvailable)
    #expect(ops.count(ProtocolV1.Method.sessionQueue) == 1)
  }

  @Test("global search payload, unavailable-index and unavailable-method handling") func globalSearchFlow() async throws {
    #expect(GlobalSearchRequest.payload(query: "   ") == nil)
    #expect(GlobalSearchRequest.payload(query: String(repeating: "x", count: 513)) == nil)
    let p = try #require(GlobalSearchRequest.payload(query: "  alpha  ", archived: .include, limit: 999, cursor: "cur-1"))
    #expect(p["query"]?.stringValue == "alpha" && p["limit"]?.intValue == 200)
    #expect(p["archived"]?.stringValue == "include" && p["cursor"]?.stringValue == "cur-1")

    let ops = OpsCallRecorder { method, _ in
      if method == ProtocolV1.Method.searchGlobal {
        return .object([
          "items": .array([.object([
            "sessionId": .string("s-42"), "title": .string("Session 42"), "field": .string("text"),
            "snippet": .string("matching snippet"), "highlights": .array([.object(["start": .int(1), "end": .int(5)])]),
          ])]),
          "hasMore": .bool(false), "available": .bool(true), "complete": .bool(true),
        ])
      }
      return .object([:])
    }
    let store = makeTestStore(topicThreadDefaults: scratchDefaults("search-v23"), opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.searchCapability])
    let page = try await store.globalSearch(query: "needle")
    #expect(page.items.map(\.sessionID) == ["s-42"])
    #expect(page.items.first?.highlights.first?.end == 5)
    #expect(page.available && page.complete && !page.hasMore)

    let unavailablePage = try GlobalSearchPage.parse(.object(["items": .array([]), "available": .bool(false), "hasMore": .bool(false), "complete": .bool(false)]))
    #expect(unavailablePage?.available == false && unavailablePage?.complete == false)

    let failingOps = OpsCallRecorder { _, _ in
      throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.searchUnavailable, message: "off"))
    }
    let failingStore = makeTestStore(topicThreadDefaults: scratchDefaults("search-off"), opsTransport: failingOps)
    failingStore.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.searchCapability])
    var failingThrew = false
    do { _ = try await failingStore.globalSearch(query: "x") } catch { failingThrew = true }
    #expect(failingThrew)
    #expect(!failingStore.globalSearchAvailable)

    let legacyOps = OpsCallRecorder { _, _ in .object([:]) }
    let legacyStore = makeTestStore(topicThreadDefaults: scratchDefaults("search-legacy"), opsTransport: legacyOps)
    legacyStore.armLinkForAutomation(.live(paired: true), capabilities: [])
    var legacyThrew = false
    do { _ = try await legacyStore.globalSearch(query: "x") } catch { legacyThrew = true }
    #expect(legacyThrew)
    #expect(legacyOps.count(ProtocolV1.Method.searchGlobal) == 0)
  }
}
