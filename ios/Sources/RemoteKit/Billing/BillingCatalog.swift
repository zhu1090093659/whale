import Foundation

extension Entitlement.Tier {
  public var productID: String? {
    switch self {
    case .free: return nil
    case .plus: return "dev.dsh.Whale.plus.monthly"
    case .pro: return "dev.dsh.Whale.pro.monthly"
    }
  }
  public init?(productID: String) {
    switch productID {
    case "dev.dsh.Whale.plus.monthly": self = .plus
    case "dev.dsh.Whale.pro.monthly": self = .pro
    default: return nil
    }
  }
  public static var sellable: [Entitlement.Tier] { [.plus, .pro] }
}

public enum BillingCatalog {
  public static var productIDs: [String] { Entitlement.Tier.sellable.compactMap(\.productID) }
}

public struct BillingProduct: Sendable, Equatable, Identifiable {
  public let id: String
  public let tier: Entitlement.Tier
  public let displayName: String
  public let displayPrice: String
  public let summary: String
  public let trialDays: Int?
  public init(
    id: String,
    tier: Entitlement.Tier,
    displayName: String,
    displayPrice: String,
    summary: String,
    trialDays: Int? = nil
  ) {
    self.id = id; self.tier = tier; self.displayName = displayName; self.displayPrice = displayPrice
    self.summary = summary; self.trialDays = trialDays
  }
  public var priceLine: String { "\(displayPrice)/month" }
  public var trialLine: String? { trialDays.map { "\($0)-day free trial" } }
}
