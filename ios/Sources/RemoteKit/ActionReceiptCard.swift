import Foundation

public enum ActionReceiptCard {
  public static let window: TimeInterval = 30
  public static func state(
    _ state: SessionActivityState,
    receipt: ActionReceipt,
    name: String
  ) -> SessionActivityState {
    guard state.phase != .unreachable else { return state }
    return SessionActivityState(
      phase: state.phase,
      statusLine: receipt.stopSentence(name: name),
      questionHeader: state.questionHeader,
      optionLabels: state.optionLabels,
      asOf: state.asOf,
      runningCount: state.runningCount,
      rows: state.runningCount <= 1 ? [] : state.rows)
  }
}
