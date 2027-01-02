import CryptoKit
import Foundation
import Security
import Testing
@testable import RemoteKit

private extension PairingInputClassification {
  var isInvalid: Bool {
    if case .invalidStandalone = self { return true }
    return false
  }
}

private let srRouteA = "AAAAAAAAAAAAAAAAAAAAAA" // 22 base64url chars, 16 bytes 'zero'
private let srRouteB = Base64URL.encode(Data(repeating: 0x11, count: 16))
private let srRouteC = "CCCCCCCCCCCCCCCCCCCCCC"

private func srPinString(seed: UInt8 = 7) -> String {
  Base64URL.encode(Data(repeating: seed, count: 32))
}

private final class SRMemorySecrets: HostSecretVault, @unchecked Sendable {
  private let lock = NSLock()
  private var values: [String: String] = [:]
  func loadString(account: String) throws -> String? { lock.withLock { values[account] } }
  func storeString(_ value: String, account: String) throws { lock.withLock { values[account] = value } }
  func removeString(account: String) throws { lock.withLock { values[account] = nil } }
}

private final class SRFlakySecrets: HostSecretVault, @unchecked Sendable {
  struct InjectedError: Error, Equatable {}
  private let lock = NSLock()
  private var values: [String: String] = [:]
  private var failingStoreCalls: Set<Int> = []
  private var failingRemoveAccounts: Set<String> = []
  private var storeCalls = 0

  func configure(failStoreCalls: Set<Int> = [], failRemoveAccounts: Set<String> = []) {
    lock.withLock {
      self.failingStoreCalls = failStoreCalls
      self.failingRemoveAccounts = failRemoveAccounts
      storeCalls = 0
    }
  }
  func raw(_ account: String) -> String? { lock.withLock { values[account] } }
  func storeCallTotal() -> Int { lock.withLock { storeCalls } }

  func loadString(account: String) throws -> String? { lock.withLock { values[account] } }
  func storeString(_ value: String, account: String) throws {
    try lock.withLock {
      storeCalls += 1
      if failingStoreCalls.contains(storeCalls) { throw InjectedError() }
      values[account] = value
    }
  }
  func removeString(account: String) throws {
    try lock.withLock {
      if failingRemoveAccounts.contains(account) { throw InjectedError() }
      values[account] = nil
    }
  }
}

private final class SRMemoryKeys: VaultKeyStoring, @unchecked Sendable {
  private let lock = NSLock()
  private var key: Data? = Data(repeating: 0x42, count: 32)
  func loadKey() throws -> Data? { lock.withLock { key } }
  func saveKey(_ key: Data) throws { lock.withLock { self.key = key } }
  func deleteKey() throws { lock.withLock { key = nil } }
}

private final class SRMemoryVaultTransport: PairingVaultTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var rows: [String: PairingVaultHostRecord] = [:]
  private var legacy: PairingVaultRecord?

  func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws {
    lock.withLock {
      legacy = PairingVaultRecord(ciphertext: ciphertext, nonce: nonce, keyID: keyID, updatedAt: Date())
    }
  }
  func fetchVault() async throws -> PairingVaultRecord? { lock.withLock { legacy } }
  func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws {
    lock.withLock {
      rows[hostID] = PairingVaultHostRecord(
        hostID: hostID, ciphertext: ciphertext, nonce: nonce, keyID: keyID, updatedAt: Date())
    }
  }
  func fetchVaults() async throws -> [PairingVaultHostRecord] {
    lock.withLock { rows.values.sorted { $0.hostID < $1.hostID } }
  }
  func deleteVault(hostID: String) async throws { lock.withLock { rows[hostID] = nil } }
  func ciphertext(for hostID: String) -> String? { lock.withLock { rows[hostID]?.ciphertext } }
}

private func srHost(
  id: String, routeId: String?, origin: String = "wss://relay.example.org:8848",
  relayProvider: String? = StandaloneRelay.provider,
  publicOrigin: String? = "wss://relay.example.org:8848",
  pin: String? = nil, deviceID: String = "dev-1"
) -> PairedHost {
  let stamp = Date(timeIntervalSince1970: 1_780_000_000)
  return PairedHost(
    id: id, alias: id, origin: origin, relayOrigin: publicOrigin,
    deviceID: deviceID, pairedAt: stamp, lastUsedAt: stamp,
    vaultHostID: "vh-\(id)", relayProvider: relayProvider,
    publicOrigin: publicOrigin, routeId: routeId, relayPin: pin)
}

@Suite("Standalone relay contract (§46): origin, QR, ledger, vault, TLS and candidates")
struct StandaloneRelayTests {
  @Test func publicOriginCanonicalizationAndRejections() {
    #expect(StandaloneRelay.normalizePublicOrigin("wss://Relay.Example.ORG:443") == "wss://relay.example.org")
    #expect(StandaloneRelay.normalizePublicOrigin("wss://relay.example.org:8848") == "wss://relay.example.org:8848")
    #expect(StandaloneRelay.normalizePublicOrigin("wss://203.0.113.10:8848") == "wss://203.0.113.10:8848")
    #expect(StandaloneRelay.normalizePublicOrigin("wss://[2001:0db8:0:0:0:0:0:1]:8848") == "wss://[2001:db8::1]:8848")
    #expect(StandaloneRelay.normalizePublicOrigin("wss://xn--bcher-kva.example") == "wss://xn--bcher-kva.example")
    // Suffix boundary: only official domains and their subdomains are banned.
    #expect(StandaloneRelay.normalizePublicOrigin("wss://notdsh-market.com") == "wss://notdsh-market.com")
    #expect(StandaloneRelay.normalizePublicOrigin("wss://example.org:0") == nil)
    #expect(StandaloneRelay.normalizePublicOrigin("wss://example.org:08848") == nil)
    #expect(!StandaloneRelay.isValidRouteId("BBBBBBBBBBBBBBBBBBBBBB")) // non-zero pad bits
    #expect(!StandaloneRelay.isValidToken("has space"))

    let rejected = [
      "wss://dsh-market.com", "wss://a.dsh-market.com", "wss://relay.chatwithai.icu",
      "wss://x.relay.chatwithai.icu:8848", "wss://127.0.0.1:8848", "wss://127.1.2.3",
      "wss://[::1]:8848", "wss://0.0.0.0:8848", "wss://[::]:8848",
      "wss://[::ffff:127.0.0.1]:8848", "wss://[fe80::1%25en0]:8848",
      "wss://[2001:db8::1%eth0]:8848", "wss://*.example.com", "wss://relay.*.com",
      "wss://user:pw@relay.example.org", "wss://relay.example.org/",
      "wss://relay.example.org/ios/v1", "wss://relay.example.org?x=1",
      "wss://relay.example.org#f", "ws://relay.example.org", "https://relay.example.org",
      "wss://localhost:8848", "wss://singlelabel", "wss://relay.example.123",
      "wss://203.0.113.01:8848", "wss://999.1.1.1", "wss://relay.example.org:65536",
      "wss://relay.example.org:abc", "wss://relay.example.org:08848", "wss://bücher.example.org",
      "wss://example.com:8848/", "  wss://relay.example.org",
    ]
    for raw in rejected {
      #expect(StandaloneRelay.normalizePublicOrigin(raw) == nil, "accepted: \(raw)")
    }
    let longLabel = String(repeating: "a", count: 60)
    let tooLong = "wss://" + (0..<8).map { _ in longLabel }.joined(separator: ".") + ":8848"
    #expect(tooLong.utf8.count > 300)
    #expect(StandaloneRelay.normalizePublicOrigin(tooLong) == nil)
  }

  @Test func strictStandaloneQRAndLegacyCompatibility() throws {
    let route = srRouteA
    let base = "wss://relay.example.org:8848/ios/v1#token=tok-one_2&relay=standalone-v1&route=\(route)"
    let parsed = try #require(BootstrapToken.parse(base))
    #expect(parsed.token == "tok-one_2")
    #expect(parsed.relayProvider == "standalone-v1")
    #expect(parsed.publicOrigin == "wss://relay.example.org:8848")
    #expect(parsed.routeId == route)
    #expect(parsed.relayPin == nil)
    #expect(parsed.lanOrigin == nil)
    #expect(parsed.origin == URL(string: "wss://relay.example.org:8848"))
    #expect(parsed.standaloneBinding != nil)
    #expect(parsed.standaloneBinding?.lanHint == nil)

    let pin = srPinString()
    let lanEncoded = "ws%3A%2F%2F192.168.31.7%3A19395"
    let ipQR = "wss://203.0.113.10:8848/ios/v1#route=\(route)&token=tok%2Bvalue&relay=standalone-v1&pin=\(pin)&lan=\(lanEncoded)"
    let ipParsed = try #require(BootstrapToken.parse(ipQR))
    #expect(ipParsed.publicOrigin == "wss://203.0.113.10:8848")
    #expect(ipParsed.relayPin == pin)
    #expect(ipParsed.lanOrigin?.absoluteString == "ws://192.168.31.7:19395")
    #expect(ipParsed.standaloneBinding?.lanURL?.absoluteString == "ws://192.168.31.7:19395")

    // Legacy codes are untouched.
    let officialLegacy = "wss://8957f5eb13560cdc.dsh-market.com/ios/v1#token=legacytok"
    let legacyParsed = try #require(BootstrapToken.parse(officialLegacy))
    #expect(legacyParsed.relayProvider == nil && legacyParsed.publicOrigin == nil)
    #expect(legacyParsed.token == "legacytok")

    let legacyLan = "wss://8957f5eb13560cdc.dsh-market.com/ios/v1#token=tok2&lan=ws%3A%2F%2F192.168.31.9%3A19395"
    let legacyLanParsed = try #require(BootstrapToken.parse(legacyLan))
    #expect(legacyLanParsed.relayProvider == nil)
    #expect(legacyLanParsed.origin?.absoluteString == "ws://192.168.31.9:19395")
    #expect(legacyLanParsed.relayOrigin?.absoluteString == "wss://8957f5eb13560cdc.dsh-market.com")

    let legacyQuery = "wss://bridge.example.com/ios/v1?token=qtoken"
    #expect(BootstrapToken.parse(legacyQuery)?.relayProvider == nil)
    #expect(BootstrapToken.parse(#"{"token":"jt","url":"wss://bridge.example.com"}"#)?.token == "jt")
    #expect(BootstrapToken.parse("bare-token-123")?.token == "bare-token-123")

    // Admin invites and partial standalone markers are never accepted as phone pairing codes.
    let invite = #"{"relay":"standalone-v1","publicOrigin":"wss://relay.example.org","instanceId":"0123456789abcdef0123456789abcdef","invite":"\#(srPinString(seed: 9))","expiresAt":1800000600}"#
    #expect(BootstrapToken.parse(invite) == nil)
    if case .invalidStandalone = BootstrapToken.classifyPairingInput(invite) {} else { Issue.record("invite not classified invalid") }

    let badCodes: [(String, StandaloneRelayError)] = [
      ("wss://relay.example.org:8848/ios/v1#token=a&token=b&relay=standalone-v1&route=\(route)", .duplicateField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&route=\(route)", .duplicateField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&pin=\(pin)&pin=\(pin)", .duplicateField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&extra=1", .unknownField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v2&route=\(route)", .unsupportedVersion),
      ("wss://relay.example.org:8848/ios/v1#token=a&route=\(route)", .missingField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&pin=\(pin)", .missingField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1", .missingField),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=short", .invalidRoute),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)\u{3d}", .invalidRoute),
      ("wss://relay.example.org:8848/ios/v1?token=a&relay=standalone-v1&route=\(route)", .queryForbidden),
      ("wss://relay.example.org:8848/ios/v1?x=1#token=a&relay=standalone-v1&route=\(route)", .queryForbidden),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&", .malformedFragment),
      ("wss://relay.example.org:8848/ios/v1#token=a&&relay=standalone-v1&route=\(route)", .malformedFragment),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route", .malformedFragment),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&pin=", .missingField),
      ("wss://relay.example.org:8848/ios/v1#relay=standalone-v1&route=\(route)", .missingField),
      ("wss://relay.example.org:8848/ios/v1#token=&relay=standalone-v1&route=\(route)", .missingField),
      ("ws://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)", .invalidOrigin),
      ("wss://relay.example.org:8848/ios/v1/#token=a&relay=standalone-v1&route=\(route)", .invalidOrigin),
      ("wss://relay.example.org:8848/other#token=a&relay=standalone-v1&route=\(route)", .invalidOrigin),
      ("wss://dsh-market.com/ios/v1#token=a&relay=standalone-v1&route=\(route)", .officialOriginForbidden),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&pin=\(pin)", .pinRequiresIPOrigin),
      ("wss://203.0.113.10:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&pin=short", .invalidPin),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&lan=ws%3A%2F%2F127.0.0.1%3A1234", .invalidLANHint),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&lan=ws%3A%2F%2F192.168.1.2", .invalidLANHint),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=\(route)&lan=ws%3A%2F%2F192.168.01.2%3A1234", .invalidLANHint),
      ("wss://relay.example.org:8848/ios/v1#token=%ZZ&relay=standalone-v1&route=\(route)", .malformedFragment),
      ("wss://relay.example.org:8848/ios/v1#token=a=b&relay=standalone-v1&route=\(route)", .malformedFragment),
      ("wss://relay.example.org:8848/ios/v1#token=sensitive-fixture%20value&relay=standalone-v1&route=\(route)", .invalidToken),
      ("wss://relay.example.org:8848/ios/v1#token=a&relay=standalone-v1&route=BBBBBBBBBBBBBBBBBBBBBB", .invalidRoute)
    ]
    for (code, expected) in badCodes {
      #expect(BootstrapToken.parse(code) == nil, "unexpectedly parsed: \(code)")
      if case .invalidStandalone(let error) = BootstrapToken.classifyPairingInput(code) {
        #expect(error == expected, "\(code): got \(error), expected \(expected)")
        #expect(!(error.errorDescription ?? "").contains("sensitive-fixture"))
      } else {
        Issue.record("expected invalidStandalone for \(code)")
      }
    }
    let longToken = String(repeating: "x", count: 1025)
    #expect(BootstrapToken.parse("wss://relay.example.org:8848/ios/v1#token=\(longToken)&relay=standalone-v1&route=\(route)") == nil)
    let maxToken = String(repeating: "x", count: 1024)
    #expect(BootstrapToken.parse("wss://relay.example.org:8848/ios/v1#token=\(maxToken)&relay=standalone-v1&route=\(route)")?.token == maxToken)
  }

  @Test func hostMatchLedgerIsolationAndPartialGroupFailClosed() throws {
    let publicOrigin = "wss://relay.example.org:8848"
    let a = srHost(id: "ha", routeId: srRouteA, deviceID: "dev-a")
    let b = srHost(id: "hb", routeId: srRouteB, deviceID: "dev-b")

    #expect(HostMatch.sameHost(a, as: URL(string: publicOrigin), relay: nil, deviceID: nil, relayProvider: StandaloneRelay.provider, publicOrigin: publicOrigin, routeId: srRouteB) == false)
    #expect(HostMatch.sameHost(a, as: URL(string: publicOrigin), relay: nil, deviceID: nil, relayProvider: StandaloneRelay.provider, publicOrigin: publicOrigin, routeId: srRouteA) == true)
    // Bare URL or legacy deviceID never merges a standalone host with another record.
    #expect(HostMatch.sameHost(a, as: URL(string: publicOrigin), relay: URL(string: publicOrigin), deviceID: "dev-a") == false)
    #expect(HostMatch.sameHost(b, as: nil, relay: URL(string: publicOrigin), deviceID: nil, relayProvider: StandaloneRelay.provider, publicOrigin: publicOrigin, routeId: srRouteB) == true)
    #expect(OriginFailover.host(a, matches: URL(string: publicOrigin)!) == false)

    // Codable: legacy rows omit all four fields; partial rows preserve every field verbatim.
    let legacy = PairedHost(
      id: "legacy", alias: "legacy", origin: "wss://bridge.example.com",
      deviceID: "ld", pairedAt: Date(), lastUsedAt: Date())
    let legacyData = try JSONEncoder().encode(legacy)
    let legacyJSON = String(decoding: legacyData, as: UTF8.self)
    for key in ["relayProvider", "publicOrigin", "routeId", "relayPin"] {
      #expect(!legacyJSON.contains(key))
    }
    let decodedLegacy = try JSONDecoder().decode(PairedHost.self, from: legacyData)
    #expect(decodedLegacy.standaloneGroup == .absent)

    let partial = srHost(id: "partial", routeId: nil, pin: srPinString())
    #expect(partial.standaloneGroup == .invalid)
    let partialData = try JSONEncoder().encode(partial)
    let partialDecoded = try JSONDecoder().decode(PairedHost.self, from: partialData)
    #expect(partialDecoded.relayProvider == StandaloneRelay.provider)
    #expect(partialDecoded.routeId == nil)
    #expect(partialDecoded.relayPin == srPinString())
    #expect(partialDecoded.standaloneGroup == .invalid)
    let partialConfig = BridgeConfiguration.forHost(partialDecoded, token: "secret-token")
    #expect(partialConfig.bindingBlocked && partialConfig.token == nil)

    let unknownProvider = srHost(id: "future", routeId: srRouteA, relayProvider: "standalone-v9")
    #expect(unknownProvider.standaloneGroup == .invalid)
    #expect(!OriginFailover.forHost(unknownProvider, fallback: URL(string: "wss://fallback.example")!).relayCandidates.contains(URL(string: "wss://fallback.example")!))

    // Shared origin ledger keeps distinct rows and distinct Keychain account names.
    let suite = "sr-ledger-\(UUID().uuidString)"
    defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
    let secrets = SRMemorySecrets()
    let ledger = HostLedger(
      suiteName: suite, secrets: secrets,
      origins: UserDefaultsOriginStore(suiteName: suite))
    try ledger.add(a, token: "token-A")
    try ledger.add(b, token: "token-B")
    #expect(ledger.hosts.count == 2)
    #expect(try ledger.token(for: a.id) == "token-A")
    #expect(try ledger.token(for: b.id) == "token-B")
    ledger.updateOrigin("wss://attacker.example.com", for: a.id)
    #expect(ledger.host(id: a.id)?.origin == publicOrigin)
    try ledger.setActive(a.id)
    #expect(UserDefaults(suiteName: suite)?.string(forKey: "WhaleOrigin") == publicOrigin)

    // Launch arguments, global defaults and relay announcements never redirect a standalone host.
    let plan = OriginFailover.ledgerPlan(
      active: a, storedOrigin: "wss://dirty.example.com",
      relayInDefaults: URL(string: "wss://8957f5eb13560cdc.dsh-market.com"),
      defaultOrigin: URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!,
      launchedOrigin: URL(string: "wss://attacker.example.com"))
    #expect(plan.pair.relay.absoluteString == publicOrigin)
    #expect(plan.pair.secondaryRelay == nil)
    #expect(plan.pair.lan == nil)
    #expect(plan.credentialHostID == a.id)
    #expect(plan.activeOrigin.absoluteString == publicOrigin)
    #expect(plan.standalone != nil && !plan.bindingBlocked)
  }

  @Test func queryMarkersAndMalformedURLsNeverFallBackToLegacyOrBareToken() throws {
    let route = "AAAAAAAAAAAAAAAAAAAAAA"
    let token = "bootstrap-tok-123"
    let queryOnly = "wss://relay.example.org:8848/ios/v1?token=\(token)&relay=standalone-v1&route=\(route)"
    #expect(BootstrapToken.classifyPairingInput(queryOnly).isInvalid)
    #expect(BootstrapToken.parse(queryOnly) == nil)

    for url in [
      "wss://relay.example.org:8848/ios/v1?route=\(route)#token=\(token)",
      "wss://relay.example.org:8848/ios/v1?token=\(token)#token=\(token)&route=\(route)",
      "wss://relay.example.org:8848/ios/v1?pin=\(String(repeating: "a", count: 43))#token=\(token)",
      "wss://relay.example.org:8848/ios/v1?%72elay=standalone-v1#token=\(token)",
      "wss://relay.example.org:8848/ios/v1?%72oute=\(route)&relay=standalone-v1#token=\(token)",
    ] {
      #expect(BootstrapToken.classifyPairingInput(url).isInvalid, "query marker must be invalid: \(url)")
      #expect(BootstrapToken.parse(url) == nil)
    }

    // Percent-encoded fragment marker key still routes to strict standalone parsing (missing relay fails).
    let encodedKeyMissingRelay = "wss://relay.example.org:8848/ios/v1#token=\(token)&%72oute=\(route)"
    #expect(BootstrapToken.classifyPairingInput(encodedKeyMissingRelay).isInvalid)
    #expect(BootstrapToken.parse(encodedKeyMissingRelay) == nil)

    // Percent-encoded fragment marker key with full standalone fields is a strict standalone input.
    let encodedKeyFull = "wss://relay.example.org:8848/ios/v1#token=\(token)&relay=standalone-v1&%72oute=\(route)"
    if case .standalone(let parsedStandalone) = BootstrapToken.classifyPairingInput(encodedKeyFull) {
      #expect(parsedStandalone.routeId == route)
      #expect(parsedStandalone.publicOrigin == "wss://relay.example.org:8848")
    } else {
      Issue.record("The encoded route key must parse as a standalone pairing code")
    }

    // Bad percent escape or bad port alongside a standalone marker never reaches bare-token branch.
    for bad in [
      "wss://relay.example.org:8848/ios/v1#token=abc%ZZ&relay=standalone-v1&route=\(route)",
      "wss://relay.example.org:99999/ios/v1#token=\(token)&relay=standalone-v1&route=\(route)",
      "wss://relay.example.org:badport/ios/v1#token=\(token)&route=\(route)",
    ] {
      #expect(BootstrapToken.classifyPairingInput(bad).isInvalid, "must be invalid standalone: \(bad)")
      #expect(BootstrapToken.parse(bad) == nil, "never bare token: \(bad)")
    }

    // Malformed non-standalone scheme:// URLs and JSON blobs are never treated as bare tokens.
    for nonStandaloneBad in [
      "wss://relay.example.org:99999/ios/v1",
      "wss://relay.example.org:99999/ios/v1#token=abc",
      "wss://relay.example.org:99999/ios/v1#foo=bar",
      "{\"relay\":\"standalone-v1\",\"route\":\"\(route)\"",
      "{\"url\":\"wss://relay.example.org:8848\"}",
    ] {
      #expect(BootstrapToken.parse(nonStandaloneBad) == nil, "malformed url/json must not be bare token: \(nonStandaloneBad)")
    }

    // Legacy bare tokens and legacy #token&lan links remain untouched.
    let legacyBare = try #require(BootstrapToken.parse("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"))
    #expect(legacyBare.origin == nil)
    let legacyFrag = try #require(BootstrapToken.parse("wss://host.example/ios/v1#token=abc&lan=ws%3A%2F%2F192.168.1.7%3A8099"))
    #expect(legacyFrag.token == "abc")
    #expect(legacyFrag.relayProvider == nil)
  }

  @Test func postPairIdentityConflictNeverOverwritesLedgerOrCredentials() throws {
    let kp1 = Base64URL.encode(try P256.Signing.PrivateKey().publicKey.derRepresentation)
    let kp2 = Base64URL.encode(try P256.Signing.PrivateKey().publicKey.derRepresentation)
    var held = srHost(id: "h-a", routeId: srRouteA, deviceID: "dev-a")
    held.hostPublicKey = kp1
    held.hostIdentity = HostTrustPin(hostPublicKey: kp1)?.hostIdentity
    held.lastSessionID = "session-kept"

    #expect(!HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: "dev-a", newHostPublicKey: kp1))
    #expect(HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: "dev-other"))
    #expect(HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: nil))
    #expect(HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: ""))
    #expect(HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: "unknown"))
    #expect(HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: "dev-a", newHostPublicKey: kp2))
    #expect(HostMatch.standaloneIdentityConflict(
      existing: held, newDeviceID: "dev-a", newHostPublicKey: kp2, newHostIdentity: nil))

    // Apply ledger guard exactly like AppModel before committing a new pairing result.
    let suite = "sr-conflict-\(UUID().uuidString)"
    defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
    let secrets = SRMemorySecrets()
    let ledger = HostLedger(
      suiteName: suite, secrets: secrets, origins: UserDefaultsOriginStore(suiteName: suite))
    try ledger.add(held, token: "original-token-A")
    ledger.recordHostTag("tag-A", for: held.id)

    let badBinding = try #require(StandaloneRelayBinding(
      publicOrigin: "wss://relay.example.org:8848", routeId: srRouteA))
    #expect(throws: StandaloneRelayError.self) {
      if let existing = ledger.hosts.first(where: { HostMatch.sameStandaloneBinding($0, badBinding) }),
         HostMatch.standaloneIdentityConflict(existing: existing, newDeviceID: "dev-other") {
        throw StandaloneRelayError.identityConflict
      }
      try ledger.add(held, token: "should-not-be-written")
    }
    #expect(ledger.hosts.count == 1)
    #expect(try ledger.token(for: held.id) == "original-token-A")
    #expect(ledger.host(id: held.id)?.deviceID == "dev-a")
    #expect(ledger.host(id: held.id)?.lastSessionID == "session-kept")
    #expect(ledger.hostTag(for: held.id) == "tag-A")

    // Normal same-device re-pair reuses the same local id and vault id without duplication.
    let sameDeviceRePair = HostMatch.standaloneIdentityConflict(existing: held, newDeviceID: "dev-a") == false
    #expect(sameDeviceRePair)
    try ledger.add(held, token: "refreshed-token-A")
    #expect(ledger.hosts.count == 1)
    #expect(try ledger.token(for: held.id) == "refreshed-token-A")
    #expect(ledger.hostTag(for: held.id) == "tag-A")

    // Same origin, different route never merges into A.
    let bOnSameOrigin = srHost(id: "h-b", routeId: srRouteB, deviceID: "dev-b")
    #expect(!HostMatch.sameStandaloneBinding(bOnSameOrigin, badBinding))
    try ledger.add(bOnSameOrigin, token: "token-B")
    #expect(ledger.hosts.count == 2)
    #expect(try ledger.token(for: held.id) == "refreshed-token-A")
    #expect(try ledger.token(for: bOnSameOrigin.id) == "token-B")
  }

  @Test func vaultDedupeSkipsConflictingDeviceOnSameRouteButAllowsDifferentRoute() {
    let localA = srHost(id: "local-a", routeId: srRouteA, deviceID: "dev-a")
    let conflictingVaultRow = PairingEntry(
      hostID: "other-vault-id", origin: URL(string: "wss://relay.example.org:8848")!,
      relayOrigin: URL(string: "wss://relay.example.org:8848")!,
      token: "conflicting-vault-token", deviceID: "dev-someone-else", savedAt: Date(),
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://relay.example.org:8848",
      routeId: srRouteA)
    #expect(HostMatch.standaloneVaultEntryConflict(entry: conflictingVaultRow, local: [localA]))
    #expect(VaultAdoption.missing([conflictingVaultRow], local: [localA]).isEmpty)

    // Same route and same device with a different vaultHostID is not duplicated either.
    let sameDeviceOtherVaultID = PairingEntry(
      hostID: "second-vault-id", origin: URL(string: "wss://relay.example.org:8848")!,
      token: "same-device-token", deviceID: "dev-a", savedAt: Date(),
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://relay.example.org:8848",
      routeId: srRouteA)
    #expect(!HostMatch.standaloneVaultEntryConflict(entry: sameDeviceOtherVaultID, local: [localA]))
    #expect(VaultAdoption.missing([sameDeviceOtherVaultID], local: [localA]).isEmpty)

    // Different route on the SAME publicOrigin is a distinct destination and may be adopted separately.
    let otherRouteEntry = PairingEntry(
      hostID: "route-b-vault", origin: URL(string: "wss://relay.example.org:8848")!,
      relayOrigin: URL(string: "wss://relay.example.org:8848")!,
      token: "route-b-token", deviceID: "dev-b", savedAt: Date(),
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://relay.example.org:8848",
      routeId: srRouteB)
    let missing = VaultAdoption.missing([conflictingVaultRow, sameDeviceOtherVaultID, otherRouteEntry], local: [localA])
    #expect(missing.map(\.hostID) == ["route-b-vault"])
  }

  @Test func standaloneAddCompensatesSecretFailuresWithoutCorruptingPriorRecord() throws {
    let suite = "sr-atomic-\(UUID().uuidString)"
    defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
    let mock = SRFlakySecrets()
    let ledger = HostLedger(
      suiteName: suite, secrets: mock, origins: UserDefaultsOriginStore(suiteName: suite))

    var oldHost = srHost(id: "h-repair", routeId: srRouteA, deviceID: "dev-old")
    oldHost.hostPublicKey = Base64URL.encode(try P256.Signing.PrivateKey().publicKey.derRepresentation)
    oldHost.hostIdentity = oldHost.hostPublicKey.flatMap { HostTrustPin(hostPublicKey: $0)?.hostIdentity }
    try ledger.add(oldHost, token: "old-token")
    let otherHost = srHost(id: "h-other", routeId: srRouteB, deviceID: "dev-other")
    try ledger.add(otherHost, token: "other-token")
    #expect(ledger.activeID == otherHost.id)

    var newHost = srHost(id: "h-repair", routeId: srRouteA, deviceID: "dev-new")
    newHost.hostPublicKey = Base64URL.encode(try P256.Signing.PrivateKey().publicKey.derRepresentation)
    newHost.hostIdentity = newHost.hostPublicKey.flatMap { HostTrustPin(hostPublicKey: $0)?.hostIdentity }
    newHost.securePinned = true

    // Case A: second write (token) fails -> deviceID write is compensated to exact old value.
    mock.configure(failStoreCalls: [2])
    do {
      try ledger.addStandalone(newHost, token: "new-token", makeActive: false)
      #expect(Bool(false), "second secret write failure must throw")
    } catch is SRFlakySecrets.InjectedError {
      // expected injected failure
    } catch {
      #expect(Bool(false), "unexpected error type: \(error)")
    }
    #expect(try ledger.token(for: oldHost.id) == "old-token")
    #expect(mock.raw("device-id.h-repair") == "dev-old")
    #expect(mock.raw("device-token.h-repair") == "old-token")
    #expect(ledger.host(id: oldHost.id)?.deviceID == "dev-old")
    #expect(ledger.host(id: oldHost.id)?.hostPublicKey == oldHost.hostPublicKey)
    #expect(ledger.host(id: oldHost.id)?.securePinned == false)
    #expect(ledger.activeID == otherHost.id)

    // Case B: first write (deviceID) fails -> nothing written at all.
    mock.configure(failStoreCalls: [1])
    #expect(throws: SRFlakySecrets.InjectedError.self) {
      try ledger.addStandalone(newHost, token: "new-token", makeActive: false)
    }
    #expect(try ledger.token(for: oldHost.id) == "old-token")
    #expect(mock.raw("device-id.h-repair") == "dev-old")
    #expect(ledger.activeID == otherHost.id)

    // Case C: token write fails and rollback write also fails -> explicit credentialRollbackFailed,
    // row metadata and activeID still not overwritten.
    mock.configure(failStoreCalls: [2, 3])
    var caughtRollback: HostLedgerError? = nil
    do {
      try ledger.addStandalone(newHost, token: "new-token", makeActive: false)
    } catch let error as HostLedgerError {
      caughtRollback = error
    } catch {
      #expect(Bool(false), "expected HostLedgerError")
    }
    #expect(caughtRollback == .credentialRollbackFailed)
    #expect(ledger.host(id: oldHost.id)?.deviceID == "dev-old")
    #expect(ledger.host(id: oldHost.id)?.hostPublicKey == oldHost.hostPublicKey)
    #expect(ledger.activeID == otherHost.id)

    // Case D: brand-new id where rollback needs removeString and removal fails -> explicit error,
    // no row persisted and activeID unchanged.
    let brandNew = srHost(id: "h-brand-new", routeId: srRouteB, deviceID: "dev-new")
    mock.configure(failStoreCalls: [2], failRemoveAccounts: ["device-id.h-brand-new"])
    caughtRollback = nil
    do {
      try ledger.addStandalone(brandNew, token: "brand-token", makeActive: false)
    } catch let error as HostLedgerError {
      caughtRollback = error
    } catch { }
    #expect(caughtRollback == .credentialRollbackFailed)
    #expect(ledger.host(id: "h-brand-new") == nil)
    #expect(ledger.activeID == otherHost.id)

    // Case E: invalid device identity or partial relay group rejected before any secret write.
    mock.configure()
    let beforeCalls = mock.storeCallTotal()
    var badDevice = newHost
    badDevice.deviceID = "unknown"
    #expect(throws: HostLedgerError.self) {
      try ledger.addStandalone(badDevice, token: "t", makeActive: false)
    }
    var emptyDevice = newHost
    emptyDevice.deviceID = ""
    #expect(throws: HostLedgerError.self) {
      try ledger.addStandalone(emptyDevice, token: "t", makeActive: false)
    }
    var partial = srHost(id: "h-partial", routeId: nil, publicOrigin: nil, deviceID: "dev-ok")
    partial.relayProvider = StandaloneRelay.provider
    partial.publicOrigin = "wss://relay.example.org:8848"
    #expect(partial.standaloneGroup == .invalid)
    #expect(throws: StandaloneRelayError.self) {
      try ledger.addStandalone(partial, token: "t", makeActive: false)
    }
    #expect(mock.storeCallTotal() == beforeCalls)
  }

  @Test func standaloneAddKeepsActiveIDUntilExplicitSwitchAndPersistsPins() throws {
    let suite = "sr-commit-order-\(UUID().uuidString)"
    defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
    let secrets = SRMemorySecrets()
    let origins = UserDefaultsOriginStore(suiteName: suite)
    let ledger = HostLedger(suiteName: suite, secrets: secrets, origins: origins)

    let first = srHost(id: "h-first", routeId: srRouteA, deviceID: "dev-first")
    try ledger.add(first, token: "token-first")
    #expect(ledger.activeID == first.id)

    var second = srHost(id: "h-second", routeId: srRouteB, deviceID: "dev-second")
    second.hostPublicKey = Base64URL.encode(try P256.Signing.PrivateKey().publicKey.derRepresentation)
    second.hostIdentity = second.hostPublicKey.flatMap { HostTrustPin(hostPublicKey: $0)?.hostIdentity }
    second.securePinned = true

    // Mirrors AppModel commit block: addStandalone(makeActive: false) then setActive inside same sync block.
    try ledger.addStandalone(second, token: "token-second", makeActive: false)
    #expect(ledger.activeID == first.id)
    #expect(try ledger.token(for: second.id) == "token-second")
    #expect(ledger.host(id: second.id)?.hostPublicKey == second.hostPublicKey)
    #expect(ledger.host(id: second.id)?.hostIdentity == second.hostIdentity)
    #expect(ledger.host(id: second.id)?.securePinned == true)

    try ledger.setActive(second.id)
    #expect(try ledger.token(for: first.id) == "token-first")
    #expect(try ledger.token(for: second.id) == "token-second")
    #expect(ledger.activeID == second.id)
    // Legacy add defaults to activating; explicit activate: false leaves activeID alone.
    try ledger.add(first, token: "token-first-default", activate: true)
    #expect(ledger.activeID == first.id)
    try ledger.add(second, token: "token-second-reactivated", activate: false)
    #expect(ledger.activeID == first.id)
    #expect(try ledger.token(for: second.id) == "token-second-reactivated")
    #expect(try ledger.token(for: first.id) == "token-first-default")
  }

  @Test func standaloneSwitchAndCommitGatePredicates() {
    let standaloneHost = srHost(id: "s1", routeId: srRouteA, deviceID: "d1")
    let legacyHost = srHost(
      id: "l1", routeId: nil, origin: "wss://legacy.example.com",
      relayProvider: nil, publicOrigin: nil, deviceID: "d2")
    var partialHost = srHost(
      id: "p1", routeId: nil, origin: "wss://partial.example.com",
      relayProvider: StandaloneRelay.provider, publicOrigin: nil, deviceID: "d3")
    partialHost.relayProvider = StandaloneRelay.provider

    #expect(StandaloneRelay.switchNeedsPendingWriteClearance(from: standaloneHost, to: legacyHost))
    #expect(StandaloneRelay.switchNeedsPendingWriteClearance(from: legacyHost, to: standaloneHost))
    #expect(StandaloneRelay.switchNeedsPendingWriteClearance(from: partialHost, to: legacyHost))
    #expect(StandaloneRelay.switchNeedsPendingWriteClearance(from: nil, to: standaloneHost))
    #expect(!StandaloneRelay.switchNeedsPendingWriteClearance(from: legacyHost, to: legacyHost))
    #expect(!StandaloneRelay.switchNeedsPendingWriteClearance(from: nil, to: legacyHost))

    #expect(StandaloneRelay.pairingCommitContextValid(
      attemptGeneration: 4, currentGeneration: 4, startingActiveID: "a", currentActiveID: "a"))
    #expect(!StandaloneRelay.pairingCommitContextValid(
      attemptGeneration: 4, currentGeneration: 5, startingActiveID: "a", currentActiveID: "a"))
    #expect(!StandaloneRelay.pairingCommitContextValid(
      attemptGeneration: 4, currentGeneration: 4, startingActiveID: "a", currentActiveID: "b"))
    #expect(!StandaloneRelay.pairingCommitContextValid(
      attemptGeneration: 4, currentGeneration: 4, startingActiveID: nil, currentActiveID: "b"))
    #expect(StandaloneRelay.pairingCommitContextValid(
      attemptGeneration: 4, currentGeneration: 4, startingActiveID: nil, currentActiveID: nil))
  }

  @Test func standaloneVaultEntrySyncCarriesHostPinsAndSecurePinned() async throws {
    let transport = SRMemoryVaultTransport()
    let suite = "sr-vault-pin-\(UUID().uuidString)"
    defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
    let vault = PairingVault(
      transport: transport, keys: SRMemoryKeys(),
      credentials: PairingHandshakeVault(),
      origins: UserDefaultsOriginStore(suiteName: suite),
      deletions: UserDefaultsPairingDeletionStore(suiteName: suite),
      accountScope: { "user-pin" })

    let kp = Base64URL.encode(try P256.Signing.PrivateKey().publicKey.derRepresentation)
    let hid = HostTrustPin(hostPublicKey: kp)?.hostIdentity
    #expect(hid != nil)
    let pin43 = srPinString(seed: 19)
    let entry = PairingEntry(
      hostID: "vault-pin-host", origin: URL(string: "wss://203.0.113.10:8848")!,
      relayOrigin: URL(string: "wss://203.0.113.10:8848")!,
      token: "device-token-pin", deviceID: "dev-pin", alias: "Pinned", savedAt: Date(),
      hostPublicKey: kp, hostIdentity: hid, securePinned: true,
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://203.0.113.10:8848",
      routeId: srRouteA, relayPin: pin43)
    try await vault.save(entry)
    let restored = try #require(try await vault.restoreAll().first { $0.hostID == "vault-pin-host" })
    #expect(restored.hostPublicKey == kp)
    #expect(restored.hostIdentity == hid)
    #expect(restored.securePinned == true)
    #expect(restored.relayPin == pin43)
    #expect(restored.routeId == srRouteA)
    #expect(restored.publicOrigin == "wss://203.0.113.10:8848")
    #expect(restored.relayProvider == StandaloneRelay.provider)
    #expect(restored.token == "device-token-pin")
  }

  @Test func vaultRoundTripPreservesBindingAndNeverDowngradesPartial() async throws {
    let transport = SRMemoryVaultTransport()
    let suite = "sr-vault-\(UUID().uuidString)"
    defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
    let vault = PairingVault(
      transport: transport, keys: SRMemoryKeys(),
      credentials: PairingHandshakeVault(),
      origins: UserDefaultsOriginStore(suiteName: suite),
      deletions: UserDefaultsPairingDeletionStore(suiteName: suite),
      accountScope: { "user-1" })

    let entryA = PairingEntry(
      hostID: "vault-a", origin: URL(string: "ws://192.168.1.20:19395")!,
      relayOrigin: URL(string: "wss://relay.example.org:8848")!,
      token: "token-A-secret", deviceID: "dev-a", alias: "A", savedAt: Date(),
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://relay.example.org:8848",
      routeId: srRouteA)
    let entryB = PairingEntry(
      hostID: "vault-b", origin: URL(string: "wss://relay.example.org:8848")!,
      relayOrigin: URL(string: "wss://relay.example.org:8848")!,
      token: "token-B-secret", deviceID: "dev-b", alias: "B", savedAt: Date(),
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://relay.example.org:8848",
      routeId: srRouteB)
    let legacyEntry = PairingEntry(
      hostID: "vault-l", origin: URL(string: "wss://custom.example.com")!,
      token: "token-L", deviceID: "dev-l", savedAt: Date())
    try await vault.save(entryA)
    try await vault.save(entryB)
    try await vault.save(legacyEntry)

    // Ciphertext on the wire does not contain the plaintext route or token.
    #expect(transport.ciphertext(for: "vault-a")?.contains(srRouteA) != true)
    #expect(transport.ciphertext(for: "vault-a")?.contains("token-A-secret") != true)

    let restored = try await vault.restoreAll()
    #expect(restored.count == 3)
    let rA = try #require(restored.first { $0.hostID == "vault-a" })
    #expect(rA.relayProvider == StandaloneRelay.provider)
    #expect(rA.publicOrigin == "wss://relay.example.org:8848")
    #expect(rA.routeId == srRouteA)
    #expect(rA.token == "token-A-secret")
    let rLegacy = try #require(restored.first { $0.hostID == "vault-l" })
    #expect(rLegacy.relayGroup == .absent && rLegacy.relayProvider == nil)

    // Missing-entry adoption treats same route as already present, different route on same origin as separate.
    let localA = srHost(id: "local-a", routeId: srRouteA, deviceID: "dev-a")
    let missing = VaultAdoption.missing(restored, local: [localA])
    #expect(missing.map(\.hostID).sorted() == ["vault-b", "vault-l"])

    // Refuses to save a partial standalone group (would otherwise restore without its route).
    let partial = PairingEntry(
      hostID: "vault-bad", origin: URL(string: "wss://relay.example.org:8848")!,
      token: "token-partial", deviceID: "dev-p", savedAt: Date(),
      relayProvider: StandaloneRelay.provider, publicOrigin: "wss://relay.example.org:8848", routeId: nil)
    await #expect(throws: PairingVaultError.self) { try await vault.save(partial) }
    #expect(transport.ciphertext(for: "vault-bad") == nil)

    // A legacy single-slot snapshot never lands on a standalone host by bare origin match.
    #expect(OriginFailover.hostMatchingVaultOrigin(URL(string: "wss://relay.example.org:8848")!, in: [localA]) == nil)
  }

  @Test func routeHeaderScopeAndDialRequestHygiene() throws {
    let binding = try #require(StandaloneRelayBinding(
      publicOrigin: "wss://relay.example.org:8848", routeId: srRouteA))
    let config = BridgeConfiguration(
      origin: binding.originURL, standalone: binding)
    let relayOrigin = URL(string: "wss://relay.example.org:8848/ios/v1?stale=1#frag")!
    let header = BridgeClient.standaloneRouteHeader(
      origin: relayOrigin, role: .relay, tier: .relay, configuration: config)
    #expect(header == srRouteA)

    let req = try BridgeClient.makeDialRequest(
      origin: relayOrigin, token: "device-token", useAead: true,
      dialTimeout: .seconds(8), routeId: header, forceAEAD: true)
    #expect(req.url?.absoluteString == "wss://relay.example.org:8848/ios/v1")
    #expect(req.httpMethod == "GET")
    #expect(req.value(forHTTPHeaderField: "X-Whale-Route") == srRouteA)
    #expect(req.value(forHTTPHeaderField: "Authorization") == nil)
    let routeHeaders = (req.allHTTPHeaderFields ?? [:]).filter { $0.key.lowercased() == "x-whale-route" }
    #expect(routeHeaders.count == 1)

    // Direct candidates and LAN never get the route header, even if they share host text.
    let lanURL = URL(string: "ws://192.168.1.20:19395")!
    #expect(BridgeClient.standaloneRouteHeader(origin: lanURL, role: .lan, configuration: config) == nil)
    #expect(BridgeClient.standaloneRouteHeader(origin: binding.originURL, role: .lan, configuration: config) == nil)
    #expect(BridgeClient.standaloneRouteHeader(
      origin: binding.originURL, role: .relay, tier: .wanTcp, configuration: config) == nil)
    #expect(BridgeClient.standaloneRouteHeader(
      origin: URL(string: "wss://relay.example.org:8849")!, role: .relay, configuration: config) == nil)

    let directReq = try BridgeClient.makeDialRequest(
      origin: URL(string: "wss://direct.example.com:443")!, token: "tok", useAead: true,
      dialTimeout: .seconds(8), routeId: nil, forceAEAD: true)
    #expect(directReq.value(forHTTPHeaderField: "X-Whale-Route") == nil)

    // RouteId on non-wss or malformed value fails closed.
    #expect(throws: BridgeClientError.self) {
      _ = try BridgeClient.makeDialRequest(
        origin: lanURL, token: nil, useAead: true, dialTimeout: .seconds(5), routeId: srRouteA)
    }
    #expect(throws: BridgeClientError.self) {
      _ = try BridgeClient.makeDialRequest(
        origin: binding.originURL, token: nil, useAead: true, dialTimeout: .seconds(5), routeId: "bad")
    }
    #expect(throws: BridgeClientError.self) {
      _ = try BridgeClient.makeDialRequest(
        origin: binding.originURL, token: nil, useAead: false, dialTimeout: .seconds(5), forceAEAD: true)
    }
  }

  @Test func candidateFilteringAndTransportLabels() throws {
    let binding = try #require(StandaloneRelayBinding(
      publicOrigin: "wss://relay.example.org:8848", routeId: srRouteA))
    let nowMs: Int64 = 1_800_000_000_000
    func candidate(
      _ origin: String, _ tier: RouteTier, _ role: BridgeAddressRole,
      identity: String? = nil, source: String = "legacy", expires: Int64? = nil
    ) -> RouteCandidate {
      RouteCandidate(
        candidateId: "id-\(origin)-\(tier.rawValue)", origin: URL(string: origin)!,
        tier: tier, role: role, expectedHostIdentity: identity,
        source: source, expiresAt: expires)
    }
    let boundRelay = candidate("wss://relay.example.org:8848", .relay, .relay)
    #expect(StandaloneRelay.allowsStandaloneCandidate(boundRelay, binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))
    // Official and non-bound relays are always filtered.
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("wss://8957f5eb13560cdc.dsh-market.com", .relay, .relay),
      binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("wss://other-relay.example.com", .relay, .relay),
      binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))
    // Direct candidates cannot point back at the shared relay origin (would lack route header).
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("wss://relay.example.org:8848", .wanTcp, .lan, identity: "host-1", source: "inband"),
      binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))
    // Authenticated direct candidates matching pinned host identity are allowed.
    let directOK = candidate("wss://203.0.113.99:9443", .wanTcp, .lan, identity: "host-1", source: "inband")
    #expect(StandaloneRelay.allowsStandaloneCandidate(
      directOK, binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      directOK, binding: binding, pinnedHostIdentity: "host-2", nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("wss://203.0.113.99:9443", .wanTcp, .lan, identity: nil, source: "inband"),
      binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))

    // §41 LAN direct ws://private IPv4 rules: bound QR hint or signed inband LAN matching pin.
    let lanQRBinding = try #require(StandaloneRelayBinding(
      publicOrigin: "wss://relay.example.org:8848", routeId: srRouteA,
      lanHint: "ws://192.168.1.7:8099"))
    let boundLANCandidate = candidate("ws://192.168.1.7:8099", .lan, .lan)
    #expect(StandaloneRelay.allowsStandaloneCandidate(
      boundLANCandidate, binding: lanQRBinding, pinnedHostIdentity: nil, nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      boundLANCandidate, binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))

    // Arbitrary legacy ws is never allowed, with or without a QR LAN hint on the binding.
    for legacyWS in [
      candidate("ws://192.168.1.99:8099", .lan, .lan),
      candidate("ws://192.168.1.99:8099", .lan, .lan, identity: "host-1"),
      candidate("ws://192.168.1.99:8099", .lan, .lan, identity: "host-1", source: "bonjour"),
      candidate("ws://192.168.1.99:8099", .lan, .lan, identity: "host-1", source: "recent-success"),
    ] {
      #expect(!StandaloneRelay.allowsStandaloneCandidate(
        legacyWS, binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))
      #expect(!StandaloneRelay.allowsStandaloneCandidate(
        legacyWS, binding: lanQRBinding, pinnedHostIdentity: "host-1", nowMs: nowMs))
      #expect(!StandaloneRelay.allowsStandaloneCandidate(
        legacyWS, binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))
    }

    // Signed inband ws:// private IPv4 LAN matching pinned identity passes even without a QR LAN hint.
    let signedLAN = candidate("ws://192.168.20.5:19395", .lan, .lan, identity: "host-1", source: "inband")
    #expect(StandaloneRelay.allowsStandaloneCandidate(
      signedLAN, binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      signedLAN, binding: binding, pinnedHostIdentity: "host-2", nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      signedLAN, binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))

    // Spoofed Bonjour candidate claiming the pinned host identity is not a signed inband source.
    let spoofedBonjour = candidate("ws://192.168.20.5:19395", .lan, .lan, identity: "host-1", source: "bonjour")
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      spoofedBonjour, binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))

    // Signed inband loopback / public ws LAN is rejected by LAN range check.
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("ws://127.0.0.1:19395", .lan, .lan, identity: "host-1", source: "inband"),
      binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))

    // Unknown legacy WAN and unconfirmed WAN are never admitted.
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("wss://203.0.113.50:8443", .wanTcp, .lan, identity: "host-1", source: "legacy"),
      binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("wss://203.0.113.50:8443", .wanTcp, .lan, identity: nil, source: "inband"),
      binding: binding, pinnedHostIdentity: "host-1", nowMs: nowMs))
    #expect(!StandaloneRelay.allowsStandaloneCandidate(
      candidate("ws://relay.example.org:8848", .relay, .relay),
      binding: binding, pinnedHostIdentity: nil, nowMs: nowMs))

    // LAN direct never carries X-Whale-Route, still uses AEAD dial request and strips no-token auth.
    let lanHeader = BridgeClient.standaloneRouteHeader(
      origin: URL(string: "ws://192.168.20.5:19395")!, role: .lan, tier: .lan,
      configuration: BridgeConfiguration(origin: lanQRBinding.originURL, standalone: lanQRBinding))
    #expect(lanHeader == nil)
    let lanReq = try BridgeClient.makeDialRequest(
      origin: URL(string: "ws://192.168.20.5:19395")!, token: "secret-device-token",
      useAead: true, dialTimeout: .seconds(5), routeId: lanHeader, forceAEAD: true)
    #expect(lanReq.url?.absoluteString == "ws://192.168.20.5:19395/ios/v1")
    #expect(lanReq.value(forHTTPHeaderField: "X-Whale-Route") == nil)
    #expect(lanReq.value(forHTTPHeaderField: "Authorization") == nil)

    func route(_ carrier: String, _ tier: RouteTier?) -> RouteDiagnostics {
      RouteDiagnostics(
        mode: .automatic, tier: tier, encrypted: true, handshakeMs: 10, roundTripMs: 20,
        carrier: carrier, directCandidates: 1)
    }
    #expect(StandaloneRelay.transportDisplay(route: route("udp", .relay), standaloneConfigured: true) == .udpDirect)
    #expect(StandaloneRelay.transportDisplay(route: route("primary", .lan), standaloneConfigured: true) == .localNetwork)
    #expect(StandaloneRelay.transportDisplay(route: route("primary", .relay), standaloneConfigured: true) == .personalRelayWSS)
    #expect(StandaloneRelay.transportDisplay(route: route("primary", nil), standaloneConfigured: true) == .notConnected)
  }

  @Test func standaloneFailureMappingAndNoOfficialFallback() {
    let origin = URL(string: "wss://relay.example.org:8848")!
    for (status, expected, expectedKind) in [
      (302, StandaloneRelayFailure.redirectForbidden, LinkFailure.Kind.refused),
      (400, StandaloneRelayFailure.routeRequired, LinkFailure.Kind.refused),
      (404, StandaloneRelayFailure.unknownRoute, LinkFailure.Kind.refused),
      (421, StandaloneRelayFailure.originMismatch, LinkFailure.Kind.unauthorized),
    ] {
      let base = LinkFailure(kind: .upgradeRejected, detail: "HTTP \(status)", origin: origin, httpStatus: status)
      let mapped = StandaloneRelay.normalizedLinkFailure(base, httpStatus: status, onBoundRelay: true, hasPin: false)
      #expect(mapped.standaloneFailure == expected)
      #expect(mapped.kind == expectedKind)
      #expect(!mapped.kind.isAddressFault) // never cycles to another candidate with bad route/identity
      #expect(!mapped.sentence.isEmpty)
    }
    let base502 = LinkFailure(kind: .upgradeRejected, detail: "HTTP 502", origin: origin, httpStatus: 502)
    let m502 = StandaloneRelay.normalizedLinkFailure(base502, httpStatus: 502, onBoundRelay: true, hasPin: false)
    #expect(m502.standaloneFailure == .connectorOffline)
    #expect(m502.kind.isAddressFault) // may use authenticated direct path or retry personal relay

    let pinFail = LinkFailure(kind: .tls, detail: "cert", origin: origin, httpStatus: nil, cause: .certificateRefused)
    let mPin = StandaloneRelay.normalizedLinkFailure(pinFail, httpStatus: nil, onBoundRelay: true, hasPin: true)
    #expect(mPin.standaloneFailure == .pinMismatch && mPin.kind == .refused && !mPin.kind.isAddressFault)
  }

  @Test func tlsCertificateDERChecksPinIPSANP256AndValidity() throws {
    let privateKey = P256.KeyAgreement.PrivateKey()
    let point = privateKey.publicKey.x963Representation
    let wrongPoint = P256.KeyAgreement.PrivateKey().publicKey.x963Representation
    let ipBytes: [UInt8] = [203, 0, 113, 10]
    let now = Date(timeIntervalSince1970: 1_780_000_000) // 2026-05-29 UTC

    func makeCert(
      ipSAN: [UInt8]?, dnsSAN: String? = nil, pointBytes: Data = point,
      notBefore: String = "20260101000000Z", notAfter: String = "20270101000000Z",
      algDER: [UInt8]? = nil
    ) -> (cert: Data, pin: String) {
      let alg = algDER ?? [
        0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01,
        0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07,
      ]
      let spki = derTLV(0x30, alg + derTLV(0x03, [0x00] + Array(pointBytes)))
      var names: [UInt8] = []
      if let ipSAN { names += derTLV(0x87, ipSAN) }
      if let dnsSAN { names += derTLV(0x82, Array(dnsSAN.utf8)) }
      let sanOctets = tlvOctetString(derTLV(0x30, names))
      let sanExt = derTLV(0x30, derTLV(0x06, [0x55, 0x1D, 0x11]) + sanOctets)
      let extensions = derTLV(0xA3, derTLV(0x30, sanExt))
      // Four-digit years use GeneralizedTime (0x18); the Go leaf below covers UTCTime.
      let validity = derTLV(0x18, Array(notBefore.utf8)) + derTLV(0x18, Array(notAfter.utf8))
      var fields = derTLV(0xA0, derTLV(0x02, [0x02]))
      fields += derTLV(0x02, [0x01])
      fields += derTLV(0x30, [])
      fields += derTLV(0x30, [])
      fields += derTLV(0x30, validity)
      fields += derTLV(0x30, [])
      fields += spki
      fields += extensions
      let tbs = derTLV(0x30, fields)
      let cert = derTLV(0x30, tbs + derTLV(0x30, []) + derTLV(0x03, [0x00, 0xAA]))
      let pin = Base64URL.encode(Data(SHA256.hash(data: spki)))
      return (Data(cert), pin)
    }

    let good = makeCert(ipSAN: ipBytes, dnsSAN: "relay.example.com")
    #expect(StandaloneTLSVerifier.spkiPin(forCertificateDER: good.cert) == good.pin)
    #expect(StandaloneTLSVerifier.isValidCertificateDER(
      good.cert, expectedIPBytes: ipBytes, expectedPin: good.pin, now: now))

    // DNS SAN spelling an IP is NOT an IP SAN; wrong IP SAN rejected.
    let dnsOnly = makeCert(ipSAN: nil, dnsSAN: "203.0.113.10")
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      dnsOnly.cert, expectedIPBytes: ipBytes, expectedPin: dnsOnly.pin, now: now))
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      good.cert, expectedIPBytes: [203, 0, 113, 11], expectedPin: good.pin, now: now))
    // Wrong pin / key substitution rejected even with matching SAN.
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      good.cert, expectedIPBytes: ipBytes, expectedPin: srPinString(seed: 99), now: now))
    let wrongKeySamePinClaim = makeCert(ipSAN: ipBytes, pointBytes: wrongPoint)
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      wrongKeySamePinClaim.cert, expectedIPBytes: ipBytes, expectedPin: good.pin, now: now))

    // Validity window strictness: now >= NotBefore and now < NotAfter, plus impossible dates rejected.
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      good.cert, expectedIPBytes: ipBytes, expectedPin: good.pin,
      now: Date(timeIntervalSince1970: 1_700_000_000)))
    // Build an exact boundary test from explicit DateComponents.
    var cal = Calendar(identifier: .gregorian)
    cal.timeZone = TimeZone(identifier: "GMT")!
    let boundaryDate = cal.date(from: DateComponents(year: 2026, month: 5, day: 29, hour: 0, minute: 0, second: 0))!
    let expCert = makeCert(ipSAN: ipBytes, notBefore: "20260101000000Z", notAfter: "20260529000000Z")
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      expCert.cert, expectedIPBytes: ipBytes, expectedPin: expCert.pin, now: boundaryDate))
    #expect(StandaloneTLSVerifier.isValidCertificateDER(
      expCert.cert, expectedIPBytes: ipBytes, expectedPin: expCert.pin,
      now: boundaryDate.addingTimeInterval(-1)))
    let invalidDay = makeCert(ipSAN: ipBytes, notBefore: "20260230000000Z")
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      invalidDay.cert, expectedIPBytes: ipBytes, expectedPin: invalidDay.pin, now: now))

    // Non-P256 algorithm OID in SPKI rejected.
    let rsaAlg: [UInt8] = [0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00]
    let badAlg = makeCert(ipSAN: ipBytes, algDER: rsaAlg)
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      badAlg.cert, expectedIPBytes: ipBytes, expectedPin: badAlg.pin, now: now))

    // Trailing garbage rejected.
    var trailing = Array(good.cert); trailing.append(0)
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      Data(trailing), expectedIPBytes: ipBytes, expectedPin: good.pin, now: now))

    // Pin scoped to exact IP and port only.
    let context = try #require(StandaloneTLSContext(
      publicOrigin: "wss://203.0.113.10:8848", pin: good.pin))
    #expect(StandaloneTLSVerifier.matchesContext(
      taskURL: URL(string: "wss://203.0.113.10:8848/ios/v1"),
      challengeHost: "203.0.113.10", challengePort: 8848, context: context))
    #expect(!StandaloneTLSVerifier.matchesContext(
      taskURL: URL(string: "wss://203.0.113.10:443/ios/v1"),
      challengeHost: "203.0.113.10", challengePort: 443, context: context))
    #expect(!StandaloneTLSVerifier.matchesContext(
      taskURL: URL(string: "wss://203.0.113.10:8848/ios/v1"),
      challengeHost: "203.0.113.11", challengePort: 8848, context: context))
    #expect(!StandaloneTLSVerifier.matchesContext(
      taskURL: URL(string: "ws://203.0.113.10:8848/ios/v1"),
      challengeHost: "203.0.113.10", challengePort: 8848, context: context))
    #expect(StandaloneTLSContext(
      publicOrigin: "wss://relay.example.org:8848", pin: good.pin) == nil) // domain + pin never allowed

    // Domain binding with pin is rejected by binding validation itself.
    #expect(StandaloneRelayBinding(
      publicOrigin: "wss://relay.example.org:8848", routeId: srRouteA, pin: good.pin) == nil)
  }

  @Test func redirectsAreRefusedForStandaloneSessionDelegate() throws {
    let log = EventLog()
    let delegate = TransportMetricsDelegate(log: log)
    let session = URLSession(configuration: .ephemeral)
    defer { session.invalidateAndCancel() }
    let url = URL(string: "wss://relay.example.org:8848/ios/v1")!
    let task = session.dataTask(with: url)
    defer { task.cancel() }
    let response = try #require(HTTPURLResponse(
      url: url, statusCode: 302, httpVersion: "HTTP/1.1",
      headerFields: ["Location": "wss://other.example.com/ios/v1"]) as HTTPURLResponse?)
    let redirected = URLRequest(url: URL(string: "https://other.example.com/ios/v1")!)

    delegate.setForbidRedirects(true)
    var calledStandalone = false
    var standaloneResult: URLRequest? = redirected
    delegate.urlSession(
      session, task: task, willPerformHTTPRedirection: response,
      newRequest: redirected
    ) { result in
      calledStandalone = true
      standaloneResult = result
    }
    #expect(calledStandalone && standaloneResult == nil)

    // Legacy non-standalone behavior keeps default following.
    delegate.setForbidRedirects(false)
    var legacyResult: URLRequest?
    delegate.urlSession(
      session, task: task, willPerformHTTPRedirection: response,
      newRequest: redirected
    ) { result in legacyResult = result }
    #expect(legacyResult?.url?.host == "other.example.com")
  }
  @Test func realX509P256FixtureSPKIPinSANValidityAndSecTrustAnchor() throws {
    // Public leaf from whale-relay certificates.pinned at Unix 1767225900.
    // P-256, IP SAN 203.0.113.10, digitalSignature, serverAuth, CA:false. No private key.
    let derBase64 = "MIIBhjCCAS2gAwIBAgIRAKw4Nnabdn8XS4lBjAJJ6HkwCgYIKoZIzj0EAwIwITEfMB0GA1UEAxMWV2hhbGUgc3RhbmRhbG9uZSByZWxheTAeFw0yNjAxMDEwMDAwMDBaFw0yNjA0MDEwMDA1MDBaMCExHzAdBgNVBAMTFldoYWxlIHN0YW5kYWxvbmUgcmVsYXkwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAS9EUQrEYzTw9gilrda21Xb0iE82GfBoAYRrUbeqGbfCRBH0NrdQViyexRYSvrETJYCHwRy8q1mzV8IjohHS77Ho0YwRDAOBgNVHQ8BAf8EBAMCB4AwEwYDVR0lBAwwCgYIKwYBBQUHAwEwDAYDVR0TAQH/BAIwADAPBgNVHREECDAGhwTLAHEKMAoGCCqGSM49BAMCA0cAMEQCIEln96Ld0nOxmX+4XUT4YOSn6Rn07xPUunTzacvLnzOaAiBuBr6cJ27H8WVoxuejvKhAjjUQmxf7L/UML9RgaOKJlw=="
    let expectedPin = "U3zco4XUyUlB_rJgWmZHKFk1sPuOIH0ut6wDtgylsl0"
    let der = try #require(Data(base64Encoded: derBase64))
    let inside = Date(timeIntervalSince1970: 1_771_027_200)

    #expect(StandaloneTLSVerifier.spkiPin(forCertificateDER: der) == expectedPin)
    #expect(StandaloneTLSVerifier.isValidCertificateDER(
      der, expectedIPBytes: [203, 0, 113, 10], expectedPin: expectedPin, now: inside))
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      der, expectedIPBytes: [203, 0, 113, 11], expectedPin: expectedPin, now: inside))
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      der, expectedIPBytes: [203, 0, 113, 10], expectedPin: srPinString(seed: 5), now: inside))
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      der, expectedIPBytes: [203, 0, 113, 10], expectedPin: expectedPin,
      now: Date(timeIntervalSince1970: 1_767_225_599))) // 1s before NotBefore
    #expect(!StandaloneTLSVerifier.isValidCertificateDER(
      der, expectedIPBytes: [203, 0, 113, 10], expectedPin: expectedPin,
      now: Date(timeIntervalSince1970: 1_775_001_900))) // exact NotAfter rejected (now < NotAfter)
    #expect(StandaloneTLSVerifier.isValidCertificateDER(
      der, expectedIPBytes: [203, 0, 113, 10], expectedPin: expectedPin,
      now: Date(timeIntervalSince1970: 1_775_001_899)))

    // Full SecTrust restricted leaf-anchor evaluation with SSL policy for the IP.
    let cert = try #require(SecCertificateCreateWithData(nil, der as CFData))
    var trust: SecTrust?
    #expect(SecTrustCreateWithCertificates(
      cert, SecPolicyCreateSSL(true, "203.0.113.10" as CFString), &trust) == errSecSuccess)
    let secTrust = try #require(trust)
    let context = try #require(StandaloneTLSContext(
      publicOrigin: "wss://203.0.113.10:443", pin: expectedPin))
    #expect(StandaloneTLSVerifier.evaluate(trust: secTrust, context: context, now: inside))

    let wrongPinContext = try #require(StandaloneTLSContext(
      publicOrigin: "wss://203.0.113.10:443", pin: srPinString(seed: 5)))
    #expect(!StandaloneTLSVerifier.evaluate(trust: secTrust, context: wrongPinContext, now: inside))
  }
}

private func derLength(_ count: Int) -> [UInt8] {
  if count < 128 { return [UInt8(count)] }
  var value = count
  var bytes: [UInt8] = []
  while value > 0 {
    bytes.append(UInt8(value & 0xFF))
    value >>= 8
  }
  bytes.reverse()
  return [UInt8(0x80 | bytes.count)] + bytes
}

private func derTLV(_ tag: UInt8, _ value: [UInt8]) -> [UInt8] {
  [tag] + derLength(value.count) + value
}

private func tlvOctetString(_ value: [UInt8]) -> [UInt8] {
  derTLV(0x04, value)
}
