import Foundation
import Testing
@testable import RemoteKit

actor FakeOpsTransport: OpsTransport {
  struct Call: Sendable, Equatable {
    let method: String
    let payload: JSONValue
  }
  private var queues: [String: [Result<JSONValue, BridgeRequestFailure>]] = [:]
  private var pausedMethods: Set<String> = []
  private var gates: [String: [CheckedContinuation<Void, Never>]] = [:]
  var capabilities: Set<String>?
  let stream: AsyncStream<BridgeSignal>
  let continuation: AsyncStream<BridgeSignal>.Continuation
  private(set) var calls: [Call] = []

  init(capabilities: Set<String>? = nil) {
    self.capabilities = capabilities
    var cont: AsyncStream<BridgeSignal>.Continuation!
    self.stream = AsyncStream { cont = $0 }
    self.continuation = cont
  }
  func succeed(_ json: JSONValue, for method: String) { queues[method, default: []].append(.success(json)) }
  func fail(_ code: String, message: String = "refused", for method: String) {
    queues[method, default: []].append(.failure(.refused(BridgeFailure(code: code, message: message))))
  }
  func failRequest(_ failure: BridgeRequestFailure, for method: String) { queues[method, default: []].append(.failure(failure)) }
  func pause(_ method: String) { pausedMethods.insert(method) }
  func openGate(_ method: String) {
    if var list = gates[method], !list.isEmpty { list.first!.resume(); gates[method] = Array(list.dropFirst()) }
  }
  func emit(topic: String, payload: JSONValue) { continuation.yield(.event(seq: 1, topic: topic, payload: payload)) }
  func calls(for method: String) -> [Call] { calls.filter { $0.method == method } }

  func opsCapabilities() async -> Set<String>? { capabilities }
  func opsEventStream() async -> AsyncStream<BridgeSignal> { stream }
  func opsRequest(_ method: String, payload: JSONValue) async throws -> JSONValue {
    calls.append(Call(method: method, payload: payload))
    if pausedMethods.contains(method) {
      await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in gates[method, default: []].append(c) }
    }
    guard var q = queues[method], !q.isEmpty else {
      throw BridgeRequestFailure.refused(BridgeFailure(code: "internal", message: "unscripted call \(method)"))
    }
    let next = q.removeFirst()
    queues[method] = q
    return try next.get()
  }
}

private func okObj(_ body: [String: JSONValue]) -> Result<JSONValue, BridgeRequestFailure> { .success(.object(body)) }

private func scheduleEntry(id: String = "sc-1", title: String = "Morning report", updatedAt: String = "rev-1", status: String = "active", extra: [String: JSONValue] = [:]) -> JSONValue {
  var obj: [String: JSONValue] = [
    "id": .string(id), "kind": .string("daily"), "title": .string(title), "prompt": .string("Summarize overnight runs"),
    "time": .string("09:00:00.000"), "timeZone": .string("UTC"), "scheduledAt": .string("2026-12-29T09:00:00.000Z"),
    "status": .string(status), "updatedAt": .string(updatedAt),
    "target": .object(["kind": .string("session"), "sessionId": .string("s-1")]),
  ]
  for (k, v) in extra { obj[k] = v }
  return .object(obj)
}

@Suite("ops protocol & terminal capabilities")
struct OpsProtocolTests {
  @Test func terminalCapabilityMethodsAndTopicDeclared() {
    #expect(ProtocolV1.clientCapabilities.contains("terminal.v1"))
    #expect(ProtocolV1.clientCapabilities.count == 39)
    #expect(Set(ProtocolV1.clientCapabilities).count == 39)
    #expect(ProtocolV1.Method.terminalList == "terminal.list")
    #expect(ProtocolV1.Method.terminalShells == "terminal.shells")
    #expect(ProtocolV1.Method.terminalCreate == "terminal.create")
    #expect(ProtocolV1.Method.terminalAttach == "terminal.attach")
    #expect(ProtocolV1.Method.terminalInput == "terminal.input")
    #expect(ProtocolV1.Method.terminalDetach == "terminal.detach")
    #expect(ProtocolV1.Method.terminalClose == "terminal.close")
    #expect(ProtocolV1.Method.terminalRename == "terminal.rename")
    #expect(ProtocolV1.Method.terminalHandBack == "terminal.handBack")
    #expect(ProtocolV1.Topic.terminalFrame == "terminal.frame")
    let helloCap = ProtocolV1.helloPayload.array("cap")
    #expect(helloCap.contains(.string("terminal.v1")))
  }
  @Test func jobsStoreExposesOpsTransportOnlyWhenUnderlyingSupportsIt() async {
    struct DualTransport: JobsTransport, OpsTransport {
      func jobsList(scope: JobScope, sessionID: String?) async throws -> JSONValue { .object([:]) }
      func opsRequest(_ method: String, payload: JSONValue) async throws -> JSONValue { .object([:]) }
    }
    let dualStore = await MainActor.run { JobsStore(transport: DualTransport()) }
    #expect(await dualStore.opsTransport != nil)
  }
}

@Suite("jobs output cursor and kill") @MainActor
struct JobOpsTests {
  @Test func overlapCursorAndUTF8BoundaryMerging() {
    var buffer = JobOutputBuffer(maxCharacters: 1000)
    let p1 = JobOutputPage.parse(.object([
      "jobId": .string("j1"), "from": .int(0), "next": .int(12),
      "chunks": .array([.object(["at": .int(0), "text": .string("hello world!")])]),
      "text": .string("hello world!"), "bytes": .int(12), "eof": .bool(false),
    ]))
    #expect(p1 != nil)
    buffer.apply(p1!)
    #expect(buffer.text == "hello world!")
    #expect(buffer.nextCursor == 12)

    let p2 = JobOutputPage.parse(.object([
      "jobId": .string("j1"), "from": .int(12), "next": .int(18),
      "chunks": .array([.object(["at": .int(10), "text": .string("ld more")])]),
      "eof": .bool(false),
    ]))!
    buffer.apply(p2)
    #expect(buffer.text == "hello world! more")
    #expect(!buffer.gapDetected)

    // Duplicate/overlapping earlier chunk does not duplicate bytes.
    var emoji = JobOutputBuffer()
    let e1 = JobOutputPage.parse(.object(["jobId": .string("e"), "from": .int(0), "next": .int(8), "chunks": .array([.object(["at": .int(0), "text": .string("🙂🙂")])]), "eof": .bool(false)]))!
    emoji.apply(e1)
    let overlapEmoji = JobOutputPage.parse(.object(["jobId": .string("e"), "from": .int(8), "next": .int(12), "chunks": .array([.object(["at": .int(4), "text": .string("🙂X")])]), "eof": .bool(false)]))!
    emoji.apply(overlapEmoji)
    #expect(emoji.text == "🙂🙂X")
    #expect(droppingLeadingUTF8Bytes(2, from: "🙂X") == "X")
  }

  @Test func gapBeforeSetsLossyAndRequestClampsBudget() async {
    #expect(JobOutputRequest.payload(jobId: "j", sessionID: nil, from: nil, maxBytes: 999_999)["maxBytes"] == .int(256 * 1024))
    #expect(JobOutputRequest.payload(jobId: "j", sessionID: nil, from: nil)["from"] == nil)
    let fake = FakeOpsTransport()
    let store = JobOpsStore(transport: fake)
    let job = JobView(id: "j1", kind: "bash", label: "build", status: .running, ownerSessionID: "s1")
    await fake.succeed(.object(["jobId": .string("j1"), "from": .int(50), "next": .int(60), "chunks": .array([.object(["at": .int(50), "text": .string("abc"), "gapBefore": .bool(true)])]), "lossy": .bool(true), "eof": .bool(false)]), for: ProtocolV1.Method.jobsOutput)
    await store.open(job: job, sessionID: "s1")
    #expect(store.outputText == "abc")
    #expect(store.outputLossy)
    #expect(store.buffer.gapDetected)
    let firstCall = await fake.calls(for: ProtocolV1.Method.jobsOutput).first
    #expect(firstCall?.payload["from"] == nil)
    #expect(firstCall?.payload["sessionId"] == .string("s1"))
    store.stop()
  }

  @Test func outputUnavailableDegradesWithoutRepeatedCalls() async {
    let fake = FakeOpsTransport(capabilities: Set([ProtocolV1.jobsOutputCapability]))
    await fake.fail(ProtocolV1.Code.jobsUnavailable, message: "no job/follow", for: ProtocolV1.Method.jobsOutput)
    let store = JobOpsStore(transport: fake)
    await store.open(job: JobView(id: "j1", kind: "pty", label: "", status: .running), sessionID: "s1")
    #expect(store.outputAvailability.isUnavailable)
    #expect(store.outputError == nil)
    await store.loadMoreOutput()
    #expect(await fake.calls(for: ProtocolV1.Method.jobsOutput).count == 1)
  }

  @Test func killSendsOnceWithSessionAndReceiptAndNeverRetries() async {
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["outcome": .string("requested")]), for: ProtocolV1.Method.jobsKill)
    await fake.fail("internal", message: "scheduler failed", for: ProtocolV1.Method.jobsKill)
    await fake.fail("job/not-found", message: "unknown job", for: ProtocolV1.Method.jobsKill)
    let store = JobOpsStore(transport: fake)
    await store.open(job: JobView(id: "j1", kind: "bash", label: "x", status: .running, ownerSessionID: "owner-1"), sessionID: nil)
    let r1 = await store.kill()
    #expect(r1?.outcome == "requested")
    #expect(r1?.sessionID == "owner-1")
    #expect(store.killNotice != nil)

    let r2 = await store.kill()
    #expect(r2 == nil)
    #expect(store.killError != nil)
    #expect(store.killError?.contains("not retried") == true)

    let r3 = await store.kill()
    #expect(r3 == nil)
    #expect(store.killNotice != nil)
    #expect(store.killError == nil)
    let killCalls = await fake.calls(for: ProtocolV1.Method.jobsKill)
    #expect(killCalls.count == 3)
    #expect(killCalls.first?.payload == .object(["jobId": .string("j1"), "sessionId": .string("owner-1")]))
  }

  @Test func killWithoutSessionRefusedLocally() async {
    let fake = FakeOpsTransport()
    let store = JobOpsStore(transport: fake)
    await store.open(job: JobView(id: "u1", kind: "bash", label: "", status: .running, ownerSessionID: nil), sessionID: nil)
    let receipt = await store.kill()
    #expect(receipt == nil)
    #expect(store.killError != nil)
    #expect(await fake.calls(for: ProtocolV1.Method.jobsKill).isEmpty)
  }
}

@Suite("schedule timing, conflict and store") @MainActor
struct ScheduleOpsTests {
  @Test func timingWireUsesSnakeCaseAndRoundTripsRecords() throws {
    #expect(ScheduleTimingInput.every(seconds: 90).json == .object(["kind": .string("every"), "every_seconds": .int(90)]))
    #expect(ScheduleTimingInput.daily(time: "08:30", timeZone: "Asia/Shanghai").json == .object(["kind": .string("daily"), "daily": .object(["time": .string("08:30"), "time_zone": .string("Asia/Shanghai")])]))
    #expect(ScheduleTimingInput.weekly(time: "09:00", timeZone: "UTC", weekdays: [5, 1]).json.objectValue?["weekly"]?.array("weekdays") == [.int(1), .int(5)])
    #expect(ScheduleTimingInput.atLocal(date: "2026-12-29", time: "08:00", timeZone: "UTC").json["at"]?.string("time_zone") == "UTC")
    #expect(ScheduleTimingInput.after(seconds: 0).validationMessage() != nil)
    #expect(ScheduleTimingInput.every(seconds: 30).validationMessage() != nil)
    #expect(ScheduleTimingInput.weekly(time: "09:00", timeZone: "UTC", weekdays: [0]).validationMessage() != nil)
    #expect(ScheduleTimingInput.cron(expression: "* * *", timeZone: "UTC").validationMessage() != nil)

    let record = scheduleEntry()
    let rebuilt = try #require(ScheduleTimingInput.fromRecord(record))
    #expect(rebuilt.json["daily"]?.string("time_zone") == "UTC")
  }

  @Test func listPaginationAndFilterPayloads() async {
    let fake = FakeOpsTransport(capabilities: [ProtocolV1.scheduleCapability])
    let list1: JSONValue = .object(["items": .array([scheduleEntry(id: "a"), scheduleEntry(id: "b")]), "shown": .int(2), "total": .int(3), "limit": .int(2), "offset": .int(0)])
    let list2: JSONValue = .object(["items": .array([scheduleEntry(id: "c", title: "Third")]), "shown": .int(1), "total": .int(3), "limit": .int(2), "offset": .int(2)])
    await fake.succeed(list1, for: ScheduleOpsMethod.list)
    await fake.succeed(list2, for: ScheduleOpsMethod.list)
    let store = ScheduleOpsStore(transport: fake, pageSize: 2)
    await store.load(filter: .inactive)
    #expect(store.tasks.map(\.id) == ["a", "b"])
    #expect(store.hasMore)
    await store.loadMore()
    #expect(store.tasks.map(\.id) == ["a", "b", "c"])
    #expect(!store.hasMore)
    let calls = await fake.calls(for: ScheduleOpsMethod.list)
    #expect(calls[0].payload == .object(["active": .bool(false), "limit": .int(2), "offset": .int(0)]))
    #expect(calls[1].payload["offset"] == .int(2))
    store.stop()
  }

  @Test func conflictIsNonErrorBodyAndReapplyUsesFreshStampOnce() async {
    let conflictFake = FakeOpsTransport()
    await conflictFake.succeed(.object(["items": .array([scheduleEntry()]), "shown": .int(1), "total": .int(1), "limit": .int(50), "offset": .int(0)]), for: ScheduleOpsMethod.list)
    await conflictFake.succeed(.object(["id": .string("sc-1"), "code": .string("schedule_conflict")]), for: ScheduleOpsMethod.edit)
    await conflictFake.succeed(scheduleEntry(title: "Changed by web", updatedAt: "rev-2"), for: ScheduleOpsMethod.view)
    await conflictFake.succeed(scheduleEntry(title: "My title", updatedAt: "rev-3"), for: ScheduleOpsMethod.edit)
    await conflictFake.succeed(.object(["items": .array([scheduleEntry(title: "My title", updatedAt: "rev-3")]), "shown": .int(1), "total": .int(1), "limit": .int(50), "offset": .int(0)]), for: ScheduleOpsMethod.list)

    let store = ScheduleOpsStore(transport: conflictFake)
    await store.load()
    let first = await store.update(id: "sc-1", patch: SchedulePatchInput(title: "My title"), expectedUpdatedAt: "rev-1")
    #expect(!first)
    #expect(store.conflict != nil)
    #expect(await conflictFake.calls(for: ScheduleOpsMethod.edit).count == 1)

    let reapplied = await store.reapplyConflict()
    #expect(reapplied)
    #expect(store.conflict == nil)
    let edits = await conflictFake.calls(for: ScheduleOpsMethod.edit)
    #expect(edits.count == 2)
    #expect(edits[0].payload["expectedUpdatedAt"] == .string("rev-1"))
    #expect(edits[1].payload["expectedUpdatedAt"] == .string("rev-2"))
    #expect(store.tasks.first?.title == "My title")
  }

  @Test func runNowExecutionPendingAndScheduleUnavailableDegrade() async {
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["items": .array([scheduleEntry()]), "shown": .int(1), "total": .int(1), "limit": .int(50), "offset": .int(0)]), for: ScheduleOpsMethod.list)
    await fake.succeed(.object(["id": .string("sc-1"), "code": .string("schedule_execution_pending")]), for: ScheduleOpsMethod.run)
    await fake.fail(ProtocolV1.Code.scheduleUnavailable, message: "no endpoint", for: ScheduleOpsMethod.run)
    let store = ScheduleOpsStore(transport: fake)
    await store.load()
    let task = store.tasks[0]
    let first = await store.runNow(task: task)
    #expect(!first)
    #expect(store.noticeMessage != nil)
    #expect(store.availability == .available)
    let second = await store.runNow(task: task)
    #expect(!second)
    #expect(store.availability.isUnavailable)
    #expect(await fake.calls(for: ScheduleOpsMethod.run).count == 2)
    store.stop()
  }

  @Test func deliveryLimitsReadAndAfterSummary() async {
    let afterTask = ScheduleTask(json: scheduleEntry(extra: ["kind": .string("after"), "afterSeconds": .int(120)]))
    #expect(afterTask.timingSummary.contains("2m"))
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["newSessionIntervalSeconds": .int(45)]), for: ScheduleOpsMethod.deliveryLimits)
    let store = ScheduleOpsStore(transport: fake)
    await store.loadDeliveryLimits()
    #expect(store.newSessionIntervalSeconds == 45)
    #expect(await fake.calls(for: ScheduleOpsMethod.deliveryLimits).first?.payload == .object([:]))
  }

  @Test func missingScheduleCapabilitySkipsRPC() async {
    let fake = FakeOpsTransport(capabilities: Set([ProtocolV1.jobsCapability]))
    let store = ScheduleOpsStore(transport: fake)
    await store.load()
    #expect(store.availability == .unavailable(ProtocolV1.scheduleCapability))
    #expect(await fake.calls.isEmpty)
  }

  @Test func scheduleChangedSignalRefreshesAndHistoryDeduplicates() async throws {
    let fake = FakeOpsTransport()
    let page1: JSONValue = .object(["items": .array([scheduleEntry()]), "shown": .int(1), "total": .int(1), "limit": .int(50), "offset": .int(0)])
    await fake.succeed(page1, for: ScheduleOpsMethod.list)
    await fake.succeed(page1, for: ScheduleOpsMethod.list)
    let store = ScheduleOpsStore(transport: fake)
    await store.load()
    await store.handleSignal(.event(seq: 9, topic: ProtocolV1.Topic.scheduleChanged, payload: .object(["changed": .bool(true)])))
    try await Task.sleep(for: .milliseconds(450))
    #expect(await fake.calls(for: ScheduleOpsMethod.list).count == 2)

    let r1: JSONValue = .object(["messageId": .string("m2"), "targetSessionId": .string("s1"), "deliveredAt": .string("t2"), "scheduledAt": .string("t2")])
    let r2: JSONValue = .object(["messageId": .string("m1"), "targetSessionId": .string("s1"), "deliveredAt": .string("t1"), "scheduledAt": .string("t1")])
    await fake.succeed(.object(["records": .array([r1]), "nextBefore": .string("m2"), "retention": .object(["days": .int(7), "records": .int(100)])]), for: ScheduleOpsMethod.history)
    await fake.succeed(.object(["records": .array([r1, r2]), "retention": .object(["days": .int(7), "records": .int(100)])]), for: ScheduleOpsMethod.history)
    await store.loadHistory(id: "sc-1", reset: true)
    await store.loadHistory(id: "sc-1", reset: false)
    #expect(store.history.map(\.messageID) == ["m2", "m1"])
    let histCalls = await fake.calls(for: ScheduleOpsMethod.history)
    #expect(histCalls[1].payload["before"] == .string("m2"))
    store.stop()
  }
}

@Suite("workspace file paths, paging and store") @MainActor
struct FileBrowserOpsTests {
  @Test func markdownRequiresTextAndARecognizedExtension() {
    for name in ["README.MD", "a.markdown", "a.mdown", "a.mkd", "a.mkdn"] {
      var preview = FilePreviewModel(absolutePath: "/w/" + name, name: name)
      #expect(preview.isMarkdown)
      preview.mode = .binary
      #expect(!preview.isMarkdown)
    }
    #expect(!FilePreviewModel(absolutePath: "/w/a.md.txt", name: "a.md.txt").isMarkdown)
  }
  @Test func pathHelpersAndBreadcrumbs() {
    #expect(WorkspacePath.isAbsolute("/a/b"))
    #expect(WorkspacePath.isAbsolute("C:\\work\\src"))
    #expect(!WorkspacePath.isAbsolute("relative/dir"))
    #expect(WorkspacePath.bridgePath("") == nil)
    #expect(WorkspacePath.join(parent: "/", child: "etc") == "/etc")
    #expect(WorkspacePath.join(parent: "C:\\work", child: "a/b") == "C:/work/a/b")
    #expect(WorkspacePath.parent(of: "/a") == "/")
    #expect(WorkspacePath.parent(of: "/") == nil)
    #expect(WorkspacePath.parent(of: "C:/a") == "C:/")
    #expect(WorkspacePath.isDescendantOrSame(root: "/w", candidate: "/w/sub/file"))
    #expect(!WorkspacePath.isDescendantOrSame(root: "/w", candidate: "/w2"))
    let crumbs = WorkspacePath.breadcrumbs(root: "/w/proj", current: "/w/proj/ios/Sources")
    #expect(crumbs.map(\.label) == ["proj", "ios", "Sources"])
    #expect(crumbs.last?.path == "/w/proj/ios/Sources")
  }

  @Test func textBufferJoinsPagesAndRejectsVersionOrGapMismatch() {
    var buf = WorkspaceTextBuffer()
    let p1 = WorkspaceTextPage.parse(.object(["absolutePath": .string("/w/a"), "version": .string("v1"), "offset": .int(1), "text": .string("one\ntwo"), "lines": .int(2), "eof": .bool(false)]))!
    let p2 = WorkspaceTextPage.parse(.object(["absolutePath": .string("/w/a"), "version": .string("v1"), "offset": .int(3), "text": .string("three"), "lines": .int(1), "eof": .bool(true)]))!
    let appliedFirst = buf.apply(p1)
    #expect(appliedFirst)
    #expect(buf.nextOffset == 3)
    let appliedSecond = buf.apply(p2)
    #expect(appliedSecond)
    #expect(buf.text == "one\ntwo\nthree")
    #expect(buf.eof)

    var changed = WorkspaceTextBuffer()
    _ = changed.apply(p1)
    let stale = WorkspaceTextPage.parse(.object(["absolutePath": .string("/w/a"), "version": .string("v2"), "offset": .int(3), "text": .string("new"), "lines": .int(1), "eof": .bool(true)]))!
    let staleApplied = changed.apply(stale)
    #expect(!staleApplied)
    #expect(changed.versionChanged)

    var gap = WorkspaceTextBuffer()
    let jump = WorkspaceTextPage.parse(.object(["absolutePath": .string("/w/a"), "version": .string("v1"), "offset": .int(9), "text": .string("far"), "lines": .int(1), "eof": .bool(true)]))!
    let jumpApplied = gap.apply(jump)
    #expect(!jumpApplied)
    #expect(gap.stalled)
    #expect(gap.text.isEmpty)
  }

  @Test func readRequestAndStoreUseSessionLookupKeyAndFallbackBytes() async {
    let readReq = WorkspaceFilesRequest.read(scope: "s-9", path: "/w/a", offset: 0, limit: 50_000)
    #expect(readReq["workspaceFileScopeId"] == .string("s-9"))
    #expect(readReq["offset"] == .int(1))
    #expect(readReq["limit"] == .int(20_000))

    let fake = FakeOpsTransport(capabilities: [ProtocolV1.filesReadCapability])
    await fake.succeed(.object(["path": .string(""), "entries": .array([.object(["name": .string("src"), "type": .string("directory")]), .object(["name": .string("bin.dat"), "type": .string("file"), "size": .int(10)])]), "truncated": .bool(false)]), for: WorkspaceFileMethod.list)
    await fake.succeed(.object(["path": .string("src"), "entries": .array([.object(["name": .string("bin.dat"), "type": .string("file")])]), "truncated": .bool(false)]), for: WorkspaceFileMethod.list)
    await fake.fail(WorkspaceFileMethod.notText, message: "NUL bytes", for: WorkspaceFileMethod.read)
    await fake.succeed(.object(["offset": .int(0), "eof": .bool(true), "bytes": .int(4), "data": .string(Data([0, 1, 65, 66]).base64EncodedString())]), for: WorkspaceFileMethod.readBytes)

    let store = FileBrowserStore(transport: fake, sessionID: "s-9", rootPath: "/w")
    await store.openInitial()
    await store.openDirectory(name: "src", path: "/w/src")
    await store.openFile(absolutePath: "/w/src/bin.dat", name: "bin.dat")
    #expect(store.preview?.mode == .binary)
    #expect(store.preview?.error == nil)
    #expect(store.preview?.binaryHex?.contains("00 01 41 42") == true)

    let calls = await fake.calls
    for call in calls where call.method.hasPrefix("files.") {
      #expect(call.payload["workspaceFileScopeId"] == .string("s-9"))
      #expect(call.payload.string("path")?.hasPrefix("/") == true)
      #expect(call.payload.object("location") == nil)
    }
  }

  @Test func previewVersionConflictStopsMixedPages() async {
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["path": .string(""), "entries": .array([.object(["name": .string("a.txt"), "type": .string("file")])]), "truncated": .bool(false)]), for: WorkspaceFileMethod.list)
    await fake.succeed(.object(["absolutePath": .string("/w/a.txt"), "version": .string("v1"), "offset": .int(1), "text": .string("l1"), "lines": .int(1), "eof": .bool(false)]), for: WorkspaceFileMethod.read)
    await fake.succeed(.object(["absolutePath": .string("/w/a.txt"), "version": .string("v2"), "offset": .int(2), "text": .string("l2"), "lines": .int(1), "eof": .bool(true)]), for: WorkspaceFileMethod.read)
    let store = FileBrowserStore(transport: fake, sessionID: "s-1", rootPath: "/w")
    await store.openInitial()
    await store.openFile(absolutePath: "/w/a.txt", name: "a.txt")
    await store.loadMorePreview()
    #expect(store.preview?.versionConflict == true)
    #expect(store.preview?.textBuffer.text == "l1")
    #expect(store.preview?.canLoadMore == false)
  }
}

@Suite("terminal screen, store and no replay") @MainActor
struct TerminalOpsTests {
  @Test func ansiSnapshotAndSplitSequenceScreenModel() {
    var screen = TerminalScreenBuffer(cols: 10, rows: 3, maxScrollback: 5)
    screen.feed("hello\r\n")
    screen.feed("\u{1B}[31mred\u{1B}[0m")
    #expect(screen.line(1).hasPrefix("red"))
    #expect(!screen.plainText.contains("[31m"))
    // Split CSI cursor move across feed calls.
    screen.feed("\u{1B}[3")
    screen.feed("C!")
    // Cursor was after "red" (col 3), then CSI 3C moved to col 6, then "!" at col 6.
    #expect(screen.line(1) == "red   !")
    // Snapshot replaces old screen completely.
    screen.replaceWithSnapshot(screen: "\u{1B}[2J\u{1B}[Htop line", cols: 10, rows: 3)
    #expect(screen.plainText == "top line")
    // Wrap & scrollback cap.
    var wrap = TerminalScreenBuffer(cols: 4, rows: 2, maxScrollback: 3)
    wrap.feed("abcdefgh1234")
    #expect(wrap.line(0).count <= 4)
    #expect(wrap.scrollback.count <= 3)
  }

  @Test func splitUTF8NeverBreaksCharacters() {
    let text = String(repeating: "🙂ab", count: 20)
    let pieces = splitUTF8Payload(text, maxBytes: 13)
    #expect(pieces.joined() == text)
    #expect(pieces.allSatisfy { $0.utf8.count <= 13 })
  }

  private func terminalJSON(id: String = "t-1", title: String = "Shell", control: String = "user") -> JSONValue {
    .object([
      "id": .string(id), "title": .string(title), "state": .string("running"), "cols": .int(80), "rows": .int(24),
      "cwd": .string("/w"), "origin": .string("user"), "control": .string(control),
      "shell": .object(["path": .string("/bin/zsh"), "args": .array([.string("-l")]), "name": .string("zsh")]),
    ])
  }

  @Test func snapshotArrivingBeforeAttachReplyIsKeptAndListParses() async {
    let fake = FakeOpsTransport(capabilities: [TerminalOps.capability])
    await fake.succeed(.array([terminalJSON()]), for: ProtocolV1.Method.terminalList)
    await fake.pause(ProtocolV1.Method.terminalAttach)
    await fake.succeed(.object(["ok": .bool(true), "attached": .bool(true), "id": .string("t-1"), "sessionId": .string("s-1")]), for: ProtocolV1.Method.terminalAttach)
    let store = TerminalStore(transport: fake, sessionID: "s-1")
    await store.open()
    #expect(store.terminals.count == 1)
    #expect(store.terminals.first?.shellPath == "/bin/zsh")

    let attachTask = Task { await store.attach(id: "t-1", sessionID: "s-1") }
    for _ in 0..<100 {
      if await fake.calls(for: ProtocolV1.Method.terminalAttach).count >= 1 { break }
      try? await Task.sleep(for: .milliseconds(5))
    }
    await store.handleSignal(.event(seq: 1, topic: TerminalOps.topic, payload: .object([
      "id": .string("t-1"), "sessionId": .string("s-1"), "type": .string("snapshot"), "sequence": .int(5),
      "screen": .string("early snapshot screen"), "writable": .bool(true), "info": terminalJSON(),
    ])))
    #expect(store.screen.plainText == "early snapshot screen")
    await fake.openGate(ProtocolV1.Method.terminalAttach)
    await attachTask.value
    #expect(store.isAttached)
    #expect(store.screen.plainText == "early snapshot screen")

    // Stale output before snapshot sequence ignored; newer output appended.
    await store.handleFrame(TerminalFrameEvent.parse(.object(["id": .string("t-1"), "type": .string("output"), "sequence": .int(4), "data": .string("STALE")]))!)
    await store.handleFrame(TerminalFrameEvent.parse(.object(["id": .string("t-1"), "type": .string("output"), "sequence": .int(6), "data": .string("\r\nnext")]))!)
    #expect(!store.screen.plainText.contains("STALE"))
    #expect(store.screen.plainText.contains("next"))
    await store.detachCurrent()
    #expect(store.connectionState == .detached)
    #expect(await fake.calls(for: ProtocolV1.Method.terminalDetach).count == 1)
    store.stop()
  }

  @Test func partialChunkFailureKeepsOnlyUnsentRemainder() async {
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["ok": .bool(true)]), for: ProtocolV1.Method.terminalAttach)
    let store = TerminalStore(transport: fake, sessionID: "s-1")
    await store.attach(id: "t-1", sessionID: "s-1")
    await store.handleFrame(TerminalFrameEvent.parse(.object(["id": .string("t-1"), "type": .string("snapshot"), "sequence": .int(1), "screen": .string(""), "writable": .bool(true)]))!)

    let text = String(repeating: "a", count: 4096 + 404) + String(repeating: "b", count: 500)
    let pieces = splitUTF8Payload(text, maxBytes: TerminalOps.inputChunkBytes)
    #expect(pieces.count == 2)
    await fake.succeed(.object(["ok": .bool(true), "sequence": .int(1)]), for: ProtocolV1.Method.terminalInput)
    await fake.fail(ProtocolV1.Code.terminalInputOverflow, message: "buffer full", for: ProtocolV1.Method.terminalInput)
    await fake.succeed(.object(["ok": .bool(true), "sequence": .int(3)]), for: ProtocolV1.Method.terminalInput)

    store.inputDraft = text
    let first = await store.sendDraft()
    #expect(!first)
    #expect(store.inputDraft == pieces[1])

    let second = await store.sendDraft()
    #expect(second)
    #expect(store.inputDraft.isEmpty)

    let inputs = await fake.calls(for: ProtocolV1.Method.terminalInput)
    #expect(inputs.count == 3)
    #expect(inputs[0].payload["data"] == .string(pieces[0]))
    #expect(inputs[1].payload["data"] == .string(pieces[1]))
    #expect(inputs[2].payload["data"] == .string(pieces[1]))
    #expect(inputs.map { $0.payload.int("sequence") } == [1, 2, 3])
    store.stop()
  }

  @Test func reconnectReattachesSnapshotWithoutReplayingInputAndExplicitDetachStaysDetached() async {
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["ok": .bool(true)]), for: ProtocolV1.Method.terminalAttach)
    let store = TerminalStore(transport: fake, sessionID: "s-1")
    await store.attach(id: "t-1", sessionID: "s-1")
    await store.handleFrame(TerminalFrameEvent.parse(.object(["id": .string("t-1"), "type": .string("snapshot"), "sequence": .int(1), "screen": .string("one"), "writable": .bool(true)]))!)
    await fake.succeed(.object(["ok": .bool(true), "sequence": .int(1)]), for: ProtocolV1.Method.terminalInput)
    _ = await store.sendText("ls\n")
    #expect(await fake.calls(for: ProtocolV1.Method.terminalInput).count == 1)

    // Socket drops: attachment state moves to detached and input stops.
    await store.handleSignal(.link(.closed))
    #expect(!store.canSendInput)
    let whileDown = await store.sendText("must not send")
    #expect(!whileDown)

    // Reconnect: bridge attaches again, fresh snapshot replaces screen, zero input replay.
    await fake.succeed(.array([terminalJSON()]), for: ProtocolV1.Method.terminalList)
    await fake.succeed(.object(["ok": .bool(true)]), for: ProtocolV1.Method.terminalAttach)
    await store.handleSignal(.link(.live(paired: true)))
    #expect(store.isAttached)
    #expect(await fake.calls(for: ProtocolV1.Method.terminalAttach).count == 2)
    #expect(await fake.calls(for: ProtocolV1.Method.terminalInput).count == 1)

    // Client sequence restarts at 1 on the fresh attachment.
    await fake.succeed(.object(["ok": .bool(true)]), for: ProtocolV1.Method.terminalInput)
    _ = await store.sendText("new")
    let inputs = await fake.calls(for: ProtocolV1.Method.terminalInput)
    #expect(inputs.last?.payload["sequence"] == .int(1))

    await store.detachCurrent()
    await store.handleSignal(.link(.retrying(attempt: 1, delaySeconds: 1, reason: "drop")))
    await store.handleSignal(.link(.live(paired: true)))
    #expect(await fake.calls(for: ProtocolV1.Method.terminalAttach).count == 2)
    store.stop()
  }

  @Test func closeHandBackAndCapabilityGateBehave() async {
    let gated = FakeOpsTransport(capabilities: Set([ProtocolV1.jobsCapability]))
    let gatedStore = TerminalStore(transport: gated, sessionID: "s-1")
    await gatedStore.open()
    #expect(gatedStore.availability.isUnavailable)
    #expect(await gated.calls.isEmpty)

    let fake = FakeOpsTransport()
    await fake.succeed(.object(["id": .string("t-9"), "title": .string("zsh"), "cols": .int(80), "rows": .int(24), "state": .string("running")]), for: ProtocolV1.Method.terminalCreate)
    for _ in 0..<4 { await fake.succeed(.array([]), for: ProtocolV1.Method.terminalList) }
    await fake.succeed(.object(["ok": .bool(true), "closed": .bool(true), "id": .string("t-1")]), for: ProtocolV1.Method.terminalClose)
    await fake.succeed(.string("needs-confirmation"), for: ProtocolV1.Method.terminalHandBack)
    await fake.succeed(.string("returned"), for: ProtocolV1.Method.terminalHandBack)
    await fake.fail("service-unavailable", message: "host busy", for: ProtocolV1.Method.terminalCreate)

    let store = TerminalStore(transport: fake, sessionID: "s-1")
    let created = await store.create()
    #expect(created?.id == "t-9")
    let closed = await store.close(id: "t-1")
    #expect(closed)
    #expect(await fake.calls(for: ProtocolV1.Method.terminalClose).count == 1)

    let hb1 = await store.handBack(id: "t-1", confirmed: false)
    #expect(hb1 == "needs-confirmation")
    #expect(store.handBackNeedsConfirmation)
    #expect(await fake.calls(for: ProtocolV1.Method.terminalHandBack).count == 1)
    store.dismissHandBackPrompt()
    #expect(!store.handBackNeedsConfirmation)
    let hb2 = await store.handBack(id: "t-1", confirmed: true)
    #expect(hb2 == "returned")
    #expect(!store.handBackNeedsConfirmation)

    let failedCreate = await store.create()
    #expect(failedCreate == nil)
    #expect(await fake.calls(for: ProtocolV1.Method.terminalCreate).count == 2)
    store.stop()
  }
}

@Suite("diagnostics plugins and devices") @MainActor
struct DiagnosticsAndDevicesTests {
  @Test func readinessAndLinkDiagnosticsParse() async {
    let fake = FakeOpsTransport()
    await fake.succeed(.object([
      "ready": .bool(true), "proto": .int(1), "minor": .int(23), "hostTag": .string("mac"),
      "domains": .object([
        "jobs": .object(["available": .bool(true), "output": .bool(true), "kill": .bool(false)]),
        "push": .object(["available": .bool(true), "enabled": .bool(true), "mode": .string("apns")]),
      ]),
    ]), for: HostOpsMethod.hostReadiness)
    await fake.succeed(.object([
      "server": .string("whale-bridge"), "proto": .int(1), "minor": .int(23), "paired": .bool(true),
      "push": .object(["enabled": .bool(true), "mode": .string("apns")]),
      "gateway": .object(["ok": .bool(true), "latencyMs": .int(12)]),
      "endpoints": .object(["jobsFollow": .bool(true), "schedule": .bool(false)]),
    ]), for: HostOpsMethod.diagnosticsLink)
    let store = DiagnosticsOpsStore(transport: fake)
    await store.loadReadiness()
    await store.loadLink()
    #expect(store.readiness?.minor == 23)
    #expect(store.readiness?.domains.first?.key == "jobs")
    #expect(store.readiness?.domains.first?.flags["kill"] == false)
    #expect(store.linkDiagnostics?.gatewayLatencyMs == 12)
    #expect(store.linkDiagnostics?.endpoints.map(\.name) == ["jobsFollow", "schedule"])

    await fake.fail(ProtocolV1.Code.pluginsUnavailable, message: "not mounted", for: HostOpsMethod.pluginsList)
    await store.loadPlugins()
    #expect(store.pluginsAvailability.isUnavailable)
  }

  @Test func pluginMetaLocalizedAndPresetRowsParse() {
    let snap: JSONValue = .object([
      "managementAvailable": .bool(false),
      "entries": .array([
        .object(["entryId": .string("e1"), "moduleName": .string("@scope/mod-a"), "enabled": .bool(true), "fiberPhase": .string("active"), "meta": .object(["title": .string("Alpha"), "description": .object(["en": .string("Desc en")])])]),
        .object(["entryId": .string("e2"), "moduleName": .string("mod-b"), "enabled": .bool(false), "fiberPhase": .null]),
      ]),
      "agentPresets": .array([.object(["id": .string("p1"), "name": .string("Default"), "isDefault": .bool(true), "rows": .array([.object(["moduleName": .string("m"), "enabled": .string("conditional")])])])]),
    ])
    let parsed = PluginInventoryModel.parse(snap)
    #expect(parsed?.entries.count == 2)
    #expect(parsed?.entries.first?.title == "Alpha")
    #expect(parsed?.entries.first?.detail == "Desc en")
    #expect(parsed?.entries.last?.title == "mod-b")
    #expect(parsed?.entries.last?.fiberPhase == "none")
    #expect(parsed?.agentPresets.first?.rows.first?.enabledLabel == "conditional")
  }

  @Test func devicesRevokeRemovesRowAndSelfRevokeIsHandledWithoutRetry() async {
    let fake = FakeOpsTransport()
    let listJSON: JSONValue = .object(["devices": .array([
      .object(["deviceId": .string("dev-self"), "fingerprint": .string("abcdef0123456789"), "current": .bool(true), "lastSeenAt": .double(1_700_000_000_000)]),
      .object(["deviceId": .string("dev-other"), "fingerprint": .string("ffeeddccbbaa"), "createdAt": .int(1_700_000_000_000)]),
    ])])
    await fake.succeed(listJSON, for: HostOpsMethod.devicesList)
    await fake.fail("internal", message: "roster write failed", for: HostOpsMethod.devicesRevoke)
    await fake.succeed(.object(["ok": .bool(true), "revoked": .bool(true)]), for: HostOpsMethod.devicesRevoke)
    await fake.failRequest(.disconnected(method: HostOpsMethod.devicesRevoke), for: HostOpsMethod.devicesRevoke)

    let store = DevicesStore(transport: fake)
    await store.load()
    #expect(store.devices.count == 2)
    #expect(store.devices.first?.isCurrent == true)
    #expect(store.devices.first?.shortFingerprint == "abcdef012345")

    let failed = await store.revoke(deviceID: "dev-other")
    #expect(!failed)
    #expect(store.errorMessage != nil)
    #expect(await fake.calls(for: HostOpsMethod.devicesRevoke).count == 1)

    let ok = await store.revoke(deviceID: "dev-other")
    #expect(ok)
    #expect(store.devices.map(\.id) == ["dev-self"])

    let selfRevoke = await store.revoke(deviceID: "dev-self")
    #expect(!selfRevoke)
    #expect(!store.selfRevoked)
    #expect(store.devices.map(\.id) == ["dev-self"])
    #expect(store.noticeMessage?.lowercased().contains("outcome unknown") == true)
    #expect(store.noticeMessage?.lowercased().contains("refresh") == true)
    #expect(await fake.calls(for: HostOpsMethod.devicesRevoke).count == 3)
    #expect(await fake.calls(for: HostOpsMethod.devicesRevoke).allSatisfy { $0.payload["deviceId"] != nil })
  }

  @Test func devicesRevokeRequiresRevokedTrueAndNeverConfirmsUncertainSelfRevoke() async {
    let fake = FakeOpsTransport()
    let listJSON: JSONValue = .object(["devices": .array([
      .object(["deviceId": .string("dev-self"), "fingerprint": .string("abcdef0123456789"), "current": .bool(true)]),
      .object(["deviceId": .string("dev-other"), "fingerprint": .string("ffeeddccbbaa")]),
    ])])
    await fake.succeed(listJSON, for: HostOpsMethod.devicesList)
    await fake.succeed(.object(["ok": .bool(true), "revoked": .bool(false)]), for: HostOpsMethod.devicesRevoke)
    await fake.succeed(.object(["ok": .bool(true)]), for: HostOpsMethod.devicesRevoke)
    await fake.failRequest(.timeout(method: HostOpsMethod.devicesRevoke), for: HostOpsMethod.devicesRevoke)
    await fake.failRequest(.disconnected(method: HostOpsMethod.devicesRevoke), for: HostOpsMethod.devicesRevoke)
    await fake.succeed(.object(["ok": .bool(false), "revoked": .bool(true)]), for: HostOpsMethod.devicesRevoke)

    let store = DevicesStore(transport: fake)
    await store.load()
    #expect(store.devices.count == 2)

    let notFound = await store.revoke(deviceID: "dev-other")
    #expect(!notFound)
    #expect(store.devices.count == 2)
    #expect(!store.selfRevoked)
    #expect(store.noticeMessage?.lowercased().contains("not found") == true)

    let missingFlag = await store.revoke(deviceID: "dev-other")
    #expect(!missingFlag)
    #expect(store.devices.count == 2)
    #expect(store.noticeMessage?.lowercased().contains("not found") == true)

    let timedOut = await store.revoke(deviceID: "dev-self")
    #expect(!timedOut)
    #expect(!store.selfRevoked)
    #expect(store.devices.map(\.id) == ["dev-self", "dev-other"])
    #expect(store.noticeMessage?.lowercased().contains("outcome unknown") == true)
    #expect(store.noticeMessage?.lowercased().contains("refresh") == true)

    let disconnected = await store.revoke(deviceID: "dev-self")
    #expect(!disconnected)
    #expect(!store.selfRevoked)
    #expect(store.devices.count == 2)
    #expect(store.noticeMessage?.lowercased().contains("outcome unknown") == true)

    // The bridge contract makes body.revoked the sole confirmation, independent of legacy ok.
    let confirmed = await store.revoke(deviceID: "dev-self")
    #expect(confirmed)
    #expect(store.selfRevoked)
    #expect(store.devices.map(\.id) == ["dev-other"])
    #expect(await fake.calls(for: HostOpsMethod.devicesRevoke).count == 5)
  }

  @Test func deviceRevokeConfirmationOnlyAcceptsRevokedTrue() async {
    #expect(DeviceRevokeConfirmation.isConfirmed(.object(["revoked": .bool(true)])))
    #expect(DeviceRevokeConfirmation.isConfirmed(.object(["ok": .bool(true), "revoked": .bool(true)])))
    #expect(DeviceRevokeConfirmation.isConfirmed(.object(["ok": .bool(false), "revoked": .bool(true)])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.object(["ok": .bool(true), "revoked": .bool(false)])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.object(["revoked": .bool(false)])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.object(["ok": .bool(true)])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.object([:])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.object(["ok": .bool(true), "revoked": .string("true")])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.object(["revoked": .int(1)])))
    #expect(!DeviceRevokeConfirmation.isConfirmed(.null))

    // Store entry point: `ok:true` with `revoked:false` or missing `revoked` must not mutate local state.
    let fake = FakeOpsTransport()
    await fake.succeed(.object(["devices": .array([
      .object(["deviceId": .string("dev-self"), "fingerprint": .string("abcdef0123456789"), "current": .bool(true)]),
    ])]), for: HostOpsMethod.devicesList)
    await fake.succeed(.object(["ok": .bool(true), "revoked": .bool(false)]), for: HostOpsMethod.devicesRevoke)
    await fake.succeed(.object(["ok": .bool(true)]), for: HostOpsMethod.devicesRevoke)
    await fake.succeed(.object(["ok": .bool(true), "revoked": .bool(true)]), for: HostOpsMethod.devicesRevoke)
    let store = DevicesStore(transport: fake)
    await store.load()
    #expect(await store.revoke(deviceID: "dev-self") == false)
    #expect(store.selfRevoked == false)
    #expect(store.devices.map(\.id) == ["dev-self"])
    #expect(await store.revoke(deviceID: "dev-self") == false)
    #expect(store.selfRevoked == false)
    #expect(store.devices.map(\.id) == ["dev-self"])
    #expect(await store.revoke(deviceID: "dev-self") == true)
    #expect(store.selfRevoked == true)
    #expect(store.devices.isEmpty)
    #expect(await fake.calls(for: HostOpsMethod.devicesRevoke).count == 3)
  }

  @Test func mainSettingsAndDevicesStoreRevokeShareConfirmationBeforeForgetStaticWiring() throws {
    // App target is not a SwiftPM target of Package.swift, so AppModel cannot be imported here.
    // Verify the static wiring instead: both entry points call DeviceRevokeConfirmation.isConfirmed
    // and AppModel never calls forgetHost before that guard nor falls back to ok / `?? true`.
    let repoIOS = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent() // RemoteKitTests
      .deletingLastPathComponent() // Tests
      .deletingLastPathComponent() // ios
    let appSource = try String(contentsOf: repoIOS.appendingPathComponent("App/AppModel.swift"), encoding: .utf8)
    guard let fnStart = appSource.range(of: "func revokeCurrentPhoneOnHost()")?.lowerBound,
          let fnEnd = appSource[fnStart...].range(of: "private static let createWorkspaceKey")?.lowerBound else {
      Issue.record("revokeCurrentPhoneOnHost body not found in AppModel.swift")
      return
    }
    let fnBody = String(appSource[fnStart..<fnEnd])
    #expect(fnBody.contains("DeviceRevokeConfirmation.isConfirmed(body)"))
    #expect(!fnBody.contains("?? true"))
    #expect(!fnBody.contains("body.bool(\"ok\")"))
    if let guardPos = fnBody.range(of: "guard DeviceRevokeConfirmation.isConfirmed(body) else")?.lowerBound,
            let forgetPos = fnBody.range(of: "await forgetHost(")?.lowerBound {
      #expect(guardPos < forgetPos)
    } else {
      Issue.record("AppModel revokeCurrentPhoneOnHost must guard on shared confirmation before await forgetHost")
    }

    let opsSource = try String(contentsOf: repoIOS.appendingPathComponent("Sources/RemoteKit/DiagnosticsOps.swift"), encoding: .utf8)
    #expect(opsSource.contains("body.bool(\"revoked\") == true"))
    #expect(opsSource.contains("guard DeviceRevokeConfirmation.isConfirmed(body) else"))
  }

  @Test func devicesMissingHostOpsCapabilityMakesNoCalls() async {
    let fake = FakeOpsTransport(capabilities: [ProtocolV1.diagnosticsCapability])
    let store = DevicesStore(transport: fake)
    await store.load()
    #expect(store.availability.isUnavailable)
    #expect(await fake.calls.isEmpty)
  }
}
