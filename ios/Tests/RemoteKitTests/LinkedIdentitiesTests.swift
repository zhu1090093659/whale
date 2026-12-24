import Foundation
import Testing
@testable import RemoteKit
@Suite("linked identities & sign-in providers (§3)") struct LinkedIdentitiesTests {
  private func api(_ t: ScriptedTransport) -> AccountAPI { AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: t) }
  @Test func decodeSortAndLinkUnlinkAPI() async throws {
    let a1 = api(ScriptedTransport(accOK(AccountFixture.profileJSON), accOK(AccountFixture.bootstrapJSON), accOK(AccountFixture.emptyIdentitiesProfileJSON), accOK(AccountFixture.profileWithIdentitiesJSON)))
    let p1 = try await a1.session("t").me(), b1 = try await a1.signInWithApple(identityToken: "x", nonce: "y")
    #expect((p1.identities.isEmpty, p1.user.id, p1.entitlement.tier, b1.identities.isEmpty, b1.sessionToken, b1.entitlement.tier) == (true, AccountFixture.userID, .pro, true, AccountFixture.sessionToken, .plus))
    #expect(try await a1.session("t").me().identities == [])
    let p2 = try await a1.session("t").me()
    #expect((p2.identities.map(\.provider), p2.identities.map(\.createdAt), p2.identities.map(\.provider.title), p2.identities.map(\.id)) == ([.apple, .github], [Date(timeIntervalSince1970: 1_766_000_000), Date(timeIntervalSince1970: 1_766_003_600)], ["Apple", "GitHub"], ["apple", "github"]))
    let same = Date(timeIntervalSince1970: 1_766_000_000)
    #expect(AccountIdentity.sorted([AccountIdentity(provider: .github, createdAt: same), AccountIdentity(provider: .apple, createdAt: same)]).map(\.provider) == [.apple, .github])
    let unk = AccountFixture.profileJSON(identities: #"[{"provider":"twitter","createdAt":1766000000},{"provider":"apple","createdAt":1766000100}]"#)
    #expect(try await api(ScriptedTransport(accOK(unk))).session("t").me().identities.map(\.provider) == [.apple])
    let tLink = ScriptedTransport(AccountHTTPResponse(status: 200), accOK(AccountFixture.profileWithIdentitiesJSON), AccountHTTPResponse(status: 200), AccountHTTPResponse(status: 200))
    #expect(try await api(tLink).session("session-token").link(provider: .github, code: "the-code", redirectURI: GitHubOAuth.redirectURI) == nil)
    let lr = try #require(tLink.requests.first), lw = try reqJSONObject(lr)
    #expect((lr.httpMethod, lr.url?.path, lr.value(forHTTPHeaderField: "Authorization"), lw["provider"] as? String, lw["code"] as? String, lw["redirectUri"] as? String) == ("POST", "/v1/auth/link", "Bearer session-token", "github", "the-code", "whale://auth/github"))
    #expect(try #require(try await api(tLink).session("t").link(provider: .github, code: "c", redirectURI: GitHubOAuth.redirectURI)).identities.map(\.provider) == [.apple, .github])
    _ = try await api(tLink).session("session-token").linkApple(identityToken: "header.payload.signature", nonce: "raw-nonce")
    let aw = try reqJSONObject(tLink.requests[2])
    #expect((tLink.requests[2].url?.path, aw["provider"] as? String, aw["identityToken"] as? String, aw["nonce"] as? String) == ("/v1/auth/link", "apple", "header.payload.signature", "raw-nonce"))
    _ = try await api(tLink).session("t").unlink(provider: .github)
    #expect((tLink.requests[3].httpMethod, tLink.requests[3].url?.path, tLink.requests[3].value(forHTTPHeaderField: "Authorization")) == ("DELETE", "/v1/auth/link/github", "Bearer t"))
  }
  @Test func linkUnlinkRefusalsStoreAndRows() async throws {
    await #expect(throws: AccountAPIError.identityTaken) { try await api(ScriptedTransport(AccountFixture.identityTaken)).session("t").link(provider: .github, code: "c", redirectURI: GitHubOAuth.redirectURI) }
    await #expect(throws: AccountAPIError.providerAlreadyLinked) { try await api(ScriptedTransport(AccountFixture.providerAlreadyLinked)).session("t").link(provider: .github, code: "c", redirectURI: GitHubOAuth.redirectURI) }
    #expect((AccountAPIError.identityTaken.errorDescription != nil, AccountAPIError.providerAlreadyLinked.errorDescription != nil, AccountAPIError.identityTaken.errorDescription != AccountAPIError.providerAlreadyLinked.errorDescription) == (true, true, true))
    let empty = ScriptedTransport()
    await #expect(throws: AccountAPIError.missingSession) { try await api(empty).link(provider: .github, code: "c", redirectURI: GitHubOAuth.redirectURI) }
    do { _ = try await api(empty).session("t").link(provider: .apple, code: "c", redirectURI: GitHubOAuth.redirectURI); Issue.record("apple code must fail") } catch AccountAPIError.malformed {}
    #expect(empty.requests.isEmpty)
    await #expect(throws: AccountAPIError.lastIdentity) { try await api(ScriptedTransport(AccountFixture.lastIdentity)).session("t").unlink(provider: .apple) }
    await #expect(throws: AccountAPIError.notFound) { try await api(ScriptedTransport(AccountFixture.notFound)).session("t").unlink(provider: .github) }
    let lastSent = try #require(AccountAPIError.lastIdentity.errorDescription)
    #expect((lastSent.contains("only way"), lastSent != AccountAPIError.providerAlreadyLinked.errorDescription) == (true, true))
    let s1 = await AccountStore(api: AccountAPI(transport: ScriptedTransport(accOK(AccountFixture.bootstrapJSON), accOK(AccountFixture.profileWithIdentitiesJSON))), vault: MemoryAccountVault(), log: nil)
    try await s1.signIn(identityToken: "t", nonce: "n"); #expect(await s1.identities.isEmpty)
    try await s1.linkGitHub(code: "c", redirectURI: GitHubOAuth.redirectURI)
    #expect((await s1.identities.map(\.provider), await s1.isLinked(.github), await s1.isLinked(.apple), await s1.failure == nil) == ([.apple, .github], true, true, true))
    let t2 = ScriptedTransport(accOK(AccountFixture.bootstrapJSON), AccountHTTPResponse(status: 200), accOK(AccountFixture.profileWithIdentitiesJSON))
    let s2 = await AccountStore(api: AccountAPI(transport: t2), vault: MemoryAccountVault(), log: nil)
    try await s2.signIn(identityToken: "t", nonce: "n"); try await s2.linkGitHub(code: "c", redirectURI: GitHubOAuth.redirectURI)
    #expect((await s2.identities.map(\.provider), t2.requests.map(\.url?.path)) == ([.apple, .github], ["/v1/auth/apple", "/v1/auth/link", "/v1/me"]))
    let v3 = MemoryAccountVault(AccountFixture.session), s3 = await AccountStore(api: AccountAPI(transport: ScriptedTransport(AccountFixture.lastIdentity)), vault: v3, log: nil)
    await s3.restoreFromVault()
    await #expect(throws: AccountAPIError.lastIdentity) { try await s3.unlink(.apple) }
    #expect((await s3.isSignedIn, v3.stored != nil, await s3.failure) == (true, true, AccountAPIError.lastIdentity.errorDescription))
    let s4 = await AccountStore(api: AccountAPI(transport: ScriptedTransport(accOK(AccountFixture.bootstrapWithIdentitiesJSON), AccountFixture.signedOut)), vault: MemoryAccountVault(), log: nil)
    try await s4.signIn(identityToken: "t", nonce: "n")
    #expect((await s4.identities.map(\.provider), LinkedIdentityRows(identities: await s4.identities, canAddGitHub: true).rows) == ([.apple], [.linked(AccountIdentity(provider: .apple, createdAt: Date(timeIntervalSince1970: 1_766_000_000))), .add(.github)]))
    await s4.signOut(); #expect(await s4.identities.isEmpty)
    let apple = AccountIdentity(provider: .apple, createdAt: Date(timeIntervalSince1970: 1_766_000_000)), github = AccountIdentity(provider: .github, createdAt: Date(timeIntervalSince1970: 1_766_003_600))
    #expect(LinkedIdentityRows(identities: [apple, github], canAddGitHub: true).rows == [.linked(apple), .linked(github)])
    #expect(LinkedIdentityRows(identities: [apple], canAddGitHub: true).rows == [.linked(apple), .add(.github)])
    #expect(LinkedIdentityRows(identities: [github], canAddGitHub: true).rows == [.linked(github), .add(.apple)])
    #expect((LinkedIdentityRows(identities: [apple], canAddGitHub: false).rows, LinkedIdentityRows(identities: [], canAddGitHub: true).rows.isEmpty) == ([.linked(apple)], true))
    let lrFail = GitHubOAuth.failure(for: AccountAPIError.http(status: 409, message: "link_required")), lrSent = try #require(lrFail.errorDescription)
    #expect((lrFail, lrSent.contains("another Whale account"), lrSent.contains("Sign in with that account"), lrSent.contains("link GitHub"), lrSent.contains("Settings")) == (.linkRequired, true, true, true, true))
  }
  @MainActor @Test func signInProvidersFollowServiceCapability() async throws {
    let mk: (ScriptedTransport) -> AccountStore = { AccountStore(api: AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: $0), vault: MemoryAccountVault()) }
    let t1 = ScriptedTransport(accResp(200, #"{"apple":true,"github":false}"#)), s1 = mk(t1)
    await s1.loadProviders()
    #expect((s1.signInMethods.apple, s1.signInMethods.github, t1.lastRequest?.httpMethod, t1.lastRequest?.url?.path, t1.lastRequest?.value(forHTTPHeaderField: "Authorization")) == (true, false, "GET", "/v1/auth/providers", nil))
    let wall = try String(contentsOf: URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().appending(path: "App/Account/SignInView.swift"), encoding: .utf8)
    #expect((wall.contains("signInMethods.github"), wall.contains("signInMethods.apple")) == (true, true))
    let s2 = mk(ScriptedTransport(accResp(200, #"{"apple":true,"github":true}"#))); await s2.loadProviders()
    #expect((s2.signInMethods.apple, s2.signInMethods.github) == (true, true))
    let off = mk(.unreachable()); await off.loadProviders(); #expect((off.signInMethods.apple, off.signInMethods.github) == (true, false))
    for body in [#"{"apple":true}"#, "not json at all", #"{"apple":true,"github":"yes"}"#] {
      let s = mk(ScriptedTransport(accResp(200, body))); await s.loadProviders()
      #expect((s.signInMethods.apple, s.signInMethods.github) == (true, false))
    }
    let r503 = mk(ScriptedTransport(AccountHTTPResponse(status: 503, body: Data()))); await r503.loadProviders()
    #expect((r503.signInMethods.github, r503.failure == nil) == (false, true))
    let t3 = ScriptedTransport(accResp(200, #"{"apple":true,"github":true}"#), accResp(200, #"{"apple":true,"github":false}"#)), s3 = mk(t3)
    await s3.loadProviders(); await s3.loadProviders()
    #expect((t3.requests.count, s3.signInMethods.github) == (1, true))
    s3.adopt(serviceOrigin: try #require(URL(string: "https://account.example.com")))
    #expect(!s3.signInMethods.github)
    await s3.loadProviders()
    #expect((t3.requests.count, s3.signInMethods.github) == (2, false))
  }
}
