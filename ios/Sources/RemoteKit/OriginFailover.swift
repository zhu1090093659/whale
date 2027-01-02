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
  public let pinned: Bool
  public init(relay: URL, secondaryRelay: URL? = nil, lan: URL? = nil, pinned: Bool = false) {
    self.relay = relay
    let second = secondaryRelay.flatMap { $0 == relay ? nil : $0 }
    self.secondaryRelay = second
    self.lan = lan.flatMap { $0 == relay || $0 == second ? nil : $0 }
    self.pinned = pinned
  }
  public var hasLAN: Bool { lan != nil }
  public var relayCandidates: [URL] { [relay] + (secondaryRelay.map { [$0] } ?? []) }
  public struct Target: Sendable, Equatable {
    public let role: BridgeAddressRole
    public let origin: URL
    public init(role: BridgeAddressRole, origin: URL) { self.role = role; self.origin = origin }
  }
  public var orderedTargets: [Target] {
    var targets: [Target] = []
    if let lan { targets.append(Target(role: .lan, origin: lan)) }
    let relays = [relay] + (secondaryRelay.map { [$0] } ?? [])
    for (index, url) in relays.enumerated() where !targets.contains(where: { $0.origin == url }) {
      let directPrimary = index == 0 && lan == nil && RouteCandidate.isLocalDirectHost(url)
      targets.append(Target(role: directPrimary ? .lan : .relay, origin: url))
    }
    return targets
  }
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
    return OriginFailover(relay: announcement.origin, secondaryRelay: announcement.secondary, lan: lan, pinned: pinned)
  }
}

extension OriginFailover {
  public static func standard(stored: URL, relay: URL?, launched: URL? = nil) -> OriginFailover {
    if let launched { return OriginFailover(relay: launched, pinned: true) }
    guard let relay else { return OriginFailover(relay: stored) }
    guard stored != relay else { return OriginFailover(relay: relay) }
    guard RelayAnnouncement.namesSameHost(stored, relay) else { return OriginFailover(relay: stored) }
    return OriginFailover(relay: relay, lan: stored)
  }

  public nonisolated static func normaliseOrigin(_ text: String) -> URL? {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return nil }
    if let parsed = BootstrapToken.parse(trimmed), let origin = parsed.origin { return origin }
    guard let url = URL(string: trimmed), let scheme = url.scheme?.lowercased(),
          ["ws", "wss", "http", "https"].contains(scheme) else { return nil }
    var components = URLComponents()
    components.scheme = url.scheme
    components.host = url.host(percentEncoded: false)
    components.port = url.port
    return components.url
  }

  // Strict host match for saved-ledger lookups: exact origin or the same relay instance ID.
  // Never returns true just because one side is a LAN address without a relay ID.
  public static func sameDialHost(_ one: URL, _ other: URL) -> Bool {
    if LaunchCache.namesSameHost(one, other) { return true }
    if let left = RelayAnnouncement.hostID(in: one), let right = RelayAnnouncement.hostID(in: other) {
      return left == right
    }
    return false
  }

  public static func host(_ host: PairedHost, matches url: URL) -> Bool {
    // A bare URL can never identify or rebind one route on a shared personal relay.
    if host.hasRelayBindingMetadata { return false }
    if let own = normaliseOrigin(host.origin), sameDialHost(own, url) { return true }
    if let relay = host.relayOrigin.flatMap(normaliseOrigin), sameDialHost(relay, url) { return true }
    return false
  }

  // A vault snapshot belongs to the saved host whose origin (or relay origin) names that address,
  // never blindly to whichever host happens to lack a vaultHostID.
  public static func hostMatchingVaultOrigin(_ origin: URL, in hosts: [PairedHost]) -> PairedHost? {
    hosts.first { host($0, matches: origin) }
  }

  public static func forHost(_ host: PairedHost, launched: URL? = nil, fallback: URL) -> OriginFailover {
    if let binding = host.standaloneBinding {
      // A launch argument never redirects a standalone binding's credentials elsewhere.
      return OriginFailover(relay: binding.originURL, lan: host.standaloneLANOrigin, pinned: false)
    }
    if host.hasRelayBindingMetadata {
      let placeholder = host.publicOrigin.flatMap(normaliseOrigin) ?? fallback
      return OriginFailover(relay: placeholder, lan: nil, pinned: true)
    }
    let relay = host.relayOrigin.flatMap(normaliseOrigin)
    let stored = normaliseOrigin(host.origin) ?? relay ?? fallback
    let launchPick = launched.flatMap { LaunchCache.namesSameHost($0, stored) ? $0 : nil }
    return OriginFailover.standard(stored: stored, relay: relay, launched: launchPick)
  }

  // One launch rule shared by app cold start and Intent connections: when the ledger holds an active
  // host, both the dialled pair and the credential host ID come from that host. Global WhaleOrigin
  // is only a fallback when the ledger has no active host, never an override for the active host.
  public static func ledgerPlan(
    active: PairedHost?,
    storedOrigin: String?,
    relayInDefaults: URL?,
    defaultOrigin: URL,
    launchedOrigin: URL? = nil
  ) -> MainLinkPlan {
    if let active {
      let pair = forHost(active, launched: launchedOrigin, fallback: defaultOrigin)
      switch active.standaloneGroup {
      case .valid(let binding):
        return MainLinkPlan(
          pair: pair, credentialHostID: active.id, activeOrigin: binding.originURL,
          standalone: active.standaloneBinding, bindingBlocked: false)
      case .invalid:
        return MainLinkPlan(
          pair: pair, credentialHostID: active.id, activeOrigin: pair.relay,
          standalone: nil, bindingBlocked: true)
      case .absent:
        let activeURL = normaliseOrigin(active.origin) ?? pair.relay
        return MainLinkPlan(
          pair: pair, credentialHostID: active.id, activeOrigin: activeURL,
          standalone: nil, bindingBlocked: false)
      }
    }
    let stored = storedOrigin.flatMap(normaliseOrigin) ?? defaultOrigin
    let pair = OriginFailover.standard(stored: stored, relay: relayInDefaults, launched: launchedOrigin)
    return MainLinkPlan(pair: pair, credentialHostID: nil, activeOrigin: stored)
  }
}

public struct MainLinkPlan: Equatable, Sendable {
  public let pair: OriginFailover
  public let credentialHostID: String?
  public let activeOrigin: URL
  public let standalone: StandaloneRelayBinding?
  public let bindingBlocked: Bool
  public init(
    pair: OriginFailover, credentialHostID: String?, activeOrigin: URL,
    standalone: StandaloneRelayBinding? = nil, bindingBlocked: Bool = false
  ) {
    self.pair = pair; self.credentialHostID = credentialHostID; self.activeOrigin = activeOrigin
    self.standalone = standalone; self.bindingBlocked = bindingBlocked
  }
}

public struct FailoverWalk: Sendable, Equatable {
  private let failover: OriginFailover
  private var position: Int
  public init(_ failover: OriginFailover) { self.failover = failover; self.position = 0 }
  public var pair: OriginFailover { failover }
  public var isAtEpochStart: Bool { position == 0 }
  private var targets: [OriginFailover.Target] { failover.orderedTargets }
  public var role: BridgeAddressRole {
    let list = targets
    return list[min(position, list.count - 1)].role
  }
  public var origin: URL? {
    let list = targets
    return list[min(position, list.count - 1)].origin
  }
  @discardableResult
  public mutating func fail(_ failure: LinkFailure.Kind) -> Bool {
    guard failure.isAddressFault, position + 1 < targets.count else { return false }
    position += 1
    return true
  }
  public mutating func beginEpoch() { position = 0 }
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
      if !live, let failure { return failure.sentence }
      return live
        ? "Using a direct address, which is tried before the relay."
        : "Trying a direct address first; the relay is the fallback if direct addresses cannot be reached."
    }
  }
  public func diagnostic(role: BridgeAddressRole, failure: LinkFailure?, live: Bool = true) -> String? {
    switch role {
    case .relay: return failure?.summary
    case .lan:
      let directURL = lan ?? orderedTargets.first(where: { $0.role == .lan })?.origin
      let lanText = directURL?.absoluteString ?? "unknown"
      let state = live ? "live" : "dialling"
      let cause = failure?.summary ?? "no failure recorded"
      return "lan=\(lanText) (\(state)) relay=\(relay.absoluteString); last failure: \(cause)"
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
