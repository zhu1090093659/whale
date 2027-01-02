import Foundation
import Testing
@testable import RemoteKit

private final class PromptPayloadBox: SessionPromptTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var sent: [JSONValue] = []
  private let reply: JSONValue
  init(reply: JSONValue = .object(["accepted": .bool(true)])) { self.reply = reply }
  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
    lock.withLock { sent.append(payload) }
    return reply
  }
  var payloads: [JSONValue] { lock.lock(); defer { lock.unlock() }; return sent }
}

@Suite("@ file reference grammar and closing preview") struct ReferenceAndPreviewTests {
  @Test("cursor grammar matches host activeAtToken for plain, quoted, email and UTF-16") func activeTokenGrammar() {
    let plainSource = "hello @src/in"
    let plain = FileMentionGrammar.activeToken(in: plainSource, cursorUTF16: plainSource.utf16.count)
    #expect(plain?.query == "src/in" && plain?.quoted == false && plain?.prefix == "@src/in")
    #expect(plain?.tokenRange.location == 6)

    let text = "a @src other"
    let midCursor = "a @src".utf16.count
    let mid = FileMentionGrammar.activeToken(in: text, cursorUTF16: midCursor)
    #expect(mid?.query == "src")
    #expect(FileMentionGrammar.activeToken(in: text, cursorUTF16: text.utf16.count) == nil)
    #expect(FileMentionGrammar.activeToken(in: "me@example.com", cursorUTF16: "me@example.com".utf16.count) == nil)
    #expect(FileMentionGrammar.activeToken(in: "a@b @ok", cursorUTF16: "a@b @ok".utf16.count)?.query == "ok")

    let quotedSource = "see @\"docs/design notes"
    let quoted = FileMentionGrammar.activeToken(in: quotedSource, cursorUTF16: quotedSource.utf16.count)
    #expect(quoted?.quoted == true && quoted?.query == "docs/design notes")
    let closedInside = "@\"foo bar\""
    #expect(FileMentionGrammar.activeToken(in: closedInside, cursorUTF16: 8)?.quoted == true)
    #expect(FileMentionGrammar.activeToken(in: closedInside, cursorUTF16: closedInside.utf16.count) == nil)
    #expect(FileMentionGrammar.activeToken(in: "@\"abc\"", cursorUTF16: "@\"abc\"".utf16.count)?.query == "\"abc\"")

    let emojiText = "😀 @a"
    let emojiToken = FileMentionGrammar.activeToken(in: emojiText, cursorUTF16: emojiText.utf16.count)
    #expect(emojiToken?.query == "a" && emojiToken?.tokenRange.location == 3)
  }

  @Test("workspace path resolution and mention formatting match host rules") func absolutePathAndFormat() {
    #expect(FileMentionGrammar.resolveWorkspacePath(cwd: "/work/whale/", path: "./src/a.swift") == "/work/whale/src/a.swift")
    #expect(FileMentionGrammar.resolveWorkspacePath(cwd: "/work/whale", path: "/abs/x") == "/abs/x")
    #expect(FileMentionGrammar.resolveWorkspacePath(cwd: "C:\\work\\whale", path: "src/a.swift") == "C:\\work\\whale\\src\\a.swift")
    #expect(FileMentionGrammar.formatPathMention(path: "a b/c.txt", isDirectory: false, preserveQuote: false) == "@\"a b/c.txt\"")
    #expect(FileMentionGrammar.formatPathMention(path: "dir/", isDirectory: true, preserveQuote: true) == "@\"dir/")
    #expect(FileMentionGrammar.formatPathMention(path: "bad\"name", isDirectory: false, preserveQuote: false) == nil)
    #expect(FileMentionGrammar.formatPathMention(path: "bad\nname", isDirectory: false, preserveQuote: false) == nil)
  }

  @Test("directory drill keeps relative open token while final insert writes absolute mention") func drillAndInsert() {
    let dir = FileReferenceCandidate(path: "src", kind: .directory)
    let drill1 = FileMentionGrammar.drill(candidate: dir, in: "hi @sr", cursorUTF16: "hi @sr".utf16.count)
    #expect(drill1?.text == "hi @src/")
    #expect(drill1.map { FileMentionGrammar.activeToken(in: $0.text, cursorUTF16: $0.cursorUTF16)?.query } == "src/")
    let drill2 = FileMentionGrammar.drill(candidate: FileReferenceCandidate(path: "my dir", kind: .directory), in: "@\"src", cursorUTF16: "@\"src".utf16.count)
    #expect(drill2?.text == "@\"my dir/")
    #expect(drill2.map { FileMentionGrammar.activeToken(in: $0.text, cursorUTF16: $0.cursorUTF16)?.query } == "my dir/")

    let file = FileReferenceCandidate(path: "src/index.ts", kind: .file)
    let inserted = FileMentionGrammar.insertAbsoluteMention(candidate: file, workspaceRoot: "/work/whale", in: "see @src/in", cursorUTF16: "see @src/in".utf16.count)
    #expect(inserted?.text == "see @/work/whale/src/index.ts ")
    #expect(inserted?.cursorUTF16 == (inserted?.text.utf16.count ?? -1))
    #expect(FileMentionGrammar.activeToken(in: inserted?.text ?? "", cursorUTF16: inserted?.cursorUTF16 ?? 0) == nil)

    let spacedFile = FileReferenceCandidate(path: "docs/a b.md", kind: .file)
    let quoted = FileMentionGrammar.insertAbsoluteMention(candidate: spacedFile, workspaceRoot: "/w", in: "@d", cursorUTF16: 2)
    #expect(quoted?.text == "@\"/w/docs/a b.md\" ")
    let existingSpace = FileMentionGrammar.insertAbsoluteMention(candidate: file, workspaceRoot: "/w", in: "@i here", cursorUTF16: 2)
    #expect(existingSpace?.text == "@/w/src/index.ts here")
  }

  @Test("subagent-stopped closing preview is folded by default and never markdown in preview") func closingPreviewModel() {
    let raw = "Background subagent 123 finished and will do no further work unless you send it more.\nIts closing message:\n## Result\n- Ran `swift test` with **bold** and many details that should not be rendered in the collapsed preview.\nLine two."
    var model = SubagentClosingPreview(text: raw, previewLimit: 60)
    #expect(!model.isExpanded)
    #expect(model.closingMessage.hasPrefix("## Result"))
    #expect(!model.closingMessage.contains("Background subagent"))
    #expect(model.previewText.count <= 61)
    #expect(!model.previewText.contains("`") && !model.previewText.contains("**") && !model.previewText.contains("##"))
    #expect(model.isTruncated)
    model.toggle()
    #expect(model.isExpanded)
    model.toggle()
    #expect(!model.isExpanded)
    let plain = SubagentClosingPreview(text: "short result")
    #expect(plain.closingMessage == "short result" && plain.previewText == "short result")
  }

  @Test("UserMessageLedger claims by optimisticId and never by ambiguous text when available") func ledgerOptimisticID() {
    var ledger = UserMessageLedger()
    ledger.expectEcho(of: "same", requestID: "req-1")
    ledger.expectEcho(of: "same", requestID: "req-2")
    #expect(ledger.decide(messageID: "m2", text: "same", optimisticId: "req-2") == .echo)
    #expect(ledger.decide(messageID: "m2", text: "same", optimisticId: "req-2") == .duplicate)
    #expect(ledger.decide(messageID: "m1", text: "same", optimisticId: "req-1") == .echo)
    #expect(ledger.hasSeen(messageID: "m1") && ledger.hasSeen(messageID: "m2"))
  }
}

@Suite("file staging, receipt prompt and snapshot reconciliation") @MainActor struct FileStageAndReconcileTests {
  @Test("a carrier-size refusal keeps the image in the draft without a second error banner")
  func oversizedImagesStayEditable() async {
    struct SizeRefusal: SessionPromptTransport {
      func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
        throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.frameTooLarge, message: "Too large"))
      }
    }
    let store = makeTestStore(promptTransport: SizeRefusal(), topicThreadDefaults: scratchDefaults("large-images"))
    store.armLinkForAutomation(.live(paired: true), capabilities: [])
    await store.open(sessionID: "s1")
    let image = DraftAttachment(mediaType: "image/jpeg", data: Data([1, 2, 3]))
    store.addAttachment(image)
    #expect(await store.send("review") == false)
    #expect(store.pendingAttachments == [image])
    #expect(!store.transcript.contains { $0.text == "review" })
    #expect(store.composerError == AttachmentRejection(attachment: nil, reason: .overFrameLimit).localizedDescription)
    #expect(store.errorMessage == nil)
  }

  @Test("non-image file stages once and prompt sends receipt; user-message files render and claim row") func fileStagePromptAndEcho() async {
    let ops = OpsCallRecorder { method, _ in
      if method == ProtocolV1.Method.sessionFileStage {
        return .object([
          "receiptId": .string("rc-1"),
          "file": .object(["attachmentId": .string("att-file-1"), "name": .string("notes.txt"), "bytes": .int(5)]),
        ])
      }
      return .object([:])
    }
    let prompt = PromptPayloadBox()
    let store = makeTestStore(promptTransport: prompt, topicThreadDefaults: scratchDefaults("file-stage"), opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.promptFileCapability])
    await store.open(sessionID: "s1")
    #expect(store.addFile(data: Data("hello".utf8), name: "notes.txt", mediaType: "text/plain"))
    #expect(store.pendingFiles.count == 1)
    #expect(await store.send(""))
    #expect(store.pendingFiles.isEmpty)
    let stagePayloads = ops.payloads(ProtocolV1.Method.sessionFileStage)
    #expect(stagePayloads.count == 1)
    #expect(stagePayloads.first?["data"]?.stringValue == "aGVsbG8=")
    #expect(stagePayloads.first?["name"]?.stringValue == "notes.txt")
    let promptPayload = prompt.payloads.first
    #expect(promptPayload?["files"]?.arrayValue?.first?.stringValue == "rc-1")
    #expect(promptPayload?["attachments"] == nil)
    let requestID = promptPayload?["requestId"]?.stringValue
    #expect(requestID != nil)

    store.apply(seq: 5, topic: ProtocolV1.Topic.sessionDelta, payload: .object([
      "sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.userMessage),
      "messageId": .string("m-file-1"), "text": .string(""),
      "optimisticId": .string(requestID ?? ""),
      "files": .array([.object(["attachmentId": .string("att-file-1"), "name": .string("notes.txt"), "bytes": .int(5)])]),
    ]))
    let userRows = store.transcript.filter { $0.kind == .user }
    #expect(userRows.count == 1)
    #expect(userRows.first?.attachments?.first?.attachmentID == "att-file-1")
    #expect(userRows.first?.attachments?.first?.name == "notes.txt")
  }

  @Test("file limits and subagent refusal happen before any fileStage upload") func fileLimitsAndSubagentGuard() async {
    #expect(FileAttachmentLimits.validate(name: "a.txt", data: Data()) == .emptyFile)
    #expect(FileAttachmentLimits.validate(name: "a\n.txt", data: Data("x".utf8)) == .invalidName)
    let huge = Data(repeating: 1, count: FileAttachmentLimits.maxRawBytes + 1)
    #expect(FileAttachmentLimits.validate(name: "big.bin", data: huge) == .overSizeLimit)
    #expect(FileAttachmentLimits.cleanName("C:\\tmp\\report.pdf") == "report.pdf")

    let ops = OpsCallRecorder { _, _ in .object(["receiptId": .string("x")]) }
    let store = makeTestStore(topicThreadDefaults: scratchDefaults("file-limits"), opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.promptFileCapability])
    store.adoptRoster([makeSession("child-1", parent: "s1", origin: "subagent")])
    await store.open(sessionID: "child-1")
    #expect(!store.canAttachFiles(to: "child-1"))
    #expect(!store.addFile(data: Data("hi".utf8), name: "a.txt"))
    #expect(store.pendingFiles.isEmpty)
    #expect(ops.count(ProtocolV1.Method.sessionFileStage) == 0)
    // Legacy host without prompt.file.v1 refuses and hides file attachment support.
    store.armLinkForAutomation(.live(paired: true), capabilities: [])
    #expect(!store.addFile(data: Data("hi".utf8), name: "a.txt"))
  }

  @Test("snapshot restore keeps accepted-but-not-yet-echoed prompt and dedupes snapshot rpcId") func snapshotPreservesPendingPrompt() async throws {
    let prompt = PromptPayloadBox()
    let box = SnapshotReplyBox(text: "earlier")
    let read = FnReadTransport { _, _ in box.payload() }
    let store = makeTestStore(readTransport: read, promptTransport: prompt, topicThreadDefaults: scratchDefaults("snap-preserve"))
    store.armLinkForAutomation(.live(paired: true), capabilities: [])
    await store.open(sessionID: "s1")
    #expect(await store.send("still in host inbox"))
    #expect(store.transcript.filter { $0.text == "still in host inbox" }.count == 1)

    await store.refreshTranscript()
    #expect(store.transcript.filter { $0.text == "still in host inbox" }.count == 1)

    // Once the baseline contains this prompt's rpcId, it is represented once and local tracking is released.
    let reqID = try #require(prompt.payloads.first?["requestId"]?.stringValue)
    box.setSnapshot(text: "still in host inbox", requestID: reqID)
    await store.refreshTranscript()
    #expect(store.transcript.filter { $0.text == "still in host inbox" }.count == 1)
  }

  @Test("file-only user entries omitted by SnapshotRenderer are restored from raw snapshot") func snapshotFileOnlyRowRestored() {
    let snapshot = SnapshotReplyBox.fileOnlySnapshot()
    let rendered = SnapshotRenderer.render(snapshot)
    #expect(rendered.items.isEmpty)
    let augmented = SnapshotUserMessageReconcile.augmentWithFiles(rendered.items, snapshot: snapshot)
    #expect(augmented.count == 1)
    #expect(augmented.first?.seq == 77)
    #expect(augmented.first?.attachments?.first?.name == "spec.pdf")
    #expect(SnapshotUserMessageReconcile.dedupeUserRows(augmented + augmented).count == 1)
  }

  @Test("queue rpcId reconciliation never claims same-text Outbox rows by text or legacy items without rpcId")
  func outboxQueueReconcilesExactRpcID() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let prompt = PromptPayloadBox()
    let ops = QueueSessionOpsBox(hostQueuePayload(items: []))
    let store = makeTestStore(
      cache: cache, promptTransport: prompt,
      topicThreadDefaults: scratchDefaults("outbox-rpc-exact"), opsTransport: ops)
    await store.open(sessionID: "s1")
    #expect(await store.send("same text"))
    #expect(await store.send("same text"))
    #expect(store.outbox.count == 2)
    #expect(prompt.payloads.isEmpty)
    let firstID = store.outbox[0].id
    let secondID = store.outbox[1].id
    let firstRequestID = store.outbox[0].requestID
    let secondRequestID = store.outbox[1].requestID
    let firstRowID = try #require(store.transcript.first(where: { $0._outboxEntryID == firstID })?.id)
    let secondRowID = try #require(store.transcript.first(where: { $0._outboxEntryID == secondID })?.id)

    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.queueCapability])
    ops.set(hostQueuePayload(items: [hostQueueItem(id: "q2", text: "same text", rpcId: secondRequestID)]))
    _ = await store.refreshSessionQueue(sessionID: "s1")

    #expect(store.outbox.map(\.id) == [firstID])
    #expect(store.outbox.first?.requestID == firstRequestID)
    #expect(prompt.payloads.isEmpty)
    let matched = try #require(store.transcript.first(where: { $0.id == secondRowID }))
    let unmatched = try #require(store.transcript.first(where: { $0.id == firstRowID }))
    #expect(matched.delivery == nil && matched._outboxEntryID == nil)
    #expect(unmatched.delivery == .queued && unmatched._outboxEntryID == firstID)
    #expect(store.transcript.filter { $0.kind == .user && $0.text == "same text" }.count == 2)
    await store.flushCardWrites()
    #expect(try cache.loadPendingOutbox().map(\.id) == [firstID])

    // A legacy queue item with identical text and no rpcId keeps the remaining Outbox entry untouched.
    ops.set(hostQueuePayload(items: [hostQueueItem(id: "q1", text: "same text")]))
    _ = await store.refreshSessionQueue(sessionID: "s1")
    #expect(store.outbox.map(\.id) == [firstID])
    #expect(store.transcript.first(where: { $0.id == firstRowID })?.delivery == .queued)
    #expect(store.transcript.first(where: { $0.id == secondRowID })?.delivery == nil)
    #expect(prompt.payloads.isEmpty)

    // The real user-message echo claims the exact bubble by optimisticId once.
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: .object([
      "sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.userMessage),
      "messageId": .string("m-accepted-2"), "text": .string("same text"),
      "optimisticId": .string(secondRequestID),
    ]))
    #expect(store.transcript.filter { $0.kind == .user && $0.text == "same text" }.count == 2)
    #expect(store.transcript.first(where: { $0.id == secondRowID })?.delivery == nil)
    #expect(store.transcript.first(where: { $0.id == firstRowID })?.delivery == .queued)
    #expect(prompt.payloads.isEmpty)
  }

  @Test("only user queue entries are editable and the corresponding echo retires just one")
  func contextIsNotAQueuedPrompt() async {
    let text = "background job demo finished"
    let ops = QueueSessionOpsBox(hostQueuePayload(items: [
      .object(["itemId": .string("system"), "placement": .string("context"), "text": .string(text)]),
      hostQueueItem(id: "q1", text: text), hostQueueItem(id: "q2", text: text, rpcId: "r2"),
      .object(["itemId": .string("steer"), "placement": .string("steering"), "text": .string(text)]),
    ]))
    let store = makeTestStore(topicThreadDefaults: scratchDefaults("queue-context"), opsTransport: ops)
    await store.open(sessionID: "s1")
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.queueCapability])
    _ = await store.refreshSessionQueue(sessionID: "s1")
    #expect(store.sessionQueue?.items.map { $0.itemID } == ["q1", "q2", "steer"])
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: .object([
      "sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.userMessage),
      "messageId": .string("actual"), "optimisticId": .string("r2"), "text": .string(text),
    ]))
    #expect(store.sessionQueue?.items.map { $0.itemID } == ["q1", "steer"])
  }

  @Test("First paired link establishes follow without fetching the queue; a reconnect restores it once")
  func queueRestorationNeedsAPreviousConnection() async {
    let ops = QueueSessionOpsBox(hostQueuePayload(items: []))
    let store = makeTestStore(opsTransport: ops)
    store.hostCapabilitiesFixture = [ProtocolV1.queueCapability]
    await store.open(sessionID: "s1")
    await store.adoptLink(.live(paired: true))
    #expect(ops.queueCallCount == 0)
    await reconnectStore(store)
    #expect(ops.queueCallCount == 1)
  }

  @Test("Reconnect checks the host queue before sending offline entries")
  func reconnectReconcilesBeforePumping() async throws {
    let prompt = PromptPayloadBox()
    let ops = QueueSessionOpsBox(hostQueuePayload(items: []))
    let store = makeTestStore(promptTransport: prompt, opsTransport: ops)
    store.hostCapabilitiesFixture = [ProtocolV1.queueCapability]
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "offline"))
    #expect(await store.send("queued"))
    let entry = try #require(store.outbox.first)
    ops.set(hostQueuePayload(items: [hostQueueItem(id: "q", text: entry.text, rpcId: entry.requestID)]))
    await store.adoptLink(.live(paired: true))
    await store.flushOutboxPump()
    #expect(ops.queueCallCount == 1)
    #expect(store.outbox.isEmpty)
    #expect(prompt.payloads.isEmpty)
  }

  @Test("queue rpcId reconciliation clears an unknown-outcome Outbox failure without resending")
  func outboxQueueReconcilesFailedEntryWithoutResend() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let prompt = DisconnectedPromptBox()
    let ops = QueueSessionOpsBox(hostQueuePayload(items: []))
    let store = makeTestStore(
      cache: cache, promptTransport: prompt,
      topicThreadDefaults: scratchDefaults("outbox-rpc-failed"), opsTransport: ops)
    await store.open(sessionID: "s1")
    #expect(await store.send("uncertain"))
    let entry = try #require(store.outbox.first)
    store.hostCapabilitiesFixture = [ProtocolV1.queueCapability]
    await store.adoptLink(.live(paired: true))
    await store.flushCardWrites()
    #expect(store.outbox.count == 1)
    #expect(store.outbox.first?.failure != nil)
    #expect(prompt.count == 1)
    #expect(store.transcript.first(where: { $0._outboxEntryID == entry.id })?.delivery == .failed)

    ops.set(hostQueuePayload(items: [hostQueueItem(id: "q1", text: entry.text, rpcId: entry.requestID)]))
    _ = await store.refreshSessionQueue(sessionID: "s1")
    await store.flushCardWrites()

    #expect(store.outbox.isEmpty)
    #expect(try cache.loadPendingOutbox().isEmpty)
    #expect(prompt.count == 1)
    #expect(store.transcript.filter { $0.kind == .user && $0.text == "uncertain" }.count == 1)
    let row = try #require(store.transcript.first(where: { $0.kind == .user && $0.text == "uncertain" }))
    #expect(row.delivery == nil && row.deliveryFailure == nil && !row.isError)
    #expect(row._outboxEntryID == nil)
    #expect(ops.queueCallCount == 1)
  }

  @Test("diagnostic log never records composer body or bridge error body") func sensitiveBodiesStayOutOfLogs() async {
    let fm = FileManager.default
    let dir = fm.temporaryDirectory.appendingPathComponent("whale-privacy-" + UUID().uuidString, isDirectory: true)
    try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
    defer {
      try? fm.removeItem(at: dir.appendingPathComponent("privacy.txt"))
      try? fm.removeItem(at: dir)
    }
    let log = EventLog(fileStem: "privacy", documents: dir)
    let ops = OpsCallRecorder { _, _ in
      throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.invalidArgs, message: "SECRET_BRIDGE_BODY"))
    }
    let store = makeTestStore(log: log, topicThreadDefaults: scratchDefaults("privacy"), opsTransport: ops)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.queueCapability])
    _ = await store.refreshSessionQueue(sessionID: "s1")
    store.reportComposerFailure("SECRET_DRAFT_BODY")
    log.close()
    let content = (try? String(contentsOf: log.fileURL, encoding: .utf8)) ?? ""
    #expect(!content.contains("SECRET_BRIDGE_BODY"))
    #expect(!content.contains("SECRET_DRAFT_BODY"))
  }
}

private final class SnapshotReplyBox: @unchecked Sendable {
  private let lock = NSLock()
  private var baselineText: String
  private var requestID: String?
  init(text: String) { self.baselineText = text }
  func setSnapshot(text: String, requestID: String?) {
    lock.lock(); self.baselineText = text; self.requestID = requestID; lock.unlock()
  }
  func payload() -> JSONValue {
    lock.lock(); let rid = requestID; let baselineText = self.baselineText; lock.unlock()
    let innerText: JSONValue = .object(["type": .string("text"), "text": .string(baselineText)])
    var source: [String: JSONValue] = ["kind": .string("user")]
    if let rid { source["rpcId"] = .string(rid) }
    return .object([
      "lastSeq": .int(1), "hasMore": .bool(false),
      "turns": .array([.object([
        "seq": .int(1),
        "entries": .array([.object([
          "type": .string("user/message"), "seq": .int(1), "time": .double(1_760_000_000_000),
          "data": .object([
            "id": .string("m-base-1"), "role": .string("user"),
            "content": .array([innerText]), "source": .object(source),
          ]),
        ])]),
      ])]),
    ])
  }
  static func fileOnlySnapshot() -> JSONValue {
    .object([
      "lastSeq": .int(77), "hasMore": .bool(false),
      "turns": .array([.object([
        "seq": .int(77),
        "entries": .array([.object([
          "type": .string("user/message"), "seq": .int(77),
          "data": .object([
            "id": .string("m-file-only"),
            "content": .array([.object([
              "type": .string("file"),
              "attachment": .object(["attachmentId": .string("f-pdf-1"), "name": .string("spec.pdf"), "bytes": .int(99)]),
            ])]),
            "source": .object(["kind": .string("user")]),
          ]),
        ])]),
      ])]),
    ])
  }
}

@Suite("per host and session draft persistence") struct DraftPersistenceTests {
  @Test("drafts are isolated by host and session, survive reload and prune oldest") func draftIsolationAndPruning() {
    let defaults = scratchDefaults("draft-store")
    let store = DraftStore(defaults: defaults)
    store.save("draft A1", hostID: "hostA", sessionID: "s1", at: Date(timeIntervalSince1970: 100))
    store.save("draft B1", hostID: "hostB", sessionID: "s1", at: Date(timeIntervalSince1970: 101))
    store.save("draft A2", hostID: "hostA", sessionID: "s2", at: Date(timeIntervalSince1970: 102))
    let reloaded = DraftStore(defaults: defaults)
    #expect(reloaded.load(hostID: "hostA", sessionID: "s1") == "draft A1")
    #expect(reloaded.load(hostID: "hostB", sessionID: "s1") == "draft B1")
    #expect(reloaded.load(hostID: "hostA", sessionID: "s2") == "draft A2")
    reloaded.clear(hostID: "hostA", sessionID: "s1")
    #expect(DraftStore(defaults: defaults).load(hostID: "hostA", sessionID: "s1").isEmpty)
    #expect(DraftStore(defaults: defaults).load(hostID: "hostB", sessionID: "s1") == "draft B1")
    reloaded.save("", hostID: "hostB", sessionID: "s1")
    #expect(DraftStore(defaults: defaults).load(hostID: "hostB", sessionID: "s1").isEmpty)

    for index in 0..<(DraftStore.maxEntries + 5) {
      reloaded.save("v\(index)", hostID: "h", sessionID: "s\(index)", at: Date(timeIntervalSince1970: Double(1000 + index)))
    }
    #expect(reloaded.entryCount() == DraftStore.maxEntries)
    #expect(reloaded.load(hostID: "h", sessionID: "s0").isEmpty)
    #expect(reloaded.load(hostID: "h", sessionID: "s204") == "v204")

    defaults.set(Data("not json".utf8), forKey: DraftStore.defaultsKey)
    #expect(DraftStore(defaults: defaults).load(hostID: "h", sessionID: "s204").isEmpty)
  }
}

private func hostQueueItem(id: String, text: String, rpcId: String? = nil) -> JSONValue {
  var obj: [String: JSONValue] = [
    "itemId": .string(id), "placement": .string("queued"), "text": .string(text),
    "content": .array([.object(["type": .string("text"), "text": .string(text)])]),
  ]
  if let rpcId { obj["rpcId"] = .string(rpcId) }
  return .object(obj)
}

private func hostQueuePayload(sessionID: String = "s1", items: [JSONValue]) -> JSONValue {
  .object([
    "sessionId": .string(sessionID), "running": .bool(true), "cursor": .int(0),
    "items": .array(items),
  ])
}

private final class QueueSessionOpsBox: SessionOpsTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var reply: JSONValue
  private var calls = 0
  init(_ reply: JSONValue) { self.reply = reply }
  func set(_ reply: JSONValue) { lock.lock(); self.reply = reply; lock.unlock() }
  var queueCallCount: Int { lock.lock(); defer { lock.unlock() }; return calls }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    return lock.withLock {
      if method == ProtocolV1.Method.sessionQueue { calls += 1 }
      return reply
    }
  }
}

private final class DisconnectedPromptBox: SessionPromptTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var sent = 0
  var count: Int { lock.lock(); defer { lock.unlock() }; return sent }
  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
    lock.withLock { sent += 1 }
    throw BridgeRequestFailure.disconnected(method: ProtocolV1.Method.sessionPrompt)
  }
}
