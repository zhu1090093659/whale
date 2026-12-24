import Foundation
import Testing
@testable import RemoteKit
final class MemoryServiceAddressVault: ServiceAddressVault, @unchecked Sendable {
  private let lock = NSLock(); private var item: ServiceAddresses?
  init(_ item: ServiceAddresses? = nil) { self.item = item }
  var stored: ServiceAddresses? { lock.withLock { item } }
  func load() throws -> ServiceAddresses? { lock.withLock { item } }
  func save(_ addresses: ServiceAddresses) throws { lock.withLock { item = addresses } }
}
@Suite("service address, fold, probe & save gate", .serialized) struct ServiceAddressTests {
  private let origin = URL(string: "https://account.example.com")!
  @Test func originParsingAndDeploymentDefaults() throws {
    let o1 = try ServiceOrigin("  HTTPS://Account.Example.COM/  "), o2 = try ServiceOrigin("https://account.example.com:8443")
    #expect((o1.absoluteString, o1.host, o1.url.absoluteString, o2.absoluteString) == ("https://account.example.com", "account.example.com", "https://account.example.com", "https://account.example.com:8443"))
    #expect(ServiceAddressError.schemeNotHTTPS("http").errorDescription?.contains("https://") == true)
    #expect(throws: ServiceAddressError.schemeNotHTTPS("http")) { try ServiceOrigin("http://account.example.com") }
    #expect(throws: ServiceAddressError.pathNotAllowed("/api")) { try ServiceOrigin("https://account.example.com/api") }
    #expect(throws: ServiceAddressError.queryNotAllowed) { try ServiceOrigin("https://account.example.com?x=1") }
    #expect(throws: ServiceAddressError.fragmentNotAllowed) { try ServiceOrigin("https://account.example.com#top") }
    #expect((try? ServiceOrigin("https://account.example.com/"))?.absoluteString == "https://account.example.com")
    #expect(throws: ServiceAddressError.empty) { try ServiceOrigin("   ") }
    #expect(throws: ServiceAddressError.malformed) { try ServiceOrigin("https://account example.com") }
    #expect(throws: ServiceAddressError.missingScheme) { try ServiceOrigin("account.example.com") }
    #expect(throws: ServiceAddressError.credentialsNotAllowed) { try ServiceOrigin("https://someone@account.example.com") }
    #expect((ServiceAddresses.deployment.accountService, ServiceAddresses.deployment.teamHub, ServiceAddresses.deployment.accountService.scheme, ServiceAddresses.deployment.teamHub.scheme) == (ServiceEndpoints.accountServiceDefault, ServiceEndpoints.teamHubDefault, "https", "https"))
  }
  @MainActor @Test func storeVaultLegacyAdoptionAndAccountAdopt() async throws {
    let v = MemoryServiceAddressVault(), s = ServiceAddressStore(vault: v)
    #expect(s.addresses == .deployment)
    let saved = try s.save(accountService: "https://account.example.com", teamHub: "https://hub.example.com")
    #expect((saved.accountService.absoluteString, v.stored, ServiceAddressStore(vault: v).addresses) == ("https://account.example.com", saved, saved))
    #expect(throws: ServiceAddressError.pathNotAllowed("/v1")) { try s.save(accountService: "https://account.example.com/v1", teamHub: "https://hub.example.com") }
    #expect((s.addresses, v.stored) == (saved, saved))
    #expect(ServiceAddressStore(vault: MemoryServiceAddressVault(.init(accountService: URL(string: "http://account.example.com")!, teamHub: ServiceEndpoints.teamHubDefault))).addresses == .deployment)
    UserDefaults.standard.set("https://hub.mine.example", forKey: ServiceAddressStore.legacyHubKey)
    defer { UserDefaults.standard.removeObject(forKey: ServiceAddressStore.legacyHubKey) }
    let lv = MemoryServiceAddressVault(), ls = ServiceAddressStore(vault: lv)
    #expect((ls.teamHub.absoluteString, ls.accountService, lv.stored?.teamHub.absoluteString, UserDefaults.standard.string(forKey: ServiceAddressStore.legacyHubKey)) == ("https://hub.mine.example", ServiceEndpoints.accountServiceDefault, "https://hub.mine.example", nil))
    let av1 = MemoryAccountVault(), as1 = AccountStore(api: AccountAPI(transport: ScriptedTransport(accOK(AccountFixture.bootstrapJSON))), vault: av1, log: nil)
    try await as1.signIn(identityToken: "h.p.s", nonce: "n")
    #expect((as1.adopt(serviceOrigin: origin), as1.state, av1.stored == nil, as1.failure, as1.api.baseURL, as1.entitlement == nil) == (true, .signedOut, true, AccountStore.serviceChangedNotice, origin, true))
    let av2 = MemoryAccountVault(), api2 = AccountAPI(transport: ScriptedTransport(accOK(AccountFixture.bootstrapJSON))), as2 = AccountStore(api: api2, vault: av2, log: nil)
    try await as2.signIn(identityToken: "h.p.s", nonce: "n")
    #expect((as2.adopt(serviceOrigin: api2.baseURL), as2.isSignedIn, as2.failure == nil, av2.stored != nil) == (false, true, true, true))
  }
  @Test func draftProbeSaveGateAndSignInRow() async throws {
    var d = ServiceAddressDraft(addresses: .deployment)
    #expect((d.isOpen, d.failure == nil, d.isDirty, d.summary) == (false, true, false, "account.chatwithai.icu · hub.chatwithai.icu"))
    d.isOpen = true; d.accountService = " https://account.example.com "
    #expect((d.isDirty, d.summary) == (true, "account.chatwithai.icu · hub.chatwithai.icu"))
    let kept = ServiceAddresses(accountService: try ServiceOrigin("https://account.example.com").url, teamHub: try ServiceOrigin("https://hub.example.com").url)
    d.saved(kept)
    #expect((d.isOpen, d.summary, d.accountService, d.isDirty, d.failure == nil) == (false, "account.example.com · hub.example.com", "https://account.example.com", false, true))
    var d2 = ServiceAddressDraft(addresses: .deployment); d2.isOpen = true; d2.accountService = "https://account.example.com/v1"
    let refErr = ServiceAddressError.pathNotAllowed("/v1"); d2.refused(refErr)
    #expect((d2.isOpen, d2.failure, d2.accountService, d2.summary) == (true, refErr.errorDescription, "https://account.example.com/v1", "account.chatwithai.icu · hub.chatwithai.icu"))
    var d3 = ServiceAddressDraft(addresses: .deployment); d3.reload(ServiceAddresses(accountService: origin, teamHub: try ServiceOrigin("https://hub.mine.example").url))
    #expect((d3.accountService, d3.teamHub, d3.summary, d3.isDirty, d3.isOpen) == ("https://account.example.com", "https://hub.mine.example", "account.example.com · hub.mine.example", false, false))
    let j1 = ServiceProbeVerdict.judge(origin: origin, providers: accResp(200, #"{"apple":true}"#)), j2 = ServiceProbeVerdict.judge(origin: origin, providers: accResp(200, #"{"github":false}"#))
    let j404 = ServiceProbeVerdict.judge(origin: origin, providers: accResp(404, #"{"error":"not_found"}"#))
    #expect((j1.isAccountService, j1.reason == nil, j2.isAccountService, j404.answer, j404.isAccountService) == (true, true, true, .status(404), false))
    #expect((j404.reason?.contains("404") == true, j404.reason?.contains("account.example.com") == true) == (true, true))
    for bad in ["<html>hello</html>", "[1,2]"] { let v = ServiceProbeVerdict.judge(origin: origin, providers: accResp(200, bad)); #expect((v.answer, v.isAccountService) == (.notJSON, false)) }
    for bad in [#"{}"#, #"{"ok":true}"#, #"{"apple":"yes"}"#, #"{"apple":1}"#] { let v = ServiceProbeVerdict.judge(origin: origin, providers: accResp(200, bad)); #expect((v.answer, v.isAccountService) == (.noProviderKeys, false)) }
    let hRef = ServiceProbeVerdict(origin: origin, answer: .noProviderKeys), hOk = ServiceProbeVerdict(origin: origin, answer: .service(apple: true, github: false))
    #expect((hRef.withHealth(200).reason?.contains("up and serving something else") == true, hRef.withHealth(404).reason == hRef.withHealth(nil).reason, hRef.withHealth(404).isAccountService, hOk.withHealth(404).isAccountService) == (true, true, false, true))
    let tp1 = ScriptedTransport(accResp(200, #"{"apple":true,"github":false}"#)), vp1 = await ServiceProbe(origin: origin, transport: tp1).run()
    #expect((vp1.isAccountService, tp1.requests.count, tp1.lastRequest?.url?.path, tp1.lastRequest?.httpMethod, tp1.lastRequest?.value(forHTTPHeaderField: "Authorization"), (tp1.lastRequest?.timeoutInterval ?? 60) <= 20) == (true, 1, "/v1/auth/providers", "GET", nil, true))
    let tp2 = ScriptedTransport(accResp(200, #"{"ok":true}"#), accResp(200, #"{"ok":true,"rev":"abc"}"#)), vp2 = await ServiceProbe(origin: origin, transport: tp2).run()
    #expect((vp2.isAccountService, vp2.healthStatus, tp2.requests.compactMap { $0.url?.path }) == (false, 200, ["/v1/auth/providers", "/healthz"]))
    let tp3 = ScriptedTransport.unreachable(), vp3 = await ServiceProbe(origin: origin, transport: tp3).run()
    if case .unreachable(let det) = vp3.answer { #expect((!vp3.isAccountService, !det.isEmpty, tp3.requests.count, tp3.requests.allSatisfy { $0.url?.path == "/v1/auth/providers" }) == (true, true, 2, true)) } else { Issue.record("expected unreachable") }
    let moved = ServiceAddresses(accountService: origin, teamHub: ServiceEndpoints.teamHubDefault)
    let gSame = ServiceSaveGate(before: .deployment, candidate: ServiceAddresses.deployment.replacing(teamHub: URL(string: "https://hub.example.com")!))
    let gNew = ServiceSaveGate(before: .deployment, candidate: moved)
    #expect((gSame.probes, gNew.probes, gNew.outcome(hOk, force: false)) == (false, true, .write))
    if case .refuse(let r) = gNew.outcome(j404, force: false) { #expect((r.canForce, r.host, r.errorDescription) == (true, "account.example.com", j404.reason)) } else { Issue.record("expected refuse") }
    if case .forced(let line) = gNew.outcome(.init(origin: origin, answer: .notJSON), force: true) { #expect(line.contains("forced") && line.contains("account.example.com")) } else { Issue.record("expected forced") }
    #expect((SignInServerRow(accountFailure: nil).isOffered, SignInServerRow(accountFailure: "The account service changed. Sign in again.").isOffered, SignInServerRow(accountFailure: "The account service reply couldn't be read").isOffered) == (false, true, true))
  }
}
