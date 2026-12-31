import Foundation

public enum HistoryExplanation {
  public static func text(for row: RemoteSession?, names: [String: String] = [:]) -> String {
    guard let row, row.isSubagent else { return "This session's history cannot be read from this phone yet." }
    guard let parent = row.parentID else {
      return "This is a subagent session; its history cannot be read from this phone yet."
    }
    let name = names[parent].flatMap { $0.isEmpty ? nil : $0 } ?? parent
    return "This is a subagent session. Its history is recorded in \(name) and cannot be read from this phone yet."
  }
}

public enum HistoryMethod: Sendable, Equatable, CaseIterable {
  case deep, legacy
  public var method: String {
    switch self {
    case .deep: ProtocolV1.Method.sessionHistoryDeep
    case .legacy: ProtocolV1.Method.sessionHistory
    }
  }
}

public protocol SessionReadTransport: Sendable {
  var viaRelay: Bool { get async }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue
}

public extension SessionReadTransport {
  var viaRelay: Bool { false }
}

extension BridgeClient: SessionReadTransport {
  public var viaRelay: Bool { routeDiagnostics().tier == .relay }
}

public enum EarlierHistory {
  public enum Entry: Equatable, Sendable {
    case nothingToLoad, loadEarlier, loading
  }
  public static let maximumAutomaticPages = 5
  public static func entry(canLoadOlder: Bool, isLoading: Bool) -> Entry {
    guard canLoadOlder else { return .nothingToLoad }
    return isLoading ? .loading : .loadEarlier
  }
  public static func shouldAutoLoad(
    canLoadOlder: Bool,
    isLoading: Bool,
    isScrollable: Bool,
    automaticPages: Int
  ) -> Bool {
    guard canLoadOlder, !isLoading, !isScrollable else { return false }
    return automaticPages < maximumAutomaticPages
  }
}

public enum SnapshotCursor {
  public enum Withheld: String, Equatable, Sendable {
    case overlappingLoad = "another load was still in flight"
    case hostDoesNotAnnounce = "the host does not announce an increment"
    case noBaselineHeld = "no baseline is held"
  }
  public enum Decision: Equatable, Sendable {
    case since(Int)
    case whole(Withheld)
  }
  public static func decide(
    overlappingLoad: Bool,
    hostAnnouncesIncrement: Bool,
    heldSeq: Int?
  ) -> Decision {
    if overlappingLoad { return .whole(.overlappingLoad) }
    guard hostAnnouncesIncrement else { return .whole(.hostDoesNotAnnounce) }
    guard let heldSeq else { return .whole(.noBaselineHeld) }
    return .since(heldSeq)
  }
}

public enum HistoryPagerStart {
  public enum Basis: String, Equatable, Sendable {
    case hostMore, deepCheck, legacyUnknown, legacyBudget, legacyEnded
  }
  public struct Start: Equatable, Sendable {
    public let hasMore: Bool
    public let basis: Basis
  }
  public static func initial(
    hostServesDeep: Bool,
    hostHasMore: Bool?,
    budgetLimited: Bool
  ) -> Start {
    if hostHasMore == true { return Start(hasMore: true, basis: .hostMore) }
    if hostServesDeep { return Start(hasMore: false, basis: .deepCheck) }
    if hostHasMore == nil { return Start(hasMore: true, basis: .legacyUnknown) }
    if budgetLimited { return Start(hasMore: true, basis: .legacyBudget) }
    return Start(hasMore: false, basis: .legacyEnded)
  }
}

public enum SessionHistory {
  public static let baselinePageBytes = 1536 * 1024
  public static let historyPageBytes = 2 * 1024 * 1024
  static let relayPageBytes = 256 * 1024
  static let checkBytes = 64 * 1024
  public static func request(
    sessionID: String,
    before: JSONValue?,
    maxBytes: Int = historyPageBytes
  ) -> JSONValue {
    var payload: [String: JSONValue] = ["sessionId": .string(sessionID), "includeWork": .bool(true), "maxBytes": .int(maxBytes)]
    if let before { payload["before"] = before }
    return .object(payload)
  }
  public static func snapshotRequest(
    sessionID: String,
    maxBytes: Int = baselinePageBytes,
    sinceSeq: Int? = nil
  ) -> JSONValue {
    var payload: [String: JSONValue] = ["sessionId": .string(sessionID), "includeWork": .bool(true), "maxBytes": .int(maxBytes)]
    if let sinceSeq { payload["sinceSeq"] = .int(sinceSeq) }
    return .object(payload)
  }
  public static func mode(inSnapshot payload: JSONValue) -> SnapshotMode {
    guard payload["mode"]?.stringValue == "since", payload["reset"]?.boolValue != true else { return .full }
    return .since
  }
  public static func lastSeq(inSnapshot payload: JSONValue) -> Int? { payload["lastSeq"]?.intValue }
  public static func incrementCannotContinue(
    sinceSeq: Int,
    inSnapshot payload: JSONValue
  ) -> Bool {
    guard mode(inSnapshot: payload) == .since else { return false }
    guard let answered = lastSeq(inSnapshot: payload) else { return true }
    return answered < sinceSeq
  }
  public static func wholeAnswerBeginsAfter(sinceSeq: Int, oldestRowSeq: Int?) -> Bool {
    guard let oldestRowSeq else { return false }
    return oldestRowSeq > sinceSeq + 1
  }
  public static func hasMore(inSnapshot payload: JSONValue) -> Bool? { payload["hasMore"]?.boolValue }
  public static let budgetLimitedRatio = 0.9
  public static func pageWasBudgetLimited(
    responseBytes: Int,
    maxBytes: Int,
    hostHasMore: Bool
  ) -> Bool {
    guard !hostHasMore else { return false }
    guard maxBytes > 0, responseBytes > 0 else { return false }
    return Double(responseBytes) >= Double(maxBytes) * budgetLimitedRatio
  }
  public enum SnapshotMode: Sendable, Equatable {
    case full, since
  }
  public struct Page: Sendable, Equatable {
    public var items: [TranscriptItem]
    public var nextBefore: JSONValue?
    public var hasMore: Bool
    public var unknownTypes: [String]
    public var threads: [SubagentThread] = []
  }
  public static func page(from payload: JSONValue) -> Page {
    let rendered = SnapshotRenderer.render(payload)
    let cursor = payload["nextBefore"]
    let hostHasMore = payload["hasMore"]?.boolValue ?? false
    let usable = hostHasMore && cursor != nil
    let historicalThreads = rendered.threads.threads.map { thread -> SubagentThread in
      var thread = thread
      if thread.state == .running { thread.state = .restored }
      return thread
    }
    return Page(
      items: rendered.items, nextBefore: usable ? cursor : nil, hasMore: usable,
      unknownTypes: rendered.unknownTypes, threads: historicalThreads
    )
  }
  public static func isUnsupported(_ error: any Error) -> Bool {
    guard let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code else { return false }
    switch code {
    case ProtocolV1.Code.unknownMethod, "invocation-unavailable", "gateway/invocation-unavailable": return true
    default: return false
    }
  }
  public static func isTransientBaselineRefusal(_ error: any Error) -> Bool {
    (error as? BridgeRequestFailure)?.bridgeFailure?.code == ProtocolV1.Code.snapshotTooLarge
  }
  public static func oldestCursor(inSnapshot payload: JSONValue) -> JSONValue? {
    if let sent = payload["nextBefore"] ?? payload["oldestBefore"], sent != .null { return sent }
    var oldest: Int?
    for turn in payload["turns"]?.arrayValue ?? [] {
      for entry in turn["entries"]?.arrayValue ?? [] {
        guard let seq = entry["seq"]?.intValue else { continue }
        oldest = min(oldest ?? seq, seq)
      }
    }
    return oldest.map { .int($0) }
  }
}

public enum CachedPrefix {
  public static func older(
    than baseline: [TranscriptItem],
    cached: [TranscriptItem]
  ) -> [TranscriptItem] {
    guard let oldestBaseline = baseline.compactMap(\.seq).min() else { return [] }
    var seen = Set<UUID>()
    return cached.filter { item in
      guard let seq = item.seq, seq < oldestBaseline else { return false }
      return seen.insert(item.id).inserted
    }
  }
  public struct Landing: Sendable, Equatable {
    public var rows: [TranscriptItem]
    public var prefix: [TranscriptItem]
    public var seq: Int
    public var keptOverEmptyBaseline: Bool
  }
  public static func landing(
    baseline: [TranscriptItem],
    baselineSeq: Int,
    cached: [TranscriptItem],
    localSeq: Int
  ) -> Landing {
    let prefix = older(than: baseline, cached: cached)
    guard baseline.isEmpty, !cached.isEmpty, localSeq > baselineSeq else {
      return Landing(rows: prefix + baseline, prefix: prefix, seq: baselineSeq, keptOverEmptyBaseline: false)
    }
    return Landing(rows: cached, prefix: prefix, seq: localSeq, keptOverEmptyBaseline: true)
  }
}

public struct HistoryPager: Sendable, Equatable {
  public private(set) var oldestCursor: JSONValue?
  public private(set) var hasMore: Bool
  public private(set) var method: HistoryMethod
  public private(set) var unsupported: Bool
  public private(set) var inFlight: Bool
  private var asked: Set<JSONValue>
  let needsCheck: Bool
  public init(oldestCursor: JSONValue?, hasMore: Bool, method: HistoryMethod = .legacy, checkDeep: Bool = false) {
    let canPage = oldestCursor != nil && oldestCursor != .int(0)
    self.oldestCursor = oldestCursor; self.hasMore = hasMore && canPage
    self.needsCheck = checkDeep && canPage
    self.method = method; self.unsupported = false; self.inFlight = false
    self.asked = []
  }
  public mutating func beginNextPage() -> JSONValue? {
    guard !unsupported, !inFlight, hasMore, let cursor = oldestCursor else { return nil }
    guard !asked.contains(cursor) else { hasMore = false; return nil }
    asked.insert(cursor)
    inFlight = true
    return cursor
  }
  public mutating func accept(_ page: SessionHistory.Page) -> [TranscriptItem] {
    inFlight = false
    if let next = page.nextBefore, next != oldestCursor {
      oldestCursor = next
    } else { hasMore = false }
    if !page.hasMore { hasMore = false }
    return page.items
  }
  public mutating func fail(unsupported: Bool = false) {
    inFlight = false
    if let oldestCursor { asked.remove(oldestCursor) }
    guard unsupported else { return }
    if method == .deep {
      method = .legacy
      return
    }
    self.unsupported = true; hasMore = false
  }
}
