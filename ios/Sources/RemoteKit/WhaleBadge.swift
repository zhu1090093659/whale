import CoreGraphics
import SwiftUI

public enum WhaleBadge {
  public static let assetName = "WhaleBadge"
  public static let faceCropInSource = CGRect(
    x: 0.273438, y: 0.3125, width: 0.429688, height: 0.429688)
}

public struct WhaleBadgeIcon: View {
  public let points: CGFloat
  public init(points: CGFloat) { self.points = points }
  public var body: some View {
    Image(WhaleBadge.assetName)
      .resizable()
      .scaledToFill()
      .frame(width: points, height: points)
      .clipShape(.circle)
      .accessibilityHidden(true)
  }
}
