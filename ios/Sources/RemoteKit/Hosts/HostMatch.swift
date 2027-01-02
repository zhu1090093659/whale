import Foundation

public enum HostMatch {
  public static func sameHost(
    _ host: PairedHost, as address: URL?, relay: URL?, deviceID: String?,
    relayProvider: String? = nil, publicOrigin: String? = nil, routeId: String? = nil
  ) -> Bool {
    let hostStandalone = host.hasRelayBindingMetadata
    let targetStandalone = relayProvider != nil || publicOrigin != nil || routeId != nil
    if hostStandalone || targetStandalone {
      guard hostStandalone, targetStandalone,
            host.standaloneGroup != .invalid,
            let hb = host.standaloneBinding else { return false }
      let targetOriginString = publicOrigin ?? relay.flatMap { StandaloneRelay.publicOrigin(of: $0) }
      guard relayProvider == StandaloneRelay.provider, let targetOriginString, let routeId,
            let tb = StandaloneRelayBinding(
              provider: relayProvider!, publicOrigin: targetOriginString,
              routeId: routeId) else { return false }
      // Pre-pair destination identity is (provider, publicOrigin, routeId). Sharing one
      // origin never merges two routes, and neither side matches a legacy record.
      return hb.provider == tb.provider && hb.publicOrigin == tb.publicOrigin && hb.routeId == tb.routeId
    }
    if let deviceID, isDeviceIdentity(deviceID), deviceID == host.deviceID { return true }
    guard let stored = dialable(host.origin) else { return false }
    if let relay {
      if let held = host.relayOrigin.flatMap(dialable) { return sameRelay(held, relay) }
      if sameRelay(stored, relay) { return true }
    }
    guard let address else { return false }
    return LaunchCache.namesSameHost(stored, address)
  }
  public static func sameStandaloneBinding(_ host: PairedHost, _ binding: StandaloneRelayBinding) -> Bool {
    guard let held = host.standaloneBinding else { return false }
    return held.provider == binding.provider
      && held.publicOrigin == binding.publicOrigin
      && held.routeId == binding.routeId
  }

  // Post-pair identity verification: (provider, origin, route) is only pre-pair addressing.
  // Normal re-pair of the same phone key keeps deviceId. A different/missing deviceId or
  // conflicting host pin on an existing record must never overwrite it.
  public static func standaloneIdentityConflict(
    existing host: PairedHost, newDeviceID: String?,
    newHostPublicKey: String? = nil, newHostIdentity: String? = nil
  ) -> Bool {
    let heldDevice = host.deviceID.trimmingCharacters(in: .whitespacesAndNewlines)
    if !heldDevice.isEmpty, heldDevice != "unknown" {
      let incoming = newDeviceID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      if incoming.isEmpty || incoming == "unknown" || incoming != heldDevice { return true }
    }
    let heldIdentity = host.hostIdentity.flatMap { $0.isEmpty ? nil : $0 }
      ?? host.hostPublicKey.flatMap { HostTrustPin(hostPublicKey: $0)?.hostIdentity }
    let incomingIdentity = newHostIdentity.flatMap { $0.isEmpty ? nil : $0 }
      ?? newHostPublicKey.flatMap { HostTrustPin(hostPublicKey: $0)?.hostIdentity }
    if let heldIdentity, let incomingIdentity, heldIdentity != incomingIdentity { return true }
    if let heldKey = host.hostPublicKey, !heldKey.isEmpty,
       let newKey = newHostPublicKey, !newKey.isEmpty, heldKey != newKey { return true }
    return false
  }

  // Vault rows sharing a route with a local host never overwrite or duplicate conflicting identity.
  public static func standaloneVaultEntryConflict(
    entry: PairingEntry, local hosts: [PairedHost]
  ) -> Bool {
    guard case .valid(let binding) = entry.relayGroup else { return false }
    let sameRoute = hosts.filter { sameStandaloneBinding($0, binding) }
    if sameRoute.count > 1 { return true }
    return sameRoute.contains {
      standaloneIdentityConflict(existing: $0, newDeviceID: entry.deviceID)
    }
  }
  private static func sameRelay(_ left: URL, _ right: URL) -> Bool {
    if LaunchCache.namesSameHost(left, right) { return true }
    guard let id = RelayAnnouncement.hostID(in: left) else { return false }
    return id == RelayAnnouncement.hostID(in: right)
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