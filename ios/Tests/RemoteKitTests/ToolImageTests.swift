import Foundation
import Testing
@testable import RemoteKit
@Suite("session.attachment.path wire") struct ToolImageWireTests {
  @Test("an attachment read still sends only its id and accepts verified byte metadata") func sessionImage() throws {
    let request = SessionAttachment.request(sessionID: "s", attachmentID: "photo")
    #expect(request == .object(["sessionId": .string("s"), "attachmentId": .string("photo")]))
    let reply = try #require(SessionAttachment.parse(.object([
      "attachment": .object(["attachmentId": .string("photo"), "mediaType": .string("image/png"), "bytes": .int(3)]),
      "data": .string("AQID")
    ])))
    #expect(reply.attachmentID == "photo" && reply.byteSize == 3 && reply.data == Data([1, 2, 3]))
  }
  @Test("names and capability follow the frozen seam") func names() {
    #expect(ProtocolV1.Method.sessionAttachmentPath == "session.attachment.path")
    #expect(ProtocolV1.attachmentPathCapability == "session.attachment.path.v1")
    #expect(!ProtocolV1.clientCapabilities.contains(ProtocolV1.attachmentPathCapability))
  }
  @Test("request carries exactly sessionId and path") func request() {
    let body = ToolImageReply.request(sessionID: "s1", path: "/tmp/a.png")
    #expect(body == .object(["sessionId": .string("s1"), "path": .string("/tmp/a.png")]))
  }
  @Test("reply parses image fields with bytes, not byteSize, and plain base64") func parse() throws {
    let payload: JSONValue = .object(["image": .object(["path": .string("/tmp/a.png"), "mediaType": .string("image/png"), "bytes": .int(3), "width": .int(2), "height": .int(1), "name": .string("a.png")]), "data": .string(Data([1, 2, 3]).base64EncodedString())])
    let reply = try #require(ToolImageReply.parse(payload))
    #expect(reply.bytes == 3 && reply.width == 2 && reply.height == 1 && reply.name == "a.png")
    #expect(reply.mediaType == "image/png")
    #expect(reply.data == Data([1, 2, 3]))
  }
  @Test("a reply without image.path, or with undecodable data, yields no picture") func parseRejects() {
    #expect(ToolImageReply.parse(.object(["data": .string("AAAA")])) == nil)
    let bad: JSONValue = .object(["image": .object(["path": .string("/x")]), "data": .string("data:image/png;base64,AA")])
    #expect(ToolImageReply.parse(bad)?.data == nil)
  }
  @Test("outcomes: unknown-method is unsupported, frame-too-large is its own, others keep their code") func classify() { func refused(_ code: String) -> any Error { BridgeRequestFailure.refused(BridgeFailure(code: code, message: "")) }
    #expect(ToolImageOutcome.classify(refused("unknown-method")) == .unsupported)
    #expect(ToolImageOutcome.classify(refused("frame-too-large")) == .tooLarge)
    #expect(ToolImageOutcome.classify(refused("not-found")) == .failed(code: "not-found"))
    #expect(ToolImageOutcome.classify(BridgeRequestFailure.timeout(method: "m")) == .failed(code: "timeout"))
  }
}
@Suite("tool image state model") struct ToolImageBookTests {
  private func image(_ n: Int) -> Data { Data(repeating: 7, count: n) }
  @Test("link loss drops old image work and retains completed previews") func dropQueue() {
    var book = ToolImageBook()
    _ = book.enqueue("/done")
    _ = book.finish(path: "/done", outcome: .image(image(1)))
    for path in ["/a", "/b", "/c"] { _ = book.enqueue(path) }
    let generation = book.generation
    book.onLinkDown()
    #expect(book.generation != generation && book.active == 0 && book.pending.isEmpty)
    #expect(book.cache.contains("/done"))
    #expect(book.enqueue("/new") == ["/new"])
  }
  @Test("six presentations are pairwise distinct and none is empty") func presentationsDiffer() {
    var book = ToolImageBook()
    #expect(book.presentation(path: "/a", served: false) == .chip)
    #expect(book.presentation(path: "/a", served: true) == .waiting)
    #expect(book.enqueue("/a") == ["/a"])
    #expect(book.presentation(path: "/a", served: true) == .loading)
    _ = book.finish(path: "/a", outcome: .failed(code: "not-found"))
    #expect(book.presentation(path: "/a", served: true) == .failed(code: "not-found"))
    _ = book.enqueue("/b")
    _ = book.finish(path: "/b", outcome: .tooLarge)
    #expect(book.presentation(path: "/b", served: true) == .tooLarge)
    _ = book.enqueue("/c")
    _ = book.finish(path: "/c", outcome: .image(image(3)))
    #expect(book.presentation(path: "/c", served: true) == .image(image(3)))
    let failed = ToolImagePresentation.failed(code: "not-found")
    let sentences = [failed.sentence, ToolImagePresentation.tooLarge.sentence]
    #expect(sentences.allSatisfy { ($0 ?? "").isEmpty == false })
    #expect(sentences[0] != sentences[1])
    #expect(ToolImagePresentation.tooLarge.sentence?.contains("single-frame limit") == true)
    #expect(ToolImagePresentation.waiting.sentence == nil && ToolImagePresentation.loading.sentence == nil)
  }
  @Test("a plugin-namespaced path is never queued and always draws the chip") func virtualPath() {
    var book = ToolImageBook()
    let virtual = "browser-view:screenshot/FEEC6A33F8ACF74025AA7DF47C831841.png"
    #expect(book.enqueue(virtual).isEmpty)
    #expect(book.active == 0 && book.pending.isEmpty)
    #expect(book.presentation(path: virtual, served: true) == .chip)
    #expect(book.enqueue("/abs/a.png") == ["/abs/a.png"])
    #expect(book.presentation(path: "/abs/a.png", served: true) == .loading)
  }
  @Test("at most two fetches in flight; the queue drains in order") func concurrency() {
    var book = ToolImageBook()
    #expect(book.enqueue("/1") == ["/1"])
    #expect(book.enqueue("/2") == ["/2"])
    #expect(book.enqueue("/3").isEmpty)
    #expect(book.enqueue("/4").isEmpty)
    #expect(book.presentation(path: "/3", served: true) == .waiting)
    #expect(book.finish(path: "/1", outcome: .image(image(1))) == ["/3"])
    #expect(book.finish(path: "/2", outcome: .failed(code: "x")) == ["/4"])
    #expect(book.active == 2)
  }
  @Test("a path asked twice is fetched once, cached or not") func noRepeat() {
    var book = ToolImageBook()
    #expect(book.enqueue("/a") == ["/a"])
    #expect(book.enqueue("/a").isEmpty)
    _ = book.finish(path: "/a", outcome: .image(image(1)))
    #expect(book.enqueue("/a").isEmpty)
    _ = book.enqueue("/f")
    _ = book.finish(path: "/f", outcome: .failed(code: "not-found"))
    #expect(book.enqueue("/f").isEmpty)
    #expect(book.retry("/f") == ["/f"])
  }
  @Test("an over-size answer is not retried") func tooLargeNotRetried() {
    var book = ToolImageBook()
    _ = book.enqueue("/a")
    _ = book.finish(path: "/a", outcome: .tooLarge)
    #expect(book.retry("/a").isEmpty)
    #expect(book.presentation(path: "/a", served: true) == .tooLarge)
  }
  @Test("LRU drops the least recently used by bytes and by count, never the newest") func lru() {
    var cache = ToolImageCache(byteLimit: 10, countLimit: 3)
    cache.insert(image(4), for: "a")
    cache.insert(image(4), for: "b")
    cache.touch("a")
    cache.insert(image(4), for: "c")
    #expect(!cache.contains("b") && cache.contains("a") && cache.contains("c"))
    #expect(cache.totalBytes <= 10)
    var counted = ToolImageCache(byteLimit: 1000, countLimit: 2)
    for key in ["a", "b", "c"] { counted.insert(image(1), for: key) }
    #expect(counted.count == 2 && !counted.contains("a"))
    var huge = ToolImageCache(byteLimit: 5, countLimit: 3)
    huge.insert(image(9), for: "x")
    #expect(huge.contains("x"))
  }
  @Test("the shipped bounds hold three worst-case frames") func shippedBounds() { #expect(ToolImageCache.defaultByteLimit >= 3 * (ProtocolV1.maxFrameBytes * 3 / 4)) }
  @Test("unknown-method is not a failure: every card keeps its chip and nothing more is sent") func unsupportedIsNotFailure() {
    var book = ToolImageBook()
    _ = book.enqueue("/a")
    _ = book.enqueue("/b")
    _ = book.enqueue("/c")
    #expect(book.finish(path: "/a", outcome: .unsupported).isEmpty)
    for path in ["/a", "/b", "/c"] { #expect(book.presentation(path: path, served: true) == .chip) }
    #expect(book.enqueue("/d").isEmpty)
  }
  @Test("reset forgets the session's pictures but keeps the host verdict, and drops stale answers") func reset() {
    var book = ToolImageBook()
    _ = book.enqueue("/a")
    _ = book.finish(path: "/a", outcome: .unsupported)
    let before = book.generation
    book.reset()
    #expect(book.hostRefusedMethod && book.generation == before + 1 && book.active == 0)
  }
}
private actor FakeToolImageTransport: ToolImageTransport {
  var calls: [String] = []
  var answer: Result<JSONValue, any Error>
  init(_ answer: Result<JSONValue, any Error>) { self.answer = answer }
  func sessionAttachmentPath(sessionID: String, path: String) async throws -> JSONValue {
    calls.append(path)
    return try answer.get()
  }
}
@MainActor
@Suite("tool image store") struct ToolImageStoreTests {
  private func makeStore(capabilities: Set<String>, transport: any ToolImageTransport, live: Bool = true) async -> SessionStore {
    let store = makeTestStore(toolImageTransport: transport)
    store.hostCapabilitiesFixture = capabilities
    if live { await store.adoptLink(.live(paired: true)) }
    return store
  }
  private func settle(_ store: SessionStore, _ path: String) async {
    for _ in 0..<200 {
      switch store.toolImagePresentation(path: path) {
      case .waiting, .loading: await Task.yield()
      default: return
      }
    }
  }
  private static var okReply: JSONValue { .object(["image": .object(["path": .string("/a.png")]), "data": .string(Data([1, 2, 3]).base64EncodedString())]) }
  @Test("a host that never announced the capability is sent no frame and keeps the chip") func notAnnounced() async {
    let fake = FakeToolImageTransport(.success(Self.okReply))
    let store = await makeStore(capabilities: [], transport: fake)
    store.requestToolImage(sessionID: "s", path: "/a.png")
    await Task.yield()
    #expect(await fake.calls.isEmpty)
    #expect(store.toolImagePresentation(path: "/a.png") == .chip)
  }
  @Test("a plugin-namespaced path sends no frame and draws the chip, even on an announced live host") func virtualPathSendsNothing() async {
    let fake = FakeToolImageTransport(.success(Self.okReply))
    let store = await makeStore(capabilities: [ProtocolV1.attachmentPathCapability], transport: fake)
    store.requestToolImage(sessionID: "s", path: "browser-view:screenshot/x.png")
    await Task.yield()
    #expect(await fake.calls.isEmpty)
    #expect(store.toolImagePresentation(path: "browser-view:screenshot/x.png") == .chip)
  }
  @Test("no live link, no frame, even when announced") func notLive() async {
    let fake = FakeToolImageTransport(.success(Self.okReply))
    let store = await makeStore(capabilities: [ProtocolV1.attachmentPathCapability], transport: fake, live: false)
    store.requestToolImage(sessionID: "s", path: "/a.png")
    await Task.yield()
    #expect(await fake.calls.isEmpty)
  }
  @Test("an announced host answers: the picture is cached and a second ask sends nothing") func fetchesOnce() async {
    let fake = FakeToolImageTransport(.success(Self.okReply))
    let store = await makeStore(capabilities: [ProtocolV1.attachmentPathCapability], transport: fake)
    store.requestToolImage(sessionID: "s", path: "/a.png")
    await settle(store, "/a.png")
    #expect(store.toolImagePresentation(path: "/a.png") == .image(Data([1, 2, 3])))
    store.requestToolImage(sessionID: "s", path: "/a.png")
    await Task.yield()
    #expect(await fake.calls == ["/a.png"])
  }
  @Test("an announced host that answers unknown-method falls back to the chip, never to a failure") func unknownMethod() async {
    let fake = FakeToolImageTransport(.failure(BridgeRequestFailure.refused(BridgeFailure(code: "unknown-method", message: ""))))
    let store = await makeStore(capabilities: [ProtocolV1.attachmentPathCapability], transport: fake)
    store.requestToolImage(sessionID: "s", path: "/a.png")
    await settle(store, "/a.png")
    #expect(store.toolImagePresentation(path: "/a.png") == .chip)
    store.requestToolImage(sessionID: "s", path: "/b.png")
    await Task.yield()
    #expect(await fake.calls == ["/a.png"])
  }
  @Test("not-found and frame-too-large land as two different presentations") func errorMapping() async {
    let missing = FakeToolImageTransport(.failure(BridgeRequestFailure.refused(BridgeFailure(code: "not-found", message: ""))))
    let a = await makeStore(capabilities: [ProtocolV1.attachmentPathCapability], transport: missing)
    a.requestToolImage(sessionID: "s", path: "/a.png")
    await settle(a, "/a.png")
    #expect(a.toolImagePresentation(path: "/a.png") == .failed(code: "not-found"))
    let big = FakeToolImageTransport(.failure(BridgeRequestFailure.refused(BridgeFailure(code: "frame-too-large", message: ""))))
    let b = await makeStore(capabilities: [ProtocolV1.attachmentPathCapability], transport: big)
    b.requestToolImage(sessionID: "s", path: "/a.png")
    await settle(b, "/a.png")
    #expect(b.toolImagePresentation(path: "/a.png") == .tooLarge)
  }
}
