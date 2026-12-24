import Foundation
import RemoteKit
@MainActor
enum LiveInterruptDrain {
  @discardableResult
  static func run(log: EventLog, reason: String) async -> LiveInterruptDrainReport? {
    do {
      let report = try await LiveInterruptStore().drain { request in
        await answer(request, log: log)
      }
      guard !report.isEmpty else { return report }
      log.write(
        "LIVE",
        reason + ": live-interrupt drain delivered " + "\(report.interrupted.count), dropped \(report.expired) expired"
          + " and \(report.unreadable) unreadable")
      return report
    } catch {
      log.write("LIVE", reason + ": live-interrupt drain could not read its container: " + String(describing: error))
      return nil
    }
  }
  private static func answer(_ request: LiveInterruptRequest, log: EventLog) async {
    let receipt = await IntentRuntime.shared.interrupt(sessionID: request.sessionID)
    ActivityDriver.shared.showStopReceipt(receipt, for: request.sessionID)
    log.write("LIVE", "interrupt " + request.sessionID + ": " + word(receipt))
  }
  private static func word(_ receipt: ActionReceipt) -> String {
    switch receipt {
    case .notSent(let failure): return "没发出（" + failure.sentence + "）"
    case .unknown(.stillRunning): return "仍在运行"
    case .unknown(.unreadable): return "读不回结果"
    case .completed(.confirmed): return "已确认停下"
    case .completed(.nothingToDo): return "本来就没在跑"
    }
  }
}
