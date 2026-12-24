import Foundation

public enum PurchaseOutcome: Sendable, Equatable {
  case success(productID: String, transactionID: UInt64?, signedTransactionInfo: String? = nil)
  case userCancelled, pending
  case unverified(productID: String?, reason: String)
}

public enum BillingError: Error, Sendable, Equatable, LocalizedError {
  case productUnavailable(String)
  case unverified(reason: String)
  case notSignedIn
  case server(String)
  public var errorDescription: String? {
    switch self {
    case .productUnavailable: return "This plan isn't on the App Store"
    case .unverified: return "The App Store couldn't verify this purchase"
    case .notSignedIn: return "Subscriptions need a signed-in account. Sign in, then subscribe."
    case .server(let detail): return detail
    }
  }
}

extension Entitlement {
  public var isPaid: Bool { tier != .free }
  public func trialDaysRemaining(now: Date) -> Int? {
    guard let trialEndsAt else { return nil }
    let seconds = trialEndsAt.timeIntervalSince(now)
    guard seconds > 0 else { return 0 }
    return Int((seconds / 86_400).rounded(.up))
  }
}
