import AppIntents
import Foundation
import RemoteKit

/// The stop button's action: one request file, written from this extension and read by the app.
struct InterruptSessionIntent: LiveActivityIntent {
  static let title: LocalizedStringResource = "Interrupt"

  static let isDiscoverable = false

  static var supportedModes: IntentModes { .foreground(.immediate) }

  @Parameter(title: "Session")
  var sessionID: String

  init() {}

  init(sessionID: String) {
    self.sessionID = sessionID
  }

  func perform() async throws -> some IntentResult {
    try LiveInterruptStore().write(sessionID: sessionID)
    return .result()
  }
}
