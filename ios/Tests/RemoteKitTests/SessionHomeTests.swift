import Foundation
import Testing
@testable import RemoteKit
@Suite("which Mac holds a session") struct SessionHomeTests {
  private final class Scripted: @unchecked Sendable {
    private let tape: Tape
    private let answers: [String: @Sendable () async -> SessionHome.Answer]
    init(_ tape: Tape, _ answers: [String: @Sendable () async -> SessionHome.Answer]) {
      self.tape = tape
      self.answers = answers
    }
    func answer(_ hostID: String) async -> SessionHome.Answer {
      var answer = SessionHome.Answer.unreachable
      if let scripted = answers[hostID] { answer = await scripted() }
      tape.record(hostID)
      return answer
    }
    var probe: @Sendable (String) async -> SessionHome.Answer {
      { hostID in await self.answer(hostID) }
    }
  }
  private final class Tape: @unchecked Sendable {
    private let lock = NSLock()
    private var ids: [String] = []
    func record(_ hostID: String) { lock.withLock { ids.append(hostID) } }
    var answered: [String] { lock.withLock { ids } }
    func waitForAnswer(from hostID: String, within budget: Duration = .seconds(5)) async {
      let deadline = ContinuousClock.now + budget
      while ContinuousClock.now < deadline {
        if lock.withLock({ ids.contains(hostID) }) { return }
        do { try await Task.sleep(for: .milliseconds(2)) } catch { return }
      }
    }
  }
  @Test("no other host is nowhere, and nobody is dialled") func noOtherHostsAsksNobody() async {
    let tape = Tape()
    let script = Scripted(tape, [:])
    let verdict = await SessionHome.resolve(in: [], probe: script.probe)
    #expect(verdict == .nowhere)
    #expect(tape.answered.isEmpty)
  }
  @Test("the host that holds the session is the answer, named by id") func oneHostHoldingItNamesItself() async {
    let others = ["mac-mini", "mac-studio"]
    let tape = Tape()
    let script = Scripted(tape, ["mac-mini": { .absent }, "mac-studio": { .holds }])
    let verdict = await SessionHome.resolve(in: others, probe: script.probe)
    #expect(verdict == .there(hostID: "mac-studio"))
    #expect(tape.answered.allSatisfy(others.contains))
  }
  @Test("every host answering absent is nowhere") func everyHostAbsentIsNowhere() async {
    let others = ["mac-mini", "mac-studio", "mac-book"]
    let script = Scripted(Tape(), ["mac-mini": { .absent }, "mac-studio": { .absent }, "mac-book": { .absent }])
    let verdict = await SessionHome.resolve(in: others, probe: script.probe)
    #expect(verdict == .nowhere)
  }
  @Test("one absent host beside one silent host is unknown, not nowhere") func silenceBesideAnAbsentHostIsNamed() async {
    let script = Scripted(Tape(), ["mac-mini": { .absent }, "mac-studio": { .unreachable }])
    let verdict = await SessionHome.resolve(in: ["mac-mini", "mac-studio"], probe: script.probe)
    #expect(verdict == .unknown(unreachable: ["mac-studio"]))
  }
  @Test("a host that holds the session beats a host that never answered") func holdingBeatsSilence() async {
    let script = Scripted(Tape(), [
      "mac-mini": { .unreachable },
      "mac-studio": {
        try? await Task.sleep(for: .milliseconds(150))
        return .holds
      },
    ])
    let verdict = await SessionHome.resolve(in: ["mac-mini", "mac-studio"], probe: script.probe)
    #expect(verdict == .there(hostID: "mac-studio"))
  }
  @Test("the silent hosts are named in candidate order, not the order they answered") func silentHostsKeepCandidateOrder() async {
    let others = ["mac-mini", "mac-studio"]
    let tape = Tape()
    let script = Scripted(tape, [
      "mac-mini": {
        await tape.waitForAnswer(from: "mac-studio")
        return .unreachable
      },
      "mac-studio": { .unreachable },
    ])
    let verdict = await SessionHome.resolve(in: others, probe: script.probe)
    #expect(tape.answered == ["mac-studio", "mac-mini"])
    #expect(verdict == .unknown(unreachable: ["mac-mini", "mac-studio"]))
  }
  @Test("the round ends with the first holder, not with the last answer") func holdingEndsTheWait() async {
    let script = Scripted(Tape(), [
      "mac-mini": { .holds },
      "mac-studio": {
        try? await Task.sleep(for: .seconds(5))
        return .absent
      },
    ])
    let clock = ContinuousClock()
    let start = clock.now
    let verdict = await SessionHome.resolve(in: ["mac-mini", "mac-studio"], probe: script.probe)
    let waited = clock.now - start
    #expect(verdict == .there(hostID: "mac-mini"))
    #expect(waited < .seconds(2), "waited for a host that could not change the answer: \(waited)")
  }
  @Test("every candidate is asked exactly once and nobody else is") func everyCandidateIsAskedOnce() async {
    let others = ["mac-mini", "mac-studio", "mac-book"]
    let tape = Tape()
    let script = Scripted(tape, ["mac-mini": { .absent }, "mac-studio": { .absent }, "mac-book": { .absent }])
    _ = await SessionHome.resolve(in: others, probe: script.probe)
    #expect(tape.answered.sorted() == others.sorted())
  }
}
