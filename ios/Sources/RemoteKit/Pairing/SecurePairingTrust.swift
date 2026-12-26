import CryptoKit
import Foundation

public struct HostTrustPin: Codable, Equatable, Sendable {
  public let hostIdentity: String
  public let hostPublicKey: String
  public let deviceID: String?
  public let securePinned: Bool

  public init?(hostPublicKey: String, hostIdentity: String? = nil, deviceID: String? = nil, securePinned: Bool = false) {
    guard let der = Base64URL.decode(hostPublicKey),
          (try? SecureSessionPrimitives.parseP256PublicKeySPKI(der)) != nil else { return nil }
    let computedIdentity = Base64URL.encode(Data(SHA256.hash(data: der)))
    if let hostIdentity, !hostIdentity.isEmpty, hostIdentity != computedIdentity { return nil }
    self.hostIdentity = computedIdentity
    self.hostPublicKey = hostPublicKey
    if let deviceID, !deviceID.isEmpty { self.deviceID = deviceID } else { self.deviceID = nil }
    self.securePinned = securePinned
  }

  public func with(deviceID: String? = nil, securePinned: Bool? = nil) -> HostTrustPin {
    HostTrustPin(
      hostPublicKey: hostPublicKey,
      hostIdentity: hostIdentity,
      deviceID: deviceID ?? self.deviceID,
      securePinned: securePinned ?? self.securePinned
    )!
  }

  private enum CodingKeys: String, CodingKey { case hostIdentity, hostPublicKey, deviceID, securePinned }

  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    let key = try box.decode(String.self, forKey: .hostPublicKey)
    let identity = try box.decodeIfPresent(String.self, forKey: .hostIdentity)
    guard let pin = HostTrustPin(
      hostPublicKey: key,
      hostIdentity: identity,
      deviceID: try box.decodeIfPresent(String.self, forKey: .deviceID),
      securePinned: try box.decodeIfPresent(Bool.self, forKey: .securePinned) ?? false
    ) else {
      throw DecodingError.dataCorruptedError(forKey: .hostPublicKey, in: box, debugDescription: "invalid host pin")
    }
    self = pin
  }
}

public protocol HostTrustStoring: Sendable {
  func load(deviceID: String?, hostIdentity: String?) -> HostTrustPin?
  func save(_ pin: HostTrustPin) throws
}

public final class InMemoryHostTrustStore: HostTrustStoring, @unchecked Sendable {
  private let lock = NSLock()
  private var pins: [String: HostTrustPin]

  public init(initial: [HostTrustPin] = []) {
    var map: [String: HostTrustPin] = [:]
    for pin in initial { map[pin.hostIdentity] = pin }
    pins = map
  }

  public func load(deviceID: String?, hostIdentity: String?) -> HostTrustPin? {
    lock.lock(); defer { lock.unlock() }
    return Self.select(from: Array(pins.values), deviceID: deviceID, hostIdentity: hostIdentity)
  }

  public func save(_ pin: HostTrustPin) throws {
    lock.lock(); defer { lock.unlock() }
    if let existing = pins[pin.hostIdentity] {
      let mergedPinned = existing.securePinned || pin.securePinned
      pins[pin.hostIdentity] = pin.with(deviceID: pin.deviceID ?? existing.deviceID, securePinned: mergedPinned)
    } else {
      pins[pin.hostIdentity] = pin
    }
  }

  static func select(from candidates: [HostTrustPin], deviceID: String?, hostIdentity: String?) -> HostTrustPin? {
    let filtered = candidates.filter { pin in
      if let hostIdentity, !hostIdentity.isEmpty, pin.hostIdentity != hostIdentity { return false }
      if let deviceID, !deviceID.isEmpty, let pinnedDevice = pin.deviceID, pinnedDevice != deviceID { return false }
      return true
    }
    let exactDevice = deviceID.flatMap { id in filtered.filter { $0.deviceID == id } } ?? []
    if !exactDevice.isEmpty { return exactDevice.sorted { $0.securePinned && !$1.securePinned }.first }
    if filtered.count == 1 { return filtered[0] }
    if let hostIdentity, !hostIdentity.isEmpty { return filtered.first }
    return nil
  }
}

public final class KeychainHostTrustStore: HostTrustStoring, @unchecked Sendable {
  public static let account = "secure-host-trust-pins-v1"
  private let lock = NSLock()
  private let secrets: SecretStore

  public init(service: String = SecretStore.appService) {
    secrets = SecretStore(service: service)
  }

  public func load(deviceID: String?, hostIdentity: String?) -> HostTrustPin? {
    lock.lock(); defer { lock.unlock() }
    guard let data = try? secrets.load(account: Self.account),
          let map = try? JSONDecoder().decode([String: HostTrustPin].self, from: data) else { return nil }
    return InMemoryHostTrustStore.select(from: Array(map.values), deviceID: deviceID, hostIdentity: hostIdentity)
  }

  public func save(_ pin: HostTrustPin) throws {
    lock.lock(); defer { lock.unlock() }
    var map = (try? secrets.load(account: Self.account)).flatMap { try? JSONDecoder().decode([String: HostTrustPin].self, from: $0) } ?? [:]
    if let existing = map[pin.hostIdentity] {
      map[pin.hostIdentity] = pin.with(deviceID: pin.deviceID ?? existing.deviceID, securePinned: existing.securePinned || pin.securePinned)
    } else {
      map[pin.hostIdentity] = pin
    }
    let data = try JSONEncoder().encode(map)
    try secrets.save(data, account: Self.account)
  }
}

public enum SecurePairingTrust {
  public static func hostPin(fromPairingCode raw: String) -> HostTrustPin? {
    let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { return nil }
    if let object = JSONValue.parse(text) {
      guard let key = object["hostPublicKey"]?.stringValue else { return nil }
      return HostTrustPin(hostPublicKey: key, hostIdentity: object["hostIdentity"]?.stringValue)
    }
    guard let url = URL(string: text), let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
          let key = components.queryItems?.first(where: { $0.name == "hostPublicKey" })?.value else { return nil }
    let identity = components.queryItems?.first(where: { $0.name == "hostIdentity" })?.value
    return HostTrustPin(hostPublicKey: key, hostIdentity: identity)
  }

  public static func hostPin(fromVerifiedBundle bundle: VerifiedRendezvousBundle, deviceID: String?, nowMs: Int64) throws -> HostTrustPin {
    guard bundle.bundleIsFresh(nowMs: nowMs) else { throw RendezvousBundleError.bundleExpired }
    guard Base64URL.encode(bundle.spkiDER) == bundle.hostPublicKey,
          let pin = HostTrustPin(hostPublicKey: bundle.hostPublicKey, hostIdentity: bundle.hostIdentity, deviceID: deviceID, securePinned: false) else {
      throw RendezvousBundleError.hostIdentityMismatch
    }
    return pin
  }

  public static func hostPin(fromBundleData data: Data, expectedHostIdentity: String, deviceID: String?, nowMs: Int64) throws -> HostTrustPin {
    let verified = try RendezvousBundleVerifier.verify(data: data, expectedHostIdentity: expectedHostIdentity, nowMs: nowMs)
    return try hostPin(fromVerifiedBundle: verified, deviceID: deviceID, nowMs: nowMs)
  }
}

public protocol RendezvousReadTokenStoring: Sendable {
  func load(forHostIdentity hostIdentity: String) -> RendezvousReadTokenGrant?
  func save(_ grant: RendezvousReadTokenGrant) throws
  func remove(forHostIdentity hostIdentity: String)
}

private struct StoredReadTokenGrant: Codable {
  let version: Int
  let hostIdentity: String
  let readToken: String
  let readTokenExpiresAt: Int64

  func validated(nowMs: Int64) -> RendezvousReadTokenGrant? {
    guard readTokenExpiresAt > nowMs else { return nil }
    return RendezvousReadTokenGrant(
      version: version, hostIdentity: hostIdentity, expectedHostIdentity: hostIdentity,
      readToken: readToken, readTokenExpiresAt: readTokenExpiresAt, nowMs: nowMs
    )
  }
}

public final class InMemoryRendezvousReadTokenStore: RendezvousReadTokenStoring, @unchecked Sendable {
  private let lock = NSLock()
  private var grants: [String: RendezvousReadTokenGrant] = [:]
  private let nowMs: @Sendable () -> Int64

  public init(nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
    self.nowMs = nowMs
  }

  public func load(forHostIdentity hostIdentity: String) -> RendezvousReadTokenGrant? {
    lock.lock(); defer { lock.unlock() }
    guard let grant = grants[hostIdentity], grant.readTokenExpiresAt > nowMs() else { return nil }
    return grant
  }

  public func save(_ grant: RendezvousReadTokenGrant) throws {
    lock.lock(); grants[grant.hostIdentity] = grant; lock.unlock()
  }

  public func remove(forHostIdentity hostIdentity: String) {
    lock.lock(); grants.removeValue(forKey: hostIdentity); lock.unlock()
  }
}

public final class KeychainRendezvousReadTokenStore: RendezvousReadTokenStoring, @unchecked Sendable {
  private let lock = NSLock()
  private let secrets: SecretStore
  private let nowMs: @Sendable () -> Int64

  public init(service: String = SecretStore.appService, nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
    self.secrets = SecretStore(service: service)
    self.nowMs = nowMs
  }

  public func load(forHostIdentity hostIdentity: String) -> RendezvousReadTokenGrant? {
    lock.lock(); defer { lock.unlock() }
    guard let data = try? secrets.load(account: account(for: hostIdentity)),
          let stored = try? JSONDecoder().decode(StoredReadTokenGrant.self, from: data),
          stored.hostIdentity == hostIdentity,
          let grant = stored.validated(nowMs: nowMs()) else { return nil }
    return grant
  }

  public func save(_ grant: RendezvousReadTokenGrant) throws {
    lock.lock(); defer { lock.unlock() }
    let stored = StoredReadTokenGrant(
      version: grant.version, hostIdentity: grant.hostIdentity,
      readToken: grant.readToken, readTokenExpiresAt: grant.readTokenExpiresAt
    )
    try secrets.save(try JSONEncoder().encode(stored), account: account(for: grant.hostIdentity))
  }

  public func remove(forHostIdentity hostIdentity: String) {
    lock.lock(); defer { lock.unlock() }
    try? secrets.delete(account: account(for: hostIdentity))
  }

  private func account(for hostIdentity: String) -> String { "rendezvous-read-token.\(hostIdentity)" }
}
