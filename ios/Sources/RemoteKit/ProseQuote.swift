import Foundation

public struct ProseQuote: Sendable, Equatable, Hashable, Identifiable {
  public let id: UUID
  public let seq: Int?
  public let text: String
  public init(seq: Int?, text: String, id: UUID = UUID()) { self.id = id; self.seq = seq; self.text = text }
}

public enum ProseQuoteComposition {
  private static let marker = "> "
  private static func block(for quote: ProseQuote) -> String {
    lines(of: quote.text)
      .map { line in
        let content = line.drop(while: { $0.isWhitespace })
        return content.isEmpty ? ">" : marker + String(content)
      }
      .joined(separator: "\n")
  }
  public static func prompt(_ quotes: [ProseQuote], question: String = "") -> String? {
    var blocks = quotes.map { block(for: $0) }.filter { !$0.isEmpty }
    let asked = question.trimmingCharacters(in: .whitespacesAndNewlines)
    if !asked.isEmpty { blocks.append(asked) }
    guard !blocks.isEmpty else { return nil }
    return blocks.joined(separator: "\n\n")
  }
  private static func lines(of text: String) -> [String] {
    guard !text.isEmpty else { return [] }
    let normalized = text
      .replacingOccurrences(of: "\r\n", with: "\n")
      .replacingOccurrences(of: "\r", with: "\n")
    var lines = normalized.split(separator: "\n", omittingEmptySubsequences: false).map(String.init)
    if lines.count > 1, lines.last?.isEmpty == true { lines.removeLast() }
    return lines
  }
}

public enum ProseQuoteThreadOutcome: Sendable, Equatable {
  case started(TopicThread)
  case promptRefused(TopicThread, report: String)
  case notForked(SessionForkRefusal)
  case nothingToSend
  public var thread: TopicThread? {
    switch self {
    case .started(let thread), .promptRefused(let thread, _): return thread
    case .notForked, .nothingToSend: return nil
    }
  }
  public var report: String? {
    switch self {
    case .started: return nil
    case .promptRefused(_, let report): return report
    case .notForked(let refusal): return refusal.sentence
    case .nothingToSend: return nil
    }
  }
}
