import Foundation

public struct TopicThread: Identifiable, Sendable, Equatable, Codable {
  public let id: String
  public let parentSessionId: String
  public let atSeq: Int?
  public let title: String?
  public let createdAt: Date
  public init(
    id: String,
    parentSessionId: String,
    atSeq: Int? = nil,
    title: String? = nil,
    createdAt: Date
  ) {
    self.id = id; self.parentSessionId = parentSessionId; self.atSeq = atSeq; self.title = title
    self.createdAt = createdAt
  }
}

extension TopicThread {
  public static let summaryLimit = 80
  public static func summary(from text: String?) -> String? {
    guard let text else { return nil }
    let collapsed = text
      .split(whereSeparator: { $0.isWhitespace || $0.isNewline })
      .joined(separator: " ")
    guard !collapsed.isEmpty else { return nil }
    guard collapsed.count > summaryLimit else { return collapsed }
    return String(collapsed.prefix(summaryLimit)) + "…"
  }
}

public struct TopicThreadLedger: Sendable, Equatable {
  public static let defaultsKey = "WhaleTopicThreads"
  public static let capacity = 200
  public private(set) var threads: [TopicThread]
  public init(threads: [TopicThread] = []) { self.threads = Self.ordered(threads) }
  public func threads(parent parentSessionID: String) -> [TopicThread] {
    threads.filter { $0.parentSessionId == parentSessionID }
  }
  public func thread(id: String) -> TopicThread? {
    threads.first { $0.id == id }
  }
  @discardableResult
  public mutating func record(_ thread: TopicThread) -> Bool {
    guard !thread.id.isEmpty else { return false }
    var next = threads.filter { $0.id != thread.id }
    next.append(thread)
    threads = Self.ordered(next)
    return true
  }
  private static func ordered(_ threads: [TopicThread]) -> [TopicThread] {
    Array(
      threads
        .sorted { left, right in
          if left.createdAt != right.createdAt { return left.createdAt > right.createdAt }
          return left.id < right.id
        }
        .prefix(capacity)
    )
  }

  // MARK: - The codec
  public func encoded() -> Data {
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .secondsSince1970; encoder.outputFormatting = [.sortedKeys]
    return (try? encoder.encode(Box(threads: threads))) ?? Data()
  }
  public static func decode(_ data: Data?) -> TopicThreadLedger {
    guard let data, !data.isEmpty else { return TopicThreadLedger() }
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .secondsSince1970
    guard let box = try? decoder.decode(Box.self, from: data) else { return TopicThreadLedger() }
    return TopicThreadLedger(threads: box.threads)
  }
  public static func load(from defaults: UserDefaults = .standard) -> TopicThreadLedger {
    decode(defaults.data(forKey: defaultsKey))
  }
  public func save(to defaults: UserDefaults = .standard) {
    defaults.set(TopicThreadLedger(threads: threads).encoded(), forKey: Self.defaultsKey)
  }
  private struct Box: Codable {
    var threads: [TopicThread]
  }
}

public enum SessionFork {
  public static func payload(sessionID: String, atSeq: Int?) -> JSONValue {
    var object: [String: JSONValue] = ["sessionId": .string(sessionID)]
    if let atSeq { object["atSeq"] = .int(atSeq) }
    return .object(object)
  }
  public static func childSessionID(in body: JSONValue) -> String? {
    let id = body["sessionId"]?.stringValue ?? ""
    return id.isEmpty ? nil : id
  }
}

public struct TopicThreadPlacement: Identifiable, Sendable, Equatable {
  public let thread: TopicThread
  public let afterRowIndex: Int?
  public let anchorMissing: Bool
  public var id: String { thread.id }
  public init(thread: TopicThread, afterRowIndex: Int?, anchorMissing: Bool) {
    self.thread = thread; self.afterRowIndex = afterRowIndex; self.anchorMissing = anchorMissing
  }
}

public enum TopicThreadAnchors {
  public static func place(
    _ threads: [TopicThread],
    in rows: [TranscriptItem]
  ) -> [TopicThreadPlacement] {
    guard !threads.isEmpty else { return [] }
    var targetSeqs: Set<Int> = []
    targetSeqs.reserveCapacity(threads.count)
    for thread in threads {
      if let atSeq = thread.atSeq { targetSeqs.insert(atSeq) }
    }
    var rowBySeq: [Int: Int] = [:]
    if !targetSeqs.isEmpty {
      rowBySeq.reserveCapacity(targetSeqs.count)
      for (index, row) in rows.enumerated() {
        if let seq = row.seq, targetSeqs.contains(seq) { rowBySeq[seq] = index }
      }
    }
    let placements = threads.map { thread -> TopicThreadPlacement in
      guard let atSeq = thread.atSeq else {
        return TopicThreadPlacement(thread: thread, afterRowIndex: nil, anchorMissing: false)
      }
      if let index = rowBySeq[atSeq] {
        return TopicThreadPlacement(thread: thread, afterRowIndex: index, anchorMissing: false)
      }
      return TopicThreadPlacement(thread: thread, afterRowIndex: nil, anchorMissing: true)
    }
    return placements.sorted { left, right in
      let leftKey = left.afterRowIndex ?? Int.max
      let rightKey = right.afterRowIndex ?? Int.max
      if leftKey != rightKey { return leftKey < rightKey }
      if left.thread.createdAt != right.thread.createdAt { return left.thread.createdAt < right.thread.createdAt }
      return left.thread.id < right.thread.id
    }
  }
  public static func under(_ index: Int, in placements: [TopicThreadPlacement])
    -> [TopicThreadPlacement]
  {
    placements.filter { $0.afterRowIndex == index }
  }
  public static func trailing(in placements: [TopicThreadPlacement]) -> [TopicThreadPlacement] {
    placements.filter { $0.afterRowIndex == nil }
  }
}
