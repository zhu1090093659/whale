import Foundation
import Testing
@testable import RemoteKit
private func json(_ text: String) -> JSONValue { (try? JSONDecoder().decode(JSONValue.self, from: Data(text.utf8))) ?? .null }
private actor Probe {
  private var started = 0
  private var cancelled = 0
  private var delivered = 0
  func noteStarted() { started += 1 }
  func noteCancelled() { cancelled += 1 }
  func noteDelivered() { delivered += 1 }
  var startedCount: Int { started }
  var cancelledCount: Int { cancelled }
  var deliveredCount: Int { delivered }
}
private func eventually(_ condition: @MainActor () async -> Bool, seconds: Double = 2) async -> Bool {
  let deadline = Date().addingTimeInterval(seconds)
  while Date() < deadline {
    if await condition() { return true }
    try? await Task.sleep(for: .milliseconds(5))
  }
  return await condition()
}
@Suite("message actors") struct MessageActorTests {
  @Test("a person's own prompt is human") func humanPrompt() {
    let actor = MessageActor.derived(fromSource: json(#"{"kind":"user"}"#))
    #expect(actor?.kind == .human)
    #expect(actor?.sourceKind == "user")
    #expect(actor?.sessionID == nil)
  }
  @Test("an approval prompt is the same person") func humanApproval() {
    let actor = MessageActor.derived(fromSource: json(#"{"kind":"user-approval"}"#))
    #expect(actor == MessageActor(kind: .human, sourceKind: "user-approval"))
  }
  @Test("another agent's relay names the session that sent it") func agentRelay() {
    let actor = MessageActor.derived(fromSource: json(#"{"kind":"agent-message","form":"relay","senderSessionId":"1aeb3698-095c-4287-aa08-c7ab54107570"}"#))
    #expect(actor?.kind == .agent)
    #expect(actor?.sourceKind == "agent-message")
    #expect(actor?.sessionID == "1aeb3698-095c-4287-aa08-c7ab54107570")
  }
  @Test("a settled notice is that agent again, and may arrive without a session") func settledNotice() {
    let withSession = MessageActor.derived(fromSource: json(#"{"kind":"subagent-settled","form":"notice","senderSessionId":"1aeb3698-095c-4287-aa08-c7ab54107570"}"#))
    #expect(withSession?.kind == .agent)
    #expect(withSession?.isSettleNotice == true)
    #expect(withSession?.sessionID == "1aeb3698-095c-4287-aa08-c7ab54107570")
    let withoutSession = MessageActor.derived(fromSource: json(#"{"kind":"subagent-settled","form":"notice","summary":"Background subagent finished."}"#))
    #expect(withoutSession?.kind == .agent)
    #expect(withoutSession?.sessionID == nil)
  }
  @Test("a source kind this client has never seen is system, and keeps its own word") func unknownSource() {
    for sourceKind in ["model", "tool", "agent-inbox/spliced", "something-invented-v2"] {
      let actor = MessageActor.derived(fromSource: .object(["kind": .string(sourceKind)]))
      #expect(actor?.kind == .system)
      #expect(actor?.sourceKind == sourceKind)
      #expect(actor?.sessionID == nil)
    }
  }
  @Test("a message with no source at all has no actor and is still a message") func noSource() {
    #expect(MessageActor.derived(fromSource: nil) == nil)
    #expect(MessageActor.derived(fromSource: json(#"{"form":"relay"}"#)) == nil)
  }
  @Test("an explicit actor object is read exactly as written") func explicitActor() {
    let actor = MessageActor.parse(json(#"{"kind":"agent","sourceKind":"agent-message","sessionId":"c-1","label":"Thread probe"}"#))
    #expect(actor == MessageActor(kind: .agent, sourceKind: "agent-message", sessionID: "c-1", label: "Thread probe"))
    #expect(MessageActor.parse(json(#"{"kind":"agent","sessionId":""}"#))?.sessionID == nil)
    #expect(MessageActor.parse(json(#"{"kind":"robot"}"#)) == nil)
  }
  @Test("the host's own actor wins over the source it also sent") func explicitWins() {
    let entry = json(#"{"actor":{"kind":"agent","sourceKind":"agent-message","sessionId":"c-1"}}"#)
    let data = json(#"{"source":{"kind":"agent-message","senderSessionId":"c-2"}}"#)
    #expect(MessageActor.from(entry: entry, data: data)?.sessionID == "c-1")
    #expect(MessageActor.from(entry: .object([:]), data: data)?.sessionID == "c-2")
  }
}
@Suite("subagent deltas") struct SubagentDeltaTests {
  @Test("the subagent kind parses into a spawn, correlation included") func parsesSpawn() {
    let parsed = SessionDelta.parse(kind: "subagent", payload: json("""
      {"kind":"subagent","childId":"1aeb3698-095c-4287-aa08-c7ab54107570","label":"Thread probe","mode":"continuable","callId":"call_00_7g583wC8V4bebyw00DKR3743"}
      """))
    guard case .subagent(let spawn) = parsed else {
      Issue.record("expected a spawn, got \(parsed)")
      return
    }
    #expect(spawn.childID == "1aeb3698-095c-4287-aa08-c7ab54107570")
    #expect(spawn.label == "Thread probe")
    #expect(spawn.mode == "continuable")
    #expect(spawn.callID == "call_00_7g583wC8V4bebyw00DKR3743")
  }
  @Test("a spawn that cannot be correlated omits the call rather than guessing it") func uncorrelated() {
    let parsed = SessionDelta.parse(kind: "subagent", payload: json(#"{"kind":"subagent","childId":"c-1"}"#))
    guard case .subagent(let spawn) = parsed else {
      Issue.record("expected a spawn, got \(parsed)")
      return
    }
    #expect(spawn.callID == nil)
    #expect(spawn.label == nil)
  }
  @Test("a subagent kind with no child id carries nothing") func emptySpawn() {
    #expect(SessionDelta.parse(kind: "subagent", payload: .object([:])) == .unhandled(kind: "subagent"))
    #expect(SessionDelta.parse(kind: "subagent", payload: json(#"{"childId":""}"#)) == .unhandled(kind: "subagent"))
  }
  @Test("an unknown delta kind is ignored, not a fault") func unknownKind() {
    #expect(SessionDelta.parse(kind: "subagent-thread-v2", payload: .object([:])) == .unhandled(kind: "subagent-thread-v2"))
    #expect(SessionDelta.parse(kind: "text", payload: json(#"{"kind":"text","text":"hi"}"#)) == .text("hi"))
  }
  @Test("a user-message carries its actor alongside its words") func userMessageActor() {
    let parsed = SessionDelta.parse(kind: "user-message", payload: json(#"{"kind":"user-message","sessionId":"s","messageId":"m-1","text":"probe result: probe-pkrwopta","actor":{"kind":"agent","sourceKind":"agent-message","sessionId":"1aeb3698-095c-4287-aa08-c7ab54107570"}}"#))
    guard case .userMessage(let message) = parsed else {
      Issue.record("expected a user message, got \(parsed)")
      return
    }
    #expect(message.text == "probe result: probe-pkrwopta")
    #expect(message.actor?.kind == .agent)
    #expect(message.actor?.sessionID == "1aeb3698-095c-4287-aa08-c7ab54107570")
    let bare = SessionDelta.parse(kind: "user-message", payload: json(#"{"kind":"user-message","text":"hi"}"#))
    guard case .userMessage(let plain) = bare else {
      Issue.record("expected a user message, got \(bare)")
      return
    }
    #expect(plain.actor == nil)
  }
}
@Suite("subagent threads") struct SubagentThreadTests {
  private var parent: JSONValue { ThreadFixture.parentSnapshot() }
  private let childID = ThreadFixture.childID
  @Test("a baseline folds the spawn, the relay and the notice into one thread") func baselineFoldsAThread() {
    let rendered = SnapshotRenderer.render(parent)
    #expect(rendered.threads.threads.count == 1)
    let thread = rendered.threads.threads[0]
    #expect(thread.childID == childID)
    #expect(thread.callID == ThreadFixture.callID)
    #expect(thread.label == "Thread probe")
    #expect(thread.mode == "continuable")
    #expect(thread.title == "Thread probe")
    #expect(thread.replies.map(\.kind) == [.reply, .notice])
    #expect(thread.replies[0].text.contains("probe result: probe-pkrwopta"))
    #expect(thread.replies[1].text.contains("will do no further work"))
    #expect(thread.state == .settled)
    #expect(!rendered.unknownTypes.contains("subagent/catalog"))
  }
  @Test("a child's relays are rows of the parent transcript and lines of its thread") func relaysAreRowsAndThreadLines() {
    let rendered = SnapshotRenderer.render(parent)
    #expect(rendered.items.map(\.kind) == [.toolCall, .user, .user])
    #expect(rendered.items[0].callID == ThreadFixture.callID)
    #expect(rendered.items[1].task?.kind == .relay)
    #expect(rendered.items[1].task?.peerSessionID == childID)
    #expect(rendered.items[2].task?.kind == .notice)
    #expect(rendered.threads.thread(childID: childID)?.replies.map(\.kind) == [.reply, .notice])
  }
  @Test("a spawn nobody watched arrives restored, and a live one running") func restoredVersusRunning() {
    var restored = SubagentThreads()
    restored.catalog(childID: "c-1", callID: "call_1", label: "probe", seq: 10, restored: true)
    #expect(restored.threads[0].state == .restored)
    var live = SubagentThreads()
    live.catalog(childID: "c-1", callID: "call_1", seq: 10)
    #expect(live.threads[0].state == .running)
    restored.catalog(childID: "c-1", seq: 12)
    #expect(restored.threads[0].state == .running)
    #expect(restored.threads.count == 1)
  }
  @Test("replies attach to the call that spawned them") func repliesAttachToTheirCall() {
    var threads = SubagentThreads()
    threads.catalog(childID: "c-1", callID: "call_1", label: "first", seq: 10)
    threads.catalog(childID: "c-2", callID: "call_2", label: "second", seq: 20)
    threads.reply(childID: "c-2", seq: 21, text: "from the second")
    threads.reply(childID: "c-1", seq: 11, text: "from the first")
    #expect(threads.thread(forCall: "call_1")?.replies.map(\.text) == ["from the first"])
    #expect(threads.thread(forCall: "call_2")?.replies.map(\.text) == ["from the second"])
    #expect(threads.thread(forCall: "call_3") == nil)
    #expect(threads.thread(forCall: "") == nil)
  }
  @Test("roster children restore direct subagent runs without replacing catalog metadata") func rosterChildrenRestoreRuns() {
    var threads = SnapshotRenderer.render(parent).threads
    let catalogued = threads.thread(childID: childID)
    let rows = [
      makeSession(childID, parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin),
      makeSession("running-child", running: true, parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin),
      makeSession("idle-child", parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin),
      makeSession("fork-child", parent: ThreadFixture.sessionID),
      makeSession("other-parent", parent: "someone-else", origin: RemoteSession.subagentOrigin),
    ]
    threads.restoreRosterChildren(rows, parentID: ThreadFixture.sessionID)
    threads.restoreRosterChildren(rows, parentID: ThreadFixture.sessionID)
    #expect(threads.thread(childID: childID) == catalogued)
    #expect(threads.threads.count == 3)
    #expect(threads.thread(childID: "running-child")?.state == .running)
    #expect(threads.thread(childID: "idle-child")?.state == .restored)
    #expect(threads.thread(childID: "fork-child") == nil)
    #expect(threads.thread(childID: "other-parent") == nil)
    #expect(threads.thread(childID: "running-child")?.createdAt == nil)
  }
  @Test("opening a parent restores roster runs omitted from its paged baseline") @MainActor func openRestoresRosterRuns() async {
    let store = makeTestStore(readTransport: FnReadTransport { _, _ in
      .object(["lastSeq": .int(0), "hasMore": .bool(false), "turns": .array([])])
    }, topicThreadDefaults: scratchDefaults("roster-runs"))
    store.armLinkForAutomation(.live(paired: true), capabilities: [])
    store.adoptRoster([
      makeSession(ThreadFixture.sessionID),
      makeSession("running-child", running: true, parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin),
      makeSession("idle-child", parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin),
      makeSession("fork-child", parent: ThreadFixture.sessionID),
    ])
    await store.open(sessionID: ThreadFixture.sessionID)
    #expect(Set(store.threads.threads.map(\.childID)) == ["running-child", "idle-child"])
    #expect(Set(store.unanchoredThreads.map(\.childID)) == ["running-child", "idle-child"])
    #expect(store.threads.thread(childID: "running-child")?.state == .running)
    #expect(store.threads.thread(childID: "idle-child")?.state == .restored)
  }
  @Test("roster state stops without overriding live or terminal evidence") func rosterStateConverges() {
    var threads = SubagentThreads()
    let running = makeSession("roster", running: true, parent: "p", origin: RemoteSession.subagentOrigin)
    let idle = makeSession("roster", parent: "p", origin: RemoteSession.subagentOrigin)
    threads.restoreRosterChildren([running], parentID: "p")
    #expect(threads.thread(childID: "roster")?.state == .running)
    threads.restoreRosterChildren([idle], parentID: "p")
    #expect(threads.thread(childID: "roster")?.state == .restored)
    threads.restoreRosterChildren([running], parentID: "p")
    threads.merge([SubagentThread(childID: "roster", state: .settled)])
    #expect(threads.thread(childID: "roster")?.state == .settled)
    threads.restoreRosterChildren([running], parentID: "p")
    #expect(threads.thread(childID: "roster")?.state == .settled)
    let liveIdle = makeSession("live", parent: "p", origin: RemoteSession.subagentOrigin)
    threads.catalog(childID: "live", callID: "live-call")
    threads.restoreRosterChildren([liveIdle], parentID: "p")
    #expect(threads.thread(childID: "live")?.state == .running)
    threads.merge([SubagentThread(childID: "live", state: .settled)])
    #expect(threads.thread(childID: "live")?.state == .running)
    threads.failed(callID: "live-call")
    threads.restoreRosterChildren([makeSession("live", running: true, parent: "p", origin: RemoteSession.subagentOrigin)], parentID: "p")
    #expect(threads.thread(childID: "live")?.state == .failed)
  }
  @Test("an older page heals a roster run's catalog anchor and settles its roster state") @MainActor func olderPageHealsRosterRun() async {
    let baseline = json(#"{"lastSeq":600,"hasMore":true,"turns":[{"entries":[{"seq":600,"time":1792278850000,"type":"user/message","data":{"content":[{"type":"text","text":"latest"}]}}]}]}"#)
    let store = makeTestStore(readTransport: FnReadTransport { method, _ in
      method == ProtocolV1.Method.sessionSnapshot ? baseline : ThreadFixture.parentSnapshot()
    }, topicThreadDefaults: scratchDefaults("roster-history"))
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.deepHistoryCapability])
    store.adoptRoster([
      makeSession(ThreadFixture.sessionID),
      makeSession(ThreadFixture.childID, running: true, parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin),
    ])
    await store.open(sessionID: ThreadFixture.sessionID)
    #expect(store.threads.thread(childID: ThreadFixture.childID)?.state == .running)
    #expect(store.threads.thread(childID: ThreadFixture.childID)?.callID == nil)
    await store.loadOlderHistory()
    let restored = store.threads.thread(childID: ThreadFixture.childID)
    #expect(restored?.state == .settled)
    #expect(restored?.callID == ThreadFixture.callID)
    #expect(restored?.label == "Thread probe")
    #expect(restored?.createdAt == 1792278835470)
    #expect(store.threads.thread(forCall: ThreadFixture.callID)?.childID == ThreadFixture.childID)
    #expect(!store.unanchoredThreads.contains { $0.childID == ThreadFixture.childID })
  }
  @Test("a relay-only history slice never invents an unmanaged running run") @MainActor func relayOnlyHistoryUsesCurrentRosterState() async {
    let baseline = json(#"{"lastSeq":600,"hasMore":true,"turns":[{"entries":[{"seq":600,"time":1792278850000,"type":"user/message","data":{"content":[{"type":"text","text":"latest"}]}}]}]}"#)
    let relayPage = ThreadFixture.snapshot([ThreadFixture.replyEntry])
    for rosterRunning in [Bool?.none, .some(false), .some(true)] {
      let store = makeTestStore(readTransport: FnReadTransport { method, _ in
        method == ProtocolV1.Method.sessionSnapshot ? baseline : relayPage
      }, topicThreadDefaults: scratchDefaults("relay-history"))
      store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.deepHistoryCapability])
      var roster = [makeSession(ThreadFixture.sessionID)]
      if let rosterRunning {
        roster.append(makeSession(ThreadFixture.childID, running: rosterRunning, parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin))
      }
      store.adoptRoster(roster)
      await store.open(sessionID: ThreadFixture.sessionID)
      await store.loadOlderHistory()
      let expected: SubagentThread.State = rosterRunning == true ? .running : .restored
      #expect(store.threads.thread(childID: ThreadFixture.childID)?.state == expected)
      if rosterRunning == nil {
        store.adoptRoster(roster + [makeSession(ThreadFixture.childID, parent: ThreadFixture.sessionID, origin: RemoteSession.subagentOrigin)])
        #expect(store.threads.thread(childID: ThreadFixture.childID)?.state == .restored)
      }
    }
  }
  @Test("a reply for a child nobody catalogued still opens a thread") func orphanReplyStillRenders() {
    var threads = SubagentThreads()
    threads.reply(childID: "c-9", seq: 30, text: "I was spawned before this page began")
    #expect(threads.threads.count == 1)
    #expect(threads.threads[0].childID == "c-9")
    #expect(threads.threads[0].callID == nil)
    #expect(threads.threads[0].replies.count == 1)
    #expect(threads.thread(forCall: "call_1") == nil)
  }
  @Test("one thread has one ending") func oneEnding() {
    var threads = SubagentThreads()
    threads.catalog(childID: "c-1", callID: "call_1", seq: 10)
    threads.settle(childID: "c-1", seq: 40, text: "finished")
    threads.settle(childID: "c-1", seq: 40, text: "finished")
    #expect(threads.threads[0].replies.count == 1)
    #expect(threads.threads[0].state == .settled)
    var failed = SubagentThreads()
    failed.catalog(childID: "c-1", callID: "call_1", seq: 10)
    failed.failed(callID: "call_1")
    failed.settle(childID: "c-1", seq: 40, text: "finished")
    #expect(failed.threads[0].state == .failed)
  }
  @Test("a failed spawning call fails its thread, and a healthy one does not") func failedAnchor() {
    var threads = SubagentThreads()
    threads.catalog(childID: "c-1", callID: "call_1", seq: 10)
    let untouched = threads.failed(callID: "call_2")
    #expect(untouched == false)
    #expect(threads.threads[0].state == .running)
    let marked = threads.failed(callID: "call_1")
    #expect(marked == true)
    #expect(threads.threads[0].state == .failed)
  }
  @Test("a notice the host could not attribute settles the only running thread") func unattributedSettles() {
    var threads = SubagentThreads()
    threads.catalog(childID: "c-1", callID: "call_1", seq: 10)
    let settled = threads.settleUnattributed(seq: 50, text: "finished")
    #expect(settled)
    #expect(threads.threads[0].state == .settled)
    var ambiguous = SubagentThreads()
    ambiguous.catalog(childID: "c-1", callID: "call_1", seq: 10)
    ambiguous.catalog(childID: "c-2", callID: "call_2", seq: 20)
    let guessed = ambiguous.settleUnattributed(seq: 50, text: "finished")
    #expect(guessed == false)
    #expect(ambiguous.threads.allSatisfy { $0.state == .running })
    #expect(ambiguous.threads.allSatisfy { $0.replies.isEmpty })
  }
  @Test("a thread is collapsed until it is asked for") func collapsedByDefault() {
    var threads = SubagentThreads()
    #expect(threads.expanded.isEmpty)
    threads.catalog(childID: "c-1", callID: "call_1", seq: 10)
    #expect(!threads.isExpanded("c-1"))
    #expect(SnapshotRenderer.render(parent).threads.expanded.isEmpty)
    let nothingClosed = threads.expand("c-1")
    #expect(nothingClosed == [])
    #expect(threads.isExpanded("c-1"))
    let reopened = threads.expand("c-1")
    #expect(reopened == [])
    #expect(threads.expanded == ["c-1"])
    threads.collapse("c-1")
    #expect(!threads.isExpanded("c-1"))
    let missing = threads.expand("c-404")
    #expect(missing == [])
    #expect(threads.expanded.isEmpty)
  }
  @Test("at most three threads stay open, and the oldest gives way") func capHolds() {
    var threads = SubagentThreads()
    for index in 1...5 { threads.catalog(childID: "c-\(index)", callID: "call_\(index)", seq: index) }
    for index in 1...3 {
      let closed = threads.expand("c-\(index)")
      #expect(closed.isEmpty)
    }
    let fourth = threads.expand("c-4")
    #expect(fourth == ["c-1"])
    #expect(threads.expanded == ["c-2", "c-3", "c-4"])
    let fifth = threads.expand("c-5")
    #expect(fifth == ["c-2"])
    #expect(threads.expanded == ["c-3", "c-4", "c-5"])
    #expect(threads.expanded.count == SubagentThreads.concurrentLimit)
  }
  @Test("a baseline keeps the threads this connection is already watching") func baselineKeepsLiveThreads() {
    var live = SubagentThreads()
    live.catalog(childID: "c-1", callID: "call_1", label: "probe", seq: 10)
    live.reply(childID: "c-1", seq: 11, text: "still here")
    live.expand("c-1")
    live.merge([])
    #expect(live.threads.count == 1)
    #expect(live.isExpanded("c-1"))
    var fromBaseline = SubagentThreads()
    fromBaseline.catalog(childID: "c-1", callID: "call_1", seq: 5, restored: true)
    live.merge(fromBaseline.threads)
    #expect(live.threads.count == 1)
    #expect(live.threads[0].replies.count == 1)
    #expect(live.threads[0].state == .running)
    var second = SubagentThreads()
    second.catalog(childID: "c-2", callID: "call_2", seq: 20, restored: true)
    live.merge(second.threads)
    #expect(live.threads.count == 2)
    #expect(live.threads[1].state == .restored)
  }
  @Test("the child's own rows replace its relays once they are loaded") func childRowsReplaceRelays() {
    var threads = SubagentThreads()
    threads.catalog(childID: childID, callID: ThreadFixture.callID, seq: 462)
    threads.reply(childID: childID, seq: 472, text: "probe result: probe-pkrwopta")
    #expect(threads.threads[0].eventCount == 1)
    #expect(!threads.threads[0].isLoaded)
    let childRows = SnapshotRenderer.render(ThreadFixture.childSnapshot()).items
    #expect(!childRows.isEmpty)
    let attached = threads.attach(process: childRows, to: childID)
    #expect(attached)
    #expect(threads.threads[0].isLoaded)
    #expect(threads.threads[0].eventCount == childRows.count)
    let stranger = threads.attach(process: childRows, to: "c-404")
    #expect(stranger == false)
  }
}
@Suite("baseline thread anchors") struct BaselineAnchorTests {
  private let childID = ThreadFixture.childID
  @Test("a baseline's catalog entry hangs the header under the call it names") func baselineAnchorsTheHeader() {
    let rendered = SnapshotRenderer.render(ThreadFixture.parentSnapshot())
    #expect(rendered.items.map { $0.kind } == [.toolCall, .user, .user])
    let anchored = rendered.threads.thread(forCall: ThreadFixture.callID)
    #expect(anchored?.childID == childID)
    #expect(anchored?.title == "Thread probe")
    #expect(anchored?.mode == "continuable")
    #expect(anchored?.createdAt == 1792278835470)
    #expect(anchored?.state == .settled)
    #expect(rendered.unknownTypes.isEmpty)
  }
  @Test("a host that cannot correlate the call leaves the header unanchored, not broken") func uncorrelatedBaselineDegrades() {
    let payload = ThreadFixture.snapshot([ThreadFixture.spawnEntry, ThreadFixture.catalogEntry])
    let rendered = SnapshotRenderer.render(payload)
    #expect(rendered.unknownTypes.isEmpty)
    #expect(rendered.threads.threads.count == 1)
    #expect(rendered.threads.threads[0].callID == nil)
    #expect(rendered.threads.threads[0].label == "Thread probe")
    #expect(rendered.threads.threads[0].state == .restored)
    #expect(rendered.threads.thread(forCall: ThreadFixture.callID) == nil)
    #expect(rendered.items.map { $0.kind } == [.toolCall])
  }
  @Test("a live delta and the baseline's entry for one child are one thread") func liveAndBaselineAreOneThread() {
    var live = SubagentThreads()
    live.catalog(childID: childID, callID: ThreadFixture.callID, label: "Thread probe", mode: "continuable", seq: 462)
    live.reply(childID: childID, seq: 472, text: "probe result: probe-pkrwopta")
    let childRows = SnapshotRenderer.render(ThreadFixture.childSnapshot()).items
    live.attach(process: childRows, to: childID)
    live.expand(childID)
    live.merge(SnapshotRenderer.render(ThreadFixture.parentSnapshot()).threads.threads)
    #expect(live.threads.count == 1)
    #expect(live.thread(forCall: ThreadFixture.callID)?.childID == childID)
    #expect(live.threads[0].isLoaded)
    #expect(live.threads[0].process.count == childRows.count)
    #expect(live.threads[0].replies.count == 1)
    #expect(live.threads[0].state == .running)
    #expect(live.isExpanded(childID))
  }
  @Test("a header that arrived without a call moves onto the call the baseline names") func anchorHealsOnReopen() {
    var live = SubagentThreads()
    live.catalog(childID: childID, label: "Thread probe", mode: "continuable", seq: 462)
    #expect(live.thread(forCall: ThreadFixture.callID) == nil)
    let childRows = SnapshotRenderer.render(ThreadFixture.childSnapshot()).items
    live.attach(process: childRows, to: childID)
    live.expand(childID)
    live.merge(SnapshotRenderer.render(ThreadFixture.parentSnapshot()).threads.threads)
    #expect(live.threads.count == 1)
    #expect(live.thread(forCall: ThreadFixture.callID)?.childID == childID)
    #expect(live.threads[0].isLoaded)
    #expect(live.threads[0].process.count == childRows.count)
    #expect(live.isExpanded(childID))
    #expect(live.threads[0].replies.count == 2)
  }
}
@MainActor
private final class Deliveries {
  var childIDs: [String] = []
  var failures: [String] = []
  var loadedRows: [Int] = []
}
@MainActor
@Suite("thread loader") struct ThreadLoaderTests {
  @Test("opening a thread requests the child session exactly once") func requestsOnce() async {
    let probe = Probe()
    let loader = ThreadLoader { _, _ in }
    let request: ThreadLoader.Request = { payload in
      await probe.noteStarted()
      #expect(payload.string("sessionId") == "c-1")
      #expect(payload.int("maxBytes") == SessionHistory.baselinePageBytes)
      try await Task.sleep(for: .seconds(30))
      return .object([:])
    }
    loader.expand("c-1", request: request)
    loader.expand("c-1", request: request)
    #expect(loader.active == ["c-1"])
    #expect(await eventually { await probe.startedCount == 1 })
    try? await Task.sleep(for: .milliseconds(50))
    #expect(await probe.startedCount == 1)
    loader.cancelAll()
  }
  @Test("closing a thread aborts its request and delivers nothing") func closingAborts() async {
    let probe = Probe()
    let deliveries = Deliveries()
    let loader = ThreadLoader { childID, _ in deliveries.childIDs.append(childID) }
    let request: ThreadLoader.Request = { _ in
      await probe.noteStarted()
      do {
        try await Task.sleep(for: .seconds(30))
      } catch {
        await probe.noteCancelled()
        throw error
      }
      return .object([:])
    }
    loader.expand("c-1", request: request)
    #expect(await eventually { await probe.startedCount == 1 })
    loader.collapse("c-1")
    #expect(loader.active.isEmpty)
    #expect(await eventually { await probe.cancelledCount == 1 })
    try? await Task.sleep(for: .milliseconds(50))
    #expect(deliveries.childIDs.isEmpty)
  }
  @Test("a child baseline lands through the loader") func deliveryLands() async {
    let deliveries = Deliveries()
    let loader = ThreadLoader { childID, result in
      deliveries.childIDs.append(childID)
      if case .success(let rendered) = result {
        deliveries.loadedRows.append(rendered.items.count)
      } else { deliveries.failures.append(childID) }
    }
    let request: ThreadLoader.Request = { _ in ThreadFixture.childSnapshot() }
    loader.expand(ThreadFixture.childID, request: request)
    #expect(await eventually { !deliveries.childIDs.isEmpty })
    #expect(deliveries.childIDs == [ThreadFixture.childID])
    #expect(deliveries.failures.isEmpty)
    #expect(deliveries.loadedRows == [2])
    #expect(loader.active.isEmpty)
  }
  @Test("a failed read is delivered as a failure, not as an empty thread") func failureDelivered() async {
    let deliveries = Deliveries()
    let loader = ThreadLoader { childID, result in
      if case .failure = result { deliveries.failures.append(childID) }
    }
    let request: ThreadLoader.Request = { _ in
      throw BridgeFailure(code: ProtocolV1.Code.sessionNotFollowable, message: "a subagent session")
    }
    loader.expand("c-1", request: request)
    #expect(await eventually { !deliveries.failures.isEmpty })
    #expect(deliveries.failures == ["c-1"])
    #expect(loader.active.isEmpty)
  }
  @Test("leaving the session cancels every open thread") func leavesCancelsAll() async {
    let probe = Probe()
    let loader = ThreadLoader { _, _ in }
    let request: ThreadLoader.Request = { _ in
      await probe.noteStarted()
      do {
        try await Task.sleep(for: .seconds(30))
      } catch {
        await probe.noteCancelled()
        throw error
      }
      return .object([:])
    }
    loader.expand("c-1", request: request)
    loader.expand("c-2", request: request)
    #expect(await eventually { await probe.startedCount == 2 })
    loader.cancelAll()
    #expect(loader.active.isEmpty)
    #expect(await eventually { await probe.cancelledCount == 2 })
  }
}
@MainActor
private func naiveUnanchored(_ store: SessionStore) -> [SubagentThread] {
  let anchors = Set(store.transcript.compactMap { $0.kind == .toolCall ? $0.callID : nil })
  return store.threads.threads.filter { thread in
    guard let callID = thread.callID else { return true }
    return !anchors.contains(callID)
  }
}
private struct AnchorRandom {
  private var state: UInt64
  init(seed: UInt64) { state = seed }
  mutating func int(_ bound: Int) -> Int {
    state = state &+ 0x9E37_79B9_7F4A_7C15
    var z = state
    z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
    z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
    z ^= z >> 31
    return Int(z % UInt64(bound))
  }
}
private func anchorDelta(_ kind: String, _ fields: [String: JSONValue]) -> JSONValue {
  var object = fields
  object["sessionId"] = .string("s1")
  object["kind"] = .string(kind)
  return .object(object)
}
@MainActor
private final class AnchorArm {
  private(set) var count = 0
  private var armed = false
  func arm(_ store: SessionStore) {
    armed = true
    withObservationTracking {
      _ = store.unanchoredThreads
    } onChange: { [weak self, weak store] in
      MainActor.assumeIsolated {
        guard let self, let store, self.armed else { return }
        self.armed = false
        self.count += 1
        self.arm(store)
      }
    }
  }
}
@Suite("anchored threads, memoized") @MainActor struct AnchorMemoTests {
  private func makeStore() -> SessionStore { makeTestStore(readTransport: FakeSessionHost(count: 60, newestPage: 20, pageSize: 20), topicThreadDefaults: scratchDefaults("anchor-memo")) }
  @Test("the memo answers from the revision it was handed and rescans when it changes") func revisionIsTheKey() {
    let rows = [TranscriptItem(kind: .toolCall, text: "{\"a\":1}", callID: "c1", toolName: "read_file"), TranscriptItem(kind: .user, text: "prompt")]
    let threads = [SubagentThread(childID: "a", callID: "c1"), SubagentThread(childID: "b", callID: "c2"), SubagentThread(childID: "c")]
    var anchors = ThreadAnchors()
    #expect(anchors.unanchored(threads, in: rows, revision: 0).map(\.childID) == ["b", "c"])
    #expect(anchors.unanchored(threads, in: [], revision: 0).map(\.childID) == ["b", "c"])
    #expect(anchors.unanchored(threads, in: [], revision: 1).map(\.childID) == ["a", "b", "c"])
    #expect(anchors.unanchored(threads, in: rows, revision: 2).map(\.childID) == ["b", "c"])
    #expect(anchors.unanchored(threads.reversed(), in: rows, revision: 3).map(\.childID) == ["c", "b"])
  }
  @Test("after every write of a random run the shipped answer equals the naive rule") func differentialOverRandomWrites() async {
    let store = makeStore()
    await store.open(sessionID: "s1")
    await store.adoptLink(.live(paired: true))
    #expect(store.unanchoredThreads == naiveUnanchored(store))
    var rng = AnchorRandom(seed: 0x5EED_5EED)
    var seq = 1
    var calls: [String] = []
    var children: [String] = []
    func nextSeq() -> Int {
      defer { seq += 1 }
      return seq
    }
    for step in 0..<200 {
      switch rng.int(9) {
      case 0:
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.text, ["text": .string("增量 \(step)")]))
      case 1:
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.reasoning, ["text": .string("思考 \(step)")]))
      case 2, 3:
        let callID: String
        if calls.isEmpty || rng.int(3) == 0 {
          callID = "rand-call-\(step)"
          calls.append(callID)
        } else { callID = calls[rng.int(calls.count)] }
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.toolCall, ["callId": .string(callID), "name": .string(step % 2 == 0 ? "read_file" : "run_code"), "argumentsDelta": .string("{\"step\":\(step)}")]))
      case 4:
        guard !calls.isEmpty else { continue }
        let callID = calls[rng.int(calls.count)]
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.toolResult, ["callId": .string(callID), "output": .string("第 \(step) 行结果"), "isError": .bool(rng.int(4) == 0)]))
      case 5:
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.userMessage, ["messageId": .string("msg-\(step)"), "text": .string("我的一句话 \(step)")]))
      case 6:
        let childID = "rand-child-\(rng.int(4))"
        if !children.contains(childID) { children.append(childID) }
        var fields: [String: JSONValue] = ["childId": .string(childID), "label": .string("probe \(childID.suffix(1))"), "mode": .string("continuable")]
        if rng.int(2) == 0, let callID = calls.last { fields["callId"] = .string(callID) }
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.subagent, fields))
      case 7:
        let settled = rng.int(2) == 0
        let childID: String
        if !children.isEmpty, rng.int(3) != 0 {
          childID = settled && rng.int(2) == 0 ? "rand-late-child-\(step)" : children.last!
        } else { childID = "rand-late-child-\(step)" }
        store.apply(
          seq: nextSeq(),
          topic: ProtocolV1.Topic.sessionDelta,
          payload: anchorDelta(ProtocolV1.DeltaKind.userMessage, ["messageId": .string("child-msg-\(step)"), "text": .string(settled ? "child finished \(step)" : "child said \(step)"), "actor": .object(["kind": .string("agent"), "sourceKind": .string(settled ? MessageActor.settledSourceKind : "agent-message"), "sessionId": .string(childID)])])
        )
      default:
        store.apply(seq: nextSeq(), topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.turnEnd, ["reason": .string("end_turn")]))
      }
      if store.unanchoredThreads != naiveUnanchored(store) {
        Issue.record("step \(step): the memo and the naive rule disagree — \(store.unanchoredThreads.map(\.childID)) vs \(naiveUnanchored(store).map(\.childID))")
        return
      }
      if step % 45 == 44 {
        await store.loadOlderHistory()
        #expect(store.unanchoredThreads == naiveUnanchored(store), "after prepending older rows")
      } else if step % 31 == 29 {
        await store.open(sessionID: "s1")
        #expect(store.unanchoredThreads == naiveUnanchored(store), "after a whole baseline")
      }
    }
    #expect(!store.threads.threads.isEmpty)
    #expect(!store.threads.threads.filter { $0.callID == nil }.isEmpty)
    #expect(store.transcript.contains { $0.kind == .toolCall })
  }
  @Test("a view reading the answer is still invalidated by the rows and by the threads") func observationStillFires() async {
    let store = makeStore()
    await store.open(sessionID: "s1")
    await store.adoptLink(.live(paired: true))
    let rows = AnchorArm()
    rows.arm(store)
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.toolCall, ["callId": .string("live-call"), "name": .string("read_file"), "argumentsDelta": .string("{}")]))
    #expect(rows.count == 1)
    let threads = AnchorArm()
    threads.arm(store)
    store.apply(seq: 2, topic: ProtocolV1.Topic.sessionDelta, payload: anchorDelta(ProtocolV1.DeltaKind.subagent, ["childId": .string("live-child"), "callId": .string("live-call")]))
    #expect(threads.count == 1)
  }
}
