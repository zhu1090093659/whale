import Foundation

public enum HostContextDisplay: String, CaseIterable, Sendable {
  case folded, summaryOnly, hidden
  public static let standard = HostContextDisplay.folded
  public init(stored: String?) { self = stored.flatMap(HostContextDisplay.init(rawValue:)) ?? Self.standard }
  public var word: String {
    switch self {
    case .folded: return "Folded"
    case .summaryOnly: return "Summary"
    case .hidden: return "Hidden"
    }
  }
  public var sentence: String {
    switch self {
    case .folded: return "One line per block, and tapping it opens the block in full"
    case .summaryOnly: return "One line of the block's own words; it does not open"
    case .hidden: return "No block is drawn on the session page"
    }
  }
  public var drawsSurface: Bool { self != .hidden }
  public var allowsBody: Bool { self == .folded }
  public var showsChevron: Bool { self == .folded }
  public func secondaryLine(for context: InjectedContext) -> String? {
    switch self {
    case .folded: return context.summary
    case .summaryOnly:
      let line = context.previewLine
      return line.isEmpty ? nil : line
    case .hidden: return nil
    }
  }
}

extension InjectedContext {
  public var previewLine: String {
    for raw in body.split(separator: "\n", omittingEmptySubsequences: false) {
      let collapsed = raw.split(whereSeparator: \.isWhitespace).joined(separator: " ")
      if !collapsed.isEmpty { return collapsed }
    }
    return ""
  }
}
