import Foundation

public enum RouteUpgradeHoldReason: String, Sendable, Equatable, CaseIterable {
  case pinnedOverride
  case targetNotDirect
  case activeUnavailable
  case targetNotPreferred
  case missingCredential
  case activeNotAuthenticated
  case switchInFlight
  case cooldown
  case targetBackoff
  case pendingWrites
  case targetNotReady
}

public enum RouteUpgradeDecision: Sendable, Equatable {
  case upgrade(RouteCandidate)
  case hold(RouteUpgradeHoldReason)
}

public struct RouteUpgradeContext: Sendable, Equatable {
  public let activeOrigin: URL?
  public let activeTier: RouteTier?
  public let activeLive: Bool
  public let activeAuthenticated: Bool
  public let target: RouteCandidate
  public let targetReady: Bool
  public let hasDeviceToken: Bool
  public let pendingBusinessWrites: Int

  public init(
    activeOrigin: URL?,
    activeTier: RouteTier?,
    activeLive: Bool,
    activeAuthenticated: Bool,
    target: RouteCandidate,
    targetReady: Bool,
    hasDeviceToken: Bool,
    pendingBusinessWrites: Int
  ) {
    self.activeOrigin = activeOrigin; self.activeTier = activeTier; self.activeLive = activeLive
    self.activeAuthenticated = activeAuthenticated; self.target = target; self.targetReady = targetReady
    self.hasDeviceToken = hasDeviceToken; self.pendingBusinessWrites = pendingBusinessWrites
  }
}

public struct RouteUpgradePolicy: Sendable, Equatable {
  public let cooldownDuration: TimeInterval
  public let probeRetryDelay: TimeInterval
  public private(set) var writerGeneration: UInt64
  public private(set) var cooldownUntil: Date?
  public private(set) var switchInFlight: Bool = false
  public var pinnedOverride: Bool
  private var failedTargetRetryAfter: [String: Date] = [:]

  public init(
    writerGeneration: UInt64 = 1,
    cooldownDuration: TimeInterval = 15,
    probeRetryDelay: TimeInterval = 30,
    pinnedOverride: Bool = false
  ) {
    self.writerGeneration = writerGeneration; self.cooldownDuration = cooldownDuration
    self.probeRetryDelay = probeRetryDelay; self.pinnedOverride = pinnedOverride
  }

  public func probeHoldReason(for context: RouteUpgradeContext, at now: Date, holdingProbeSlot: Bool = false) -> RouteUpgradeHoldReason? {
    if pinnedOverride { return .pinnedOverride }
    guard context.target.tier == .lan || context.target.tier == .wanTcp else { return .targetNotDirect }
    guard context.activeLive, let activeTier = context.activeTier else { return .activeUnavailable }
    guard context.target.tier < activeTier else { return .targetNotPreferred }
    guard context.hasDeviceToken else { return .missingCredential }
    guard context.activeAuthenticated else { return .activeNotAuthenticated }
    if holdingProbeSlot {
      guard switchInFlight else { return .switchInFlight }
    } else {
      guard !switchInFlight else { return .switchInFlight }
    }
    if let cooldownUntil, now < cooldownUntil { return .cooldown }
    if let retryAfter = failedTargetRetryAfter[context.target.candidateId], now < retryAfter { return .targetBackoff }
    if context.pendingBusinessWrites > 0 { return .pendingWrites }
    return nil
  }

  public func decision(for context: RouteUpgradeContext, at now: Date, holdingProbeSlot: Bool = false) -> RouteUpgradeDecision {
    if let reason = probeHoldReason(for: context, at: now, holdingProbeSlot: holdingProbeSlot) { return .hold(reason) }
    guard context.targetReady else { return .hold(.targetNotReady) }
    return .upgrade(context.target)
  }

  @discardableResult
  public mutating func beginProbe(for context: RouteUpgradeContext, at now: Date) -> Bool {
    guard probeHoldReason(for: context, at: now) == nil else { return false }
    switchInFlight = true
    return true
  }

  @discardableResult
  public mutating func completeSwitch(to target: RouteCandidate, at now: Date) -> UInt64 {
    switchInFlight = false
    cooldownUntil = now.addingTimeInterval(cooldownDuration)
    failedTargetRetryAfter.removeValue(forKey: target.candidateId)
    writerGeneration &+= 1
    return writerGeneration
  }

  public mutating func failProbe(target: RouteCandidate, at now: Date) {
    switchInFlight = false
    failedTargetRetryAfter[target.candidateId] = now.addingTimeInterval(probeRetryDelay)
  }

  public mutating func cancelAttempt() { switchInFlight = false }

  @discardableResult
  public mutating func rotateWriter() -> UInt64 {
    writerGeneration &+= 1
    return writerGeneration
  }

  public func allowsWrite(writerGeneration lease: UInt64) -> Bool { lease == writerGeneration }
}
