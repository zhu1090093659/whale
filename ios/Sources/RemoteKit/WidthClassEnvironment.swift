import SwiftUI

public struct WidthClassKey: EnvironmentKey {
  public static let defaultValue: WidthClass = .compact
}

public extension EnvironmentValues {
  var widthClass: WidthClass {
    get { self[WidthClassKey.self] }
    set { self[WidthClassKey.self] = newValue }
  }
}

public extension View {
  func readsWidthClass() -> some View { modifier(WidthClassReader()) }
}

private struct WidthClassReader: ViewModifier {
  @State private var width: CGFloat = 0
  func body(content: Content) -> some View {
    content
      .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width = $0 }
      .environment(\.widthClass, WidthClass.classify(width: width))
  }
}
