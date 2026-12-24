import Foundation
import Testing
@testable import RemoteKit
private let plusProduct = BillingProduct(id: "dev.dsh.Whale.plus.monthly", tier: .plus, displayName: "Whale Plus", displayPrice: "$2.99", summary: "Multi-host pairing sync, cloud backup and push.", trialDays: 7)
private let proProduct = BillingProduct(id: "dev.dsh.Whale.pro.monthly", tier: .pro, displayName: "Whale Pro", displayPrice: "$9.99", summary: "Everything in Plus, priority support and multiple seats.")
private let accountToken = UUID(uuidString: "6B1C7A3E-3B4D-4E45-9C1F-8A2D5E6F7A80")!
private final class StubStoreKitGateway: StoreKitGateway, @unchecked Sendable {
  private let lock = NSLock()
  private var productList: [BillingProduct]; private var loadFailure: (any Error)?; private var answer: Result<PurchaseOutcome, any Error>
  private var purchases: [String] = []; private var tokens: [UUID] = []; private var syncCount = 0; private var currentJWS: [String]
  private var continuation: AsyncStream<PurchaseOutcome>.Continuation?
  init(products: [BillingProduct] = [plusProduct, proProduct], loadFailure: (any Error)? = nil, answer: Result<PurchaseOutcome, any Error> = .success(.success(productID: plusProduct.id, transactionID: 1)), currentJWS: [String] = []) {
    self.productList = products; self.loadFailure = loadFailure; self.answer = answer; self.currentJWS = currentJWS
  }
  var hasListener: Bool { lock.withLock { continuation != nil } }
  var purchasedProductIDs: [String] { lock.withLock { purchases } }
  var appAccountTokens: [UUID] { lock.withLock { tokens } }
  var syncs: Int { lock.withLock { syncCount } }
  func loadProducts() async throws -> [BillingProduct] { try lock.withLock { loadFailure.map(Result.failure) ?? .success(productList) }.get() }
  func purchase(productID: String, appAccountToken: UUID) async throws -> PurchaseOutcome {
    try lock.withLock { purchases.append(productID); tokens.append(appAccountToken); return answer }.get()
  }
  func sync() async throws { lock.withLock { syncCount += 1 } }
  func currentEntitlementTransactions() async -> [String] { lock.withLock { currentJWS } }
  func transactionUpdates() -> AsyncStream<PurchaseOutcome> { AsyncStream { c in lock.withLock { self.continuation = c } } }
  func deliver(_ outcome: PurchaseOutcome) { lock.withLock { continuation }?.yield(outcome) }
}
private final class StubEntitlementSource: BillingEntitlementSource, @unchecked Sendable {
  private let lock = NSLock(); private var answer: Result<Entitlement, any Error>; private var syncAnswer: Result<Entitlement, any Error>?
  private var reads = 0; private var synced: [String] = []
  init(_ answer: Result<Entitlement, any Error> = .success(Entitlement(tier: .free, source: "none")), syncAnswer: Result<Entitlement, any Error>? = nil) {
    self.answer = answer; self.syncAnswer = syncAnswer
  }
  var readCount: Int { lock.withLock { reads } }
  var syncedTransactions: [String] { lock.withLock { synced } }
  func set(_ answer: Result<Entitlement, any Error>) { lock.withLock { self.answer = answer } }
  func fetchEntitlement() async throws -> Entitlement { try lock.withLock { reads += 1; return answer }.get() }
  func syncTransaction(signedTransactionInfo: String) async throws -> Entitlement {
    try lock.withLock { synced.append(signedTransactionInfo); return syncAnswer ?? answer }.get()
  }
}
@MainActor @Suite("BillingStore") struct BillingStoreTests {
  private func mk(_ g: StubStoreKitGateway = StubStoreKitGateway(), _ e: StubEntitlementSource = StubEntitlementSource(), token: UUID? = accountToken, now: @escaping @Sendable () -> Date = { Date() }) -> BillingStore {
    BillingStore(gateway: g, entitlements: e, appAccountToken: token, now: now)
  }
  @Test func purchaseOutcomesAndGuards() async throws {
    let g1 = StubStoreKitGateway(), e1 = StubEntitlementSource(.success(Entitlement(tier: .plus, source: "appstore"))), s1 = mk(g1, e1)
    try await s1.purchase(tier: .plus)
    #expect((s1.phase, e1.readCount, s1.tier, g1.purchasedProductIDs, g1.appAccountTokens) == (.purchased(.plus), 1, .plus, ["dev.dsh.Whale.plus.monthly"], [accountToken]))
    let e2 = StubEntitlementSource(), s2 = mk(StubStoreKitGateway(answer: .success(.userCancelled)), e2)
    try await s2.purchase(tier: .plus)
    #expect((s2.phase, e2.readCount, s2.tier, s2.verificationFailure == nil) == (.cancelled(.plus), 0, .free, true))
    let e3 = StubEntitlementSource(), s3 = mk(StubStoreKitGateway(answer: .success(.pending)), e3)
    try await s3.purchase(tier: .pro)
    #expect((s3.phase, e3.readCount, s3.tier) == (.pending(.pro), 0, .free))
    let e4 = StubEntitlementSource(), s4 = mk(StubStoreKitGateway(answer: .success(.unverified(productID: plusProduct.id, reason: "signature mismatch"))), e4)
    await #expect(throws: BillingError.unverified(reason: "signature mismatch")) { try await s4.purchase(tier: .plus) }
    if case .failed = s4.phase {} else { Issue.record("expected failed") }
    #expect((s4.verificationFailure, s4.tier, e4.readCount) == ("signature mismatch", .free, 0))
    for tok in [nil, BillingStore.unclaimedAppAccountToken] as [UUID?] {
      let g = StubStoreKitGateway(), s = mk(g, token: tok)
      await #expect(throws: BillingError.notSignedIn) { try await s.purchase(tier: .plus) }
      #expect((g.purchasedProductIDs.isEmpty, g.appAccountTokens.isEmpty) == (true, true))
    }
    let g5 = StubStoreKitGateway(), s5 = mk(g5)
    await #expect(throws: BillingError.productUnavailable("Free")) { try await s5.purchase(tier: .free) }
    #expect(g5.purchasedProductIDs.isEmpty)
  }
  @Test func restoreTrialsSyncAuthAndProducts() async throws {
    let g1 = StubStoreKitGateway(), e1 = StubEntitlementSource(.success(Entitlement(tier: .pro, source: "appstore"))), s1 = mk(g1, e1)
    try await s1.restore()
    #expect((g1.syncs, e1.readCount, s1.tier, s1.isRestoring) == (1, 1, .pro, false))
    let now = Date(timeIntervalSince1970: 1_766_000_000)
    let s2 = mk(StubStoreKitGateway(), StubEntitlementSource(.success(Entitlement(tier: .plus, source: "appstore", trialEndsAt: now.addingTimeInterval(5.2 * 86_400)))), now: { now })
    await s2.syncEntitlement(); #expect((s2.tier, s2.trialDaysRemaining) == (.plus, 6))
    let s3 = mk(StubStoreKitGateway(), StubEntitlementSource(.success(Entitlement(tier: .plus, source: "appstore", trialEndsAt: now.addingTimeInterval(-3_600)))), now: { now })
    await s3.syncEntitlement(); #expect(s3.trialDaysRemaining == 0)
    let e4 = StubEntitlementSource(.success(Entitlement(tier: .pro, source: "appstore"))), s4 = mk(StubStoreKitGateway(), e4)
    await s4.syncEntitlement(); #expect(s4.tier == .pro)
    e4.set(.failure(AccountAPIError.unauthorized)); await s4.syncEntitlement()
    #expect((s4.tier, s4.entitlementError) == (.free, BillingError.notSignedIn.errorDescription))
    let s5 = mk(StubStoreKitGateway(), StubEntitlementSource(.success(Entitlement(tier: .plus, source: "appstore"))))
    await s5.syncEntitlement(); #expect(s5.tier == .plus)
    s5.attach(api: nil, appAccountToken: nil); await s5.syncEntitlement()
    #expect((s5.entitlement == nil, s5.tier) == (true, .free))
    await #expect(throws: BillingError.notSignedIn) { try await s5.purchase(tier: .plus) }
    let s6 = mk(); await s6.loadProducts()
    #expect((s6.products.map(\.tier), s6.product(for: .plus)?.priceLine, s6.product(for: .plus)?.trialLine, s6.product(for: .pro)?.trialLine, s6.productsError == nil) == ([.plus, .pro], "$2.99/month", "7-day free trial", nil, true))
    let s7 = mk(StubStoreKitGateway(loadFailure: BillingError.productUnavailable("offline")))
    await s7.loadProducts()
    #expect((s7.products.isEmpty, s7.product(for: .plus) == nil, s7.productsError != nil, s7.isLoadingProducts) == (true, true, true, false))
  }
  @Test func transactionUpdatesRefreshAndRejectUnverified() async throws {
    let g1 = StubStoreKitGateway(), e1 = StubEntitlementSource(.success(Entitlement(tier: .plus, source: "appstore"))), s1 = mk(g1, e1)
    s1.startTransactionObserver(); _ = await waitUntil(timeout: 2) { g1.hasListener }
    e1.set(.success(Entitlement(tier: .pro, source: "appstore")))
    g1.deliver(.success(productID: proProduct.id, transactionID: 2))
    _ = await waitUntil(timeout: 2) { await MainActor.run { s1.tier == .pro } }
    #expect((s1.tier, s1.phase) == (.pro, .purchased(.pro))); s1.stopTransactionObserver()
    let g2 = StubStoreKitGateway(), e2 = StubEntitlementSource(), s2 = mk(g2, e2)
    s2.startTransactionObserver(); _ = await waitUntil(timeout: 2) { g2.hasListener }
    g2.deliver(.unverified(productID: nil, reason: "bad signature"))
    _ = await waitUntil(timeout: 2) { await MainActor.run { s2.verificationFailure != nil } }
    #expect((s2.verificationFailure, s2.tier, e2.readCount) == ("bad signature", .free, 0)); s2.stopTransactionObserver()
  }
  @Test func signedTransactionSyncsImmediatelyAndFallsBackOnError() async throws {
    var observed: [Entitlement] = []
    let g1 = StubStoreKitGateway(answer: .success(.success(productID: plusProduct.id, transactionID: 9, signedTransactionInfo: "jws-buy")))
    let e1 = StubEntitlementSource(.success(Entitlement(tier: .free, source: "none")), syncAnswer: .success(Entitlement(tier: .plus, source: "appstore")))
    let s1 = BillingStore(gateway: g1, entitlements: e1, appAccountToken: accountToken, onEntitlement: { observed.append($0) })
    try await s1.purchase(tier: .plus)
    #expect((s1.tier, e1.syncedTransactions, e1.readCount) == (.plus, ["jws-buy"], 0))
    #expect(observed.map(\.tier) == [.plus])

    let g2 = StubStoreKitGateway(currentJWS: ["jws-restore"])
    let e2 = StubEntitlementSource(.success(Entitlement(tier: .free, source: "none")), syncAnswer: .success(Entitlement(tier: .pro, source: "appstore")))
    let s2 = BillingStore(gateway: g2, entitlements: e2, appAccountToken: accountToken)
    try await s2.restore()
    #expect((s2.tier, g2.syncs, e2.syncedTransactions, e2.readCount) == (.pro, 1, ["jws-restore"], 0))

    let g3 = StubStoreKitGateway(answer: .success(.success(productID: plusProduct.id, transactionID: 10, signedTransactionInfo: "jws-old-server")))
    let e3 = StubEntitlementSource(.success(Entitlement(tier: .plus, source: "appstore")), syncAnswer: .failure(AccountAPIError.http(status: 404, message: "not_found")))
    let s3 = BillingStore(gateway: g3, entitlements: e3, appAccountToken: accountToken)
    try await s3.purchase(tier: .plus)
    #expect((s3.tier, e3.syncedTransactions, e3.readCount) == (.plus, ["jws-old-server"], 1))
  }
}
#if DEBUG
@MainActor @Suite("BillingFixture", .serialized) struct BillingFixtureTests {
  private static let flag = "WhaleBillingFixture"
  private func arm(_ on: Bool) { if on { UserDefaults.standard.set(true, forKey: Self.flag) } else { UserDefaults.standard.removeObject(forKey: Self.flag) } }
  @Test func fixtureRowsAndFallbackBehavior() async {
    let rows = BillingFixture.products
    #expect((rows.map(\.id), rows.map(\.tier), rows.map(\.displayPrice), rows.map(\.priceLine), rows.map(\.trialDays), rows.first?.trialLine) == (["dev.dsh.Whale.plus.monthly", "dev.dsh.Whale.pro.monthly"], [.plus, .pro], ["$2.99", "$9.99"], ["$2.99/month", "$9.99/month"], [7, nil], "7-day free trial"))
    #expect(rows.allSatisfy { $0.tier.productID == $0.id })
    #expect((BillingFixture.fallback(armed: true).count, BillingFixture.fallback(armed: false).isEmpty) == (2, true))
    arm(false)
    let unarmed = BillingStore(gateway: StubStoreKitGateway(products: []), entitlements: StubEntitlementSource(), appAccountToken: UUID())
    await unarmed.loadProducts(); #expect((unarmed.products.isEmpty, unarmed.product(for: .plus) == nil, unarmed.productsError == nil) == (true, true, true))
    arm(true); defer { arm(false) }
    #expect((BillingFixture.isEnabled, BillingFixture.fallback().count) == (true, 2))
    let armed = BillingStore(gateway: StubStoreKitGateway(products: []), entitlements: StubEntitlementSource(), appAccountToken: UUID())
    await armed.loadProducts(); #expect((armed.products.map(\.displayPrice), armed.productsError == nil, armed.tier) == (["$2.99", "$9.99"], true, .free))
    let real = BillingProduct(id: "dev.dsh.Whale.pro.monthly", tier: .pro, displayName: "Whale Pro", displayPrice: "€11.99", summary: "The storefront's own price.")
    let override = BillingStore(gateway: StubStoreKitGateway(products: [real]), entitlements: StubEntitlementSource(), appAccountToken: UUID())
    await override.loadProducts(); #expect(override.products.map(\.displayPrice) == ["€11.99"])
  }
}
#endif
