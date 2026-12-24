import Foundation
import Testing
@testable import RemoteKit
@Suite("team-hub auth (§2, A1.1, A1.6)") @MainActor struct TeamHubAuthTests {
  private let F = TeamHubFixture.self
  private func account(_ t: RecordingTeamHubTransport, vault: MemoryTeamHubCredential = MemoryTeamHubCredential(), now: Date = TeamHubFixture.now) -> TeamHubAccount {
    TeamHubAccount(baseURL: F.baseURL, transport: t, vault: vault, now: { now })
  }
  private func storedTokens(at date: Date = TeamHubFixture.now) -> TeamHubTokens { TeamHubTokens(accessToken: "stored-access", refreshToken: F.refreshToken, expiresIn: 7_200, issuedAt: date) }
  @Test func pkceAndTokenValidityAndRoundTrip() throws {
    let vec = try #require(TeamHubPKCE(verifier: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    #expect((vec.challenge, TeamHubPKCE.method) == ("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "S256"))
    let fresh = TeamHubPKCE.make()
    #expect((fresh.verifier.count >= 43, !fresh.challenge.contains("="), !fresh.challenge.contains("+"), TeamHubPKCE.makeState().count >= 43, TeamHubPKCE(verifier: "too-short") == nil) == (true, true, true, true, true))
    let pair = storedTokens()
    let dec = try TeamHubClient.decode(TeamHubTokens.self, from: try TeamHubClient.encode(pair))
    #expect((dec.accessToken, dec.refreshToken, dec.expiresIn, dec.issuedAt, dec.expiresAt) == (pair.accessToken, pair.refreshToken, pair.expiresIn, pair.issuedAt, pair.expiresAt))
    #expect((pair.expiresAt, pair.isValid(at: F.now.addingTimeInterval(3600)), pair.isValid(at: F.now.addingTimeInterval(7200))) == (F.now.addingTimeInterval(7200), true, false))
  }
  @Test func signInRestoreAndRefreshIdentity() async throws {
    let v1 = MemoryTeamHubCredential(), t1 = RecordingTeamHubTransport(thOK(F.tokenGrant), thOK(F.identity))
    let a1 = account(t1, vault: v1), pkce = try #require(TeamHubPKCE(verifier: String(repeating: "a", count: 43)))
    let member = try await a1.completeSignIn(code: "the-code", pkce: pkce)
    #expect((a1.isSignedIn, a1.member?.id, member?.githubUsername, v1.stored?.accessToken, v1.stored?.refreshToken, v1.stored?.issuedAt) == (true, F.memberID, "mei", F.accessToken, F.refreshToken, F.now))
    #expect((t1.requests.map(\.url?.path), a1.tokens?.expiresIn, a1.tokens?.expiresAt) == (["/auth/token", "/api/v1/me"], 7_200, F.now.addingTimeInterval(7_200)))
    let a2 = account(RecordingTeamHubTransport(thOK(F.identity)), vault: MemoryTeamHubCredential(storedTokens()))
    a2.restoreFromVault()
    #expect((a2.isSignedIn, a2.tokens?.accessToken) == (true, "stored-access"))
    try await a2.refreshIdentity()
    #expect((a2.member?.displayName, a2.teams.map(\.teamID)) == ("Mei Lin", [F.teamID]))
  }
  @Test func expiredRefreshAnd401RetryAndTerminal401() async throws {
    let v1 = MemoryTeamHubCredential(storedTokens(at: F.now.addingTimeInterval(-3 * 3600)))
    let t1 = RecordingTeamHubTransport(thOK(F.refreshedGrant), thOK(F.memberList))
    let a1 = account(t1, vault: v1); a1.restoreFromVault()
    let m1 = try await a1.reauthorized { try await $0.members(teamID: F.teamID) }
    #expect((m1.count, t1.requests.map(\.url?.path), t1.requests[1].value(forHTTPHeaderField: "Authorization"), v1.stored?.refreshToken) == (2, ["/auth/refresh", "/api/v1/teams/\(F.teamID)/members"], "Bearer {{SECRET_team_access_rotated}}", F.rotatedRefreshToken))
    let t2 = RecordingTeamHubTransport(thResp(401, F.error("UNAUTHORIZED")), thOK(F.refreshedGrant), thOK(F.memberList))
    let a2 = account(t2, vault: MemoryTeamHubCredential(storedTokens())); a2.restoreFromVault()
    let m2 = try await a2.reauthorized { try await $0.members(teamID: F.teamID) }
    #expect((m2.count, t2.requests.count, t2.requests[0].value(forHTTPHeaderField: "Authorization"), t2.requests[1].url?.path, t2.requests[2].value(forHTTPHeaderField: "Authorization"), a2.isSignedIn) == (2, 3, "Bearer stored-access", "/auth/refresh", "Bearer {{SECRET_team_access_rotated}}", true))
    let v3 = MemoryTeamHubCredential(storedTokens()), t3 = RecordingTeamHubTransport(thResp(401, F.error("UNAUTHORIZED")), thOK(F.refreshedGrant), thResp(401, F.error("UNAUTHORIZED")))
    let a3 = account(t3, vault: v3); a3.restoreFromVault()
    await #expect(throws: TeamHubError.unauthorized) { try await a3.reauthorized { try await $0.members(teamID: F.teamID) } }
    #expect((a3.isSignedIn, v3.stored == nil, v3.clearCount, a3.failure) == (false, true, 1, "Your team session ended. Sign in again."))
    let t4 = RecordingTeamHubTransport(thResp(401, F.invalidRefreshToken))
    let a4 = account(t4, vault: MemoryTeamHubCredential(storedTokens())); a4.restoreFromVault()
    await #expect(throws: TeamHubError.unauthorized) { try await a4.refreshTokens() }
    #expect((a4.isSignedIn, t4.count) == (false, 1))
  }
  @Test func signOutAndConcurrentRefreshes() async throws {
    let v1 = MemoryTeamHubCredential(storedTokens()), t1 = RecordingTeamHubTransport(thOK(F.ok))
    let a1 = account(t1, vault: v1); a1.restoreFromVault(); await a1.signOut()
    let r1 = try #require(t1.lastRequest)
    #expect((r1.url?.path, r1.value(forHTTPHeaderField: "Authorization"), try reqJSONObject(r1)["refresh_token"] as? String, a1.isSignedIn, v1.stored == nil) == ("/auth/revoke", "Bearer stored-access", F.refreshToken, false, true))
    let v2 = MemoryTeamHubCredential(storedTokens()), a2 = account(.unreachable(), vault: v2); a2.restoreFromVault(); await a2.signOut()
    #expect((a2.isSignedIn, v2.stored == nil) == (false, true))
    let t3 = RecordingTeamHubTransport(thOK(F.refreshedGrant), thOK(F.refreshedGrant))
    let a3 = account(t3, vault: MemoryTeamHubCredential(storedTokens())); a3.restoreFromVault()
    async let first: Void = a3.refreshTokens(); async let second: Void = a3.refreshTokens()
    _ = try await (first, second)
    #expect((t3.count, t3.requests.map(\.url?.path), a3.tokens?.refreshToken, a3.isSignedIn) == (1, ["/auth/refresh"], F.rotatedRefreshToken, true))
    try await a3.refreshTokens()
    #expect((t3.count, try reqJSONObject(t3.requests[1])["refresh_token"] as? String) == (2, F.rotatedRefreshToken))
  }
}
