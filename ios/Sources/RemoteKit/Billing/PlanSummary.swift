import Foundation

public enum PlanSummary {
  public static func title(
    trialDaysRemaining: Int?,
    entitlement: Entitlement?,
    error: String?
  ) -> String {
    if let days = trialDaysRemaining {
      if days == 0 { return "Your free trial has ended" }
      return "Free trial, \(days) \(days == 1 ? "day" : "days") left"
    }
    if let expiresAt = entitlement?.expiresAt {
      return "Renews \(expiresAt.formatted(date: .abbreviated, time: .omitted))"
    }
    if let entitlement, entitlement.isPaid { return "\(entitlement.tier.title), no renewal date" }
    if entitlement == nil, error != nil { return "Couldn't load your plan" }
    return "No active subscription"
  }
}
