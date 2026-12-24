import Foundation

public protocol BillingEntitlementSource: Sendable {
  func fetchEntitlement() async throws -> Entitlement
  func syncTransaction(signedTransactionInfo: String) async throws -> Entitlement
}

public extension BillingEntitlementSource {
  func syncTransaction(signedTransactionInfo: String) async throws -> Entitlement {
    try await fetchEntitlement()
  }
}

extension AccountAPI: BillingEntitlementSource {
  public func fetchEntitlement() async throws -> Entitlement { try await me().entitlement }
  public func syncTransaction(signedTransactionInfo: String) async throws -> Entitlement {
    try await syncAppStoreTransaction(signedTransactionInfo: signedTransactionInfo)
  }
}
