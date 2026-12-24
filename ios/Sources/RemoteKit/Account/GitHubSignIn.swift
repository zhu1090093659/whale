import Foundation

public enum GitHubOAuth {
  public static let authorizeEndpoint = URL(string: "https://github.com/login/oauth/authorize")!
  public static let redirectURI = "whale://auth/github"
  public static let clientID = "Ov23limo3C7Q3LAUmO7U"
  public static let scope = "read:user user:email"
  public static let cancelledErrorDomain = "com.apple.AuthenticationServices.WebAuthenticationSession"
  public static let cancelledErrorCode = 1
  public static func makeState(byteCount: Int = 32) -> String {
    var bytes = [UInt8](repeating: 0, count: max(byteCount, 32))
    for index in bytes.indices { bytes[index] = UInt8.random(in: .min ... .max) }
    return Data(bytes).base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
  }
  public static func isConfigured(clientID: String = GitHubOAuth.clientID) -> Bool {
    !clientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
  }
  public static func authorizeURL(state: String, clientID: String = GitHubOAuth.clientID) -> URL? {
    let identifier = clientID.trimmingCharacters(in: .whitespacesAndNewlines)
    let nonce = state.trimmingCharacters(in: .whitespacesAndNewlines)
    guard isConfigured(clientID: identifier), !nonce.isEmpty else { return nil }
    var components = URLComponents(url: authorizeEndpoint, resolvingAgainstBaseURL: false)
    components?.queryItems = [
      URLQueryItem(name: "client_id", value: identifier), URLQueryItem(name: "redirect_uri", value: redirectURI),
      URLQueryItem(name: "scope", value: scope), URLQueryItem(name: "state", value: nonce),
      URLQueryItem(name: "allow_signup", value: "true"),
    ]
    return components?.url
  }
  public static func code(from callback: URL, expectedState: String) throws -> String {
    guard let answer = URLComponents(url: callback, resolvingAgainstBaseURL: false),
          let registered = URLComponents(string: redirectURI) else {
      throw GitHubSignInFailure.unavailable("The GitHub answer couldn't be read. Try again.")
    }
    guard answer.scheme?.lowercased() == registered.scheme?.lowercased(),
          answer.host?.lowercased() == registered.host?.lowercased(),
          answer.path == registered.path else {
      throw GitHubSignInFailure.unavailable("That wasn't the reply to this sign-in. Try again.")
    }
    let items = answer.queryItems ?? []
    func value(_ name: String) -> String? { items.first { $0.name == name }?.value }
    guard value("state") == expectedState else { throw GitHubSignInFailure.stateMismatch }
    if value("error") != nil { throw GitHubSignInFailure.denied }
    guard let code = value("code")?.trimmingCharacters(in: .whitespacesAndNewlines),
          !code.isEmpty else { throw GitHubSignInFailure.noCode }
    return code
  }
  public static func failure(for error: any Error) -> GitHubSignInFailure {
    if let failure = error as? GitHubSignInFailure { return failure }
    if let api = error as? AccountAPIError {
      switch api {
      case .githubRejected: return .denied
      case .notConfigured: return .notConfigured
      case .suspended: return .server("This account is suspended. Contact support.")
      case .http(let status, let message):
        if status == 503 || message == "not_configured" { return .notConfigured }
        if status == 401 { return .denied }
        if status == 409, message == "link_required" { return .linkRequired }
        if status == 429 { return .server("Too many sign-in attempts. Wait a minute and try again.") }
        return .server("The account service couldn't finish this sign-in. Try again.")
      default:
        return .server(
          api.errorDescription ?? "The account service couldn't finish this sign-in. Try again.")
      }
    }
    let boxed = error as NSError
    if boxed.domain == cancelledErrorDomain, boxed.code == cancelledErrorCode { return .cancelled }
    return .server(error.localizedDescription)
  }
}

public enum GitHubSignInFailure: Error, Equatable, Sendable {
  case cancelled, denied, notConfigured, notSetUp, stateMismatch, noCode
  case unavailable(String)
  case linkRequired
  case server(String)
}

extension GitHubSignInFailure: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .cancelled: return "GitHub sign-in was cancelled."
    case .denied: return "GitHub refused this sign-in. Try again, or use Sign in with Apple."
    case .notConfigured: return "GitHub sign-in is switched off on this server."
    case .notSetUp: return "This build has no GitHub OAuth app. Use Sign in with Apple."
    case .stateMismatch: return "That answer wasn't for this sign-in. Try again."
    case .noCode: return "GitHub didn't send a code back. Try again."
    case .unavailable(let detail): return detail
    case .linkRequired:
      return "This email already belongs to another Whale account. "
        + "Sign in with that account, then link GitHub from Settings."
    case .server(let detail): return detail
    }
  }
}
