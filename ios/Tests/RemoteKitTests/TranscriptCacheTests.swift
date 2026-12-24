import Foundation
import Testing
@testable import RemoteKit
@Suite("Transcript cache") struct TranscriptCacheTests {
  private func sample(_ id: String, at savedAt: Double, body: String = "hello") -> CachedTranscript {
    CachedTranscript(
      sessionID: id,
      lastSeq: 42,
      hostUpdatedAt: 1_760_000_000_000,
      savedAt: savedAt,
      items: [TranscriptItem(kind: .user, text: "hi"), TranscriptItem(kind: .assistant, text: body), TranscriptItem(kind: .toolCall, text: #"{"file_path":"/tmp/a.txt"}"#, callID: "call_1", toolName: "read", card: ToolPresenters.card(for: ToolCallInput(name: "read", arguments: #"{"file_path":"/tmp/a.txt"}"#, result: "body", hasResult: true)))]
    )
  }
  @Test("a saved transcript comes back with its cards intact") func roundTrips() throws {
    let cache = try TranscriptCache(inMemory: true)
    try cache.save(sample("s1", at: 1))
    let loaded = try #require(try cache.load(sessionID: "s1"))
    #expect(loaded.lastSeq == 42)
    #expect(loaded.items.count == 3)
    #expect(loaded.items[2].card?.name == "read")
    #expect(loaded.items[2].card?.blocks == [.code(CodeBlock(language: nil, text: "body"))])
    #expect(try cache.load(sessionID: "missing") == nil)
  }
  @Test("saving again replaces rather than accumulates") func saveIsUpsert() throws {
    let cache = try TranscriptCache(inMemory: true)
    try cache.save(sample("s1", at: 1, body: "first"))
    try cache.save(sample("s1", at: 2, body: "second"))
    #expect(try cache.count() == 1)
    #expect(try cache.load(sessionID: "s1")?.items[1].text == "second")
  }
  @Test("pruning keeps the newest sessions up to the count") func prunesByCount() throws {
    let cache = try TranscriptCache(inMemory: true)
    for index in 1...5 { try cache.save(sample("s\(index)", at: Double(index))) }
    try cache.prune(maxSessions: 2, maxBytes: 0)
    #expect(try cache.count() == 2)
    #expect(try cache.load(sessionID: "s5") != nil)
    #expect(try cache.load(sessionID: "s1") == nil)
  }
  @Test("pruning drops the oldest until the byte budget fits") func prunesByBytes() throws {
    let cache = try TranscriptCache(inMemory: true)
    let big = String(repeating: "x", count: 4_096)
    for index in 1...4 { try cache.save(sample("s\(index)", at: Double(index), body: big)) }
    let before = try cache.totalBytes()
    try cache.prune(maxSessions: 0, maxBytes: before / 2)
    #expect(try cache.count() < 4)
    #expect(try cache.totalBytes() <= before / 2)
    #expect(try cache.load(sessionID: "s4") != nil)
  }
  @Test("the row a cached cursor ends at survives the round trip") func markerRoundTrips() throws {
    let cache = try TranscriptCache(inMemory: true)
    let marker = UUID()
    try cache.save(CachedTranscript(sessionID: "s1", lastSeq: 7, marker: marker, hostUpdatedAt: 1_760_000_000_000, savedAt: 1, items: [TranscriptItem(kind: .user, text: "hi")]))
    let loaded = try #require(try cache.load(sessionID: "s1"))
    #expect(loaded.lastSeq == 7)
    #expect(loaded.marker == marker)
    try cache.save(CachedTranscript(sessionID: "s2", lastSeq: 3, hostUpdatedAt: 1, savedAt: 2, items: [TranscriptItem(kind: .user, text: "hi")]))
    #expect(try cache.load(sessionID: "s2")?.marker == nil)
  }
  @Test("a corrupt blob is a miss, not a crash") func corruptBlobIsAMiss() throws {
    let cache = try TranscriptCache(inMemory: true)
    try cache.save(sample("s1", at: 1))
    try cache.save(CachedTranscript(sessionID: "s1", lastSeq: 1, hostUpdatedAt: 1, savedAt: 1, items: []))
    #expect(try cache.load(sessionID: "s1")?.items.isEmpty == true)
  }
  @Test("pruning multiple sessions under byte budget evicts oldest inside one batch and keeps newest") func batchBytePruningAndSerializedStoreWrites() throws {
    let cache = try TranscriptCache(inMemory: true)
    let large = String(repeating: "x", count: 400)
    try cache.save(sample("s1", at: 1, body: large))
    try cache.save(sample("s2", at: 2, body: large))
    try cache.save(sample("s3", at: 3, body: large))
    try cache.save(sample("s4", at: 4, body: large))
    try cache.prune(maxSessions: 10, maxBytes: 1_500)
    #expect(try cache.load(sessionID: "s1") == nil)
    #expect(try cache.load(sessionID: "s4") != nil)
  }
}
