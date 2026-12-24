import Foundation
import Testing
@testable import RemoteKit
private func sq(_ id: String, text: String = "选哪个", header: String? = nil, options: [String] = ["甲", "乙"], multi: Bool = false) -> RemoteQuestion {
  RemoteQuestion(id: id, question: text, header: header, options: options.map { QuestionOption(label: $0) }, multiSelect: multi)
}
private func sReq(_ qs: [RemoteQuestion]) -> QuestionRequest { QuestionRequest(sessionID: "s1", callID: "c1", state: "open", questions: qs) }
@Suite("Shortcuts surfaces") struct ShortcutSurfaceTests {
  @Test func runningReadAndSentences() {
    let empty = ShortcutRunning.read([])
    #expect((empty.isEmpty, empty.sentence, ShortcutRunning.read([], waitingQuestions: -3).waitingQuestions) == (true, "现在没有会话在跑。", 0))
    let one = ShortcutRunning.read([makeSession("a", title: "Whale 修复", updated: 10, running: true)], names: [:])
    #expect((one.rows.map(\.name), one.sentence) == (["Whale 修复"], "现在有 1 个会话在跑：Whale 修复。"))
    let sub = ShortcutRunning.read([makeSession("parent", title: "父", updated: 5), makeSession("child", title: "子", updated: 20, running: true, parent: "parent"), makeSession("idle", title: "闲", updated: 99)])
    #expect((sub.rows.map(\.id), sub.sentence) == (["child", "parent"], "现在有 2 个会话在跑：子、父。"))
    let many = ShortcutRunning.read((1...5).map { makeSession("s\($0)", title: "会话 \($0)", updated: Double($0), running: true) })
    #expect((many.rows.count, many.sentence) == (5, "现在有 5 个会话在跑：会话 5、会话 4、会话 3 等。"))
    #expect((ShortcutRunning.read([makeSession("a", title: "甲", running: true)], waitingQuestions: 2).sentence, ShortcutRunning.read([], waitingQuestions: 1).sentence) == ("现在有 1 个会话在跑：甲。另有 2 个提问在等你回答。", "现在没有会话在跑。另有 1 个提问在等你回答。"))
  }
  @Test func linkGateFailuresAndLinks() throws {
    #expect((ShortcutFailure.obstacle(link: .live(paired: true)), ShortcutFailure.obstacle(link: .live(paired: false))) == (nil, .unpaired))
    for st in [LinkState.idle, .connecting, .retrying(attempt: 3, delaySeconds: 14.4, reason: "socket closed"), .failed("tls refused"), .closed] {
      if case .offline? = ShortcutFailure.obstacle(link: st) { #expect(ShortcutFailure.obstacle(link: st)!.sentence.contains("没连上宿主")) }
      else { Issue.record("\(st) must be offline") }
    }
    if case .offline(let r)? = ShortcutFailure.obstacle(link: .retrying(attempt: 3, delaySeconds: 14.4, reason: "x")) { #expect(r.contains("第 3 次")) } else { Issue.record("retry must be offline") }
    if case .offline(let f)? = ShortcutFailure.obstacle(link: .failed("tls refused")) { #expect(f.contains("tls refused")) } else { Issue.record("failed must be offline") }
    let fails: [ShortcutFailure] = [.unpaired, .locked, .offline(reason: "连接还没建立"), .unsupported(capability: "agents.v1"), .refused(report: "invalid-args"), .timedOut(action: "读名册"), .unknownSession(id: "s9"), .questionGone(key: "s1/c1"), .invalid(sentence: "要发的那句话是空的，什么都没发。"), .needsTheApp(sentence: "请在 App 里回答。")]
    #expect((fails.allSatisfy { !$0.sentence.isEmpty }, Set(fails.map(\.sentence)).count, ShortcutFailure.unpaired.sentence.contains("配对"), ShortcutFailure.locked.sentence.contains("解锁"), ShortcutFailure.unsupported(capability: "agents.v1").sentence.contains("agents.v1")) == (true, fails.count, true, true, true))
    let sURL = try #require(ShortcutLink.session("session-c25c7e46")), badLong = String(repeating: "x", count: DeepLink.maximumIdentifierLength + 1)
    #expect((sURL.absoluteString, try DeepLink.parse(sURL)) == ("whale://session/session-c25c7e46", .session(id: "session-c25c7e46")))
    for bad in ["two words", "a/b", "", badLong] { #expect(ShortcutLink.session(bad) == nil) }
    for bad in ["two words", "a/b", badLong] { #expect(ShortcutLink.running(focus: bad) == nil) }
    let aURL = try #require(ShortcutLink.answer(session: "s1", key: "s1/c1"))
    #expect((aURL.absoluteString == "whale://answer?session=s1&key=s1%2Fc1" || aURL.absoluteString == "whale://answer?session=s1&key=s1/c1", try DeepLink.parse(aURL), ShortcutLink.answer(session: "s1", key: "s2/c1"), ShortcutLink.answer(session: "s1", key: ""), ShortcutLink.answer(session: "", key: "s1/c1")) == (true, .answer(sessionID: "s1", key: "s1/c1"), nil, nil, nil))
    #expect((try DeepLink.parse(try #require(ShortcutLink.running(focus: "session-c25c7e46"))), try DeepLink.parse(try #require(ShortcutLink.running(focus: nil))), try DeepLink.parse(try #require(ShortcutLink.running(focus: "   ")))) == (.running(focus: "session-c25c7e46"), .running(focus: nil), .running(focus: nil)))
    #expect((try DeepLink.parse(try #require(ShortcutLink.liveActivity(sessionID: "sess-1", runningCount: 1))), try DeepLink.parse(try #require(ShortcutLink.liveActivity(sessionID: "sess-1", runningCount: 2))), ShortcutLink.liveActivity(sessionID: "sess-1", runningCount: 0), ShortcutLink.liveActivity(sessionID: "sess-1", runningCount: 3), ShortcutLink.liveActivity(sessionID: "two words", runningCount: 2)) == (.session(id: "sess-1"), .running(focus: "sess-1"), ShortcutLink.session("sess-1"), ShortcutLink.running(focus: "sess-1"), nil))
  }
  @Test func draftQuestionsApprovalsAndSnapshot() throws {
    let draft = try ShortcutDraft.plan(sessionID: "s1", text: "  你好  ", requestID: "r1").get()
    #expect((draft.text, draft.frame) == ("你好", SessionPromptRequest.payload(sessionID: "s1", text: "你好", requestID: "r1")))
    #expect((ShortcutDraft.plan(sessionID: "s1", text: "   \n ", requestID: "r1"), ShortcutDraft.plan(sessionID: "  ", text: "你好", requestID: "r1")) == (.failure(.invalid(sentence: "要发的那句话是空的，什么都没发。")), .failure(.invalid(sentence: "没有指定会话，什么都没发。"))))
    let single = sReq([sq("q1", options: ["甲", "乙"])]), multi = sReq([sq("q1", options: ["甲", "乙", "丙"], multi: true)])
    #expect((try ShortcutQuestion.answers(request: single, picked: "乙").get(), try ShortcutQuestion.answers(request: single, picked: ["乙"]).get(), try ShortcutQuestion.answers(request: multi, picked: ["丙", "甲"]).get(), try ShortcutQuestion.answers(request: multi, picked: ["甲", "甲"]).get()) == ([QuestionAnswer(id: "q1", selected: ["乙"])], [QuestionAnswer(id: "q1", selected: ["乙"])], [QuestionAnswer(id: "q1", selected: ["丙", "甲"])], [QuestionAnswer(id: "q1", selected: ["甲"])]))
    if case .failure(.needsTheApp(let s)) = ShortcutQuestion.answers(request: multi, picked: "甲") { #expect(s.contains("多选") && s.contains("App")) } else { Issue.record("multi single-tap must need app") }
    if case .failure(.invalid(let s)) = ShortcutQuestion.answers(request: multi, picked: []) { #expect(s.contains("一个选项都没选")) } else { Issue.record("empty pick invalid") }
    if case .failure(.invalid(let s)) = ShortcutQuestion.answers(request: single, picked: ["甲", "乙"]) { #expect(s.contains("单选") && s.contains("2")) } else { Issue.record("two picks invalid") }
    if case .failure(.invalid(let s)) = ShortcutQuestion.answers(request: multi, picked: ["甲", "丁"]) { #expect(s.contains("丁")) } else { Issue.record("unknown multi pick invalid") }
    if case .failure(.invalid(let s)) = ShortcutQuestion.answers(request: sReq([sq("q1", options: ["甲"])]), picked: "丙") { #expect(s.contains("丙")) } else { Issue.record("unknown pick invalid") }
    if case .failure(.needsTheApp(let s)) = ShortcutQuestion.answers(request: sReq([sq("q1"), sq("q2")]), picked: "甲") { #expect(s.contains("2 个问题")) } else { Issue.record("two questions need app") }
    if case .failure(.needsTheApp(let s)) = ShortcutQuestion.answers(request: sReq([sq("q1", options: [])]), picked: "甲") { #expect(s.contains("输入文字")) } else { Issue.record("free text needs app") }
    if case .failure(.needsTheApp(let s)) = ShortcutQuestion.answers(request: sReq([]), picked: "甲") { #expect(s.contains("App")) } else { Issue.record("empty needs app") }
    for p in [sReq([sq("q1"), sq("q2")]), sReq([sq("q1", options: [])])] {
      if case .failure(let o) = ShortcutQuestion.answers(request: p, picked: "甲"), case .failure(let m) = ShortcutQuestion.answers(request: p, picked: ["甲"]) {
        #expect((o, o) == (m, ShortcutQuestion.unpickable(p)))
      } else { Issue.record("must refuse") }
    }
    let long = String(repeating: "长", count: ShortcutQuestion.titleLimit + 10)
    let rows = ShortcutQuestion.choices(in: [sReq([sq("q1", text: "正文第一行\n第二行", header: "选择方案"), sq("q2", text: long)])], names: ["s1": "Whale 修复"], sessions: [makeSession("s1", title: "宿主标题")])
    #expect((rows.map(\.title), rows.map(\.sessionName), rows[0].key, rows[0].id) == (["选择方案", String(long.prefix(ShortcutQuestion.titleLimit)) + "…"], ["Whale 修复", "Whale 修复"], "s1/c1", "s1/c1/q1"))
    let emptyRows = ShortcutQuestion.choices(in: [sReq([sq("q1", text: "")])])
    #expect((emptyRows.map(\.title), emptyRows[0].sessionName, ShortcutQuestion.choices(in: [sReq([sq("q1", multi: true), sq("q2")])]).count) == (["一个提问"], nil, 2))
    #expect((ShortcutApproval.approve.wireValue, ShortcutApproval.reject.wireValue, ShortcutApproval.allCases.count, ShortcutApproval.from(wire: "allow"), ShortcutApproval.from(wire: ""), ShortcutApproval.from(wire: ProtocolV1.ApprovalDecision.rejected)) == (ProtocolV1.ApprovalDecision.allowedOnce, ProtocolV1.ApprovalDecision.rejected, 2, nil, nil, .reject))
    #expect((ShortcutApproval.approve.resolved(session: "Whale 修复"), ShortcutApproval.reject.resolved(session: nil), ShortcutApproval.reject.resolved(session: ""), ShortcutApproval.nothingWaiting.contains("没有等着你批")) == ("已为Whale 修复发出「批准」。", "已为这个会话发出「拒绝」。", "已为这个会话发出「拒绝」。", true))
    let mkSnap: ([SharedSnapshot.Session], [SharedSnapshot.PendingQuestion]) -> SharedSnapshot = { SharedSnapshot(writtenAt: 1_000, sessions: $0, questions: $1, connection: .init(state: .live)) }
    let sRow: (String, Bool, Double) -> SharedSnapshot.Session = { SharedSnapshot.Session(id: $0, name: $0, workspaceShort: nil, agentRunning: $1, updatedAt: $2) }
    #expect((ShortcutSnapshot.newestRunning(mkSnap([sRow("old", true, 10), sRow("new", true, 90), sRow("idle", false, 999)], []))?.id, ShortcutSnapshot.newestRunning(mkSnap([sRow("idle", false, 1)], []))) == ("new", nil))
    let qSnap = mkSnap([], [.init(key: "s2/c2", sessionID: "s2", header: "第二个", questionCount: 1), .init(key: "s1/c1", sessionID: "s1", header: "第一个", questionCount: 1)])
    let qFirst = try #require(ShortcutSnapshot.firstQuestion(qSnap))
    #expect((qFirst.key, ShortcutLink.answer(session: qFirst.sessionID, key: qFirst.key) != nil, ShortcutSnapshot.firstQuestion(mkSnap([], [])) == nil) == ("s2/c2", true, true))
  }
}
