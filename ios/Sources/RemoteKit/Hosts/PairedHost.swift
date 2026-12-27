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
    securePinned: Bool = false
  ) {
    self.id = id; self.alias = alias; self.origin = origin; self.relayOrigin = relayOrigin; self.deviceID = deviceID
    self.pairedAt = pairedAt; self.lastUsedAt = lastUsedAt; self.lastSessionID = lastSessionID
    self.vaultHostID = vaultHostID
    self.hostPublicKey = hostPublicKey
    self.hostIdentity = hostIdentity
    self.securePinned = securePinned
  }

  private enum CodingKeys: String, CodingKey {
    case id, alias, origin, relayOrigin, deviceID, pairedAt, lastUsedAt, lastSessionID, vaultHostID
    case hostPublicKey, hostIdentity, securePinned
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
