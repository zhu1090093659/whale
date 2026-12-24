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
  public init(
    id: String,
    alias: String,
    origin: String,
    relayOrigin: String? = nil,
    deviceID: String,
    pairedAt: Date,
    lastUsedAt: Date,
    lastSessionID: String? = nil,
    vaultHostID: String = ""
  ) {
    self.id = id; self.alias = alias; self.origin = origin; self.relayOrigin = relayOrigin; self.deviceID = deviceID
    self.pairedAt = pairedAt; self.lastUsedAt = lastUsedAt; self.lastSessionID = lastSessionID
    self.vaultHostID = vaultHostID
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
