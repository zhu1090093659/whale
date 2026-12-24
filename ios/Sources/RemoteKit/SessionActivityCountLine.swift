import Foundation

public struct SessionActivityCounts: Hashable, Sendable {
  public let running: Int
  public let waiting: Int
  public init(running: Int, waiting: Int) { self.running = running; self.waiting = waiting }
}

public typealias SessionActivityCountLookup = @Sendable (SessionActivityCounts) -> String

public enum SessionActivityCountLines {
  public static let english: SessionActivityCountLookup = { counts in
    counts.waiting >= 1
      ? "\(counts.running) running · \(counts.waiting) waiting"
      : "\(counts.running) running"
  }
}
