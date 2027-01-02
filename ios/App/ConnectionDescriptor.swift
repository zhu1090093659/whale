import Foundation
import RemoteKit
struct ConnectionDescriptor: Sendable, Equatable {
  static let originKey = "WhaleOrigin"
  static let environmentKey = "DSH_REMOTE_ORIGIN"
  let origin: URL
  let lan: URL?
  let pinned: Bool
  let credentialHostID: String?
  let standalone: StandaloneRelayBinding?
  let bindingBlocked: Bool
  init(
    origin: URL, lan: URL? = nil, pinned: Bool = false,
    credentialHostID: String? = nil, standalone: StandaloneRelayBinding? = nil,
    bindingBlocked: Bool = false
  ) {
    self.origin = origin
    self.lan = lan
    self.pinned = pinned
    self.credentialHostID = credentialHostID
    self.standalone = standalone
    self.bindingBlocked = bindingBlocked
  }

  static func make(for host: PairedHost) -> ConnectionDescriptor {
    switch host.standaloneGroup {
    case .valid(let base):
      let binding = host.standaloneBinding ?? base
      return ConnectionDescriptor(
        origin: binding.originURL, lan: host.standaloneLANOrigin, pinned: false,
        credentialHostID: host.id, standalone: binding, bindingBlocked: false)
    case .invalid:
      let placeholder = host.publicOrigin.flatMap { URL(string: $0) }
        ?? URL(string: "wss://standalone-binding.invalid")!
      return ConnectionDescriptor(
        origin: placeholder, lan: nil, pinned: true,
        credentialHostID: host.id, standalone: nil, bindingBlocked: true)
    case .absent:
      let pair = OriginFailover.forHost(
        host, fallback: URL(string: host.origin) ?? URL(string: "wss://invalid.localhost")!)
      return ConnectionDescriptor(
        origin: pair.relay, lan: pair.lan, pinned: pair.pinned,
        credentialHostID: host.id, standalone: nil, bindingBlocked: false)
    }
  }

  @MainActor
  static func current() -> ConnectionDescriptor {
    let ledger = HostLedger()
    if let active = ledger.active { return make(for: active) }
    let launched = ProcessInfo.processInfo.environment[environmentKey].flatMap(normalise)
    let plan = OriginFailover.ledgerPlan(
      active: nil,
      storedOrigin: UserDefaults.standard.string(forKey: originKey),
      relayInDefaults: OriginLedger.relay(),
      defaultOrigin: AppModel.defaultOrigin,
      launchedOrigin: launched)
    let pair = plan.pair
    return ConnectionDescriptor(
      origin: pair.relay, lan: pair.lan, pinned: pair.pinned,
      credentialHostID: plan.credentialHostID, standalone: plan.standalone)
  }
  static func normalise(_ text: String) -> URL? {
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
}
