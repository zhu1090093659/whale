import AppIntents
import Foundation
import RemoteKit
struct QuestionEntity: AppEntity {
  static var typeDisplayRepresentation: TypeDisplayRepresentation { TypeDisplayRepresentation(name: "待答提问") }
  static var defaultQuery: QuestionEntityQuery { QuestionEntityQuery() }
  let id: String
  let title: String
  let sessionName: String?
  init(question: ShortcutQuestion) {
    self.id = question.id
    self.title = question.title
    self.sessionName = question.sessionName
  }
  var displayRepresentation: DisplayRepresentation {
    DisplayRepresentation(
      title: LocalizedStringResource(stringLiteral: title),
      subtitle: sessionName.map { LocalizedStringResource(stringLiteral: $0) })
  }
}
struct QuestionEntityQuery: EntityQuery {
  func entities(for identifiers: [String]) async throws -> [QuestionEntity] {
    let wanted = Set(identifiers)
    return try await IntentRuntime.shared.questions()
      .map(QuestionEntity.init(question:))
      .filter { wanted.contains($0.id) }
  }
  func suggestedEntities() async throws -> [QuestionEntity] {
    try await IntentRuntime.shared.questions().map(QuestionEntity.init(question:))
  }
}
