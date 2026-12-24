#if DEBUG
import Foundation

public enum TopicThreadFixture {
  public static let sessionID = ThreadFixture.sessionID
  public static let atSeq = 464
  public static let childID = "session-7f3c1a24-topic-probe"
  public static let summary = "probe result: probe-pkrwopta"
  public static func parentSnapshot() -> JSONValue { ThreadFixture.parentSnapshot() }
  public static func childSnapshot() -> JSONValue { ThreadFixture.childSnapshot() }
}
#endif
