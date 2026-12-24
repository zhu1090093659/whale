import Foundation

public enum HostQuota {
  public static func limit(for tier: Entitlement.Tier) -> Int? {
    switch tier {
    case .free: return 1
    case .plus, .pro: return nil
    }
  }
  public static func canAdd(hostCount: Int, tier: Entitlement.Tier) -> Bool {
    guard let limit = limit(for: tier) else { return true }
    return hostCount < limit
  }
}
