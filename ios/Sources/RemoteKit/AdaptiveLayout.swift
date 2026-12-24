import CoreGraphics

public enum WidthClass: Sendable {
  case compact, regular, wide
  public static func classify(width: CGFloat) -> WidthClass {
    if width < 600 { return .compact }
    if width < 900 { return .regular }
    return .wide
  }
}

public enum AdaptiveLayout {
  public static func readableMeasure(for widthClass: WidthClass) -> CGFloat { widthClass == .compact ? .infinity : 640 }
  public static func contentColumn(for widthClass: WidthClass) -> CGFloat {
    switch widthClass {
    case .compact: return .infinity
    case .regular: return 700
    case .wide: return 760
    }
  }
  public static func boardColumnWidth(for widthClass: WidthClass) -> CGFloat { widthClass == .compact ? .infinity : 288 }
  public static func boardLaneCount(available: CGFloat, for widthClass: WidthClass, gap: CGFloat) -> Int {
    let ideal = boardColumnWidth(for: widthClass)
    guard ideal.isFinite, ideal > 0, available.isFinite, available > 0, gap.isFinite, gap >= 0 else { return 1 }
    let raw = ((available + gap) / (ideal + gap)).rounded()
    guard raw.isFinite, raw < CGFloat(Int.max) else { return 1 }
    return max(1, Int(raw))
  }
  public static func boardLaneWidth(available: CGFloat, for widthClass: WidthClass, gap: CGFloat) -> CGFloat {
    guard available.isFinite, available > 0 else { return available }
    let count = boardLaneCount(available: available, for: widthClass, gap: gap)
    guard count > 1, gap.isFinite, gap >= 0 else { return available }
    let width = (available - gap * CGFloat(count - 1)) / CGFloat(count)
    return width.isFinite && width > 0 ? width : available
  }
  public static func controlTrack(for widthClass: WidthClass) -> CGFloat { 96 }
  public static func bubbleMaxWidth(for widthClass: WidthClass) -> CGFloat { widthClass == .compact ? 300 : 420 }
  public static func commandPanelHeight(for widthClass: WidthClass) -> CGFloat { widthClass == .compact ? 250 : 300 }
  public static func liveThoughtHeight(for widthClass: WidthClass) -> CGFloat { widthClass == .compact ? 160 : 120 }
  public static func draftProbeWidth(for widthClass: WidthClass) -> CGFloat {
    widthClass == .compact ? 160 : contentColumn(for: widthClass)
  }
}
