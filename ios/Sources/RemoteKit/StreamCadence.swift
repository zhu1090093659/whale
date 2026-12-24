import Foundation

public enum StreamCadence {
  public static let smallRowSeconds: TimeInterval = 0.016
  public static let mediumRowSeconds: TimeInterval = 0.033
  public static let largeRowSeconds: TimeInterval = 0.050
  public static let smallRowLimit = 2_000
  public static let largeRowLimit = 20_000
  public static func seconds(forStreamingCharacters characters: Int) -> TimeInterval {
    if characters <= smallRowLimit { return smallRowSeconds }
    if characters <= largeRowLimit { return mediumRowSeconds }
    return largeRowSeconds
  }
  public static func milliseconds(_ seconds: TimeInterval) -> Int { Int((seconds * 1000).rounded()) }
}

public struct StreamIncrement: Equatable, Sendable {
  public let kind: TranscriptItem.Kind
  public let text: String
  public let turn: Int?
  public init(kind: TranscriptItem.Kind, text: String, turn: Int? = nil) {
    self.kind = kind; self.text = text; self.turn = turn
  }
}

struct StreamBuffer: Sendable {
  private var increments: [StreamIncrement] = []
  init() {}
  var isEmpty: Bool { increments.isEmpty }
  var count: Int { increments.count }
  var characterCount: Int { increments.reduce(0) { $0 + $1.text.count } }
  var firstKind: TranscriptItem.Kind? { increments.first?.kind }
  mutating func append(_ increment: StreamIncrement) {
    guard !increment.text.isEmpty else { return }
    increments.append(increment)
  }
  mutating func removeAll() { increments.removeAll() }
  mutating func drain() -> [StreamIncrement]? {
    guard !increments.isEmpty else { return nil }
    defer { increments.removeAll() }
    return increments
  }
}

@MainActor
public protocol StreamTickScheduling: AnyObject {
  func schedule(after seconds: TimeInterval, _ fire: @escaping @MainActor () -> Void)
  func cancel()
}

@MainActor
public final class LiveStreamTicker: StreamTickScheduling {
  private var pending: Task<Void, Never>?
  public init() {}
  public func schedule(after seconds: TimeInterval, _ fire: @escaping @MainActor () -> Void) {
    pending?.cancel()
    let nanoseconds = UInt64(max(0, seconds) * 1_000_000_000)
    pending = Task { @MainActor in
      try? await Task.sleep(nanoseconds: nanoseconds)
      guard !Task.isCancelled else { return }
      fire()
    }
  }
  public func cancel() {
    pending?.cancel()
    pending = nil
  }
}
