import Foundation
import Testing
@testable import RemoteKit
@Suite("account store (§7)") @MainActor struct AccountStoreTests {
  private func store(_ t: ScriptedTransport, vault: MemoryAccountVault = MemoryAccountVault()) -> AccountStore { AccountStore(api: AccountAPI(baseURL: AccountAPI.defaultBaseURL, transport: t), vault: vault) }
  @Test func signInRestoreRefreshAndFailures() async throws {
    let v1 = MemoryAccountVault(), s1 = store(ScriptedTransport(accOK(AccountFixture.bootstrapJSON)), vault: v1)
    try await s1.signIn(identityToken: "header.payload.signature", nonce: "raw-nonce")
    #expect((s1.isSignedIn, s1.sessionToken, s1.user?.id, s1.entitlement?.tier, s1.failure == nil, v1.stored?.token) == (true, AccountFixture.sessionToken, AccountFixture.userID, .plus, true, AccountFixture.sessionToken))
    #expect(s1.appAccountToken == UUID(uuidString: AccountFixture.userID))
    let v2 = MemoryAccountVault(), s2 = store(ScriptedTransport(AccountFixture.unauthorized), vault: v2)
    await #expect(throws: AccountAPIError.unauthorized) { try await s2.signIn(identityToken: "header.payload.signature", nonce: "wrong-nonce") }
    #expect((s2.isSignedIn, s2.entitlement == nil, s2.failure != nil, v2.stored == nil, v2.clearCount) == (false, true, true, true, 0))
    let v3 = MemoryAccountVault(AccountFixture.session), s3 = store(ScriptedTransport(AccountFixture.unauthorized), vault: v3)
    s3.restoreFromVault()
    await #expect(throws: AccountAPIError.unauthorized) { try await s3.refresh() }
    #expect((s3.isSignedIn, s3.entitlement == nil, s3.sessionToken == nil, v3.stored == nil, s3.failure) == (false, true, true, true, "Your session ended. Sign in again."))
    let t4 = ScriptedTransport(), s4 = store(t4, vault: MemoryAccountVault(AccountFixture.session))
    s4.restoreFromVault()
    #expect((s4.isSignedIn, s4.user?.emailIsPrivate, t4.requests.isEmpty) == (true, true, true))
    let s5 = store(ScriptedTransport(accOK(AccountFixture.profileJSON)), vault: MemoryAccountVault(AccountFixture.session))
    s5.restoreFromVault(); try await s5.refresh()
    #expect((s5.entitlement?.tier, s5.sessionToken) == (.pro, AccountFixture.sessionToken))
  }
  @Test func deleteSignOutAndAppAccountToken() async throws {
    let v1 = MemoryAccountVault(), t1 = ScriptedTransport(accOK(AccountFixture.bootstrapJSON), AccountFixture.signedOut), s1 = store(t1, vault: v1)
    try await s1.signIn(identityToken: "token", nonce: "nonce"); try await s1.deleteAccount()
    #expect((s1.isSignedIn, s1.sessionToken == nil, s1.entitlement == nil, s1.failure == nil, v1.stored == nil) == (false, true, true, true, true))
    #expect((t1.lastRequest?.httpMethod, t1.lastRequest?.url?.path) == ("DELETE", "/v1/account"))
    let v2 = MemoryAccountVault(AccountFixture.session), s2 = store(ScriptedTransport(accResp(500, #"{"error":"db"}"#)), vault: v2)
    s2.restoreFromVault()
    await #expect(throws: AccountAPIError.http(status: 500, message: "db")) { try await s2.deleteAccount() }
    #expect((s2.isSignedIn, v2.stored != nil, s2.failure) == (true, true, "db"))
    let v3 = MemoryAccountVault(AccountFixture.session), t3 = ScriptedTransport(AccountFixture.signedOut), s3 = store(t3, vault: v3)
    s3.restoreFromVault(); await s3.signOut()
    #expect((s3.isSignedIn, v3.stored == nil, t3.lastRequest?.httpMethod, t3.lastRequest?.url?.path, t3.lastRequest?.value(forHTTPHeaderField: "Authorization")) == (false, true, "POST", "/v1/auth/signout", "Bearer \(AccountFixture.sessionToken)"))
    let v4 = MemoryAccountVault(AccountFixture.session), s4 = store(.unreachable(), vault: v4)
    s4.restoreFromVault(); await s4.signOut()
    #expect((s4.isSignedIn, v4.stored == nil) == (false, true))
    let id = UUID(uuidString: "11111111-1111-4111-8111-111111111111")!, field = UUID(uuidString: "22222222-2222-4222-8222-222222222222")!
    #expect((AccountUser(id: id.uuidString, createdAt: AccountFixture.createdAt, appAccountToken: field).resolvedAppAccountToken, AccountUser(id: id.uuidString, createdAt: AccountFixture.createdAt).resolvedAppAccountToken) == (field, id))
    #expect(AccountUser(id: "apple-sub-42", createdAt: AccountFixture.createdAt).resolvedAppAccountToken == AccountUser(id: "apple-sub-42", createdAt: AccountFixture.createdAt).resolvedAppAccountToken)
    let s5 = store(ScriptedTransport())
    #expect((s5.appAccountToken, s5.isSignedIn) == (AccountStore.unclaimedAppAccountToken, false))
  }
}
