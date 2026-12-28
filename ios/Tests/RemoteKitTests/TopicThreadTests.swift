import Foundation
import Testing
@testable import RemoteKit
private actor ForkRecorder: SessionForkTransport {
  private var seen: [JSONValue] = []
  private let answer: Result<JSONValue, any Error>
  init(answer: Result<JSONValue, any Error>) { self.answer = answer }
  func forkSession(sessionID: String, atSeq: Int?) async throws -> JSONValue {
    seen.append(SessionFork.payload(sessionID: sessionID, atSeq: atSeq))
    return try answer.get()
  }
  var count: Int { seen.count }
  var payloads: [JSONValue] { seen }
}
private func row(_ seq: Int?, _ kind: TranscriptItem.Kind = .user, _ text: String = "x")
  -> TranscriptItem
{ TranscriptItem(kind: kind, text: text, seq: seq) }
private func record(_ id: String, atSeq: Int? = nil, parent: String = "session-parent", createdAt: Double = 1_000) -> TopicThread { TopicThread(id: id, parentSessionId: parent, atSeq: atSeq, title: nil, createdAt: Date(timeIntervalSince1970: createdAt)) }
@Suite("topic thread wire (§21)") struct TopicThreadWireTests {
  @Test("the names are the ones §21 publishes") func names() {
    #expect(ProtocolV1.forkCapability == "session.fork.v1")
    #expect(ProtocolV1.Method.sessionFork == "session.fork")
  }
  @Test("hello declares session.fork.v1 with only its successors behind it") func helloDeclaresIt() throws {
    #expect(ProtocolV1.clientCapabilities.contains(ProtocolV1.forkCapability))
    #expect(ProtocolV1.clientCapabilities.dropLast(25).last == ProtocolV1.forkCapability)
    #expect(ProtocolV1.clientCapabilities.dropLast(26).last == ProtocolV1.snapshotSinceCapability)
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(#""frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
  }
  @Test("the request carries sessionId alone when the host picks the cut") func noAtSeq() throws {
    let text = try Envelope.request(id: 4, method: ProtocolV1.Method.sessionFork, payload: SessionFork.payload(sessionID: "session-parent", atSeq: nil))
    #expect(text == #"{"id":4,"m":"session.fork","p":{"sessionId":"session-parent"},"t":"req"}"#)
  }
  @Test("the request carries atSeq exactly as given") func withAtSeq() throws {
    let text = try Envelope.request(id: 5, method: ProtocolV1.Method.sessionFork, payload: SessionFork.payload(sessionID: "session-parent", atSeq: 464))
    #expect(text == #"{"id":5,"m":"session.fork","p":{"atSeq":464,"sessionId":"session-parent"},"t":"req"}"#)
  }
  @Test("an answer with no session id is not a session this phone may open") func answerShape() {
    #expect(SessionFork.childSessionID(in: .object(["sessionId": .string("session-child")])) == "session-child")
    #expect(SessionFork.childSessionID(in: .object([:])) == nil)
    #expect(SessionFork.childSessionID(in: .object(["sessionId": .string("")])) == nil)
    #expect(SessionFork.childSessionID(in: .object(["sessionId": .int(7)])) == nil)
  }
}
@Suite("topic thread ledger") struct TopicThreadLedgerTests {
  @Test("a record round-trips through the one persisted key") func roundTrip() {
    let defaults = scratchDefaults("topicthread")
    var ledger = TopicThreadLedger()
    let recorded = ledger.record(TopicThread(id: "session-child", parentSessionId: "session-parent", atSeq: 464, title: "probe result", createdAt: Date(timeIntervalSince1970: 1_700_000_000)))
    #expect(recorded)
    ledger.save(to: defaults)
    #expect(defaults.data(forKey: TopicThreadLedger.defaultsKey) != nil)
    let read = TopicThreadLedger.load(from: defaults)
    #expect(read.threads.count == 1)
    #expect(read.threads[0].id == "session-child")
    #expect(read.threads[0].parentSessionId == "session-parent")
    #expect(read.threads[0].atSeq == 464)
    #expect(read.threads[0].title == "probe result")
    #expect(read.threads[0].createdAt == Date(timeIntervalSince1970: 1_700_000_000))
    #expect(ledger.threads(parent: "session-parent").count == 1)
    #expect(ledger.threads(parent: "session-other").isEmpty)
    defaults.removePersistentDomain(forName: "dev.dsh.Whale.topicthread.tests")
  }
  @Test("the ledger keeps the newest 200 and drops the oldest") func cap() {
    var ledger = TopicThreadLedger()
    for index in 0..<(TopicThreadLedger.capacity + 5) {
      let recorded = ledger.record(record("session-\(index)", createdAt: Double(index)))
      #expect(recorded)
    }
    #expect(ledger.threads.count == TopicThreadLedger.capacity)
    #expect(ledger.threads.first?.id == "session-\(TopicThreadLedger.capacity + 4)")
    #expect(ledger.thread(id: "session-0") == nil)
    #expect(ledger.thread(id: "session-4") == nil)
    #expect(ledger.thread(id: "session-5") != nil)
  }
  @Test("a blob written by a build with a bigger cap is cut on the way in") func capOnRead() {
    let many = (0..<(TopicThreadLedger.capacity + 3)).map { record("session-\($0)", createdAt: Double($0)) }
    let blob = TopicThreadLedger(threads: many).encoded()
    #expect(TopicThreadLedger.decode(blob).threads.count == TopicThreadLedger.capacity)
  }
  @Test("recording the same child twice is one row, not two heads under one anchor") func dedupes() {
    var ledger = TopicThreadLedger()
    #expect(ledger.record(record("session-child", atSeq: 10)) == true)
    let refreshed = ledger.record(record("session-child", atSeq: 12, createdAt: 2_000))
    #expect(refreshed)
    #expect(ledger.threads.count == 1)
    #expect(ledger.thread(id: "session-child")?.atSeq == 12)
  }
  @Test("an empty id is not recorded, and rubbish decodes to an empty ledger") func refusesNothing() {
    var ledger = TopicThreadLedger()
    let blank = ledger.record(record(""))
    #expect(!blank)
    #expect(ledger.threads.isEmpty)
    #expect(TopicThreadLedger.decode(nil).threads.isEmpty)
    #expect(TopicThreadLedger.decode(Data("not json".utf8)).threads.isEmpty)
  }
  @Test("a label is one line and never invented") func summary() {
    #expect(TopicThread.summary(from: nil) == nil)
    #expect(TopicThread.summary(from: "  \n ") == nil)
    #expect(TopicThread.summary(from: "one\ntwo   three") == "one two three")
    let long = String(repeating: "a", count: TopicThread.summaryLimit + 10)
    #expect(TopicThread.summary(from: long)?.count == TopicThread.summaryLimit + 1)
  }
}
@Suite("topic thread placement") struct TopicThreadPlacementTests {
  @Test("a head draws under the row carrying its seq") func anchored() {
    let rows = [row(10), row(11), row(12)]
    let placements = TopicThreadAnchors.place([record("c-1", atSeq: 11)], in: rows)
    #expect(placements.count == 1)
    #expect(placements[0].afterRowIndex == 1)
    #expect(!placements[0].anchorMissing)
    #expect(TopicThreadAnchors.under(1, in: placements).map(\.id) == ["c-1"])
    #expect(TopicThreadAnchors.trailing(in: placements).isEmpty)
  }
  @Test("a head with no atSeq draws at the end, and claims nothing is missing") func hostChoseTheCut() {
    let placements = TopicThreadAnchors.place([record("c-1")], in: [row(10), row(11)])
    #expect(placements[0].afterRowIndex == nil)
    #expect(!placements[0].anchorMissing)
    #expect(TopicThreadAnchors.trailing(in: placements).map(\.id) == ["c-1"])
  }
  @Test("a head whose seq is not on this page moves to the end and says so") func degraded() {
    let placements = TopicThreadAnchors.place([record("c-1", atSeq: 999)], in: [row(10), row(11)])
    #expect(placements[0].afterRowIndex == nil)
    #expect(placements[0].anchorMissing)
    #expect(TopicThreadAnchors.trailing(in: placements).count == 1)
  }
  @Test("a folded call keeps its head under the whole exchange") func foldedRow() {
    let rows = [row(10, .toolCall, "{}"), row(14, .toolCall, "{}"), row(14, .toolResult, "ok")]
    let placements = TopicThreadAnchors.place([record("c-1", atSeq: 14)], in: rows)
    #expect(placements[0].afterRowIndex == 2)
  }
  @Test("the recorded cut anchors on the row the probe recording really produced") func fixtureAnchor() {
    let rendered = SnapshotRenderer.render(ThreadFixture.parentSnapshot())
    #expect(rendered.items.count == 3)
    #expect(rendered.items[0].seq == TopicThreadFixture.atSeq)
    let placements = TopicThreadAnchors.place([record("c-1", atSeq: TopicThreadFixture.atSeq)], in: rendered.items)
    #expect(placements[0].afterRowIndex == 0)
    #expect(!placements[0].anchorMissing)
  }
  @Test("two heads under one row keep the order they were started") func order() {
    let rows = [row(10)]
    let placements = TopicThreadAnchors.place([record("c-new", atSeq: 10, createdAt: 2_000), record("c-old", atSeq: 10, createdAt: 1_000)], in: rows)
    #expect(placements.map(\.id) == ["c-old", "c-new"])
  }
  @Test("empty threads or unanchored-only threads keep identical placement output") func emptyAndUnanchoredPlacements() {
    let rows = [row(10), row(11)]
    #expect(TopicThreadAnchors.place([], in: rows).isEmpty)
    let placements = TopicThreadAnchors.place([record("c-b", createdAt: 2_000), record("c-a", createdAt: 1_000)], in: rows)
    #expect(placements.map(\.id) == ["c-a", "c-b"])
    #expect(placements.allSatisfy { $0.afterRowIndex == nil && !$0.anchorMissing })
  }
}
@Suite("topic thread store") @MainActor struct TopicThreadStoreTests {
  private func makeStore(fork: ForkRecorder, defaults: UserDefaults) -> SessionStore { makeTestStore(log: EventLog(fileStem: "topic-thread-tests"), readTransport: EmptyBaseline(), forkTransport: fork, topicThreadDefaults: defaults) }
  @Test("no frame leaves this store for a host that announced no session.fork.v1") func refusesBeforeTheFrame() async {
    let defaults = scratchDefaults("topicthread")
    let fork = ForkRecorder(answer: .success(.object(["sessionId": .string("session-child")])))
    let store = makeStore(fork: fork, defaults: defaults)
    #expect(store.hostCapabilities.isEmpty)
    await store.open(sessionID: "session-parent")
    let outcome = await store.startTopicThread(atSeq: 464, summary: "x", entry: .messageRow)
    #expect(await fork.count == 0)
    #expect(outcome.thread == nil)
    #expect(outcome.report?.contains(ProtocolV1.forkCapability) == true)
    #expect(outcome.report?.contains("Nothing was sent") == true)
    #expect(outcome == .notForked(.hostDoesNotServeFork))
    #expect(store.forkRefusal == .hostDoesNotServeFork)
    #expect(store.forkUnavailableReason == SessionForkRefusal.hostDoesNotServeFork.sentence)
    #expect(store.topicThreads.threads.isEmpty)
    #expect(defaults.data(forKey: TopicThreadLedger.defaultsKey) == nil)
  }
  @Test("a dead link is a refusal of its own, and it carries the state's word") func refusesOnADeadLink() async {
    let defaults = scratchDefaults("topicthread")
    let fork = ForkRecorder(answer: .success(.object(["sessionId": .string("session-child")])))
    let store = makeStore(fork: fork, defaults: defaults)
    store.armLinkForAutomation(.idle, capabilities: [ProtocolV1.forkCapability])
    await store.open(sessionID: "session-parent")
    #expect(store.forkRefusal == .linkNotLive(word: "idle"))
    let outcome = await store.startTopicThread(atSeq: 464, summary: "x", entry: .messageRow)
    #expect(await fork.count == 0)
    #expect(outcome == .notForked(.linkNotLive(word: "idle")))
    #expect(outcome.report == "The link is idle, so session.fork has nowhere to go. This " + "control needs a live host whose hello announces session.fork.v1.")
  }
  @Test("no open session is a refusal of this phone's own, and it sends nothing") func refusesWithNoSession() async {
    let defaults = scratchDefaults("topicthread")
    let fork = ForkRecorder(answer: .success(.object(["sessionId": .string("session-child")])))
    let store = makeStore(fork: fork, defaults: defaults)
    store.armLinkForAutomation(.live(paired: false), capabilities: [ProtocolV1.forkCapability])
    let outcome = await store.startTopicThread(atSeq: 1, summary: nil, entry: .sessionMenu)
    #expect(store.forkRefusal == nil)
    #expect(outcome == .notForked(.noOpenSession))
    #expect(outcome.report == "No session is open, so there is nothing to fork.")
    #expect(await fork.count == 0)
  }
  @Test("a fork passes atSeq through, records the ledger, then answers the child") func passesAtSeqAndRecords() async {
    let defaults = scratchDefaults("topicthread")
    let fork = ForkRecorder(answer: .success(.object(["sessionId": .string("session-child")])))
    let store = makeStore(fork: fork, defaults: defaults)
    store.armLinkForAutomation(.live(paired: false), capabilities: [ProtocolV1.forkCapability])
    await store.open(sessionID: "session-parent")
    #expect(store.forkUnavailableReason == nil)
    let outcome = await store.startTopicThread(atSeq: 464, summary: "probe result", entry: .messageRow)
    #expect(await fork.count == 1)
    let sent = await fork.payloads.first
    #expect(sent?["sessionId"]?.stringValue == "session-parent")
    #expect(sent?["atSeq"]?.intValue == 464)
    #expect(outcome.thread?.id == "session-child")
    let thread = outcome.thread
    #expect(thread?.parentSessionId == "session-parent")
    #expect(thread?.atSeq == 464)
    #expect(thread?.title == "probe result")
    let persisted = TopicThreadLedger.decode(defaults.data(forKey: TopicThreadLedger.defaultsKey))
    #expect(persisted.threads.map(\.id) == ["session-child"])
    #expect(store.topicThreads(for: "session-parent").count == 1)
  }
  @Test("a fork with no atSeq asks the host to choose the cut") func omitsAtSeq() async {
    let defaults = scratchDefaults("topicthread")
    let fork = ForkRecorder(answer: .success(.object(["sessionId": .string("session-child")])))
    let store = makeStore(fork: fork, defaults: defaults)
    store.armLinkForAutomation(.live(paired: false), capabilities: [ProtocolV1.forkCapability])
    await store.open(sessionID: "session-parent")
    let outcome = await store.startTopicThread(atSeq: nil, summary: nil, entry: .sessionMenu)
    let sent = await fork.payloads.first
    #expect(sent?["atSeq"] == nil)
    #expect(outcome.thread?.atSeq == nil)
  }
  @Test("a refused fork prints the host's words and writes no ledger row") func refused() async {
    let defaults = scratchDefaults("topicthread")
    let fork = ForkRecorder(answer: .failure(BridgeFailure(code: "session/fork-unavailable", message: "this session cannot be forked")))
    let store = makeStore(fork: fork, defaults: defaults)
    store.armLinkForAutomation(.live(paired: false), capabilities: [ProtocolV1.forkCapability])
    await store.open(sessionID: "session-parent")
    let outcome = await store.startTopicThread(atSeq: 464, summary: "probe result", entry: .messageRow)
    #expect(await fork.count == 1)
    #expect(outcome.report?.contains("session/fork-unavailable") == true)
    #expect(outcome.report?.contains("this session cannot be forked") == true)
    guard case .notForked(.hostText(let text)) = outcome else {
      Issue.record("a host refusal became \(outcome)")
      return
    }
    #expect(outcome.report == text)
    #expect(store.topicThreads.threads.isEmpty)
    #expect(defaults.data(forKey: TopicThreadLedger.defaultsKey) == nil)
  }
}
@Suite("fork refusal") struct SessionForkRefusalTests {
  private var tableURL: URL {
    URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().appending(path: "App/zh-Hans.lproj/Localizable.strings")
  }
  private func formatted(_ refusal: SessionForkRefusal) throws -> String {
    let template = try #require(refusal.template)
    return String(format: template, arguments: refusal.arguments.map { $0 as CVarArg })
  }
  @Test("the host-silent sentence is the one it always was") func hostSilent() throws {
    let refusal = SessionForkRefusal.hostDoesNotServeFork
    #expect(refusal.sentence == "This host has not announced session.fork.v1, so its bridge " + "does not serve session.fork yet and the call would answer unknown-method. " + "Restart the host on a bridge that carries §21 and this control enables itself. " + "Nothing was sent.")
    let flat = try formatted(refusal)
    #expect(flat == refusal.sentence)
  }
  @Test("the dead-link sentence is the one it always was, with the word in front") func deadLink() throws {
    let refusal = SessionForkRefusal.linkNotLive(word: "retrying")
    #expect(refusal.sentence == "The link is retrying, so session.fork has nowhere to go. This " + "control needs a live host whose hello announces session.fork.v1.")
    let flat = try formatted(refusal)
    #expect(flat == refusal.sentence)
  }
  @Test("the empty-page sentence is the one it always was") func noOpenSession() throws {
    let refusal = SessionForkRefusal.noOpenSession
    #expect(refusal.sentence == "No session is open, so there is nothing to fork.")
    #expect(refusal.arguments.isEmpty)
    let flat = try formatted(refusal)
    #expect(flat == refusal.sentence)
  }
  @Test("the host's own words are not a sentence this phone may touch") func hostText() {
    let words = "session/fork-unavailable: this session cannot be forked"
    let refusal = SessionForkRefusal.hostText(words)
    #expect(refusal.sentence == words)
    #expect(refusal.template == nil)
    #expect(refusal.arguments.isEmpty)
  }
  @Test("the missing-id diagnostic is the sentence it always was, host body and all") func missingChildID() throws {
    let body = #"{"ok":false,"error":"no %@ in %d"}"#
    let refusal = SessionForkRefusal.hostAnsweredWithoutChildID(body: body)
    let legacy = "session.fork answered without a sessionId: " + body
    let same = refusal.sentence == legacy
    print("FORK-DIAG-EN missingSessionId identical=\(same) :: \(refusal.sentence)")
    #expect(same)
    #expect(refusal.arguments == [body])
    let flat = try formatted(refusal)
    #expect(flat == legacy)
    #expect(refusal.sentence.hasSuffix(body))
  }
  @Test("the unrecordable-id diagnostic is the sentence it always was, host id and all") func unrecordableChildID() throws {
    let id = "session-7f3c9d21"
    let refusal = SessionForkRefusal.hostAnsweredUnrecordableChildID(id: id)
    let legacy = "session.fork answered an id this ledger cannot record: " + id
    let same = refusal.sentence == legacy
    print("FORK-DIAG-EN unrecordableChildID identical=\(same) :: \(refusal.sentence)")
    #expect(same)
    #expect(refusal.arguments == [id])
    let flat = try formatted(refusal)
    #expect(flat == legacy)
    #expect(refusal.sentence.hasSuffix(id))
  }
  private func drawnThroughTable(_ refusal: SessionForkRefusal, in table: String) throws -> String {
    func localized(_ key: String) -> String {
      let head = "\"" + key + "\" = \""
      guard let start = table.range(of: head), let end = table[start.upperBound...].range(of: "\";") else { return key }
      return String(table[start.upperBound..<end.lowerBound])
    }
    let template = try #require(refusal.template)
    return String(format: localized(template), arguments: refusal.arguments.map { localized($0) as CVarArg })
  }
  @Test("the two diagnostics that quote the host are drawn in Chinese, tail untouched") func quotedDiagnosticsAreDrawnInChinese() throws {
    let table = try String(contentsOf: tableURL, encoding: .utf8)
    for refusal in [SessionForkRefusal.hostAnsweredWithoutChildID(body: #"{"ok":false,"error":"no sessionId"}"#),.hostAnsweredUnrecordableChildID(id: "session-7f3c9d21")] {
      let drawn = try drawnThroughTable(refusal, in: table)
      print("FORK-DIAG-DRAWN: \(drawn)")
      let tail = try #require(refusal.arguments.first)
      #expect(drawn.hasSuffix(tail))
      let frame = String(drawn.dropLast(tail.count))
      let englishFrame = String(refusal.sentence.dropLast(tail.count))
      let translated = frame.unicodeScalars.contains(where: { $0.value > 0x7F })
      #expect(translated)
      #expect(frame != englishFrame)
    }
  }
  @Test("every sentence this phone writes is a row in the app's table") func tableKeysEverySentence() throws {
    let table = try String(contentsOf: tableURL, encoding: .utf8)
    for refusal in [SessionForkRefusal.hostDoesNotServeFork,.linkNotLive(word: "idle"),.noOpenSession,.hostAnsweredWithoutChildID(body: #"{"ok":false}"#),.hostAnsweredUnrecordableChildID(id: "session-child-01")] {
      let template = try #require(refusal.template)
      #expect(table.contains("\"" + template + "\" = "), "no row for \(template)")
    }
  }
}
@Suite("subagent runs are not threads") struct SubagentRunRenameTests {
  @Test("the fold still opens and closes one run at a time") func foldUnchanged() {
    var threads = SubagentThreads()
    threads.catalog(childID: "c-1", callID: "call-1", seq: 10)
    #expect(!threads.isExpanded("c-1"))
    let closed = threads.expand("c-1")
    #expect(closed.isEmpty)
    #expect(threads.isExpanded("c-1"))
    threads.collapse("c-1")
    #expect(!threads.isExpanded("c-1"))
    #expect(threads.thread(childID: "c-1")?.callID == "call-1")
    threads.catalog(childID: "c-2", callID: nil, seq: 11)
    #expect(threads.thread(childID: "c-2")?.callID == nil)
    for index in 3..<(SubagentThreads.concurrentLimit + 4) {
      threads.catalog(childID: "c-\(index)", callID: "call-\(index)", seq: index)
      _ = threads.expand("c-\(index)")
    }
    #expect(threads.expanded.count == SubagentThreads.concurrentLimit)
  }
}
