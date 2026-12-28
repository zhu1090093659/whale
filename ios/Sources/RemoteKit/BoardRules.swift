import Foundation

public enum BoardRules {
  public static let permissionLadder = ["read-only", "workspace-write", "danger-full-access"]
  public struct PermissionChoice: Sendable, Equatable, Identifiable {
    public let id: String
    public let name: String
    public let isSelectable: Bool
    public let reason: String?
    public init(id: String, name: String, isSelectable: Bool, reason: String? = nil) {
      self.id = id; self.name = name; self.isSelectable = isSelectable; self.reason = reason
    }
  }
  public static func permissionRank(_ id: String) -> Int? { permissionLadder.firstIndex(of: id) }
  public static func permissionReason(_ id: String, sessionDefault: String?) -> String? {
    guard let rank = permissionRank(id) else { return nil }
    guard let sessionDefault, let cap = permissionRank(sessionDefault) else { return nil }
    guard rank > cap else { return nil }
    return "\(id) is above this board's session default (\(sessionDefault)); the board UI has to confirm that binding, and this phone cannot."
  }
  public static func isPermissionSelectable(_ id: String, sessionDefault: String?) -> Bool {
    permissionReason(id, sessionDefault: sessionDefault) == nil
  }
  public static func permissionChoices(sessionDefault: String?) -> [PermissionChoice] {
    permissionLadder.map { id in
      let reason = permissionReason(id, sessionDefault: sessionDefault)
      return PermissionChoice(id: id, name: name(ofPermission: id), isSelectable: reason == nil, reason: reason)
    }
  }
  public static func name(ofPermission id: String) -> String {
    switch id {
    case "read-only": "Read only"
    case "workspace-write": "Workspace write"
    case "danger-full-access": "Full access"
    default: id
    }
  }
  public struct ModelOption: Sendable, Equatable, Identifiable {
    public let provider: String
    public let providerName: String
    public let model: String
    public let name: String
    public let efforts: [EffortOption]
    public let defaultEffort: String?
    public init(
      provider: String,
      providerName: String,
      model: String,
      name: String,
      efforts: [EffortOption] = [],
      defaultEffort: String? = nil
    ) {
      self.provider = provider; self.providerName = providerName; self.model = model; self.name = name
      self.efforts = efforts; self.defaultEffort = defaultEffort
    }
    public var id: String { "\(provider)/\(model)" }
    public var route: BoardModelRoute { BoardModelRoute(provider: provider, model: model) }
  }
  public struct EffortOption: Sendable, Equatable, Identifiable {
    public let id: String
    public let name: String
    public init(id: String, name: String) { self.id = id; self.name = name }
  }
  public static func modelOptions(_ catalog: BoardModelCatalog?) -> [ModelOption] {
    guard let catalog else { return [] }
    return catalog.groups.flatMap { group in
      group.models.map { choice in
        ModelOption(
          provider: group.id, providerName: group.name, model: choice.id, name: choice.name,
          efforts: efforts(choice.reasoning?.efforts ?? []), defaultEffort: choice.reasoning?.defaultEffort
        )
      }
    }
  }
  public static func effortOptions(
    _ catalog: BoardModelCatalog?,
    provider: String,
    model: String
  ) -> [EffortOption] { efforts(catalog?.efforts(provider: provider, model: model) ?? []) }
  public static func supportsEffort(
    _ effort: String?,
    provider: String,
    model: String,
    catalog: BoardModelCatalog?
  ) -> Bool {
    guard let effort, !effort.isEmpty else { return false }
    return effortOptions(catalog, provider: provider, model: model).contains { $0.id == effort }
  }
  // Model selection only sends model; omitting reasoningEffort preserves the effort pin on the host.
  public static func modelPatch(provider: String, model: String) -> BoardTaskPatch {
    BoardTaskPatch(model: "\(provider)/\(model)")
  }
  private static func efforts(_ list: [ReasoningEffort]) -> [EffortOption] {
    list.map { EffortOption(id: $0.id, name: $0.name) }
  }
  public enum EmptyReason: Sendable, Equatable {
    case unavailable, notConnected, notPaired, reading, hiddenSubtasks, noCards, emptySlice
  }
  public static func emptyReason(
    unavailable: Bool,
    canReach: Bool,
    linkLive: Bool,
    hasSnapshot: Bool,
    hiddenSubtasks: Int,
    totalCards: Int
  ) -> EmptyReason {
    if unavailable { return .unavailable }
    if !hasSnapshot {
      if canReach { return .reading }
      return linkLive ? .notPaired : .notConnected
    }
    if hiddenSubtasks > 0 { return .hiddenSubtasks }
    if totalCards == 0 { return .noCards }
    return .emptySlice
  }
}

public typealias BoardPermissionChoice = BoardRules.PermissionChoice
public typealias BoardModelOption = BoardRules.ModelOption
public typealias BoardEffortOption = BoardRules.EffortOption
