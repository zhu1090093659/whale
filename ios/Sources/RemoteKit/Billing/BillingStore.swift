import Foundation
import Observation

@MainActor
@Observable
public final class BillingStore {
  public enum Phase: Sendable, Equatable {
    case idle
    case purchasing(Entitlement.Tier)
    case purchased(Entitlement.Tier)
    case pending(Entitlement.Tier)
    case cancelled(Entitlement.Tier)
    case failed(String)
  }

  // MARK: - Observable state
  public private(set) var products: [BillingProduct] = []
  public private(set) var isLoadingProducts = false
  public private(set) var productsError: String?
  public private(set) var phase: Phase = .idle
  public private(set) var entitlement: Entitlement?
  public private(set) var entitlementError: String?
  public private(set) var verificationFailure: String?
  public private(set) var isRestoring = false
  private let gateway: any StoreKitGateway
  private let now: @Sendable () -> Date
  private let log: EventLog?
  private let onEntitlement: (@MainActor (Entitlement) -> Void)?
  private var updatesTask: Task<Void, Never>?
  private var entitlements: (any BillingEntitlementSource)?
  private var appAccountToken: UUID?
  public init(
    gateway: any StoreKitGateway = LiveStoreKitGateway(),
    entitlements: (any BillingEntitlementSource)? = nil,
    appAccountToken: UUID? = nil,
    now: @escaping @Sendable () -> Date = { Date() },
    log: EventLog? = nil,
    onEntitlement: (@MainActor (Entitlement) -> Void)? = nil
  ) {
    self.gateway = gateway; self.entitlements = entitlements; self.appAccountToken = Self.claimable(appAccountToken)
    self.now = now; self.log = log; self.onEntitlement = onEntitlement
  }
  private static func claimable(_ token: UUID?) -> UUID? {
    guard let token, token != unclaimedAppAccountToken else { return nil }
    return token
  }
  public static let unclaimedAppAccountToken = UUID(
    uuid: (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
  public func attach(api: AccountAPI?, appAccountToken: UUID?) {
    self.entitlements = api.map { $0 as any BillingEntitlementSource }
    self.appAccountToken = Self.claimable(appAccountToken)
    if api == nil {
      entitlement = nil; entitlementError = nil
    }
  }

  // MARK: - Derived
  public var tier: Entitlement.Tier { entitlement?.tier ?? .free }
  public var trialDaysRemaining: Int? { entitlement?.trialDaysRemaining(now: now()) }
  public func product(for tier: Entitlement.Tier) -> BillingProduct? {
    products.first { $0.tier == tier }
  }
  public func isPurchasing(_ tier: Entitlement.Tier) -> Bool { phase == .purchasing(tier) }

  // MARK: - Products
  public func loadProducts() async {
    guard !isLoadingProducts else { return }
    isLoadingProducts = true; productsError = nil
    defer { isLoadingProducts = false }
    do {
      let loaded = try await gateway.loadProducts()
      #if DEBUG
        products = loaded.isEmpty ? BillingFixture.fallback() : loaded
      #else
        products = loaded
      #endif
      log?.write("BILLING", "loaded \(loaded.count) StoreKit product(s): \(loaded.map(\.id).joined(separator: ", "))")
    } catch {
      products = []; productsError = error.localizedDescription
      log?.write("BILLING", "product load failed: \(error.localizedDescription)")
    }
  }

  // MARK: - Purchase
  public func purchase(tier: Entitlement.Tier) async throws {
    guard let productID = tier.productID else { throw BillingError.productUnavailable(tier.title) }
    guard let token = appAccountToken else { throw BillingError.notSignedIn }
    phase = .purchasing(tier)
    let outcome: PurchaseOutcome
    do { outcome = try await gateway.purchase(productID: productID, appAccountToken: token) } catch {
      phase = .failed(error.localizedDescription)
      log?.write("BILLING", "purchase \(productID) failed: \(error.localizedDescription)")
      throw error
    }
    try await apply(outcome, requested: tier)
  }
  private func apply(_ outcome: PurchaseOutcome, requested tier: Entitlement.Tier) async throws {
    switch outcome {
    case .success(_, _, let signedTransactionInfo):
      phase = .purchased(tier)
      await commitTransaction(signedTransactionInfo)
    case .userCancelled: phase = .cancelled(tier)
    case .pending: phase = .pending(tier)
    case .unverified(_, let reason):
      verificationFailure = reason
      let failure = BillingError.unverified(reason: reason)
      phase = .failed(failure.localizedDescription)
      log?.write("BILLING", "purchase verification failed: \(reason)")
      throw failure
    }
  }

  // MARK: - Restore
  public func restore() async throws {
    guard !isRestoring else { return }
    isRestoring = true
    defer { isRestoring = false }
    try await gateway.sync()
    let active = await gateway.currentEntitlementTransactions()
    if active.isEmpty {
      await syncEntitlement()
    } else {
      for signed in active { await commitTransaction(signed) }
    }
  }

  // MARK: - Entitlement
  private func commitTransaction(_ signedTransactionInfo: String?) async {
    guard let signed = signedTransactionInfo, !signed.isEmpty, let entitlements else {
      await syncEntitlement()
      return
    }
    do {
      let updated = try await entitlements.syncTransaction(signedTransactionInfo: signed)
      entitlement = updated; entitlementError = nil
      onEntitlement?(updated)
      log?.write("BILLING", "synced transaction -> tier=\(updated.tier.rawValue)")
    } catch {
      log?.write("BILLING", "client transaction sync fallback to /v1/me: \(error.localizedDescription)")
      await syncEntitlement()
    }
  }
  public func syncEntitlement() async {
    guard let entitlements else {
      entitlement = nil; entitlementError = BillingError.notSignedIn.errorDescription
      return
    }
    do {
      let fetched = try await entitlements.fetchEntitlement()
      entitlement = fetched; entitlementError = nil
      onEntitlement?(fetched)
    } catch AccountAPIError.unauthorized, AccountAPIError.missingSession {
      entitlement = nil; entitlementError = BillingError.notSignedIn.errorDescription
    } catch { entitlementError = error.localizedDescription }
  }

  // MARK: - Transaction updates
  public func startTransactionObserver() {
    guard updatesTask == nil else { return }
    updatesTask = Task { [weak self] in
      guard let updates = self?.gateway.transactionUpdates() else { return }
      for await outcome in updates {
        guard let self else { return }
        await self.observe(outcome)
      }
    }
  }
  public func stopTransactionObserver() {
    updatesTask?.cancel()
    updatesTask = nil
  }
  private func observe(_ outcome: PurchaseOutcome) async {
    switch outcome {
    case .success(let productID, _, let signedTransactionInfo):
      if let tier = Entitlement.Tier(productID: productID) { phase = .purchased(tier) }
      await commitTransaction(signedTransactionInfo)
    case .unverified(_, let reason): verificationFailure = reason
    case .userCancelled, .pending: break
    }
  }
}
