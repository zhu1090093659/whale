import Foundation
import Testing
@testable import RemoteKit
@Suite("share drafts") struct ShareDraftTests {
  private func temporaryDirectory() throws -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent("whale-share-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
  }
  private func draft(id: String = "d1", createdAt: Double = 1_700_000_000_000, sessionID: String = "s1", url: String? = "https://example.com/a/b", text: String? = "hi", images: [ShareDraft.Image] = []) -> ShareDraft { ShareDraft(id: id, createdAt: createdAt, sessionID: sessionID, url: url, text: text, images: images) }
  @Test("the published names and numbers the two sides of the hand-over share") func schemaConstants() {
    #expect(ShareDraft.schemaVersion == 1)
    #expect(ShareDraft.directoryName == "share-drafts")
    #expect(ShareDraft.fileNameSuffix == ".json")
    #expect(ShareDraftStore.maximumImages == 4)
    #expect(ShareDraftStore.maximumAge == 24 * 60 * 60)
    #expect(ShareDraftStore.maximumDeliveryAge == 60 * 60)
    #expect(draft().version == 1)
  }
  @Test("the bytes: version 1, sorted keys, and slashes left alone") func encodedBytes() throws {
    let encoded = try ShareDraftStore.encoded(draft(images: [ShareDraft.Image(fileName: "a.png", uti: "public.png", byteSize: 1234)]))
    let json = String(decoding: encoded, as: UTF8.self)
    #expect(json == #"{"createdAt":1700000000000,"id":"d1","images":[{"byteSize":1234,"fileName":"a.png","uti":"public.png"}],"sessionID":"s1","text":"hi","url":"https://example.com/a/b","version":1}"#)
    #expect(!json.contains(#"https:\/\/"#))
  }
  @Test("a share round-trips through a real directory") func roundTrip() throws {
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = ShareDraftStore(directory: directory)
    let image = ShareDraft.Image(fileName: "a.png", uti: "public.png", byteSize: 3)
    let id = try store.write(sessionID: "s1", url: "https://example.com/a/b", text: "hello", images: [image])
    let loaded = try store.read(draftID: id)
    let read = try #require(loaded)
    #expect(read.id == id)
    #expect(read.version == ShareDraft.schemaVersion)
    #expect(read.sessionID == "s1")
    #expect(read.url == "https://example.com/a/b")
    #expect(read.text == "hello")
    #expect(read.images == [image])
    #expect(abs(read.createdAt / 1000 - Date().timeIntervalSince1970) < 60)
    let drafts = try #require(store.directoryURL)
    #expect(try FileManager.default.contentsOfDirectory(atPath: drafts.path) == [id + ".json"])
  }
  @Test("a draft that is not there is nil, not an error") func absentDraft() throws {
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    #expect(try ShareDraftStore(directory: directory).read(draftID: "nobody") == nil)
  }
  @Test("a draft of another version is refused, never partially read") func versionIsEnforced() throws {
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = ShareDraftStore(directory: directory)
    let drafts = try #require(store.directoryURL)
    try FileManager.default.createDirectory(at: drafts, withIntermediateDirectories: true)
    let file = try #require(store.fileURL(draftID: "d1"))
    let future = #"{"createdAt":1700000000000,"id":"d1","images":[],"sessionID":"s1","text":"hi","url":null,"version":2}"#
    try Data(future.utf8).write(to: file)
    #expect(throws: ShareDraftStore.Failure.unsupportedVersion(found: 2, expected: 1)) { _ = try store.read(draftID: "d1") }
  }
  @Test("bytes that are not a draft are refused by the decoder") func garbageIsRefused() throws {
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = ShareDraftStore(directory: directory)
    let drafts = try #require(store.directoryURL)
    try FileManager.default.createDirectory(at: drafts, withIntermediateDirectories: true)
    let file = try #require(store.fileURL(draftID: "d1"))
    try Data("not a draft".utf8).write(to: file)
    #expect {
      try store.read(draftID: "d1")
    } throws: { failure in
      guard case ShareDraftStore.Failure.decodeFailed = failure else { return false }
      return true
    }
  }
  @Test("an hour old is still good; a second older is not") func deliveryWindow() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    func aged(_ seconds: TimeInterval) -> ShareDraft { draft(createdAt: (now.timeIntervalSince1970 - seconds) * 1000) }
    #expect(ShareDraftStore.isExpired(aged(0), now: now) == false)
    #expect(ShareDraftStore.isExpired(aged(3599), now: now) == false)
    #expect(ShareDraftStore.isExpired(aged(3600), now: now) == false)
    #expect(ShareDraftStore.isExpired(aged(3601), now: now))
    #expect(ShareDraftStore.isExpired(aged(24 * 60 * 60), now: now))
  }
  @Test("a copied image keeps its type in its name, and its size in the draft") func stagedImage() throws {
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = ShareDraftStore(directory: directory)
    let source = directory.appendingPathComponent("source")
    try Data([0x89, 0x50, 0x4E, 0x47]).write(to: source)
    let png = try store.stageImage(at: source, uti: "public.png")
    #expect(png.uti == "public.png")
    #expect(png.fileName.hasSuffix(".png"))
    #expect(png.byteSize == 4)
    let drafts = try #require(store.directoryURL)
    #expect(FileManager.default.fileExists(atPath: drafts.appendingPathComponent(png.fileName).path))
    let other = try store.stageImage(at: source, uti: "com.example.nothing")
    #expect(other.uti == "com.example.nothing")
    #expect(other.fileName.hasSuffix(".image"))
  }
  @Test("no container is an error, never a reason to write somewhere else") func noContainer() {
    let store = ShareDraftStore(groupID: "group.dev.dsh.Whale", container: { nil })
    #expect(store.directoryURL == nil)
    #expect(store.fileURL(draftID: "d1") == nil)
    #expect(throws: ShareDraftStore.Failure.containerUnavailable("group.dev.dsh.Whale")) { try store.write(sessionID: "s1", url: nil, text: "hi", images: []) }
    #expect(throws: ShareDraftStore.Failure.containerUnavailable("group.dev.dsh.Whale")) { _ = try store.read(draftID: "d1") }
    #expect(throws: ShareDraftStore.Failure.containerUnavailable("group.dev.dsh.Whale")) { _ = try store.stageImage(at: URL(fileURLWithPath: "/dev/null"), uti: "public.png") }
  }
  @Test("prune: a day old is kept, a day and a second is cleared") func pruneBoundary() throws {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = ShareDraftStore(directory: directory)
    let drafts = try #require(store.directoryURL)
    try FileManager.default.createDirectory(at: drafts, withIntermediateDirectories: true)
    func touch(_ name: String, age: TimeInterval) throws -> URL {
      let file = drafts.appendingPathComponent(name)
      try Data("x".utf8).write(to: file)
      try FileManager.default.setAttributes([.modificationDate: now.addingTimeInterval(-age)], ofItemAtPath: file.path)
      return file
    }
    let young = try touch("young.json", age: 60)
    let dayOld = try touch("day.json", age: 24 * 60 * 60)
    let stale = try touch("stale.json", age: 24 * 60 * 60 + 1)
    store.prune(now: now)
    #expect(FileManager.default.fileExists(atPath: young.path))
    #expect(FileManager.default.fileExists(atPath: dayOld.path))
    #expect(!FileManager.default.fileExists(atPath: stale.path))
  }
  @Test("prune over a directory that is not there is a no-op, not a failure") func pruneWithoutDirectory() throws {
    let directory = try temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = ShareDraftStore(directory: directory.appendingPathComponent("absent"))
    store.prune()
    #expect(!FileManager.default.fileExists(atPath: directory.appendingPathComponent("absent").path))
  }
}
