import Foundation
import Testing
@testable import RemoteKit
@Suite("Action receipts on the card") struct ActionReceiptCardTests {
  private let now = Date(timeIntervalSinceReferenceDate: 780_000_000)
  private func attributes(name: String = "你是本仓") -> SessionActivityAttributes { SessionActivityAttributes(sessionID: "s1", sessionName: name, workspaceShort: "whale", startedAt: now) }
  private func reading(phase: SessionActivityState.Phase = .running, line: String = "Running", runningCount: Int = 1, rows: [SessionActivityRow] = []) -> SessionActivityState { SessionActivityState(phase: phase, statusLine: line, asOf: now, runningCount: runningCount, rows: rows) }
  private func stillRunningReceipt() async -> ActionReceipt {
    await StopVerifier().stop(interrupt: {}, readRunning: { true }, sleep: { _ in })
  }
  @Test("the window is thirty seconds") func windowIsThirtySeconds() { #expect(ActionReceiptCard.window == 30) }
  @Test("a read-back that still shows the turn running never reads as a stop") func stillRunningNeverReadsAsSuccess() async {
    let receipt = await stillRunningReceipt()
    #expect(receipt == .unknown(.stillRunning))
    #expect(!receipt.isCompleted)
    let card = ActionReceiptCard.state(reading(), receipt: receipt, name: "你是本仓")
    #expect(card.claimLine == "停止没有生效：你是本仓 仍在运行。")
    #expect(!card.claimLine.contains("已停止"))
    let platter = SessionActivityLockFacts(attributes: attributes(), state: card, isStale: false)
    #expect(platter.rows.count == 1)
    #expect(platter.rows.first?.status == card.claimLine)
    #expect(platter.rows.first?.name == attributes().displayName)
    let island = SessionActivityIslandFacts(attributes: attributes(), state: card, isStale: false)
    #expect(island.claim == .status(card.claimLine, emphasised: false))
  }
  @Test("a confirmed stop says it stopped, and a card that is over says it too") func confirmedStopSaysStopped() {
    let receipt: ActionReceipt = .completed(.confirmed)
    let card = ActionReceiptCard.state(reading(phase: .ended, line: "Turn finished"), receipt: receipt, name: "你是本仓")
    #expect(card.claimLine == "已停止 你是本仓 的运行。")
    #expect(card.phase == .ended)
    #expect(SessionActivityLockFacts(attributes: attributes(), state: card, isStale: false).rows.first?.status == "已停止 你是本仓 的运行。")
  }
  @Test("a read-back that could not be had says so and never says it stopped") func unreadableSaysSo() {
    let receipt: ActionReceipt = .unknown(.unreadable)
    let card = ActionReceiptCard.state(reading(), receipt: receipt, name: "你是本仓")
    #expect(card.claimLine.contains("读不回结果"))
    #expect(card.claimLine.contains("没有重发"))
    #expect(!card.claimLine.contains("已停止"))
  }
  @Test("a stop that never left the phone says exactly that") func notSentSaysNothingLeft() {
    let receipt: ActionReceipt = .notSent(.unpaired)
    let card = ActionReceiptCard.state(reading(), receipt: receipt, name: "你是本仓")
    #expect(card.claimLine.hasPrefix("没有发出停止"))
    #expect(card.claimLine.contains("还没配对"))
  }
  @Test("the card's own row gives way to the sentence, and only while it speaks for one session") func rowsGiveWayOnlyWhenThereIsOne() {
    let own = SessionActivityRow(name: "你是本仓", status: "Running", phase: .running)
    let other = SessionActivityRow(name: "另一个", status: "Running", phase: .running)
    let receipt: ActionReceipt = .unknown(.stillRunning)
    let single = ActionReceiptCard.state(reading(runningCount: 1, rows: [own]), receipt: receipt, name: "你是本仓")
    #expect(single.rows.isEmpty)
    let several = ActionReceiptCard.state(reading(runningCount: 2, rows: [own, other]), receipt: receipt, name: "你是本仓")
    #expect(several.rows.map(\.name) == ["你是本仓", "另一个"])
    #expect(several.claimLine == "停止没有生效：你是本仓 仍在运行。")
  }
  @Test("a host that stopped answering keeps its own ending") func unreachableIsLeftAlone() {
    let hostGone = reading(phase: .unreachable, line: "Host unreachable")
    let card = ActionReceiptCard.state(hostGone, receipt: .unknown(.stillRunning), name: "甲")
    #expect(card == hostGone)
    #expect(card.claimLine == "Host unreachable")
  }
  @Test("no sentence on the glass carries one of the three state names") func sentencesNeverShowTheStateNames() {
    let all: [ActionReceipt] = [.notSent(.unpaired), .notSent(.offline(reason: "no link")),.unknown(.stillRunning), .unknown(.unreadable),.completed(.confirmed), .completed(.nothingToDo)]
    for receipt in all {
      let sentence = ActionReceiptCard.state(reading(), receipt: receipt, name: "甲").claimLine
      #expect(!sentence.isEmpty)
      for code in ["not_sent", "notSent", "unknown", "completed", "(.", "ActionReceipt"] { #expect(!sentence.contains(code), "\(sentence) carries \(code)") }
    }
  }
}
