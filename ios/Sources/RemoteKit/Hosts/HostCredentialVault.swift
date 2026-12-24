import Foundation

public struct HostCredentialVault: DeviceCredentialVault {
  private let hostID: String?
  private let secrets: any HostSecretVault
  public init(
    hostID: String?,
    secrets: any HostSecretVault = SecretStore(service: SecretStore.appService)
  ) {
    let trimmed = hostID?.trimmingCharacters(in: .whitespacesAndNewlines)
    self.hostID = (trimmed?.isEmpty ?? true) ? nil : trimmed; self.secrets = secrets
  }
  public func loadDeviceToken() throws -> String? { try secrets.loadString(account: tokenAccount) }
  public func loadDeviceID() throws -> String? { try secrets.loadString(account: deviceIDAccount) }
  public func saveDeviceToken(_ token: String, deviceID: String) throws {
    try secrets.storeString(token, account: tokenAccount)
    if !deviceID.isEmpty { try secrets.storeString(deviceID, account: deviceIDAccount) }
  }
  public func forgetDeviceCredentials() throws {
    func attempt(_ work: () throws -> Void) -> (any Error)? {
      do {
        try work()
        return nil
      } catch { return error }
    }
    let token = attempt { try secrets.removeString(account: tokenAccount) }
    let id = attempt { try secrets.removeString(account: deviceIDAccount) }
    if let failure = token ?? id { throw failure }
  }
  private var tokenAccount: String { hostID.map { "device-token.\($0)" } ?? SecretStore.deviceTokenAccount }
  private var deviceIDAccount: String { hostID.map { "device-id.\($0)" } ?? SecretStore.deviceIDAccount }
}

public enum HostQuotaError: Error, Sendable, Equatable, LocalizedError {
  case needsSubscription(limit: Int)
  public var errorDescription: String? {
    switch self {
    case .needsSubscription(let limit):
      let hosts = limit == 1 ? "host" : "hosts"
      return "This plan keeps \(limit) \(hosts). Subscribe to add another Mac to this phone."
    }
  }
}

public final class PairingHandshakeVault: DeviceCredentialVault, @unchecked Sendable {
  private let lock = NSLock()
  private var token: String?
  private var deviceID: String?
  public init() {}
  public func loadDeviceToken() throws -> String? {
    lock.withLock { token }
  }
  public func loadDeviceID() throws -> String? {
    lock.withLock { deviceID }
  }
  public func saveDeviceToken(_ token: String, deviceID: String) throws {
    lock.withLock { self.token = token; self.deviceID = deviceID }
  }
  public func forgetDeviceCredentials() throws {
    lock.withLock {
      token = nil; deviceID = nil
    }
  }
}

extension PairedHost {
  public static func mintVaultHostID() -> String {
    String(format: "vh-%08x", UInt32.random(in: UInt32.min...UInt32.max))
  }
}
