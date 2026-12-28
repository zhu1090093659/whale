import Foundation
import Testing
@testable import RemoteKit
@Suite("Questions v1") struct QuestionsTests {
  @Test("a question.request parses every field the contract names") func parsesTheContract() throws {
    let payload = JSONValue.object([
      "sessionId": .string("s1"),
      "callId": .string("c7"),
      "state": .string("open"),
      "expiresAt": .int(1757000000000),
      "questions": .array([
        .object(["id": .string("q1"), "header": .string("Start"), "question": .string("Which way?"), "detail": .string("one of two"), "multiSelect": .bool(true), "options": .array([.object(["label": .string("a"), "description": .string("left")]),.object(["label": .string("b")])])]),
        .object(["id": .string("q2"), "question": .string("Why?")]),
      ]),
    ])
    let request = try #require(Questions.parseRequest(payload))
    #expect(request.sessionID == "s1")
    #expect(request.callID == "c7")
    #expect(request.state == "open")
    #expect(request.isContinued == false)
    #expect(request.expiresAt == 1_757_000_000_000)
    #expect(request.key == "s1/c7")
    #expect(request.questions.count == 2)
    let first = request.questions[0]
    #expect(first.id == "q1")
    #expect(first.header == "Start")
    #expect(first.question == "Which way?")
    #expect(first.detail == "one of two")
    #expect(first.multiSelect)
    #expect(first.options == [QuestionOption(label: "a", description: "left"), QuestionOption(label: "b")])
    let second = request.questions[1]
    #expect(second.id == "q2")
    #expect(second.header == nil)
    #expect(second.options.isEmpty)
    #expect(second.multiSelect == false)
  }
  @Test("continued is a state, not an expiry") func continuedStaysAnswerable() throws {
    let payload = JSONValue.object(["sessionId": .string("s1"), "callId": .string("c7"), "state": .string("continued"), "questions": .array([.object(["id": .string("q1")])])])
    let request = try #require(Questions.parseRequest(payload))
    #expect(request.isContinued)
    #expect(request.questions.count == 1)
  }
  @Test("an unknown state is preserved instead of rejected") func unknownStateIsCarriedThrough() throws {
    let payload = JSONValue.object(["sessionId": .string("s1"), "callId": .string("c7"), "state": .string("withdrawn"), "questions": .array([.object(["id": .string("q1")])])])
    let request = try #require(Questions.parseRequest(payload))
    #expect(request.state == "withdrawn")
    #expect(request.isContinued == false)
  }
  @Test("a bad payload degrades instead of crashing") func badPayloadDegrades() throws {
    let payload = JSONValue.object([
      "sessionId": .string("s1"),
      "callId": .string("c7"),
      "state": .int(3),
      "expiresAt": .string("soon"),
      "futureField": .object(["anything": .null]),
      "questions": .array([.object(["question": .string("unnamed")]),.object(["id": .string("q1"), "question": .null, "options": .string("not an array"), "multiSelect": .string("yes")])]),
    ])
    let request = try #require(Questions.parseRequest(payload))
    #expect(request.state == "open")
    #expect(request.expiresAt == nil)
    #expect(request.questions.count == 1)
    #expect(request.questions[0].id == "q1")
    #expect(request.questions[0].question == "")
    #expect(request.questions[0].options.isEmpty)
    #expect(request.questions[0].multiSelect == false)
  }
  @Test("a frame with no session or no call id is dropped") func unkeyableFramesAreDropped() {
    #expect(Questions.parseRequest(.object(["callId": .string("c7")])) == nil)
    #expect(Questions.parseRequest(.object(["sessionId": .string("s1")])) == nil)
    #expect(Questions.parseRequest(.object(["sessionId": .string(""), "callId": .string("c7")])) == nil)
    #expect(Questions.parseRequest(.array([])) == nil)
    #expect(Questions.parseRequest(.null) == nil)
  }
  @Test("question.answer carries the contract's payload and drops absent custom") func answerPayloadMatchesTheContract() throws {
    let payload = Questions.answerRequest(sessionID: "s1", callID: "c7", answers: [QuestionAnswer(id: "q1", selected: ["a", "b"], custom: "note"), QuestionAnswer(id: "q2", selected: ["c"]), QuestionAnswer(id: "q3", custom: "")])
    let expected = JSONValue.object(["sessionId": .string("s1"), "callId": .string("c7"), "answers": .array([.object(["id": .string("q1"), "selected": .array([.string("a"), .string("b")]), "custom": .string("note")]),.object(["id": .string("q2"), "selected": .array([.string("c")])]),.object(["id": .string("q3"), "selected": .array([])])])])
    #expect(payload == expected)
  }
  @Test("the question.answer frame is byte-stable on the wire") func answerFrameIsByteStable() throws {
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.questionAnswer, payload: Questions.answerRequest(sessionID: "s1", callID: "c7", answers: [QuestionAnswer(id: "q1", selected: ["a", "b"], custom: "note")]))
    #expect(text == #"{"id":1,"m":"question.answer","p":{"answers":[{"custom":"note","id":"q1","selected":["a","b"]}],"callId":"c7","sessionId":"s1"},"t":"req"}"#)
  }
  @Test("hello declares questions.v1") func helloDeclaresTheQuestionCapability() throws {
    #expect(ProtocolV1.questionCapability == "questions.v1")
    #expect(ProtocolV1.clientCapabilities.contains("questions.v1"))
    #expect(ProtocolV1.Method.questionAnswer == "question.answer")
    #expect(ProtocolV1.Topic.questionRequest == "question.request")
    #expect(ProtocolV1.Code.questionUnknown == "question-unknown")
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(#""cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
  }
  @Test("only question-unknown proves the question is settled elsewhere") func onlyQuestionUnknownIsTerminal() {
    #expect(Questions.isNoLongerAnswerable(BridgeRequestFailure.refused(BridgeFailure(code: "question-unknown", message: "not my call"))))
    #expect(!Questions.isNoLongerAnswerable(BridgeRequestFailure.refused(BridgeFailure(code: "invalid-args", message: "bad shape"))))
    #expect(!Questions.isNoLongerAnswerable(BridgeRequestFailure.refused(BridgeFailure(code: "some/future-code", message: "newer host"))))
    #expect(!Questions.isNoLongerAnswerable(BridgeRequestFailure.notConnected))
    #expect(!Questions.isNoLongerAnswerable(BridgeRequestFailure.timeout(method: "question.answer")))
    #expect(!Questions.isNoLongerAnswerable(BridgeRequestFailure.disconnected(method: "question.answer")))
    struct Unrelated: Error {}
    #expect(!Questions.isNoLongerAnswerable(Unrelated()))
  }
}
