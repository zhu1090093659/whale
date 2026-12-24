import Foundation
import Testing
@testable import RemoteKit
@Suite("Action safety: tiers and the stop read-back") struct ActionSafetyTests {
  @Test func everyActionIsClassified() {
    for action in ShortcutAction.allCases { #expect(ShortcutTiers.table[action] != nil, "\(action) has no tier") }
    #expect(ShortcutTiers.table.count == ShortcutAction.allCases.count)
    #expect(ShortcutTiers.tier(of: .running) == .readOnly)
    #expect(ShortcutTiers.tier(of: .openSession) == .readOnly)
    for write in [ShortcutAction.sendMessage, .stopSession, .createSession, .answerQuestion, .resolveApproval] { #expect(ShortcutTiers.tier(of: write) == .write) }
  }
  private final class Reads: @unchecked Sendable {
    var answers: [Bool?]
    var interrupts = 0
    init(_ answers: [Bool?]) { self.answers = answers }
    func next() -> Bool? { answers.isEmpty ? nil : answers.removeFirst() }
  }
  private func run(_ reads: Reads, interrupt: @escaping @Sendable () async throws -> Void = {}) async -> ActionReceipt {
    await StopVerifier().stop(interrupt: { reads.interrupts += 1; try await interrupt() }, readRunning: { reads.next() }, sleep: { _ in })
  }
  @Test func readBackStillRunningMustNotReportSuccess() async {
    let reads = Reads([true, true])
    let receipt = await run(reads)
    #expect(receipt == .unknown(.stillRunning))
    #expect(!receipt.isCompleted)
    #expect(receipt.stopSentence(name: "甲").contains("停止没有生效"))
    #expect(reads.interrupts == 1)
  }
  @Test func readBackIdleIsCompleted() async {
    let receipt = await run(Reads([true, false]))
    #expect(receipt == .completed(.confirmed))
  }
  @Test func unreadableReadBackIsUnknownAndNeverResent() async {
    let reads = Reads([true, nil])
    let receipt = await run(reads)
    #expect(receipt == .unknown(.unreadable))
    #expect(reads.interrupts == 1)
  }
  @Test func alreadyIdleSendsNothing() async {
    let reads = Reads([false])
    let receipt = await run(reads)
    #expect(receipt == .completed(.nothingToDo))
    #expect(reads.interrupts == 0)
  }
  @Test func interruptFailureIsNotSent() async {
    let receipt = await run(Reads([true, true])) { throw ShortcutFailure.unpaired }
    #expect(receipt == .notSent(.unpaired))
  }
  @Test func timeoutIsReadBackNotReplayed() async {
    let reads = Reads([true, true])
    let receipt = await run(reads) { throw ShortcutFailure.timedOut(action: "停止运行") }
    #expect(receipt == .unknown(.stillRunning))
    #expect(reads.interrupts == 1)
  }
  @Test func sentencesNeverShowTheStateNames() {
    let all: [ActionReceipt] = [.notSent(.unpaired), .unknown(.stillRunning), .unknown(.unreadable),.completed(.confirmed), .completed(.nothingToDo)]
    for receipt in all {
      let s = receipt.stopSentence(name: "甲")
      for code in ["not_sent", "unknown", "completed", "notSent"] { #expect(!s.contains(code)) }
    }
  }
}
