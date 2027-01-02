import Foundation

public struct VaultAdoption: Sendable, Equatable {
  public enum Reason: String, Sendable, Equatable {
    case overriddenByLaunch = "overridden-by-launch"
    case adoptedAsLan = "adopted-as-lan"
    case ignoredKeptRelay = "ignored-kept-relay"
    case noAddress = "no-address"
  }
  public let relay: URL
  public let lan: URL?
  public let reason: Reason
  public let vaultAddress: URL?
  public let launched: URL?
  public init(relay: URL, lan: URL?, vault: URL?, launched: URL? = nil) {
    let held = OriginFailover(relay: relay, lan: lan)
    self.relay = held.relay; self.vaultAddress = vault; self.launched = launched
    switch (launched, vault) {
    case (.some, _): self.lan = held.lan; self.reason = .overriddenByLaunch
    case (.none, .none): self.lan = held.lan; self.reason = .noAddress
    case let (.none, .some(address)) where address == held.relay: self.lan = held.lan; self.reason = .ignoredKeptRelay
    case let (.none, .some(address)): self.lan = address; self.reason = .adoptedAsLan
    }
  }

  // MARK: - Which of the account's hosts this phone is missing
  public static func missing(_ entries: [PairingEntry], local hosts: [PairedHost]) -> [PairingEntry] {
    let held = Set(hosts.map(\.vaultHostID))
    let localRoutes = Set(hosts.compactMap { host -> String? in
      guard let binding = host.standaloneBinding else { return nil }
      return "\(binding.publicOrigin)|\(binding.routeId)"
    })
    var seenRoutes = localRoutes
    var result: [PairingEntry] = []
    for entry in entries {
      if held.contains(entry.hostID) { continue }
      if case .valid(let binding) = entry.relayGroup {
        let key = "\(binding.publicOrigin)|\(binding.routeId)"
        // Same route already on this phone: never merge a different device identity from the
        // vault and never create a duplicate route row. Conflicting vault rows stay untouched.
        if seenRoutes.contains(key) || HostMatch.standaloneVaultEntryConflict(entry: entry, local: hosts) {
          continue
        }
        seenRoutes.insert(key)
      }
      result.append(entry)
    }
    return result
  }
  public var sentence: String {
    let saved = vaultAddress?.absoluteString ?? "no address"
    let standing = ", relay \(relay.absoluteString)" + (lan.map { ", lan \($0.absoluteString)" } ?? ", no lan address")
    switch reason {
    case .overriddenByLaunch:
      let instruction = launched?.absoluteString ?? "a launch argument"
      return "the account's saved pairing names \(saved); ignored, this launch named \(instruction);"
        + " the two addresses stand\(standing)"
    case .adoptedAsLan:
      return "the account's saved pairing names \(saved); adopted as the LAN fast path,"
        + " the relay stays \(relay.absoluteString)"
    case .ignoredKeptRelay:
      return "the account's saved pairing names \(saved), which is this phone's relay;"
        + " no LAN fast path came from it; the two addresses stand\(standing)"
    case .noAddress: return "the account's saved pairing names no address; the two addresses stand\(standing)"
    }
  }
}
