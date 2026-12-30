import Foundation
import Testing
@testable import RemoteKit
private struct HLRefusal: Error {}
private func hlSuite() -> (name: String, defaults: UserDefaults) {
  let n = "RemoteKitHostLedgerTests." + UUID().uuidString, d = UserDefaults(suiteName: n)!
  d.removePersistentDomain(forName: n); return (n, d)
}
private func hlHost(_ id: String, alias: String = "", origin: String = "ws://127.0.0.1:19395", deviceID: String = "device-1", usedAt: Double = 1_000) -> PairedHost {
  let s = Date(timeIntervalSince1970: usedAt)
  return PairedHost(id: id, alias: alias, origin: origin, deviceID: deviceID, pairedAt: s, lastUsedAt: s, vaultHostID: "vault-1")
}
@Suite("host ledger, paired host & quota") struct HostLedgerTests {
  @Test func addPersistOrderSwitchRenameAndRefusals() throws {
    let s1 = hlSuite(), v1 = InMemSecrets(), l1 = HostLedger(suiteName: s1.name, secrets: v1)
    #expect((l1.hosts.isEmpty, l1.activeID == nil, l1.active == nil, l1.host(id: "h-1a2b3c4d") == nil) == (true, true, true, true))
    #expect(throws: HostLedgerError.unknownHost("h-ffffffff")) { try l1.setActive("h-ffffffff") }
    #expect(throws: HostLedgerError.emptyToken) { try l1.add(hlHost("h-1a2b3c4d"), token: "   ") }
    #expect(throws: HostLedgerError.emptyID) { try l1.add(hlHost(""), token: "tok") }
    #expect((s1.defaults.string(forKey: "WhaleActiveHostID") == nil, s1.defaults.data(forKey: "WhalePairedHosts") == nil) == (true, true))
    let p = hlHost("h-1a2b3c4d", alias: "Mac", origin: "ws://192.168.1.20:19395", deviceID: "device-9")
    try l1.add(p, token: "fixture-bearer-A1")
    #expect((try l1.token(for: p.id), try v1.loadString(account: "device-token.h-1a2b3c4d"), try v1.loadString(account: "device-id.h-1a2b3c4d"), l1.hosts, l1.active) == ("fixture-bearer-A1", "fixture-bearer-A1", "device-9", [p], p))
    #expect((s1.defaults.string(forKey: "WhaleActiveHostID"), s1.defaults.string(forKey: UserDefaultsOriginStore.key)) == (p.id, p.origin))
    let raw = String(decoding: try #require(s1.defaults.data(forKey: "WhalePairedHosts")), as: UTF8.self)
    #expect((raw.hasPrefix("["), raw.contains("lastUsedAt"), raw.contains("vaultHostID"), !raw.contains("fixture-bearer-A1"), !raw.lowercased().contains("token")) == (true, true, true, true, true))
    let next = HostLedger(suiteName: s1.name, secrets: v1)
    #expect((next.hosts, next.activeID, try next.token(for: p.id)) == ([p], p.id, "fixture-bearer-A1"))
    let s2 = hlSuite(), v2 = InMemSecrets(), early = Date(timeIntervalSince1970: 1_000), late = Date(timeIntervalSince1970: 9_000)
    let l2 = HostLedger(suiteName: s2.name, secrets: v2, now: { early })
    try l2.add(hlHost("h-aaaaaaaa", origin: "ws://192.168.1.20:19395", usedAt: 1_000), token: "t-a")
    try l2.add(hlHost("h-bbbbbbbb", origin: "ws://192.168.1.21:19395", usedAt: 5_000), token: "t-b")
    #expect((l2.hosts.map(\.id), l2.activeID) == (["h-bbbbbbbb", "h-aaaaaaaa"], "h-bbbbbbbb"))
    let l2Late = HostLedger(suiteName: s2.name, secrets: v2, now: { late })
    try l2Late.setActive("h-aaaaaaaa")
    #expect((l2Late.activeID, l2Late.hosts.map(\.id), l2Late.host(id: "h-aaaaaaaa")?.lastUsedAt, s2.defaults.string(forKey: UserDefaultsOriginStore.key)) == ("h-aaaaaaaa", ["h-aaaaaaaa", "h-bbbbbbbb"], late, "ws://192.168.1.20:19395"))
    let s3 = hlSuite(), l3 = HostLedger(suiteName: s3.name, secrets: InMemSecrets())
    try l3.add(hlHost("h-bbbbbbbb", usedAt: 1_000), token: "t-b"); try l3.add(hlHost("h-aaaaaaaa", usedAt: 1_000), token: "t-a")
    #expect((l3.hosts.map(\.id), l3.activeID) == (["h-aaaaaaaa", "h-bbbbbbbb"], "h-aaaaaaaa"))
    let s4 = hlSuite(), l4 = HostLedger(suiteName: s4.name, secrets: InMemSecrets())
    try l4.add(hlHost("h-11111111", origin: "ws://192.168.1.20:19395"), token: "t-1")
    try l4.add(hlHost("h-22222222", origin: "ws://192.168.1.20:40045"), token: "t-2")
    try l4.add(hlHost("h-33333333", origin: "ws://192.168.1.20:51000"), token: "t-3")
    #expect((l4.host(id: "h-11111111")?.alias, l4.host(id: "h-22222222")?.alias, l4.host(id: "h-33333333")?.alias) == ("192.168.1.20", "192.168.1.20 2", "192.168.1.20 3"))
    l4.rename("h-11111111", to: "  Desk Mac  "); l4.rename("h-22222222", to: "Desk Mac")
    l4.rename("h-11111111", to: "   "); l4.rename("h-ffffffff", to: "Ghost"); l4.rename("h-22222222", to: "Desk Mac 2")
    #expect((l4.host(id: "h-11111111")?.alias, l4.host(id: "h-22222222")?.alias, l4.hosts.count) == ("Desk Mac", "Desk Mac 2", 3))
  }
  @Test func forgetLandingCorruptAndStaleActive() throws {
    let s1 = hlSuite(), v1 = InMemSecrets(), l1 = HostLedger(suiteName: s1.name, secrets: v1, now: { Date(timeIntervalSince1970: 9_000) })
    let a = hlHost("h-aaaaaaaa", origin: "ws://192.168.1.20:19395", usedAt: 1_000), b = hlHost("h-bbbbbbbb", origin: "ws://192.168.1.21:19395", usedAt: 2_000), c = hlHost("h-cccccccc", origin: "ws://192.168.1.22:19395", usedAt: 3_000)
    for p in [a, b, c] { try l1.add(p, token: "tok-" + p.id) }
    try l1.setActive(b.id); #expect(l1.hosts.map(\.id) == ["h-bbbbbbbb", "h-cccccccc", "h-aaaaaaaa"])
    try l1.forget(b.id)
    #expect((l1.host(id: b.id) == nil, l1.hosts.map(\.id), l1.activeID, s1.defaults.string(forKey: UserDefaultsOriginStore.key)) == (true, ["h-cccccccc", "h-aaaaaaaa"], c.id, c.origin))
    #expect((try v1.loadString(account: "device-token.h-bbbbbbbb"), try v1.loadString(account: "device-id.h-bbbbbbbb"), try v1.loadString(account: "device-token.h-cccccccc")) == (nil, nil, "tok-h-cccccccc"))
    try l1.forget(a.id); #expect((l1.activeID, l1.hosts.map(\.id), s1.defaults.string(forKey: UserDefaultsOriginStore.key)) == (c.id, [c.id], c.origin))
    v1.failRemove = HLRefusal(); #expect(throws: HLRefusal.self) { try l1.forget(c.id) }; #expect(l1.activeID == c.id)
    v1.failRemove = nil; try l1.forget(c.id); try l1.forget(c.id); try l1.forget("h-ffffffff")
    #expect((l1.hosts.isEmpty, l1.activeID == nil, l1.active == nil, s1.defaults.string(forKey: "WhaleActiveHostID") == nil, v1.keys.isEmpty, s1.defaults.string(forKey: UserDefaultsOriginStore.key)) == (true, true, true, true, true, c.origin))
    #expect(String(decoding: try #require(s1.defaults.data(forKey: "WhalePairedHosts")), as: UTF8.self) == "[]")
    let s2 = hlSuite(), l2 = HostLedger(suiteName: s2.name, secrets: InMemSecrets()), viewed = hlHost("h-aaaaaaaa", usedAt: 1_000)
    try l2.add(viewed, token: "t-a"); try l2.add(hlHost("h-bbbbbbbb", usedAt: 2_000), token: "t-b")
    l2.recordLanding(sessionID: "session-7", for: viewed.id)
    #expect((l2.host(id: viewed.id)?.lastSessionID, l2.host(id: viewed.id)?.lastUsedAt, l2.hosts.map(\.id)) == ("session-7", viewed.lastUsedAt, ["h-bbbbbbbb", "h-aaaaaaaa"]))
    l2.recordLanding(sessionID: nil, for: viewed.id); #expect(l2.host(id: viewed.id)?.lastSessionID == nil)
    l2.recordLanding(sessionID: "session-9", for: viewed.id); l2.recordLanding(sessionID: "", for: viewed.id); l2.recordLanding(sessionID: "session-9", for: "h-ffffffff")
    #expect((l2.host(id: viewed.id)?.lastSessionID == nil, l2.hosts.count) == (true, 2))
    let s3 = hlSuite()
    s3.defaults.set(Data("not the list".utf8), forKey: "WhalePairedHosts"); s3.defaults.set("h-1a2b3c4d", forKey: "WhaleActiveHostID")
    let l3 = HostLedger(suiteName: s3.name, secrets: InMemSecrets())
    #expect((l3.hosts.isEmpty, l3.activeID == nil) == (true, true))
    try l3.add(hlHost("h-1a2b3c4d"), token: "tok")
    #expect((l3.hosts.count, l3.activeID) == (1, "h-1a2b3c4d"))
    s3.defaults.set("h-ffffffff", forKey: "WhaleActiveHostID")
    #expect((l3.hosts.count, l3.activeID == nil, l3.active == nil) == (1, true, true))
  }
  @Test func legacyAdoptionMintAliasAndQuota() throws {
    let s1 = hlSuite(), v1 = InMemSecrets()
    try v1.storeString("legacy-token", account: SecretStore.deviceTokenAccount); try v1.storeString("legacy-device", account: SecretStore.deviceIDAccount)
    #expect((HostLedger(suiteName: s1.name, secrets: v1).hosts.isEmpty, v1.keys) == (true, [SecretStore.deviceTokenAccount, SecretStore.deviceIDAccount]))
    s1.defaults.set("ws://192.168.1.20:19395", forKey: UserDefaultsOriginStore.key)
    let l1 = HostLedger(suiteName: s1.name, secrets: v1), adopted = try #require(l1.hosts.first)
    #expect((adopted.origin, adopted.alias, adopted.deviceID, adopted.id.hasPrefix("h-"), adopted.vaultHostID, adopted.relayOrigin == nil) == ("ws://192.168.1.20:19395", "192.168.1.20", "legacy-device", true, "", true))
    #expect((adopted.lastSessionID == nil, l1.activeID, try l1.token(for: adopted.id), try v1.loadString(account: "device-id." + adopted.id), s1.defaults.string(forKey: UserDefaultsOriginStore.key)) == (true, adopted.id, "legacy-token", "legacy-device", adopted.origin))
    let l2 = HostLedger(suiteName: s1.name, secrets: v1), l3 = HostLedger(suiteName: s1.name, secrets: v1)
    #expect((l2.hosts.count, l3.hosts.map(\.id), v1.keys) == (1, [adopted.id], [SecretStore.deviceTokenAccount, SecretStore.deviceIDAccount, "device-token." + adopted.id, "device-id." + adopted.id]))
    try l1.add(hlHost("h-22222222", alias: "Attic", origin: "ws://192.168.1.21:19395"), token: "t-2")
    #expect(HostLedger(suiteName: s1.name, secrets: v1).hosts.map(\.id).sorted() == ["h-22222222", adopted.id].sorted())
    let id = PairedHost.mintID(), hex = id.dropFirst(2)
    #expect((id.count, id.hasPrefix("h-"), hex.count, hex.allSatisfy { $0.isHexDigit && !$0.isUppercase }, PairedHost.mintID() != PairedHost.mintID()) == (10, true, 8, true, true))
    #expect((PairedHost.defaultAlias(forOrigin: "ws://192.168.1.20:19395"), PairedHost.defaultAlias(forOrigin: "wss://abc.dsh-market.com"), PairedHost.defaultAlias(forOrigin: "  ws://127.0.0.1:40045  "), PairedHost.defaultAlias(forOrigin: "not an origin"), PairedHost.defaultAlias(forOrigin: "   ")) == ("192.168.1.20", "abc.dsh-market.com", "127.0.0.1", "not an origin", "Host"))
    #expect((HostQuota.limit(for: .free), HostQuota.limit(for: .plus), HostQuota.limit(for: .pro), HostQuota.canAdd(hostCount: 0, tier: .free), HostQuota.canAdd(hostCount: 1, tier: .free), HostQuota.canAdd(hostCount: 2, tier: .free)) == (1, nil, nil, true, false, false))
    #expect((HostQuota.canAdd(hostCount: 9, tier: .plus), HostQuota.canAdd(hostCount: 9, tier: .pro)) == (true, true))
  }
}

@Suite("multi-host main link isolation") struct MainLinkIsolationTests {
  private let fallback = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!

  @Test func launchBindsActiveHostOriginAndTokenIgnoringStaleGlobalOrigin() throws {
    let s = hlSuite(), l = HostLedger(suiteName: s.name, secrets: InMemSecrets())
    let mac = PairedHost(id: "h-mac00001", alias: "Mac", origin: "wss://8957f5eb13560cdc.dsh-market.com", deviceID: "dev-mac", pairedAt: Date(timeIntervalSince1970: 1_000), lastUsedAt: Date(timeIntervalSince1970: 2_000))
    let local = PairedHost(id: "h-loc00001", alias: "local1", origin: "wss://91bfa271f7be2172.dsh-market.com", deviceID: "dev-local", pairedAt: Date(timeIntervalSince1970: 1_000), lastUsedAt: Date(timeIntervalSince1970: 1_500), vaultHostID: "vh-loc")
    try l.add(mac, token: "mac-token")
    try l.add(local, token: "local1-token")
    try l.setActive(local.id)
    // Reproduce the polluted phone state: WhaleActiveHostID is local1, global WhaleOrigin points at Mac.
    s.defaults.set("wss://8957f5eb13560cdc.dsh-market.com", forKey: UserDefaultsOriginStore.key)

    let plan = OriginFailover.ledgerPlan(
      active: l.active,
      storedOrigin: s.defaults.string(forKey: UserDefaultsOriginStore.key),
      relayInDefaults: fallback,
      defaultOrigin: fallback)
    #expect(plan.credentialHostID == local.id)
    #expect(plan.activeOrigin.absoluteString == "wss://91bfa271f7be2172.dsh-market.com")
    #expect(plan.pair.relay.absoluteString == "wss://91bfa271f7be2172.dsh-market.com")
    #expect(plan.pair.lan == nil)
    let vaultID = try #require(plan.credentialHostID)
    #expect(try l.token(for: vaultID) == "local1-token")

    let noHost = OriginFailover.ledgerPlan(active: nil, storedOrigin: "wss://8957f5eb13560cdc.dsh-market.com", relayInDefaults: nil, defaultOrigin: fallback)
    #expect((noHost.credentialHostID, noHost.pair.relay) == (nil, fallback))
  }

  @Test func strictHostMatchAndVaultTargetNeverGuessByMissingVaultID() {
    let macRelay = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!
    let localRelay = URL(string: "wss://91bfa271f7be2172.dsh-market.com")!
    let lan = URL(string: "ws://192.168.1.20:19400")!
    let secondary = URL(string: "wss://91bfa271f7be2172.relay.chatwithai.icu")!
    #expect(!OriginFailover.sameDialHost(lan, macRelay))
    #expect(OriginFailover.sameDialHost(localRelay, secondary))
    #expect(!OriginFailover.sameDialHost(macRelay, localRelay))

    // Mac lacks vaultHostID; legacy blind code would overwrite Mac's token with local1's snapshot.
    let mac = PairedHost(id: "h-mac00001", alias: "Mac", origin: macRelay.absoluteString, deviceID: "dev-mac", pairedAt: Date(), lastUsedAt: Date())
    let local = PairedHost(id: "h-loc00001", alias: "local1", origin: localRelay.absoluteString, deviceID: "dev-local", pairedAt: Date(), lastUsedAt: Date(), vaultHostID: "vh-loc")
    #expect(OriginFailover.hostMatchingVaultOrigin(localRelay, in: [mac, local])?.id == local.id)
    #expect(OriginFailover.hostMatchingVaultOrigin(macRelay, in: [mac, local])?.id == mac.id)
    #expect(OriginFailover.hostMatchingVaultOrigin(lan, in: [mac, local]) == nil)
    #expect(OriginFailover.host(mac, matches: secondary) == false)
    #expect(OriginFailover.host(local, matches: secondary) == true)
  }

  @Test func updateOriginSyncsLedgerAndGlobalKeyAndDropsMismatchedRelay() throws {
    let s = hlSuite(), l = HostLedger(suiteName: s.name, secrets: InMemSecrets())
    var h = hlHost("h-loc00001", origin: "wss://8957f5eb13560cdc.dsh-market.com")
    h.relayOrigin = "wss://8957f5eb13560cdc.relay.chatwithai.icu"
    try l.add(h, token: "tok")
    l.updateOrigin("wss://91bfa271f7be2172.dsh-market.com", for: h.id)
    #expect(l.host(id: h.id)?.origin == "wss://91bfa271f7be2172.dsh-market.com")
    #expect(l.host(id: h.id)?.relayOrigin == nil)
    #expect(s.defaults.string(forKey: UserDefaultsOriginStore.key) == "wss://91bfa271f7be2172.dsh-market.com")
    let plan = OriginFailover.ledgerPlan(active: l.active, storedOrigin: "wss://8957f5eb13560cdc.dsh-market.com", relayInDefaults: fallback, defaultOrigin: fallback)
    #expect(plan.pair.relay.absoluteString == "wss://91bfa271f7be2172.dsh-market.com")
  }
}
