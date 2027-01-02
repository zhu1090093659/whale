import Foundation

public struct PairedHost: Codable, Sendable, Equatable, Identifiable {
  public var id: String
  public var alias: String
  public var origin: String
  public var relayOrigin: String?
  public var deviceID: String
  public var pairedAt: Date
  public var lastUsedAt: Date
  public var lastSessionID: String?
  public var vaultHostID: String
  public var hostPublicKey: String?
  public var hostIdentity: String?
  public var securePinned: Bool
  public var relayProvider: String?
  public var publicOrigin: String?
  public var routeId: String?
  public var relayPin: String?
  public init(
    id: String,
    alias: String,
    origin: String,
    relayOrigin: String? = nil,
    deviceID: String,
    pairedAt: Date,
    lastUsedAt: Date,
    lastSessionID: String? = nil,
    vaultHostID: String = "",
    hostPublicKey: String? = nil,
    hostIdentity: String? = nil,
    securePinned: Bool = false,
    relayProvider: String? = nil,
    publicOrigin: String? = nil,
    routeId: String? = nil,
    relayPin: String? = nil
  ) {
    self.id = id; self.alias = alias; self.origin = origin; self.relayOrigin = relayOrigin; self.deviceID = deviceID
    self.pairedAt = pairedAt; self.lastUsedAt = lastUsedAt; self.lastSessionID = lastSessionID
    self.vaultHostID = vaultHostID
    self.hostPublicKey = hostPublicKey
    self.hostIdentity = hostIdentity
    self.securePinned = securePinned
    self.relayProvider = relayProvider
    self.publicOrigin = publicOrigin
    self.routeId = routeId
    self.relayPin = relayPin
  }

  private enum CodingKeys: String, CodingKey {
    case id, alias, origin, relayOrigin, deviceID, pairedAt, lastUsedAt, lastSessionID, vaultHostID
    case hostPublicKey, hostIdentity, securePinned
    case relayProvider, publicOrigin, routeId, relayPin
  }

  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    id = try box.decode(String.self, forKey: .id)
    alias = try box.decode(String.self, forKey: .alias)
    origin = try box.decode(String.self, forKey: .origin)
    relayOrigin = try box.decodeIfPresent(String.self, forKey: .relayOrigin)
    deviceID = try box.decode(String.self, forKey: .deviceID)
    pairedAt = try box.decode(Date.self, forKey: .pairedAt)
    lastUsedAt = try box.decode(Date.self, forKey: .lastUsedAt)
    lastSessionID = try box.decodeIfPresent(String.self, forKey: .lastSessionID)
    vaultHostID = try box.decodeIfPresent(String.self, forKey: .vaultHostID) ?? ""
    hostPublicKey = try box.decodeIfPresent(String.self, forKey: .hostPublicKey)
    hostIdentity = try box.decodeIfPresent(String.self, forKey: .hostIdentity)
    securePinned = try box.decodeIfPresent(Bool.self, forKey: .securePinned) ?? false
    relayProvider = try box.decodeIfPresent(String.self, forKey: .relayProvider)
    publicOrigin = try box.decodeIfPresent(String.self, forKey: .publicOrigin)
    routeId = try box.decodeIfPresent(String.self, forKey: .routeId)
    relayPin = try box.decodeIfPresent(String.self, forKey: .relayPin)
  }

  public func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(id, forKey: .id)
    try box.encode(alias, forKey: .alias)
    try box.encode(origin, forKey: .origin)
    try box.encodeIfPresent(relayOrigin, forKey: .relayOrigin)
    try box.encode(deviceID, forKey: .deviceID)
    try box.encode(pairedAt, forKey: .pairedAt)
    try box.encode(lastUsedAt, forKey: .lastUsedAt)
    try box.encodeIfPresent(lastSessionID, forKey: .lastSessionID)
    try box.encode(vaultHostID, forKey: .vaultHostID)
    try box.encodeIfPresent(hostPublicKey, forKey: .hostPublicKey)
    try box.encodeIfPresent(hostIdentity, forKey: .hostIdentity)
    if securePinned { try box.encode(true, forKey: .securePinned) }
    try box.encodeIfPresent(relayProvider, forKey: .relayProvider)
    try box.encodeIfPresent(publicOrigin, forKey: .publicOrigin)
    try box.encodeIfPresent(routeId, forKey: .routeId)
    try box.encodeIfPresent(relayPin, forKey: .relayPin)
  }
}

extension PairedHost {
  public var hasRelayBindingMetadata: Bool {
    relayProvider != nil || publicOrigin != nil || routeId != nil || relayPin != nil
  }
  public var standaloneGroup: StandaloneBindingGroup {
    StandaloneRelay.bindingGroup(
      provider: relayProvider, publicOrigin: publicOrigin,
      routeId: routeId, pin: relayPin)
  }
  public var standaloneLANOrigin: URL? {
    guard standaloneGroup.binding != nil else { return nil }
    guard let lan = StandaloneRelay.normalizeLANHint(origin) else { return nil }
    return URL(string: lan)
  }
  public var standaloneBinding: StandaloneRelayBinding? {
    guard let base = standaloneGroup.binding else { return nil }
    return base.with(lanHint: standaloneLANOrigin?.absoluteString)
  }
  // The configured relay origin for UI and global mirror keys; never a LAN hint.
  public var configuredRelayOriginString: String? {
    standaloneBinding?.publicOrigin
  }
}

extension PairedHost {
  public static func mintID() -> String { String(format: "h-%08x", UInt32.random(in: UInt32.min...UInt32.max)) }
  public static func defaultAlias(forOrigin origin: String) -> String {
    let trimmed = origin.trimmingCharacters(in: .whitespacesAndNewlines)
    if let host = URL(string: trimmed)?.host, !host.isEmpty { return host }
    return trimmed.isEmpty ? "Host" : trimmed
  }
}
