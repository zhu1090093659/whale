import Iconoir
import SwiftUI
struct DSGlyph: View {
  let icon: Iconoir
  let size: CGFloat
  init(_ icon: Iconoir, size: CGFloat = 16) {
    self.icon = icon
    self.size = size
  }
  var body: some View {
    icon.asImage
      .resizable().scaledToFit().frame(width: size, height: size)
  }
}
