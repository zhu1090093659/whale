import Foundation
import Testing
@testable import RemoteKit
@Suite("push relay wire & registration (§10)") struct PushRelayTests {
  private let relayToken = "relay-token-under-test", expiresAt = Date(timeIntervalSince1970: 1_801_100_776)
  private let devHex = "00ab0fff", rotHex = "feedface", bundle = "dev.example.whale.tests", fpHex = String(repeating: "ab", count: 32)
  private var ticketResp: AccountHTTPResponse { accResp(200, #"{"ok":true,"relayToken":"\#(relayToken)","expiresAt":1801100776000}"#) }
  private var delResp: AccountHTTPResponse { accResp(200, #"{"ok":true}"#) }
  private func reg(token: String = "00ab0fff", fp: String? = nil, bundle: String = "dev.example.whale.tests", cards: [PushRegistration.LiveActivityToken] = []) -> PushRelay.Registration? {
    .init(deviceToken: token, environment: .sandbox, bundle: bundle, fingerprint: fp ?? fpHex, liveActivities: cards)
  }
  @Test func wireBodiesValidationFingerprintAndRelayToken() async throws {
    let t1 = ScriptedTransport(ticketResp, delResp), api1 = AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: t1).session("session-token")
    let card = try #require(PushRegistration.LiveActivityToken(activityId: "activity-1", token: devHex, sessionID: "sess-1"))
    let ticket = try await api1.registerPushDevice(try #require(reg(cards: [card])))
    let r1 = try #require(t1.lastRequest), b1 = try reqJSONObject(r1), cards = try #require(b1["liveActivities"] as? [[String: Any]])
    #expect((ticket.relayToken, ticket.expiresAt, r1.httpMethod, r1.url?.path, r1.value(forHTTPHeaderField: "Authorization"), r1.value(forHTTPHeaderField: "Content-Type")) == (relayToken, expiresAt, "POST", "/v1/push/devices", "Bearer session-token", "application/json"))
    #expect((Set(b1.keys), b1["deviceToken"] as? String, b1["environment"] as? String, b1["bundle"] as? String, b1["platform"] as? String, b1["fingerprint"] as? String) == (["deviceToken", "environment", "bundle", "platform", "fingerprint", "liveActivities"], devHex, "sandbox", bundle, "ios", fpHex))
    #expect((cards.count, Set(cards[0].keys), cards[0]["activityId"] as? String, cards[0]["token"] as? String, cards[0]["sessionId"] as? String) == (1, ["activityId", "token", "sessionId"], "activity-1", devHex, "sess-1"))
    let bareReg = try #require(reg()), noCards = try #require(try JSONSerialization.jsonObject(with: try AccountAPI.encode(bareReg)) as? [String: Any])
    #expect((Set(noCards.keys), noCards["liveActivities"] == nil) == (["deviceToken", "environment", "bundle", "platform", "fingerprint"], true))
    try await api1.unregisterPushDevice(token: devHex)
    let r2 = try #require(t1.lastRequest)
    #expect((r2.httpMethod, r2.url?.path, r2.value(forHTTPHeaderField: "Authorization"), r2.httpBody == nil) == ("DELETE", "/v1/push/devices/\(devHex)", "Bearer session-token", true))
    for bad in [reg(token: "00ab0"), reg(token: "not-hex-here"), reg(token: "  "), reg(fp: ""), reg(fp: "abc"), reg(bundle: "   ")] { #expect(bad == nil) }
    #expect(reg(token: devHex.uppercased())?.deviceToken == devHex)
    do { _ = try await AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: ScriptedTransport(accResp(200, #"{"relayToken":"t"}"#))).session("t").registerPushDevice(try #require(reg())); Issue.record("missing expiry must fail") }
    catch AccountAPIError.malformed {}
    let spki = Data("spki-under-test".utf8)
    #expect((PushRelay.fingerprint(spki: Data("hello".utf8)), PushRelay.fingerprint(spki: spki).count, PushRelay.fingerprint(spki: spki) != PushRelay.fingerprint(spki: Data())) == ("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", 64, true))
    let wTok = try #require(PushRegistration.Request(deviceToken: devHex, environment: .sandbox, bundle: bundle, locale: "zh-Hans-CN", relayToken: relayToken))
    let woTok = try #require(PushRegistration.Request(deviceToken: devHex, environment: .sandbox, bundle: bundle, locale: "zh-Hans-CN"))
    let blkTok = try #require(PushRegistration.Request(deviceToken: devHex, environment: .sandbox, bundle: bundle, relayToken: "  "))
    #expect((wTok.payload["relayToken"]?.stringValue, wTok.payload.objectValue?.keys.sorted(), decodeJSON(try Envelope.request(id: 9, method: ProtocolV1.Method.pushRegister, payload: wTok.payload))["p"]?["relayToken"]?.stringValue, woTok.payload["relayToken"], blkTok.payload["relayToken"]) == (relayToken, ["bundle", "deviceToken", "environment", "locale", "relayToken"], relayToken, nil, nil))
  }
  @MainActor @Test func accountStorePushRelayLifecycle() async throws {
    let mk: (ScriptedTransport, Bool) -> AccountStore = { let s = AccountStore(api: AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: $0), vault: MemoryAccountVault($1 ? AccountFixture.session : nil)); s.restoreFromVault(); return s }
    let t0 = ScriptedTransport(), s0 = mk(t0, false)
    #expect((await s0.registerPushRelay(try #require(reg())), t0.requests.isEmpty, s0.pushRelay == nil) == (.noSession, true, true))
    let t1 = ScriptedTransport(ticketResp, ticketResp, delResp, AccountFixture.signedOut), s1 = mk(t1, true)
    #expect((await s1.registerPushRelay(try #require(reg())), s1.pushRelay?.relayToken, s1.pushRelay?.expiresAt, t1.lastRequest?.url?.path, t1.lastRequest?.value(forHTTPHeaderField: "Authorization")) == (.registered(expiresAt: expiresAt), relayToken, expiresAt, "/v1/push/devices", "Bearer \(AccountFixture.sessionToken)"))
    #expect((await s1.registerPushRelay(try #require(reg())), t1.requests.count) == (.reused(expiresAt: expiresAt), 1))
    #expect((await s1.registerPushRelay(try #require(reg(token: rotHex))), t1.requests.count, try reqJSONObject(t1.lastRequest)["deviceToken"] as? String) == (.registered(expiresAt: expiresAt), 2, rotHex))
    await s1.signOut()
    #expect((t1.requests.count, t1.requests[2].httpMethod, t1.requests[2].url?.path, t1.requests[3].url?.path, s1.pushRelay == nil, s1.isSignedIn) == (4, "DELETE", "/v1/push/devices/\(rotHex)", "/v1/auth/signout", true, false))
    let t2 = ScriptedTransport(accResp(500, #"{"ok":false,"code":"internal"}"#), accOK(AccountFixture.profileJSON)), s2 = mk(t2, true)
    if case .failed(let r) = await s2.registerPushRelay(try #require(reg())) { #expect((r.contains("500"), s2.pushRelay == nil, s2.isSignedIn) == (true, true, true)) } else { Issue.record("expected failed") }
    try await s2.refresh(); #expect(s2.entitlement?.tier == .pro)
    let t3 = ScriptedTransport(AccountFixture.signedOut), s3 = mk(t3, true); await s3.signOut()
    #expect((t3.requests.count, t3.lastRequest?.url?.path) == (1, "/v1/auth/signout"))
  }
}
