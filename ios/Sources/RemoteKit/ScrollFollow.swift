public struct ScrollFollow: Equatable, Sendable {
  public private(set) var followsTail: Bool
  public init(followsTail: Bool = true) { self.followsTail = followsTail }
  public mutating func reconcile(atTail: Bool, operatorMoving: Bool) {
    if atTail {
      if !followsTail { followsTail = true }
    } else if operatorMoving, followsTail { followsTail = false }
  }
  public mutating func follow() { followsTail = true }
  public mutating func leave() { followsTail = false }
}
