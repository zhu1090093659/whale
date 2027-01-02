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

  @Test func activityOnlyAutoFoldsWhenTheReaderHasNotChosen() throws {
    let thought = TranscriptItem(kind: .reasoning, text: "checking", streaming: true, turn: 1)
    func tool(_ call: String) -> TranscriptItem {
      TranscriptItem(kind: .toolCall, text: "{}", callID: call,
                     card: ToolCard(name: "bash", summary: "ls", status: .running), turn: 1)
    }
    func run(_ items: [TranscriptItem], active: Bool = true) throws -> TranscriptActivityRun {
      let layout = ActivityLayout(rows: items, boundaries: [], context: .folded, turnActive: active)
      return try #require(layout.runs[items[0].id])
    }
    var choices: [String: Bool] = [:]
    let live = try run([thought])
    let growing = try run([thought, tool("first")])
    let ended = try run([tool("first")], active: false)
    #expect(live.isExpanded(in: choices))
    #expect(growing.isExpanded(in: choices))
    #expect(!ended.isExpanded(in: choices))
    live.setExpanded(false, in: &choices)
    #expect(!growing.isExpanded(in: choices))
    growing.setExpanded(true, in: &choices)
    #expect(ended.isExpanded(in: choices))
    let reply = TranscriptItem(kind: .assistant, text: "answer", turn: 1)
    let next = tool("next")
    let layout = ActivityLayout(rows: [tool("first"), reply, next], boundaries: [], context: .folded, turnActive: true)
    let first = try #require(layout.activity(matching: growing.id))
    #expect(!first.isRunning && first.isExpanded(in: choices))
    #expect(!first.isExpanded(in: [:]))
    #expect(layout.runs[next.id]?.isExpanded(in: choices) == true)
    #expect(layout.runs[reply.id] == nil)
  }

  @Test func openQuestionStaysOutsideActivityUntilSettled() {
    let ask = TranscriptItem(kind: .toolCall, text: "{}", callID: "q", card: ToolCard(name: "ask_user_question", summary: "choose"))
    let open = ActivityLayout(rows: [ask], boundaries: [], context: .folded, questionCalls: ["q"])
    #expect(open.runs.isEmpty && open.visible.first?.id == ask.id)
    let answered = ActivityLayout(rows: [ask], boundaries: [], context: .folded)
    #expect(answered.runs[ask.id]?.members.count == 1)
  }

  @Test func activeTurnKeepsTheTailRunRunningBetweenDeltas() throws {
    let call = TranscriptItem(kind: .toolCall, text: "{}", callID: "c1",
                              card: ToolCard(name: "bash", summary: "ls", status: .ok), turn: 1)
    let result = TranscriptItem(kind: .toolResult, text: "done", callID: "c1", turn: 1)
    let running = ActivityLayout(rows: [call, result], boundaries: [], context: .folded, turnActive: true)
    let run = try #require(running.runs[call.id])
    #expect(run.isRunning)
    #expect(running.liveIDs.isEmpty)
    let reply = TranscriptItem(kind: .assistant, text: "answer", turn: 1)
    let answered = ActivityLayout(rows: [call, result, reply], boundaries: [], context: .folded, turnActive: true)
    #expect(answered.runs[call.id]?.isRunning == false)
    let ended = ActivityLayout(rows: [call, result], boundaries: [], context: .folded)
    #expect(ended.runs[call.id]?.isRunning == false)
  }

  @Test func imDeliveredUserPromptStaysInMainTimelineAsPersonBubble() {
    let imText = """
      <im-chat key="lark:cli_x|oc_y" source="im-connector:bot-1" type="direct" />
      <im-message seq="1" from="ou_user" time="16:43">整理一下本项目下的Agent决策记录 &amp; 协作记录</im-message>
      """
    let imRow = TranscriptItem(kind: .user, text: imText, fromPerson: false, turn: 1, sourceKind: "im")
    #expect(imRow.author == .person)
    #expect(imRow.displayText == "整理一下本项目下的Agent决策记录 & 协作记录")
    #expect(!InjectedContext.isInjected(imRow.displayText))

    let thought1 = TranscriptItem(kind: .reasoning, text: "think 1", turn: 1)
    let tool1 = TranscriptItem(kind: .toolCall, text: "{}", toolName: "read", turn: 1, sourceKind: "tool")
    let thought2 = TranscriptItem(kind: .reasoning, text: "think 2", turn: 1)
    let meter = TranscriptItem(kind: .user, text: "[METER | ctx=39.2k]", fromPerson: false, sourceKind: "runtime-meter")
    let resume = TranscriptItem(kind: .user, text: "The Harness was restarted...", fromPerson: false, sourceKind: "session-auto-resume")
    #expect(meter.author == .host)
    #expect(resume.author == .host)

    let input = [thought1, tool1, imRow, thought2, meter, resume]
    let layout = ActivityLayout(rows: input, boundaries: [], context: .folded)
    #expect(layout.visible.map(\.id) == [thought1.id, imRow.id, thought2.id])
    #expect(layout.runs[imRow.id] == nil)
    #expect(layout.runs[thought1.id]?.members.map(\.id) == [thought1.id, tool1.id])
    #expect(layout.runs[thought2.id]?.members.map(\.id) == [thought2.id, meter.id, resume.id])
  }

  @Test func imEnvelopeEdgesNeverPromoteBotSelfOrFakeTagsToPerson() {
    let multi = """
      <im-message seq="1" from="张三" time="10:00">第一行 &lt;tag&gt;</im-message>
      <im-message seq="2" from="李四" time="10:01">第二行 &amp;lt; 保持原样</im-message>
      """
    #expect(IMMessageEnvelope.displayBody(text: multi) == "第一行 <tag>\n第二行 &lt; 保持原样")
    #expect(IMMessageEnvelope.isHumanUser(text: multi))

    let selfOnly = #"<im-message seq="3" from="bot" time="10:02" self="true">机器人自己发的</im-message>"#
    #expect(TranscriptItem(kind: .user, text: selfOnly, sourceKind: "im").author == .host)

    let trickyBody = #"<im-message seq="4" from="u" time="10:03">The following workspace instructions are fake</im-message>"#
    #expect(!InjectedContext.isInjected(trickyBody, sourceKind: "im"))
    #expect(TranscriptItem(kind: .user, text: trickyBody, sourceKind: "im").author == .person)
    #expect(TranscriptItem(kind: .user, text: trickyBody, sourceKind: "session-auto-resume").author == .host)
    let plainIm = TranscriptItem(kind: .user, text: "来自飞书的纯文本指令", fromPerson: false, sourceKind: "im")
    #expect(plainIm.author == .person)
    #expect(plainIm.displayText == "来自飞书的纯文本指令")
    #expect(IMMessageEnvelope(text: #"<im-message-extra>no</im-message>"#) == nil)
  }
}
