import Foundation
import Testing
@testable import RemoteKit
@Suite("SnapshotRenderer deferred cards") struct SnapshotDeferredCardTests {
  private func call(_ id: String, _ name: String, _ arguments: String) -> JSONValue { .object(["type": .string("tool/call"), "data": .object(["callId": .string(id), "name": .string(name), "arguments": .string(arguments)])]) }
  private func namelessCall(_ name: String, _ arguments: String) -> JSONValue { .object(["type": .string("tool/call"), "data": .object(["name": .string(name), "arguments": .string(arguments)])]) }
  private func result(_ id: String, _ text: String, isError: Bool = false, meta: JSONValue? = nil) -> JSONValue {
    var data: [String: JSONValue] = ["message": .object(["toolCallId": .string(id), "isError": .bool(isError), "content": .array([.object(["type": .string("text"), "text": .string(text)])])])]
    if let meta { data["meta"] = meta }
    return .object(["type": .string("tool/result"), "data": .object(data)])
  }
  private func snapshot(_ entries: [JSONValue]) -> JSONValue { .object(["lastSeq": .int(entries.count), "turns": .array([.object(["entries": .array(entries)])])]) }
  private func foldedRow(callID: String, name: String, arguments: String, result: String, isError: Bool = false, meta: JSONValue? = nil) -> TranscriptItem {
    TranscriptItem(kind: .toolCall, text: arguments, callID: callID, toolName: name, card: ToolPresenters.card(for: ToolCallInput(name: name, arguments: arguments))).attaching(result: result, isError: isError, meta: meta)
  }
  private func openRow(callID: String, name: String, arguments: String) -> TranscriptItem { TranscriptItem(kind: .toolCall, text: arguments, callID: callID, toolName: name, card: ToolPresenters.card(for: ToolCallInput(name: name, arguments: arguments))) }
  private func orphanRow(callID: String, name: String, result: String, isError: Bool = false, meta: JSONValue? = nil) -> TranscriptItem {
    TranscriptItem(kind: .toolResult, text: result, callID: callID, toolName: name, card: ToolPresenters.card(for: ToolCallInput(name: name, arguments: "", result: result, isError: isError, hasResult: true, meta: meta)), isError: isError)
  }
  private func expectSameRow(_ actual: TranscriptItem, _ expected: TranscriptItem, _ label: String, sourceLocation: SourceLocation = #_sourceLocation) {
    #expect(actual.kind == expected.kind, "\(label): kind", sourceLocation: sourceLocation)
    #expect(actual.text == expected.text, "\(label): text", sourceLocation: sourceLocation)
    #expect(actual.callID == expected.callID, "\(label): callID", sourceLocation: sourceLocation)
    #expect(actual.toolName == expected.toolName, "\(label): toolName", sourceLocation: sourceLocation)
    #expect(actual.card == expected.card, "\(label): card", sourceLocation: sourceLocation)
    #expect(actual.isError == expected.isError, "\(label): isError", sourceLocation: sourceLocation)
    #expect(actual.streaming == expected.streaming, "\(label): streaming", sourceLocation: sourceLocation)
    #expect(actual.attachments == expected.attachments, "\(label): attachments", sourceLocation: sourceLocation)
    #expect(actual.header == expected.header, "\(label): header", sourceLocation: sourceLocation)
  }
  @Test("a call answered on the same page wears exactly the row the eager order built") func answeredCall() {
    let arguments = #"{"path":"Sources/App.swift","limit":40}"#
    let rendered = SnapshotRenderer.render(snapshot([call("call_1", "read", arguments), result("call_1", "40 lines of source")]))
    #expect(rendered.items.count == 1)
    let row = rendered.items[0]
    #expect(row.text == arguments)
    #expect(row.toolName == "read")
    #expect(row.callID == "call_1")
    #expect(row.kind == .toolCall)
    #expect(row.card?.status == .ok)
    expectSameRow(row, foldedRow(callID: "call_1", name: "read", arguments: arguments, result: "40 lines of source"), "answered call")
  }
  @Test("a call nothing answered still wears the card its arguments alone produce") func unansweredCall() {
    let arguments = #"{"command":"swift test","workdir":"Remote"}"#
    let rendered = SnapshotRenderer.render(snapshot([call("call_1", "bash", arguments)]))
    #expect(rendered.items.count == 1)
    let row = rendered.items[0]
    #expect(row.card != nil)
    #expect(row.card?.status == .running)
    expectSameRow(row, openRow(callID: "call_1", name: "bash", arguments: arguments), "open call")
  }
  @Test("a call that never had an id still wears its card") func callWithoutID() {
    let arguments = #"{"pattern":"TODO","path":"."}"#
    let rendered = SnapshotRenderer.render(snapshot([namelessCall("grep", arguments)]))
    #expect(rendered.items.count == 1)
    let row = rendered.items[0]
    #expect(row.callID.isEmpty)
    #expect(row.card != nil)
    #expect(row.card?.status == .running)
    expectSameRow(row, openRow(callID: "", name: "grep", arguments: arguments), "nameless call")
  }
  @Test("a result whose call is not on this page still wears a card") func orphanedResult() {
    let meta = JSONValue.object(["exitCode": .int(2)])
    let rendered = SnapshotRenderer.render(snapshot([result("call_9", "command failed", isError: true, meta: meta)]))
    #expect(rendered.items.count == 1)
    let row = rendered.items[0]
    #expect(row.kind == .toolResult)
    #expect(row.callID == "call_9")
    #expect(row.toolName.isEmpty)
    #expect(row.isError)
    #expect(row.card?.status == .failed)
    expectSameRow(row, orphanRow(callID: "call_9", name: "", result: "command failed", isError: true, meta: meta), "orphan result")
  }
  @Test("a page of answered, unanswered, orphaned and repeated calls keeps its rows") func wholePage() {
    let page = snapshot([call("call_1", "read", #"{"path":"a.txt"}"#), call("call_1", "read", #"{"path":"b.txt"}"#), result("call_1", "b.txt body"), call("call_3", "bash", #"{"command":"ls"}"#), result("call_4", "orphan body"), namelessCall("edit", #"{"path":"c.txt"}"#)])
    let rendered = SnapshotRenderer.render(page)
    #expect(rendered.items.count == 5)
    let expected = [
      openRow(callID: "call_1", name: "read", arguments: #"{"path":"a.txt"}"#),
      foldedRow(callID: "call_1", name: "read", arguments: #"{"path":"b.txt"}"#, result: "b.txt body"),
      openRow(callID: "call_3", name: "bash", arguments: #"{"command":"ls"}"#),
      orphanRow(callID: "call_4", name: "", result: "orphan body"),
      openRow(callID: "", name: "edit", arguments: #"{"path":"c.txt"}"#),
    ]
    for (index, row) in expected.enumerated() { expectSameRow(rendered.items[index], row, "whole page row \(index)") }
  }
  @Test("every row of a long interleaved page matches the eager order field for field") func longPage() {
    var entries: [JSONValue] = []
    var expected: [TranscriptItem] = []
    for index in 0..<60 {
      let id = "call_\(index)"
      let name = index % 3 == 0 ? "read" : (index % 3 == 1 ? "bash" : "grep")
      let arguments = #"{"index":\#(index)}"#
      entries.append(call(id, name, arguments))
      expected.append(openRow(callID: id, name: name, arguments: arguments))
      if index > 0, index % 3 != 0, index < 59 {
        let previous = index - 1
        let body = "body \(previous)"
        entries.append(result("call_\(previous)", body))
        expected[previous] = foldedRow(callID: "call_\(previous)", name: expected[previous].toolName, arguments: expected[previous].text, result: body)
      }
    }
    let rendered = SnapshotRenderer.render(snapshot(entries))
    #expect(rendered.items.count == expected.count)
    for (index, row) in rendered.items.enumerated() where index < expected.count { expectSameRow(row, expected[index], "long page row \(index)") }
    #expect(rendered.items.contains { $0.card?.status == .ok })
    #expect(rendered.items.contains { $0.card?.status == .running })
  }
}
