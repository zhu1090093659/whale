import Foundation

public struct JobNotice: Sendable, Equatable, Codable {
  public static let sourceKind = "tool-jobs"
  public let id: String
  public let kind: String
  public let label: String
  public let status: JobStatus?
  public let detail: String?
  public init(
    id: String,
    kind: String = "",
    label: String = "",
    status: JobStatus? = nil,
    detail: String? = nil
  ) { self.id = id; self.kind = kind; self.label = label; self.status = status; self.detail = detail }
  public var subject: String { label.isEmpty ? id : label }
  public var isTruncated: Bool { label.isEmpty && status == nil }
}

// MARK: - The harness's sentence
extension JobNotice {
  public static func matching(sourceKind: String?, text: String) -> JobNotice? {
    guard sourceKind == JobNotice.sourceKind else { return nil }
    return parse(text)
  }
  private static let prefix = "background job "
  private static let statusMark = "[status: "
  private static let instruction = "Read its output with job_output."
  private static let truncationMark = "[notice truncated]"
  private static let truncatedInstruction = "Done; job_output."
  private static let finishedMark = " finished"
  public static func parse(_ text: String) -> JobNotice? {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard trimmed.hasPrefix(prefix) else { return nil }
    var rest = Substring(trimmed.dropFirst(prefix.count))
    guard let idEnd = rest.firstIndex(where: { $0 == " " || $0.isNewline }) else { return nil }
    let id = String(rest[rest.startIndex..<idEnd])
    guard !id.isEmpty else { return nil }
    rest = rest[idEnd...].drop(while: \.isWhitespace)
    if rest.hasPrefix(truncationMark) {
      guard rest.hasSuffix(truncatedInstruction) else { return nil }
      return JobNotice(id: id)
    }
    var core = (rest.hasSuffix(instruction) ? String(rest.dropLast(instruction.count)) : String(rest))
      .trimmingCharacters(in: .whitespacesAndNewlines)
    if core.hasSuffix(".") { core.removeLast() }
    guard core.hasSuffix("]"),
          let mark = core.range(of: statusMark, options: .backwards)
    else { return nil }
    let state = core[mark.upperBound...].dropLast()
    var summary = Substring(core[core.startIndex..<mark.lowerBound])
    while summary.last?.isWhitespace == true { summary = summary.dropLast() }
    guard summary.hasSuffix(finishedMark) else { return nil }
    summary = summary.dropLast(finishedMark.count)
    while summary.last == " " { summary = summary.dropLast() }
    guard summary.hasPrefix("("), summary.hasSuffix(")") else { return nil }
    let (kind, label) = parts(of: summary.dropFirst().dropLast(), separatedBy: ": ")
    let (word, detail) = parts(of: state, separatedBy: ", ")
    guard !word.isEmpty else { return nil }
    return JobNotice(id: id, kind: kind, label: label, status: JobStatus(word), detail: detail.isEmpty ? nil : detail)
  }
  private static func parts(
    of group: Substring,
    separatedBy separator: String
  ) -> (first: String, second: String) {
    let trimmed = group.trimmingCharacters(in: .whitespacesAndNewlines)
    guard let split = trimmed.range(of: separator) else { return (trimmed, "") }
    let first = String(trimmed[trimmed.startIndex..<split.lowerBound])
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let second = String(trimmed[split.upperBound...])
      .trimmingCharacters(in: .whitespacesAndNewlines)
    return (first, second)
  }
}
