import Foundation

public struct ReconnectPolicy: Sendable {
  public var baseDelay: Duration
  public var maximumDelay: Duration
  public var multiplier: Double
  public var jitterFraction: Double
  public var maximumAttempts: Int
  public init(
    baseDelay: Duration = .milliseconds(500),
    maximumDelay: Duration = .seconds(15),
    multiplier: Double = 2,
    jitterFraction: Double = 0.2,
    maximumAttempts: Int = 8
  ) {
    self.baseDelay = baseDelay; self.maximumDelay = maximumDelay; self.multiplier = multiplier
    self.jitterFraction = jitterFraction; self.maximumAttempts = maximumAttempts
  }
  public func delay(forAttempt attempt: Int) -> Duration {
    guard attempt > 0 else { return baseDelay }
    let base = baseDelay.seconds
    let cap = maximumDelay.seconds
    // CE-21 (RK-07): guard 0.0 * .infinity -> NaN and non-finite exponent overflow.
    guard base > 0, base.isFinite, cap > 0 else { return .zero }
    guard cap.isFinite else { return .seconds(base) }
    guard multiplier.isFinite, multiplier >= 0 else { return .seconds(min(base, cap)) }
    let seconds = base * pow(multiplier, Double(attempt - 1))
    guard seconds.isFinite else { return .seconds(cap) }
    return .seconds(min(max(seconds, 0), cap))
  }
  public func jittered(_ delay: Duration, randomFraction: Double) -> Duration {
    let clamped = min(max(randomFraction, 0), 1)
    let scale = 1 - jitterFraction * clamped
    return .seconds(delay.seconds * scale)
  }
  public func shouldRetry(afterAttempts attempts: Int) -> Bool { attempts <= maximumAttempts }
}

extension Duration {
  public var seconds: Double {
    let components = self.components
    return Double(components.seconds) + Double(components.attoseconds) / 1e18
  }
}

public enum LinkState: Sendable, Equatable {
  case idle, connecting
  case live(paired: Bool)
  case retrying(attempt: Int, delaySeconds: Double, reason: String)
  case failed(String)
  case closed
  public var retryReason: String? {
    switch self {
    case .retrying(_, _, let reason): return reason
    case .failed(let reason): return reason
    default: return nil
    }
  }
  public var isLive: Bool {
    if case .live = self { return true }
    return false
  }
  public var label: String {
    switch self {
    case .idle: return "idle"
    case .connecting: return "connecting"
    case .live(let paired): return paired ? "live" : "live-unpaired"
    case .retrying(let attempt, let delay, _):
      return String(format: "Reconnecting… attempt %d, retrying in %.0fs", attempt, delay)
    case .failed(let reason): return "failed: \(reason)"
    case .closed: return "closed"
    }
  }
  public var word: String {
    switch self {
    case .idle: return "idle"
    case .connecting: return "connecting"
    case .live(let paired): return paired ? "live" : "live-unpaired"
    case .retrying: return "retrying"
    case .failed: return "failed"
    case .closed: return "closed"
    }
  }
}
