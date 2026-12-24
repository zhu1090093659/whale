import Foundation
import Testing
@testable import RemoteKit
private final class DeletionVault: PairingVaultTransport, @unchecked Sendable {
  struct Offline: Error {}
  private let lock = NSLock()
  private var rows: [String: PairingVaultHostRecord] = [:]; private var removed: [String] = []; private var seals = 0
  var deletesFail = false, fetchFails = false, nextStamp = Date(timeIntervalSince1970: 1_766_000_000)
  var listed: [String] { lock.withLock { rows.keys.sorted() } }
  var deletes: [String] { lock.withLock { removed } }
  func row(_ id: String) -> PairingVaultHostRecord? { lock.withLock { rows[id] } }
  func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws { lock.withLock { rows[hostID] = .init(hostID: hostID, ciphertext: ciphertext, nonce: nonce, keyID: keyID, updatedAt: nextStamp) } }
  func fetchVaults() async throws -> [PairingVaultHostRecord] { if fetchFails { throw Offline() }; return lock.withLock { rows.values.sorted { $0.updatedAt > $1.updatedAt } } }
  func deleteVault(hostID: String) async throws { if deletesFail { throw Offline() }; lock.withLock { _ = rows.removeValue(forKey: hostID); removed.append(hostID) } }
  func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws { throw Offline() }
  func fetchVault() async throws -> PairingVaultRecord? { nil }
  func putRow(_ id: String, ciphertext: String, updatedAt: Date) { lock.withLock { rows[id] = .init(hostID: id, ciphertext: ciphertext, nonce: Data(repeating: 0, count: 12).base64EncodedString(), keyID: "ffffffff", updatedAt: updatedAt) } }
  func putForeign(_ id: String, updatedAt: Date) { lock.withLock { seals += 1; rows[id] = .init(hostID: id, ciphertext: Data("foreign-\(id)-\(seals)".utf8).base64EncodedString(), nonce: Data(repeating: 0, count: 12).base64EncodedString(), keyID: "ffffffff", updatedAt: updatedAt) } }
}
@Suite("a deleted host does not come back") struct PairingVaultDeletionTests {
  private static let day = Date(timeIntervalSince1970: 1_766_000_000), hr: TimeInterval = 3_600
  private func vault(_ t: DeletionVault, _ d: InMemDeletions, keys: InMemVaultKey = InMemVaultKey(nil), account: @escaping @Sendable () async -> String? = { nil }) -> PairingVault {
    PairingVault(transport: t, keys: keys, credentials: InMemCredentials(), origins: InMemOrigin(), deletions: d, accountScope: account, now: { Self.day })
  }
  private func entry(_ id: String, origin: String = "ws://192.168.31.185:18098") -> PairingEntry {
    PairingEntry(hostID: id, origin: URL(string: origin)!, token: "token-\(id)", deviceID: "device-\(id)", alias: nil, savedAt: Self.day)
  }
  @Test func failedDeleteHidesFinishesAcceptsRePairAndKeepsOthers() async throws {
    let t1 = DeletionVault(), d1 = InMemDeletions(), v1 = vault(t1, d1)
    try await v1.save(entry("vh-gone")); let sealed = t1.row("vh-gone")?.ciphertext
    #expect(try await v1.restoreAll().map(\.hostID) == ["vh-gone"])
    t1.deletesFail = true; await #expect(throws: DeletionVault.Offline.self) { try await v1.delete(hostID: "vh-gone") }
    #expect((d1.pendingDeletions().map(\.hostID), d1.pendingDeletions().first?.rowCiphertext, t1.listed, try await v1.restoreAll().isEmpty, try await v1.restoreReport().failures.isEmpty) == (["vh-gone"], sealed, ["vh-gone"], true, true))
    t1.deletesFail = false
    #expect((try await v1.restoreAll().isEmpty, t1.listed.isEmpty, t1.deletes, d1.pendingDeletions().isEmpty) == (true, true, ["vh-gone"], true))
    try await v1.save(entry("vh-gone")); try await v1.delete(hostID: "vh-gone")
    #expect((d1.pendingDeletions().isEmpty, t1.listed.isEmpty, try await v1.restoreAll().isEmpty) == (true, true, true))
    let t2 = DeletionVault(), d2 = InMemDeletions(), v2 = vault(t2, d2)
    try await v2.save(entry("vh-gone")); t2.nextStamp = Self.day.addingTimeInterval(-Self.hr); try await v2.save(entry("vh-stays", origin: "ws://192.168.31.185:18099"))
    t2.deletesFail = true; await #expect(throws: DeletionVault.Offline.self) { try await v2.delete(hostID: "vh-gone") }
    #expect(try await v2.restoreAll().map(\.hostID) == ["vh-stays"])
    t2.nextStamp = Self.day.addingTimeInterval(2 * Self.hr); try await v2.save(entry("vh-gone")); t2.deletesFail = false
    #expect((d2.pendingDeletions().map(\.hostID), Set(try await v2.restoreAll().map(\.hostID)), t2.deletes.isEmpty) == (["vh-gone"], ["vh-gone", "vh-stays"], true))
  }
  @Test func crossAccountIsolationForeignRewriteAndUnknownRow() async throws {
    let d1 = InMemDeletions(), tA = DeletionVault(), vA = vault(tA, d1)
    try await vA.save(entry("vh-a")); tA.deletesFail = true; await #expect(throws: DeletionVault.Offline.self) { try await vA.delete(hostID: "vh-a") }
    let rem = try #require(d1.pendingDeletions().first); #expect(rem.rowCiphertext != nil)
    let tB = DeletionVault(), vB = vault(tB, d1)
    tB.nextStamp = Self.day.addingTimeInterval(-2 * Self.hr); try await vB.save(entry("vh-a"))
    tB.nextStamp = Self.day.addingTimeInterval(-3 * Self.hr); try await vB.save(entry("vh-b", origin: "ws://192.168.31.185:18099"))
    #expect((Set(try await vB.restoreAll().map(\.hostID)), tB.deletes.isEmpty, tB.listed, d1.pendingDeletions()) == (["vh-a", "vh-b"], true, ["vh-a", "vh-b"], [rem]))
    let t2 = DeletionVault(), d2 = InMemDeletions(), v2 = vault(t2, d2)
    try await v2.save(entry("vh-x")); let s2 = try #require(t2.row("vh-x")?.ciphertext)
    d2.rememberDeletion(.init(hostID: "vh-x", rowCiphertext: s2, deletedAt: Self.day))
    t2.putForeign("vh-x", updatedAt: Self.day.addingTimeInterval(Self.hr))
    let rep2 = try await v2.restoreReport()
    #expect((rep2.entries.isEmpty, rep2.failures.map(\.hostID), t2.deletes.isEmpty, t2.listed) == (true, ["vh-x"], true, ["vh-x"]))
    let t3 = DeletionVault(), d3 = InMemDeletions(), v3 = vault(t3, d3)
    try await v3.save(entry("vh-z")); t3.fetchFails = true; t3.deletesFail = true
    await #expect(throws: DeletionVault.Offline.self) { try await v3.delete(hostID: "vh-z") }
    #expect((d3.pendingDeletions().map(\.hostID), d3.pendingDeletions().first?.rowCiphertext == nil) == (["vh-z"], true))
    t3.fetchFails = false; t3.deletesFail = false
    #expect((try await v3.restoreAll().map(\.hostID), t3.deletes.isEmpty) == (["vh-z"], true))
  }
  @Test func accountScopedTombstonesAndBackwardCompatDecode() async throws {
    let d1 = InMemDeletions(), tA = DeletionVault(), vA = vault(tA, d1, account: { "acct-a" })
    try await vA.save(entry("vh-a")); tA.deletesFail = true; await #expect(throws: DeletionVault.Offline.self) { try await vA.delete(hostID: "vh-a") }
    let rem = try #require(d1.pendingDeletions().first), sealed = try #require(rem.rowCiphertext)
    #expect(rem.accountID == "acct-a")
    let tB = DeletionVault(); tB.putRow("vh-a", ciphertext: sealed, updatedAt: Self.day)
    let vB = vault(tB, d1, account: { "acct-b" }); tB.nextStamp = Self.day.addingTimeInterval(-Self.hr); try await vB.save(entry("vh-b", origin: "ws://192.168.31.185:18099"))
    let repB = try await vB.restoreReport()
    #expect((repB.entries.map(\.hostID), repB.failures.map(\.hostID), tB.deletes.isEmpty, tB.listed, d1.pendingDeletions()) == (["vh-b"], ["vh-a"], true, ["vh-a", "vh-b"], [rem]))
    let d2 = InMemDeletions(), t2 = DeletionVault(), v2 = vault(t2, d2, account: { "acct-a" })
    try await v2.save(entry("vh-gone")); let s2 = try #require(t2.row("vh-gone")?.ciphertext)
    t2.deletesFail = true; await #expect(throws: DeletionVault.Offline.self) { try await v2.delete(hostID: "vh-gone") }
    #expect((d2.pendingDeletions().first?.accountID, d2.pendingDeletions().first?.rowCiphertext, try await v2.restoreAll().isEmpty) == ("acct-a", s2, true))
    t2.deletesFail = false; #expect((try await v2.restoreAll().isEmpty, t2.listed.isEmpty, t2.deletes, d2.pendingDeletions().isEmpty) == (true, true, ["vh-gone"], true))
    let d3 = InMemDeletions(), t3 = DeletionVault(), v3 = vault(t3, d3, account: { "acct-a" })
    try await v3.save(entry("vh-x")); let s3 = try #require(t3.row("vh-x")?.ciphertext)
    t3.deletesFail = true; await #expect(throws: DeletionVault.Offline.self) { try await v3.delete(hostID: "vh-x") }
    t3.deletesFail = false; t3.putRow("vh-x", ciphertext: s3 + "-again", updatedAt: Self.day.addingTimeInterval(2 * Self.hr))
    #expect((try await v3.restoreAll().isEmpty, t3.deletes.isEmpty, t3.listed) == (true, true, ["vh-x"]))
    let d4 = InMemDeletions(), t4 = DeletionVault(), k4 = InMemVaultKey(nil), who = TestBox<String?>("acct-a")
    let v4 = vault(t4, d4, keys: k4, account: { who.value })
    try await v4.save(entry("vh-z")); t4.fetchFails = true; t4.deletesFail = true
    await #expect(throws: DeletionVault.Offline.self) { try await v4.delete(hostID: "vh-z") }
    #expect((d4.pendingDeletions().first?.rowCiphertext == nil, d4.pendingDeletions().first?.accountID) == (true, "acct-a"))
    who.update { $0 = "acct-b" }
    let t4B = DeletionVault(), v4B = vault(t4B, d4, keys: k4, account: { who.value }); try await v4B.save(entry("vh-z"))
    #expect((try await v4B.restoreAll().map(\.hostID), t4B.deletes.isEmpty, t4B.listed) == (["vh-z"], true, ["vh-z"]))
    who.update { $0 = "acct-a" }; t4.fetchFails = false; t4.deletesFail = false
    #expect((try await v4.restoreAll().isEmpty, t4.deletes, t4.listed.isEmpty, d4.pendingDeletions().isEmpty) == (true, ["vh-z"], true, true))
    let old = try JSONDecoder().decode([PairingDeletion].self, from: Data(#"[{"hostID":"vh-a","rowCiphertext":"AAAA","deletedAt":766000000}]"#.utf8))
    #expect((old, old.first?.accountID) == ([PairingDeletion(hostID: "vh-a", rowCiphertext: "AAAA", deletedAt: Date(timeIntervalSinceReferenceDate: 766_000_000))], nil))
    let suite = "PairingVaultDeletionTests-\(UUID().uuidString)", ud = try #require(UserDefaults(suiteName: suite)); defer { ud.removePersistentDomain(forName: suite) }
    ud.set(Data("not the list".utf8), forKey: UserDefaultsPairingDeletionStore.key)
    #expect(UserDefaultsPairingDeletionStore(suiteName: suite).pendingDeletions().isEmpty)
  }
}
