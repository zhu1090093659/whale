import Foundation

public struct AgentPreset: Sendable, Equatable, Identifiable {
  public let id: String
  public let isDefault: Bool
  public let name: String?
  public let description: String?
  public let broken: String?
  public init(
    id: String,
    isDefault: Bool = false,
    name: String? = nil,
    description: String? = nil,
    broken: String? = nil
  ) { self.id = id; self.isDefault = isDefault; self.name = name; self.description = description; self.broken = broken }
  public var title: String {
    guard let name = name?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty else { return id }
    return name
  }
  public var isUsable: Bool { broken == nil }
  public static func parse(_ value: JSONValue) -> AgentPreset? {
    guard let object = value.objectValue else { return nil }
    guard let id = object["id"]?.stringValue, !id.isEmpty else { return nil }
    let broken = object["broken"]?.stringValue
    return AgentPreset(
      id: id, isDefault: object["isDefault"]?.boolValue ?? false, name: object["name"]?.stringValue,
      description: object["description"]?.stringValue, broken: (broken?.isEmpty ?? true) ? nil : broken
    )
  }
}

public struct AgentPresetRoster: Sendable, Equatable {
  public let presets: [AgentPreset]
  public init(presets: [AgentPreset]) { self.presets = presets }
  public var isEmpty: Bool { presets.isEmpty }
  public func preset(id: String) -> AgentPreset? {
    presets.first { $0.id == id }
  }
  public func selection(cardDefaultMode: String?) -> String? {
    if let preset = presets.first(where: { $0.isDefault && $0.isUsable }) { return preset.id }
    guard let mode = cardDefaultMode?.trimmingCharacters(in: .whitespacesAndNewlines),
          !mode.isEmpty
    else { return nil }
    guard let preset = preset(id: mode), preset.isUsable else { return nil }
    return mode
  }
  public static func parse(_ payload: JSONValue) -> AgentPresetRoster? {
    guard let object = payload.objectValue, let rows = object["presets"]?.arrayValue else { return nil }
    return AgentPresetRoster(presets: rows.compactMap(AgentPreset.parse))
  }
}
