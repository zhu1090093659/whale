#if DEBUG
import Foundation

public enum DebugSheetHook {
  public enum Sheet: String, Sendable, CaseIterable {
    case jobs, threads
    case topicThreads = "topic-threads"
    case pairing, turns, usage
  }
  public static func resolve(raw: String?, alreadyOpened: Bool) -> Sheet? {
    guard !alreadyOpened, let raw, let sheet = Sheet(rawValue: raw) else { return nil }
    return sheet
  }
}

public enum DebugForkHook {
  public static func resolve(armed: Bool, alreadyOpened: Bool) -> Bool { armed && !alreadyOpened }
}
#endif
