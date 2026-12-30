import CryptoKit
import Foundation
import Testing
@testable import RemoteKit

private typealias SWSMessage = URLSessionWebSocketTask.Message
private typealias SWSCloseCode = URLSessionWebSocketTask.CloseCode

private struct SBClosedError: Error {}

private final class SBBridgeSocket: BridgeSocket, @unchecked Sendable {
  let taskIdentifier: Int
  private let lock = NSLock()
  private var storedMaxSize = 0
  private var storedCloseCode: SWSCloseCode = .invalid
  private var storedCloseReason: Data?
  private var storedResponse: URLResponse?
  private var inbox: [SWSMessage] = []
  private var failure: Error?
  private var waiters: [CheckedContinuation<SWSMessage, any Error>] = []
  private var texts: [String] = []
  private var binaries: [Data] = []
  private var didCancel = false
  var onSend: ((SBBridgeSocket, SWSMessage) -> Void)?

  init(taskIdentifier: Int) { self.taskIdentifier = taskIdentifier }

  var maximumMessageSize: Int {
    get { lock.lock(); defer { lock.unlock() }; return storedMaxSize }
    set { lock.lock(); storedMaxSize = newValue; lock.unlock() }
  }
  var closeCode: SWSCloseCode { lock.lock(); defer { lock.unlock() }; return storedCloseCode }
  var closeReason: Data? { lock.lock(); defer { lock.unlock() }; return storedCloseReason }
  var response: URLResponse? {
    get { lock.lock(); defer { lock.unlock() }; return storedResponse }
    set { lock.lock(); storedResponse = newValue; lock.unlock() }
  }
  var wasCancelled: Bool { lock.lock(); defer { lock.unlock() }; return didCancel }
  var sentStrings: [String] { lock.lock(); defer { lock.unlock() }; return texts }
  var sentData: [Data] { lock.lock(); defer { lock.unlock() }; return binaries }

  func resume() {}

  func cancel(with closeCode: SWSCloseCode, reason: Data?) {
    lock.lock()
    if !didCancel {
      didCancel = true; storedCloseCode = closeCode; storedCloseReason = reason
    }
    lock.unlock()
    finish(SBClosedError())
  }

  func dropFromNetwork() { finish(URLError(.networkConnectionLost)) }

  func finish(_ error: Error) {
    lock.lock()
    if failure != nil { lock.unlock(); return }
    failure = error
    let pendingWaiters = waiters; waiters.removeAll()
    lock.unlock()
    for waiter in pendingWaiters { waiter.resume(throwing: error) }
  }

  func push(_ message: SWSMessage) {
    lock.lock()
    if failure != nil { lock.unlock(); return }
    let waiter = waiters.isEmpty ? nil : waiters.removeFirst()
    if waiter == nil { inbox.append(message) }
    lock.unlock()
    waiter?.resume(returning: message)
  }

  func send(_ message: SWSMessage) async throws {
    let hook: ((SBBridgeSocket, SWSMessage) -> Void)? = try lock.withLock {
      if didCancel || failure != nil { throw failure ?? SBClosedError() }
      switch message {
      case .string(let text): texts.append(text)
      case .data(let data): binaries.append(data)
      @unknown default: break
      }
      return onSend
    }
    hook?(self, message)
  }

  func receive() async throws -> SWSMessage {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<SWSMessage, any Error>) in
      var immediate: Result<SWSMessage, any Error>?
      lock.lock()
      if !inbox.isEmpty { immediate = .success(inbox.removeFirst()) }
      else if let failure { immediate = .failure(failure) }
      else { waiters.append(continuation) }
      lock.unlock()
      if let immediate { continuation.resume(with: immediate) }
    }
  }
}

private struct SBSoftwareSigner: DeviceSigner {
  let key: P256.Signing.PrivateKey
  var kind: DeviceSignerKind { .software }
  func publicKeySPKI() throws -> Data { key.publicKey.derRepresentation }
  func sign(_ message: Data) throws -> Data { try key.signature(for: message).rawRepresentation }
}

private enum SBHandshakeFault {
  case none
  case corruptServerConfirm
  case closeOnFlight1
}

private struct SBRequestContext: @unchecked Sendable {
  let socket: SBBridgeSocket
  let conn: SBConnState
  let id: Int
  let method: String
  let payload: JSONValue

  func reply(result: JSONValue, ok: Bool = true) {
    guard let codec = conn.hostCodec() else { return }
    var obj: [String: JSONValue] = ["t": .string("res"), "id": .int(id), "ok": .bool(ok)]
    if ok { obj["r"] = result }
    else { obj["e"] = .object(["code": .string("refused"), "msg": .string("refused")]) }
    do { socket.push(.data(try codec.sealJSON(.object(obj)))) } catch {}
  }
}

private final class SBHostSim: @unchecked Sendable {
  let hostKey: P256.Signing.PrivateKey
  let devicePublicKeySPKI: Data
  let auth: String
  let capabilities: [String]
  let includeCapabilitiesKey: Bool
  let refusalCode: String?
  let fault: SBHandshakeFault
  let onRequest: (@Sendable (SBRequestContext) -> Void)?

  var spki: Data { hostKey.publicKey.derRepresentation }
  var publicKeyB64: String { Base64URL.encode(spki) }
  var identity: String { Base64URL.encode(Data(SHA256.hash(data: spki))) }

  init(
    hostKey: P256.Signing.PrivateKey = P256.Signing.PrivateKey(),
    devicePublicKeySPKI: Data,
    auth: String = "paired",
    capabilities: [String] = [ProtocolV1.clientCapability, ProtocolV1.secureSessionCapability, ProtocolV1.transportRendezvousCapability],
    includeCapabilitiesKey: Bool = true,
    refusalCode: String? = nil,
    fault: SBHandshakeFault = .none,
    onRequest: (@Sendable (SBRequestContext) -> Void)? = nil
  ) {
    self.hostKey = hostKey; self.devicePublicKeySPKI = devicePublicKeySPKI
    self.auth = auth; self.capabilities = capabilities
    self.includeCapabilitiesKey = includeCapabilitiesKey; self.refusalCode = refusalCode; self.fault = fault
    self.onRequest = onRequest
  }

  func helloReplyData(id: Int) -> String {
    if let refusalCode {
      return (try? Envelope.encode(.object([
        "t": .string("res"), "id": .int(id), "ok": .bool(false),
        "e": .object(["code": .string(refusalCode), "msg": .string(refusalCode)]),
      ]))) ?? "{}"
    }
    var r: [String: JSONValue] = [
      "proto": .int(ProtocolV1.proto), "minor": .int(23), "server": .string("sb-fake-host"),
      "auth": .string(auth),
    ]
    if includeCapabilitiesKey { r["capabilities"] = .array(capabilities.map { .string($0) }) }
    r["transport"] = .object(["hostIdentity": .string(identity)])
    return (try? Envelope.encode(.object(["t": .string("res"), "id": .int(id), "ok": .bool(true), "r": .object(r)]))) ?? "{}"
  }

  func handle(_ socket: SBBridgeSocket, _ message: SWSMessage, _ conn: SBConnState) {
    switch message {
    case .string(let text):
      guard let obj = JSONValue.parse(text), let kind = obj.string("t") else {
        conn.recordPlaintext(method: "<undecodable>"); return
      }
      if kind == "req" {
        let method = obj.string("m") ?? ""
        let id = obj["id"]?.intValue ?? 0
        if method == ProtocolV1.Method.hello {
          let caps = obj["p"]?.array("cap").compactMap(\.stringValue) ?? []
          conn.recordHello(capabilities: caps)
          socket.push(.string(helloReplyData(id: id)))
        } else {
          conn.recordPlaintext(method: method)
          let reply = (try? Envelope.encode(.object(["t": .string("res"), "id": .int(id), "ok": .bool(true), "r": .object(["legacy": .bool(true)])]))) ?? "{}"
          socket.push(.string(reply))
        }
      } else if kind == "ping" {
        conn.recordPlaintext(method: "ping")
      }
    case .data(let data):
      guard data.count >= 6, data.prefix(4) == SecureSessionSpec.magic else {
        conn.recordPlaintext(method: "<non-wsec-binary>"); return
      }
      let msgType = data[data.startIndex + 5]
      if msgType == SecureSessionSpec.msgFlight1 {
        handleFlight1(data, socket: socket, conn: conn)
      } else if msgType == SecureSessionSpec.msgFlight3 {
        handleFlight3(data, socket: socket, conn: conn)
      } else if msgType == SecureSessionSpec.msgEncryptedRecord {
        handleRecord(data, socket: socket, conn: conn)
      }
    @unknown default: conn.recordPlaintext(method: "<unknown-kind>")
    }
  }

  private func handleFlight1(_ data: Data, socket: SBBridgeSocket, conn: SBConnState) {
    conn.bumpFlight1()
    if fault == .closeOnFlight1 {
      socket.cancel(with: (SWSCloseCode(rawValue: SecureSessionSpec.closePolicyViolation) ?? .policyViolation), reason: nil)
      return
    }
    do {
      let f1 = try SecureSessionPrimitives.parseFlight1(data)
      let ephS = P256.KeyAgreement.PrivateKey()
      let hostPoint = ephS.publicKey.x963Representation
      let nonceS = Data((0..<32).map { _ in UInt8.random(in: UInt8.min...UInt8.max) })
      let z = try SecureSessionPrimitives.computeP256ECDHZ(privateKey: ephS, peerPoint: f1.clientEphPoint)
      let transcript = try SecureSessionPrimitives.computeSecureTranscript(
        hostIdentityDigest: Data(SHA256.hash(data: spki)),
        deviceId: f1.deviceId, nonceC: f1.nonceC, nonceS: nonceS,
        clientEphPoint: f1.clientEphPoint, hostEphPoint: hostPoint,
        devicePublicKeySPKI: devicePublicKeySPKI)
      let derived = try SecureSessionPrimitives.deriveSecureSessionKeys(
        z: z, nonceC: f1.nonceC, nonceS: nonceS, transcriptHash: transcript.transcriptHash)
      let serverMsg = try SecureSessionPrimitives.serverAuthMessage(transcriptHash: transcript.transcriptHash)
      let sig = try hostKey.signature(for: serverMsg).rawRepresentation
      var confirm = try SecureSessionPrimitives.computeServerConfirm(kConfirmS: derived.kConfirmS, transcriptHash: transcript.transcriptHash)
      if fault == .corruptServerConfirm, !confirm.isEmpty { confirm[confirm.count - 1] ^= 0x01 }
      var flight2 = Data([0x57, 0x53, 0x45, 0x43, SecureSessionSpec.version, SecureSessionSpec.msgServerHello])
      flight2.append(nonceS); flight2.append(hostPoint); flight2.append(sig); flight2.append(confirm)
      conn.saveHandshake(transcriptHash: transcript.transcriptHash, sessionId: transcript.sessionId, keys: derived)
      socket.push(.data(flight2))
    } catch {
      conn.recordError("flight1 failed")
      socket.cancel(with: (SWSCloseCode(rawValue: SecureSessionSpec.closePolicyViolation) ?? .policyViolation), reason: nil)
    }
  }

  private func handleFlight3(_ data: Data, socket: SBBridgeSocket, conn: SBConnState) {
    conn.bumpFlight3()
    do {
      guard let handshakeData = conn.pendingHandshakeData() else { throw SBClosedError() }
      _ = try SecureSessionPrimitives.verifyFlight3(
        data, devicePublicKeySPKI: devicePublicKeySPKI,
        transcriptHash: handshakeData.transcriptHash, kConfirmC: handshakeData.keys.kConfirmC)
      let codec = try SecureRecordCodec(role: .host, sessionId: handshakeData.sessionId, keys: handshakeData.keys)
      conn.activate(codec: codec)
    } catch {
      conn.recordError("flight3 failed")
      socket.cancel(with: (SWSCloseCode(rawValue: SecureSessionSpec.closePolicyViolation) ?? .policyViolation), reason: nil)
    }
  }

  private func handleRecord(_ data: Data, socket: SBBridgeSocket, conn: SBConnState) {
    guard let codec = conn.hostCodec() else {
      conn.recordPlaintext(method: "<record-before-active>"); return
    }
    do {
      let inner = try codec.open(data)
      if inner.string("t") == "pong" {
        let ts = inner["ts"]?.doubleValue ?? 0
        conn.recordPong(ts)
        return
      }
      guard inner.string("t") == "req", let id = inner["id"]?.intValue, let method = inner.string("m") else {
        conn.recordError("unexpected inner record"); return
      }
      let payload = inner["p"] ?? .null
      conn.recordInnerRequest(id: id, method: method)
      let ctx = SBRequestContext(socket: socket, conn: conn, id: id, method: method, payload: payload)
      if let onRequest { onRequest(ctx) }
      else { ctx.reply(result: .object(["method": .string(method), "okEcho": .bool(true)])) }
    } catch {
      conn.recordError("record open failed")
    }
  }

  func pushEvent(_ socket: SBBridgeSocket, conn: SBConnState, seq: Int, topic: String, payload: JSONValue) throws {
    guard let codec = conn.hostCodec() else { throw SBClosedError() }
    let frame = try codec.sealJSON(.object(["t": .string("ev"), "seq": .int(seq), "m": .string(topic), "p": payload]))
    socket.push(.data(frame))
  }

  func pushPing(_ socket: SBBridgeSocket, conn: SBConnState, ts: Double) throws {
    guard let codec = conn.hostCodec() else { throw SBClosedError() }
    let frame = try codec.sealJSON(.object(["t": .string("ping"), "ts": .double(ts)]))
    socket.push(.data(frame))
  }
}

private struct SBInnerRequest: Equatable {
  let id: Int
  let method: String
}

private final class SBConnState: @unchecked Sendable {
  struct PendingHandshake {
    let transcriptHash: Data
    let sessionId: String
    let keys: SecureSessionDerivedKeys
  }

  private let lock = NSLock()
  private var helloCaps: [String] = []
  private var flight1 = 0
  private var flight3 = 0
  private var transcriptHash: Data?
  private var pendingSessionId: String?
  private var pendingKeys: SecureSessionDerivedKeys?
  private var activeCodec: SecureRecordCodec?
  private var innerReqs: [SBInnerRequest] = []
  private var innerMethods: [String] = []
  private var plaintextMethods: [String] = []
  private var pongs: [Double] = []
  private var errors: [String] = []

  func recordHello(capabilities: [String]) { lock.lock(); helloCaps = capabilities; lock.unlock() }
  func recordPlaintext(method: String) { lock.lock(); plaintextMethods.append(method); lock.unlock() }
  func bumpFlight1() { lock.lock(); flight1 += 1; lock.unlock() }
  func bumpFlight3() { lock.lock(); flight3 += 1; lock.unlock() }
  func saveHandshake(transcriptHash: Data, sessionId: String, keys: SecureSessionDerivedKeys) {
    lock.lock()
    self.transcriptHash = transcriptHash; pendingSessionId = sessionId; pendingKeys = keys
    lock.unlock()
  }
  func pendingHandshakeData() -> PendingHandshake? {
    lock.lock(); defer { lock.unlock() }
    guard let transcriptHash, let pendingSessionId, let pendingKeys else { return nil }
    return PendingHandshake(transcriptHash: transcriptHash, sessionId: pendingSessionId, keys: pendingKeys)
  }
  func activate(codec: SecureRecordCodec) { lock.lock(); activeCodec = codec; lock.unlock() }
  func hostCodec() -> SecureRecordCodec? { lock.lock(); defer { lock.unlock() }; return activeCodec }
  func recordInnerRequest(id: Int, method: String) {
    lock.lock()
    innerReqs.append(SBInnerRequest(id: id, method: method)); innerMethods.append(method)
    lock.unlock()
  }
  func recordPong(_ ts: Double) { lock.lock(); pongs.append(ts); lock.unlock() }
  func recordError(_ message: String) { lock.lock(); errors.append(message); lock.unlock() }

  var helloCapabilities: [String] { lock.lock(); defer { lock.unlock() }; return helloCaps }
  var flight1Count: Int { lock.lock(); defer { lock.unlock() }; return flight1 }
  var flight3Count: Int { lock.lock(); defer { lock.unlock() }; return flight3 }
  var innerRequests: [SBInnerRequest] { lock.lock(); defer { lock.unlock() }; return innerReqs }
  var innerRequestMethods: [String] { lock.lock(); defer { lock.unlock() }; return innerMethods }
  var plaintextBusinessMethods: [String] { lock.lock(); defer { lock.unlock() }; return plaintextMethods }
  var pongTimestamps: [Double] { lock.lock(); defer { lock.unlock() }; return pongs }
  var errorMessages: [String] { lock.lock(); defer { lock.unlock() }; return errors }
  var sessionId: String? { lock.lock(); defer { lock.unlock() }; return activeCodec?.sessionId }
}

private final class SBHub: @unchecked Sendable {
  struct Entry {
    let socket: SBBridgeSocket
    let conn: SBConnState
    let sim: SBHostSim
    let request: URLRequest
  }
  private let lock = NSLock()
  private var queue: [SBHostSim]
  private var fallback: SBHostSim?
  private var entries: [Entry] = []
  private var nextTaskID = 500

  init(sims: [SBHostSim]) { self.queue = sims; self.fallback = sims.last }

  func make(request: URLRequest) -> SBBridgeSocket {
    lock.lock()
    nextTaskID += 1
    let socket = SBBridgeSocket(taskIdentifier: nextTaskID)
    let sim: SBHostSim
    if !queue.isEmpty {
      sim = queue.removeFirst()
      fallback = sim
    } else if let fallback {
      sim = fallback
    } else {
      fatalError("SBHub exhausted scripts and has no fallback")
    }
    let conn = SBConnState()
    entries.append(Entry(socket: socket, conn: conn, sim: sim, request: request))
    lock.unlock()
    socket.onSend = { [sim, conn] sock, message in sim.handle(sock, message, conn) }
    return socket
  }

  var allEntries: [Entry] { lock.lock(); defer { lock.unlock() }; return entries }
  func entry(at index: Int) -> Entry? { lock.lock(); defer { lock.unlock() }; return index < entries.count ? entries[index] : nil }
  var count: Int { lock.lock(); defer { lock.unlock() }; return entries.count }
}

private final class SBEventBox: @unchecked Sendable {
  private let lock = NSLock()
  private var topics: [String] = []

  func append(_ topic: String) { lock.lock(); topics.append(topic); lock.unlock() }
  var snapshot: [String] { lock.lock(); defer { lock.unlock() }; return topics }
}

private final class SBPromptRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var promptIDs: [Int] = []
  func record(id: Int) { lock.lock(); promptIDs.append(id); lock.unlock() }
  var count: Int { lock.lock(); defer { lock.unlock() }; return promptIDs.count }
}

private final class SBRendezvousScript: @unchecked Sendable {
  let hostIdentity: String
  private let lock = NSLock()
  private var modeValue = "normal"
  private var callsValue = 0

  init(hostIdentity: String) { self.hostIdentity = hostIdentity }
  var mode: String {
    get { lock.lock(); defer { lock.unlock() }; return modeValue }
    set { lock.lock(); modeValue = newValue; lock.unlock() }
  }
  func nextCall() -> (index: Int, mode: String) {
    lock.lock(); defer { lock.unlock() }
    callsValue += 1
    return (callsValue, modeValue)
  }
}

private func sbWaitUntil(timeout: Duration = .seconds(3), _ condition: @Sendable () async -> Bool) async -> Bool {
  let deadline = ContinuousClock.now + timeout
  while ContinuousClock.now < deadline {
    if await condition() { return true }
    try? await Task.sleep(for: .milliseconds(10))
  }
  return await condition()
}

private func sbIsLivePaired(_ client: BridgeClient) async -> Bool {
  await client.state() == .live(paired: true)
}

private func sbIsFailed(_ client: BridgeClient) async -> Bool {
  let state = await client.state()
  if case .failed = state { return true }
  return false
}

private struct SBEnv {
  let signer: SBSoftwareSigner
  let deviceID = "dev-sb-test-01"
  let trustStore = InMemoryHostTrustStore()
  let readTokenStore = InMemoryRendezvousReadTokenStore()

  init(deviceKey: P256.Signing.PrivateKey = P256.Signing.PrivateKey()) {
    signer = SBSoftwareSigner(key: deviceKey)
  }

  var deviceSPKI: Data { try! signer.publicKeySPKI() }

  func options(host: SBHostSim, securePinned: Bool = false) -> SecureBridgeOptions {
    SecureBridgeOptions(
      deviceID: deviceID, hostPublicKey: host.publicKeyB64, hostIdentity: host.identity,
      deviceSigner: signer, securePinned: securePinned, autoDiscoverPairing: false, trustStore: trustStore)
  }

  func makeClient(
    origin: URL,
    hub: SBHub,
    options: SecureBridgeOptions,
    policy: ReconnectPolicy = ReconnectPolicy(baseDelay: .milliseconds(20), maximumDelay: .milliseconds(40), jitterFraction: 0, maximumAttempts: 4),
    requestTimeout: Duration = .seconds(2),
    hostLedger: HostLedger? = nil
  ) -> BridgeClient {
    BridgeClient(
      configuration: BridgeConfiguration(origin: origin, token: "sb-bearer", dialTimeout: .seconds(2), pinnedOrigin: true),
      log: EventLog(), policy: policy, requestTimeout: requestTimeout,
      sessionFactory: { BridgeClient.makeSession() },
      socketFactory: { [hub] request in hub.make(request: request) },
      upgradeCheckInterval: .zero,
      secureOptions: options,
      readTokenStore: readTokenStore,
      hostLedger: hostLedger)
  }
}

private let sbNoRetryPolicy = ReconnectPolicy(
  baseDelay: .milliseconds(10), maximumDelay: .milliseconds(20), jitterFraction: 0, maximumAttempts: 0)

private func validReadTokenString() -> String {
  Base64URL.encode(Data((0..<32).map { _ in UInt8.random(in: UInt8.min...UInt8.max) }))
}

@Suite("BridgeClient secure.session.v1 main path integration", .serialized)
struct SecureBridgeTests {
  @Test("image reads share two slots, leave control traffic alone and discard old waiters")
  func queuedImageReadsStayOnTheirSocket() async throws {
    let env = SBEnv()
    let byID = ProtocolV1.Method.sessionAttachment
    let byPath = ProtocolV1.Method.sessionAttachmentPath
    let titles = ProtocolV1.Method.sessionTitles
    let host = SBHostSim(devicePublicKeySPKI: env.deviceSPKI, onRequest: { ctx in
      if ctx.method == titles { ctx.reply(result: .object(["live": .bool(true)])) }
    })
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: URL(string: "ws://127.0.0.1:19430")!, hub: hub,
      options: env.options(host: host), policy: sbNoRetryPolicy, requestTimeout: .seconds(5))
    await client.start()
    defer { Task { await client.stop() } }
    let ready = await sbWaitUntil { await client.isSecureSessionActive() }
    try #require(ready)
    let entry = try #require(hub.entry(at: 0))
    let conn = entry.conn
    let first = Task { try await client.request(byID) }
    let second = Task { try await client.request(byPath) }
    let full = await sbWaitUntil { conn.innerRequests.count == 2 }
    try #require(full)
    let cancelled = Task { try await client.request(byPath) }
    let queued = await sbWaitUntil { await client.queuedImageCount() == 1 }
    try #require(queued)
    cancelled.cancel()
    do { _ = try await cancelled.value; Issue.record("cancelled read succeeded") } catch is CancellationError {}
    let third = Task { try await client.request(byID) }
    let waiting = await sbWaitUntil { await client.queuedImageCount() == 1 }
    try #require(waiting)
    let response = try await client.request(titles)
    #expect(response["live"] == .bool(true))
    #expect(conn.innerRequests.count == 3)
    let sent = try #require(conn.innerRequests.first { $0.method == byID })
    SBRequestContext(socket: entry.socket, conn: conn, id: sent.id, method: byID, payload: .null)
      .reply(result: .object([:]))
    _ = try await first.value
    let advanced = await sbWaitUntil { conn.innerRequests.filter { $0.method == byID }.count == 2 }
    try #require(advanced)
    let abandoned = Task { try await client.request(byPath) }
    let blocked = await sbWaitUntil { await client.queuedImageCount() == 1 }
    try #require(blocked)
    await client.stop()
    for task in [second, third, abandoned] {
      if case .success = await task.result { Issue.record("old image read succeeded") }
    }
    #expect(conn.innerRequests.filter { $0.method == byPath }.count == 1)
    #expect(await client.queuedImageCount() == 0)
  }

  @Test("a busy socket grants grace to history but keeps the write deadline and never resends")
  func slowReadOnBusySocket() async throws {
    let env = SBEnv()
    let history = ProtocolV1.Method.sessionHistory
    let prompt = ProtocolV1.Method.sessionPrompt
    let titles = ProtocolV1.Method.sessionTitles
    let host = SBHostSim(devicePublicKeySPKI: env.deviceSPKI, onRequest: { ctx in
      if ctx.method == titles { ctx.reply(result: .object([:])) }
    })
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: URL(string: "ws://127.0.0.1:19431")!, hub: hub,
      options: env.options(host: host), policy: sbNoRetryPolicy, requestTimeout: .milliseconds(800))
    await client.start()
    defer { Task { await client.stop() } }
    let ready = await sbWaitUntil { await client.isSecureSessionActive() }
    try #require(ready)
    let entry = try #require(hub.entry(at: 0))
    let conn = entry.conn
    let read = Task { try await client.request(history) }
    let started = await sbWaitUntil { conn.innerRequests.contains { $0.method == history } }
    try #require(started)
    let write = Task { try await client.request(prompt) }
    let sent = await sbWaitUntil { conn.innerRequests.contains { $0.method == prompt } }
    try #require(sent)
    _ = try await client.request(titles)
    do { _ = try await write.value; Issue.record("missing write timeout") }
    catch BridgeRequestFailure.timeout(let method) { #expect(method == prompt) }
    let pending = try #require(conn.innerRequests.first { $0.method == history })
    SBRequestContext(socket: entry.socket, conn: conn, id: pending.id, method: history, payload: .null)
      .reply(result: .object(["late": .bool(true)]))
    let answer = try await read.value
    #expect(answer["late"] == .bool(true))
    #expect(conn.innerRequests.map { $0.method } == [history, prompt, titles])
  }

  @Test("paired hello with mutual secure capability runs Flight 1-3 to Active and persists securePinned")
  func pairedHandshakeReachesActiveAndPinsHost() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19410")!
    let host = SBHostSim(devicePublicKeySPKI: env.deviceSPKI)
    let suiteName = "SecureBridgeTests." + UUID().uuidString
    defer { UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName) }
    let ledger = HostLedger(suiteName: suiteName, secrets: InMemSecrets())
    try ledger.add(
      PairedHost(id: "h-sb-1", alias: "desk", origin: origin.absoluteString, deviceID: env.deviceID, pairedAt: Date(), lastUsedAt: Date()),
      token: "sb-bearer")
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host), hostLedger: ledger)
    await client.start()
    defer { Task { await client.stop() } }

    let live = await sbWaitUntil {
      let isLivePaired = await sbIsLivePaired(client)
      let isSecureActive = await client.isSecureSessionActive()
      return isLivePaired && isSecureActive
    }
    #expect(live)
    guard let entry = hub.entry(at: 0) else { Issue.record("missing main socket"); return }
    let clientSessionID = await client.secureSessionID()
    #expect(clientSessionID != nil)
    #expect(clientSessionID == entry.conn.sessionId)
    #expect(entry.conn.flight1Count == 1)
    #expect(entry.conn.flight3Count == 1)
    #expect(entry.conn.hostCodec() != nil)
    #expect(entry.conn.helloCapabilities.contains(ProtocolV1.secureSessionCapability))
    #expect(entry.conn.helloCapabilities.contains(ProtocolV1.transportRendezvousCapability))
    #expect(entry.conn.plaintextBusinessMethods.isEmpty)
    #expect(entry.socket.sentStrings.count == 1)
    #expect(hub.allEntries.first?.request.url?.path == ProtocolV1.wsPath)

    let savedPin = env.trustStore.load(deviceID: env.deviceID, hostIdentity: host.identity)
    #expect(savedPin?.securePinned == true)
    let row = ledger.host(id: "h-sb-1")
    #expect(row?.securePinned == true)
    #expect(row?.hostPublicKey == host.publicKeyB64)
    #expect(row?.hostIdentity == host.identity)
    await client.stop()
  }

  @Test("Active exchanges only encrypted records for req/res, ev and ping/pong and closes 1008 on plaintext downgrade")
  func activeEncryptedExchangeAndDowngradeGate() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19411")!
    let host = SBHostSim(devicePublicKeySPKI: env.deviceSPKI)
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host), policy: sbNoRetryPolicy)
    let events = SBEventBox()
    let signals = await client.signals()
    let signalTask = Task {
      for await signal in signals {
        if case .event(_, let topic, _) = signal { events.append(topic) }
      }
    }
    await client.start()
    defer { signalTask.cancel(); Task { await client.stop() } }

    let ready = await sbWaitUntil { await client.isSecureSessionActive() }
    #expect(ready)
    guard let entry = hub.entry(at: 0) else { Issue.record("missing socket"); return }

    let response = try await client.request("session.list", payload: .object(["cursor": .string("c1")]))
    #expect(response.string("method") == "session.list")
    #expect(entry.conn.innerRequestMethods.contains("session.list"))
    #expect(entry.conn.plaintextBusinessMethods.isEmpty)

    try host.pushEvent(entry.socket, conn: entry.conn, seq: 1, topic: "session/updated", payload: .object(["k": .int(1)]))
    try host.pushPing(entry.socket, conn: entry.conn, ts: 4242.5)
    let pongSeen = await sbWaitUntil { entry.conn.pongTimestamps.contains(4242.5) }
    let eventSeen = await sbWaitUntil { events.snapshot.contains("session/updated") }
    #expect(pongSeen)
    #expect(eventSeen)
    #expect(entry.conn.plaintextBusinessMethods.isEmpty)
    #expect(entry.socket.sentStrings.count == 1)

    let beforeTopics = events.snapshot.count
    let forged = (try? Envelope.encode(.object(["t": .string("ev"), "seq": .int(2), "m": .string("forged/downgrade"), "p": .object([:])]))) ?? "{}"
    entry.socket.push(.string(forged))
    let closed = await sbWaitUntil {
      let isPolicyClose = entry.socket.closeCode.rawValue == SecureSessionSpec.closePolicyViolation
      let isSecureActive = await client.isSecureSessionActive()
      return isPolicyClose && !isSecureActive
    }
    #expect(closed)
    try? await Task.sleep(for: .milliseconds(50))
    #expect(!events.snapshot.contains("forged/downgrade"))
    #expect(events.snapshot.count == beforeTopics)
    #expect(entry.conn.plaintextBusinessMethods.isEmpty)
    await client.stop()
  }

  @Test("handshake failure on unpinned pairing closes 1008 and never falls back to plaintext")
  func handshakeFailureDoesNotFallBackToPlaintext() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19412")!
    let host = SBHostSim(devicePublicKeySPKI: env.deviceSPKI, fault: .corruptServerConfirm)
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host), policy: sbNoRetryPolicy)
    await client.start()
    defer { Task { await client.stop() } }

    let failed = await sbWaitUntil { await sbIsFailed(client) }
    #expect(failed)
    let active = await client.isSecureSessionActive()
    #expect(!active)
    let entry = hub.entry(at: 0)
    #expect(hub.count == 1)
    #expect(entry?.socket.wasCancelled == true)
    #expect(entry?.socket.closeCode.rawValue == SecureSessionSpec.closePolicyViolation)
    #expect((entry?.conn.flight1Count ?? 0) == 1)
    #expect(entry?.conn.plaintextBusinessMethods.isEmpty == true)
    #expect(env.trustStore.load(deviceID: env.deviceID, hostIdentity: host.identity) == nil)
    await client.stop()
  }

  @Test("legacy unpinned host runs plaintext Protocol v1 and rendezvous RPC is refused without sending")
  func legacyHostCompatibilityAndRendezvousGate() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19413")!
    let host = SBHostSim(
      devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability, ProtocolV1.transportRendezvousCapability])
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host))
    await client.start()
    defer { Task { await client.stop() } }

    let live = await sbWaitUntil { await sbIsLivePaired(client) }
    #expect(live)
    let secureActive = await client.isSecureSessionActive()
    #expect(!secureActive)
    let result = try await client.request("session.list")
    #expect(result.bool("legacy") == true)
    await #expect(throws: SecureBridgeError.secureSessionRequired) { _ = try await client.rendezvousReadToken() }

    guard let entry = hub.entry(at: 0) else { Issue.record("missing socket"); return }
    #expect(entry.conn.helloCapabilities.contains(ProtocolV1.secureSessionCapability))
    #expect(entry.conn.flight1Count == 0)
    #expect(entry.conn.plaintextBusinessMethods == ["session.list"])
    #expect(entry.conn.innerRequestMethods.isEmpty)
    #expect(entry.socket.sentData.isEmpty)
    let cached = await client.cachedRendezvousReadToken()
    #expect(cached == nil)
    await client.stop()
  }

  @Test("unpaired hello never starts secure handshake or sends WSEC frames")
  func unpairedHelloSkipsSecureHandshake() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19414")!
    let host = SBHostSim(devicePublicKeySPKI: env.deviceSPKI, auth: "unpaired")
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host))
    await client.start()
    defer { Task { await client.stop() } }

    let live = await sbWaitUntil { (await client.state()) == .live(paired: false) }
    #expect(live)
    let preAuth = try await client.request(ProtocolV1.Method.pairBegin, payload: .object(["nonce": .string("abc")]))
    #expect(preAuth.bool("legacy") == true)
    let secureActive = await client.isSecureSessionActive()
    #expect(!secureActive)
    guard let entry = hub.entry(at: 0) else { Issue.record("missing socket"); return }
    #expect(entry.conn.flight1Count == 0)
    #expect(entry.socket.sentData.isEmpty)
    await client.stop()
  }

  @Test("persisted securePinned blocks capability stripping on a fresh connection")
  func securePinnedCapabilityStrippingRefused() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19415")!
    let sharedHostKey = P256.Signing.PrivateKey()
    let goodHost = SBHostSim(hostKey: sharedHostKey, devicePublicKeySPKI: env.deviceSPKI)
    let hub1 = SBHub(sims: [goodHost])
    let client1 = env.makeClient(origin: origin, hub: hub1, options: env.options(host: goodHost))
    await client1.start()
    let firstActive = await sbWaitUntil { await client1.isSecureSessionActive() }
    #expect(firstActive)
    await client1.stop()
    let pinnedOnce = env.trustStore.load(deviceID: env.deviceID, hostIdentity: goodHost.identity)?.securePinned
    #expect(pinnedOnce == true)

    let strippedHost = SBHostSim(
      hostKey: sharedHostKey, devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability])
    let hub2 = SBHub(sims: [strippedHost])
    let unpinnedOptions = env.options(host: goodHost, securePinned: false)
    let client2 = env.makeClient(origin: origin, hub: hub2, options: unpinnedOptions, policy: sbNoRetryPolicy)
    await client2.start()
    defer { Task { await client2.stop() } }

    let failed = await sbWaitUntil { await sbIsFailed(client2) }
    #expect(failed)
    #expect(hub2.count == 1)
    let entry = hub2.entry(at: 0)
    #expect(entry?.socket.wasCancelled == true)
    #expect(entry?.socket.closeCode.rawValue == SecureSessionSpec.closePolicyViolation)
    #expect(entry?.conn.flight1Count == 0)
    #expect(entry?.conn.plaintextBusinessMethods.isEmpty == true)
    let stillLive = await sbIsLivePaired(client2)
    #expect(!stillLive)
    await client2.stop()
  }

  @Test("transport.rendezvous.v1 is encrypted on wire, validated and cached in readToken store")
  func encryptedRendezvousRPCAndStore() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19416")!
    let tokenA = validReadTokenString()
    let tokenB = validReadTokenString()
    let hostKey = P256.Signing.PrivateKey()
    let identity = HostTrustPin(hostPublicKey: Base64URL.encode(hostKey.publicKey.derRepresentation))!.hostIdentity
    let script = SBRendezvousScript(hostIdentity: identity)
    let host = SBHostSim(
      hostKey: hostKey,
      devicePublicKeySPKI: env.deviceSPKI,
      onRequest: { ctx in
        guard ctx.method == ProtocolV1.Method.transportRendezvous else {
          ctx.reply(result: .object(["ok": .bool(true)])); return
        }
        let call = script.nextCall()
        let nowMs = Int(Date().timeIntervalSince1970 * 1000)
        if call.mode == "badIdentity" {
          ctx.reply(result: .object([
            "version": .int(1), "hostIdentity": .string("wrong-identity"),
            "readToken": .string(tokenA), "readTokenExpiresAt": .int(nowMs + 300_000),
          ]))
        } else {
          ctx.reply(result: .object([
            "version": .int(1), "hostIdentity": .string(script.hostIdentity),
            "readToken": .string(call.index == 1 ? tokenA : tokenB),
            "readTokenExpiresAt": .int(nowMs + 300_000),
          ]))
        }
      })
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host))
    await client.start()
    defer { Task { await client.stop() } }

    let ready = await sbWaitUntil { await client.isSecureSessionActive() }
    #expect(ready)
    guard let entry = hub.entry(at: 0) else { Issue.record("missing socket"); return }

    let grant1 = try await client.rendezvousReadToken()
    #expect(grant1.readToken == tokenA)
    #expect(grant1.hostIdentity == host.identity)
    #expect(env.readTokenStore.load(forHostIdentity: host.identity)?.readToken == tokenA)
    let cached = await client.cachedRendezvousReadToken()
    #expect(cached?.readToken == tokenA)
    let cachedCall = try await client.rendezvousReadToken()
    #expect(cachedCall.readToken == tokenA)

    let rotated = try await client.rendezvousReadToken(rotate: true)
    #expect(rotated.readToken == tokenB)

    script.mode = "badIdentity"
    await #expect(throws: SecureBridgeError.invalidReadTokenGrant) { _ = try await client.rendezvousReadToken(forceRefresh: true) }
    #expect(env.readTokenStore.load(forHostIdentity: host.identity)?.readToken == tokenB)

    await client.discardRendezvousReadToken()
    let cachedAfterDiscard = await client.cachedRendezvousReadToken()
    #expect(cachedAfterDiscard == nil)
    #expect(env.readTokenStore.load(forHostIdentity: host.identity) == nil)

    let rendezvousReqs = entry.conn.innerRequests.filter { $0.method == ProtocolV1.Method.transportRendezvous }
    #expect(rendezvousReqs.count == 3)
    #expect(entry.conn.plaintextBusinessMethods.isEmpty)
    #expect(entry.socket.sentStrings.count == 1)
    await client.stop()
  }

  @Test("rendezvous RPC is refused when host omits transport.rendezvous.v1 even on Active secure link")
  func rendezvousRefusedWithoutRendezvousCapability() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19417")!
    let host = SBHostSim(
      devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability, ProtocolV1.secureSessionCapability])
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host))
    await client.start()
    defer { Task { await client.stop() } }

    let ready = await sbWaitUntil { await client.isSecureSessionActive() }
    #expect(ready)
    await #expect(throws: SecureBridgeError.secureSessionRequired) { _ = try await client.rendezvousReadToken() }
    guard let entry = hub.entry(at: 0) else { Issue.record("missing socket"); return }
    #expect(!entry.conn.innerRequestMethods.contains(ProtocolV1.Method.transportRendezvous))
    #expect(entry.conn.plaintextBusinessMethods.isEmpty)
    await client.stop()
  }

  @Test("probeDirectCandidate reaches secure Active without business frames and honors securePinned and failure gates")
  func probeActiveAndSecurePinnedGates() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19418")!
    let sharedKey = P256.Signing.PrivateKey()
    let secureHost = SBHostSim(hostKey: sharedKey, devicePublicKeySPKI: env.deviceSPKI)
    let legacyHost = SBHostSim(hostKey: sharedKey, devicePublicKeySPKI: env.deviceSPKI, capabilities: [ProtocolV1.clientCapability])
    let badHost = SBHostSim(hostKey: sharedKey, devicePublicKeySPKI: env.deviceSPKI, fault: .corruptServerConfirm)
    let strippedPinnedHost = SBHostSim(hostKey: sharedKey, devicePublicKeySPKI: env.deviceSPKI, capabilities: [ProtocolV1.clientCapability])
    let hub = SBHub(sims: [secureHost, legacyHost, badHost, strippedPinnedHost])

    let unpinnedOptions = env.options(host: secureHost, securePinned: false)
    let client = env.makeClient(origin: origin, hub: hub, options: unpinnedOptions)

    let candidate = RouteCandidate(candidateId: "c1", origin: origin, tier: .lan, role: .lan, expectedHostIdentity: secureHost.identity)
    let secureProbed = await client.probeDirectCandidate(candidate, token: "sb-bearer")
    #expect(secureProbed != nil)
    #expect(secureProbed?.secureCodec != nil)
    #expect(secureProbed?.secureCodec?.sessionId == hub.entry(at: 0)?.conn.sessionId)
    if let entry = hub.entry(at: 0) {
      #expect(entry.conn.flight3Count == 1)
      #expect(entry.conn.innerRequests.isEmpty)
      #expect(entry.conn.plaintextBusinessMethods.isEmpty)
      #expect(entry.socket.sentStrings.count == 1)
      #expect(entry.request.url?.path == ProtocolV1.wsPath)
      entry.socket.cancel(with: .goingAway, reason: nil)
    }

    let legacyCandidate = RouteCandidate(candidateId: "c2", origin: origin, tier: .lan, role: .lan, expectedHostIdentity: legacyHost.identity)
    let legacyProbed = await client.probeDirectCandidate(legacyCandidate, token: "sb-bearer")
    #expect(legacyProbed != nil)
    #expect(legacyProbed?.secureCodec == nil)
    #expect(hub.entry(at: 1)?.conn.flight1Count == 0)
    legacyProbed?.socket.cancel(with: .goingAway, reason: nil)

    let badCandidate = RouteCandidate(candidateId: "c3", origin: origin, tier: .lan, role: .lan, expectedHostIdentity: badHost.identity)
    let badProbed = await client.probeDirectCandidate(badCandidate, token: "sb-bearer")
    #expect(badProbed == nil)
    #expect(hub.entry(at: 2)?.socket.closeCode.rawValue == SecureSessionSpec.closePolicyViolation)
    #expect(hub.entry(at: 2)?.conn.innerRequests.isEmpty == true)
    #expect(hub.entry(at: 2)?.conn.plaintextBusinessMethods.isEmpty == true)

    let pin = try #require(HostTrustPin(
      hostPublicKey: strippedPinnedHost.publicKeyB64, hostIdentity: strippedPinnedHost.identity,
      deviceID: env.deviceID, securePinned: true))
    try env.trustStore.save(pin)
    let pinnedCandidate = RouteCandidate(candidateId: "c4", origin: origin, tier: .lan, role: .lan, expectedHostIdentity: strippedPinnedHost.identity)
    let strippedProbed = await client.probeDirectCandidate(pinnedCandidate, token: "sb-bearer")
    #expect(strippedProbed == nil)
    #expect(hub.entry(at: 3)?.socket.wasCancelled == true)
    #expect(hub.entry(at: 3)?.socket.closeCode.rawValue == SecureSessionSpec.closePolicyViolation)
    #expect(hub.entry(at: 3)?.conn.flight1Count == 0)
    #expect(hub.entry(at: 3)?.conn.plaintextBusinessMethods.isEmpty == true)
  }

  @Test("unconfirmed business write over Active secure session is failed on drop and never replayed on reconnect")
  func unknownBusinessWriteNotReplayedAcrossReconnect() async throws {
    let env = SBEnv()
    let origin = URL(string: "ws://127.0.0.1:19419")!
    let sharedHostKey = P256.Signing.PrivateKey()
    let promptRecorder = SBPromptRecorder()
    let onRequest: @Sendable (SBRequestContext) -> Void = { ctx in
      if ctx.method == ProtocolV1.Method.sessionPrompt {
        promptRecorder.record(id: ctx.id)
        return
      }
      ctx.reply(result: .object(["ok": .bool(true), "m": .string(ctx.method)]))
    }
    let host1 = SBHostSim(hostKey: sharedHostKey, devicePublicKeySPKI: env.deviceSPKI, onRequest: onRequest)
    let host2 = SBHostSim(hostKey: sharedHostKey, devicePublicKeySPKI: env.deviceSPKI, onRequest: onRequest)
    let hub = SBHub(sims: [host1, host2])
    let client = env.makeClient(
      origin: origin, hub: hub, options: env.options(host: host1),
      policy: ReconnectPolicy(baseDelay: .milliseconds(20), maximumDelay: .milliseconds(40), jitterFraction: 0, maximumAttempts: 6),
      requestTimeout: .seconds(5))
    await client.start()
    defer { Task { await client.stop() } }

    let ready1 = await sbWaitUntil { await client.isSecureSessionActive() }
    #expect(ready1)
    let writeTask = Task { try await client.request(ProtocolV1.Method.sessionPrompt, payload: .object(["text": .string("once")])) }
    let sentOnce = await sbWaitUntil {
      let recorded = promptRecorder.count == 1
      let pendingWrites = await client.pendingBusinessWriteCount()
      return recorded && pendingWrites == 1
    }
    #expect(sentOnce)

    guard let firstSocket = hub.entry(at: 0)?.socket else { Issue.record("missing first socket"); return }
    firstSocket.dropFromNetwork()
    var writeThrew = false
    do {
      _ = try await writeTask.value
    } catch {
      writeThrew = true
    }
    #expect(writeThrew)

    let ready2 = await sbWaitUntil {
      let hasSecondSocket = hub.count >= 2
      let isSecureActive = await client.isSecureSessionActive()
      return hasSecondSocket && isSecureActive
    }
    #expect(ready2)
    try? await Task.sleep(for: .milliseconds(150))
    #expect(promptRecorder.count == 1)
    #expect(hub.entry(at: 0)?.conn.innerRequestMethods.filter { $0 == ProtocolV1.Method.sessionPrompt }.count == 1)
    #expect(hub.entry(at: 1)?.conn.innerRequestMethods.contains(ProtocolV1.Method.sessionPrompt) == false)
    let pendingWrites = await client.pendingBusinessWriteCount()
    #expect(pendingWrites == 0)

    let after = try await client.request("session.list")
    #expect(after.string("m") == "session.list")
    #expect(hub.entry(at: 1)?.conn.plaintextBusinessMethods.isEmpty == true)
    await client.stop()
  }
}

@Suite("Inband same-generation renewal and P2P/WSEC orthogonality", .serialized)
struct InbandRenewalAndOrthogonalityTests {
  private func makeRawCandidate(_ id: String, port: Int, expiresAt: Int? = nil) -> JSONValue {
    var obj: [String: JSONValue] = [
      "candidateId": .string(id), "candidateType": .string("host"),
      "transport": .string("tcp"), "carrier": .string("websocket"),
      "tcpMode": .string("passive"), "tier": .int(0),
      "origin": .string("ws://192.168.31.50:\(port)"),
    ]
    if let expiresAt { obj["expiresAt"] = .int(expiresAt) }
    return .object(obj)
  }

  private func makeTransportReply(
    hostIdentity: String, bootId: String, generation: Int, expiresAt: Int, candidates: [JSONValue]
  ) -> JSONValue {
    .object([
      "transport": .object([
        "version": .int(1), "hostIdentity": .string(hostIdentity), "bootId": .string(bootId),
        "generation": .int(generation), "issuedAt": .int(Int(Date().timeIntervalSince1970 * 1000)),
        "expiresAt": .int(expiresAt), "candidates": .array(candidates),
      ])
    ])
  }

  @Test("inband same host+boot+generation renews only with identical candidates and strictly later expiresAt")
  func inbandSameGenerationRenewal() async {
    let hostIdentity = Base64URL.encode(Data(repeating: 11, count: 32))
    let bootId = "boot-renew-1"
    let nowMs = Int(Date().timeIntervalSince1970 * 1000)
    let rawBExpiry = nowMs + 90_000
    let candidates = [makeRawCandidate("cand-a", port: 18101), makeRawCandidate("cand-b", port: 18102, expiresAt: rawBExpiry)]
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: URL(string: "ws://192.168.31.50:18099")!, token: "tok"),
      log: EventLog(),
      sessionFactory: { BridgeClient.makeSession() },
      secureOptions: SecureBridgeOptions(deviceID: "dev-inband", autoDiscoverPairing: false, trustStore: InMemoryHostTrustStore()),
      readTokenStore: InMemoryRendezvousReadTokenStore())

    let b0 = nowMs + 60_000
    await client.learnInbandTransport(
      from: makeTransportReply(hostIdentity: hostIdentity, bootId: bootId, generation: 2, expiresAt: b0, candidates: candidates),
      paired: true, capabilities: [TransportCapabilityName.p2pV1])
    let initial = await client.inbandLearningTestSnapshot()
    #expect(initial.generation == 2 && initial.expiresAt == Int64(b0))
    #expect(initial.candidates.count == 2)
    #expect(initial.rawCandidates == candidates)

    let b1 = nowMs + 120_000
    await client.learnInbandTransport(
      from: makeTransportReply(hostIdentity: hostIdentity, bootId: bootId, generation: 2, expiresAt: b1, candidates: candidates),
      paired: true, capabilities: [TransportCapabilityName.p2pV1])
    let renewed = await client.inbandLearningTestSnapshot()
    #expect(renewed.expiresAt == Int64(b1))
    #expect(renewed.catalogEpoch == initial.catalogEpoch)
    #expect(renewed.activeWriterGeneration == initial.activeWriterGeneration)
    #expect(renewed.candidates.first { $0.candidateId == "cand-a" }?.expiresAt == Int64(b1))
    #expect(renewed.candidates.first { $0.candidateId == "cand-b" }?.expiresAt == Int64(rawBExpiry))

    for badExpiry in [b1, b0] {
      await client.learnInbandTransport(
        from: makeTransportReply(hostIdentity: hostIdentity, bootId: bootId, generation: 2, expiresAt: badExpiry, candidates: candidates),
        paired: true, capabilities: [TransportCapabilityName.p2pV1])
    }
    let afterNonExtending = await client.inbandLearningTestSnapshot()
    #expect(afterNonExtending == renewed)

    let mutatedExpiry = [makeRawCandidate("cand-a", port: 18101), makeRawCandidate("cand-b", port: 18102, expiresAt: rawBExpiry + 5_000)]
    let mutatedOrigin = [makeRawCandidate("cand-a", port: 18199), candidates[1]]
    for badCandidates in [mutatedExpiry, mutatedOrigin] {
      await client.learnInbandTransport(
        from: makeTransportReply(hostIdentity: hostIdentity, bootId: bootId, generation: 2, expiresAt: b1 + 30_000, candidates: badCandidates),
        paired: true, capabilities: [TransportCapabilityName.p2pV1])
    }
    let afterMutations = await client.inbandLearningTestSnapshot()
    #expect(afterMutations == renewed)

    await client.learnInbandTransport(
      from: makeTransportReply(hostIdentity: hostIdentity, bootId: bootId, generation: 1, expiresAt: b1 + 300_000, candidates: candidates),
      paired: true, capabilities: [TransportCapabilityName.p2pV1])
    let afterOlderGen = await client.inbandLearningTestSnapshot()
    #expect(afterOlderGen == renewed)

    let changed = [makeRawCandidate("cand-a2", port: 18103)]
    let b2 = nowMs + 180_000
    await client.learnInbandTransport(
      from: makeTransportReply(hostIdentity: hostIdentity, bootId: bootId, generation: 3, expiresAt: b2, candidates: changed),
      paired: true, capabilities: [TransportCapabilityName.p2pV1])
    let nextGen = await client.inbandLearningTestSnapshot()
    #expect(nextGen.generation == 3 && nextGen.expiresAt == Int64(b2))
    #expect(nextGen.catalogEpoch == initial.catalogEpoch + 1)
    #expect(nextGen.candidates.map(\.candidateId) == ["cand-a2"])
    await client.stop()
  }

  @Test("catalog generation change revokes the structured writer but initial adoption keeps it")
  func catalogGenerationChangeRevokesStructuredWriter() async {
    let env = SBEnv()
    let origin = URL(string: "ws://192.168.41.50:19431")!
    let host = SBHostSim(
      devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability, TransportCapabilityName.p2pV1])
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host))
    let candidate = RouteCandidate(
      candidateId: "catalog-active", origin: origin, tier: .lan, role: .lan,
      expectedHostIdentity: host.identity, source: "inband",
      expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 60_000)
    let connected = await client.probeDirectForTesting(candidate, token: "sb-bearer", commit: true)
    #expect(connected.committedLive)
    let baseline = await client.inbandLearningTestSnapshot()
    #expect(baseline.activeSocketPairedAuth && baseline.socketPresent)

    let nowMs = Int(Date().timeIntervalSince1970 * 1000)
    await client.learnInbandTransport(
      from: makeTransportReply(
        hostIdentity: host.identity, bootId: "boot-catalog", generation: 1,
        expiresAt: nowMs + 60_000,
        candidates: [makeRawCandidate("catalog-a", port: 18101)]),
      paired: true, capabilities: [TransportCapabilityName.p2pV1])
    let initial = await client.inbandLearningTestSnapshot()
    #expect(initial.activeCatalogEpoch == initial.catalogEpoch)
    #expect(initial.activeWriterGeneration == baseline.activeWriterGeneration)
    #expect(initial.activeSocketPairedAuth && initial.socketPresent)

    await client.learnInbandTransport(
      from: makeTransportReply(
        hostIdentity: host.identity, bootId: "boot-catalog", generation: 2,
        expiresAt: nowMs + 120_000,
        candidates: [makeRawCandidate("catalog-b", port: 18102)]),
      paired: true, capabilities: [TransportCapabilityName.p2pV1])
    let changed = await client.inbandLearningTestSnapshot()
    #expect(changed.catalogEpoch > initial.catalogEpoch)
    #expect(changed.activeWriterGeneration != baseline.activeWriterGeneration)
    #expect(!changed.activeSocketPairedAuth)
    #expect(!changed.socketPresent)
    #expect(changed.pendingWrites == 0)
    var sawNotConnected = false
    do {
      _ = try await client.request("session.list")
    } catch BridgeRequestFailure.notConnected {
      sawNotConnected = true
    } catch {
      Issue.record("expected notConnected, got \(error)")
    }
    #expect(sawNotConnected)
    await client.stop()
  }

  @Test("P2P-only structured candidate connects over legacy plaintext and records verified success when not securePinned")
  func p2pOnlyCandidateLegacyPlaintextSuccess() async {
    let env = SBEnv()
    let origin = URL(string: "ws://192.168.31.220:19421")!
    let host = SBHostSim(
      devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability, TransportCapabilityName.p2pV1])
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host))
    let candidate = RouteCandidate(
      candidateId: "structured-p2p-only", origin: origin, tier: .lan, role: .lan,
      expectedHostIdentity: host.identity, source: "inband",
      expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 60_000)
    #expect(candidate.requiresP2PCapability)

    let result = await client.probeDirectForTesting(candidate, token: "sb-bearer", commit: true)
    #expect(result.failureClass == nil)
    #expect(result.connectedPlaintext && !result.secureSessionActive && !result.secureSessionRequired)
    #expect(result.committedLive && result.recordedSuccess)
    #expect(hub.entry(at: 0)?.conn.flight1Count == 0)
    await client.stop()
  }

  @Test("securePinned refuses legacy plaintext downgrade on P2P-only structured candidate")
  func securePinnedRefusesLegacyDowngrade() async {
    let env = SBEnv()
    let origin = URL(string: "ws://192.168.31.220:19422")!
    let host = SBHostSim(
      devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability, TransportCapabilityName.p2pV1])
    let hub = SBHub(sims: [host])
    let client = env.makeClient(origin: origin, hub: hub, options: env.options(host: host, securePinned: true))
    let candidate = RouteCandidate(
      candidateId: "structured-secure-pinned", origin: origin, tier: .lan, role: .lan,
      expectedHostIdentity: host.identity, source: "inband",
      expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 60_000)

    let result = await client.probeDirectForTesting(candidate, token: "sb-bearer", commit: true)
    #expect(result.failureClass == .capability)
    #expect(result.secureSessionRequired)
    #expect(!result.connectedPlaintext && !result.committedLive && !result.recordedSuccess)
    #expect(hub.entry(at: 0)?.socket.wasCancelled == true)
    #expect(hub.entry(at: 0)?.socket.closeCode.rawValue == SecureSessionSpec.closePolicyViolation)
    #expect(hub.entry(at: 0)?.conn.flight1Count == 0)
    await client.stop()
  }
}

@Suite("Cold-route credential refusal", .serialized)
struct ColdRouteCredentialRefusalTests {
  @Test("token-invalid on discovered LAN stops failover instead of redialling Relay with the same credential")
  func tokenInvalidDoesNotRedialRelay() async {
    let env = SBEnv()
    let lanOrigin = URL(string: "ws://192.168.41.10:19501")!
    let relayOrigin = URL(string: "ws://192.168.41.20:19500")!
    let refused = SBHostSim(
      devicePublicKeySPKI: env.deviceSPKI,
      capabilities: [ProtocolV1.clientCapability, TransportCapabilityName.p2pV1],
      refusalCode: "token-invalid")
    let relay = SBHostSim(devicePublicKeySPKI: env.deviceSPKI)
    let hub = SBHub(sims: [refused, relay])
    let client = BridgeClient(
      configuration: BridgeConfiguration(
        origin: relayOrigin, token: "sb-bearer", lanOrigin: lanOrigin, dialTimeout: .seconds(1)),
      log: EventLog(), policy: sbNoRetryPolicy,
      sessionFactory: { BridgeClient.makeSession() },
      socketFactory: { [hub] request in hub.make(request: request) },
      secureOptions: env.options(host: relay),
      readTokenStore: InMemoryRendezvousReadTokenStore())
    await client.start()
    let failed = await sbWaitUntil { await sbIsFailed(client) }
    #expect(failed)
    #expect(hub.count == 1)
    #expect(hub.entry(at: 0)?.request.url?.host == "192.168.41.10")
    await client.stop()
  }
}
