import AppIntents
import Foundation
import RemoteKit
import UIKit
enum IntentText {
  static func dialog(_ sentence: String) -> IntentDialog { IntentDialog(LocalizedStringResource(stringLiteral: sentence)) }
}
struct IntentFailureReport: LocalizedError, CustomLocalizedStringResourceConvertible {
  let sentence: String
  var errorDescription: String? { sentence }
  var localizedStringResource: LocalizedStringResource { LocalizedStringResource(stringLiteral: sentence) }
}
extension ShortcutFailure {
  var report: IntentFailureReport { IntentFailureReport(sentence: sentence) }
}
func intentFailure(_ error: any Error) -> IntentFailureReport {
  if let failure = error as? ShortcutFailure { return failure.report }
  return IntentFailureReport(sentence: error.localizedDescription)
}
enum WhaleQuickAction: String, CaseIterable, Sendable {
  case newSession = "dev.dsh.Whale.quick.new"
  case runningSession = "dev.dsh.Whale.quick.running"
  case waitingQuestion = "dev.dsh.Whale.quick.question"
  static func action(for type: String) -> WhaleQuickAction? { WhaleQuickAction(rawValue: type) }
  @MainActor
  func link() -> URL? {
    switch self {
    case .newSession:
      var components = URLComponents()
      components.scheme = DeepLink.scheme
      components.host = "new"
      return components.url
    case .runningSession:
      guard let snapshot = try? SharedSnapshotStore().read() else { return Self.fallbackLink("no snapshot to read") }
      guard let session = ShortcutSnapshot.newestRunning(snapshot) else {
        return Self.fallbackLink("no running session in the snapshot")
      }
      return ShortcutLink.session(session.id) ?? Self.fallbackLink("the session id cannot be carried in a link")
    case .waitingQuestion:
      guard let snapshot = try? SharedSnapshotStore().read() else { return Self.fallbackLink("no snapshot to read") }
      guard let question = ShortcutSnapshot.firstQuestion(snapshot) else {
        return Self.fallbackLink("no waiting question in the snapshot")
      }
      return ShortcutLink.answer(session: question.sessionID, key: question.key)
        ?? Self.fallbackLink("the question key cannot be carried in a link")
    }
  }
  private static func fallbackLink(_ reason: String) -> URL? {
    log.write("QUICK", reason + "; falling back to the roster")
    return rootLink
  }
  static var rootLink: URL? {
    URL(string: "\(DeepLink.scheme)://") ?? URL(string: "\(DeepLink.scheme):")
  }
  private static let log = EventLog(fileStem: "dsh-remote-quick-actions")
}
@MainActor
enum WhaleQuickActionRouter {
  static func handle(_ shortcutItem: UIApplicationShortcutItem) async -> Bool {
    guard let action = WhaleQuickAction.action(for: shortcutItem.type) else { return false }
    return await perform(action)
  }
  static func perform(_ action: WhaleQuickAction) async -> Bool {
    guard let url = action.link() else { return false }
    return await UIApplication.shared.open(url)
  }
}
