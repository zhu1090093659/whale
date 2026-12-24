import Foundation

public struct WatchBinding: Equatable, Sendable {
  private var subject: ObjectIdentifier?
  public init() {}
  public func needsArming(for object: AnyObject) -> Bool { subject != ObjectIdentifier(object) }
  public mutating func armed(_ object: AnyObject) { subject = ObjectIdentifier(object) }
  public mutating func release(_ object: AnyObject) {
    guard subject == ObjectIdentifier(object) else { return }
    subject = nil
  }
  public mutating func disarm() { subject = nil }
  public var armedSubject: ObjectIdentifier? { subject }
}
