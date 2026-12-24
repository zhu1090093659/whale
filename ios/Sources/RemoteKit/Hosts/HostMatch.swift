import Foundation

public enum HostMatch {
  public static func sameHost(
    _ host: PairedHost, as address: URL?, relay: URL?, deviceID: String?
  ) -> Bool {
    if let deviceID, isDeviceIdentity(deviceID), deviceID == host.deviceID { return true }
    if let relay, let held = host.relayOrigin.flatMap(dialable), LaunchCache.namesSameHost(held, relay) { return true }
    guard let address, let stored = dialable(host.origin) else { return false }
    return LaunchCache.namesSameHost(stored, address)
  }
  private static func isDeviceIdentity(_ text: String) -> Bool { !text.isEmpty && text != "unknown" }
  static func dialable(_ text: String) -> URL? {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard let url = URL(string: trimmed), let scheme = url.scheme?.lowercased(),
          ["ws", "wss", "http", "https"].contains(scheme) else { return nil }
    var components = URLComponents()
    components.scheme = url.scheme; components.host = url.host(percentEncoded: false); components.port = url.port
    return components.url
  }
}
