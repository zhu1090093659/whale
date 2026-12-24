import Foundation
import Observation

public protocol AccountVault: Sendable {
  func load() throws -> AccountSession?
  func save(_ session: AccountSession) throws
  func clear() throws
}

public struct KeychainAccountVault: AccountVault {
  public static let account = "account-session"
  private let secrets: SecretStore
  public init(secrets: SecretStore = SecretStore(service: SecretStore.appService)) { self.secrets = secrets }
  public func load() throws -> AccountSession? { try secrets.load(account: Self.account).map { try AccountAPI.decode(AccountSession.self, from: $0) } }
  public func save(_ session: AccountSession) throws { try secrets.save(try AccountAPI.encode(session), account: Self.account) }
  public func clear() throws { try secrets.delete(account: Self.account) }
}

@Observable @MainActor
public final class AccountStore {
  public enum State: Equatable, Sendable { case signedOut, signedIn(AccountSession) }
  public private(set) var state: State = .signedOut
  public private(set) var entitlement: Entitlement?
  public private(set) var isBusy = false
  public private(set) var failure: String?
  public private(set) var identities: [AccountIdentity] = []
  public private(set) var api: AccountAPI
  public private(set) var pushRelay: PushRelay.Ticket?
  private let vault: any AccountVault
  private let log: EventLog?
  private var isDebugFixture = false
  private var providersAnswer: AuthProviders?
  private var providersOrigin: URL?
  private var isLoadingProviders = false
  private var pushRelayRegistration: PushRelay.Registration?
  private var relayGrantRecord: RelayGrant?
  private static let relayGrantMargin: TimeInterval = 7 * 24 * 60 * 60
  public static let unclaimedAppAccountToken = UUID(uuid: (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
  public static let serviceChangedNotice = "The account service changed. Sign in again."
  public init(api: AccountAPI, vault: any AccountVault = KeychainAccountVault(), log: EventLog? = nil) {
    self.api = api; self.vault = vault; self.log = log
  }
  public var isSignedIn: Bool { if case .signedIn = state { return true }; return false }
  public var session: AccountSession? { if case .signedIn(let s) = state { return s }; return nil }
  public var user: AccountUser? { session?.user }
  public var sessionToken: String? { session?.token }
  public var appAccountToken: UUID { session?.user.resolvedAppAccountToken ?? Self.unclaimedAppAccountToken }
  public var signInMethods: SignInMethods { SignInMethods(providers: providersAnswer ?? .appleOnly) }
  public var followsRelayAnnouncement: Bool { RelayAnnouncement.permits(signedIn: isSignedIn, tier: entitlement?.tier) }
  public func clearFailure() { failure = nil }
  public func adoptEntitlement(_ updated: Entitlement) { entitlement = updated }
  public func isLinked(_ provider: AccountIdentity.Provider) -> Bool { identities.contains { $0.provider == provider } }

  // MARK: - Providers & launch
  public func loadProviders() async {
    let client = api, origin = client.baseURL
    guard providersOrigin != origin, !isLoadingProviders else { return }
    isLoadingProviders = true; defer { isLoadingProviders = false }
    guard let answer = try? await client.providers() else {
      log?.write("ACCOUNT", "sign-in methods unreadable at \(origin.host() ?? "-"); Apple alone is offered"); return
    }
    providersAnswer = answer; providersOrigin = origin
    log?.write("ACCOUNT", "sign-in methods at \(origin.host() ?? "-"): apple=\(answer.apple) github=\(answer.github)")
  }
  public func restoreFromVault() {
    #if DEBUG
    if let fixture = Self.debugFixtureSession {
      state = .signedIn(fixture); entitlement = Entitlement(tier: .plus, source: "debug"); isDebugFixture = true
      log?.write("ACCOUNT", "DEBUG fixture session armed; no account service is called"); return
    }
    #endif
    do { state = try vault.load().map(State.signedIn) ?? .signedOut }
    catch {
      log?.write("ACCOUNT", "stored session unreadable (\(error.localizedDescription)); clearing it")
      try? vault.clear(); state = .signedOut
    }
  }

  // MARK: - Sign-in, bind, unbind, session lifecycle (§3, §7)
  private func runBusy<T>(_ work: () async throws -> T) async throws -> T {
    isBusy = true; failure = nil; defer { isBusy = false }
    do { return try await work() }
    catch { throw failed(error) }
  }
  public func signIn(identityToken: String, nonce: String) async throws {
    try await runBusy { begin(try await api.signInWithApple(identityToken: identityToken, nonce: nonce)) }
  }
  public func signInWithGitHub(code: String, redirectURI: String) async throws {
    try await runBusy { begin(try await api.signInWithGitHub(code: code, redirectURI: redirectURI)) }
  }
  @discardableResult
  public func adopt(serviceOrigin origin: URL) -> Bool {
    guard origin != api.baseURL else { return false }
    api = AccountAPI(baseURL: origin, transport: api.transport)
    providersAnswer = nil; providersOrigin = nil
    let hadSession = isSignedIn || (((try? vault.load()) ?? nil) != nil)
    clearSession(notice: hadSession ? Self.serviceChangedNotice : nil)
    log?.write("ACCOUNT", "account service set to \(origin.absoluteString)" + (hadSession ? "; the session it minted was dropped" : ""))
    return hadSession
  }
  public func signOut() async {
    isBusy = true; failure = nil; defer { isBusy = false }
    if isDebugFixture { clearSession(); log?.write("ACCOUNT", "signed out (DEBUG fixture; nothing to revoke)"); return }
    if let token = sessionToken {
      await deletePushRelay(sessionToken: token)
      do { try await api.session(token).signOut() }
      catch { log?.write("ACCOUNT", "session revoke failed: \(Self.rawDescription(error))") }
    }
    clearSession(); log?.write("ACCOUNT", "signed out")
  }
  public func deleteAccount() async throws {
    isBusy = true; failure = nil; defer { isBusy = false }
    guard let token = sessionToken else { clearSession(); throw AccountAPIError.missingSession }
    do { try await api.session(token).deleteAccount() }
    catch {
      failure = Self.sentence(for: error)
      log?.write("ACCOUNT", "account delete failed: \(Self.rawDescription(error))")
      if case AccountAPIError.unauthorized = error { clearSession() }
      throw error
    }
    clearSession(); log?.write("ACCOUNT", "account deleted on the server")
  }
  public func linkGitHub(code: String, redirectURI: String) async throws {
    try await mutateIdentity("linked a way in; \(identities.count) in all") { try await $0.link(provider: .github, code: code, redirectURI: redirectURI) }
  }
  public func linkApple(identityToken: String, nonce: String) async throws {
    try await mutateIdentity("linked a way in; \(identities.count) in all") { try await $0.linkApple(identityToken: identityToken, nonce: nonce) }
  }
  public func unlink(_ provider: AccountIdentity.Provider) async throws {
    try await mutateIdentity(nil, after: { "unlinked \(provider.rawValue); \(self.identities.count) way(s) in remain" }) { try await $0.unlink(provider: provider) }
  }
  private func mutateIdentity(_ staticMsg: String?, after: (() -> String)? = nil, _ call: (AccountAPI) async throws -> AccountProfile?) async throws {
    try await runBusy {
      guard let token = sessionToken else { throw AccountAPIError.missingSession }
      let answer = try await call(api.session(token))
      if let answer { adopt(answer) } else { _ = try? await refresh() }
      log?.write("ACCOUNT", after?() ?? staticMsg ?? "linked a way in; \(identities.count) in all")
    }
  }
  public func refresh() async throws {
    guard let session else { throw AccountAPIError.missingSession }
    if isDebugFixture { return }
    do { adopt(try await api.session(session.token).me()) }
    catch {
      if case AccountAPIError.unauthorized = error {
        clearSession(notice: "Your session ended. Sign in again.")
        log?.write("ACCOUNT", "session expired or revoked; the wall is back")
      } else {
        failure = Self.sentence(for: error)
        log?.write("ACCOUNT", "profile read failed: \(Self.rawDescription(error))")
      }
      throw error
    }
  }

  // MARK: - Push relay (§10) & relay grant
  @discardableResult
  public func registerPushRelay(_ registration: PushRelay.Registration, now: Date = Date()) async -> PushRelay.Outcome {
    guard !isDebugFixture, let token = sessionToken else { return .noSession }
    if let pushRelay, pushRelayRegistration == registration, pushRelay.expiresAt > now { return .reused(expiresAt: pushRelay.expiresAt) }
    do {
      let ticket = try await api.session(token).registerPushDevice(registration)
      pushRelay = ticket; pushRelayRegistration = registration
      log?.write("PUSH", "centre registration -> ok (\(registration.deviceToken.count) hex digit(s), relay token expires at \(Int(ticket.expiresAt.timeIntervalSince1970)))")
      return .registered(expiresAt: ticket.expiresAt)
    } catch {
      log?.write("PUSH", "centre registration failed: \(Self.rawDescription(error)); push goes on without a relay token and nothing else changes")
      return .failed(Self.rawDescription(error))
    }
  }
  public func relayGrant(now: Date = Date()) async -> String? {
    guard !isDebugFixture, followsRelayAnnouncement, let token = sessionToken else { return nil }
    if let held = relayGrantRecord, held.expiresAt.timeIntervalSince(now) > Self.relayGrantMargin { return held.grant }
    do {
      let fresh = try await api.session(token).relayGrant()
      relayGrantRecord = fresh
      log?.write("ACCOUNT", "relay grant issued: tier=\(fresh.tier.rawValue) expires at \(Int(fresh.expiresAt.timeIntervalSince1970))")
      return fresh.grant
    } catch AccountAPIError.tierRequired {
      relayGrantRecord = nil; log?.write("ACCOUNT", "relay grant refused: this plan has no self-hosted relay"); return nil
    } catch {
      log?.write("ACCOUNT", "relay grant not issued: \(Self.rawDescription(error))"); return relayGrantRecord?.grant
    }
  }

  // MARK: - Internals
  private func begin(_ answer: AccountBootstrap) {
    let session = AccountSession(bootstrap: answer)
    do { try vault.save(session) } catch { log?.write("ACCOUNT", "session could not be stored (\(error.localizedDescription))") }
    state = .signedIn(session); entitlement = answer.entitlement; identities = answer.identities
    log?.write("ACCOUNT", "signed in as \(session.user.id)")
  }
  private func adopt(_ profile: AccountProfile) {
    guard let session else { return }
    let refreshed = AccountSession(token: session.token, expiresAt: session.expiresAt, user: profile.user)
    if refreshed != session {
      do { try vault.save(refreshed) } catch { log?.write("ACCOUNT", "refreshed session could not be stored (\(error.localizedDescription))") }
      state = .signedIn(refreshed)
    }
    entitlement = profile.entitlement; identities = profile.identities
  }
  private func failed(_ error: any Error) -> any Error {
    failure = Self.sentence(for: error)
    log?.write("ACCOUNT", "sign-in failed: \(Self.rawDescription(error))")
    return error
  }
  private func clearSession(notice: String? = nil) {
    state = .signedOut; entitlement = nil; identities = []; failure = notice
    pushRelay = nil; pushRelayRegistration = nil; relayGrantRecord = nil
    do { try vault.clear() } catch { log?.write("ACCOUNT", "stored session could not be cleared (\(error.localizedDescription))") }
  }
  private func deletePushRelay(sessionToken: String) async {
    guard let registration = pushRelayRegistration else { return }
    do { try await api.session(sessionToken).unregisterPushDevice(token: registration.deviceToken); log?.write("PUSH", "centre row deleted on sign-out") }
    catch { log?.write("PUSH", "centre row could not be deleted: \(Self.rawDescription(error))") }
  }
  private static func sentence(for error: any Error) -> String { (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription }
  private static func rawDescription(_ error: any Error) -> String {
    switch error {
    case AccountAPIError.http(let status, let message): return "status \(status)\(message.map { ": \($0)" } ?? "")"
    case AccountAPIError.unreachable(let detail): return "unreachable: \(detail)"
    case AccountAPIError.tlsRejected(let detail): return "tls: \(detail)"
    default: return error.localizedDescription
    }
  }
  #if DEBUG
  public static var debugFixtureSession: AccountSession? {
    guard UserDefaults.standard.bool(forKey: "WhaleSignedIn") else { return nil }
    return AccountSession(
      token: "debug-session", expiresAt: Date(timeIntervalSince1970: 1_767_225_600),
      user: AccountUser(id: "00000000-0000-4000-8000-00000000DEB0", email: "whale.debug@privaterelay.appleid.com", emailIsPrivate: true, displayName: "Debug Account", createdAt: Date(timeIntervalSince1970: 1_766_000_000)))
  }
  #endif
}

public struct SignInMethods: Equatable, Sendable {
  public let apple, github: Bool
  public init(providers: AuthProviders, buildHasGitHubApp: Bool = GitHubOAuth.isConfigured()) {
    apple = providers.apple; github = providers.github && buildHasGitHubApp
  }
}

public struct LinkedIdentityRows: Equatable, Sendable {
  public enum Row: Hashable, Sendable { case linked(AccountIdentity), add(AccountIdentity.Provider) }
  public let rows: [Row]
  public init(identities: [AccountIdentity], canAddGitHub: Bool) {
    guard !identities.isEmpty else { rows = []; return }
    let linked = Set(identities.map(\.provider))
    var rows = identities.map(Row.linked)
    if !linked.contains(.github), canAddGitHub { rows.append(.add(.github)) }
    if !linked.contains(.apple) { rows.append(.add(.apple)) }
    self.rows = rows
  }
}
