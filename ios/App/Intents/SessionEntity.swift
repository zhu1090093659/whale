import AppIntents
import CoreSpotlight
import Foundation
import RemoteKit
struct SessionEntity: AppEntity, IndexedEntity {
  static var typeDisplayRepresentation: TypeDisplayRepresentation { TypeDisplayRepresentation(name: "会话") }
  static var defaultQuery: SessionEntityQuery { SessionEntityQuery() }
  let id: String
  let name: String
  let workspaceShort: String?
  let running: Bool
  let updatedAt: Double
  var displayRepresentation: DisplayRepresentation {
    DisplayRepresentation(title: LocalizedStringResource(stringLiteral: name), subtitle: subtitle)
  }
  private var subtitle: LocalizedStringResource? {
    let workspace = workspaceShort ?? ""
    if running { return LocalizedStringResource(stringLiteral: workspace.isEmpty ? "正在跑" : workspace + " · 正在跑") }
    return workspace.isEmpty ? nil : LocalizedStringResource(stringLiteral: workspace)
  }
  var attributeSet: CSSearchableItemAttributeSet {
    let set = defaultAttributeSet
    set.title = name
    set.keywords = ["Whale", "会话", name] + (workspaceShort.map { [$0] } ?? [])
    return set
  }
}
struct SessionEntityQuery: EntityQuery {
  func entities(for identifiers: [String]) async throws -> [SessionEntity] {
    let wanted = Set(identifiers)
    let all = try await IntentRuntime.shared.sessions()
    return all.filter { wanted.contains($0.id) }
  }
  func suggestedEntities() async throws -> [SessionEntity] { try await IntentRuntime.shared.sessions() }
}
