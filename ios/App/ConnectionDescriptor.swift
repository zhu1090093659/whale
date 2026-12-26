import Foundation
import RemoteKit
struct ConnectionDescriptor: Sendable, Equatable {
  static let originKey = "WhaleOrigin"
  static let environmentKey = "DSH_REMOTE_ORIGIN"
  let origin: URL
  let lan: URL?
  let pinned: Bool
  init(origin: URL, lan: URL? = nil, pinned: Bool = false) {
    self.origin = origin
    self.lan = lan
    self.pinned = pinned
  }
  @MainActor
  static func current() -> ConnectionDescriptor {
    let stored = resolveStored()
    let launched = ProcessInfo.processInfo.environment[environmentKey].flatMap(normalise)
    let pair = OriginFailover.standard(stored: stored, relay: recordedRelay(), launched: launched)
    return ConnectionDescriptor(origin: pair.relay, lan: pair.lan, pinned: pair.pinned)
  }
  @MainActor
  private static func recordedRelay() -> URL? {
    let ledger = HostLedger()
    guard let active = ledger.active else { return OriginLedger.relay() ?? AppModel.defaultOrigin }
    return active.relayOrigin.flatMap(normalise)
  }
  @MainActor
  private static func resolveStored() -> URL {
    if let value = UserDefaults.standard.string(forKey: originKey), let url = normalise(value) { return url }
    if let value = ProcessInfo.processInfo.environment[environmentKey],
       let url = normalise(value) { return url }
    return AppModel.defaultOrigin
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
