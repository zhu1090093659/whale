import Foundation

public struct TeamHubAccountSignIn: Sendable {
  private let accountTransport: any AccountHTTPTransport
  private let hubTransport: any TeamHubHTTPTransport
  public init(
    accountTransport: any AccountHTTPTransport = URLSessionAccountTransport(),
    hubTransport: any TeamHubHTTPTransport = URLSessionTeamHubTransport()
  ) { self.accountTransport = accountTransport; self.hubTransport = hubTransport }
  public func signIn(
    accountSessionToken: String?,
    addresses: ServiceAddresses
  ) async throws -> TeamHubTokenGrant {
    let token = (accountSessionToken ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    guard !token.isEmpty else { throw TeamHubAccountSignInError.accountSignedOut }
    let account = AccountAPI(baseURL: addresses.accountService, transport: accountTransport)
    let hub = TeamHubClient(baseURL: addresses.teamHub, transport: hubTransport)
    for attempt in 0..<2 {
      let assertion = try await self.assertion(from: account, token: token)
      do {
        return try await hub.signInWithAccount(assertion: assertion.assertion)
      } catch let error as TeamHubError where error.isSessionGone {
        if attempt == 1 { throw TeamHubAccountSignInError.assertionRejected }
      } catch let error as TeamHubError { throw Self.translate(error) }
    }
    throw TeamHubAccountSignInError.assertionRejected
  }
  private func assertion(from account: AccountAPI, token: String) async throws -> AccountAssertion {
    do { return try await account.session(token).assertion() } catch let error as AccountAPIError {
      switch error {
      case .unauthorized: throw TeamHubAccountSignInError.accountSessionEnded
      case .suspended: throw TeamHubAccountSignInError.accountSuspended
      case .tlsRejected(let detail): throw TeamHubAccountSignInError.accountServiceTLSIntercepted(detail: detail)
      case .unreachable(let detail), .transport(let detail):
        throw TeamHubAccountSignInError.unreachable(.accountService, detail: detail)
      case .http(let status, let message) where status == 503:
        throw TeamHubAccountSignInError.accountServiceNotReady(message: message)
      case .http(let status, let message):
        throw TeamHubAccountSignInError.accountServiceRefused(status: status, message: message)
      default: throw TeamHubAccountSignInError.malformed(error.localizedDescription)
      }
    }
  }
  private static func translate(_ error: TeamHubError) -> TeamHubAccountSignInError {
    switch error {
    case .refused(let status, let code, _) where status == 409 && (code == .notLinked || code == nil): return .notLinked
    case .refused(let status, _, _) where status == 403: return .membershipInactive
    case .refused(let status, let code, let message): return .hubRefused(status: status, code: code, message: message)
    case .transport(let detail): return .unreachable(.teamHub, detail: detail)
    case .malformed, .invalidRequest, .missingSession, .unauthorized: return .malformed(error.localizedDescription)
    }
  }
}

public enum TeamHubAccountSignInError: Error, Equatable, Sendable {
  case accountSignedOut, accountSessionEnded, accountSuspended
  case accountServiceNotReady(message: String?)
  case accountServiceRefused(status: Int, message: String?)
  case notLinked, membershipInactive, assertionRejected
  case hubRefused(status: Int, code: TeamHubErrorCode?, message: String?)
  case unreachable(Service, detail: String)
  case accountServiceTLSIntercepted(detail: String)
  case malformed(String)
  public enum Service: String, Equatable, Sendable {
    case accountService, teamHub
  }
}

extension TeamHubAccountSignInError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .accountSignedOut: return "Sign in to Whale first, then connect your team."
    case .accountSessionEnded: return "Your Whale account session ended. Sign in again."
    case .accountSuspended: return "This Whale account is suspended. Contact support."
    case .accountServiceNotReady:
      return "This account server has not been set up for team sign-in. Ask an admin to finish that."
    case .accountServiceRefused: return "The account service refused the sign-in. Try again."
    case .notLinked: return TeamHubError.refused(status: 409, code: .notLinked, message: nil).errorDescription
    case .membershipInactive: return "The membership bound to your account is not active. Ask an admin on that hub."
    case .assertionRejected: return "The hub refused the sign-in twice. Try again in a moment."
    case .hubRefused(let status, let code, let message):
      return TeamHubError.refused(status: status, code: code, message: message).errorDescription
    case .unreachable(.accountService, _):
      return "The account service could not be reached. Check the connection and try again."
    case .accountServiceTLSIntercepted:
      return "The secure connection to the account service failed. Turn off any VPN or proxy node, then try again; if it still fails, its certificate is the problem."
    case .unreachable(.teamHub, _): return "The team hub could not be reached. Check the connection and try again."
    case .malformed: return "The sign-in reply could not be read."
    }
  }
}
