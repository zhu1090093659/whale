import Foundation

public enum PushRefresh {
  public struct Reading: Sendable, Equatable {
    public let roster: Bool
    public let questions: Bool
    public let page: Bool
    public init(roster: Bool, questions: Bool, page: Bool) {
      self.roster = roster; self.questions = questions; self.page = page
    }
    public var isEmpty: Bool { !roster && !questions && !page }
  }
  public static func reading(
    linkIsLive: Bool,
    arrivalSession: String?,
    openSession: String?
  ) -> Reading? {
    guard linkIsLive else { return nil }
    let page = arrivalSession != nil && arrivalSession == openSession
    return Reading(roster: true, questions: true, page: page)
  }
}
