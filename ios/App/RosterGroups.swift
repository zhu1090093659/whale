import RemoteKit
import SwiftUI
struct RosterFoldState: Equatable {
  static let defaultsKey = "WhaleRosterOpenGroups"
  private struct Stored: Codable, Equatable {
    var sections: [String: [String]] = [:]
    var rows: [String: [String]] = [:]
  }
  private var stored: Stored
  init() {
    if
      let text = UserDefaults.standard.string(forKey: Self.defaultsKey),
      let data = text.data(using: .utf8),
      let decoded = try? JSONDecoder().decode(Stored.self, from: data)
    {
      stored = decoded
    } else { stored = Stored() }
    #if DEBUG
      if let seeded = UserDefaults.standard.string(forKey: "WhaleFoldSection"),
         !seeded.isEmpty
      {
        stored.sections["workspace"] = [seeded]
        stored.sections["workspaceTree"] = [seeded]
      }
    #endif
  }
  func isSectionOpen(_ id: String, grouping: RosterGrouping) -> Bool {
    stored.sections[grouping.rawValue]?.contains(id) ?? false
  }
  mutating func toggleSection(_ id: String, grouping: RosterGrouping) {
    var open = Set(stored.sections[grouping.rawValue] ?? [])
    if open.contains(id) {
      open.remove(id)
    } else { open.insert(id) }
    stored.sections[grouping.rawValue] = open.sorted()
    save()
  }
  func isRowOpen(_ id: String, grouping: RosterGrouping) -> Bool { stored.rows[grouping.rawValue]?.contains(id) ?? false }
  mutating func toggleRow(_ id: String, grouping: RosterGrouping) {
    var open = Set(stored.rows[grouping.rawValue] ?? [])
    if open.contains(id) {
      open.remove(id)
    } else { open.insert(id) }
    stored.rows[grouping.rawValue] = open.sorted()
    save()
  }
  private func save() {
    guard
      let data = try? JSONEncoder().encode(stored),
      let text = String(data: data, encoding: .utf8) else { return }
    UserDefaults.standard.set(text, forKey: Self.defaultsKey)
  }
}
struct RosterScope: Equatable {
  static let defaultsKey = "WhaleRosterScope"
  var grouping: RosterGrouping
  var ordering: RosterOrdering
  var filters: RosterFilters
  init(grouping: RosterGrouping = .single, ordering: RosterOrdering = .recent, filters: RosterFilters = RosterFilters(hideSubagent: true)) {
    self.grouping = grouping
    self.ordering = ordering
    self.filters = filters
  }
  static func stored() -> RosterScope {
    guard
      let text = UserDefaults.standard.string(forKey: defaultsKey),
      let data = text.data(using: .utf8),
      let record = try? JSONDecoder().decode(Stored.self, from: data) else { return RosterScope() }
    return RosterScope(
      grouping: record.grouping.flatMap(RosterGrouping.init(rawValue:)) ?? .single,
      ordering: record.ordering.flatMap(RosterOrdering.init(rawValue:)) ?? .recent,
      filters: RosterFilters(hideBlank: record.hideBlank ?? false, hideSubagent: record.hideSubagent ?? true)
    )
  }
  func save() {
    let record = Stored(
      grouping: grouping.rawValue,
      ordering: ordering.rawValue,
      hideBlank: filters.hideBlank,
      hideSubagent: filters.hideSubagent
    )
    guard
      let data = try? JSONEncoder().encode(record),
      let text = String(data: data, encoding: .utf8) else { return }
    UserDefaults.standard.set(text, forKey: Self.defaultsKey)
  }
  private struct Stored: Codable, Equatable {
    var grouping: String?
    var ordering: String?
    var hideBlank: Bool?
    var hideSubagent: Bool?
  }
}
extension RosterGrouping {
  static var debugOverride: RosterGrouping? {
    #if DEBUG
      switch UserDefaults.standard.string(forKey: "WhaleGrouping") ?? "" {
      case "workspace": return .workspace
      case "tree", "workspaceTree": return .workspaceTree
      default: return nil
      }
    #else
      return nil
    #endif
  }
}
struct RosterGroupHeader: View {
  let title: String
  let count: Int
  let isOpen: Bool
  let canToggle: Bool
  let identifier: String
  let toggle: () -> Void
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    Button(action: toggle) {
      ViewThatFits(in: .horizontal) {
        HStack(spacing: DS.Space.s) {
          name
          Spacer(minLength: DS.Space.s)
          countLabel
          chevron
        }
        VStack(alignment: .leading, spacing: DS.Space.xxs) {
          HStack(spacing: DS.Space.s) {
            name
            Spacer(minLength: DS.Space.s)
            chevron
          }
          countLabel
        }
      }
      .frame(minHeight: DS.Metric.tapTarget, alignment: .leading).contentShape(Rectangle())
    }
    .buttonStyle(.plain).disabled(!canToggle).textCase(nil).accessibilityElement(children: .ignore)
    .accessibilityLabel("\(title), \(countText)")
    .accessibilityValue(isOpen ? String(localized: "expanded") : String(localized: "collapsed"))
    .accessibilityHint(isOpen ? String(localized: "Collapses the group") : String(localized: "Expands the group"))
    .accessibilityAddTraits(.isButton).accessibilityIdentifier(identifier)
  }
  private var name: some View {
    Text(title).font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
      .truncationMode(.middle)
  }
  private var countLabel: some View {
    Text(countText).font(DS.Typography.l2.monospacedDigit()).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
  }
  private var chevron: some View {
    DSFoldChevron(isOpen: isOpen, tone: .tertiaryLabel)
      .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: isOpen).accessibilityHidden(true)
  }
  private var countText: String {
    count == 1
      ? String(localized: "\(count) session")
      : String(localized: "\(count) sessions")
  }
}
