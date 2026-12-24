import AuthenticationServices
import RemoteKit
import UIKit
@MainActor
final class WebAuthenticator: NSObject, ASWebAuthenticationPresentationContextProviding {
  enum Failure: LocalizedError {
    case couldNotStart
    case noCallback
    var errorDescription: String? {
      switch self {
      case .couldNotStart: return String(localized: "The sign-in window could not be opened.")
      case .noCallback: return String(localized: "The sign-in window closed without answering.")
      }
    }
  }
  private var session: ASWebAuthenticationSession?
  func authenticate(url: URL) async throws -> URL {
    try await withCheckedThrowingContinuation { continuation in
      let session = ASWebAuthenticationSession(
        url: url,
        callbackURLScheme: DeepLink.scheme
      ) { callback, error in
        if let error {
          continuation.resume(throwing: error)
          return
        }
        guard let callback else {
          continuation.resume(throwing: Failure.noCallback)
          return
        }
        continuation.resume(returning: callback)
      }
      session.presentationContextProvider = self
      session.prefersEphemeralWebBrowserSession = false
      self.session = session
      guard session.start() else {
        continuation.resume(throwing: Failure.couldNotStart)
        return
      }
    }
  }
  func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    let window = scenes.flatMap(\.windows).first { $0.isKeyWindow }
    return window ?? ASPresentationAnchor()
  }
}
