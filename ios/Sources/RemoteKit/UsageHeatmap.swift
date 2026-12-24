import Foundation

public struct UsageHeatmap: Sendable, Equatable {
  public struct Cell: Sendable, Equatable, Identifiable {
    public let day: String
    public let total: Int
    public let row: Int
    public let column: Int
    public let level: Int
    public var id: String { day }
  }
  public let cells: [Cell]
  public let rows: Int
  public let columns: Int
  public let peak: Int
  public init(days: [UsageStats.Day]) {
    let columns = 7
    guard let first = days.first.flatMap({ row in UsageHeatmap.ordinal(of: row.day) }) else {
      self.cells = []
      self.rows = 0; self.columns = columns; self.peak = 0
      return
    }
    let peak = days.map({ row in row.buckets.total }).max() ?? 0
    let leading = UsageHeatmap.column(ofOrdinal: first)
    var cells: [Cell] = []
    var lastSlot = leading
    for day in days {
      guard let ordinal = UsageHeatmap.ordinal(of: day.day), ordinal >= first else { continue }
      let slot = leading + (ordinal - first)
      lastSlot = slot
      cells.append(
        Cell(
          day: day.day,
          total: day.buckets.total,
          row: slot / columns,
          column: slot % columns,
          level: UsageHeatmap.level(total: day.buckets.total, peak: peak)))
    }
    self.cells = cells; self.rows = cells.isEmpty ? 0 : lastSlot / columns + 1
    self.columns = columns; self.peak = peak
  }
  static func level(total: Int, peak: Int) -> Int {
    guard total > 0, peak > 0 else { return 0 }
    let share = Double(total) / Double(peak)
    if share > 0.75 { return 4 }
    if share > 0.5 { return 3 }
    if share > 0.25 { return 2 }
    return 1
  }
  private static func column(ofOrdinal ordinal: Int) -> Int {
    let weekday = ((ordinal % 7) + 7 + 4) % 7
    return (weekday + 6) % 7
  }
  static func ordinal(of day: String) -> Int? {
    let parts = day.split(separator: "-")
    guard parts.count == 3,
          let year = Int(parts[0]), let month = Int(parts[1]), let date = Int(parts[2]),
          (1...12).contains(month), (1...31).contains(date)
    else { return nil }
    let y = month <= 2 ? year - 1 : year
    let era = (y >= 0 ? y : y - 399) / 400
    let yearOfEra = y - era * 400
    let monthShift = month > 2 ? month - 3 : month + 9
    let dayOfYear = (153 * monthShift + 2) / 5 + date - 1
    let dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146097 + dayOfEra - 719468
  }
}
