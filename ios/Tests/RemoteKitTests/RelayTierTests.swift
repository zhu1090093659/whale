import Foundation
import Testing
@testable import RemoteKit
@Suite("Relay tier, announcement, failover & grant") struct RelayTierTests {
  private let hosted = URL(string: "wss://8957f5eb13560cdc.relay.chatwithai.icu")!
  private let derived = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!
  private let lan = URL(string: "ws://192.168.31.220:64302")!
  @Test func announcementDerivationGateAndFailoverWalk() throws {
    let a = RelayAnnouncement(origin: hosted)
    #expect((a.origin, a.secondary, RelayAnnouncement(origin: derived).secondary) == (hosted, derived, hosted))
    for bad in ["wss://relay.example.com", "wss://abc.dsh-market.com", "wss://8957f5eb13560cd.dsh-market.com", "wss://8957f5eb13560cdcf.dsh-market.com", "wss://8957f5eb13560cd-.dsh-market.com", "wss://8957F5EB13560CDC.dsh-market.com", "wss://a.8957f5eb13560cdc.dsh-market.com"] {
      #expect(RelayAnnouncement(origin: URL(string: bad)!).secondary == nil)
    }
    #expect(RelayAnnouncement(origin: URL(string: "http://8957f5eb13560cdc.dsh-market.com:8080")!).secondary == URL(string: "http://8957f5eb13560cdc.relay.chatwithai.icu:8080"))
    #expect((RelayAnnouncement.permits(signedIn: true, tier: .plus), RelayAnnouncement.permits(signedIn: true, tier: .pro), RelayAnnouncement.permits(signedIn: true, tier: .free), RelayAnnouncement.permits(signedIn: true, tier: nil), RelayAnnouncement.permits(signedIn: false, tier: .pro)) == (true, true, false, false, false))
    let pair = OriginFailover(relay: derived, lan: lan).following(a)
    #expect((pair.relay, pair.secondaryRelay, pair.relayCandidates, pair.lan, pair.following(a) == pair) == (hosted, derived, [hosted, derived], lan, true))
    let dup = OriginFailover(relay: hosted, secondaryRelay: hosted, lan: lan)
    #expect((dup.secondaryRelay == nil, dup.relayCandidates) == (true, [hosted]))
    let std = OriginFailover.standard(stored: lan, relay: derived); var sw = FailoverWalk(std)
    #expect(std.secondaryRelay == nil)
    #expect(std.relayCandidates == [derived])
    #expect(sw.isAtEpochStart && sw.role == .lan && sw.origin == lan)
    #expect(sw.step(after: .tls) == .switched(to: .relay, origin: derived))
    #expect(sw.origin == derived)
    #expect(sw.step(after: .unreachable) == .newEpoch)
    #expect(sw.isAtEpochStart && sw.role == .lan && sw.origin == lan)
    for kind in [LinkFailure.Kind.upgradeRejected, .routeMissing, .tls, .unreachable, .dns] {
      var w = FailoverWalk(pair)
      #expect(w.role == .lan && w.origin == lan)
      #expect(w.step(after: kind) == .switched(to: .relay, origin: hosted))
      #expect(w.role == .relay && w.origin == hosted)
    }
    for kind in [LinkFailure.Kind.unauthorized, .refused, .unknown] {
      var w = FailoverWalk(pair)
      #expect(w.step(after: kind) == .held && w.origin == lan)
      #expect(w.step(after: .tls) == .switched(to: .relay, origin: hosted))
    }
    var w = FailoverWalk(pair)
    #expect(w.step(after: .unreachable) == .switched(to: .relay, origin: hosted))
    #expect(w.step(after: .routeMissing) == .switched(to: .relay, origin: derived))
    #expect(w.step(after: .unreachable) == .newEpoch)
    #expect(w.origin == lan && w.role == .lan && w.isAtEpochStart)
    var w2 = FailoverWalk(pair)
    #expect(w2.fail(.tls) && w2.origin == hosted)
    #expect(w2.fail(.tls) && w2.origin == derived)
    #expect(!w2.fail(.tls) && w2.role == .relay && w2.origin == derived)
    w2.beginEpoch()
    #expect(w2.isAtEpochStart && w2.origin == lan && w2.fail(.tls) && w2.origin == hosted)
    let d = scratchDefaults("WhaleRelayTests")
    OriginLedger.setAnnouncement(a, in: d); #expect((OriginLedger.announcement(in: d), OriginLedger.relay(in: d)) == (a, nil))
    OriginLedger.setAnnouncement(nil, in: d); #expect(OriginLedger.announcement(in: d) == nil)
    d.set("wss://bridge.example.com", forKey: OriginLedger.announcementKey)
    let custom = try #require(OriginLedger.announcement(in: d))
    #expect((custom.origin, custom.secondary) == (URL(string: "wss://bridge.example.com"), nil))
  }
  @Test func helloAnnouncementAndGrantVerdict() async throws {
    let ann = BridgeClient.relayAnnouncement(in: .object(["auth": .string("paired"), "relay": .object(["origin": .string(hosted.absoluteString)])]))
    #expect((ann?.origin, ann?.secondary, BridgeClient.relayAnnouncement(in: .object(["auth": .string("paired")])), BridgeClient.relayTierCapability, BridgeClient.relayGrantMethod) == (hosted, derived, nil, "relay.tier.v1", "relay.grant"))
    for bad in [JSONValue.object(["relay": .object(["origin": .int(7)])]), .object(["relay": .object(["origin": .string("not a url")])]), .object(["relay": .object(["origin": .string("file:///etc/hosts")])]), .object(["relay": .object(["origin": .string("wss://")])]), .object(["relay": .string("wss://8957f5eb13560cdc.dsh-market.com")])] {
      #expect(BridgeClient.relayAnnouncement(in: bad) == nil)
    }
    let ext = BridgeClient.relayAnnouncement(in: .object(["relay": .object(["origin": .string("wss://bridge.example.com")])]))
    #expect((ext?.origin, ext?.secondary) == (URL(string: "wss://bridge.example.com"), nil))
    if case .send(let g) = await BridgeClient.relayGrantVerdict(paired: true, capabilities: [BridgeClient.relayTierCapability], grant: { "header.payload.signature" }) {
      let body = decodeJSON(try Envelope.request(id: 7, method: BridgeClient.relayGrantMethod, payload: BridgeClient.relayGrantPayload(g)))
      #expect((body["t"]?.stringValue, body["id"]?.intValue, body["m"]?.stringValue, body["p"], body["p"]?.objectValue?.keys.sorted()) == ("req", 7, "relay.grant", .object(["grant": .string("header.payload.signature")]), ["grant"]))
    } else { Issue.record("expected .send") }
    let calls = TestBox(0), prov: @Sendable () async -> String? = { calls.update { $0 += 1 }; return "header.payload.signature" }
    #expect((await BridgeClient.relayGrantVerdict(paired: true, capabilities: [ProtocolV1.boardCapability], grant: prov), calls.value) == (.notAsked("the host doesn't advertise relay.tier.v1"), 0))
    #expect((await BridgeClient.relayGrantVerdict(paired: false, capabilities: [BridgeClient.relayTierCapability], grant: prov), calls.value) == (.unanswered("this connection isn't paired"), 0))
    #expect(await BridgeClient.relayGrantVerdict(paired: true, capabilities: [BridgeClient.relayTierCapability], grant: { nil }) == .unanswered("this phone has no relay grant to hand over"))
    #expect(await BridgeClient.relayGrantVerdict(paired: true, capabilities: [BridgeClient.relayTierCapability], grant: { "" }) == .unanswered("this phone has no relay grant to hand over"))
  }
  @MainActor @Test func grantRouteAndAccountStoreCaching() async throws {
    let now = Date(timeIntervalSince1970: 1_800_000_000), exp = now.addingTimeInterval(30 * 86_400)
    let gResp: (Date) -> AccountHTTPResponse = { accResp(200, #"{"grant":"header.payload.signature","expiresAt":\#(Int($0.timeIntervalSince1970)),"tier":"plus"}"#) }
    let boot: (String) -> AccountHTTPResponse = { accResp(200, #"{"sessionToken":"\#(AccountFixture.sessionToken)","expiresAt":1802592000,"user":{"id":"\#(AccountFixture.userID)","emailIsPrivate":true,"createdAt":1766000000},"entitlement":{"tier":"\#($0)","source":"appstore"}}"#) }
    let t1 = ScriptedTransport(gResp(Date(timeIntervalSince1970: 1_802_592_000)))
    let g1 = try await AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: t1).session("session-token").relayGrant()
    #expect((t1.lastRequest?.httpMethod, t1.lastRequest?.url?.path, t1.lastRequest?.value(forHTTPHeaderField: "Authorization"), g1.grant, g1.tier, g1.expiresAt) == ("POST", "/v1/relay/grant", "Bearer session-token", "header.payload.signature", .plus, Date(timeIntervalSince1970: 1_802_592_000)))
    await #expect(throws: AccountAPIError.tierRequired) { try await AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: ScriptedTransport(accResp(403, #"{"error":"tier-required"}"#))).session("s").relayGrant() }
    await #expect(throws: AccountAPIError.suspended) { try await AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: ScriptedTransport(AccountFixture.suspended)).session("s").relayGrant() }
    await #expect(throws: AccountAPIError.unauthorized) { try await AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: ScriptedTransport(AccountFixture.unauthorized)).session("s").relayGrant() }
    let mk: (ScriptedTransport) -> AccountStore = { AccountStore(api: AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: $0), vault: MemoryAccountVault()) }
    let t2 = ScriptedTransport(boot("plus"), gResp(exp), gResp(exp)), s2 = mk(t2)
    try await s2.signIn(identityToken: "h.p.s", nonce: "n")
    #expect((s2.followsRelayAnnouncement, await s2.relayGrant(now: now), await s2.relayGrant(now: now), t2.requests.count) == (true, "header.payload.signature", "header.payload.signature", 2))
    #expect((await s2.relayGrant(now: exp.addingTimeInterval(-2 * 86_400)), t2.requests.count) == ("header.payload.signature", 3))
    let t3 = ScriptedTransport(boot("free")), s3 = mk(t3); try await s3.signIn(identityToken: "h.p.s", nonce: "n")
    #expect((s3.followsRelayAnnouncement, await s3.relayGrant(now: now), t3.requests.count) == (false, nil, 1))
    let t4 = ScriptedTransport(), s4 = mk(t4)
    #expect((s4.followsRelayAnnouncement, await s4.relayGrant(now: now), t4.requests.isEmpty) == (false, nil, true))
    let ref = accResp(403, #"{"error":"tier-required"}"#), t5 = ScriptedTransport(boot("plus"), ref, ref), s5 = mk(t5)
    try await s5.signIn(identityToken: "h.p.s", nonce: "n")
    #expect((await s5.relayGrant(now: now), await s5.relayGrant(now: now), t5.requests.count) == (nil, nil, 3))
    let s6 = mk(ScriptedTransport(boot("plus"), gResp(exp), AccountHTTPResponse(status: 503)))
    try await s6.signIn(identityToken: "h.p.s", nonce: "n"); _ = await s6.relayGrant(now: now)
    #expect(await s6.relayGrant(now: exp.addingTimeInterval(-3 * 86_400)) == "header.payload.signature")
  }
}
