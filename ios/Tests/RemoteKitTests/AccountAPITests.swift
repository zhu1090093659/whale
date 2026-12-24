import Foundation
import Testing
@testable import RemoteKit
@Suite("account API, nonce & github sign-in (§3)") struct AccountAPITests {
  private func api(_ t: ScriptedTransport) -> AccountAPI { AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: t) }
  @Test func signInMeSignOutDeleteAndVaultRoutes() async throws {
    let t1 = ScriptedTransport(accOK(AccountFixture.bootstrapJSON))
    let b = try await api(t1).signInWithApple(identityToken: "header.payload.signature", nonce: "raw-nonce")
    #expect((b.sessionToken, b.expiresAt, b.user.id, b.user.emailIsPrivate, b.entitlement.tier, b.entitlement.trialEndsAt) == (AccountFixture.sessionToken, AccountFixture.expiresAt, AccountFixture.userID, true, .plus, Date(timeIntervalSince1970: 1_766_611_200)))
    #expect(b.pairingVault?.updatedAt == Date(timeIntervalSince1970: 1_766_000_123))
    let r1 = try #require(t1.lastRequest), w1 = try reqJSONObject(r1)
    #expect((r1.httpMethod, r1.url?.path, r1.value(forHTTPHeaderField: "Authorization"), w1["nonce"] as? String, w1["identityToken"] as? String) == ("POST", "/v1/auth/apple", nil, "raw-nonce", "header.payload.signature"))
    let t2 = ScriptedTransport(accOK(AccountFixture.profileJSON))
    let p = try await api(t2).session("session-token").me()
    #expect((p.user.id, p.entitlement.tier, t2.lastRequest?.httpMethod, t2.lastRequest?.url?.path, t2.lastRequest?.value(forHTTPHeaderField: "Authorization")) == (AccountFixture.userID, .pro, "GET", "/v1/me", "Bearer session-token"))
    let t3 = ScriptedTransport(AccountFixture.signedOut, AccountFixture.signedOut)
    try await api(t3).session("session-token").signOut(); try await api(t3).session("session-token").deleteAccount()
    #expect((t3.requests.count, t3.requests.first?.httpMethod, t3.requests.first?.url?.path, t3.requests.last?.httpMethod, t3.requests.last?.url?.path, t3.requests.last?.value(forHTTPHeaderField: "Authorization")) == (2, "POST", "/v1/auth/signout", "DELETE", "/v1/account", "Bearer session-token"))
    let t4 = ScriptedTransport(AccountFixture.signedOut)
    try await api(t4).session("session-token").uploadVault(ciphertext: "cipher", nonce: "n", keyID: "00010203")
    let w4 = try reqJSONObject(t4.lastRequest)
    #expect((t4.lastRequest?.httpMethod, t4.lastRequest?.url?.path, w4["keyId"] as? String, w4["ciphertext"] as? String, w4["nonce"] as? String) == ("POST", "/v1/pairing/vault", "00010203", "cipher", "n"))
    let rec = try #require(try await api(ScriptedTransport(accOK(AccountFixture.vaultJSON))).session("t").fetchVault())
    #expect((rec.keyID, rec.ciphertext, rec.updatedAt) == ("00010203", "ZmFrZS1jaXBoZXJ0ZXh0", Date(timeIntervalSince1970: 1_766_000_123)))
    #expect(try await api(ScriptedTransport(AccountHTTPResponse(status: 404))).session("t").fetchVault() == nil)
  }
  @Test func errorsAndMalformedDecode() async throws {
    let empty = ScriptedTransport()
    await #expect(throws: AccountAPIError.missingSession) { try await api(empty).me() }
    #expect(empty.requests.isEmpty)
    await #expect(throws: AccountAPIError.unauthorized) { try await api(ScriptedTransport(AccountFixture.unauthorized)).session("t").me() }
    await #expect(throws: AccountAPIError.suspended) { try await api(ScriptedTransport(AccountFixture.suspended)).session("t").me() }
    await #expect(throws: AccountAPIError.unauthorized) { try await api(ScriptedTransport(AccountFixture.unauthorized)).session("t").signOut() }
    await #expect(throws: AccountAPIError.http(status: 429, message: "rate_limited")) { try await api(ScriptedTransport(accResp(429, #"{"error":"rate_limited"}"#))).session("t").me() }
    do { _ = try await api(ScriptedTransport(accResp(200, #"{"sessionToken":42}"#))).signInWithApple(identityToken: "x", nonce: "y"); Issue.record("malformed must fail") }
    catch AccountAPIError.malformed {}
  }
  @Test func appleNonceAndGitHubOAuthAndSignIn() async throws {
    #expect(AppleNonce.sha256Hex("hello") == "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824")
    let n1 = AppleNonce.make(), n2 = AppleNonce.make()
    #expect((n1.raw.count, n1.raw != n2.raw, n1.hashed.count, n1.hashed != n1.raw) == (64, true, 64, true))
    let state = GitHubOAuth.makeState(), url = try #require(GitHubOAuth.authorizeURL(state: state, clientID: "Iv1.0a1b2c3d")), q = queryMap(url)
    #expect((url.host, url.path, q["client_id"], q["state"], q["redirect_uri"], q["scope"]) == ("github.com", "/login/oauth/authorize", "Iv1.0a1b2c3d", state, GitHubOAuth.redirectURI, GitHubOAuth.scope))
    #expect((GitHubOAuth.makeState() != GitHubOAuth.makeState(), GitHubOAuth.authorizeURL(state: " ", clientID: "Iv1.0a1b2c3d") == nil, GitHubOAuth.isConfigured() == !GitHubOAuth.clientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) == (true, true, true))
    for id in ["TEST_CLIENT_ID", "", "  ", "\n"] { #expect(GitHubOAuth.isConfigured(clientID: id) == (GitHubOAuth.authorizeURL(state: "s", clientID: id) != nil)) }
    let t = ScriptedTransport(accOK(AccountFixture.bootstrapJSON))
    let b = try await AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: t).signInWithGitHub(code: "the-code", redirectURI: GitHubOAuth.redirectURI)
    let r = try #require(t.lastRequest), w = try reqJSONObject(r)
    #expect((b.sessionToken, b.user.id, r.httpMethod, r.url?.path, r.value(forHTTPHeaderField: "Authorization")) == (AccountFixture.sessionToken, AccountFixture.userID, "POST", "/v1/auth/github", nil))
    #expect((w["code"] as? String, w["redirectUri"] as? String, q["redirect_uri"]) == ("the-code", "whale://auth/github", "whale://auth/github"))
    #expect(try GitHubOAuth.code(from: try #require(URL(string: "whale://auth/github?code=abc123&state=xyz")), expectedState: "xyz") == "abc123")
    #expect(throws: GitHubSignInFailure.stateMismatch) { try GitHubOAuth.code(from: try #require(URL(string: "whale://auth/github?code=abc&state=other")), expectedState: "mine") }
    #expect(throws: GitHubSignInFailure.self) { try GitHubOAuth.code(from: try #require(URL(string: "whale://auth/callback?code=abc&state=mine")), expectedState: "mine") }
    #expect(throws: GitHubSignInFailure.denied) { try GitHubOAuth.code(from: try #require(URL(string: "whale://auth/github?error=access_denied&state=mine")), expectedState: "mine") }
    #expect(throws: GitHubSignInFailure.noCode) { try GitHubOAuth.code(from: try #require(URL(string: "whale://auth/github?state=mine")), expectedState: "mine") }
    let f1 = GitHubOAuth.failure(for: NSError(domain: GitHubOAuth.cancelledErrorDomain, code: GitHubOAuth.cancelledErrorCode))
    let f2 = GitHubOAuth.failure(for: AccountAPIError.githubRejected), f3 = GitHubOAuth.failure(for: AccountAPIError.notConfigured)
    #expect((f1, f2, f3, Set([f1, f2, f3].compactMap(\.errorDescription)).count, f3.errorDescription, GitHubOAuth.failure(for: AccountAPIError.transport("offline"))) == (.cancelled, .denied, .notConfigured, 3, "GitHub sign-in is switched off on this server.", .server("offline")))
    await #expect(throws: AccountAPIError.notConfigured) { try await AccountAPI(transport: ScriptedTransport(accResp(503, #"{"error":"not_configured"}"#))).signInWithGitHub(code: "c", redirectURI: GitHubOAuth.redirectURI) }
    await #expect(throws: AccountAPIError.githubRejected) { try await AccountAPI(transport: ScriptedTransport(accResp(401, #"{"error":"unauthorized"}"#))).signInWithGitHub(code: "c", redirectURI: GitHubOAuth.redirectURI) }
    do { _ = try await AccountAPI(transport: ScriptedTransport(accResp(409, #"{"error":"link_required"}"#))).signInWithGitHub(code: "c", redirectURI: GitHubOAuth.redirectURI); Issue.record("409 expected") }
    catch let e as AccountAPIError { #expect((e, GitHubOAuth.failure(for: e)) == (.http(status: 409, message: "link_required"), .linkRequired)) }
    let v = MemoryAccountVault(), s = await AccountStore(api: AccountAPI(transport: ScriptedTransport(accOK(AccountFixture.bootstrapJSON))), vault: v, log: nil)
    try await s.signInWithGitHub(code: "the-code", redirectURI: GitHubOAuth.redirectURI)
    #expect((await s.isSignedIn, await s.session?.user.id, await s.entitlement?.tier, v.stored?.token, await s.failure == nil) == (true, AccountFixture.userID, .plus, AccountFixture.sessionToken, true))
  }
}
