import Foundation

public struct TurnCursor: Equatable, Sendable {
  public private(set) var turn: Int?
  public private(set) var insideTurn: Bool
  public init() {
    turn = nil; insideTurn = false
  }
  public mutating func rebase(maxTurn: Int?) {
    if let maxTurn { turn = maxTurn }
    insideTurn = false
  }
  public mutating func fold(usageTurn: Int?) {
    guard let usageTurn else { return }
    turn = usageTurn; insideTurn = true
  }
  public mutating func liveActivity() { insideTurn = true }
  public mutating func liveUserMessage() -> Int? {
    guard insideTurn else { return openedTurn() }
    return turn
  }
  public mutating func turnEnded() { insideTurn = false }
  @discardableResult
  public mutating func openedTurn() -> Int? {
    let next = (turn ?? -1) + 1
    turn = next; insideTurn = true
    return next
  }
  public var current: Int? { turn }
}
