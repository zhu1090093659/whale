import Foundation
import Testing
@testable import RemoteKit
@Suite("session activity count line") struct SessionActivityCountLineTests {
  private let started = Date(timeIntervalSince1970: 1_760_000_000), readAt = Date(timeIntervalSince1970: 1_760_000_120)
  private func attrs() -> SessionActivityAttributes { .init(sessionID: "sess-1", sessionName: "Fix the flaky test", workspaceShort: "whale", startedAt: started) }
  private func row(_ name: String, _ phase: SessionActivityState.Phase = .running) -> SessionActivityRow { .init(name: name, status: phase == .waitingForAnswer ? "Waiting for your answer" : "Running", phase: phase) }
  private func mk(_ phase: SessionActivityState.Phase = .running, runningCount: Int = 1, rows: [SessionActivityRow] = [], stale: Bool = false, countLine: @escaping SessionActivityCountLookup = SessionActivityCountLines.english) -> SessionActivityLockFacts {
    .init(attributes: attrs(), state: .init(phase: phase, statusLine: phase == .waitingForAnswer ? "Waiting for your answer" : "Running a command", questionHeader: nil, optionLabels: [], asOf: readAt, runningCount: runningCount, rows: rows), isStale: stale, countLine: countLine)
  }
  @Test func defaultAndInjectedLookupAndThresholds() throws {
    #expect((SessionActivityCountLines.english(.init(running: 3, waiting: 1)), SessionActivityCountLines.english(.init(running: 2, waiting: 0)), SessionActivityLockFacts.countLine(running: 3, waiting: 1), SessionActivityLockFacts.countLine(running: 2, waiting: 0), SessionActivityLockFacts.countLine(running: 1, waiting: 0)) == ("3 running · 1 waiting", "2 running", "3 running · 1 waiting", "2 running", ""))
    #expect(mk(runningCount: 3, rows: [row("a"), row("b", .waitingForAnswer)]).corner == .count(line: "3 running · 1 waiting", emphasised: true))
    #expect(mk(runningCount: 2, rows: [row("a"), row("b")]).corner == .count(line: "2 running", emphasised: false))
    let spelled: SessionActivityCountLookup = { "\($0.running)/\($0.waiting)" }
    #expect(mk(runningCount: 3, rows: [row("a"), row("b", .waitingForAnswer)], countLine: spelled).corner == .count(line: "3/1", emphasised: true))
    #expect(mk(.waitingForAnswer, runningCount: 2, rows: [row("a"), row("b")], countLine: spelled).corner == .count(line: "2/1", emphasised: true))
    #expect(mk(runningCount: 2, rows: [row("a"), row("b")], countLine: spelled).corner == .count(line: "2/0", emphasised: false))
    let consulted: SessionActivityCountLookup = { _ in "counted" }
    #expect((mk(runningCount: 1, rows: [row("a")], countLine: consulted).corner, mk(runningCount: 3, rows: [row("a"), row("b")], stale: true, countLine: consulted).corner) == (.timer(since: started), .asOf(readAt)))
    let widget = try remoteSource("Widgets/SessionActivityWidget.swift"), copy = try remoteSource("Widgets/WhaleCopy.swift")
    #expect((widget.components(separatedBy: "countLine: WhaleCopy.cornerLine").count - 1, copy.contains("static func cornerLine(_ counts: SessionActivityCounts) -> String"), copy.contains("cornerCount(running: counts.running, waiting: counts.waiting)")) == (2, true, true))
  }
}
