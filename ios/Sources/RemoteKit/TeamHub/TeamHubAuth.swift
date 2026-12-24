import CryptoKit
import Foundation
import Observation

public struct TeamHubPKCE: Equatable, Sendable {
  public let verifier: String
  public static let method = "S256"
  public init?(verifier: String) {
    let trimmed = verifier.trimmingCharacters(in: .whitespacesAndNewlines)
    guard trimmed.count >= 43, trimmed.count <= 128 else { return nil }
    self.verifier = trimmed
  }
  public static func make(byteCount: Int = 32) -> TeamHubPKCE {
    var bytes = [UInt8](repeating: 0, count: max(byteCount, 32))
    for index in bytes.indices { bytes[index] = UInt8.random(in: .min ... .max) }
    return TeamHubPKCE(verifier: base64URL(Data(bytes)))!
  }
  public var challenge: String { TeamHubPKCE.base64URL(Data(SHA256.hash(data: Data(verifier.utf8)))) }
  public static func makeState(byteCount: Int = 32) -> String {
    var bytes = [UInt8](repeating: 0, count: max(byteCount, 32))
    for index in bytes.indices { bytes[index] = UInt8.random(in: .min ... .max) }
    return base64URL(Data(bytes))
  }
  static func base64URL(_ data: Data) -> String {
    data.base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
  }
}

// MARK: - Where the pair lives between launches
public protocol TeamHubCredential: Sendable {
  func load() throws -> TeamHubTokens?
  func save(_ tokens: TeamHubTokens) throws
  func clear() throws
}

public struct KeychainTeamHubCredential: TeamHubCredential {
  public static let account = "team-hub-session"
  private let secrets: SecretStore
  public init(secrets: SecretStore = SecretStore(service: SecretStore.appService)) { self.secrets = secrets }
  public func load() throws -> TeamHubTokens? {
    guard let data = try secrets.load(account: Self.account) else { return nil }
    return try TeamHubClient.decode(TeamHubTokens.self, from: data)
  }
  public func save(_ tokens: TeamHubTokens) throws {
    try secrets.save(try TeamHubClient.encode(tokens), account: Self.account)
  }
  public func clear() throws { try secrets.delete(account: Self.account) }
}

// MARK: - The account
@Observable
@MainActor
public final class TeamHubAccount {
  public enum State: Equatable, Sendable {
    case signedOut
    case signedIn(TeamHubTokens)
  }
  public private(set) var state: State = .signedOut
  public private(set) var member: TeamMember?
  public private(set) var teams: [TeamIdentityTeam] = []
  public private(set) var isBusy = false
  public private(set) var failure: String?
  private let baseURL: URL
  private let transport: any TeamHubHTTPTransport
  private let vault: any TeamHubCredential
  private let log: EventLog?
  private let now: @Sendable () -> Date
  private var refreshInFlight: Task<Void, any Error>?
  private var refreshFlights = 0
  public init(
    baseURL: URL,
    transport: any TeamHubHTTPTransport = URLSessionTeamHubTransport(),
    vault: any TeamHubCredential = KeychainTeamHubCredential(),
    log: EventLog? = nil,
    now: @escaping @Sendable () -> Date = { Date() }
  ) { self.baseURL = baseURL; self.transport = transport; self.vault = vault; self.log = log; self.now = now }

  // MARK: - What the screens read
  public var isSignedIn: Bool {
    if case .signedIn = state { return true }
    return false
  }
  public var tokens: TeamHubTokens? {
    if case .signedIn(let tokens) = state { return tokens }
    return nil
  }
  public func clearFailure() { failure = nil }
  public func anonymousClient() -> TeamHubClient { TeamHubClient(baseURL: baseURL, transport: transport) }
  public func client() throws -> TeamHubClient {
    guard let tokens else { throw TeamHubError.missingSession }
    return TeamHubClient(baseURL: baseURL, transport: transport).session(tokens.accessToken)
  }

  // MARK: - Launch
  public func restoreFromVault() {
    do {
      guard let stored = try vault.load() else { state = .signedOut; return }
      state = .signedIn(stored)
    } catch {
      log?.write("TEAM", "stored session unreadable (\(error.localizedDescription)); clearing it")
      try? vault.clear()
      state = .signedOut
    }
  }

  // MARK: - Signing in (§2, A1.1, A1.6)
  @discardableResult
  public func completeSignIn(code: String, pkce: TeamHubPKCE) async throws -> TeamMember? {
    isBusy = true; failure = nil
    defer { isBusy = false }
    do {
      let grant = try await anonymousClient().exchangeAuthorizationCode(
        code: code, codeVerifier: pkce.verifier)
      adopt(grant, reason: "sign-in")
      try? await refreshIdentity()
      return member
    } catch {
      failure = Self.sentence(for: error)
      log?.write("TEAM", "sign-in failed: \(Self.rawDescription(error))")
      throw error
    }
  }
  @discardableResult
  public func completeAccountSignIn(_ grant: TeamHubTokenGrant) async -> TeamMember? {
    isBusy = true; failure = nil
    defer { isBusy = false }
    adopt(grant, reason: "account sign-in")
    try? await refreshIdentity()
    return member
  }
  public func refreshIdentity() async throws {
    guard isSignedIn else { throw TeamHubError.missingSession }
    do {
      let identity = try await reauthorized { client in try await client.me() }
      member = identity.member; teams = identity.teams
    } catch {
      log?.write("TEAM", "identity read failed: \(Self.rawDescription(error))")
      throw error
    }
  }
  public func signOut() async {
    isBusy = true; failure = nil
    defer { isBusy = false }
    if let refreshToken = tokens?.refreshToken {
      do {
        try await client().revoke(refreshToken: refreshToken)
      } catch { log?.write("TEAM", "session revoke failed: \(Self.rawDescription(error))") }
    }
    clearSession(notice: nil)
    log?.write("TEAM", "signed out")
  }

  // MARK: - The refresh that keeps a session alive
  public func reauthorized<T>(_ body: (TeamHubClient) async throws -> T) async throws -> T {
    guard isSignedIn else { throw TeamHubError.missingSession }
    try await refreshIfExpiring()
    do { return try await body(try client()) } catch let error as TeamHubError where error.isSessionGone {
      log?.write("TEAM", "call refused as unauthenticated; refreshing once")
      do {
        try await refreshTokens()
        return try await body(try client())
      } catch let retry as TeamHubError where retry.isSessionGone {
        clearSession(notice: "Your team session ended. Sign in again.")
        throw TeamHubError.unauthorized
      }
    }
  }
  private func refreshIfExpiring() async throws {
    guard let tokens else { throw TeamHubError.missingSession }
    guard !tokens.isValid(at: now()) else { return }
    log?.write("TEAM", "access token is at or past its margin; refreshing before the call")
    try await refreshTokens()
  }
  public func refreshTokens() async throws {
    if let inFlight = refreshInFlight { return try await inFlight.value }
    guard let current = tokens else { throw TeamHubError.missingSession }
    refreshFlights &+= 1
    let flight = refreshFlights
    let task = Task { @MainActor in try await self.performRefresh(spending: current.refreshToken) }
    refreshInFlight = task
    defer { if refreshFlights == flight { refreshInFlight = nil } }
    try await task.value
  }
  private func performRefresh(spending refreshToken: String) async throws {
    do {
      let grant = try await anonymousClient().refresh(refreshToken: refreshToken)
      adopt(grant, reason: "refresh")
    } catch {
      log?.write("TEAM", "refresh failed: \(Self.rawDescription(error))")
      if Self.isDeadRefreshToken(error) {
        clearSession(notice: "Your team session ended. Sign in again.")
        throw TeamHubError.unauthorized
      }
      throw error
    }
  }
  private static func isDeadRefreshToken(_ error: any Error) -> Bool {
    guard let error = error as? TeamHubError else { return false }
    switch error {
    case .refused(let status, let code, _): return status == 401 || code == .invalidRefreshToken || code == .unauthorized
    case .missingSession, .unauthorized: return true
    case .transport, .malformed, .invalidRequest: return false
    }
  }

  // MARK: - Internals
  private func adopt(_ grant: TeamHubTokenGrant, reason: String) {
    let pair = grant.tokens(issuedAt: now())
    do {
      try vault.save(pair)
    } catch { log?.write("TEAM", "session could not be stored (\(error.localizedDescription))") }
    state = .signedIn(pair)
    if let member = grant.member { self.member = member }
    log?.write("TEAM", "\(reason): pair stored, access token lives \(pair.expiresIn) s")
  }
  private func clearSession(notice: String?) {
    state = .signedOut; member = nil; teams = []; failure = notice
    do {
      try vault.clear()
    } catch { log?.write("TEAM", "stored session could not be cleared (\(error.localizedDescription))") }
  }
  private static func sentence(for error: any Error) -> String {
    (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription
  }
  private static func rawDescription(_ error: any Error) -> String {
    switch error {
    case TeamHubError.refused(let status, let code, let message):
      let detail = message.map { ": \($0)" } ?? ""
      return "status \(status) \(code?.rawValue ?? "-")\(detail)"
    default: return error.localizedDescription
    }
  }
}
