import Foundation
import Testing
@testable import RemoteKit
private final class WatchClock {
  var now = Date(timeIntervalSince1970: 1_760_000_000)
  func advance(_ seconds: TimeInterval) { now = now.addingTimeInterval(seconds) }
}
@MainActor private final class ManualTurnWatchTicker: StreamTickScheduling {
  private(set) var delays: [TimeInterval] = []; private var fire: (@MainActor () -> Void)?
  var pending: Bool { fire != nil }
  func schedule(after seconds: TimeInterval, _ fire: @escaping @MainActor () -> Void) { delays.append(seconds); self.fire = fire }
  func cancel() { fire = nil }
  func tick() { let owed = fire; fire = nil; owed?() }
}
@Suite("TurnWatch verdicts, activity, copy & store") struct TurnWatchTests {
  private func facts(linkLive: Bool = true, turnOpen: Bool = true, realigning: Bool = false, phase: TurnWatch.Phase = .writing, silence: Duration = .seconds(0), acknowledged: Bool = false) -> TurnWatch.Facts {
    .init(linkLive: linkLive, turnOpen: turnOpen, realigning: realigning, phase: phase, silence: silence, acknowledged: acknowledged, interval: .seconds(720))
  }
  private func delta(_ kind: String, _ extra: [String: JSONValue] = [:]) -> JSONValue {
    var p: [String: JSONValue] = ["sessionId": .string("A"), "kind": .string(kind)]; for (k, v) in extra { p[k] = v }; return .object(p)
  }
  @Test func verdictsActivityAndCopy() {
    #expect((TurnWatch.silenceInterval, TurnWatch.tickInterval, TurnWatch.verdict(facts(silence: .milliseconds(719_999))), TurnWatch.verdict(facts(silence: .seconds(720)))) == (.seconds(720), .seconds(12), .quiet, .quiet))
    if case .stalled(let st) = TurnWatch.verdict(facts(silence: .milliseconds(720_001))) {
      #expect((st.phase, st.silence, st.interval) == (.writing, .milliseconds(720_001), .seconds(720)))
    } else { Issue.record("expected stalled") }
    #expect((TurnWatch.verdict(facts(linkLive: false, silence: .seconds(9_000))), TurnWatch.verdict(facts(turnOpen: false, silence: .seconds(9_000))), TurnWatch.verdict(facts(phase: .runningTool(name: "bash"), silence: .seconds(9_000))), TurnWatch.verdict(facts(phase: .waitingOnOperator, silence: .seconds(9_000))), TurnWatch.verdict(facts(realigning: true, silence: .seconds(9_000))), TurnWatch.verdict(facts(silence: .seconds(9_000), acknowledged: true))) == (.notApplicable(.linkDown), .notApplicable(.noTurn), .notApplicable(.runningTool), .notApplicable(.waitingOnOperator), .notApplicable(.realigning), .notApplicable(.acknowledged)))
    #expect((TurnWatch.verdict(facts(linkLive: false, phase: .runningTool(name: "bash"), silence: .seconds(9_000), acknowledged: true)), TurnWatch.verdict(facts(phase: .runningTool(name: "bash"), silence: .seconds(9_000), acknowledged: true))) == (.notApplicable(.linkDown), .notApplicable(.runningTool)))
    let start = Date(timeIntervalSince1970: 1_760_000_000); var a = TurnActivity(); a.openTurn(at: start)
    #expect((a.phase(), a.silence(at: start.addingTimeInterval(42))) == (.waitingForFirstOutput, .seconds(42)))
    a.acknowledge(); #expect(a.acknowledged); a.noteDelta(at: start.addingTimeInterval(10))
    #expect((a.phase(), a.silence(at: start.addingTimeInterval(15)), a.acknowledged) == (.writing, .seconds(5), false))
    a.noteToolCall(id: "c1", name: "bash"); a.noteToolCall(id: "c2", name: "read")
    #expect((a.openCalls.count, a.phase()) == (2, .runningTool(name: "read")))
    let wake = start.addingTimeInterval(600); a.restartClock(at: wake)
    #expect((a.silence(at: wake), a.phase()) == (.zero, .runningTool(name: "read")))
    a.noteToolResult(id: "c2"); #expect(a.phase() == .runningTool(name: "bash"))
    a.noteToolResult(id: "c1"); #expect(a.phase() == .writing)
    a.acknowledge(); a.closeTurn()
    #expect((a.openedAt == nil, a.openCalls.isEmpty, a.acknowledged, a.silence(at: start.addingTimeInterval(9_000))) == (true, true, false, .zero))
    let l1 = TurnWatchText.line(.init(phase: .waitingForFirstOutput, silence: .seconds(792), interval: .seconds(720)))
    let l2 = TurnWatchText.line(.init(phase: .writing, silence: .seconds(792), interval: .seconds(720)))
    #expect((l1.title, l2.title, l1.detail.contains("13:12"), l2.detail.contains("13:12"), l1.interrupt, l1.reconnect) == ("No answer yet", "The answer stopped", true, true, "Interrupt", "Reconnect"))
    #expect((l1.dismiss, TurnWatchText.clock(.seconds(301)), TurnWatchText.clock(.seconds(59)), TurnWatchText.clock(.seconds(3_600))) == ("Dismiss", "5:01", "0:59", "60:00"))
  }
  @MainActor @Test func storeWatchLifecycleAndSuppression() async {
    func mk(hostTurn: Bool = true) async -> (SessionStore, WatchClock, ManualTurnWatchTicker) {
      let c = WatchClock(), t = ManualTurnWatchTicker()
      let s = makeTestStore(credentialVault: InMemCredentials(), readTransport: EmptyBaseline(), promptTransport: FnPromptTransport { _ in .object(["accepted": .bool(true)]) }, now: { c.now }, turnWatchTicker: t)
      s.turnWatchInterval = .seconds(10)
      await s.adoptLink(.live(paired: true)); await s.open(sessionID: "A")
      if hostTurn { s.adoptRoster([makeSession("A", running: true)]) }
      return (s, c, t)
    }
    let (s1, c1, t1) = await mk()
    #expect(t1.pending); c1.advance(10); t1.tick(); #expect(s1.turnStall == nil)
    c1.advance(1); t1.tick()
    #expect((s1.turnStall?.phase, s1.turnStall?.silence, t1.pending) == (.waitingForFirstOutput, .seconds(11), true))
    deliver(s1, seq: 1, ProtocolV1.Topic.sessionDelta, delta("text", ["text": .string("go")]))
    #expect(s1.turnStall == nil); c1.advance(5); t1.tick(); #expect(s1.turnStall == nil)
    c1.advance(6); t1.tick(); #expect(s1.turnStall?.phase == .writing)
    s1.acknowledgeTurnSilence(); #expect(s1.turnStall == nil)
    c1.advance(600); t1.tick(); #expect(s1.turnStall == nil)
    deliver(s1, seq: 2, ProtocolV1.Topic.sessionDelta, delta("text", ["text": .string("more")]))
    c1.advance(11); t1.tick(); #expect(s1.turnStall != nil)
    await s1.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "cut"))
    #expect((s1.turnStall == nil, t1.pending) == (true, false))
    let (s2, c2, t2) = await mk(hostTurn: false)
    #expect((await s2.send("hi"), s2.turnRunning, t2.pending) == (true, true, true))
    c2.advance(11); t2.tick(); #expect(s2.turnStall?.phase == .waitingForFirstOutput)
    deliver(s2, seq: 1, ProtocolV1.Topic.sessionDelta, delta("turn-end", ["reason": .string("completed")]))
    #expect((s2.turnRunning, s2.turnStall == nil, t2.pending) == (false, true, false))
    let (s3, c3, t3) = await mk(hostTurn: false); _ = await s3.send("run")
    deliver(s3, seq: 1, ProtocolV1.Topic.sessionDelta, delta("tool-call", ["callId": .string("c1"), "name": .string("bash"), "argumentsDelta": .string("{}")]))
    c3.advance(411); t3.tick(); #expect(s3.turnStall == nil)
    deliver(s3, seq: 2, ProtocolV1.Topic.sessionDelta, delta("tool-result", ["callId": .string("c1"), "output": .string("ok")]))
    c3.advance(11); t3.tick(); #expect(s3.turnStall?.phase == .writing)
    let (s4, c4, t4) = await mk()
    deliver(s4, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    c4.advance(11); t4.tick(); #expect(s4.turnStall == nil)
  }
  /// A desktop-initiated turn whose first frame is a tool call must stay a running tool,
  /// not lose the call to a late openTurn reset.
  @MainActor @Test func externalToolCallOpensTheTurnAndKeepsTheCall() async {
    let c = WatchClock(), t = ManualTurnWatchTicker()
    let s = makeTestStore(credentialVault: InMemCredentials(), readTransport: EmptyBaseline(), promptTransport: FnPromptTransport { _ in .object(["accepted": .bool(true)]) }, now: { c.now }, turnWatchTicker: t)
    s.turnWatchInterval = .seconds(10)
    await s.adoptLink(.live(paired: true)); await s.open(sessionID: "A")
    #expect(!s.turnRunning)
    deliver(s, seq: 1, ProtocolV1.Topic.sessionDelta, delta("tool-call", ["callId": .string("c1"), "name": .string("bash"), "argumentsDelta": .string("{}")]))
    #expect((s.turnRunning, s.turnStall == nil, t.pending) == (true, true, true))
    c.advance(11); t.tick(); #expect(s.turnStall == nil)
    deliver(s, seq: 2, ProtocolV1.Topic.sessionDelta, delta("tool-result", ["callId": .string("c1"), "output": .string("ok")]))
    c.advance(11); t.tick(); #expect(s.turnStall?.phase == .writing)
  }
}
