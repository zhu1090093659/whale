import Foundation

public struct SeqTracker: Sendable {
  public enum Verdict: Sendable, Equatable {
    case opened, contiguous
    case gap(expected: Int, received: Int)
    case duplicate(received: Int)
  }
  private var expectedNext: Int = 1
  private var exhausted = false
  private var seen = 0
  public init() {}
  public var observedCount: Int { seen }
  public var nextExpected: Int { expectedNext }
  public mutating func observe(seq: Int) -> Verdict {
    let expected = expectedNext
    if exhausted || seq < expected { return .duplicate(received: seq) }
    seen += 1
    // CE-12 (RK-03): guard signed integer overflow when seq == Int.max.
    if seq < Int.max {
      expectedNext = seq + 1
    } else { expectedNext = Int.max; exhausted = true }
    if expected == 1 && seq == 1 { return .opened }
    if seq == expected { return .contiguous }
    return .gap(expected: expected, received: seq)
  }
  public mutating func reset() {
    expectedNext = 1; exhausted = false; seen = 0
  }
}
