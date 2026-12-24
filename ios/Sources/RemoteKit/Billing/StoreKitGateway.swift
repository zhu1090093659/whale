import Foundation
import StoreKit
#if canImport(UIKit)
import UIKit
#endif

public protocol StoreKitGateway: Sendable {
  func loadProducts() async throws -> [BillingProduct]
  func purchase(productID: String, appAccountToken: UUID) async throws -> PurchaseOutcome
  func sync() async throws
  func transactionUpdates() -> AsyncStream<PurchaseOutcome>
  func currentEntitlementTransactions() async -> [String]
}

public extension StoreKitGateway {
  func currentEntitlementTransactions() async -> [String] { [] }
}

private final class ProductCache: @unchecked Sendable {
  private let lock = NSLock()
  private var items: [String: Product] = [:]
  func store(_ products: [Product]) {
    lock.withLock {
      for product in products { items[product.id] = product }
    }
  }
  func product(for id: String) -> Product? { lock.withLock { items[id] } }
}

public struct LiveStoreKitGateway: StoreKitGateway {
  private let cache = ProductCache()
  public init() {}
  public func loadProducts() async throws -> [BillingProduct] {
    let products = try await Product.products(for: BillingCatalog.productIDs)
    cache.store(products)
    return products.compactMap(Self.flatten)
  }
  public func purchase(productID: String, appAccountToken: UUID) async throws -> PurchaseOutcome {
    let product: Product
    if let cached = cache.product(for: productID) {
      product = cached
    } else if let fetched = try await Product.products(for: [productID]).first {
      cache.store([fetched])
      product = fetched
    } else {
      throw BillingError.productUnavailable(productID)
    }
    let result = try await Self.performPurchase(product, appAccountToken: appAccountToken)
    switch result {
    case .success(let verification):
      switch verification {
      case .verified(let transaction):
        let jws = verification.jwsRepresentation
        await transaction.finish()
        return .success(productID: transaction.productID, transactionID: transaction.id, signedTransactionInfo: jws)
      case .unverified(_, let error): return .unverified(productID: productID, reason: error.localizedDescription)
      }
    case .userCancelled: return .userCancelled
    case .pending:
      return .pending
    @unknown default:
      return .pending
    }
  }
  @MainActor
  private static func performPurchase(_ product: Product, appAccountToken: UUID) async throws -> Product.PurchaseResult {
    let options: Set<Product.PurchaseOption> = [.appAccountToken(appAccountToken)]
    #if canImport(UIKit)
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    if let scene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first {
      return try await product.purchase(confirmIn: scene, options: options)
    }
    #endif
    return try await product.purchase(options: options)
  }
  public func sync() async throws { try await AppStore.sync() }
  public func currentEntitlementTransactions() async -> [String] {
    var signed: [String] = []
    for await result in Transaction.currentEntitlements {
      guard case .verified(let transaction) = result,
            Entitlement.Tier(productID: transaction.productID) != nil else { continue }
      signed.append(result.jwsRepresentation)
    }
    return signed
  }
  public func transactionUpdates() -> AsyncStream<PurchaseOutcome> {
    AsyncStream { continuation in
      let task = Task {
        for await result in Transaction.updates {
          switch result {
          case .verified(let transaction):
            let jws = result.jwsRepresentation
            await transaction.finish()
            continuation.yield(.success(productID: transaction.productID, transactionID: transaction.id, signedTransactionInfo: jws))
          case .unverified(_, let error):
            continuation.yield(.unverified(productID: nil, reason: error.localizedDescription))
          }
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in task.cancel() }
    }
  }
  private static func flatten(_ product: Product) -> BillingProduct? {
    guard let tier = Entitlement.Tier(productID: product.id) else { return nil }
    return BillingProduct(
      id: product.id,
      tier: tier,
      displayName: product.displayName,
      displayPrice: product.displayPrice,
      summary: product.description,
      trialDays: product.subscription?.introductoryOffer.map { days(of: $0.period) }
    )
  }
  private static func days(of period: Product.SubscriptionPeriod) -> Int {
    switch period.unit {
    case .day: return period.value
    case .week: return period.value * 7
    case .month: return period.value * 30
    case .year: return period.value * 365
    @unknown default: return 0
    }
  }
}
