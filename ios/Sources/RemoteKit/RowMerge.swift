import Foundation

public struct RowMergeResult<Row> {
  public let rows: [Row]
  public let changed: Set<String>
  public let added: Set<String>
  public let dropped: Set<String>
  public init(rows: [Row], changed: Set<String>, added: Set<String>, dropped: Set<String>) {
    self.rows = rows; self.changed = changed; self.added = added; self.dropped = dropped
  }
  public var isUnchanged: Bool { changed.isEmpty && added.isEmpty && dropped.isEmpty }
}

public enum RowMerge {
  public static func merge<Row: Identifiable & Equatable>(
    cached: [Row],
    incoming: [Row]
  ) -> RowMergeResult<Row> where Row.ID == String {
    var previous: [String: Row] = [:]
    for row in cached where previous[row.id] == nil { previous[row.id] = row }
    var rows: [Row] = []
    rows.reserveCapacity(incoming.count)
    var changed: Set<String> = []
    var added: Set<String> = []
    var seen: Set<String> = []
    for row in incoming {
      seen.insert(row.id)
      guard let old = previous[row.id] else {
        rows.append(row)
        added.insert(row.id)
        continue
      }
      if old == row {
        rows.append(old)
      } else { rows.append(row); changed.insert(row.id) }
    }
    return RowMergeResult(rows: rows, changed: changed, added: added, dropped: Set(previous.keys).subtracting(seen))
  }
  public struct DeltaResult<Row> {
    public let rows: [Row]
    public let changed: Set<String>
    public let added: Set<String>
    public let removed: Set<String>
    public let unknown: [String]
    public init(
      rows: [Row],
      changed: Set<String> = [],
      added: Set<String> = [],
      removed: Set<String> = [],
      unknown: [String] = []
    ) { self.rows = rows; self.changed = changed; self.added = added; self.removed = removed; self.unknown = unknown }
  }
  public static func applyDelta<Row: Identifiable & Equatable>(
    cached: [Row],
    changed: [Row],
    removed: [String]
  ) -> DeltaResult<Row> where Row.ID == String {
    var index: [String: Int] = [:]
    for (offset, row) in cached.enumerated() where index[row.id] == nil { index[row.id] = offset }
    let removedSet = Set(removed)
    var replacements: [String: Row] = [:]
    var arrivals: [Row] = []
    var seenArrivals: Set<String> = []
    var unknown: [String] = []
    var seenUnknown: Set<String> = []
    for row in changed {
      // CE-17 / RK-11: removed uniformly wins over changed ∩ removed (matching WireRows.fold).
      guard !removedSet.contains(row.id) else {
        if index[row.id] == nil && seenUnknown.insert(row.id).inserted { unknown.append(row.id) }
        continue
      }
      guard index[row.id] != nil else {
        if seenArrivals.insert(row.id).inserted { arrivals.append(row) }
        if seenUnknown.insert(row.id).inserted { unknown.append(row.id) }
        continue
      }
      if replacements[row.id] == nil { replacements[row.id] = row }
    }
    for id in removed where index[id] == nil && seenUnknown.insert(id).inserted { unknown.append(id) }
    var rows: [Row] = []
    rows.reserveCapacity(cached.count + arrivals.count)
    var moved: Set<String> = []
    var gone: Set<String> = []
    var seen: Set<String> = []
    for row in cached {
      guard seen.insert(row.id).inserted else { continue }
      if removedSet.contains(row.id) {
        gone.insert(row.id)
        continue
      }
      guard let replacement = replacements[row.id] else { rows.append(row); continue }
      if replacement == row {
        rows.append(row)
      } else { rows.append(replacement); moved.insert(row.id) }
    }
    for row in arrivals {
      rows.append(row)
      moved.insert(row.id)
    }
    return DeltaResult(rows: rows, changed: moved, added: Set(arrivals.map(\.id)), removed: gone, unknown: unknown)
  }
}
