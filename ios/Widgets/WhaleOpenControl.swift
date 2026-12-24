import AppIntents
import Foundation
import RemoteKit
import SwiftUI
import WidgetKit

/// The Control Center cell: one tap gets a person into Whale — into the session that was running
struct WhaleOpenControl: ControlWidget {
  static let kind = "WhaleOpen"

  var body: some ControlWidgetConfiguration {
    AppIntentControlConfiguration(kind: Self.kind, provider: WhaleOpenProvider()) { url in
      ControlWidgetButton(action: OpenURLIntent(url)) {
        Label {
          Text("Open")
        } icon: {
          WhaleMark(points: 16)
        }
      }
    }
    .displayName("Open Whale")
    .description("Opens the session that was running when Whale last wrote its snapshot, or Whale itself.")
  }
}

/// The configuration a control is built from: no parameters, and nothing to perform.
struct WhaleOpenConfiguration: ControlConfigurationIntent {
  static let title: LocalizedStringResource = "Open Whale"
}

/// Decides which link the cell carries, from the same file the two cards read.
struct WhaleOpenProvider: AppIntentControlValueProvider {
  func previewValue(configuration: WhaleOpenConfiguration) -> URL {
    WhaleAppLink.url
  }

  func currentValue(configuration: WhaleOpenConfiguration) async throws -> URL {
    guard let snapshot = WidgetSnapshotReader.read().snapshot,
          let running = ShortcutSnapshot.newestRunning(snapshot),
          let link = ShortcutLink.session(running.id)
    else { return WhaleAppLink.url }
    return link
  }
}

/// The one URL that means "open Whale and nothing else".
enum WhaleAppLink {
  static let url: URL = URL(string: "\(DeepLink.scheme)://")
    ?? URL(string: "\(DeepLink.scheme):")
    ?? URL(fileURLWithPath: "/")
}
