import Foundation

public protocol HostSecretVault: Sendable {
  func loadString(account: String) throws -> String?
  func storeString(_ value: String, account: String) throws
  func removeString(account: String) throws
}

extension SecretStore: HostSecretVault {
  public func storeString(_ value: String, account: String) throws { try save(value, account: account) }
  public func removeString(account: String) throws { try delete(account: account) }
}

public enum HostLedgerError: Error, Sendable, Equatable, LocalizedError {
  case emptyToken, emptyID
  case invalidDeviceID
  case credentialRollbackFailed
  case unknownHost(String)
  public var errorDescription: String? {
    switch self {
    case .emptyToken: return "This pairing came back without a token."
    case .emptyID: return "This host has no local id to keep its credential under."
    case .invalidDeviceID: return "This pairing came back without a confirmed device identity."
    case .credentialRollbackFailed: return "A credential write failed and the previous credential could not be fully restored. The host record and active host were not changed."
    case .unknownHost: return "That host is no longer saved on this phone."
    }
  }
}

public struct HostLedger: Sendable {
  static let hostsKey = "WhalePairedHosts"
  static let activeIDKey = "WhaleActiveHostID"
  static let hostTagsKey = "WhaleHostTags"
  private let suiteName: String?
  private let secrets: any HostSecretVault
  private let origins: any PairingOriginStore
  private let now: @Sendable () -> Date
  public init(
    suiteName: String? = nil,
    secrets: any HostSecretVault = SecretStore(service: SecretStore.appService),
    origins: (any PairingOriginStore)? = nil,
    now: @escaping @Sendable () -> Date = { Date() }
  ) {
    self.suiteName = suiteName; self.secrets = secrets
    self.origins = origins ?? UserDefaultsOriginStore(suiteName: suiteName); self.now = now
    adoptLegacyPairing()
  }

  // MARK: - What this phone remembers
  public var hosts: [PairedHost] { Self.ordered(stored) }
  public var activeID: String? {
    guard let id = defaults.string(forKey: Self.activeIDKey), !id.isEmpty else { return nil }
    return stored.contains { $0.id == id } ? id : nil
  }
  public var active: PairedHost? {
    guard let activeID else { return nil }
    return stored.first { $0.id == activeID }
  }
  public func host(id: String) -> PairedHost? {
    stored.first { $0.id == id }
  }
  public func token(for id: String) throws -> String? { try secrets.loadString(account: Self.tokenAccount(id)) }

  // MARK: - Bridge hostTag → local PairedHost.id mapping
  public func recordHostTag(_ tag: String?, for id: String) {
    let cleanID = id.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanID.isEmpty else { return }
    var map = hostTags
    let cleanTag = tag?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if cleanTag.isEmpty {
      guard map.removeValue(forKey: cleanID) != nil else { return }
    } else {
      guard cleanTag.count <= 128, map[cleanID] != cleanTag else { return }
      map[cleanID] = cleanTag
    }
    writeHostTags(map)
  }
  public func hostTag(for id: String) -> String? { hostTags[id] }
  public func hostID(forTag tag: String) -> String? {
    let clean = tag.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !clean.isEmpty else { return nil }
    let matches = hostTags.compactMap { key, value in value == clean ? key : nil }
    return matches.count == 1 ? matches[0] : nil
  }
  private var hostTags: [String: String] {
    guard let data = defaults.data(forKey: Self.hostTagsKey),
          let decoded = try? JSONDecoder().decode([String: String].self, from: data) else { return [:] }
    return decoded
  }
  private func writeHostTags(_ map: [String: String]) {
    guard let data = try? JSONEncoder().encode(map) else { return }
    defaults.set(data, forKey: Self.hostTagsKey)
  }
  // MARK: - The four things the app does to the list
  public func add(_ host: PairedHost, token: String, activate: Bool = true) throws {
    let bearer = token.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !bearer.isEmpty else { throw HostLedgerError.emptyToken }
    let id = host.id.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !id.isEmpty else { throw HostLedgerError.emptyID }
    var record = host
    record.id = id
    var rows = stored
    let wanted = record.alias.trimmingCharacters(in: .whitespacesAndNewlines)
    record.alias = Self.uniqueAlias(
      wanted.isEmpty ? PairedHost.defaultAlias(forOrigin: record.origin) : wanted,
      among: rows,
      excluding: id)
    try secrets.storeString(bearer, account: Self.tokenAccount(id))
    if !record.deviceID.isEmpty { try secrets.storeString(record.deviceID, account: Self.deviceIDAccount(id)) }
    if let index = rows.firstIndex(where: { $0.id == id }) {
      rows[index] = record
    } else { rows.append(record) }
    persist(rows)
    if activate { makeActive(id, origin: record.origin) }
  }

  // Standalone-only incremental commit. Unlike add(_:token:), writes device identity before token,
  // compensates both Keychain items back to their exact prior values if either write fails, never
  // persists row metadata on failure, and leaves activeID unchanged unless makeActive is true so
  // callers can switch stores before flipping activeID.
  public func addStandalone(_ host: PairedHost, token: String, makeActive: Bool = false) throws {
    let bearer = token.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !bearer.isEmpty else { throw HostLedgerError.emptyToken }
    let id = host.id.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !id.isEmpty else { throw HostLedgerError.emptyID }
    let device = host.deviceID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !device.isEmpty, device != "unknown" else { throw HostLedgerError.invalidDeviceID }
    guard case .valid = host.standaloneGroup else { throw StandaloneRelayError.incompleteBinding }

    var record = host
    record.id = id
    record.deviceID = device
    let tokenKey = Self.tokenAccount(id)
    let deviceKey = Self.deviceIDAccount(id)

    let priorToken = try secrets.loadString(account: tokenKey)
    let priorDevice = try secrets.loadString(account: deviceKey)

    var deviceWritten = false
    var tokenWritten = false
    do {
      try secrets.storeString(device, account: deviceKey)
      deviceWritten = true
      try secrets.storeString(bearer, account: tokenKey)
      tokenWritten = true
    } catch {
      let original = error
      var rollbackFailed = false
      if tokenWritten {
        do {
          if let priorToken { try secrets.storeString(priorToken, account: tokenKey) }
          else { try secrets.removeString(account: tokenKey) }
        } catch { rollbackFailed = true }
      }
      if deviceWritten {
        do {
          if let priorDevice { try secrets.storeString(priorDevice, account: deviceKey) }
          else { try secrets.removeString(account: deviceKey) }
        } catch { rollbackFailed = true }
      }
      if rollbackFailed { throw HostLedgerError.credentialRollbackFailed }
      throw original
    }

    var rows = stored
    let wanted = record.alias.trimmingCharacters(in: .whitespacesAndNewlines)
    record.alias = Self.uniqueAlias(
      wanted.isEmpty ? PairedHost.defaultAlias(forOrigin: record.origin) : wanted,
      among: rows, excluding: id)
    if let index = rows.firstIndex(where: { $0.id == id }) {
      rows[index] = record
    } else {
      rows.append(record)
    }
    persist(rows)
    if makeActive { self.makeActive(id, origin: record.origin) }
  }

  public func setActive(_ id: String) throws {
    var rows = stored
    guard let index = rows.firstIndex(where: { $0.id == id }) else { throw HostLedgerError.unknownHost(id) }
    rows[index].lastUsedAt = now()
    persist(rows)
    makeActive(id, origin: rows[index].origin)
  }
  public func updateOrigin(_ origin: String, for id: String) {
    let clean = origin.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !clean.isEmpty else { return }
    var rows = stored
    guard let index = rows.firstIndex(where: { $0.id == id }) else { return }
    // Standalone bindings change only by re-importing/scanning a confirmed binding, never by a bare URL.
    guard !rows[index].hasRelayBindingMetadata else { return }
    rows[index].origin = clean
    if let relay = rows[index].relayOrigin.flatMap(OriginFailover.normaliseOrigin),
       let next = OriginFailover.normaliseOrigin(clean),
       !OriginFailover.sameDialHost(relay, next) {
      rows[index].relayOrigin = nil
    }
    persist(rows)
    if activeID == id { origins.storeOrigin(clean) }
  }
  public func rename(_ id: String, to alias: String) {
    let wanted = alias.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !wanted.isEmpty else { return }
    var rows = stored
    guard let index = rows.firstIndex(where: { $0.id == id }) else { return }
    rows[index].alias = Self.uniqueAlias(wanted, among: rows, excluding: id)
    persist(rows)
  }
  public func forget(_ id: String) throws {
    var rows = stored
    guard let index = rows.firstIndex(where: { $0.id == id }) else { return }
    var failure: (any Error)?
    for account in [Self.tokenAccount(id), Self.deviceIDAccount(id)] {
      do { try secrets.removeString(account: account) } catch { failure = failure ?? error }
    }
    if let failure { throw failure }
    let wasActive = activeID == id
    rows.remove(at: index)
    persist(rows)
    recordHostTag(nil, for: id)
    guard wasActive else { return }
    if let next = Self.ordered(rows).first {
      makeActive(next.id, origin: next.origin)
    } else { defaults.removeObject(forKey: Self.activeIDKey) }
  }
  public func recordLanding(sessionID: String?, for id: String) {
    var rows = stored
    guard let index = rows.firstIndex(where: { $0.id == id }) else { return }
    let landing = sessionID.flatMap { $0.isEmpty ? nil : $0 }
    guard rows[index].lastSessionID != landing else { return }
    rows[index].lastSessionID = landing
    persist(rows)
  }

  public func updateSecurityPin(
    for id: String,
    hostPublicKey: String? = nil,
    hostIdentity: String? = nil,
    securePinned: Bool? = nil
  ) {
    var rows = stored
    guard let index = rows.firstIndex(where: { $0.id == id }) else { return }
    if let hostIdentity, !hostIdentity.isEmpty {
      if let existing = rows[index].hostIdentity, !existing.isEmpty, existing != hostIdentity { return }
      rows[index].hostIdentity = hostIdentity
    }
    if let hostPublicKey, !hostPublicKey.isEmpty {
      let targetIdentity = (hostIdentity?.isEmpty == false ? hostIdentity : rows[index].hostIdentity)
      guard HostTrustPin(hostPublicKey: hostPublicKey, hostIdentity: targetIdentity) != nil else { return }
      rows[index].hostPublicKey = hostPublicKey
    }
    if let securePinned { rows[index].securePinned = rows[index].securePinned || securePinned }
    persist(rows)
  }

  // MARK: - The single-pairing build's one host
  private func adoptLegacyPairing() {
    guard stored.isEmpty else { return }
    guard let origin = origins.loadOrigin()?.trimmingCharacters(in: .whitespacesAndNewlines),
          !origin.isEmpty
    else { return }
    guard let token = legacyString(SecretStore.deviceTokenAccount), !token.isEmpty else { return }
    let legacyDeviceID = legacyString(SecretStore.deviceIDAccount) ?? ""
    let id = PairedHost.mintID()
    guard (try? secrets.storeString(token, account: Self.tokenAccount(id))) != nil else { return }
    if !legacyDeviceID.isEmpty { try? secrets.storeString(legacyDeviceID, account: Self.deviceIDAccount(id)) }
    let stamp = now()
    let host = PairedHost(
      id: id,
      alias: PairedHost.defaultAlias(forOrigin: origin),
      origin: origin,
      deviceID: legacyDeviceID,
      pairedAt: stamp,
      lastUsedAt: stamp)
    persist([host])
    defaults.set(id, forKey: Self.activeIDKey)
  }

  // MARK: - The store
  private var defaults: UserDefaults {
    guard let suiteName, let suite = UserDefaults(suiteName: suiteName) else { return .standard }
    return suite
  }
  private var stored: [PairedHost] {
    guard let data = defaults.data(forKey: Self.hostsKey) else { return [] }
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .secondsSince1970
    return (try? decoder.decode([PairedHost].self, from: data)) ?? []
  }
  private func persist(_ hosts: [PairedHost]) {
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .secondsSince1970; encoder.outputFormatting = [.sortedKeys]
    guard let data = try? encoder.encode(hosts) else { return }
    defaults.set(data, forKey: Self.hostsKey)
  }
  private func makeActive(_ id: String, origin: String) {
    defaults.set(id, forKey: Self.activeIDKey)
    let mirror = stored.first(where: { $0.id == id })?.configuredRelayOriginString ?? origin
    origins.storeOrigin(mirror)
  }
  private static func ordered(_ hosts: [PairedHost]) -> [PairedHost] {
    hosts.sorted { left, right in
      if left.lastUsedAt != right.lastUsedAt { return left.lastUsedAt > right.lastUsedAt }
      return left.id < right.id
    }
  }
  private static func uniqueAlias(
    _ wanted: String,
    among rows: [PairedHost],
    excluding id: String
  ) -> String {
    let taken = Set(rows.filter { $0.id != id }.map(\.alias))
    guard taken.contains(wanted) else { return wanted }
    var index = 2
    while taken.contains("\(wanted) \(index)") { index += 1 }
    return "\(wanted) \(index)"
  }
  private func legacyString(_ account: String) -> String? {
    do { return try secrets.loadString(account: account) } catch { return nil }
  }
  private static func tokenAccount(_ id: String) -> String { "device-token.\(id)" }
  private static func deviceIDAccount(_ id: String) -> String { "device-id.\(id)" }
}
