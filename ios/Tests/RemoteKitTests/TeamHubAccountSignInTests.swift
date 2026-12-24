import Foundation
import Testing
@testable import RemoteKit
@Suite("the Whale account signing into the team hub") struct TeamHubAccountSignInTests {
  private let a1 = "eyJhbGciOiJFUzI1NiJ9.first.signature", a2 = "eyJhbGciOiJFUzI1NiJ9.second.signature"
  private let addresses = ServiceAddresses(accountService: URL(string: "https://account.example.com")!, teamHub: TeamHubFixture.baseURL)
  private func ans(_ a: String) -> AccountHTTPResponse { accResp(200, #"{"assertion":"\#(a)","expiresAt":1793232300}"#) }
  private let refused = thResp(401, TeamHubFixture.error("UNAUTHORIZED")), notLinked = thResp(409, TeamHubFixture.error("NOT_LINKED")), grant = thOK(TeamHubFixture.tokenGrant)
  private func bodyAssertion(_ req: URLRequest) -> String? { (try? reqJSONObject(req))?["assertion"] as? String }
  @Test func signInAndChangedAddress() async throws {
    let acc = ScriptedTransport(ans(a1)), hub = RecordingTeamHubTransport(grant)
    let g = try await TeamHubAccountSignIn(accountTransport: acc, hubTransport: hub).signIn(accountSessionToken: AccountFixture.sessionToken, addresses: addresses)
    #expect((g.accessToken, g.refreshToken, g.member?.id) == (TeamHubFixture.accessToken, TeamHubFixture.refreshToken, TeamHubFixture.memberID))
    let ar = try #require(acc.lastRequest), hr = try #require(hub.lastRequest)
    #expect((ar.httpMethod, ar.url?.absoluteString, ar.value(forHTTPHeaderField: "Authorization")) == ("POST", "https://account.example.com/v1/auth/assertion", "Bearer \(AccountFixture.sessionToken)"))
    #expect((hr.httpMethod, hr.url?.absoluteString, hr.value(forHTTPHeaderField: "Authorization"), bodyAssertion(hr)) == ("POST", "https://hub.example.com/auth/account", nil, a1))
  }
  @MainActor @Test func changedAddressDialsNewOrigin() async throws {
    let store = ServiceAddressStore(vault: MemoryServiceAddressVault())
    try store.save(accountService: "https://account.first.example", teamHub: "https://hub.first.example")
    let acc = ScriptedTransport(ans(a1), ans(a1)), hub = RecordingTeamHubTransport(grant, grant)
    let chain = TeamHubAccountSignIn(accountTransport: acc, hubTransport: hub)
    _ = try await chain.signIn(accountSessionToken: AccountFixture.sessionToken, addresses: store.addresses)
    try store.save(accountService: "https://account.second.example", teamHub: "https://hub.second.example")
    _ = try await chain.signIn(accountSessionToken: AccountFixture.sessionToken, addresses: store.addresses)
    #expect((acc.requests.compactMap { $0.url?.host() }, hub.requests.compactMap { $0.url?.host() }) == (["account.first.example", "account.second.example"], ["hub.first.example", "hub.second.example"]))
  }
  @Test func retryRefusalsAndErrors() async throws {
    let acc1 = ScriptedTransport(ans(a1)), hub1 = RecordingTeamHubTransport(notLinked)
    await #expect(throws: TeamHubAccountSignInError.notLinked) { try await TeamHubAccountSignIn(accountTransport: acc1, hubTransport: hub1).signIn(accountSessionToken: AccountFixture.sessionToken, addresses: addresses) }
    #expect((acc1.requests.count, hub1.requests.count) == (1, 1))
    let acc2 = ScriptedTransport(ans(a1), ans(a2)), hub2 = RecordingTeamHubTransport(refused, refused)
    await #expect(throws: TeamHubAccountSignInError.assertionRejected) { try await TeamHubAccountSignIn(accountTransport: acc2, hubTransport: hub2).signIn(accountSessionToken: AccountFixture.sessionToken, addresses: addresses) }
    #expect((acc2.requests.count, hub2.requests.count, hub2.requests.compactMap { bodyAssertion($0) }) == (2, 2, [a1, a2]))
    let acc3 = ScriptedTransport(ans(a1), ans(a2)), hub3 = RecordingTeamHubTransport(refused, grant)
    let g = try await TeamHubAccountSignIn(accountTransport: acc3, hubTransport: hub3).signIn(accountSessionToken: AccountFixture.sessionToken, addresses: addresses)
    #expect((g.accessToken, hub3.requests.compactMap { bodyAssertion($0) }) == (TeamHubFixture.accessToken, [a1, a2]))
    let acc4 = ScriptedTransport(), hub4 = RecordingTeamHubTransport()
    for tok in [nil, "  "] as [String?] { await #expect(throws: TeamHubAccountSignInError.accountSignedOut) { try await TeamHubAccountSignIn(accountTransport: acc4, hubTransport: hub4).signIn(accountSessionToken: tok, addresses: addresses) } }
    #expect((acc4.requests.isEmpty, hub4.requests.isEmpty) == (true, true))
    let acc5 = ScriptedTransport(AccountFixture.unauthorized), hub5 = RecordingTeamHubTransport()
    await #expect(throws: TeamHubAccountSignInError.accountSessionEnded) { try await TeamHubAccountSignIn(accountTransport: acc5, hubTransport: hub5).signIn(accountSessionToken: AccountFixture.sessionToken, addresses: addresses) }
    #expect((acc5.requests.count, hub5.requests.isEmpty) == (1, true))
    let hub6 = RecordingTeamHubTransport.unreachable()
    await #expect(throws: TeamHubAccountSignInError.self) { try await TeamHubAccountSignIn(accountTransport: ScriptedTransport(ans(a1)), hubTransport: hub6).signIn(accountSessionToken: AccountFixture.sessionToken, addresses: addresses) }
    #expect((hub6.requests.count, TeamHubAccountSignInError.unreachable(.teamHub, detail: "-").errorDescription?.contains("team hub") == true) == (1, true))
    let sents = [TeamHubAccountSignInError.accountSignedOut, .notLinked, .assertionRejected, .unreachable(.teamHub, detail: "-")].compactMap(\.errorDescription)
    #expect((sents.count, Set(sents).count, sents[1].contains("admin")) == (4, 4, true))
  }
}
