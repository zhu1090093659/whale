import SwiftUI
import WidgetKit

/// The widget extension's entry point: the lock-screen accessories, the home-screen roster and
@main
struct WhaleWidgets: WidgetBundle {
  var body: some Widget {
    WhaleLockWidget()
    WhaleRosterWidget()
    SessionActivityWidget()
    WhaleOpenControl()
  }
}
