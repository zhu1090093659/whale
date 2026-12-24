import Foundation
import Testing
@testable import RemoteKit
@Suite("Transcript streaming rules") struct TranscriptStreamingTests {
  @Test("a thought stops arriving the moment the answer starts") func thoughtSettlesWhenTheAnswerStarts() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .reasoning, text: "weighing ")
    rows.appendStreaming(kind: .reasoning, text: "the two files")
    #expect(rows.count == 1)
    #expect(rows[0].streaming)
    rows.appendStreaming(kind: .assistant, text: "reading both")
    #expect(rows.map(\.kind) == [.reasoning, .assistant])
    #expect(rows[0].streaming == false)
    #expect(rows[1].streaming)
    #expect(rows[0].text == "weighing the two files")
  }
  @Test("a tool call ends the thought before it") func toolCallEndsTheThought() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .reasoning, text: "I should read that file")
    rows.applyToolCallDelta(callID: "call_1", name: "read", argumentsDelta: #"{"file_path":"/tmp/a.txt"}"#)
    #expect(rows.count == 2)
    #expect(rows[0].streaming == false)
    #expect(rows[1].kind == .toolCall)
    #expect(rows[1].card?.status == .running)
  }
  @Test("increments of one block never end it, and a new thought opens a new block") func incrementsStayInTheirBlock() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .reasoning, text: "first thought")
    rows.appendStreaming(kind: .reasoning, text: " and more")
    #expect(rows.count == 1)
    #expect(rows[0].text == "first thought and more")
    rows.applyToolCallDelta(callID: "call_1", name: "read", argumentsDelta: "{}")
    rows.applyToolResultDelta(callID: "call_1", output: "body", isError: false, meta: nil)
    rows.appendStreaming(kind: .reasoning, text: "now I know")
    #expect(rows.map(\.kind) == [.reasoning, .toolCall, .reasoning])
    #expect(rows[2].streaming)
    #expect(rows[0].streaming == false)
  }
  @Test("a result folds into its call, and the pair stops arriving") func resultFoldsIntoItsCall() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .reasoning, text: "reading")
    rows.applyToolCallDelta(callID: "call_1", name: "read", argumentsDelta: #"{"file_"#)
    rows.applyToolCallDelta(callID: "call_1", name: "read", argumentsDelta: #"path":"/tmp/a.txt"}"#)
    #expect(rows.count == 2)
    #expect(rows[1].card?.summary == "/tmp/a.txt")
    rows.applyToolResultDelta(callID: "call_1", output: "<path>/tmp/a.txt</path>\n<type>file</type>\n<content>\nbody\n</content>", isError: false, meta: nil)
    #expect(rows.count == 2)
    #expect(rows[1].streaming == false)
    #expect(rows[1].card?.blocks == [.code(CodeBlock(language: nil, text: "body"))])
  }
  @Test("a result whose call is not in the page opens its own row") func orphanResultOpensItsOwnRow() {
    var rows: [TranscriptItem] = []
    rows.applyToolResultDelta(callID: "call_9", output: "body", isError: true, meta: nil)
    #expect(rows.count == 1)
    #expect(rows[0].kind == .toolResult)
    #expect(rows[0].callID == "call_9")
    #expect(rows[0].isError)
    #expect(rows[0].card != nil)
  }
  @Test("a prompt sent from elsewhere lands as its own row and ends what was arriving") func userMessageLands() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .assistant, text: "working")
    rows.appendUserMessage(text: "now do the other thing")
    #expect(rows.map(\.kind) == [.assistant, .user])
    #expect(rows[0].streaming == false)
    #expect(rows[1].text == "now do the other thing")
    rows.appendUserMessage(text: "")
    #expect(rows.count == 2)
  }
  @Test("the end of a turn settles whatever is left") func turnEndSettlesEverything() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .reasoning, text: "thought")
    rows.appendStreaming(kind: .assistant, text: "answer")
    #expect(rows[1].streaming)
    rows.settleStreamingRows()
    #expect(rows.allSatisfy { !$0.streaming })
  }
  @Test("streaming tool deltas tolerate braces inside strings, late names, and trailing whitespace") func streamingToolDeltasHandleBracesAndLateNames() {
    var rows: [TranscriptItem] = []
    rows.applyToolCallDelta(callID: "call_str", name: "", argumentsDelta: #"{"command":"echo {}"#)
    #expect(rows.count == 1)
    #expect(rows[0].toolName.isEmpty)
    #expect(rows[0].card?.summary == "")
    rows.applyToolCallDelta(callID: "call_str", name: "bash", argumentsDelta: #" && pwd""#)
    #expect(rows[0].toolName == "bash")
    #expect(rows[0].card?.name == "bash")
    #expect(rows[0].card?.summary == "")
    rows.applyToolCallDelta(callID: "call_str", name: "bash", argumentsDelta: "}\n")
    #expect(rows[0].card?.summary == "echo {} && pwd")
    #expect(rows[0].card?.blocks == [.code(CodeBlock(language: "bash", text: "echo {} && pwd"))])
  }
  @Test("ToolCallInput detects arguments mutation even when predecoded") func toolCallInputRespectsMutation() {
    var input = ToolCallInput(name: "bash", arguments: #"{"command":"ls"}"#, predecodedArgs: .object(["command": .string("ls")]))
    #expect(input.args?.string("command") == "ls")
    input.arguments = #"{"command":"pwd"}"#
    #expect(input.args?.string("command") == "pwd")
  }
}
