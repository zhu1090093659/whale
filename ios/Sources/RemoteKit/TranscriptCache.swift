import Foundation
import SQLite3

private let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
private let sqliteStatic: sqlite3_destructor_type? = nil

public enum TranscriptCacheError: Error, CustomStringConvertible {
  case open(String)
  case statement(String)
  public var description: String {
    switch self {
    case .open(let message): return "transcript cache open failed: \(message)"
    case .statement(let message): return "transcript cache statement failed: \(message)"
    }
  }
}

public struct CachedTranscript: Sendable, Equatable {
  public var sessionID: String
  public var lastSeq: Int
  public var marker: UUID?
  public var hostUpdatedAt: Double
  public var savedAt: Double
  public var items: [TranscriptItem]
  public init(
    sessionID: String,
    lastSeq: Int,
    marker: UUID? = nil,
    hostUpdatedAt: Double,
    savedAt: Double,
    items: [TranscriptItem]
  ) {
    self.sessionID = sessionID
    self.lastSeq = lastSeq
    self.marker = marker
    self.hostUpdatedAt = hostUpdatedAt
    self.savedAt = savedAt
    self.items = items
  }
}

public struct CachedPendingQuestion: Sendable, Equatable, Codable {
  public var key: String
  public var payload: JSONValue
  public init(key: String, payload: JSONValue) {
    self.key = key
    self.payload = payload
  }
}

public struct CachedPendingApproval: Sendable, Equatable, Codable {
  public var id: String
  public var sessionID: String
  public var summary: String
  public var toolName: String
  public var arrivedAt: Double
  public init(
    id: String,
    sessionID: String,
    summary: String,
    toolName: String,
    arrivedAt: Double
  ) {
    self.id = id
    self.sessionID = sessionID
    self.summary = summary
    self.toolName = toolName
    self.arrivedAt = arrivedAt
  }
}

public struct CachedUISurface: Sendable, Equatable, Codable {
  public var key: String
  public var payload: JSONValue
  public init(key: String, payload: JSONValue) {
    self.key = key
    self.payload = payload
  }
}

public struct CachedPendingCards: Sendable, Equatable {
  public var questions: [CachedPendingQuestion]
  public var approvals: [CachedPendingApproval]
  public init(questions: [CachedPendingQuestion] = [], approvals: [CachedPendingApproval] = []) {
    self.questions = questions
    self.approvals = approvals
  }
}

public final class TranscriptCache: @unchecked Sendable {
  private var handle: OpaquePointer?
  private var loadStmt: OpaquePointer?
  private var saveStmt: OpaquePointer?
  private var removeStmt: OpaquePointer?
  private let lock = NSLock()
  public init(path: URL) throws {
    try FileManager.default.createDirectory(
      at: path.deletingLastPathComponent(),
      withIntermediateDirectories: true
    )
    try open(at: path.path)
    try execute("PRAGMA journal_mode = WAL")
  }
  public init(inMemory: Bool) throws {
    try open(at: ":memory:")
  }
  private func open(at path: String) throws {
    var handle: OpaquePointer?
    let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX
    guard sqlite3_open_v2(path, &handle, flags, nil) == SQLITE_OK, let handle else {
      let message = handle.map { String(cString: sqlite3_errmsg($0)) } ?? "unknown error"
      if let handle { sqlite3_close_v2(handle) }
      throw TranscriptCacheError.open(message)
    }
    self.handle = handle
    try execute("""
      CREATE TABLE IF NOT EXISTS transcript (
        sessionID TEXT PRIMARY KEY NOT NULL,
        lastSeq INTEGER NOT NULL,
        marker TEXT,
        hostUpdatedAt DOUBLE NOT NULL,
        savedAt DOUBLE NOT NULL,
        bytes INTEGER NOT NULL,
        items BLOB NOT NULL
      )
      """)
    try execute("""
      CREATE INDEX IF NOT EXISTS idx_transcript_savedAt
      ON transcript (savedAt)
      """)
    try execute("""
      CREATE TABLE IF NOT EXISTS pending_card (
        kind TEXT NOT NULL,
        key TEXT NOT NULL,
        savedAt DOUBLE NOT NULL,
        payload BLOB NOT NULL,
        PRIMARY KEY (kind, key)
      )
      """)
    try execute("""
      CREATE TABLE IF NOT EXISTS ui_surface (
        key TEXT PRIMARY KEY NOT NULL,
        savedAt DOUBLE NOT NULL,
        payload BLOB NOT NULL
      )
      """)
  }
  deinit {
    if let loadStmt { sqlite3_finalize(loadStmt) }
    if let saveStmt { sqlite3_finalize(saveStmt) }
    if let removeStmt { sqlite3_finalize(removeStmt) }
    if let handle { sqlite3_close_v2(handle) }
  }
  public static func makeDefault() -> TranscriptCache? {
    try? TranscriptCache(path: defaultURL())
  }
  public static func defaultURL() -> URL {
    let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
      ?? URL(fileURLWithPath: NSTemporaryDirectory())
    return base.appendingPathComponent("dsh-remote/transcripts-v7.sqlite")
  }

  // One SQLite file per saved host so two hosts behind one shared origin never share rows.
  public static func forHost(_ hostID: String?) -> TranscriptCache? {
    guard let hostID, !hostID.isEmpty else { return makeDefault() }
    let safe = String(hostID.unicodeScalars.map { scalar -> Character in
      switch scalar.value {
      case 48...57, 65...90, 97...122, 45, 95: return Character(scalar)
      default: return "_"
      }
    }.prefix(64))
    let url = defaultURL().deletingLastPathComponent()
      .appendingPathComponent("transcripts-\(safe.isEmpty ? "default" : safe).sqlite")
    return try? TranscriptCache(path: url)
  }
  public func load(sessionID: String) throws -> CachedTranscript? {
    try withLock {
      let statement = try cachedStatement(&loadStmt, sql: """
        SELECT lastSeq, marker, hostUpdatedAt, savedAt, items FROM transcript WHERE sessionID = ?
        """)
      defer {
        sqlite3_reset(statement)
        sqlite3_clear_bindings(statement)
      }
      sqlite3_bind_text(statement, 1, sessionID, -1, sqliteTransient)
      guard sqlite3_step(statement) == SQLITE_ROW else { return nil }
      let lastSeq = Int(sqlite3_column_int64(statement, 0))
      let marker = sqlite3_column_text(statement, 1)
        .flatMap { UUID(uuidString: String(cString: $0)) }
      let hostUpdatedAt = sqlite3_column_double(statement, 2)
      let savedAt = sqlite3_column_double(statement, 3)
      guard let bytes = sqlite3_column_blob(statement, 4) else { return nil }
      let count = Int(sqlite3_column_bytes(statement, 4))
      let items: [TranscriptItem]
      if let decoded = TranscriptBinaryCodec.decode(bytes: bytes, count: count) {
        items = decoded
      } else if count > 0, bytes.assumingMemoryBound(to: UInt8.self).pointee == 0x5B,
                let legacy = try? JSONDecoder().decode(
                  [TranscriptItem].self,
                  from: Data(bytesNoCopy: UnsafeMutableRawPointer(mutating: bytes), count: count, deallocator: .none)
                ) {
        items = legacy
      } else {
        return nil
      }
      return CachedTranscript(
        sessionID: sessionID,
        lastSeq: lastSeq,
        marker: marker,
        hostUpdatedAt: hostUpdatedAt,
        savedAt: savedAt,
        items: items
      )
    }
  }
  public func save(_ cached: CachedTranscript) throws {
    let encoded = TranscriptBinaryCodec.encode(cached.items)
    try withLock {
      let statement = try cachedStatement(&saveStmt, sql: """
        INSERT INTO transcript (sessionID, lastSeq, marker, hostUpdatedAt, savedAt, bytes, items)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(sessionID) DO UPDATE SET
          lastSeq = excluded.lastSeq,
          marker = excluded.marker,
          hostUpdatedAt = excluded.hostUpdatedAt,
          savedAt = excluded.savedAt,
          bytes = excluded.bytes,
          items = excluded.items
        """)
      defer {
        sqlite3_reset(statement)
        sqlite3_clear_bindings(statement)
      }
      sqlite3_bind_text(statement, 1, cached.sessionID, -1, sqliteTransient)
      sqlite3_bind_int64(statement, 2, Int64(cached.lastSeq))
      if let marker = cached.marker?.uuidString {
        sqlite3_bind_text(statement, 3, marker, -1, sqliteTransient)
      } else {
        sqlite3_bind_null(statement, 3)
      }
      sqlite3_bind_double(statement, 4, cached.hostUpdatedAt)
      sqlite3_bind_double(statement, 5, cached.savedAt)
      sqlite3_bind_int64(statement, 6, Int64(encoded.count))
      try encoded.withUnsafeBytes { buffer in
        _ = sqlite3_bind_blob(statement, 7, buffer.baseAddress, Int32(encoded.count), sqliteStatic)
        try step(statement)
      }
    }
  }
  public func remove(sessionID: String) throws {
    try withLock {
      let statement = try cachedStatement(&removeStmt, sql: "DELETE FROM transcript WHERE sessionID = ?")
      defer {
        sqlite3_reset(statement)
        sqlite3_clear_bindings(statement)
      }
      sqlite3_bind_text(statement, 1, sessionID, -1, sqliteTransient)
      try step(statement)
    }
  }
  private func cachedStatement(_ slot: inout OpaquePointer?, sql: String) throws -> OpaquePointer {
    if let existing = slot { return existing }
    let prepared = try prepare(sql)
    slot = prepared
    return prepared
  }
  public func totalBytes() throws -> Int {
    try scalar("SELECT COALESCE(SUM(bytes), 0) FROM transcript")
  }
  public func count() throws -> Int {
    try scalar("SELECT COUNT(*) FROM transcript")
  }
  public func prune(maxSessions: Int, maxBytes: Int) throws {
    try withLock {
      if maxSessions > 0 {
        let statement = try prepare("""
          DELETE FROM transcript WHERE sessionID NOT IN (
            SELECT sessionID FROM transcript ORDER BY savedAt DESC LIMIT ?
          )
          """)
        defer { sqlite3_finalize(statement) }
        sqlite3_bind_int64(statement, 1, Int64(maxSessions))
        try step(statement)
      }
      guard maxBytes > 0 else { return }
      var total = try scalar("SELECT COALESCE(SUM(bytes), 0) FROM transcript")
      guard total > maxBytes else { return }
      let statement = try prepare("SELECT sessionID, bytes FROM transcript ORDER BY savedAt ASC")
      defer { sqlite3_finalize(statement) }
      var doomed: [String] = []
      while sqlite3_step(statement) == SQLITE_ROW {
        guard total > maxBytes else { break }
        guard let text = sqlite3_column_text(statement, 0) else { continue }
        doomed.append(String(cString: text))
        total -= Int(sqlite3_column_int64(statement, 1))
      }
      guard !doomed.isEmpty else { return }
      try execute("BEGIN IMMEDIATE")
      do {
        let delete = try prepare("DELETE FROM transcript WHERE sessionID = ?")
        defer { sqlite3_finalize(delete) }
        for sessionID in doomed {
          sqlite3_reset(delete)
          sqlite3_clear_bindings(delete)
          sqlite3_bind_text(delete, 1, sessionID, -1, sqliteTransient)
          try step(delete)
        }
        try execute("COMMIT")
      } catch {
        try? execute("ROLLBACK")
        throw error
      }
    }
  }

  // MARK: - Pending cards
  private static let questionKind = "question"
  private static let approvalKind = "approval"
  public func savePending(question: CachedPendingQuestion) throws {
    try savePending(kind: Self.questionKind, key: question.key, value: question)
  }
  public func savePending(approval: CachedPendingApproval) throws {
    try savePending(kind: Self.approvalKind, key: approval.id, value: approval)
  }
  public func removePendingQuestion(key: String) throws {
    try removePending(kind: Self.questionKind, key: key)
  }
  public func removePendingApproval(id: String) throws {
    try removePending(kind: Self.approvalKind, key: id)
  }
  public func removeAllPendingCards() throws {
    try withLock {
      try execute("DELETE FROM pending_card")
      try execute("DELETE FROM ui_surface")
    }
  }

  // MARK: - Interactive cards (§35)
  public func saveUISurface(_ card: CachedUISurface) throws {
    let data = try JSONEncoder().encode(card)
    try withLock {
      let statement = try prepare("""
        INSERT INTO ui_surface (key, savedAt, payload) VALUES (?, ?, ?)
        ON CONFLICT(key) DO UPDATE SET payload = excluded.payload
        """)
      defer { sqlite3_finalize(statement) }
      sqlite3_bind_text(statement, 1, card.key, -1, sqliteTransient)
      sqlite3_bind_double(statement, 2, Date().timeIntervalSince1970)
      data.withUnsafeBytes { buffer in
        _ = sqlite3_bind_blob(statement, 3, buffer.baseAddress, Int32(data.count), sqliteTransient)
      }
      try step(statement)
    }
  }
  public func removeUISurface(key: String) throws {
    try withLock {
      let statement = try prepare("DELETE FROM ui_surface WHERE key = ?")
      defer { sqlite3_finalize(statement) }
      sqlite3_bind_text(statement, 1, key, -1, sqliteTransient)
      try step(statement)
    }
  }
  public func loadUISurfaces() throws -> [CachedUISurface] {
    try withLock {
      let statement = try prepare("""
        SELECT payload FROM ui_surface ORDER BY savedAt ASC, rowid ASC
        """)
      defer { sqlite3_finalize(statement) }
      let decoder = JSONDecoder()
      var cards: [CachedUISurface] = []
      while sqlite3_step(statement) == SQLITE_ROW {
        guard let bytes = sqlite3_column_blob(statement, 0) else { continue }
        let data = Data(bytes: bytes, count: Int(sqlite3_column_bytes(statement, 0)))
        if let card = try? decoder.decode(CachedUISurface.self, from: data) {
          cards.append(card)
        }
      }
      return cards
    }
  }

  // MARK: - The offline queue
  private static let outboxKind = "outbox"
  public func savePending(outbox entry: OutboxEntry) throws {
    try savePending(kind: Self.outboxKind, key: entry.id, value: entry)
  }
  public func removePendingOutbox(id: String) throws {
    try removePending(kind: Self.outboxKind, key: id)
  }
  public func loadPendingOutbox() throws -> [OutboxEntry] {
    try withLock {
      let statement = try prepare("""
        SELECT payload FROM pending_card WHERE kind = ? ORDER BY savedAt ASC, rowid ASC
        """)
      defer { sqlite3_finalize(statement) }
      sqlite3_bind_text(statement, 1, Self.outboxKind, -1, sqliteTransient)
      let decoder = JSONDecoder()
      var entries: [OutboxEntry] = []
      while sqlite3_step(statement) == SQLITE_ROW {
        guard let bytes = sqlite3_column_blob(statement, 0) else { continue }
        let data = Data(bytes: bytes, count: Int(sqlite3_column_bytes(statement, 0)))
        if let entry = try? decoder.decode(OutboxEntry.self, from: data) {
          entries.append(entry)
        }
      }
      return entries
    }
  }
  public func loadPendingCards() throws -> CachedPendingCards {
    try withLock {
      let statement = try prepare("SELECT kind, payload FROM pending_card ORDER BY savedAt ASC")
      defer { sqlite3_finalize(statement) }
      let decoder = JSONDecoder()
      var questions: [CachedPendingQuestion] = []
      var approvals: [CachedPendingApproval] = []
      while sqlite3_step(statement) == SQLITE_ROW {
        guard let kind = sqlite3_column_text(statement, 0),
              let bytes = sqlite3_column_blob(statement, 1)
        else { continue }
        let data = Data(bytes: bytes, count: Int(sqlite3_column_bytes(statement, 1)))
        switch String(cString: kind) {
        case Self.questionKind:
          if let card = try? decoder.decode(CachedPendingQuestion.self, from: data) {
            questions.append(card)
          }
        case Self.approvalKind:
          if let card = try? decoder.decode(CachedPendingApproval.self, from: data) {
            approvals.append(card)
          }
        default:
          continue
        }
      }
      return CachedPendingCards(questions: questions, approvals: approvals)
    }
  }
  private func savePending<Card: Encodable>(kind: String, key: String, value: Card) throws {
    let data = try JSONEncoder().encode(value)
    try withLock {
      let statement = try prepare("""
        INSERT INTO pending_card (kind, key, savedAt, payload) VALUES (?, ?, ?, ?)
        ON CONFLICT(kind, key) DO UPDATE SET payload = excluded.payload
        """)
      defer { sqlite3_finalize(statement) }
      sqlite3_bind_text(statement, 1, kind, -1, sqliteTransient)
      sqlite3_bind_text(statement, 2, key, -1, sqliteTransient)
      sqlite3_bind_double(statement, 3, Date().timeIntervalSince1970)
      data.withUnsafeBytes { buffer in
        _ = sqlite3_bind_blob(statement, 4, buffer.baseAddress, Int32(data.count), sqliteTransient)
      }
      try step(statement)
    }
  }
  private func removePending(kind: String, key: String) throws {
    try withLock {
      let statement = try prepare("DELETE FROM pending_card WHERE kind = ? AND key = ?")
      defer { sqlite3_finalize(statement) }
      sqlite3_bind_text(statement, 1, kind, -1, sqliteTransient)
      sqlite3_bind_text(statement, 2, key, -1, sqliteTransient)
      try step(statement)
    }
  }

  // MARK: - The C API, in four helpers
  private func withLock<T>(_ body: () throws -> T) rethrows -> T {
    lock.lock()
    defer { lock.unlock() }
    return try body()
  }
  private func prepare(_ sql: String) throws -> OpaquePointer {
    guard let handle else { throw TranscriptCacheError.statement("cache is closed") }
    var statement: OpaquePointer?
    guard sqlite3_prepare_v2(handle, sql, -1, &statement, nil) == SQLITE_OK, let statement else {
      throw TranscriptCacheError.statement(String(cString: sqlite3_errmsg(handle)))
    }
    return statement
  }
  private func step(_ statement: OpaquePointer) throws {
    guard sqlite3_step(statement) == SQLITE_DONE else {
      let message = handle.map { String(cString: sqlite3_errmsg($0)) } ?? "unknown error"
      throw TranscriptCacheError.statement(message)
    }
  }
  private func execute(_ sql: String) throws {
    let statement = try prepare(sql)
    defer { sqlite3_finalize(statement) }
    let outcome = sqlite3_step(statement)
    guard outcome == SQLITE_DONE || outcome == SQLITE_ROW else {
      let message = handle.map { String(cString: sqlite3_errmsg($0)) } ?? "unknown error"
      throw TranscriptCacheError.statement(message)
    }
  }
  private func scalar(_ sql: String) throws -> Int {
    let statement = try prepare(sql)
    defer { sqlite3_finalize(statement) }
    guard sqlite3_step(statement) == SQLITE_ROW else { return 0 }
    return Int(sqlite3_column_int64(statement, 0))
  }
}
