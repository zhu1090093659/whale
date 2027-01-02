import CryptoKit
import Foundation
import Security

public struct PairingSnapshot: Sendable, Equatable {
  public let origin: URL
  public let deviceToken, deviceID: String
  public let savedAt: Date
  public let hostPublicKey: String?
  public let hostIdentity: String?
  public init(origin: URL, deviceToken: String, deviceID: String, savedAt: Date, hostPublicKey: String? = nil, hostIdentity: String? = nil) {
    self.origin = origin; self.deviceToken = deviceToken; self.deviceID = deviceID; self.savedAt = savedAt
    self.hostPublicKey = hostPublicKey; self.hostIdentity = hostIdentity
  }
}

public struct PairingEntry: Sendable, Equatable {
  public let hostID, token, deviceID: String
  public let origin: URL
  public let relayOrigin: URL?
  public let alias: String?
  public let savedAt: Date
  public let hostPublicKey: String?
  public let hostIdentity: String?
  public let securePinned: Bool
  public let relayProvider: String?
  public let publicOrigin: String?
  public let routeId: String?
  public let relayPin: String?
  public init(
    hostID: String, origin: URL, relayOrigin: URL? = nil, token: String, deviceID: String,
    alias: String? = nil, savedAt: Date, hostPublicKey: String? = nil, hostIdentity: String? = nil,
    securePinned: Bool = false, relayProvider: String? = nil,
    publicOrigin: String? = nil, routeId: String? = nil, relayPin: String? = nil
  ) {
    self.hostID = hostID; self.origin = origin; self.relayOrigin = relayOrigin; self.token = token
    self.deviceID = deviceID; self.alias = alias; self.savedAt = savedAt
    self.hostPublicKey = hostPublicKey; self.hostIdentity = hostIdentity; self.securePinned = securePinned
    self.relayProvider = relayProvider; self.publicOrigin = publicOrigin
    self.routeId = routeId; self.relayPin = relayPin
  }
  public var relayGroup: StandaloneBindingGroup {
    StandaloneRelay.bindingGroup(
      provider: relayProvider, publicOrigin: publicOrigin,
      routeId: routeId, pin: relayPin)
  }
}

public struct PairingVaultHostRecord: Codable, Equatable, Sendable {
  public let hostID, ciphertext, nonce, keyID: String
  public let updatedAt: Date
  public init(hostID: String, ciphertext: String, nonce: String, keyID: String, updatedAt: Date) {
    self.hostID = hostID; self.ciphertext = ciphertext; self.nonce = nonce; self.keyID = keyID; self.updatedAt = updatedAt
  }
  private enum CodingKeys: String, CodingKey { case hostID = "hostId", ciphertext, nonce, keyID = "keyId", updatedAt }
}

public struct VaultRestoreReport: Sendable, Equatable {
  public let entries: [PairingEntry]
  public let failures: [VaultRestoreFailure]
  public init(entries: [PairingEntry], failures: [VaultRestoreFailure]) { self.entries = entries; self.failures = failures }
}

public struct VaultRestoreFailure: Sendable, Equatable {
  public let hostID: String
  public let reason: PairingVaultError
  public init(hostID: String, reason: PairingVaultError) { self.hostID = hostID; self.reason = reason }
}

public protocol PairingVaultTransport: Sendable {
  func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws
  func fetchVault() async throws -> PairingVaultRecord?
  func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws
  func fetchVaults() async throws -> [PairingVaultHostRecord]
  func deleteVault(hostID: String) async throws
}

extension PairingVaultTransport {
  public func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws { throw PairingVaultError.hostRoutesUnavailable }
  public func fetchVaults() async throws -> [PairingVaultHostRecord] { throw PairingVaultError.hostRoutesUnavailable }
  public func deleteVault(hostID: String) async throws { throw PairingVaultError.hostRoutesUnavailable }
}

extension AccountAPI: PairingVaultTransport {}

public enum PairingVaultError: Error, Sendable, Equatable, LocalizedError {
  case keyMissing, badKeyLength(Int), authenticationFailed, keyMismatch(String), malformedRecord(String)
  case invalidHostID(String), hostRoutesUnavailable, keychain(String, OSStatus), keyGeneration(OSStatus)
  public var errorDescription: String? {
    switch self {
    case .keyMissing: "Pair again on this phone."
    case .badKeyLength: "Pair again on this phone; its saved key is damaged."
    case .authenticationFailed: "Pair again on this phone; the saved pairing couldn't be verified."
    case .keyMismatch: "Pair again on this phone; another phone paired since."
    case .malformedRecord: "Pair again on this phone; the saved pairing can't be read."
    case .invalidHostID: "This host can't be saved to the account; pair it again from here."
    case .hostRoutesUnavailable: "This build can't reach the hosts saved on the account."
    case .keychain(let op, let status): "\(op) failed: OSStatus \(status) (\(SecCopyErrorMessageString(status, nil) as String? ?? "unknown"))"
    case .keyGeneration(let status): "Could not generate a vault key: OSStatus \(status)."
    }
  }
}

public protocol VaultKeyStoring: Sendable {
  func loadKey() throws -> Data?
  func saveKey(_ key: Data) throws
  func deleteKey() throws
}

public protocol PairingDeletionStore: Sendable {
  func pendingDeletions() -> [PairingDeletion]
  func rememberDeletion(_ deletion: PairingDeletion)
  func clearDeletion(_ hostID: String)
}

public struct PairingDeletion: Sendable, Equatable, Codable {
  public let hostID: String
  public let rowCiphertext, accountID: String?
  public let deletedAt: Date
  public init(hostID: String, rowCiphertext: String?, accountID: String? = nil, deletedAt: Date) {
    self.hostID = hostID; self.rowCiphertext = rowCiphertext; self.accountID = accountID; self.deletedAt = deletedAt
  }
}

public struct UserDefaultsPairingDeletionStore: PairingDeletionStore {
  public static let key = "WhaleForgottenVaultRows"
  private let suiteName: String?
  public init(suiteName: String? = nil) { self.suiteName = suiteName }
  private var defaults: UserDefaults { suiteName.flatMap(UserDefaults.init(suiteName:)) ?? .standard }

  public func pendingDeletions() -> [PairingDeletion] {
    defaults.data(forKey: Self.key).flatMap { try? JSONDecoder().decode([PairingDeletion].self, from: $0) } ?? []
  }
  public func rememberDeletion(_ deletion: PairingDeletion) {
    guard !deletion.hostID.isEmpty else { return }
    var rows = pendingDeletions()
    guard !rows.contains(where: { $0.hostID == deletion.hostID }) else { return }
    rows.append(deletion)
    if let data = try? JSONEncoder().encode(rows) { defaults.set(data, forKey: Self.key) }
  }
  public func clearDeletion(_ hostID: String) {
    let rows = pendingDeletions()
    guard rows.contains(where: { $0.hostID == hostID }) else { return }
    let kept = rows.filter { $0.hostID != hostID }
    if kept.isEmpty { defaults.removeObject(forKey: Self.key) }
    else if let data = try? JSONEncoder().encode(kept) { defaults.set(data, forKey: Self.key) }
  }
}

public protocol PairingOriginStore: Sendable {
  func loadOrigin() -> String?
  func storeOrigin(_ origin: String)
}

public struct UserDefaultsOriginStore: PairingOriginStore {
  public static let key = "WhaleOrigin"
  private let suiteName: String?
  public init(suiteName: String? = nil) { self.suiteName = suiteName }
  private var defaults: UserDefaults { suiteName.flatMap(UserDefaults.init(suiteName:)) ?? .standard }
  public func loadOrigin() -> String? { defaults.string(forKey: Self.key) }
  public func storeOrigin(_ origin: String) { defaults.set(origin, forKey: Self.key) }
}

public actor PairingVault {
  public enum KeyState: Sendable, Equatable { case ready, missing }
  public static let keyAccount = "pairing-vault-key", keyByteCount = 32, keyIDByteCount = 4
  static let hostIDMaxLength = 40

  private let transport: any PairingVaultTransport
  private let keys: any VaultKeyStoring
  private let credentials: any DeviceCredentialVault
  private let origins: any PairingOriginStore
  private let deletions: any PairingDeletionStore
  private let accountScope: @Sendable () async -> String?
  private let now: @Sendable () -> Date

  public init(
    transport: any PairingVaultTransport, keys: any VaultKeyStoring = SynchronizableVaultKeyStore(),
    credentials: any DeviceCredentialVault = SecretStore(service: SecretStore.appService),
    origins: any PairingOriginStore = UserDefaultsOriginStore(),
    deletions: any PairingDeletionStore = UserDefaultsPairingDeletionStore(),
    accountScope: @escaping @Sendable () async -> String? = { nil },
    now: @escaping @Sendable () -> Date = { Date() }
  ) {
    self.transport = transport; self.keys = keys; self.credentials = credentials; self.origins = origins
    self.deletions = deletions; self.accountScope = accountScope; self.now = now
  }

  public func keyState() -> KeyState { ((try? keys.loadKey())?.isEmpty == false) ? .ready : .missing }

  private func sealPayload(_ payload: VaultPayload) throws -> VaultCipher.Sealed {
    try VaultCipher.seal(try JSONEncoder().encode(payload), key: try keyForSaving())
  }

  public func save(origin: URL, token: String, deviceID: String, hostPublicKey: String? = nil, hostIdentity: String? = nil, securePinned: Bool = false) async throws {
    let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { throw PairingVaultError.malformedRecord("empty device token") }
    let sealed = try sealPayload(VaultPayload(hostId: "", origin: origin.absoluteString, relayOrigin: nil, alias: nil, deviceToken: trimmed, deviceId: deviceID, savedAt: Int64(now().timeIntervalSince1970), hostPublicKey: hostPublicKey, hostIdentity: hostIdentity, securePinned: securePinned))
    try await transport.uploadVault(ciphertext: sealed.ciphertext.base64EncodedString(), nonce: sealed.nonce.base64EncodedString(), keyID: sealed.keyID)
  }

  public func restore() async throws -> PairingSnapshot? {
    guard let record = try await transport.fetchVault() else { return nil }
    let payload = try openPayload(keyID: record.keyID, ciphertext: record.ciphertext, nonce: record.nonce, key: try openingKey())
    guard let origin = URL(string: payload.origin) else { throw PairingVaultError.malformedRecord("origin is not a URL") }
    try credentials.saveDeviceToken(payload.deviceToken, deviceID: payload.deviceId)
    origins.storeOrigin(payload.origin)
    return PairingSnapshot(origin: origin, deviceToken: payload.deviceToken, deviceID: payload.deviceId, savedAt: Date(timeIntervalSince1970: TimeInterval(payload.savedAt)), hostPublicKey: payload.hostPublicKey, hostIdentity: payload.hostIdentity)
  }

  public func save(_ entry: PairingEntry) async throws {
    let trimmed = entry.token.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { throw PairingVaultError.malformedRecord("empty device token") }
    guard Self.isServableHostID(entry.hostID) else { throw PairingVaultError.invalidHostID(entry.hostID) }
    // A partial or unknown standalone group is never rewritten as a legacy vault row.
    guard entry.relayGroup != .invalid else {
      throw PairingVaultError.malformedRecord("incomplete relay binding")
    }
    let sealed = try sealPayload(VaultPayload(
      hostId: entry.hostID, origin: entry.origin.absoluteString,
      relayOrigin: entry.relayOrigin?.absoluteString, alias: entry.alias,
      deviceToken: trimmed, deviceId: entry.deviceID,
      savedAt: Int64(entry.savedAt.timeIntervalSince1970),
      hostPublicKey: entry.hostPublicKey, hostIdentity: entry.hostIdentity,
      securePinned: entry.securePinned, relayProvider: entry.relayProvider,
      publicOrigin: entry.publicOrigin, routeId: entry.routeId, relayPin: entry.relayPin))
    try await transport.uploadVault(hostID: entry.hostID, ciphertext: sealed.ciphertext.base64EncodedString(), nonce: sealed.nonce.base64EncodedString(), keyID: sealed.keyID)
  }

  public func restoreAll() async throws -> [PairingEntry] { try await restoreReport().entries }

  public func restoreReport() async throws -> VaultRestoreReport {
    let records = try await transport.fetchVaults()
    guard !records.isEmpty else { return VaultRestoreReport(entries: [], failures: []) }
    let remembered = deletions.pendingDeletions()
    let account: String? = remembered.isEmpty ? nil : await accountScope()
    let stale = records.filter { r in remembered.contains { PairingVault.isStale(r, of: $0, account: account) } }
    for record in stale {
      if (try? await transport.deleteVault(hostID: record.hostID)) != nil { deletions.clearDeletion(record.hostID) }
    }
    let forgotten = Set(stale.map(\.hostID)), key = try openingKey()
    var entries: [PairingEntry] = [], failures: [VaultRestoreFailure] = []
    for record in records where !forgotten.contains(record.hostID) {
      do { entries.append(try entry(from: record, key: key)) }
      catch let error as PairingVaultError { failures.append(VaultRestoreFailure(hostID: record.hostID, reason: error)) }
    }
    return VaultRestoreReport(entries: entries, failures: failures)
  }

  static func isStale(_ record: PairingVaultHostRecord, of deletion: PairingDeletion, account: String?) -> Bool {
    guard record.hostID == deletion.hostID else { return false }
    let asked = deletion.accountID.flatMap { $0.isEmpty ? nil : $0 }
    let current = account.flatMap { $0.isEmpty ? nil : $0 }
    let sameAccount: Bool? = (asked != nil && current != nil) ? (asked == current) : nil
    guard sameAccount != false else { return false }
    if let claimed = deletion.rowCiphertext, !claimed.isEmpty { return record.ciphertext == claimed }
    return sameAccount == true
  }

  public func delete(hostID: String) async throws {
    guard Self.isServableHostID(hostID) else { throw PairingVaultError.invalidHostID(hostID) }
    let identity = (try? await transport.fetchVaults())?.first { $0.hostID == hostID }?.ciphertext
    do { try await transport.deleteVault(hostID: hostID); deletions.clearDeletion(hostID) }
    catch {
      deletions.rememberDeletion(PairingDeletion(hostID: hostID, rowCiphertext: identity, accountID: await accountScope(), deletedAt: now()))
      throw error
    }
  }

  private func openingKey() throws -> Data {
    guard let key = try keys.loadKey() else { throw PairingVaultError.keyMissing }
    guard key.count == Self.keyByteCount else { throw PairingVaultError.badKeyLength(key.count) }
    return key
  }

  private func openPayload(keyID: String, ciphertext: String, nonce: String, key: Data) throws -> VaultPayload {
    guard keyID == VaultCipher.keyID(key) else { throw PairingVaultError.keyMismatch(keyID) }
    guard let cBytes = Data(base64Encoded: ciphertext) else { throw PairingVaultError.malformedRecord("ciphertext is not base64") }
    guard let nBytes = Data(base64Encoded: nonce) else { throw PairingVaultError.malformedRecord("nonce is not base64") }
    let plaintext = try VaultCipher.open(ciphertext: cBytes, nonce: nBytes, key: key)
    do { return try JSONDecoder().decode(VaultPayload.self, from: plaintext) }
    catch { throw PairingVaultError.malformedRecord("plaintext is not the contract §6 JSON") }
  }

  private func entry(from record: PairingVaultHostRecord, key: Data) throws -> PairingEntry {
    let p = try openPayload(keyID: record.keyID, ciphertext: record.ciphertext, nonce: record.nonce, key: key)
    guard let origin = URL(string: p.origin) else { throw PairingVaultError.malformedRecord("origin is not a URL") }
    return PairingEntry(
      hostID: record.hostID, origin: origin, relayOrigin: p.relayOrigin.flatMap(URL.init(string:)),
      token: p.deviceToken, deviceID: p.deviceId, alias: p.alias.flatMap { $0.isEmpty ? nil : $0 },
      savedAt: Date(timeIntervalSince1970: TimeInterval(p.savedAt)),
      hostPublicKey: p.hostPublicKey, hostIdentity: p.hostIdentity, securePinned: p.securePinned,
      relayProvider: p.relayProvider, publicOrigin: p.publicOrigin,
      routeId: p.routeId, relayPin: p.relayPin)
  }

  static func isServableHostID(_ hostID: String) -> Bool {
    guard !hostID.isEmpty, hostID.utf16.count <= hostIDMaxLength else { return false }
    return hostID.unicodeScalars.allSatisfy {
      switch $0 { case "a"..."z", "A"..."Z", "0"..."9", "_", "-": true; default: false }
    }
  }

  private func keyForSaving() throws -> Data {
    if let existing = try keys.loadKey() {
      guard existing.count == Self.keyByteCount else { throw PairingVaultError.badKeyLength(existing.count) }
      return existing
    }
    var bytes = [UInt8](repeating: 0, count: Self.keyByteCount)
    let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
    guard status == errSecSuccess else { throw PairingVaultError.keyGeneration(status) }
    let key = Data(bytes)
    try keys.saveKey(key)
    return key
  }
}

private struct VaultPayload: Codable {
  let hostId, origin, deviceToken, deviceId: String
  let relayOrigin, alias: String?
  let savedAt: Int64
  let hostPublicKey, hostIdentity: String?
  let securePinned: Bool
  let relayProvider, publicOrigin, routeId, relayPin: String?
  private enum CodingKeys: String, CodingKey {
    case hostId, origin, relayOrigin, alias, deviceToken, deviceId, savedAt, hostPublicKey, hostIdentity, securePinned
    case relayProvider, publicOrigin, routeId, relayPin
  }
  init(
    hostId: String, origin: String, relayOrigin: String?, alias: String?, deviceToken: String, deviceId: String, savedAt: Int64,
    hostPublicKey: String? = nil, hostIdentity: String? = nil, securePinned: Bool = false,
    relayProvider: String? = nil, publicOrigin: String? = nil, routeId: String? = nil, relayPin: String? = nil
  ) {
    self.hostId = hostId; self.origin = origin; self.relayOrigin = relayOrigin; self.alias = alias
    self.deviceToken = deviceToken; self.deviceId = deviceId; self.savedAt = savedAt
    self.hostPublicKey = hostPublicKey; self.hostIdentity = hostIdentity; self.securePinned = securePinned
    self.relayProvider = relayProvider; self.publicOrigin = publicOrigin
    self.routeId = routeId; self.relayPin = relayPin
  }
  init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    hostId = try box.decodeIfPresent(String.self, forKey: .hostId) ?? ""
    origin = try box.decode(String.self, forKey: .origin)
    relayOrigin = try box.decodeIfPresent(String.self, forKey: .relayOrigin)
    alias = try box.decodeIfPresent(String.self, forKey: .alias)
    deviceToken = try box.decode(String.self, forKey: .deviceToken)
    deviceId = try box.decode(String.self, forKey: .deviceId)
    savedAt = try box.decode(Int64.self, forKey: .savedAt)
    hostPublicKey = try box.decodeIfPresent(String.self, forKey: .hostPublicKey)
    hostIdentity = try box.decodeIfPresent(String.self, forKey: .hostIdentity)
    securePinned = try box.decodeIfPresent(Bool.self, forKey: .securePinned) ?? false
    relayProvider = try box.decodeIfPresent(String.self, forKey: .relayProvider)
    publicOrigin = try box.decodeIfPresent(String.self, forKey: .publicOrigin)
    routeId = try box.decodeIfPresent(String.self, forKey: .routeId)
    relayPin = try box.decodeIfPresent(String.self, forKey: .relayPin)
  }
  func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(hostId, forKey: .hostId)
    try box.encode(origin, forKey: .origin)
    try box.encodeIfPresent(relayOrigin, forKey: .relayOrigin)
    try box.encodeIfPresent(alias, forKey: .alias)
    try box.encode(deviceToken, forKey: .deviceToken)
    try box.encode(deviceId, forKey: .deviceId)
    try box.encode(savedAt, forKey: .savedAt)
    try box.encodeIfPresent(hostPublicKey, forKey: .hostPublicKey)
    try box.encodeIfPresent(hostIdentity, forKey: .hostIdentity)
    if securePinned { try box.encode(true, forKey: .securePinned) }
    try box.encodeIfPresent(relayProvider, forKey: .relayProvider)
    try box.encodeIfPresent(publicOrigin, forKey: .publicOrigin)
    try box.encodeIfPresent(routeId, forKey: .routeId)
    try box.encodeIfPresent(relayPin, forKey: .relayPin)
  }
}

enum VaultCipher {
  static let nonceByteCount = 12, tagByteCount = 16
  struct Sealed { let ciphertext, nonce: Data; let keyID: String }
  static func keyID(_ key: Data) -> String { key.prefix(PairingVault.keyIDByteCount).map { String(format: "%02x", $0) }.joined() }
  static func seal(_ plaintext: Data, key: Data) throws -> Sealed {
    let nonce = AES.GCM.Nonce()
    let box: AES.GCM.SealedBox
    do { box = try AES.GCM.seal(plaintext, using: SymmetricKey(data: key), nonce: nonce) }
    catch { throw PairingVaultError.authenticationFailed }
    return Sealed(ciphertext: box.ciphertext + box.tag, nonce: nonce.withUnsafeBytes { Data($0) }, keyID: keyID(key))
  }
  static func open(ciphertext: Data, nonce: Data, key: Data) throws -> Data {
    guard nonce.count == nonceByteCount else { throw PairingVaultError.malformedRecord("nonce is \(nonce.count) bytes, not \(nonceByteCount)") }
    guard ciphertext.count > tagByteCount else { throw PairingVaultError.malformedRecord("ciphertext is shorter than one tag") }
    do {
      let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce), ciphertext: ciphertext.prefix(ciphertext.count - tagByteCount), tag: ciphertext.suffix(tagByteCount))
      return try AES.GCM.open(box, using: SymmetricKey(data: key))
    } catch { throw PairingVaultError.authenticationFailed }
  }
}

public struct SynchronizableVaultKeyStore: VaultKeyStoring {
  public let service, account: String
  private var secrets: SecretStore { SecretStore(service: service) }
  public init(service: String = SecretStore.appService, account: String = PairingVault.keyAccount) { self.service = service; self.account = account }
  private func mapKeychainError<T>(_ work: () throws -> T) throws -> T {
    do { return try work() } catch let err as SecretStoreError { throw PairingVaultError.keychain(err.operation, err.status) }
  }
  public func loadKey() throws -> Data? { try mapKeychainError { try secrets.load(account: account, synchronizable: true, dropEmpty: false) } }
  public func saveKey(_ key: Data) throws {
    guard key.count == PairingVault.keyByteCount else { throw PairingVaultError.badKeyLength(key.count) }
    try mapKeychainError { try secrets.save(key, account: account, accessible: kSecAttrAccessibleAfterFirstUnlock, synchronizable: true) }
  }
  public func deleteKey() throws { try mapKeychainError { try secrets.delete(account: account, synchronizable: true) } }
}
