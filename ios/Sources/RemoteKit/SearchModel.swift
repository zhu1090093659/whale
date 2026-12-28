import Foundation

public enum GlobalSearchArchived: String, Sendable, Equatable, CaseIterable {
  case exclude, include, only
}

public struct GlobalSearchHighlight: Sendable, Equatable {
  public let start, end: Int
  public init(start: Int, end: Int) { self.start = start; self.end = end }
}

public struct GlobalSearchResult: Sendable, Equatable, Identifiable {
  public let sessionID: String
  public let title: String?
  public let field: String
  public let snippet: String
  public let highlights: [GlobalSearchHighlight]
  public init(
    sessionID: String, title: String? = nil, field: String, snippet: String,
    highlights: [GlobalSearchHighlight] = []
  ) {
    self.sessionID = sessionID; self.title = title; self.field = field
    self.snippet = snippet; self.highlights = highlights
  }
  public var id: String { "\(sessionID)|\(field)|\(highlights.first?.start ?? 0)|\(snippet)" }
  public static func parse(_ row: JSONValue) -> GlobalSearchResult? {
    guard let sessionID = row.nonEmpty("sessionId") else { return nil }
    let highlights = row.array("highlights").compactMap { span -> GlobalSearchHighlight? in
      guard let start = span.int("start"), let end = span.int("end"), start >= 0, end >= start else { return nil }
      return GlobalSearchHighlight(start: start, end: end)
    }
    return GlobalSearchResult(
      sessionID: sessionID, title: row.nonEmpty("title"), field: row.string("field") ?? "title",
      snippet: row.string("snippet") ?? "", highlights: highlights)
  }
}

public struct GlobalSearchPage: Sendable, Equatable {
  public let items: [GlobalSearchResult]
  public let hasMore: Bool
  public let available: Bool
  public let complete: Bool
  public let nextCursor: String?
  public init(
    items: [GlobalSearchResult], hasMore: Bool, available: Bool, complete: Bool, nextCursor: String?
  ) {
    self.items = items; self.hasMore = hasMore; self.available = available
    self.complete = complete; self.nextCursor = nextCursor
  }
  public static func parse(_ payload: JSONValue) -> GlobalSearchPage? {
    guard payload["items"]?.arrayValue != nil else { return nil }
    let items = payload.array("items").compactMap(GlobalSearchResult.parse)
    let cursor = payload.nonEmpty("nextCursor")
    let hostHasMore = payload.bool("hasMore") ?? false
    return GlobalSearchPage(
      items: items, hasMore: cursor != nil && hostHasMore,
      available: payload.bool("available") ?? false, complete: payload.bool("complete") ?? false,
      nextCursor: cursor)
  }
}

public enum GlobalSearchRequest {
  public static let defaultLimit = 50
  public static let maxLimit = 200
  public static let maxQueryCharacters = 512

  public static func payload(
    query: String, archived: GlobalSearchArchived? = nil, expanded: Bool? = nil,
    limit: Int = defaultLimit, cursor: String? = nil
  ) -> JSONValue? {
    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, trimmed.count <= maxQueryCharacters else { return nil }
    var obj: [String: JSONValue] = [
      "query": .string(trimmed), "limit": .int(min(max(1, limit), maxLimit)),
    ]
    if let archived { obj["archived"] = .string(archived.rawValue) }
    if let expanded { obj["expanded"] = .bool(expanded) }
    if let cursor, !cursor.isEmpty { obj["cursor"] = .string(cursor) }
    return .object(obj)
  }
}
