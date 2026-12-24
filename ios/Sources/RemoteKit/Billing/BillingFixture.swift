#if DEBUG
import Foundation

public enum BillingFixture {
  public static var isEnabled: Bool { UserDefaults.standard.bool(forKey: "WhaleBillingFixture") }
  public static let products: [BillingProduct] = [
    BillingProduct( id: "dev.dsh.Whale.plus.monthly", tier: .plus, displayName: "Whale Plus", displayPrice: "$2.99",
    summary: "Multiple paired hosts, cloud backup of history and settings, and push.", trialDays: 7 ), BillingProduct(
    id: "dev.dsh.Whale.pro.monthly", tier: .pro, displayName: "Whale Pro", displayPrice: "$9.99",
    summary: "Everything in Plus, priority support and multiple seats under one account." ),
  ]
  public static func fallback(armed: Bool = isEnabled) -> [BillingProduct] { armed ? products : [] }
}
#endif
