import Foundation

public struct TurnAnchor: Equatable, Sendable {
  public let turn: Int
  public let rowIndex: Int
  public let rowID: UUID
  public init(turn: Int, rowIndex: Int, rowID: UUID) {
    self.turn = turn
    self.rowIndex = rowIndex
    self.rowID = rowID
  }
}

public enum TurnAnchors {
  public static func anchors(of items: [TranscriptItem]) -> [TurnAnchor] {
    let count = items.count
    guard count > 0 else { return [] }
    var anchors: [TurnAnchor] = []
    var previousKey: Int?
    var runStart = 0
    for index in 0..<count {
      guard let turn = items[index].turn else { continue }
      if previousKey != turn {
        anchors.append(TurnAnchor(turn: anchors.count, rowIndex: runStart, rowID: items[runStart].id))
        previousKey = turn
      }
      runStart = index + 1
    }
    if previousKey == nil {
      return [TurnAnchor(turn: 0, rowIndex: 0, rowID: items[0].id)]
    }
    if runStart < count {
      for index in runStart..<count {
        anchors.append(TurnAnchor(turn: anchors.count, rowIndex: index, rowID: items[index].id))
      }
    }
    return anchors
  }
  static func turnKeys(of items: [TranscriptItem]) -> [Int] {
    guard items.contains(where: { $0.turn != nil }) else {
      return Array(repeating: 0, count: items.count)
    }
    var keys: [Int?] = items.map(\.turn)
    var upcoming: Int?
    for index in stride(from: items.count - 1, through: 0, by: -1) {
      if let key = keys[index] {
        upcoming = key
      } else {
        keys[index] = upcoming
      }
    }
    var previous: Int?
    var resolved: [Int] = []
    resolved.reserveCapacity(keys.count)
    for key in keys {
      if let key {
        previous = key
        resolved.append(key)
      } else {
        let next = (previous ?? -1) + 1
        previous = next
        resolved.append(next)
      }
    }
    return resolved
  }
  public static func turn(containing rowID: UUID, in anchors: [TurnAnchor], of items: [TranscriptItem]) -> TurnAnchor? {
    guard let rowIndex = items.firstIndex(where: { $0.id == rowID }) else { return nil }
    return anchors.last(where: { $0.rowIndex <= rowIndex }) ?? anchors.first
  }
}

// MARK: - Thread heads, by the row they hang under
extension TopicThreadAnchors {
  public static func byRowID(
    _ placements: [TopicThreadPlacement],
    of rows: [TranscriptItem]
  ) -> [UUID: [TopicThreadPlacement]] {
    var heads: [UUID: [TopicThreadPlacement]] = [:]
    for placement in placements {
      guard let index = placement.afterRowIndex, rows.indices.contains(index) else { continue }
      heads[rows[index].id, default: []].append(placement)
    }
    return heads
  }
}
