import Foundation
import Testing
@testable import RemoteKit
private final class MemHostVault: PairingVaultTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var rows: [String: PairingVaultHostRecord] = [:]; private var stamp: TimeInterval = 1_766_000_000
  private var wrote: [String] = []; private var removed: [String] = []; var uploadFails = false
  var uploads: [String] { lock.withLock { wrote } }
  var deletes: [String] { lock.withLock { removed } }
  var legacyRecord: PairingVaultRecord? { lock.withLock { rows[""].map { .init(ciphertext: $0.ciphertext, nonce: $0.nonce, keyID: $0.keyID, updatedAt: $0.updatedAt) } } }
  func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws {
    if uploadFails { throw AccountAPIError.transport("offline") }
    put(hostID, ciphertext: ciphertext, nonce: nonce, keyID: keyID); lock.withLock { wrote.append(hostID) }
  }
  func fetchVaults() async throws -> [PairingVaultHostRecord] { lock.withLock { rows.values.sorted { $0.updatedAt > $1.updatedAt } } }
  func deleteVault(hostID: String) async throws { lock.withLock { rows.removeValue(forKey: hostID); removed.append(hostID) } }
  func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws {
    if uploadFails { throw AccountAPIError.transport("offline") }
    put("", ciphertext: ciphertext, nonce: nonce, keyID: keyID)
  }
  func fetchVault() async throws -> PairingVaultRecord? { legacyRecord }
  func put(_ id: String, ciphertext: String, nonce: String, keyID: String) { lock.withLock { stamp += 1; rows[id] = .init(hostID: id, ciphertext: ciphertext, nonce: nonce, keyID: keyID, updatedAt: Date(timeIntervalSince1970: stamp)) } }
  func row(_ id: String) -> PairingVaultHostRecord? { lock.withLock { rows[id] } }
  func flipByte(_ id: String) { lock.withLock { guard let r = rows[id], var b = Data(base64Encoded: r.ciphertext), !b.isEmpty else { return }; b[0] ^= 1; rows[id] = .init(hostID: r.hostID, ciphertext: b.base64EncodedString(), nonce: r.nonce, keyID: r.keyID, updatedAt: r.updatedAt) } }
  func setKeyID(_ keyID: String, for id: String) { lock.withLock { guard let r = rows[id] else { return }; rows[id] = .init(hostID: r.hostID, ciphertext: r.ciphertext, nonce: r.nonce, keyID: keyID, updatedAt: r.updatedAt) } }
}
private let mhKey = Data(repeating: 0x2a, count: PairingVault.keyByteCount)
private let mhKeyID = mhKey.prefix(4).map { String(format: "%02x", $0) }.joined()
private func mhEntry(_ id: String, host: String, token: String, relay: String? = nil, alias: String? = nil) -> PairingEntry {
  PairingEntry(hostID: id, origin: URL(string: "wss://\(host)")!, relayOrigin: relay.flatMap(URL.init(string:)), token: token, deviceID: "device-\(id)", alias: alias, savedAt: Date(timeIntervalSince1970: 1_766_000_100))
}
private func mhVault(_ t: MemHostVault, key: Data? = mhKey) -> PairingVault { PairingVault(transport: t, keys: InMemVaultKey(key), credentials: InMemCredentials(), origins: InMemOrigin()) }
@Suite("Pairing vault multi-host, collection routes & bridge") struct PairingVaultMultiHostTests {
  private let desk = mhEntry("h-1a2b3c4d", host: "desk-lan", token: "fabricated-desk", alias: "Desk")
  private let studio = mhEntry("h-2b3c4d5e", host: "studio-lan", token: "fabricated-studio", relay: "wss://studio-relay.example")
  private let laptop = mhEntry("h-3c4d5e6f", host: "laptop-lan", token: "fabricated-laptop")
  private var three: [PairingEntry] { [desk, studio, laptop] }
  private func saved(_ t: MemHostVault) async throws -> PairingVault { let v = mhVault(t); for e in three { try await v.save(e) }; return v }
  @Test func multiHostSaveDeleteTamperLegacyAndValidation() async throws {
    let t1 = MemHostVault(), v1 = try await saved(t1), all = try await v1.restoreAll(), byID = Dictionary(uniqueKeysWithValues: all.map { ($0.hostID, $0) })
    #expect((all.count, all.map(\.hostID), Set(three.compactMap { t1.row($0.hostID)?.nonce }).count) == (3, [laptop.hostID, studio.hostID, desk.hostID], 3))
    for e in three {
      let r = try #require(t1.row(e.hostID))
      #expect((byID[e.hostID] == e, r.keyID, !r.ciphertext.contains(e.token), !r.ciphertext.contains("lan"), Data(base64Encoded: r.nonce)?.count) == (true, mhKeyID, true, true, 12))
    }
    try await v1.delete(hostID: studio.hostID)
    #expect((t1.deletes, try await v1.restoreAll().map(\.hostID)) == ([studio.hostID], [laptop.hostID, desk.hostID]))
    try await v1.delete(hostID: "h-00000000"); #expect(t1.deletes == [studio.hostID, "h-00000000"])
    let t2 = MemHostVault(), v2 = mhVault(t2)
    try await v2.save(desk)
    let renamed = mhEntry(desk.hostID, host: "desk-lan", token: "fabricated-desk-v2", alias: "Desk (new)")
    try await v2.save(renamed); #expect(try await v2.restoreAll() == [renamed])
    try await v2.save(mhEntry(desk.hostID, host: "desk-lan", token: "fabricated-desk", alias: ""))
    #expect(try await v2.restoreAll().first?.alias == nil)
    let t3 = MemHostVault(), sealed = try VaultCipher.seal(Data(#"{"origin":"wss://legacy-lan","deviceToken":"fabricated-legacy","deviceId":"device-legacy","savedAt":1766000000}"#.utf8), key: mhKey)
    t3.put("", ciphertext: sealed.ciphertext.base64EncodedString(), nonce: sealed.nonce.base64EncodedString(), keyID: sealed.keyID)
    let opened = try #require(try await mhVault(t3).restoreAll().first)
    #expect((opened.hostID, opened.origin, opened.token, opened.deviceID, opened.alias == nil, opened.relayOrigin == nil) == ("", URL(string: "wss://legacy-lan"), "fabricated-legacy", "device-legacy", true, true))
    #expect(opened.savedAt == Date(timeIntervalSince1970: 1_766_000_000))
    let org3 = InMemOrigin(), snap3 = try #require(try await PairingVault(transport: t3, keys: InMemVaultKey(mhKey), credentials: InMemCredentials(), origins: org3).restore())
    #expect((snap3.deviceToken, snap3.deviceID, org3.loadOrigin()) == ("fabricated-legacy", "device-legacy", "wss://legacy-lan"))
    let t4 = MemHostVault(), v4 = try await saved(t4); t4.flipByte(studio.hostID)
    let r4 = try await v4.restoreReport()
    #expect((r4.entries.map(\.hostID), r4.failures.map(\.hostID), r4.failures.map(\.reason), try await v4.restoreAll().map(\.hostID)) == ([laptop.hostID, desk.hostID], [studio.hostID], [.authenticationFailed], [laptop.hostID, desk.hostID]))
    let t5 = MemHostVault(), v5 = try await saved(t5); t5.setKeyID("deadbeef", for: studio.hostID)
    let r5 = try await v5.restoreReport()
    #expect((r5.entries.map(\.hostID), r5.failures.map(\.hostID), r5.failures.map(\.reason)) == ([laptop.hostID, desk.hostID], [studio.hostID], [.keyMismatch("deadbeef")]))
    await #expect(throws: PairingVaultError.keyMissing) { _ = try await mhVault(t5, key: nil).restoreAll() }
    #expect((try await mhVault(MemHostVault(), key: nil).restoreAll().isEmpty, try await mhVault(MemHostVault(), key: nil).restoreReport().failures.isEmpty) == (true, true))
    let t6 = MemHostVault(), v6 = mhVault(t6)
    for bad in ["", "with/slash", "space host", String(repeating: "a", count: 41)] {
      await #expect(throws: PairingVaultError.invalidHostID(bad)) { try await v6.save(mhEntry(bad, host: "somewhere", token: "fabricated")) }
      await #expect(throws: PairingVaultError.invalidHostID(bad)) { try await v6.delete(hostID: bad) }
    }
    await #expect(throws: PairingVaultError.malformedRecord("empty device token")) { try await v6.save(mhEntry("h-1a2b3c4d", host: "somewhere", token: "   ")) }
    #expect((t6.uploads.isEmpty, t6.deletes.isEmpty) == (true, true))
    let longest = String(repeating: "a", count: PairingVault.hostIDMaxLength)
    try await v6.save(mhEntry(longest, host: "somewhere", token: "fabricated")); #expect(t6.uploads == [longest])
  }
  @Test func accountVaultCollectionRoutes() async throws {
    let base = URL(string: "https://account.example")!, mk: (ScriptedTransport) -> AccountAPI = { AccountAPI(baseURL: base, transport: $0).session("fabricated-session") }
    let t1 = ScriptedTransport(AccountHTTPResponse(status: 204))
    try await mk(t1).uploadVault(hostID: "h-1a2b3c4d", ciphertext: "ct", nonce: "bm9uY2U=", keyID: "abcdef01")
    let r1 = try #require(t1.lastRequest), b1 = try reqJSONObject(r1) as? [String: String]
    #expect((r1.httpMethod, r1.url?.path, r1.value(forHTTPHeaderField: "Authorization"), b1) == ("POST", "/v1/pairing/vaults", "Bearer fabricated-session", ["hostId": "h-1a2b3c4d", "ciphertext": "ct", "nonce": "bm9uY2U=", "keyId": "abcdef01"]))
    let t2 = ScriptedTransport(accResp(200, #"{"vaults":[{"hostId":"h-1","ciphertext":"ct-1","nonce":"nonce-1","keyId":"abcdef01","updatedAt":1766000123}]}"#), accResp(200, #"{"vaults":[]}"#))
    let rows = try await mk(t2).fetchVaults(), row = try #require(rows.first), empty = try await mk(t2).fetchVaults()
    #expect((rows.count, row.hostID, row.ciphertext, row.keyID, row.updatedAt, empty.isEmpty) == (1, "h-1", "ct-1", "abcdef01", Date(timeIntervalSince1970: 1_766_000_123), true))
    #expect(t2.requests.allSatisfy { $0.url?.path == "/v1/pairing/vaults" && $0.httpMethod == "GET" })
    let t3 = ScriptedTransport(AccountHTTPResponse(status: 204)); try await mk(t3).deleteVault(hostID: "h-1a2b3c4d")
    #expect((t3.lastRequest?.httpMethod, t3.lastRequest?.url?.path) == ("DELETE", "/v1/pairing/vaults/h-1a2b3c4d"))
    let t4 = ScriptedTransport(AccountHTTPResponse(status: 204))
    await #expect(throws: AccountAPIError.malformed("DELETE /v1/pairing/vaults/(no host id)")) { try await mk(t4).deleteVault(hostID: "   ") }
    #expect(t4.requests.isEmpty)
    await #expect(throws: AccountAPIError.http(status: 409, message: "vault_limit")) { try await mk(ScriptedTransport(accResp(409, #"{"error":"vault_limit"}"#))).uploadVault(hostID: "h-1a2b3c4d", ciphertext: "ct", nonce: "bm9uY2U=", keyID: "abcdef01") }
  }
  @MainActor @Test func vaultBridgeAdoptRememberAndSessionAdapter() async throws {
    let host = URL(string: "wss://host.example")!, k7 = InMemVaultKey(Data(repeating: 7, count: PairingVault.keyByteCount)), t1 = MemHostVault()
    try await PairingVault(transport: t1, keys: k7, credentials: InMemCredentials(), origins: InMemOrigin()).save(origin: host, token: "host-token", deviceID: "device-1")
    #expect(t1.legacyRecord != nil)
    let c1 = InMemCredentials(), o1 = InMemOrigin()
    if case .restored(let snap) = await VaultBridge(vault: PairingVault(transport: t1, keys: k7, credentials: c1, origins: o1)).adopt() {
      #expect((snap.origin, snap.deviceToken, snap.deviceID, c1.token, c1.deviceID, o1.loadOrigin()) == (host, "host-token", "device-1", "host-token", "device-1", host.absoluteString))
    } else { Issue.record("expected restored") }
    let kNil = InMemVaultKey(nil), c2 = InMemCredentials(token: "mine-token", deviceID: "mine-1"), o2 = InMemOrigin("ws://mine.local")
    if case .needsPairing(let r) = await VaultBridge(vault: PairingVault(transport: t1, keys: kNil, credentials: c2, origins: o2)).adopt() {
      #expect((r, c2.token, c2.deviceID, c2.forgetCount, kNil.deleteCount, o2.loadOrigin()) == ("Pair again on this phone.", "mine-token", "mine-1", 0, 0, "ws://mine.local"))
    } else { Issue.record("expected needsPairing") }
    let kRot = InMemVaultKey(Data(repeating: 2, count: PairingVault.keyByteCount)), c3 = InMemCredentials(token: "mine-token", deviceID: "mine-1")
    if case .needsPairing(let r) = await VaultBridge(vault: PairingVault(transport: t1, keys: kRot, credentials: c3, origins: InMemOrigin())).adopt() {
      #expect((r.hasPrefix("Pair again on this phone"), c3.token, kRot.deleteCount) == (true, "mine-token", 0))
    } else { Issue.record("expected rotated needsPairing") }
    let tFail = MemHostVault(); tFail.uploadFails = true
    let bFail = VaultBridge(vault: PairingVault(transport: tFail, keys: InMemVaultKey(Data(repeating: 3, count: PairingVault.keyByteCount)), credentials: InMemCredentials(), origins: InMemOrigin()))
    #expect((await bFail.remember(origin: host, token: "host-token", deviceID: "d1"), tFail.legacyRecord == nil, bFail.state == .idle) == (false, true, true))
    let tEmpty = MemHostVault(), bEmpty = VaultBridge(vault: PairingVault(transport: tEmpty, keys: InMemVaultKey(Data(repeating: 4, count: PairingVault.keyByteCount)), credentials: InMemCredentials(), origins: InMemOrigin()))
    #expect((await bEmpty.remember(origin: host, token: "   ", deviceID: "d1"), tEmpty.legacyRecord == nil) == (false, true))
    let scripted = ScriptedTransport(accOK(AccountFixture.vaultJSON)), api = AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: scripted)
    let store = AccountStore(api: api, vault: MemoryAccountVault(AccountFixture.session)); store.restoreFromVault()
    let gate = AccountSessionGate(); gate.attach(store)
    let rec = try await SessionBoundVaultTransport(api: api, gate: gate).fetchVault()
    #expect((rec?.keyID, scripted.lastRequest?.value(forHTTPHeaderField: "Authorization")) == ("00010203", "Bearer \(AccountFixture.sessionToken)"))
    let emptyGate = AccountSessionGate(); emptyGate.attach(AccountStore(api: api, vault: MemoryAccountVault(nil)))
    await #expect(throws: AccountAPIError.missingSession) { _ = try await SessionBoundVaultTransport(api: api, gate: emptyGate).fetchVault() }
    #expect(scripted.requests.count == 1)
  }
}
