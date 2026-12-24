import Foundation

public enum BridgeAddressRole: String, Sendable, Equatable, CaseIterable {
  case relay, lan
}

public struct RelayAnnouncement: Sendable, Equatable, Hashable {
  public let origin: URL
  public let secondary: URL?
  public init(origin: URL) { self.origin = origin; self.secondary = Self.alternate(origin) }
  static let suffixes = [".relay.chatwithai.icu", ".dsh-market.com"]
  static func hostID(in origin: URL) -> String? {
    guard let host = origin.host(), let suffix = suffixes.first(where: { host.hasSuffix($0) }) else { return nil }
    let id = String(host.dropLast(suffix.count))
    return isHostID(id) ? id : nil
  }
  public static func namesSameHost(_ one: URL, _ other: URL) -> Bool {
    guard let left = hostID(in: one), let right = hostID(in: other) else { return true }
    return left == right
  }
  static func alternate(_ origin: URL) -> URL? {
    guard let host = origin.host(),
          let index = suffixes.firstIndex(where: { host.hasSuffix($0) }),
          let id = hostID(in: origin) else { return nil }
    var components = URLComponents()
    components.scheme = origin.scheme; components.host = id + suffixes[(index + 1) % suffixes.count]
    components.port = origin.port
    return components.url
  }
  static func isHostID(_ text: String) -> Bool {
    text.count == 16
      && text.allSatisfy { ("a"..."z").contains($0) || ("0"..."9").contains($0) }
  }
}

extension RelayAnnouncement {
  public static func permits(signedIn: Bool, tier: Entitlement.Tier?) -> Bool {
    guard signedIn, let tier else { return false }
    return tier >= .plus
  }
}

public struct RelayRelaunchSwitch: Sendable, Equatable {
  public static let coldWindow: TimeInterval = 8
  public enum Verdict: Sendable, Equatable {
    case switchNow, wait, never
  }
  public enum Reason: String, Sendable, Equatable {
    case coldWindow = "cold-window"
    case launchedOrigin = "launched-origin"
    case alreadySwitched = "already-switched"
    case tier = "tier"
    case noAnnouncement = "no-announcement"
    case alreadyOnIt = "already-on-it"
    case promptSent = "prompt-sent"
    case notLiveYet = "not-live-yet"
    case windowClosed = "window-closed"
  }
  public let tier: Entitlement.Tier?
  public let dialled: URL
  public let announcement: RelayAnnouncement?
  public let age: TimeInterval?
  public let reason: Reason
  public var verdict: Verdict {
    switch reason {
    case .notLiveYet: return .wait
    case .coldWindow: return .switchNow
    default: return .never
    }
  }
  public init(
    signedIn: Bool,
    tier: Entitlement.Tier?,
    announcement: RelayAnnouncement?,
    dialled: URL,
    launched: URL?,
    liveAt: Date?,
    wrotePrompt: Bool,
    alreadySwitched: Bool,
    now: Date
  ) {
    self.tier = tier; self.dialled = dialled; self.announcement = announcement
    self.age = liveAt.map { now.timeIntervalSince($0) }
    if launched != nil {
      self.reason = .launchedOrigin
    } else if alreadySwitched {
      self.reason = .alreadySwitched
    } else if !RelayAnnouncement.permits(signedIn: signedIn, tier: tier) {
      self.reason = .tier
    } else if announcement == nil {
      self.reason = .noAnnouncement
    } else if announcement?.origin == dialled {
      self.reason = .alreadyOnIt
    } else if wrotePrompt {
      self.reason = .promptSent
    } else if let age {
      self.reason = (age >= 0 && age <= Self.coldWindow) ? .coldWindow : .windowClosed
    } else { self.reason = .notLiveYet }
  }
}

public struct OriginFailover: Sendable, Equatable {
  public let relay: URL
  public let secondaryRelay: URL?
  public let lan: URL?
  public init(relay: URL, secondaryRelay: URL? = nil, lan: URL? = nil) {
    self.relay = relay
    let second = secondaryRelay.flatMap { $0 == relay ? nil : $0 }
    self.secondaryRelay = second
    self.lan = lan.flatMap { $0 == relay || $0 == second ? nil : $0 }
  }
  public var hasLAN: Bool { lan != nil }
  public var relayCandidates: [URL] { [relay] + (secondaryRelay.map { [$0] } ?? []) }
  public func origin(for role: BridgeAddressRole) -> URL? {
    switch role {
    case .relay: return relay
    case .lan: return lan
    }
  }
  public func following(_ announcement: RelayAnnouncement) -> OriginFailover {
    // CE-19 (RK-05): require both ends to resolve a non-nil matching host ID so a pure-LAN
    guard let baseHostID = RelayAnnouncement.hostID(in: relay),
          let announcedHostID = RelayAnnouncement.hostID(in: announcement.origin),
          baseHostID == announcedHostID
    else { return self }
    return OriginFailover(relay: announcement.origin, secondaryRelay: announcement.secondary, lan: lan)
  }
}

extension OriginFailover {
  public static func standard(stored: URL, relay: URL?, launched: URL? = nil) -> OriginFailover {
    if let launched { return OriginFailover(relay: launched) }
    guard let relay else { return OriginFailover(relay: stored) }
    guard stored != relay else { return OriginFailover(relay: relay) }
    guard RelayAnnouncement.namesSameHost(stored, relay) else { return OriginFailover(relay: stored) }
    return OriginFailover(relay: relay, lan: stored)
  }
}

public struct FailoverWalk: Sendable, Equatable {
  public private(set) var role: BridgeAddressRole
  private let failover: OriginFailover
  private var relayIndex: Int
  public init(_ failover: OriginFailover) { self.failover = failover; self.role = .relay; self.relayIndex = 0 }
  public var pair: OriginFailover { failover }
  public var isAtEpochStart: Bool { role == .relay && relayIndex == 0 }
  public var origin: URL? {
    switch role {
    case .relay:
      let candidates = failover.relayCandidates
      return candidates[min(relayIndex, candidates.count - 1)]
    case .lan: return failover.lan
    }
  }
  @discardableResult
  public mutating func fail(_ failure: LinkFailure.Kind) -> Bool {
    guard failure.isAddressFault, role == .relay else { return false }
    if relayIndex + 1 < failover.relayCandidates.count {
      relayIndex += 1
      return true
    }
    guard failover.lan != nil else { return false }
    role = .lan
    return true
  }
  public mutating func beginEpoch() {
    role = .relay; relayIndex = 0
  }
  public enum Step: Sendable, Equatable {
    case switched(to: BridgeAddressRole, origin: URL)
    case newEpoch, held
  }
  @discardableResult
  public mutating func step(after failure: LinkFailure.Kind) -> Step {
    if fail(failure), let next = origin { return .switched(to: role, origin: next) }
    guard failure.isAddressFault else { return .held }
    beginEpoch()
    return .newEpoch
  }
}

public struct AddressNote: Sendable, Equatable {
  public let summary: String
  public let detail: String
}

extension OriginFailover {
  public func sentence(role: BridgeAddressRole, failure: LinkFailure?, live: Bool = true) -> String? {
    switch role {
    case .relay: return failure?.sentence
    case .lan:
      let lead = live
        ? "The relay didn't answer; using the LAN"
        : "The relay didn't answer; trying the LAN"
      return lead + ". Scan a fresh pairing code after the host restarts."
    }
  }
  public func diagnostic(role: BridgeAddressRole, failure: LinkFailure?, live: Bool = true) -> String? {
    switch role {
    case .relay: return failure?.summary
    case .lan:
      let lanText = lan?.absoluteString ?? "unknown"
      let state = live ? "live" : "dialling"
      let cause = failure?.summary ?? "no failure recorded"
      return "lan=\(lanText) (\(state)) relay=\(relay.absoluteString); relay failure: \(cause)"
    }
  }
  public var lanNote: AddressNote? {
    guard let lan else { return nil }
    return AddressNote(
      summary: "The LAN address is the fast path, and a host restart invalidates it.",
      detail: "The host picks a fresh port on every launch, so a saved LAN address (\(lan.absoluteString)) can stop routing while the relay keeps working. When it does, scan a fresh pairing code: that is what writes a new LAN address, and it costs one tap."
    )
  }
}

public enum OriginLedger {
  public static let relayKey = "WhaleRelayOrigin"
  public static let effectiveKey = "WhaleEffectiveOrigin"
  public static let announcementKey = "WhaleRelayAnnouncement"
  public static func relay(in defaults: UserDefaults = .standard) -> URL? {
    defaults.string(forKey: relayKey).flatMap(URL.init(string:))
  }
  public static func setRelay(_ url: URL?, in defaults: UserDefaults = .standard) {
    if let url {
      defaults.set(url.absoluteString, forKey: relayKey)
    } else { defaults.removeObject(forKey: relayKey) }
  }
  public static func announcement(in defaults: UserDefaults = .standard) -> RelayAnnouncement? {
    defaults.string(forKey: announcementKey)
      .flatMap(URL.init(string:))
      .map(RelayAnnouncement.init(origin:))
  }
  public static func setAnnouncement(
    _ announcement: RelayAnnouncement?,
    in defaults: UserDefaults = .standard
  ) {
    if let announcement {
      defaults.set(announcement.origin.absoluteString, forKey: announcementKey)
    } else { defaults.removeObject(forKey: announcementKey) }
  }
  public static func effective(in defaults: UserDefaults = .standard) -> URL? {
    defaults.string(forKey: effectiveKey).flatMap(URL.init(string:))
  }
  public static func noteLive(_ origin: URL, in defaults: UserDefaults = .standard) {
    defaults.set(origin.absoluteString, forKey: effectiveKey)
  }
}
