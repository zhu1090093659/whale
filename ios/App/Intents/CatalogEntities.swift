import AppIntents
import Foundation
import RemoteKit
struct WorkspaceEntity: AppEntity {
  static var typeDisplayRepresentation: TypeDisplayRepresentation { TypeDisplayRepresentation(name: "工作区") }
  static var defaultQuery: WorkspaceEntityQuery { WorkspaceEntityQuery() }
  let id: String
  let title: String
  let path: String
  init(workspace: Workspace) {
    self.id = workspace.id
    self.title = workspace.title
    self.path = workspace.path
  }
  var displayRepresentation: DisplayRepresentation {
    DisplayRepresentation(
      title: LocalizedStringResource(stringLiteral: title),
      subtitle: LocalizedStringResource(stringLiteral: path))
  }
}
struct WorkspaceEntityQuery: EntityQuery {
  func entities(for identifiers: [String]) async throws -> [WorkspaceEntity] {
    let wanted = Set(identifiers)
    return try await IntentRuntime.shared.workspaces().filter { wanted.contains($0.id) }
  }
  func suggestedEntities() async throws -> [WorkspaceEntity] { try await IntentRuntime.shared.workspaces() }
}
struct AgentPresetEntity: AppEntity {
  static var typeDisplayRepresentation: TypeDisplayRepresentation { TypeDisplayRepresentation(name: "预设") }
  static var defaultQuery: AgentPresetEntityQuery { AgentPresetEntityQuery() }
  let id: String
  let name: String
  let detail: String?
  init(preset: AgentPreset) {
    self.id = preset.id
    self.name = preset.title
    self.detail = preset.description
  }
  var displayRepresentation: DisplayRepresentation {
    DisplayRepresentation(
      title: LocalizedStringResource(stringLiteral: name),
      subtitle: detail.map { LocalizedStringResource(stringLiteral: $0) })
  }
}
struct AgentPresetEntityQuery: EntityQuery {
  func entities(for identifiers: [String]) async throws -> [AgentPresetEntity] {
    let wanted = Set(identifiers)
    return try await IntentRuntime.shared.presets().filter { wanted.contains($0.id) }
  }
  func suggestedEntities() async throws -> [AgentPresetEntity] { try await IntentRuntime.shared.presets() }
}
