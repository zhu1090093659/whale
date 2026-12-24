import Foundation
import Testing
@testable import RemoteKit
@Suite("usage deltas") struct UsageDeltaTests {
  @Test("a reading folds into totals, a latest context figure and the turn it belongs to") func folds() {
    var totals = UsageTotals()
    totals.fold(UsageUpdate(usage: TokenUsage(inputTokens: 1_000, outputTokens: 200, totalTokens: 1_200, cacheReadTokens: 400, cacheWriteTokens: 0, reasoningTokens: 90), turn: 1, step: 1))
    #expect(totals.turn == 1)
    #expect(totals.step == 1)
    #expect(totals.cumulativeTokens == 1_200)
    #expect(totals.lastTotal == 1_200)
    #expect(totals.cacheReadTokens == 400)
    #expect(totals.contextTokens == 1_400)
    #expect(totals.promptTokens == 1_400)
    #expect(totals.cacheShare == 400.0 / 1_400.0)
    totals.fold(UsageUpdate(usage: TokenUsage(inputTokens: 2_000, outputTokens: 300, totalTokens: 2_300, cacheReadTokens: 100), turn: 1, step: 2))
    #expect(totals.cumulativeTokens == 3_500)
    #expect(totals.cacheReadTokens == 500)
    #expect(totals.contextTokens == 2_100)
    #expect(totals.step == 2)
    #expect(totals.promptTokens == 3_500)
    #expect(totals.cacheShare == 500.0 / 3_500.0)
  }
  @Test("turns and steps are counted, and the speed is the host's stamps") func countsAndSpeed() {
    var totals = UsageTotals()
    let stamp = StepTiming(startedAt: 1_000, firstTokenAt: 3_000, completedAt: 5_000)
    totals.fold(UsageUpdate(usage: TokenUsage(outputTokens: 200), turn: 1, step: 1, timing: stamp))
    totals.fold(UsageUpdate(usage: TokenUsage(outputTokens: 200), turn: 1, step: 2, timing: stamp))
    totals.fold(UsageUpdate(usage: TokenUsage(outputTokens: 200), turn: 2, step: 1, timing: stamp))
    #expect(totals.turnCount == 2)
    #expect(totals.stepCount == 3)
    #expect(totals.tokensPerSecond == 100)
  }
  @Test("a reading without the host's stamps states no speed") func noTimingNoSpeed() {
    var totals = UsageTotals()
    totals.fold(UsageUpdate(usage: TokenUsage(outputTokens: 500), turn: 1, step: 1))
    #expect(totals.tokensPerSecond == nil)
    #expect(totals.stepCount == 1)
  }
  @Test("a baseline folds into the same readings the deltas would produce") func historyFold() {
    let payload = JSONValue.object([
      "lastSeq": .int(9),
      "turns": .array([.object([
          "seq": .int(1),
          "endSeq": .int(9),
          "entries": .array([
            entry(seq: 5, type: "assistant/message", data: .object([
              "turn": .int(1),
              "step": .int(1),
              "message": .object(["content": .array([.object(["type": .string("reasoning"), "text": .string("thinking")]),.object(["type": .string("text"), "text": .string("the answer")])])]),
              "usage": .object(["inputTokens": .int(100), "outputTokens": .int(400), "cacheReadTokens": .int(900), "totalTokens": .int(1_400)]),
              "stream": stream(startedAt: 1_000, firstToken: 2_000, completedAt: 4_000),
            ])),
          ]),
        ]),
      ]),
    ])
    let rows = SnapshotRenderer.render(payload).items
    #expect(rows.filter { $0.usage != nil }.count == 1)
    #expect(rows.filter { $0.timing != nil }.count == 1)
    let totals = UsageTotals.folded(from: rows)
    #expect(totals.cumulativeTokens == 1_400)
    #expect(totals.contextTokens == 1_000)
    #expect(totals.cacheShare == 0.9)
    #expect(totals.turnCount == 1)
    #expect(totals.stepCount == 1)
    #expect(totals.tokensPerSecond == 200)
  }
  private func entry(seq: Int, type: String, data: JSONValue) -> JSONValue { .object(["seq": .int(seq), "time": .double(1_760_000_000_000), "type": .string(type), "data": data]) }
  @Test("the host's own stream shape yields the speed reading") func realStreamShape() {
    let data = JSONValue.object([
      "turn": .int(1), "step": .int(1),
      "usage": .object(["inputTokens": .int(585), "outputTokens": .int(329), "totalTokens": .int(31_762), "cacheReadTokens": .int(30_848)]),
      "stream": .array([.object(["type": .string("chunk"), "time": .double(1_792_476_120_781), "chunk": .object(["type": .string("block-start"), "blockType": .string("reasoning")])]),
        .object(["type": .string("reasoning-chunks"), "time0": .double(1_792_476_120_781), "index": .int(0), "dt": .array([.int(100), .int(900)]), "texts": .array([.string("thinking ")])]),
        .object(["type": .string("chunk"), "time": .double(1_792_476_121_760), "chunk": .object(["type": .string("block-end"), "index": .int(0)])]),
      ]),
    ])
    let timing = SnapshotRenderer.stepTiming(data)
    #expect(timing?.firstTokenAt == 1_792_476_120_781)
    #expect(timing?.completedAt == 1_792_476_121_781)
    var totals = UsageTotals()
    totals.fold(UsageUpdate(usage: TokenUsage.parse(data["usage"]!), turn: 1, step: 1, timing: timing))
    #expect(totals.tokensPerSecond == 329)
    #expect(totals.cacheShare.map { ($0 * 100).rounded() } == 98)
  }
  private func stream(startedAt: Double, firstToken: Double, completedAt: Double) -> JSONValue {
    .array([.object(["type": .string("chunk"), "time": .double(startedAt), "chunk": .object(["type": .string("block-start"), "index": .int(0)])]),
      .object(["type": .string("text-chunks"), "time0": .double(firstToken), "index": .int(1), "texts": .array([.string("the answer")]), "dt": .array([.double(completedAt - firstToken)])]),
      .object(["type": .string("chunk"), "time": .double(completedAt), "chunk": .object(["type": .string("finish")])]),
    ])
  }
  @Test("a hit rate is the cache reads over the whole prompt side") func cacheShare() {
    #expect(UsageTotals().cacheShare == nil)
    var cachedOnly = UsageTotals()
    cachedOnly.fold(UsageUpdate(usage: TokenUsage(cacheReadTokens: 400)))
    #expect(cachedOnly.cacheShare == 1)
    var mixed = UsageTotals()
    mixed.fold(UsageUpdate(usage: TokenUsage(inputTokens: 100, cacheReadTokens: 900)))
    #expect(mixed.cacheShare == 0.9)
  }
  @Test("a reading that carries one counter never invents the others") func partialReading() {
    var totals = UsageTotals()
    totals.fold(UsageUpdate(usage: TokenUsage(outputTokens: 40)))
    #expect(totals.cumulativeTokens == nil)
    #expect(totals.lastTotal == nil)
    #expect(totals.contextTokens == nil)
    #expect(totals.cacheReadTokens == nil)
    #expect(totals.isEmpty)
  }
  @Test("a total is derived from its two halves only when the host sent neither total") func derivedTotal() {
    #expect(TokenUsage(inputTokens: 10, outputTokens: 5).countedTotal == 15)
    #expect(TokenUsage(inputTokens: 10, outputTokens: 5, totalTokens: 99).countedTotal == 99)
    #expect(TokenUsage(inputTokens: 10).countedTotal == nil)
    #expect(TokenUsage().countedTotal == nil)
  }
  @Test("turn and step survive a reading that omits them") func missingTurnStep() {
    var totals = UsageTotals()
    totals.fold(UsageUpdate(usage: TokenUsage(totalTokens: 10), turn: 4, step: 2))
    totals.fold(UsageUpdate(usage: TokenUsage(totalTokens: 10)))
    #expect(totals.turn == 4)
    #expect(totals.step == 2)
    #expect(totals.cumulativeTokens == 20)
  }
  @Test("a usage delta with no reading at all is not a reading") func emptyReading() {
    #expect(UsageUpdate.parse(.object(["turn": .int(1)])) == nil)
    #expect(UsageUpdate.parse(.object(["usage": .object([:])])) == nil)
  }
  @Test("a session change drops every total") func reset() {
    var totals = UsageTotals()
    totals.fold(UsageUpdate(usage: TokenUsage(inputTokens: 8, totalTokens: 10), turn: 1, step: 1))
    #expect(!totals.isEmpty)
    totals.reset()
    #expect(totals == UsageTotals())
    #expect(totals.isEmpty)
  }
}
@Suite("user-message deltas") struct UserMessageDeltaTests {
  @Test("parses the words, the message id and the attachments in the order they were sent") func parses() {
    let payload = JSONValue.object(["text": .string("look at these"), "messageId": .string("msg_1"), "attachments": .array([.object(["attachmentId": .string("att_1"), "mediaType": .string("image/png"), "name": .string("a.png")]),.object(["attachmentId": .string("att_2"), "mediaType": .string("image/jpeg")])])])
    let parsed = UserMessageDelta.parse(payload)
    #expect(parsed.text == "look at these")
    #expect(parsed.messageID == "msg_1")
    #expect(parsed.attachments.map(\.attachmentID) == ["att_1", "att_2"])
    #expect(parsed.attachments[0].name == "a.png")
    #expect(parsed.attachments[1].name == nil)
    #expect(parsed.attachments[0].isFetchable)
  }
  @Test("a payload with no attachments and no id is a text-only message") func minimalPayload() {
    let parsed = UserMessageDelta.parse(.object(["text": .string("hello")]))
    #expect(parsed.messageID == nil)
    #expect(parsed.attachments.isEmpty)
    #expect(!parsed.isEmpty)
  }
  @Test("an attachment with no id is dropped rather than shown as unfetchable") func attachmentWithoutID() {
    let parsed = UserMessageDelta.parse(.object(["text": .string("x"), "attachments": .array([.object(["mediaType": .string("image/png")])])]))
    #expect(parsed.attachments.isEmpty)
  }
  @Test("a picture-only prompt is a message; an empty one is not") func emptiness() {
    let pictureOnly = UserMessageDelta(text: "", attachments: [MessageAttachment(attachmentID: "att_1", mediaType: "image/png")])
    #expect(!pictureOnly.isEmpty)
    #expect(UserMessageDelta(text: "").isEmpty)
  }
}
@Suite("one row per prompt") struct UserMessageLedgerTests {
  @Test("a prompt this phone sent is folded into the row already on screen") func echo() {
    var ledger = UserMessageLedger()
    ledger.expectEcho(of: "deploy it")
    #expect(ledger.decide(messageID: "msg_1", text: "deploy it") == .echo)
    #expect(ledger.decide(messageID: nil, text: "deploy it") == .append)
  }
  @Test("the same message id arriving twice is a duplicate") func duplicate() {
    var ledger = UserMessageLedger()
    #expect(ledger.decide(messageID: "msg_1", text: "hello") == .append)
    #expect(ledger.decide(messageID: "msg_1", text: "hello") == .duplicate)
  }
  @Test("a prompt from somewhere else appends") func foreignPrompt() {
    var ledger = UserMessageLedger()
    #expect(ledger.decide(messageID: "msg_9", text: "from the desktop") == .append)
  }
  @Test("the same words sent twice by this phone stay two rows") func twoIdenticalSends() {
    var ledger = UserMessageLedger()
    ledger.expectEcho(of: "again")
    ledger.expectEcho(of: "again")
    #expect(ledger.decide(messageID: "msg_1", text: "again") == .echo)
    #expect(ledger.decide(messageID: "msg_2", text: "again") == .echo)
    #expect(ledger.decide(messageID: "msg_3", text: "again") == .append)
  }
  @Test("leaving the session forgets both the ids and the pending echoes") func reset() {
    var ledger = UserMessageLedger()
    ledger.expectEcho(of: "hi")
    #expect(ledger.decide(messageID: "msg_1", text: "hi") == .echo)
    ledger.reset()
    #expect(ledger.decide(messageID: "msg_1", text: "hi") == .append)
  }
}
@Suite("session.delta dispatch") struct SessionDeltaDispatchTests {
  @Test("an unknown kind is unhandled, never a failure and never a guess") func unknownKind() {
    let parsed = SessionDelta.parse(kind: "future-kind", payload: .object(["x": .int(1)]))
    #expect(parsed == .unhandled(kind: "future-kind"))
  }
  @Test("every known kind maps to its own case") func knownKinds() {
    #expect(SessionDelta.parse(kind: "text", payload: .object(["text": .string("a")])) == .text("a"))
    #expect(SessionDelta.parse(kind: "reasoning", payload: .object(["text": .string("r")])) == .reasoning("r"))
    #expect(SessionDelta.parse(kind: "tool-call", payload: .object(["callId": .string("c1"), "name": .string("read"), "argumentsDelta": .string("{")])) == .toolCall(callID: "c1", name: "read", argumentsDelta: "{"))
    #expect(SessionDelta.parse(kind: "tool-result", payload: .object(["callId": .string("c1"), "output": .string("ok"), "isError": .bool(false)])) == .toolResult(callID: "c1", output: "ok", isError: false, meta: nil))
    #expect(SessionDelta.parse(kind: "turn-end", payload: .object(["reason": .string("completed")])) == .turnEnd(reason: "completed"))
    if case .userMessage(let message) = SessionDelta.parse(kind: "user-message", payload: .object(["text": .string("hi"), "messageId": .string("m1")])) {
      #expect(message.messageID == "m1")
      #expect(message.text == "hi")
    } else { Issue.record("user-message did not map to its own case") }
    if case .usage(let update) = SessionDelta.parse(kind: "usage", payload: .object(["usage": .object(["totalTokens": .int(7)])])) {
      #expect(update.usage.totalTokens == 7)
    } else { Issue.record("usage did not map to its own case") }
  }
  @Test("a usage kind that carries no reading is reported as unhandled rather than folded") func usageWithoutReading() { #expect(SessionDelta.parse(kind: "usage", payload: .object(["turn": .int(2)])) == .unhandled(kind: "usage")) }
  @Test("a missing optional field parses as absent, not as a placeholder word") func missingFields() {
    #expect(SessionDelta.parse(kind: "text", payload: .object([:])) == .text(""))
    #expect(SessionDelta.parse(kind: "turn-end", payload: .object([:])) == .turnEnd(reason: "unknown"))
  }
}
@Suite("SessionStore cached transcript usage") @MainActor struct SessionStoreTranscriptUsageTests {
  private struct UsageSnapshotTransport: SessionReadTransport {
    func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
      guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) unsupported")) }
      let sessionID = payload["sessionId"]?.stringValue ?? ""
      if sessionID == "session-a" {
        return .object([
          "lastSeq": .int(5),
          "hasMore": .bool(false),
          "turns": .array([.object([
              "entries": .array([.object([
                  "seq": .int(5),
                  "time": .double(1_760_000_000_000),
                  "type": .string("assistant/message"),
                  "data": .object(["turn": .int(1), "step": .int(1), "message": .object(["content": .array([.object(["type": .string("text"), "text": .string("ok")])])]), "usage": .object(["inputTokens": .int(200), "outputTokens": .int(50), "cacheReadTokens": .int(800), "totalTokens": .int(1_050)])]),
                ])
              ])
            ])
          ]),
        ])
      }
      return .object(["lastSeq": .int(1), "hasMore": .bool(false), "turns": .array([])])
    }
  }
  @Test("transcriptUsage stays equal to UsageTotals.folded across open, resident switch, and close") func transcriptUsageTracksTransitions() async {
    let store = makeTestStore(readTransport: UsageSnapshotTransport())
    store.hostCapabilitiesFixture = [ProtocolV1.snapshotSinceCapability]
    await store.adoptLink(.live(paired: true))
    #expect(store.transcriptUsage == UsageTotals.folded(from: store.transcript))
    await store.open(sessionID: "session-a")
    #expect(store.transcriptUsage == UsageTotals.folded(from: store.transcript))
    #expect(store.transcriptUsage.cumulativeTokens == 1_050)
    #expect(store.transcriptUsage.contextTokens == 1_000)
    await store.open(sessionID: "session-b")
    #expect(store.transcriptUsage == UsageTotals.folded(from: store.transcript))
    #expect(store.transcriptUsage.isEmpty)
    await store.open(sessionID: "session-a")
    #expect(store.transcriptUsage == UsageTotals.folded(from: store.transcript))
    #expect(store.transcriptUsage.cumulativeTokens == 1_050)
    store.closeSession(sessionID: "session-a")
    #expect(store.transcriptUsage == UsageTotals.folded(from: store.transcript))
    #expect(store.transcriptUsage.isEmpty)
  }
}
