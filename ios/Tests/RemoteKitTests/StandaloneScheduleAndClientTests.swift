import CryptoKit
import Foundation
import Testing
@testable import RemoteKit

private typealias SCHMessage = URLSessionWebSocketTask.Message
private typealias SCHCloseCode = URLSessionWebSocketTask.CloseCode
private struct SCHClosedError: Error {}

private final class SCHBox<T>: @unchecked Sendable {
  private let lock = NSLock()
  private var stored: T
  init(_ initial: T) { stored = initial }
  func get() -> T { lock.withLock { stored } }
  func update(_ body: (inout T) -> Void) { lock.withLock { body(&stored) } }
}

private final class SCHFakeSocket: BridgeSocket, @unchecked Sendable {
  let taskIdentifier: Int
  private let lock = NSLock()
  private var storedMaxSize = 0
  private var storedCloseCode: SCHCloseCode = .invalid
  private var storedCloseReason: Data?
  private var storedResponse: URLResponse?
  private var inbox: [SCHMessage] = []
  private var failure: Error?
  private var waiters: [CheckedContinuation<SCHMessage, any Error>] = []
  private var sentTexts: [String] = []
  private var didCancel = false
  var onSend: ((SCHFakeSocket, SCHMessage) -> Void)?
  var onResume: ((SCHFakeSocket) -> Void)?

  init(taskIdentifier: Int) { self.taskIdentifier = taskIdentifier }
  var maximumMessageSize: Int {
    get { lock.withLock { storedMaxSize } }
    set { lock.withLock { storedMaxSize = newValue } }
  }
  var closeCode: SCHCloseCode { lock.withLock { storedCloseCode } }
  var closeReason: Data? { lock.withLock { storedCloseReason } }
  var response: URLResponse? {
    get { lock.withLock { storedResponse } }
    set { lock.withLock { storedResponse = newValue } }
  }
  func resume() {
    let hook = lock.withLock { onResume }
    hook?(self)
  }
  func cancel(with closeCode: SCHCloseCode, reason: Data?) {
    lock.withLock {
      didCancel = true; storedCloseCode = closeCode; storedCloseReason = reason
    }
    finish(SCHClosedError())
  }
  func finish(_ error: Error) {
    let pending: [CheckedContinuation<SCHMessage, any Error>] = lock.withLock {
      if failure != nil { return [] }
      failure = error
      let held = waiters; waiters.removeAll()
      return held
    }
    for waiter in pending { waiter.resume(throwing: error) }
  }
  func push(_ message: SCHMessage) {
    let waiter: CheckedContinuation<SCHMessage, any Error>? = lock.withLock {
      if failure != nil || didCancel { return nil }
      if waiters.isEmpty { inbox.append(message); return nil }
      return waiters.removeFirst()
    }
    waiter?.resume(returning: message)
  }
  func send(_ message: SCHMessage) async throws {
    let hook: ((SCHFakeSocket, SCHMessage) -> Void)? = try lock.withLock {
      if didCancel || failure != nil { throw failure ?? SCHClosedError() }
      if case .string(let text) = message { sentTexts.append(text) }
      return onSend
    }
    hook?(self, message)
    await Task.yield()
  }
  func receive() async throws -> SCHMessage {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<SCHMessage, any Error>) in
      var immediate: Result<SCHMessage, any Error>?
      lock.lock()
      if !inbox.isEmpty { immediate = .success(inbox.removeFirst()) }
      else if let failure { immediate = .failure(failure) }
      else { waiters.append(continuation) }
      lock.unlock()
      if let immediate { continuation.resume(with: immediate) }
    }
  }
}

private final class SCHFakeHub: @unchecked Sendable {
  private struct AEADState {
    let c2sKey: Data
    let s2cKey: Data
    let transcript: Data
    var sendCounter: UInt64 = 0
  }

  var expectedRouteId: String?
  var enforceRouteHeader = false
  var pre101FailureStatus: Int?
  var allowedSecrets: [String] = []
  var helloAuth = "paired"
  var helloCapabilities: [String] = []
  var announcementOrigin: String?

  private let lock = NSLock()
  private var nextTaskID = 1000
  private var sockets: [SCHFakeSocket] = []
  private var aeadStates: [Int: AEADState] = [:]
  private var assemblers: [Int: FramePacketAssembler] = [:]
  private var packetTotals: [String: Int] = [:]

  private var allRequests: [URLRequest] = []
  private var allEvents: [String] = []
  private var allMethods: [String] = []
  private var allPieces: [String] = []
  private var allHelloCaps: [String] = []
  private var completedPayloads: [(method: String, payload: JSONValue)] = []
  private var assemblyErrorCount = 0
  private var lanRouteHeaderViolationsCount = 0
  private var sawAeadHiCount = 0

  func snapshotRequests() -> [URLRequest] { lock.withLock { allRequests } }
  func snapshotEvents() -> [String] { lock.withLock { allEvents } }
  func snapshotMethods() -> [String] { lock.withLock { allMethods } }
  func snapshotPieces() -> [String] { lock.withLock { allPieces } }
  func snapshotHelloCaps() -> [String] { lock.withLock { allHelloCaps } }
  func snapshotCompletedPayloads() -> [(method: String, payload: JSONValue)] { lock.withLock { completedPayloads } }
  func assemblyErrors() -> Int { lock.withLock { assemblyErrorCount } }
  func lanRouteViolations() -> Int { lock.withLock { lanRouteHeaderViolationsCount } }
  func aeadHiCount() -> Int { lock.withLock { sawAeadHiCount } }
  func socketCount() -> Int { lock.withLock { sockets.count } }

  func make(request: URLRequest) -> SCHFakeSocket {
    let socket: SCHFakeSocket = lock.withLock {
      nextTaskID += 1
      let created = SCHFakeSocket(taskIdentifier: nextTaskID)
      sockets.append(created)
      allRequests.append(request)
      return created
    }
    socket.onResume = { [weak self] target in
      guard let self else { return }
      let status: Int? = lock.withLock {
        if let failure = pre101FailureStatus { return failure }
        if enforceRouteHeader, request.url.flatMap({ StandaloneRelay.publicOrigin(of: $0) }) != nil {
          return request.value(forHTTPHeaderField: StandaloneRelay.routeHeaderField) == expectedRouteId ? nil : 400
        }
        return nil
      }
      if let status, let originURL = request.url {
        target.response = HTTPURLResponse(
          url: originURL, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)
        target.finish(URLError(.badServerResponse))
      }
    }
    socket.onSend = { [weak self, weak socket] _, message in
      guard let self, let socket, case .string(let text) = message else { return }
      self.handleWireText(socket: socket, request: request, text: text)
    }
    return socket
  }

  private func handleWireText(socket: SCHFakeSocket, request: URLRequest, text: String) {
    if request.url?.scheme?.lowercased() == "ws",
       request.value(forHTTPHeaderField: StandaloneRelay.routeHeaderField) != nil {
      lock.withLock { lanRouteHeaderViolationsCount += 1 }
    }
    let body = decodeJSON(text)
    if let kind = body["t"]?.stringValue {
      if kind == "aead.hi" {
        lock.withLock { sawAeadHiCount += 1 }
        handleAeadHi(socket: socket, body: body)
        return
      }
      if kind == "aead.confirm" { return }
      if kind == "aead", let d = body["d"]?.stringValue, let inner = openC2S(socket: socket, encoded: d) {
        handleInner(socket: socket, inner: inner)
        return
      }
    }
    handleInner(socket: socket, inner: text)
  }

  private func handleAeadHi(socket: SCHFakeSocket, body: JSONValue) {
    guard let rid = body["rid"]?.stringValue,
          let epkText = body["epk"]?.stringValue, let epkI = Base64URL.decode(epkText),
          let nText = body["n"]?.stringValue, let nonceI = Base64URL.decode(nText) else { return }
    let secret = lock.withLock { allowedSecrets.first { BridgeAeadSession.routingId(secret: $0) == rid } }
    guard let secret else {
      socket.push(.string(try! Envelope.encode(.object([
        "t": .string("aead.refused"), "code": .string("handshake-failed"),
      ]))))
      return
    }
    let privR = P256.KeyAgreement.PrivateKey()
    let pubR = privR.publicKey.x963Representation
    let nonceR = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
    guard let shared = try? BridgeAeadSession.sharedSecret(privateKey: privR, peerPublicKeyX963: epkI) else { return }
    let keys = BridgeAeadSession.deriveKeys(
      sharedSecret: shared, secret: secret, initiatorPublicKey: epkI,
      responderPublicKey: pubR, initiatorNonce: nonceI, responderNonce: nonceR)
    lock.withLock {
      aeadStates[socket.taskIdentifier] = AEADState(
        c2sKey: keys.c2sKey, s2cKey: keys.s2cKey, transcript: keys.transcript)
      assemblers[socket.taskIdentifier] = FramePacketAssembler()
    }
    let accept = try! Envelope.encode(.object([
      "t": .string("aead.accept"), "v": .int(1),
      "epk": .string(Base64URL.encode(pubR)),
      "n": .string(Base64URL.encode(nonceR)),
      "cr": .string(Base64URL.encode(keys.confirmResponder)),
    ]))
    socket.push(.string(accept))
  }

  private func openC2S(socket: SCHFakeSocket, encoded: String) -> String? {
    guard let state = lock.withLock({ aeadStates[socket.taskIdentifier] }),
          let decoded = Base64URL.decode(encoded) else { return nil }
    let raw = [UInt8](decoded)
    guard raw.count >= 25, raw[0] == 1 else { return nil }
    let counterBytes = Data(raw[1..<9])
    let ciphertext = Data(raw[9..<(raw.count - 16)])
    let tag = Data(raw[(raw.count - 16)..<raw.count])
    var aad = Data("dsh-remote-bridge/aead/v1".utf8)
    aad.append(state.transcript)
    aad.append(1)
    aad.append(counterBytes)
    guard let nonce = try? AES.GCM.Nonce(data: Data([0, 0, 0, 0]) + counterBytes),
          let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag),
          let plain = try? AES.GCM.open(box, using: SymmetricKey(data: state.c2sKey), authenticating: aad) else { return nil }
    return String(data: plain, encoding: .utf8)
  }

  private func pushSealed(_ socket: SCHFakeSocket, inner text: String) {
    let sealed: String? = lock.withLock {
      guard var state = aeadStates[socket.taskIdentifier] else { return nil }
      let counter = state.sendCounter
      state.sendCounter &+= 1
      aeadStates[socket.taskIdentifier] = state
      let counterBytes = withUnsafeBytes(of: counter.bigEndian) { Data($0) }
      var aad = Data("dsh-remote-bridge/aead/v1".utf8)
      aad.append(state.transcript)
      aad.append(2)
      aad.append(counterBytes)
      guard let nonce = try? AES.GCM.Nonce(data: Data([0, 0, 0, 0]) + counterBytes),
            let box = try? AES.GCM.seal(Data(text.utf8), using: SymmetricKey(data: state.s2cKey), nonce: nonce, authenticating: aad) else { return nil }
      var framed = Data([1])
      framed.append(counterBytes)
      framed.append(box.ciphertext)
      framed.append(box.tag)
      return try! Envelope.encode(.object(["t": .string("aead"), "d": .string(Base64URL.encode(framed))]))
    }
    socket.push(.string(sealed ?? text))
  }

  private func handleInner(socket: SCHFakeSocket, inner: String) {
    if inner.hasPrefix(#"{"t":"pkt","v":1,"#) {
      let json = decodeJSON(inner)
      let packetID = json["id"]?.stringValue ?? "?"
      let index = json["i"]?.intValue ?? -1
      let total = json["n"]?.intValue ?? -1
      lock.withLock {
        allPieces.append(inner)
        allEvents.append("piece:\(packetID):\(index)")
        packetTotals[packetID] = total
      }
      var assembledString: String?
      var hadError = false
      lock.lock()
      if let assembler = assemblers[socket.taskIdentifier] {
        do { assembledString = try assembler.accept(inner) }
        catch { hadError = true }
      }
      lock.unlock()
      if hadError {
        lock.withLock { assemblyErrorCount += 1 }
        return
      }
      if let complete = assembledString { handleComplete(socket: socket, text: complete) }
      return
    }
    handleComplete(socket: socket, text: inner)
  }

  private func handleComplete(socket: SCHFakeSocket, text: String) {
    let body = decodeJSON(text)
    let method = body["m"]?.stringValue ?? "?"
    let id = body["id"]?.intValue ?? -1
    lock.withLock {
      allEvents.append("complete:\(method)")
      allMethods.append(method)
      completedPayloads.append((method, body["p"] ?? .null))
      if method == ProtocolV1.Method.hello {
        allHelloCaps = body["p"]?.array("cap").compactMap(\.stringValue) ?? []
      }
    }
    let reply: JSONValue
    if method == ProtocolV1.Method.hello {
      var result: [String: JSONValue] = [
        "proto": .int(1), "minor": .int(23), "server": .string("dsh-remote-bridge"),
        "auth": .string(helloAuth),
        "capabilities": .array(helloCapabilities.map { .string($0) }),
      ]
      if let announcementOrigin {
        result["relay"] = .object(["origin": .string(announcementOrigin)])
      }
      reply = .object(result)
    } else {
      reply = .object(["ok": .bool(true)])
    }
    let envelope = try! Envelope.encode(.object([
      "t": .string("res"), "id": .int(id), "ok": .bool(true), "r": reply,
    ]))
    let hasAead = lock.withLock { aeadStates[socket.taskIdentifier] != nil }
    if hasAead { pushSealed(socket, inner: envelope) } else { socket.push(.string(envelope)) }
  }

}


private let schRouteA = "AAAAAAAAAAAAAAAAAAAAAA"

private func makeTestClient(
  config: BridgeConfiguration, hub: SCHFakeHub, relayTier: RelayTierPolicy = .inert
) -> BridgeClient {
  BridgeClient(
    configuration: config,
    log: EventLog(),
    requestTimeout: .seconds(5),
    relayTier: relayTier,
    sessionFactory: { URLSession(configuration: .ephemeral) },
    socketFactory: { request in hub.make(request: request) },
    upgradeCheckInterval: .seconds(60),
    secureOptions: SecureBridgeOptions(
      deviceID: nil, hostPublicKey: nil, hostIdentity: nil,
      securePinned: false, autoDiscoverPairing: false,
      trustStore: InMemoryHostTrustStore()))
}

@Suite("Negotiated uplink scheduler (§46.3)")
struct RelayUplinkSchedulerTests {
  private func makeIDGenerator() -> @Sendable () -> String {
    let counter = SCHBox<Int>(0)
    return {
      counter.update { $0 += 1 }
      return String(format: "uplinkid%012d", counter.get())
    }
  }

  @Test func rawPacketFormatEscapingAndAssemblerRoundTrip() throws {
    var scheduler = RelayUplinkScheduler(
      packetizeCharThreshold: 40, chunkByteBudget: 20, makePacketID: makeIDGenerator())
    let original = "{\"m\":\"x\",\"text\":\"" + String(repeating: "quote\" slash\\ newline\n bell\u{0001} 中文🙂 ", count: 6) + "\"}"
    try scheduler.enqueue(
      text: original, method: ProtocolV1.Method.sessionHistory,
      payload: .object([:]), isBusinessWrite: false)

    var pieces: [String] = []
    var lastFinishedFlags: [Bool] = []
    while let frame = scheduler.next() {
      pieces.append(frame.text)
      lastFinishedFlags.append(frame.finishedItem)
    }
    #expect(pieces.count >= 3 && pieces.count <= 256)
    #expect(lastFinishedFlags.last == true)
    #expect(lastFinishedFlags.dropLast().allSatisfy { !$0 })
    let dequeued = scheduler.next()
    #expect(dequeued == nil)

    let assembler = FramePacketAssembler()
    var completed: [String] = []
    for (index, piece) in pieces.enumerated() {
      #expect(piece.hasPrefix(#"{"t":"pkt","v":1,"#))
      let obj = try JSONSerialization.jsonObject(with: Data(piece.utf8)) as? [String: Any]
      let row = try #require(obj)
      #expect(row["t"] as? String == "pkt")
      #expect((row["v"] as? NSNumber)?.intValue == 1)
      #expect(row["e"] as? String == "raw")
      #expect(row["i"] as? Int == index)
      #expect(row["n"] as? Int == pieces.count)
      let id = try #require(row["id"] as? String)
      #expect((8...32).contains(id.count))
      #expect(id.range(of: "^[A-Za-z0-9_-]{8,32}$", options: .regularExpression) != nil)
      #expect(!(row["d"] as? String ?? "").isEmpty)
      if let done = try assembler.accept(piece) { completed.append(done) }
    }
    #expect(completed == [original])

    let short = #"{"t":"req","id":9,"m":"ping"}"#
    try scheduler.enqueue(
      text: short, method: "ping", payload: .object([:]), isBusinessWrite: false)
    let shortFrame = scheduler.next()
    #expect(shortFrame?.text == short)
    #expect(shortFrame?.finishedItem == true)
    let dequeuedShort = scheduler.next()
    #expect(dequeuedShort == nil)
  }

  @Test func atMostOneFragmentStreamActiveAndMaxBudgetFitsLimits() throws {
    var scheduler = RelayUplinkScheduler(
      packetizeCharThreshold: 40, chunkByteBudget: 20, makePacketID: makeIDGenerator())
    let bigA = "{\"body\":\"" + String(repeating: "alpha-123 ", count: 30) + "\"}"
    let bigB = "{\"body\":\"" + String(repeating: "beta-xyz🙂", count: 30) + "\"}"
    try scheduler.enqueue(
      text: bigA, method: ProtocolV1.Method.sessionHistory, payload: .object([:]), isBusinessWrite: false)
    try scheduler.enqueue(
      text: bigB, method: ProtocolV1.Method.sessionSnapshot, payload: .object([:]), isBusinessWrite: false)
    var pieces: [String] = []
    while let frame = scheduler.next() { pieces.append(frame.text) }

    let firstID = decodeJSON(pieces[0])["id"]?.stringValue
    let firstBIndex = pieces.firstIndex { decodeJSON($0)["id"]?.stringValue != firstID } ?? pieces.count
    let lastAIndex = pieces.lastIndex { decodeJSON($0)["id"]?.stringValue == firstID } ?? -1
    #expect(lastAIndex < firstBIndex)
    let assembler = FramePacketAssembler()
    var done: [String] = []
    for piece in pieces { if let value = try assembler.accept(piece) { done.append(value) } }
    #expect(Set(done) == Set([bigA, bigB]))
    #expect(done.count == 2)

    var prod = RelayUplinkScheduler()
    let huge = String(repeating: "z", count: ProtocolV1.maxFrameBytes - 128)
    try prod.enqueue(
      text: huge, method: ProtocolV1.Method.sessionHistoryDeep,
      payload: .object([:]), isBusinessWrite: false)
    var count = 0
    while let frame = prod.next() {
      count += 1
      #expect(frame.text.hasPrefix(#"{"t":"pkt","v":1,"#))
      #expect(frame.text.utf8.count < 64 * 1024)
    }
    #expect(count > 200 && count <= FramePacketAssembler.maxChunks)
  }

  @Test func shortCommandsInterleaveButBulkIDsAndSameSessionWritesStayOrdered() throws {
    var scheduler = RelayUplinkScheduler(
      packetizeCharThreshold: 40, chunkByteBudget: 20, makePacketID: makeIDGenerator())
    let u1 = UUID(), u2 = UUID(), u3 = UUID(), uShort = UUID()
    try scheduler.enqueue(
      ticketID: u1, text: String(repeating: "a", count: 200),
      method: ProtocolV1.Method.sessionPrompt, payload: .object(["sessionId": .string("S1")]), isBusinessWrite: true)
    try scheduler.enqueue(
      ticketID: u2, text: "short-after-s1",
      method: ProtocolV1.Method.sessionPrompt, payload: .object(["sessionId": .string("S1")]), isBusinessWrite: true)
    try scheduler.enqueue(
      ticketID: u3, text: String(repeating: "c", count: 120),
      method: ProtocolV1.Method.sessionPrompt, payload: .object(["sessionId": .string("S2")]), isBusinessWrite: true)
    try scheduler.enqueue(
      ticketID: uShort, text: "short-independent-s3",
      method: ProtocolV1.Method.sessionPrompt, payload: .object(["sessionId": .string("S3")]), isBusinessWrite: true)

    var out: [RelayUplinkScheduler.DequeuedFrame] = []
    while let f = scheduler.next() { out.append(f) }
    #expect(out.count == 10 + 1 + 6 + 1)
    let u1Positions = out.indices.filter { out[$0].ticketID == u1 }
    let u2Positions = out.indices.filter { out[$0].ticketID == u2 }
    let u3Positions = out.indices.filter { out[$0].ticketID == u3 }
    let uShortPos = try #require(out.firstIndex { $0.ticketID == uShort })

    let u1First = try #require(u1Positions.min())
    let u1Last = try #require(u1Positions.max())
    let u2First = try #require(u2Positions.min())
    let u3First = try #require(u3Positions.min())
    #expect(u1Last < u2First)
    #expect(out[u1Last].finishedItem)
    #expect(u1Last < u3First)
    #expect(u1First < uShortPos && uShortPos < u1Last)
  }

  @Test func heavyMixedLoadNeverExceedsPeerFragmentBudgetAndDropsNothing() throws {
    var scheduler = RelayUplinkScheduler(makePacketID: makeIDGenerator())
    var expected: Set<String> = []
    let methods = ["session.history.deep", "session.snapshot", "session.prompt", "session.list"]
    let writes = [false, false, true, false]
    for i in 0..<20 {
      let text = "{\"tag\":\"MSG\(i)\",\"body\":\"" + String(repeating: "z", count: 180_000 + i * 1000) + "\"}"
      expected.insert(text)
      let method = methods[i % methods.count]
      let payload: JSONValue = writes[i % 4]
        ? .object(["sessionId": .string("bulk-\(i)"), "text": .string(text)])
        : .object(["body": .string(text)])
      try scheduler.enqueue(text: text, method: method, payload: payload, isBusinessWrite: writes[i % 4])
    }
    for i in 0..<60 {
      let ping = "ping-short-\(i)"
      try scheduler.enqueue(text: ping, method: "ping", payload: .object([:]), isBusinessWrite: false)
      expected.insert(ping)
    }
    #expect(throws: StandaloneRelayError.self) {
      try scheduler.enqueue(
        text: String(repeating: "x", count: ProtocolV1.maxFrameBytes + 1),
        method: "session.prompt", payload: .object([:]), isBusinessWrite: true)
    }

    let assembler = FramePacketAssembler()
    var recovered: [String] = []
    struct OpenFrame { var nextIndex: Int; var chars: Int }
    var open: [String: OpenFrame] = [:]
    var openChars = 0
    var maxOpenIDs = 0
    var maxOpenChars = 0
    var steps = 0
    while let frame = scheduler.next() {
      steps += 1
      #expect(steps < 5_000)
      if frame.text.hasPrefix(#"{"t":"pkt","v":1,"#) {
        let row = decodeJSON(frame.text)
        let pid = try #require(row["id"]?.stringValue)
        let i = try #require(row["i"]?.intValue)
        let n = try #require(row["n"]?.intValue)
        let d = try #require(row["d"]?.stringValue)
        if i == 0 {
          #expect(open[pid] == nil)
          open[pid] = OpenFrame(nextIndex: 1, chars: d.count)
        } else {
          let prior = try #require(open[pid])
          #expect(prior.nextIndex == i)
          open[pid] = OpenFrame(nextIndex: i + 1, chars: prior.chars + d.count)
        }
        openChars = open.values.reduce(0) { $0 + $1.chars }
        maxOpenIDs = max(maxOpenIDs, open.count)
        maxOpenChars = max(maxOpenChars, openChars)
        #expect(open.count <= 8)
        #expect(openChars <= ProtocolV1.maxFrameBytes)
        if i == n - 1 { open[pid] = nil }
      }
      if let complete = try assembler.accept(frame.text) { recovered.append(complete) }
    }
    #expect(open.isEmpty)
    #expect(maxOpenIDs == 1)
    #expect(maxOpenChars <= ProtocolV1.maxFrameBytes)
    #expect(recovered.count == expected.count)
    #expect(Set(recovered) == expected)
  }

  @Test func lowPriorityBulkGetsBoundedShareAndShortCommandsKeepFlowing() throws {
    var scheduler = RelayUplinkScheduler(makePacketID: makeIDGenerator())
    let bulkText = "{\"data\":\"" + String(repeating: "b", count: 3 * 1024 * 1024) + "\"}"
    try scheduler.enqueue(
      text: bulkText, method: "session.list", payload: .object([:]), isBusinessWrite: false)
    for i in 0..<300 {
      try scheduler.enqueue(
        text: "prompt-\(i)", method: ProtocolV1.Method.sessionPrompt,
        payload: .object(["sessionId": .string("s-\(i)")]), isBusinessWrite: true)
    }
    let assembler = FramePacketAssembler()
    var bulkDone = false
    var shortsCompleted = 0
    var framesUntilBulkDone = 0
    while !bulkDone {
      let dequeued = scheduler.next()
      let frame = try #require(dequeued)
      framesUntilBulkDone += 1
      if let complete = try assembler.accept(frame.text) {
        if complete == bulkText { bulkDone = true }
        else { shortsCompleted += 1 }
      }
      #expect(framesUntilBulkDone < 2_000)
    }
    #expect(bulkDone)
    #expect(shortsCompleted > 50)
    var totalPiecesRemaining = 0
    while scheduler.next() != nil { totalPiecesRemaining += 1; #expect(totalPiecesRemaining < 5_000) }
    #expect(totalPiecesRemaining == 300 - shortsCompleted)
  }

  @Test func idleLaneWakeAfterLongTrafficDoesNotCauseMonopolyOrStarvation() throws {
    var scheduler = RelayUplinkScheduler(
      packetizeCharThreshold: 1_000, chunkByteBudget: 50, makePacketID: makeIDGenerator())
    var drainedI = 0
    for round in 0..<15 { // batches stay below the 512 pending-item safety cap
      for i in 0..<200 {
        try scheduler.enqueue(
          text: "i-\(round)-\(i)", method: ProtocolV1.Method.sessionPrompt,
          payload: .object(["sessionId": .string("i-\(round)-\(i)")]), isBusinessWrite: true)
      }
      while scheduler.next() != nil { drainedI += 1 }
    }
    #expect(drainedI == 3_000)

    for i in 0..<40 {
      try scheduler.enqueue(
        text: "i2-\(i)", method: ProtocolV1.Method.sessionPrompt,
        payload: .object(["sessionId": .string("i2-\(i)")]), isBusinessWrite: true)
      try scheduler.enqueue(
        text: "b2-\(i)", method: "session.list",
        payload: .object([:]), isBusinessWrite: false)
    }
    var laneSeq: [Character] = []
    for _ in 0..<16 {
      let dequeued = scheduler.next()
      let f = try #require(dequeued)
      laneSeq.append(f.text.hasPrefix("i2-") ? "I" : "B")
    }
    #expect(laneSeq.contains("B") && laneSeq.contains("I"))
    let bPos = try #require(laneSeq.firstIndex(of: "B"))
    #expect(bPos <= 8)
    while scheduler.next() != nil {} // drain phase 2 so background lane is empty for the next wake

    for i in 0..<400 {
      try scheduler.enqueue(
        text: "i3-\(i)", method: ProtocolV1.Method.sessionPrompt,
        payload: .object(["sessionId": .string("i3-\(i)")]), isBusinessWrite: true)
    }
    for _ in 0..<200 { _ = scheduler.next() } // leaves 200 I items still queued
    let bWake = UUID()
    try scheduler.enqueue(
      ticketID: bWake, text: "wake-b", method: "session.list",
      payload: .object([:]), isBusinessWrite: false)
    var bArrivedWithin = 0
    for step in 1...10 {
      let dequeued = scheduler.next()
      let f = try #require(dequeued)
      if f.ticketID == bWake { bArrivedWithin = step; break }
    }
    #expect(bArrivedWithin > 0 && bArrivedWithin <= 9)
    #expect(scheduler.pendingItemCount > 0) // I backlog was non-empty throughout
  }

  @Test func strideFairnessAndControlBurstBoundPreventStarvation() throws {
    // Short unfragmented items across all four non-control lanes exercise WRR weights.
    var scheduler = RelayUplinkScheduler(
      packetizeCharThreshold: 1_000, chunkByteBudget: 20, makePacketID: makeIDGenerator())
    for i in 0..<80 {
      try scheduler.enqueue(
        text: String(repeating: "I", count: 20), method: "session.prompt",
        payload: .object(["sessionId": .string("i-\(i)")]), isBusinessWrite: true)
      try scheduler.enqueue(
        text: String(repeating: "R", count: 20), method: "terminal.output",
        payload: .object([:]), isBusinessWrite: false)
      try scheduler.enqueue(
        text: String(repeating: "H", count: 20), method: "session.history",
        payload: .object([:]), isBusinessWrite: false)
      try scheduler.enqueue(
        text: String(repeating: "B", count: 20), method: "session.list",
        payload: .object([:]), isBusinessWrite: false)
    }
    var laneChars: [String] = []
    for _ in 0..<160 {
      let dequeued = scheduler.next()
      let frame = try #require(dequeued)
      laneChars.append(String(frame.text.first ?? "?"))
    }
    let first16 = Dictionary(grouping: laneChars.prefix(16), by: { $0 })
    #expect(first16.mapValues(\.count) == ["I": 8, "R": 4, "H": 3, "B": 1])
    let bPositions = laneChars.indices.filter { laneChars[$0] == "B" }
    #expect(bPositions.count >= 9)
    let gaps = zip(bPositions.dropFirst(), bPositions).map { $0 - $1 - 1 }
    #expect((gaps.max() ?? 99) <= 15)

    var mixed = RelayUplinkScheduler(
      packetizeCharThreshold: 50, chunkByteBudget: 20, makePacketID: makeIDGenerator())
    var controlTickets: Set<UUID> = []
    for i in 0..<40 {
      let ticket = UUID()
      controlTickets.insert(ticket)
      try mixed.enqueue(
        ticketID: ticket, text: "ping-\(i)", method: "ping",
        payload: .object([:]), isBusinessWrite: false)
    }
    for i in 0..<10 {
      try mixed.enqueue(
        text: String(repeating: "b\(i % 10)", count: 200), method: "session.list",
        payload: .object([:]), isBusinessWrite: false)
    }
    var window: [Bool] = []
    for _ in 0..<60 {
      if let f = mixed.next() { window.append(controlTickets.contains(f.ticketID)) }
    }
    #expect(window.filter { $0 }.count == 40)
    #expect(window.contains(false))
    var run = 0, maxRun = 0
    for isControl in window {
      run = isControl ? run + 1 : 0
      maxRun = max(maxRun, run)
    }
    #expect(maxRun <= 8)
  }

  @Test func schedulerRejectsOversizeBeforeEnqueue() {
    var scheduler = RelayUplinkScheduler(maxFrameBytes: 100)
    #expect(throws: StandaloneRelayError.self) {
      try scheduler.enqueue(
        text: String(repeating: "x", count: 101), method: "session.prompt",
        payload: .object([:]), isBusinessWrite: true)
    }
    #expect(scheduler.pendingItemCount == 0)
  }
}

@Suite("BridgeClient standalone behavior (§46.2 / §46.3)")
struct BridgeClientStandaloneTests {
  private let publicOrigin = "wss://relay.example.org:8848"

  private func makeBinding(route: String = schRouteA) throws -> StandaloneRelayBinding {
    try #require(StandaloneRelayBinding(publicOrigin: publicOrigin, routeId: route))
  }

  @Test func capabilitiesRouteHeaderGrantSuppressionAndAutoScheduling() async throws {
    let binding = try makeBinding()
    let deviceToken = "device-token-standalone-xyz"
    let hub = SCHFakeHub()
    hub.expectedRouteId = binding.routeId
    hub.enforceRouteHeader = true
    hub.allowedSecrets = [BridgeAeadSession.tokenHash(deviceToken)]
    hub.helloCapabilities = [
      ProtocolV1.framePacketCapability, ProtocolV1.relayScheduleCapability,
      BridgeClient.relayTierCapability,
    ]
    hub.announcementOrigin = "wss://8957f5eb13560cdc.relay.chatwithai.icu"

    let followsCalls = SCHBox(0), grantCalls = SCHBox(0)
    let tierPolicy = RelayTierPolicy(
      follows: { followsCalls.update { $0 += 1 }; return true },
      grant: { grantCalls.update { $0 += 1 }; return "header.payload.sig" })
    let config = BridgeConfiguration(
      origin: binding.originURL, token: deviceToken, standalone: binding)
    let client = makeTestClient(config: config, hub: hub, relayTier: tierPolicy)
    defer { Task { await client.stop() } }

    await client.start()
    let live = await waitUntil {
      if case .live(let paired) = await client.state() { return paired }
      return false
    }
    #expect(live)
    #expect(hub.snapshotHelloCaps().contains(ProtocolV1.framePacketCapability))
    #expect(hub.snapshotHelloCaps().contains(ProtocolV1.relayScheduleCapability))

    try? await Task.sleep(for: .milliseconds(100))
    #expect(followsCalls.get() == 0 && grantCalls.get() == 0)
    #expect(!hub.snapshotMethods().contains("relay.grant"))

    await client.reconnectNow(reason: "test standalone epoch")
    let twoHellos = await waitUntil {
      guard hub.snapshotMethods().filter({ $0 == ProtocolV1.Method.hello }).count >= 2 else { return false }
      if case .live(let paired) = await client.state() { return paired }
      return false
    }
    #expect(twoHellos)
    for req in hub.snapshotRequests() {
      #expect(req.url?.scheme == "wss")
      #expect(req.url?.host == "relay.example.org")
      #expect(req.url?.port == 8848)
      #expect(req.url?.path == "/ios/v1")
      #expect(req.url?.query == nil && req.url?.fragment == nil)
      #expect(req.httpMethod == "GET")
      #expect(req.value(forHTTPHeaderField: "X-Whale-Route") == binding.routeId)
      #expect(req.value(forHTTPHeaderField: "Authorization") == nil)
    }

    let bigText = String(repeating: "payload-块🙂", count: 120_000) // ~1.7 MB -> ~35 fragments
    let historyTask = Task {
      try await client.request(
        ProtocolV1.Method.sessionHistoryDeep, payload: .object(["text": .string(bigText)]))
    }
    let promptTask = Task {
      try await client.request(
        ProtocolV1.Method.sessionPrompt,
        payload: .object(["sessionId": .string("s-1"), "text": .string("short-prompt")]))
    }
    _ = try await historyTask.value
    _ = try await promptTask.value

    #expect(hub.assemblyErrors() == 0)
    let pieces = hub.snapshotPieces()
    #expect(pieces.count >= 3)
    for piece in pieces {
      #expect(piece.hasPrefix(#"{"t":"pkt","v":1,"#))
      #expect(decodeJSON(piece)["e"]?.stringValue == "raw")
    }
    let historyComplete = hub.snapshotCompletedPayloads().first { $0.method == ProtocolV1.Method.sessionHistoryDeep }
    #expect(historyComplete?.payload.string("text") == bigText)

    let events = hub.snapshotEvents()
    let promptPos = try #require(events.firstIndex(of: "complete:\(ProtocolV1.Method.sessionPrompt)"))
    let packetIDs = Set(pieces.compactMap { decodeJSON($0)["id"]?.stringValue })
    #expect(packetIDs.count == 1)
    let pid = try #require(packetIDs.first)
    let n = decodeJSON(pieces[0])["n"]?.intValue ?? 0
    let lastPiecePos = try #require(events.firstIndex(of: "piece:\(pid):\(n - 1)"))
    #expect(promptPos < lastPiecePos)
    let stillLive = await client.state().isLive
    #expect(stillLive)
  }

  @Test func legacyOrUnnegotiatedHostNeverReceivesUplinkPackets() async throws {
    let deviceToken = "legacy-device-token"
    let legacyHub = SCHFakeHub()
    legacyHub.allowedSecrets = [BridgeAeadSession.tokenHash(deviceToken)]
    legacyHub.helloCapabilities = [ProtocolV1.framePacketCapability, ProtocolV1.relayScheduleCapability]
    let legacyConfig = BridgeConfiguration(origin: URL(string: publicOrigin)!, token: deviceToken)
    let legacyClient = makeTestClient(config: legacyConfig, hub: legacyHub)
    defer { Task { await legacyClient.stop() } }
    await legacyClient.start()
    let legacyLive = await waitUntil { await legacyClient.state().isLive }
    #expect(legacyLive)
    #expect(!legacyHub.snapshotHelloCaps().contains(ProtocolV1.relayScheduleCapability))
    let big = String(repeating: "l", count: 150_000)
    _ = try await legacyClient.request(
      ProtocolV1.Method.sessionHistoryDeep, payload: .object(["text": .string(big)]))
    #expect(legacyHub.snapshotPieces().isEmpty)
    #expect(legacyHub.snapshotCompletedPayloads().contains { $0.method == ProtocolV1.Method.sessionHistoryDeep })
    #expect(legacyHub.snapshotRequests().allSatisfy { $0.value(forHTTPHeaderField: "X-Whale-Route") == nil })

    let binding = try makeBinding()
    let sHub = SCHFakeHub()
    sHub.expectedRouteId = binding.routeId
    sHub.enforceRouteHeader = true
    sHub.allowedSecrets = [BridgeAeadSession.tokenHash(deviceToken)]
    sHub.helloCapabilities = [ProtocolV1.framePacketCapability]
    let sConfig = BridgeConfiguration(origin: binding.originURL, token: deviceToken, standalone: binding)
    let sClient = makeTestClient(config: sConfig, hub: sHub)
    defer { Task { await sClient.stop() } }
    await sClient.start()
    let sLive = await waitUntil { await sClient.state().isLive }
    #expect(sLive)
    #expect(sHub.snapshotHelloCaps().contains(ProtocolV1.relayScheduleCapability))
    _ = try await sClient.request(
      ProtocolV1.Method.sessionHistoryDeep, payload: .object(["text": .string(big)]))
    #expect(sHub.snapshotPieces().isEmpty)
    let sStillLive = await sClient.state().isLive
    #expect(sStillLive)
    let currentOrigin = await sClient.currentConnectionOrigin()
    #expect(currentOrigin == binding.originURL)
    #expect(sHub.socketCount() == 1)
  }

  @Test func standaloneForcesAEADOnLANProbeWithoutRouteHeader() async throws {
    let binding = try makeBinding()
    let deviceToken = "device-token-for-lan-check"
    let hub = SCHFakeHub()
    hub.expectedRouteId = binding.routeId
    hub.enforceRouteHeader = true
    hub.allowedSecrets = [BridgeAeadSession.tokenHash(deviceToken)]
    hub.helloCapabilities = [ProtocolV1.Method.sessionList]
    let config = BridgeConfiguration(
      origin: binding.originURL, token: deviceToken, standalone: binding)
    let client = makeTestClient(config: config, hub: hub)
    defer { Task { await client.stop() } }
    await client.start()
    let live = await waitUntil { await client.state().isLive }
    #expect(live)

    let lanCandidate = try #require(RouteCandidate.legacyDirect(origin: URL(string: "ws://192.168.40.20:19395")!))
    let result = await client.probeDirectForTesting(lanCandidate, token: deviceToken, commit: false)
    #expect(result.failureClass == nil)
    #expect(!result.connectedPlaintext)
    #expect(hub.aeadHiCount() >= 2)
    #expect(hub.lanRouteViolations() == 0)
  }

  @Test func invalidOrMismatchedStandaloneBindingOpensZeroSockets() async {
    let hub = SCHFakeHub()
    let binding = try! makeBinding()
    var blocked = BridgeConfiguration(origin: binding.originURL, token: "tok", standalone: binding)
    blocked.bindingBlocked = true
    let client = makeTestClient(config: blocked, hub: hub)
    await client.start()
    let blockedFailed = await client.state().isFailedForTest
    #expect(blockedFailed)
    #expect(hub.socketCount() == 0)

    let mismatchConfig = BridgeConfiguration(
      origin: URL(string: "wss://other.example.org")!, token: "tok", standalone: binding)
    let mismatchClient = makeTestClient(config: mismatchConfig, hub: hub)
    await mismatchClient.start()
    let mismatchFailed = await mismatchClient.state().isFailedForTest
    #expect(mismatchFailed)
    #expect(hub.socketCount() == 0)
  }

  @Test func pre101RouteFailuresStopWithoutRetryOrOfficialFallback() async {
    let cases: [(Int, StandaloneRelayFailure)] = [
      (400, .routeRequired), (404, .unknownRoute), (421, .originMismatch),
    ]
    for (status, expected) in cases {
      let binding = try! makeBinding()
      let hub = SCHFakeHub()
      hub.pre101FailureStatus = status
      let signalsBox = SCHBox<[LinkFailure]>([])
      let config = BridgeConfiguration(
        origin: binding.originURL, token: "device-token", standalone: binding)
      let client = makeTestClient(config: config, hub: hub)
      let collector = Task {
        let stream = await client.signals()
        for await signal in stream {
          if case .linkFailure(let failure) = signal { signalsBox.update { $0.append(failure) } }
        }
      }
      await client.start()
      let failed = await waitUntil {
        if case .failed = await client.state() { return true }
        return false
      }
      #expect(failed, "expected immediate .failed for HTTP \(status)")
      try? await Task.sleep(for: .milliseconds(120))
      #expect(hub.socketCount() == 1, "non-address failure must not redial or cycle addresses")
      #expect(hub.snapshotRequests().allSatisfy { $0.url?.host == "relay.example.org" })
      #expect(signalsBox.get().contains { $0.standaloneFailure == expected })
      collector.cancel()
      await client.stop()
    }
  }

  @Test func pairingBootstrapHandshakeStaysOnStandaloneEntryEvenWithLANHint() async {
    let binding = try! makeBinding()
    let bootstrap = "one-time-bootstrap-token-xyz"
    let hub = SCHFakeHub()
    hub.expectedRouteId = binding.routeId
    hub.enforceRouteHeader = true
    hub.allowedSecrets = [bootstrap]
    hub.helloAuth = "unpaired"
    hub.helloCapabilities = [ProtocolV1.clientCapability]
    let config = BridgeConfiguration(
      origin: binding.originURL, token: nil,
      lanOrigin: URL(string: "ws://192.168.1.77:19395"),
      standalone: binding)
    let client = makeTestClient(config: config, hub: hub)
    await client.setPairingBootstrapToken(bootstrap)
    defer { Task { await client.stop() } }
    await client.start()
    let liveUnpaired = await waitUntil {
      if case .live(let paired) = await client.state() { return !paired }
      return false
    }
    #expect(liveUnpaired)
    #expect(!hub.snapshotRequests().isEmpty)
    #expect(hub.snapshotRequests().allSatisfy { $0.url?.host == "relay.example.org" && $0.value(forHTTPHeaderField: "X-Whale-Route") == binding.routeId })
  }
}

private extension LinkState {
  var isFailedForTest: Bool {
    if case .failed = self { return true }
    return false
  }
}
