import Foundation
import Testing
@testable import RemoteKit

@Suite("Session work") struct SessionWorkTests {
  private var rows: [TranscriptItem] {
    let payload = JSONValue.parse(#"""
    {"turns":[{"entries":[
      {"seq":1,"type":"tool/call","data":{"name":"todo_write","callId":"c:1","arguments":"{\"todos\":[{\"content\":\"check\",\"status\":\"completed\"},{\"content\":\"ship\",\"status\":\"in_progress\"}]}"}},
      {"seq":2,"type":"tool/result","data":{"message":{"toolCallId":"c:1","isError":false,"content":[]}}},
      {"seq":3,"type":"tool/call","data":{"name":"read","callId":"c:2","arguments":"{\"file_path\":\"src/Page.kt\"}"}},
      {"seq":4,"type":"tool/result","data":{"message":{"toolCallId":"c:2","isError":false,"content":[]}}},
      {"seq":5,"type":"tool/call","data":{"name":"apply_patch","callId":"c:3","arguments":"{}"}},
      {"seq":6,"type":"tool/result","data":{"message":{"toolCallId":"c:3","isError":false,"content":[]},"meta":{"diffs":[{"path":"C:\\project\\src\\Page.kt","oldText":"old\nkeep","newText":"new\nkeep"},{"path":"C:/project/src/Page.kt","oldText":"keep","newText":"keep\nlast"}]}}}
    ]}]}
    """#)
    return SnapshotRenderer.render(payload ?? .null).items
  }

  @Test func replayAndCacheAgree() throws {
    let cached = try #require(TranscriptBinaryCodec.decode(Data(TranscriptBinaryCodec.encode(rows))))
    let work = SessionWork(rows: cached, root: "C:/project")
    #expect(work.steps.map(\.status) == ["completed", "in_progress"])
    #expect(cached[1].card?.filePath == "src/Page.kt")
    #expect(work.files.map(\.path) == ["C:/project/src/Page.kt"])
    #expect(work.files.first?.matches("SRC/page") == true)
    #expect(work.files.first?.matches("Page.kt.bak") == false)
    let edits = try #require(work.changes.first)
    let diff = ReviewDiff(path: edits.key, hunks: edits.value)
    #expect(diff.added == 2 && diff.removed == 1 && diff.parts.count == 2)
    #expect(ToolKind(toolName: "win_bash") == .command)
  }

  @Test func planReplacementAndFailedWrites() throws {
    var empty = try #require(rows.first)
    empty.text = #"{"todos":[]}"#
    empty.isError = true
    #expect(SessionWork(rows: rows + [empty], root: nil).steps.count == 2)
    empty.isError = false
    #expect(SessionWork(rows: rows + [empty], root: nil).steps.isEmpty)
    let next = TranscriptItem(kind: .user, text: "next", fromPerson: true)
    #expect(SessionWork(rows: rows + [next], root: nil).steps.isEmpty)
    var failed = try #require(rows.last)
    failed.isError = true
    #expect(SessionWork(rows: [failed], root: nil).files.isEmpty)
  }

  @Test func activityRespectsBoundariesAndAnchors() throws {
    let input = rows
    let first = try #require(input.first)
    let last = try #require(input.last)
    let layout = ActivityLayout(rows: input, boundaries: [], context: .folded)
    #expect(layout.visible.map(\.id) == [first.id])
    #expect(layout.runs[first.id]?.members.count == 3)
    #expect(layout.anchors[last.id] == first.id)
    let split = ActivityLayout(rows: input, boundaries: [input[1].id], context: .folded)
    #expect(split.visible.count == 3)
    #expect(split.runs.count == 2 && split.runs[input[1].id] == nil)
    #expect(split.runs[first.id]?.members.count == 1)
  }

  @Test func singleStepsAreFoldedButAssistantMessagesNeverAre() throws {
    let thought = TranscriptItem(kind: .reasoning, text: "think", turn: 1)
    let progress = TranscriptItem(kind: .assistant, text: "checking", turn: 1)
    let call = TranscriptItem(kind: .toolCall, text: "{}", callID: "c1", card: ToolCard(name: "bash", summary: "ls", status: .running), turn: 1)
    let reply = TranscriptItem(kind: .assistant, text: "answer", turn: 1)
    let prompt = TranscriptItem(kind: .user, text: "next", fromPerson: true)
    let next = TranscriptItem(kind: .reasoning, text: "more", streaming: true, turn: 2)
    let single = ActivityLayout(rows: [thought], boundaries: [], context: .folded)
    let key = try #require(single.runs[thought.id]?.id)
    let layout = ActivityLayout(rows: [thought, progress, call, reply, prompt, next], boundaries: [], context: .folded, turnActive: true)
    #expect(layout.visible.map { $0.id } == [thought.id, progress.id, call.id, reply.id, prompt.id, next.id])
    #expect(layout.activity(matching: key)?.members.map { $0.id } == [thought.id])
    #expect(layout.runs[call.id]?.members.map { $0.id } == [call.id])
    #expect(layout.anchors[progress.id] == nil && layout.anchors[reply.id] == nil)
    #expect(layout.runs[thought.id]?.isRunning == false)
    #expect(layout.runs[next.id]?.isRunning == true)
    let ready = ActivityLayout(rows: [call], boundaries: [], context: .folded, turnActive: true)
    #expect(ready.runs[call.id]?.isRunning == true)
    let ended = ActivityLayout(rows: [call, next], boundaries: [], context: .folded)
    #expect(ended.runs.count == 2)
    #expect(ended.liveIDs.isEmpty && ended.visible.allSatisfy { !$0.streaming })
    #expect(ended.visible.first?.card?.status == .running)
    #expect(next.streaming)
  }

  @Test func openQuestionStaysOutsideActivityUntilSettled() {
    let ask = TranscriptItem(kind: .toolCall, text: "{}", callID: "q", card: ToolCard(name: "ask_user_question", summary: "choose"))
    let open = ActivityLayout(rows: [ask], boundaries: [], context: .folded, questionCalls: ["q"])
    #expect(open.runs.isEmpty && open.visible.first?.id == ask.id)
    let answered = ActivityLayout(rows: [ask], boundaries: [], context: .folded)
    #expect(answered.runs[ask.id]?.members.count == 1)
  }
}
