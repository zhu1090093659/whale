import CryptoKit
import Foundation
import Testing
@testable import RemoteKit

private typealias WSTask = URLSessionWebSocketTask

private final class FakeBridgeSocket: BridgeSocket, @unchecked Sendable {
  let taskIdentifier: Int
  private let lock = NSLock()
  private var storedMaxSize = 0
  private var storedCloseCode: WSTask.CloseCode = .invalid
  private var storedCloseReason: Data?
  private var storedResponse: URLResponse?
  private var inbox: [WSTask.Message] = []
  private var failure: Error?
  private var waiters: [CheckedContinuation<WSTask.Message, any Error>] = []
  private var sent: [String] = []
  private var innerSent: [String] = []
  private var didCancel = false
  var onSend: ((FakeBridgeSocket, WSTask.Message) -> Void)?
  var onResume: ((FakeBridgeSocket) -> Void)?
  var onCancelled: ((FakeBridgeSocket) -> Void)?

  init(taskIdentifier: Int) { self.taskIdentifier = taskIdentifier }

  var maximumMessageSize: Int {
    get { lock.lock(); defer { lock.unlock() }; return storedMaxSize }
    set { lock.lock(); storedMaxSize = newValue; lock.unlock() }
  }
  var closeCode: WSTask.CloseCode { lock.lock(); defer { lock.unlock() }; return storedCloseCode }
  var closeReason: Data? { lock.lock(); defer { lock.unlock() }; return storedCloseReason }
  var response: URLResponse? {
    get { lock.lock(); defer { lock.unlock() }; return storedResponse }
    set { lock.lock(); storedResponse = newValue; lock.unlock() }
  }
  var wasCancelled: Bool { lock.lock(); defer { lock.unlock() }; return didCancel }
  var sentTexts: [String] { lock.lock(); defer { lock.unlock() }; return sent }
  var plainSentTexts: [String] { lock.lock(); defer { lock.unlock() }; return innerSent.isEmpty ? sent : innerSent }
  var sentMethods: [String] { plainSentTexts.compactMap { decodeJSON($0)["m"]?.stringValue } }
  func recordInnerSent(_ text: String) { lock.lock(); innerSent.append(text); lock.unlock() }

  func resume() {
    lock.lock(); let hook = onResume; lock.unlock()
    hook?(self)
  }

  func cancel(with closeCode: WSTask.CloseCode, reason: Data?) {
    lock.lock()
    didCancel = true; storedCloseCode = closeCode; storedCloseReason = reason
    let hook = onCancelled
    lock.unlock()
    finish(URLError(.cancelled))
    hook?(self)
  }

  func finish(_ error: Error) {
    lock.lock()
    if failure != nil { lock.unlock(); return }
    failure = error
    let pendingWaiters = waiters; waiters.removeAll()
    lock.unlock()
    for waiter in pendingWaiters { waiter.resume(throwing: error) }
  }

  func push(_ message: WSTask.Message) {
    lock.lock()
    if failure != nil { lock.unlock(); return }
    let waiter = waiters.isEmpty ? nil : waiters.removeFirst()
    if waiter == nil { inbox.append(message) }
    lock.unlock()
    waiter?.resume(returning: message)
  }

  func send(_ message: WSTask.Message) async throws {
    let hook = try recordOutgoing(message)
    hook?(self, message)
  }

  private func recordOutgoing(_ message: WSTask.Message) throws -> ((FakeBridgeSocket, WSTask.Message) -> Void)? {
    lock.lock()
    defer { lock.unlock() }
    if didCancel { throw failure ?? URLError(.cancelled) }
    if let failure { throw failure }
    if case .string(let text) = message { sent.append(text) }
    return onSend
  }

  func receive() async throws -> WSTask.Message {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<WSTask.Message, any Error>) in
      var immediate: Result<WSTask.Message, any Error>?
      lock.lock()
      if !inbox.isEmpty { immediate = .success(inbox.removeFirst()) }
      else if let failure { immediate = .failure(failure) }
      else { waiters.append(continuation) }
      lock.unlock()
      if let immediate { continuation.resume(with: immediate) }
    }
  }
}

private enum FakeLANMode: Sendable, Equatable {
  case ok, connectFail, unpaired, manual
}

private final class FakeSocketHub: @unchecked Sendable {
  struct Held { let socket: FakeBridgeSocket; let id: Int; let method: String }
  struct ManualHello { let socket: FakeBridgeSocket; let id: Int }
  private let lock = NSLock()
  private var nextID = 100
  private var records: [(request: URLRequest, socket: FakeBridgeSocket, tag: String)] = []
  private var eventList: [String] = []
  private var lanMode: FakeLANMode = .ok
  private var manualHellos: [ManualHello] = []
  private var heldMethods: Set<String> = []
  private struct RelayAeadState {
    let c2sKey: Data
    let s2cKey: Data
    let transcript: Data
    var sendCounter: UInt64 = 0
  }
  private var heldList: [Held] = []
  private var aeadStates: [Int: RelayAeadState] = [:]
  var relaySecrets: [String] = [
    BridgeAeadSession.tokenHash("tok"),
    BridgeAeadSession.tokenHash("device-token-123"),
    "boot-tok",
  ]
  var relayAuth = "paired"
  var relayExtraCapabilities: [String] = []
  var relayAnnouncementOrigin: URL?
  var relayHostIdentity: String?
  var lanHostIdentity: String?
  var lanProto: Int? = 1

  func setLANMode(_ mode: FakeLANMode) { lock.lock(); lanMode = mode; lock.unlock() }
  func currentLANMode() -> FakeLANMode { lock.lock(); defer { lock.unlock() }; return lanMode }
  func hold(_ method: String) { lock.lock(); heldMethods.insert(method); lock.unlock() }
  func record(_ event: String) { lock.lock(); eventList.append(event); lock.unlock() }
  var events: [String] { lock.lock(); defer { lock.unlock() }; return eventList }
  var allRecords: [(request: URLRequest, socket: FakeBridgeSocket, tag: String)] { lock.lock(); defer { lock.unlock() }; return records }
  func count(tag: String) -> Int { allRecords.filter { $0.tag == tag }.count }
  func sockets(tag: String) -> [FakeBridgeSocket] { allRecords.filter { $0.tag == tag }.map(\.socket) }
  func requests(tag: String) -> [URLRequest] { allRecords.filter { $0.tag == tag }.map(\.request) }
  var manualHelloCount: Int { lock.lock(); defer { lock.unlock() }; return manualHellos.count }

  func make(request: URLRequest) -> FakeBridgeSocket {
    lock.lock()
    nextID += 1
    let id = nextID
    let url = request.url
    let tag = url.map { RouteCandidate.isLocalDirectHost($0) ? "lan" : "relay" } ?? "relay"
    let socket = FakeBridgeSocket(taskIdentifier: id)
    records.append((request, socket, tag))
    lock.unlock()
    socket.onCancelled = { [weak self] _ in self?.record("cancel:\(tag)") }
    socket.onResume = { [weak self] socket in
      guard let self else { return }
      if tag == "lan" && self.currentLANMode() == .connectFail {
        self.record("connect-fail:lan")
        socket.finish(URLError(.cannotConnectToHost))
      }
    }
    socket.onSend = { [weak self, weak socket] _, message in
      guard let self, let socket, case .string(let text) = message else { return }
      self.handleSend(socket: socket, tag: tag, text: text)
    }
    return socket
  }

  private func handleSend(socket: FakeBridgeSocket, tag: String, text: String) {
    let body = decodeJSON(text)
    if let kind = body["t"]?.stringValue {
      if kind == "aead.hi" {
        handleAeadHi(socket: socket, body: body)
        return
      }
      if kind == "aead.confirm" {
        return
      }
      if kind == "aead", let d = body["d"]?.stringValue, let inner = openC2SAead(socket: socket, encoded: d) {
        socket.recordInnerSent(inner)
        handleInnerSend(socket: socket, tag: tag, text: inner)
        return
      }
    }
    handleInnerSend(socket: socket, tag: tag, text: text)
  }

  private func handleAeadHi(socket: FakeBridgeSocket, body: JSONValue) {
    guard let rid = body["rid"]?.stringValue,
          let epkText = body["epk"]?.stringValue, let epkI = Base64URL.decode(epkText),
          let nText = body["n"]?.stringValue, let nonceI = Base64URL.decode(nText)
    else { return }
    let secrets = lock.withLock { relaySecrets }
    guard let secret = secrets.first(where: { BridgeAeadSession.routingId(secret: $0) == rid }) else {
      socket.push(.string(try! Envelope.encode(.object(["t": .string("aead.refused"), "code": .string("pairing-required")]))))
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
      aeadStates[socket.taskIdentifier] = RelayAeadState(
        c2sKey: keys.c2sKey, s2cKey: keys.s2cKey, transcript: keys.transcript)
    }
    let accept = try! Envelope.encode(.object([
      "t": .string("aead.accept"),
      "v": .int(1),
      "epk": .string(Base64URL.encode(pubR)),
      "n": .string(Base64URL.encode(nonceR)),
      "cr": .string(Base64URL.encode(keys.confirmResponder)),
    ]))
    socket.push(.string(accept))
  }

  private func openC2SAead(socket: FakeBridgeSocket, encoded: String) -> String? {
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
          let plain = try? AES.GCM.open(box, using: SymmetricKey(data: state.c2sKey), authenticating: aad)
    else { return nil }
    return String(data: plain, encoding: .utf8)
  }

  func pushToSocket(_ socket: FakeBridgeSocket, text: String) {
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
      let nonce = try! AES.GCM.Nonce(data: Data([0, 0, 0, 0]) + counterBytes)
      let box = try! AES.GCM.seal(Data(text.utf8), using: SymmetricKey(data: state.s2cKey), nonce: nonce, authenticating: aad)
      var framed = Data([1])
      framed.append(counterBytes)
      framed.append(box.ciphertext)
      framed.append(box.tag)
      return try! Envelope.encode(.object(["t": .string("aead"), "d": .string(Base64URL.encode(framed))]))
    }
    socket.push(.string(sealed ?? text))
  }

  private func handleInnerSend(socket: FakeBridgeSocket, tag: String, text: String) {
    let body = decodeJSON(text)
    guard let id = body["id"]?.intValue, let method = body["m"]?.stringValue else { return }
    record("send:\(tag):\(method)")
    if method == ProtocolV1.Method.hello {
      if tag == "lan" {
        switch currentLANMode() {
        case .connectFail: socket.finish(URLError(.cannotConnectToHost))
        case .manual:
          lock.lock(); manualHellos.append(ManualHello(socket: socket, id: id)); lock.unlock()
        case .unpaired:
          record("hello-unpaired:lan")
          pushToSocket(socket, text: Self.responseText(id: id, result: .object(["proto": .int(1), "auth": .string("unpaired")])))
        case .ok:
          record("hello-ok:lan")
          pushToSocket(socket, text: Self.lanHelloReply(id: id, proto: currentLANProto(), hostIdentity: lanHostIdentity))
        }
      } else {
        record("hello-ok:relay")
        pushToSocket(socket, text: Self.relayHelloReply(id: id, auth: relayAuth, extraCapabilities: relayExtraCapabilities, relayOrigin: relayAnnouncementOrigin, hostIdentity: relayHostIdentity))
      }
      return
    }
    if heldMethodsContains(method) {
      lock.lock(); heldList.append(Held(socket: socket, id: id, method: method)); lock.unlock()
    } else {
      pushToSocket(socket, text: Self.responseText(id: id, result: .object(["ok": .bool(true)])))
    }
  }

  private func heldMethodsContains(_ method: String) -> Bool { lock.lock(); defer { lock.unlock() }; return heldMethods.contains(method) }
  private func currentLANProto() -> Int? { lock.lock(); defer { lock.unlock() }; return lanProto }

  func answerManualHellos(paired: Bool = true) {
    lock.lock(); let batch = manualHellos; manualHellos.removeAll(); lock.unlock()
    for item in batch {
      record(paired ? "hello-ok:lan" : "hello-unpaired:lan")
      pushToSocket(item.socket, text: Self.lanHelloReply(id: item.id, auth: paired ? "paired" : "unpaired", hostIdentity: lanHostIdentity))
    }
  }

  func releaseHeld() {
    lock.lock(); let batch = heldList; heldList.removeAll(); lock.unlock()
    for item in batch {
      pushToSocket(item.socket, text: Self.responseText(id: item.id, result: .object(["ok": .bool(true)])))
    }
  }

  static func responseText(id: Int, result: JSONValue) -> String {
    try! Envelope.encode(.object(["t": .string("res"), "id": .int(id), "ok": .bool(true), "r": result]))
  }

  static func lanHelloReply(id: Int, auth: String = "paired", proto: Int? = 1, hostIdentity: String? = nil) -> String {
    var result: [String: JSONValue] = [
      "minor": .int(23), "server": .string("dsh-remote-bridge"),
      "auth": .string(auth), "capabilities": .array([.string(ProtocolV1.clientCapability)]),
    ]
    if let proto { result["proto"] = .int(proto) }
    if let hostIdentity { result["transport"] = .object(["hostIdentity": .string(hostIdentity)]) }
    return try! Envelope.encode(.object(["t": .string("res"), "id": .int(id), "ok": .bool(true), "r": .object(result)]))
  }

  static func relayHelloReply(id: Int, auth: String, extraCapabilities: [String], relayOrigin: URL?, hostIdentity: String? = nil) -> String {
    let caps = [ProtocolV1.clientCapability] + extraCapabilities.filter { !$0.isEmpty }
    var result: [String: JSONValue] = [
      "proto": .int(1), "minor": .int(23), "server": .string("dsh-remote-bridge"),
      "auth": .string(auth), "capabilities": .array(caps.map { .string($0) }),
    ]
    if let relayOrigin { result["relay"] = .object(["origin": .string(relayOrigin.absoluteString)]) }
    if let hostIdentity { result["transport"] = .object(["hostIdentity": .string(hostIdentity)]) }
    return try! Envelope.encode(.object(["t": .string("res"), "id": .int(id), "ok": .bool(true), "r": .object(result)]))
  }
}

private final class SignalBox: @unchecked Sendable {
  private let lock = NSLock()
  private var roleList: [BridgeAddressRole] = []
  private var originList: [URL?] = []
  private var gapCount = 0
  private var seqList: [Int] = []
  private var task: Task<Void, Never>?

  func start(_ client: BridgeClient) async {
    let stream = await client.signals()
    task = Task { [weak self] in
      for await signal in stream { self?.append(signal) }
    }
  }
  private func append(_ signal: BridgeSignal) {
    lock.lock(); defer { lock.unlock() }
    switch signal {
    case .dialling(let origin, let role): roleList.append(role); originList.append(origin)
    case .gap: gapCount += 1
    case .event(let seq, _, _): seqList.append(seq)
    default: break
    }
  }
  func roles() -> [BridgeAddressRole] { lock.lock(); defer { lock.unlock() }; return roleList }
  func origins() -> [URL?] { lock.lock(); defer { lock.unlock() }; return originList }
  func gaps() -> Int { lock.lock(); defer { lock.unlock() }; return gapCount }
  func eventSeqs() -> [Int] { lock.lock(); defer { lock.unlock() }; return seqList }
  func stop() { task?.cancel(); task = nil }
}

private func waitForCondition(timeout: Duration = .seconds(5), _ condition: @Sendable () async -> Bool) async -> Bool {
  let deadline = ContinuousClock.now + timeout
  while ContinuousClock.now < deadline {
    if await condition() { return true }
    try? await Task.sleep(for: .milliseconds(10))
  }
  return await condition()
}

@Suite("RouteUpgradePolicy pure value rules")
struct RouteUpgradePolicyTests {
  private let lanURL = URL(string: "ws://192.168.31.220:64302")!
  private let relayURL = URL(string: "wss://8957f5eb13560cdc.relay.chatwithai.icu")!
  private let target = RouteCandidate(candidateId: "lan-1", origin: URL(string: "ws://192.168.31.220:64302")!, tier: .lan, role: .lan)

  private func context(
    activeTier: RouteTier? = .relay,
    target: RouteCandidate? = nil,
    targetReady: Bool = true,
    live: Bool = true,
    auth: Bool = true,
    token: Bool = true,
    writes: Int = 0
  ) -> RouteUpgradeContext {
    RouteUpgradeContext(
      activeOrigin: relayURL, activeTier: activeTier, activeLive: live, activeAuthenticated: auth,
      target: target ?? self.target, targetReady: targetReady, hasDeviceToken: token,
      pendingBusinessWrites: writes)
  }

  @Test("canonical tiers order LAN, WAN TCP, WAN UDP, Relay and never advertise QUIC")
  func tierAndCapabilityContract() {
    #expect(RouteTier.lan < RouteTier.wanTcp && RouteTier.wanTcp < RouteTier.wanUdp && RouteTier.wanUdp < RouteTier.relay)
    #expect(RouteTier.allCases.map(\.rawValue) == [0, 1, 2, 3])
    #expect(Set(ProtocolV1.clientCapabilities).isDisjoint(with: TransportCapabilityName.forbiddenCurrentCapabilities))
    for cap in ProtocolV1.clientCapabilities {
      let lowered = cap.lowercased()
      #expect(!lowered.contains("quic") && !lowered.contains("udp") && !lowered.contains("hole-punch"))
    }
    let lan = RouteCandidate.legacyDirect(origin: lanURL)
    #expect(lan?.tier == .lan && lan?.role == .lan)
    #expect(RouteCandidate.legacyDirect(origin: URL(string: "http://192.168.1.5:8099")!)?.origin.scheme == "ws")
    #expect(RouteCandidate.legacyDirect(origin: URL(string: "wss://direct.example.com:8443")!)?.tier == .wanTcp)
    #expect(RouteCandidate.legacyDirect(origin: URL(string: "ws://direct.example.com:8080")!) == nil)
    #expect(RouteCandidate.legacyDirect(origin: URL(string: "ws://user:pw@192.168.1.5:8099")!) == nil)
    #expect(RouteCandidate.legacyDirect(origin: URL(string: "ws://192.168.1.5:8099/?token=secret")!) == nil)
    #expect(RouteCandidate.legacyDirect(origin: URL(string: "ws://192.168.1.5:8099/ios/v1")!) == nil)
    let again = RouteCandidate.legacyDirect(origin: lanURL)
    #expect(lan?.candidateId == again?.candidateId)
    let otherPort = RouteCandidate.legacyDirect(origin: URL(string: "ws://192.168.31.220:64303")!)
    #expect(lan?.candidateId != otherPort?.candidateId)
  }

  @Test("every unsafe condition holds and never marks switch in flight")
  func preconditionHolds() {
    var policy = RouteUpgradePolicy()
    let now = Date(timeIntervalSince1970: 1000)
    #expect(policy.decision(for: context(), at: now) == .upgrade(target))
    let notReadyContext = context(targetReady: false)
    #expect(policy.decision(for: notReadyContext, at: now) == .hold(.targetNotReady))
    let wanTarget = RouteCandidate(candidateId: "w", origin: URL(string: "wss://direct.example.com")!, tier: .wanTcp, role: .lan)
    let holds: [(RouteUpgradeContext, RouteUpgradeHoldReason)] = [
      (context(target: RouteCandidate(candidateId: "r", origin: relayURL, tier: .relay, role: .relay)), .targetNotDirect),
      (context(target: RouteCandidate(candidateId: "q", origin: lanURL, tier: .wanUdp, role: .lan)), .targetNotDirect),
      (context(activeTier: .lan), .targetNotPreferred),
      (context(activeTier: .wanTcp, target: wanTarget), .targetNotPreferred),
      (context(live: false), .activeUnavailable),
      (context(auth: false), .activeNotAuthenticated),
      (context(token: false), .missingCredential),
      (context(writes: 1), .pendingWrites),
    ]
    for (ctx, reason) in holds {
      #expect(policy.decision(for: ctx, at: now) == .hold(reason))
      let beganProbe = policy.beginProbe(for: ctx, at: now)
      #expect(!beganProbe)
      #expect(!policy.switchInFlight)
    }
    policy.pinnedOverride = true
    #expect(policy.decision(for: context(), at: now) == .hold(.pinnedOverride))
  }

  @Test("single flight, probe backoff, upgrade cooldown and writer lease rotation")
  func stateTransitionsAndLeases() {
    var policy = RouteUpgradePolicy(cooldownDuration: 15, probeRetryDelay: 30)
    let t0 = Date(timeIntervalSince1970: 2000)
    #expect(policy.writerGeneration == 1)
    let firstProbe = policy.beginProbe(for: context(), at: t0)
    #expect(firstProbe)
    let duplicateProbe = policy.beginProbe(for: context(), at: t0)
    #expect(!duplicateProbe)
    #expect(policy.decision(for: context(), at: t0) == .hold(.switchInFlight))
    #expect(policy.decision(for: context(), at: t0, holdingProbeSlot: true) == .upgrade(target))
    #expect(policy.decision(for: context(targetReady: false), at: t0, holdingProbeSlot: true) == .hold(.targetNotReady))
    policy.failProbe(target: target, at: t0)
    #expect(!policy.switchInFlight)
    #expect(policy.decision(for: context(), at: t0.addingTimeInterval(29.9)) == .hold(.targetBackoff))
    #expect(policy.decision(for: context(), at: t0.addingTimeInterval(30)) == .upgrade(target))
    let retryProbe = policy.beginProbe(for: context(), at: t0.addingTimeInterval(31))
    #expect(retryProbe)
    let newWriter = policy.completeSwitch(to: target, at: t0.addingTimeInterval(31))
    #expect(newWriter == 2 && policy.allowsWrite(writerGeneration: 2) && !policy.allowsWrite(writerGeneration: 1))
    #expect(policy.decision(for: context(), at: t0.addingTimeInterval(40)) == .hold(.cooldown))
    #expect(policy.decision(for: context(), at: t0.addingTimeInterval(46)) == .upgrade(target))
    #expect(policy.rotateWriter() == 3 && !policy.allowsWrite(writerGeneration: 2))
  }
}

@Suite("BridgeClient LAN-first dial and safe direct upgrade", .serialized)
struct DirectUpgradeTests {
  private let relayURL = URL(string: "wss://8957f5eb13560cdc.relay.chatwithai.icu")!
  private let secondRelayURL = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!
  private let lanURL = URL(string: "ws://192.168.31.220:64302")!

  @Test("Automatic paths require an explicit offer on an eligible relay, not a standby or a legacy peer")
  func autoDirectOffer() throws {
    let fake = FakeBridgeSocket(taskIdentifier: 18)
    let key = Base64URL.encode(Data(repeating: 7, count: 32))
    let offer: JSONValue = .object(["key": .string(key), "edges": .array([]), "auto": .string("all")])
    let old = RouteBond(offer: offer, socket: fake, standby: false)
    let standby = RouteBond(offer: offer, socket: fake, standby: true, allowAuto: true)
    #expect(old == nil && standby == nil)
    let bond = try #require(RouteBond(offer: offer, socket: fake, standby: false, allowAuto: true))
    defer { bond.stop() }
    #expect(bond.lastKind == .primary)
    #expect(!bond.primaryLost())
  }

  @Test("Only transport closures may detach the primary relay while an alternate lane stays live")
  func primaryClosePolicy() {
    for code in [nil, 1000, 1001, 1012, 1013, 4001, 4002] {
      #expect(primaryCloseAllowsAlternatePath(code))
    }
    for code in [1002, 1003, 1007, 1008, 1009, 1010, 1011, 1015, 3000] {
      #expect(!primaryCloseAllowsAlternatePath(code))
    }
  }

  @Test("Direct candidates exclude metadata, private wide-area endpoints, broadcast and off-link LAN")
  func autoDirectAddresses() throws {
    let subnet = try #require(SubnetPrefix(cidr: "192.168.1.0/24"))
    let lan = try #require(IPAddressInfo.parseIPv4Strict("192.168.1.5"))
    #expect(AutoDirectIP.onLink(lan, [subnet]))
    #expect(!AutoDirectIP.isPublic(lan))
    for raw in ["192.168.1.0", "192.168.1.255", "192.168.2.1", "127.0.0.1", "169.254.169.254",
                "100.64.0.2", "203.0.113.1", "198.18.0.5", "224.0.0.1", "::1", "::ffff:7f00:1",
                "fd00::1", "fe80::2", "2001:db8::1", "2002:7f00:1::1"] {
      let ip = try #require(IPAddressInfo.parseAddress(host: raw))
      #expect(!AutoDirectIP.onLink(ip, [subnet]))
      #expect(!AutoDirectIP.isPublic(ip))
    }
    for raw in ["8.8.8.8", "2606:4700:4700::1111"] {
      let ip = try #require(IPAddressInfo.parseAddress(host: raw))
      #expect(AutoDirectIP.isPublic(ip))
    }
  }

  @Test("Discovery can omit FINGERPRINT but must reject a stale transaction or an invalid fingerprint")
  func autoDirectBinding() throws {
    let tx = Data(repeating: 3, count: 12)
    let ip = try #require(IPAddressInfo.parseIPv4Strict("8.8.8.8"))
    let mapped = UdpMappedAddress(ip: ip, port: 7711)
    var signed = try STUNWire.encodeBindingSuccess(transactionID: tx, mapped: mapped)
    var plain = Data(signed.dropLast(8))
    plain[3] -= 8
    let parsed = try STUNWire.discoveryBinding(plain, transactionID: tx)
    #expect(parsed == mapped)
    let strict = try? STUNWire.parseBindingResponse(plain, expectedTransactionID: tx)
    #expect(strict == nil)
    let stale = try? STUNWire.discoveryBinding(plain, transactionID: Data(repeating: 1, count: 12))
    #expect(stale == nil)
    let last = signed.count - 1
    signed[last] ^= 1
    let corrupt = try? STUNWire.discoveryBinding(signed, transactionID: tx)
    #expect(corrupt == nil)
  }

  @Test("Automatic packets handle duplicates and reordering without retaining stale fragments")
  func autoDirectPieces() {
    var pieces = DirectPieces()
    let block = String(repeating: "x", count: 1024)
    func read(_ frame: String, _ now: Int64 = 0) -> String? { pieces.accept(frame, now: now) }
    #expect(read("1.1.2.end.body") == nil)
    #expect(read("1.1.2.changed") == nil)
    #expect(read("1.0.3." + block) == nil)
    #expect(read("1.0.2." + block) == block + "end.body")
    for bad in ["+1.0.1.x", "1.-1.2.x", "1.2.2.x", "1.0.1.", "1.0.1." + block + "x", "1.0.2.x", "1.64.65.x"] {
      #expect(read(bad) == nil)
    }
    for i in 1...8 { #expect(read(String(i) + ".0.2." + block) == nil) }
    #expect(read("9.0.2." + block) == nil)
    #expect(read("9.1.2.over") == nil)
    #expect(read("1.1.2.after", 2001) == nil)
    #expect(read("1.0.2." + block, 2002) == block + "after")
  }

  @Test("QUIC direct validates the authenticated desktop origin and rejects a noncanonical slot")
  func directQUICOrigin() {
    let slot = Base64URL.encode(Data(repeating: 12, count: 32))
    func parse(_ raw: String, _ token: String) -> Bool {
      DirectQUIC(.object(["origin": .string(raw), "slot": .string(token)])) != nil
    }
    #expect(parse("https://desktop.example.org:7443", slot))
    #expect(!parse("https://desktop.example.org", slot + "="))
    for invalid in ["http://host.example", "https://u@host.example", "https://127.0.0.1",
                    "https://host.example?credential", "https://host.example/ios/v1"] {
      #expect(!parse(invalid, slot))
    }
  }

  @Test("Verified UDP accepts a late probe, ignores duplicates and renews from fresh receipts")
  func udpTimingEvidence() {
    let lane = BondTiming(udp: true)
    #expect(!lane.receipt(sent: 1, at: 2))
    lane.sentProbe(1, at: 100)
    lane.sentProbe(2, at: 500)
    #expect(lane.pong(1, at: 600))
    #expect(!lane.pong(1, at: 620))
    #expect(lane.repairAfter == 1500)
    #expect(lane.receipt(sent: 650, at: 750))
    #expect(!lane.pong(2, at: 760))
    #expect(lane.last == 750 && lane.rtt == 450)
    #expect(!lane.probeDue(8749) && lane.probeDue(8750))
  }

  @Test("Three elapsed checks demote UDP; stale and unrelated replies cannot restore it")
  func udpTimingFailure() {
    let lane = BondTiming(udp: true)
    lane.sentProbe(1, at: 80)
    #expect(lane.pong(1, at: 100))
    #expect(lane.repairAfter == 250)
    for t in [8100, 9100, 10100] {
      #expect(lane.probeDue(Int64(t)))
      lane.sentProbe(t, at: Int64(t))
    }
    #expect(!lane.suspect(11099) && lane.suspect(11100))
    #expect(!lane.pong(8100, at: 11101))
    #expect(!lane.pong(42, at: 11101))
    #expect(!lane.receipt(sent: 8000, at: 11101))
    #expect(lane.pong(10100, at: 11102))
    #expect(!lane.suspect(11103))
    #expect(lane.repairAfter > 250 && lane.repairAfter <= 1500)
  }

  @Test("Initial UDP hole punching uses fast progressive burst and retains 8 pending probes")
  func initialUdpProbeBurst() {
    let lane = BondTiming(udp: true)
    var clock: Int64 = 1000
    #expect(lane.probeDue(clock))
    lane.sentProbe(1, at: clock)
    for (index, interval) in ([40, 60, 100, 150, 250, 400, 600] as [Int64]).enumerated() {
      #expect(!lane.probeDue(clock + interval - 1))
      #expect(lane.probeDue(clock + interval))
      clock += interval
      lane.sentProbe(index + 2, at: clock)
    }
    #expect(!lane.probeDue(clock + 799))
    #expect(lane.probeDue(clock + 800))
    #expect(lane.pong(1, at: clock + 10))
  }

  @Test("NAT mapping selector keeps cone endpoints and predicts small linear symmetric deltas")
  func natMappingSelector() throws {
    let ip = try #require(IPAddressInfo.parseIPv4Strict("203.0.113.10"))
    #expect(AutoDirectConfig.chooseMappedEndpoint([
      UdpMappedAddress(ip: ip, port: 40000), UdpMappedAddress(ip: ip, port: 40000),
    ])?.port == 40000)
    #expect(AutoDirectConfig.chooseMappedEndpoint([
      UdpMappedAddress(ip: ip, port: 40000), UdpMappedAddress(ip: ip, port: 40002),
    ])?.port == 40004)
    #expect(AutoDirectConfig.chooseMappedEndpoint([
      UdpMappedAddress(ip: ip, port: 40000), UdpMappedAddress(ip: ip, port: 40020),
    ])?.port == 40020)
  }

  @Test("Bond delivery ignores forged tags, orders retransmissions and keeps the writer across a lost primary")
  func bondOrderAndRepair() throws {
    let key = Data(repeating: 7, count: 32)
    let secret = Base64URL.encode(key)
    let offer: JSONValue = .object(["key": .string(secret), "edges": .array([.object([
      "origin": .string("https://region.example.org"), "slot": .string(secret), "phone": .string(secret)
    ])])])
    let fake = FakeBridgeSocket(taskIdentifier: 16)
    let bond = try #require(RouteBond(offer: offer, socket: fake, standby: false, startEdge: { _, _ in [] }))
    defer { bond.stop() }
    let lane = BondLane(kind: .udp, send: { _ in true })
    _ = try bond.process(.up(lane))
    func frame(_ kind: String, _ n: Int, _ text: String = "") -> BondEvent {
      let input = Data("H.\(kind).\(n).\(text)".utf8)
      let tag = HMAC<SHA256>.authenticationCode(for: input, using: SymmetricKey(data: key))
      return .receive(lane.id, "W1.\(kind).\(n).\(Base64URL.encode(Data(tag))).\(text)")
    }
    _ = try bond.process(frame("r", 2))
    #expect(bond.primaryLost())
    try bond.send("{sealed}")
    #expect(bond.lastKind == .primary)
    _ = try bond.process(frame("a", 1))
    #expect(bond.lastKind == .udp)
    let forged = try bond.process(.receive(lane.id, "W1.d.1.\(secret).{fake}"))
    let second = try bond.process(frame("d", 2, "{two}"))
    let both = try bond.process(frame("d", 1, "{one}"))
    let repeated = try bond.process(frame("d", 2, "{two}"))
    #expect(forged.isEmpty && second.isEmpty && repeated.isEmpty)
    #expect(both == ["{one}", "{two}"])
    #expect(bond.lastVerifiedInboundAt > 0)
    #expect(bond.hasRecentDirectActivity())
  }

  @Test("RouteRacer opens relay early when relayFallbackAfterMs elapses")
  func routeRacerRelayFallback() throws {
    let lan = try #require(RouteCandidate.legacyDirect(origin: lanURL))
    let relay = try #require(RouteCandidate.relay(origin: relayURL))
    let config = RouteRaceConfig(staggerMs: 100, tierGraceMs: 1200, dialBudgetMs: 5000, relayFallbackAfterMs: 400)
    var racer = RouteRacer(config: config)
    let startActions = racer.start(
      candidates: [RouteRaceTarget(candidate: lan), RouteRaceTarget(candidate: relay)],
      networkGeneration: 1, catalogEpoch: 1, nowMs: 1000)
    let launchedTiers1 = startActions.compactMap { action -> RouteTier? in
      if case .launch(let launch) = action { return launch.target.tier }
      return nil
    }
    #expect(launchedTiers1 == [.lan])
    let tickActions = racer.tick(nowMs: 1400)
    let launchedTiers2 = tickActions.compactMap { action -> RouteTier? in
      if case .launch(let launch) = action { return launch.target.tier }
      return nil
    }
    #expect(launchedTiers2 == [.relay])
  }

  @Test("Custom STUN parser, NAT classifier, DNS cache, redacted log and low-power keepalive")
  func diagnosticAndStunHelpers() throws {
    let parsed = parseCustomStunServers(
      "stun.example.com, STUN.example.com:3478, stun2.example.com:19302\n" +
      "127.0.0.1:3478 localhost https://bad.example bad:0 bad:99999 a/b user@host stun3.example.com:3478")
    #expect(parsed == [
      StunEndpoint(host: "stun.example.com", port: 3478),
      StunEndpoint(host: "stun2.example.com", port: 19302),
      StunEndpoint(host: "stun3.example.com", port: 3478),
    ])
    #expect(parseCustomStunServers("127.0.0.1:3478", allowLoopback: true) == [StunEndpoint(host: "127.0.0.1", port: 3478)])

    let ip1 = try #require(IPAddressInfo.parseIPv4Strict("203.0.113.10"))
    let ip2 = try #require(IPAddressInfo.parseIPv4Strict("203.0.113.11"))
    #expect(classifyNatMapping([]).behavior == .unknown)
    #expect(classifyNatMapping([UdpMappedAddress(ip: ip1, port: 40000)]).behavior == .singleSample)
    let cone = classifyNatMapping([UdpMappedAddress(ip: ip1, port: 40000), UdpMappedAddress(ip: ip1, port: 40000)])
    #expect(cone.behavior == .cone && cone.endpoint?.port == 40000)
    let linear = classifyNatMapping([UdpMappedAddress(ip: ip1, port: 40000), UdpMappedAddress(ip: ip1, port: 40003)])
    #expect(linear.behavior == .linearSymmetric && linear.endpoint?.port == 40006)
    let randomPort = classifyNatMapping([UdpMappedAddress(ip: ip1, port: 40000), UdpMappedAddress(ip: ip1, port: 40020)])
    #expect(randomPort.behavior == .randomSymmetric && randomPort.endpoint == nil)
    let diffIp = classifyNatMapping([UdpMappedAddress(ip: ip1, port: 40000), UdpMappedAddress(ip: ip2, port: 40000)])
    #expect(diffIp.behavior == .randomSymmetric && diffIp.endpoint == nil)

    let cache = StunDnsCache(ttlMs: 1_000)
    cache.put(networkGeneration: 1, host: "stun.example.com", ip: ip1, nowMs: 100)
    #expect(cache.get(networkGeneration: 1, host: "STUN.EXAMPLE.COM", nowMs: 900) == ip1)
    #expect(cache.get(networkGeneration: 2, host: "stun.example.com", nowMs: 900) == nil)
    #expect(cache.get(networkGeneration: 1, host: "stun.example.com", nowMs: 1_200) == nil)

    let line = DirectDiagnostic(code: .symmetricNatBackoff, natBehavior: .randomSymmetric).logLine
    #expect(line == "direct: code=symmetric-nat-backoff nat=random-symmetric")
    #expect(line.filter { $0 == ":" }.count == 1)
    #expect(!line.contains { $0.isNumber })

    let lane = BondTiming(udp: true)
    lane.sentProbe(1, at: 1_000)
    #expect(lane.pong(1, at: 1_050))
    #expect(!lane.probeDue(9_049, lowPower: false) && lane.probeDue(9_050, lowPower: false))
    #expect(!lane.probeDue(21_049, lowPower: true) && lane.probeDue(21_050, lowPower: true))
  }

  @Test("RouteBond AIMD congestion control, reliable signaling decoupling and diagnostics")
  func bondCongestionAndSignaling() throws {
    let key = Data(repeating: 9, count: 32)
    let secret = Base64URL.encode(key)
    let offer: JSONValue = .object(["key": .string(secret), "edges": .array([.object([
      "origin": .string("https://region.example.org"), "slot": .string(secret), "phone": .string(secret)
    ])])])
    let fake = FakeBridgeSocket(taskIdentifier: 17)
    final class Recorder: @unchecked Sendable {
      private let lock = NSLock()
      private var _diagnostics: [DirectDiagnostic] = []
      private var _udpSent = 0
      private var _regionSent = 0
      func addDiagnostic(_ d: DirectDiagnostic) { lock.withLock { _diagnostics.append(d) } }
      func incUdp() { lock.withLock { _udpSent += 1 } }
      func incRegion() { lock.withLock { _regionSent += 1 } }
      var diagnostics: [DirectDiagnostic] { lock.withLock { _diagnostics } }
      var udpSent: Int { lock.withLock { _udpSent } }
      var regionSent: Int { lock.withLock { _regionSent } }
    }
    let recorder = Recorder()
    let createdBond = RouteBond(
      offer: offer, socket: fake, standby: false,
      onDiagnostic: { recorder.addDiagnostic($0) }, startEdge: { _, _ in [] })
    let bond = try #require(createdBond)
    defer { bond.stop() }
    let udp = BondLane(kind: .udp, send: { if $0.hasPrefix("W1.d.") { recorder.incUdp() }; return true }, datagramLimit: 65536, isLAN: true)
    let region = BondLane(kind: .region, send: { if $0.hasPrefix("W1.d.") { recorder.incRegion() }; return true })
    func frame(_ kind: String, _ n: Int, _ text: String = "") -> BondEvent {
      let input = Data("H.\(kind).\(n).\(text)".utf8)
      let tag = HMAC<SHA256>.authenticationCode(for: input, using: SymmetricKey(data: key))
      return .receive(udp.id, "W1.\(kind).\(n).\(Base64URL.encode(Data(tag))).\(text)")
    }
    func regionFrame(_ kind: String, _ n: Int) -> BondEvent {
      let input = Data("H.\(kind).\(n).".utf8)
      let tag = HMAC<SHA256>.authenticationCode(for: input, using: SymmetricKey(data: key))
      return .receive(region.id, "W1.\(kind).\(n).\(Base64URL.encode(Data(tag))).")
    }
    _ = try bond.process(.up(udp))
    _ = try bond.process(frame("r", 2))
    for _ in 0..<3 { _ = try bond.process(.receive(udp.id, "W1.r.2.\(secret).")) }
    #expect(recorder.diagnostics.contains { $0.code == .authRejected })

    let payload = "{\"m\":\"" + String(repeating: "a", count: 9_000) + "\"}"
    for _ in 0..<4 { try bond.send(payload) }
    #expect(recorder.diagnostics.contains { $0.code == .udpCongested })
    let cwndBefore = try #require(bond.udpCwndForTest(udp.id))
    _ = try bond.process(frame("a", 1))
    #expect((bond.udpCwndForTest(udp.id) ?? 0) > cwndBefore)
    #expect(recorder.diagnostics.contains { $0.code == .udpActive })

    #expect(bond.primaryLost())
    #expect(!bond.hasReliableSignalingPath)
    let beforeSolo = recorder.udpSent
    try bond.send(payload)
    #expect(recorder.udpSent > beforeSolo)

    _ = try bond.process(.up(region))
    _ = try bond.process(regionFrame("r", 3))
    #expect(bond.hasReliableSignalingPath)
    #expect(recorder.regionSent >= 0)
  }

  @Test("Restricted routes cannot silently use an alternate path")
  func restrictRouteCandidates() throws {
    let lan = try #require(RouteCandidate.legacyDirect(origin: lanURL))
    let wan = try #require(RouteCandidate.legacyDirect(origin: URL(string: "wss://direct.example.org:443")!))
    let relay = try #require(RouteCandidate.relay(origin: relayURL))
    let routes = [lan, wan, relay]
    #expect(routes.filter { RouteMode.lanOnly.allows($0, lockedOrigin: nil) } == [lan])
    #expect(routes.filter { RouteMode.directOnly.allows($0, lockedOrigin: nil) } == [lan, wan])
    #expect(routes.filter { RouteMode.relayOnly.allows($0, lockedOrigin: nil) } == [relay])
    #expect(routes.filter { RouteMode.currentOnly.allows($0, lockedOrigin: wan.origin) } == [wan])
    #expect(routes.allSatisfy { !RouteMode.currentOnly.allows($0, lockedOrigin: nil) })
  }

  private func makeClient(
    configuration: BridgeConfiguration,
    hub: FakeSocketHub,
    policy: ReconnectPolicy = ReconnectPolicy(baseDelay: .milliseconds(20), maximumDelay: .milliseconds(40), jitterFraction: 0, maximumAttempts: 20),
    relayTier: RelayTierPolicy = .inert,
    upgradePolicy: RouteUpgradePolicy = RouteUpgradePolicy(probeRetryDelay: 30)
  ) -> BridgeClient {
    BridgeClient(
      configuration: configuration, log: EventLog(), policy: policy, requestTimeout: .seconds(2), relayTier: relayTier,
      sessionFactory: { BridgeClient.makeSession() },
      socketFactory: { [hub] (request: URLRequest) -> any BridgeSocket in hub.make(request: request) },
      upgradeCheckInterval: .zero, upgradePolicy: upgradePolicy)
  }

  @Test("cold dial order is LAN first then primary and secondary Relay last")
  func coldDialLANFirstAndRelayLast() async {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let pair = OriginFailover(relay: relayURL, secondaryRelay: secondRelayURL, lan: lanURL)
    #expect(pair.orderedTargets.map(\.origin) == [lanURL, relayURL, secondRelayURL])
    #expect(pair.orderedTargets.map(\.role) == [.lan, .relay, .relay])

    let hubA = FakeSocketHub()
    let clientA = makeClient(configuration: BridgeConfiguration(origin: relayURL, lanOrigin: lanURL), hub: hubA)
    await clientA.start()
    let liveA = await waitForCondition {
      let live = await clientA.state().isLive
      let origin = await clientA.currentConnectionOrigin()
      return live && origin == self.lanURL
    }
    #expect(liveA)
    #expect(hubA.count(tag: "relay") == 0)
    let lanRequestsA = hubA.requests(tag: "lan")
    #expect(lanRequestsA.count == 1)
    #expect(lanRequestsA.first?.url?.path == ProtocolV1.wsPath)
    await clientA.stop()

    let hubB = FakeSocketHub()
    hubB.setLANMode(.connectFail)
    let tape = SignalBox()
    let clientB = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok", lanOrigin: lanURL), hub: hubB)
    await tape.start(clientB)
    await clientB.start()
    let liveB = await waitForCondition {
      let live = await clientB.state().isLive
      let origin = await clientB.currentConnectionOrigin()
      return live && origin == self.relayURL
    }
    #expect(liveB)
    #expect(Array(tape.roles().prefix(2)) == [.lan, .relay])
    let originsB = tape.origins()
    #expect(originsB.count >= 2 && originsB[0] == lanURL && originsB[1] == relayURL)
    await clientB.stop()
    await tape.stop()
  }

  @Test("legacy pairing fields, OriginLedger keys and RelayAnnouncement identity stay intact")
  func legacyPairingAndAnnouncementIdentity() {
    let json = "{\"token\":\"boot-tok\",\"url\":\"\(lanURL.absoluteString)\",\"origin\":\"\(relayURL.absoluteString)\"}"
    let token = BootstrapToken.parse(json)
    #expect(token?.token == "boot-tok")
    #expect(token?.origin == lanURL && token?.relayOrigin == relayURL)
    #expect(OriginLedger.relayKey == "WhaleRelayOrigin")
    #expect(OriginLedger.effectiveKey == "WhaleEffectiveOrigin")
    #expect(OriginLedger.announcementKey == "WhaleRelayAnnouncement")
    let base = OriginFailover.standard(stored: lanURL, relay: relayURL)
    #expect(base.relay == relayURL && base.lan == lanURL && !base.pinned)
    let foreign = RelayAnnouncement(origin: URL(string: "wss://bbbbbbbbbbbbbbbb.dsh-market.com")!)
    #expect(base.following(foreign) == base)
    let sameHost = RelayAnnouncement(origin: secondRelayURL)
    #expect(base.following(sameHost).lan == lanURL && base.following(sameHost).relay == secondRelayURL)
    let launched = OriginFailover.standard(stored: lanURL, relay: relayURL, launched: URL(string: "ws://127.0.0.1:9999")!)
    #expect(launched.pinned && launched.lan == nil)
    let lanOnly = OriginFailover(relay: URL(string: "ws://192.168.1.50:8099")!)
    #expect(lanOnly.orderedTargets.first?.role == .lan && lanOnly.orderedTargets.count == 1)
  }

  @Test("Relay upgrade completes independent WebSocket/hello pairing check before atomic single-writer handover")
  func relayToDirectSafeHandover() async throws {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let hub = FakeSocketHub()
    hub.relayExtraCapabilities = [BridgeClient.relayTierCapability]
    hub.relayAnnouncementOrigin = secondRelayURL
    let relayTier = RelayTierPolicy(follows: { true }, grant: { "grant-value" })
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, dialTimeout: .seconds(2)), hub: hub, relayTier: relayTier)
    await client.setPairingBootstrapToken("boot-tok")
    let tape = SignalBox()
    await tape.start(client)
    await client.start()
    defer { Task { await client.stop() } }
    let relayLive = await waitForCondition {
      if case .live(let paired) = await client.state() { return paired }
      return false
    }
    #expect(relayLive)
    let awaitedValue1 = await client.currentConnectionOrigin() == relayURL
    #expect(awaitedValue1)
    await client.setToken("device-token-123")
    await client.setLANAddress(lanURL)
    let grantSent = await waitForCondition { hub.sockets(tag: "relay").first?.sentMethods.contains(BridgeClient.relayGrantMethod) == true }
    #expect(grantSent)
    let grantSettled = await waitForCondition { await client.pendingBusinessWriteCount() == 0 }
    #expect(grantSettled)
    let announcementBefore = OriginLedger.announcement()?.origin
    #expect(announcementBefore == secondRelayURL)
    let beforeWriter = await client.currentWriterGeneration()
    let gapsBefore = tape.gaps()

    let upgraded = await client.attemptDirectUpgrade()
    #expect(upgraded)
    let originAfter = await client.currentConnectionOrigin()
    let stateAfter = await client.state()
    let writerAfter = await client.currentWriterGeneration()
    #expect(originAfter == lanURL)
    #expect(stateAfter == .live(paired: true))
    #expect(writerAfter > beforeWriter)
    let lanCount = hub.count(tag: "lan")
    #expect(lanCount == 1)
    let lanRequests = hub.requests(tag: "lan")
    let lanSocket = try #require(hub.sockets(tag: "lan").first)
    #expect(lanRequests.first?.url?.absoluteString == lanURL.appending(path: ProtocolV1.wsPath).absoluteString)
    #expect(lanRequests.first?.value(forHTTPHeaderField: "Authorization") == nil)
    #expect(lanSocket.sentTexts.first.flatMap { decodeJSON($0)["t"]?.stringValue } == "aead.hi")
    #expect(!lanSocket.sentTexts.contains { $0.contains("device-token-123") })
    #expect(lanRequests.first?.url?.query == nil)
    #expect(lanSocket.sentMethods == [ProtocolV1.Method.hello])
    #expect(hub.sockets(tag: "relay").first?.wasCancelled == true)
    let events = hub.events
    let helloIndex = try #require(events.firstIndex(of: "hello-ok:lan"))
    let cancelIndex = try #require(events.firstIndex(of: "cancel:relay"))
    #expect(helloIndex < cancelIndex)
    #expect(tape.gaps() > gapsBefore)
    #expect(OriginLedger.announcement()?.origin == secondRelayURL)

    let list = try await client.request(ProtocolV1.Method.sessionList)
    #expect(list["ok"]?.boolValue == true)
    #expect(lanSocket.sentMethods.contains(ProtocolV1.Method.sessionList))
    let relaySentAfter = hub.sockets(tag: "relay").first?.sentMethods.filter { $0 == ProtocolV1.Method.sessionList } ?? []
    #expect(relaySentAfter.isEmpty)

    let again = await client.attemptDirectUpgrade()
    #expect(!again)
    #expect(hub.count(tag: "lan") == 1)
    await client.stop()
    await tape.stop()
  }

  @Test("failed or unpaired or timed-out probes never disturb the active Relay or cause a probe storm")
  func failedProbeKeepsRelayHealthy() async throws {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    for mode in [FakeLANMode.connectFail, .unpaired, .manual] {
      let hub = FakeSocketHub()
      hub.setLANMode(mode)
      let client = makeClient(
        configuration: BridgeConfiguration(origin: relayURL, token: "tok", lanOrigin: nil, dialTimeout: .milliseconds(250)),
        hub: hub)
      await client.start()
      let relayLive = await waitForCondition {
        let live = await client.state().isLive
        let origin = await client.currentConnectionOrigin()
        return live && origin == self.relayURL
      }
      #expect(relayLive, "relay must be live before mode \(mode)")
      await client.setLANAddress(lanURL)
      let firstAttempt = await client.attemptDirectUpgrade()
      #expect(!firstAttempt, "failed mode \(mode) must not switch")
      let state = await client.state()
      #expect(state == .live(paired: true))
      #expect(hub.sockets(tag: "relay").first?.wasCancelled == false)
      let stillOrigin = await client.currentConnectionOrigin()
      #expect(stillOrigin == relayURL)
      let answer = try await client.request(ProtocolV1.Method.sessionList)
      #expect(answer["ok"]?.boolValue == true)
      let probesCancelled = hub.sockets(tag: "lan").allSatisfy(\.wasCancelled)
      #expect(probesCancelled)

      let countBeforeRetry = hub.count(tag: "lan")
      let immediateRetry = await client.attemptDirectUpgrade()
      #expect(!immediateRetry && hub.count(tag: "lan") == countBeforeRetry, "target backoff must prevent a probe storm for \(mode)")
      await client.stop()
    }
  }

  @Test("independent probe checks host identity and never mutates idle client link state")
  func probeIdentityAndIsolation() async throws {
    let hub = FakeSocketHub()
    hub.lanHostIdentity = "different-host"
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
    let directOrigin = URL(string: "ws://192.168.31.220:64303")!
    let candidate = RouteCandidate(candidateId: "cand-1", origin: directOrigin, tier: .lan, role: .lan, expectedHostIdentity: "expected-host")
    let mismatch = await client.probeDirectCandidate(candidate, token: "tok")
    #expect(mismatch == nil)
    #expect(hub.sockets(tag: "lan").last?.wasCancelled == true)

    hub.lanHostIdentity = "expected-host"
    let matched = await client.probeDirectCandidate(candidate, token: "tok")
    let probedSocket = try #require(matched?.socket)
    #expect(matched?.capabilities.contains(ProtocolV1.clientCapability) == true)
    probedSocket.cancel(with: .goingAway, reason: nil)
    let awaitedValue2 = await client.state() == .idle
    #expect(awaitedValue2)
    let awaitedValue3 = await client.currentConnectionOrigin() == nil
    #expect(awaitedValue3)
  }

  @Test("in-flight business write blocks upgrade and is never replayed on the new direct socket")
  func pendingWriteBlocksAndNeverReplays() async throws {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let hub = FakeSocketHub()
    hub.hold(ProtocolV1.Method.boardApply)
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
    await client.start()
    defer { Task { await client.stop() } }
    let live = await waitForCondition { await client.state().isLive }
    #expect(live)
    await client.setLANAddress(lanURL)
    let writeTask = Task { _ = try? await client.request(ProtocolV1.Method.boardApply) }
    let writePending = await waitForCondition { await client.pendingBusinessWriteCount() == 1 }
    #expect(writePending)
    let blockedAttempt = await client.attemptDirectUpgrade()
    #expect(!blockedAttempt)
    #expect(hub.count(tag: "lan") == 0)

    hub.releaseHeld()
    await writeTask.value
    let settled = await waitForCondition { await client.pendingBusinessWriteCount() == 0 }
    #expect(settled)
    let cleanAttempt = await client.attemptDirectUpgrade()
    #expect(cleanAttempt)
    #expect(hub.sockets(tag: "lan").first?.sentMethods == [ProtocolV1.Method.hello])
    let awaitedValue4 = await client.currentConnectionOrigin() == lanURL
    #expect(awaitedValue4)
    await client.stop()
  }

  @Test("in-flight session.prompt during probe prevents handover but after completion upgrade succeeds without replay")
  func promptDuringProbeBlocksHandover() async throws {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let hub = FakeSocketHub()
    hub.setLANMode(.manual)
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
    await client.start()
    defer { Task { await client.stop() } }
    let live = await waitForCondition { await client.state().isLive }
    #expect(live)
    await client.setLANAddress(lanURL)

    let upgradeTask = Task { await client.attemptDirectUpgrade() }
    let probeWaiting = await waitForCondition { hub.manualHelloCount == 1 }
    #expect(probeWaiting)

    hub.hold(ProtocolV1.Method.sessionPrompt)
    let promptTask = Task { _ = try? await client.request(ProtocolV1.Method.sessionPrompt, payload: .object(["text": .string("hello")])) }
    let promptSentOnRelay = await waitForCondition { hub.sockets(tag: "relay").first?.sentMethods.contains(ProtocolV1.Method.sessionPrompt) == true }
    #expect(promptSentOnRelay)
    #expect(await client.pendingBusinessWriteCount() == 1)
    #expect(await client.selectRouteMode(.lanOnly) == false)
    #expect(await client.routeDiagnostics().mode == .automatic)
    hub.answerManualHellos()

    let upgradeResult = await upgradeTask.value
    #expect(!upgradeResult)
    #expect(hub.sockets(tag: "relay").first?.wasCancelled == false)
    #expect(hub.sockets(tag: "lan").first?.wasCancelled == true)
    #expect(hub.sockets(tag: "lan").first?.sentMethods == [ProtocolV1.Method.hello])
    #expect(await client.currentConnectionOrigin() == relayURL)

    hub.releaseHeld()
    await promptTask.value
    #expect(await waitForCondition { await client.pendingBusinessWriteCount() == 0 })

    hub.setLANMode(.ok)
    let afterPromptAttempt = await client.attemptDirectUpgrade()
    #expect(afterPromptAttempt)
    #expect(await client.currentConnectionOrigin() == lanURL)
    let activeLan = try #require(hub.sockets(tag: "lan").last)
    #expect(activeLan !== hub.sockets(tag: "lan").first)
    #expect(activeLan.sentMethods == [ProtocolV1.Method.hello])
    let relayPromptCount = hub.sockets(tag: "relay").first?.sentMethods.filter { $0 == ProtocolV1.Method.sessionPrompt }.count ?? 0
    #expect(relayPromptCount == 1)
    await client.stop()
  }

  @Test("request gate allows only pre-auth whitelist before paired hello and blocks spoofed notePaired writes")
  func writeGateEnforcesPreAuthWhitelist() async throws {
    let hubA = FakeSocketHub()
    hubA.setLANMode(.manual)
    let clientA = makeClient(configuration: BridgeConfiguration(origin: relayURL, lanOrigin: lanURL), hub: hubA)
    await clientA.start()
    defer { Task { await clientA.stop() } }
    #expect(await waitForCondition { hubA.sockets(tag: "lan").first?.sentMethods.contains(ProtocolV1.Method.hello) == true })
    let lanSocketA = try #require(hubA.sockets(tag: "lan").first)

    let begin = try await clientA.request(ProtocolV1.Method.pairBegin, payload: .object(["token": .string("boot")]))
    #expect(begin["ok"]?.boolValue == true)
    let finish = try await clientA.request(ProtocolV1.Method.pairFinish)
    #expect(finish["ok"]?.boolValue == true)
    for method in [ProtocolV1.Method.sessionList, ProtocolV1.Method.boardApply, ProtocolV1.Method.sessionPrompt] {
      do {
        _ = try await clientA.request(method)
        Issue.record("unexpectedly sent \(method) before hello finished")
      } catch let failure as BridgeRequestFailure {
        guard case .notConnected = failure else { Issue.record("expected notConnected, got \(failure)"); continue }
      }
    }
    let expectedPreHello = [ProtocolV1.Method.hello, ProtocolV1.Method.pairBegin, ProtocolV1.Method.pairFinish].sorted()
    #expect(lanSocketA.sentMethods.sorted() == expectedPreHello)
    await clientA.stop()

    let hubB = FakeSocketHub()
    hubB.relayAuth = "unpaired"
    let clientB = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hubB)
    await clientB.start()
    #expect(await waitForCondition { await clientB.state().isLive })
    await clientB.notePaired()
    #expect(await clientB.state() == .live(paired: true))
    let relaySocketB = try #require(hubB.sockets(tag: "relay").first)
    _ = try await clientB.request(ProtocolV1.Method.pairBegin)
    for method in [ProtocolV1.Method.sessionList, ProtocolV1.Method.sessionPrompt] {
      do {
        _ = try await clientB.request(method)
        Issue.record("unexpectedly sent \(method) on unpaired-auth socket")
      } catch let failure as BridgeRequestFailure {
        guard case .notConnected = failure else { Issue.record("expected notConnected, got \(failure)"); continue }
      }
    }
    #expect(!relaySocketB.sentMethods.contains(ProtocolV1.Method.sessionList))
    #expect(!relaySocketB.sentMethods.contains(ProtocolV1.Method.sessionPrompt))
    await clientB.stop()
  }

  @Test("unpaired socket despite notePaired, tokenless client and pinned override all refuse active upgrade")
  func unauthenticatedAndPinnedHold() async {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    do {
      let hub = FakeSocketHub()
      hub.relayAuth = "unpaired"
      let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
      await client.start()
      let live = await waitForCondition { await client.state().isLive }
      #expect(live)
      await client.notePaired()
      let awaitedValue6 = await client.state() == .live(paired: true)
      #expect(awaitedValue6)
      await client.setLANAddress(lanURL)
      let attempt = await client.attemptDirectUpgrade()
      #expect(!attempt)
      #expect(hub.count(tag: "lan") == 0)
      await client.stop()
    }
    do {
      let hub = FakeSocketHub()
      let client = makeClient(configuration: BridgeConfiguration(origin: relayURL), hub: hub)
      await client.setPairingBootstrapToken("boot-tok")
      await client.start()
      let live = await waitForCondition { await client.state().isLive }
      #expect(live)
      await client.setLANAddress(lanURL)
      let attempt = await client.attemptDirectUpgrade()
      #expect(!attempt)
      #expect(hub.count(tag: "lan") == 0)
      await client.stop()
    }
    do {
      let hub = FakeSocketHub()
      let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok", pinnedOrigin: true), hub: hub)
      await client.start()
      let live = await waitForCondition { await client.state().isLive }
      #expect(live)
      await client.setLANAddress(lanURL)
      let attempt = await client.attemptDirectUpgrade()
      #expect(!attempt)
      #expect(hub.count(tag: "lan") == 0)
      await client.stop()
    }
  }

  @Test("active Relay dying during probe cancels handover instead of promoting stale direct candidate")
  func relayDeathDuringProbeAbortsHandover() async {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let hub = FakeSocketHub()
    hub.setLANMode(.manual)
    let slowRetry = ReconnectPolicy(baseDelay: .seconds(30), maximumDelay: .seconds(30), jitterFraction: 0, maximumAttempts: 20)
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub, policy: slowRetry)
    await client.start()
    defer { Task { await client.stop() } }
    let live = await waitForCondition { await client.state().isLive }
    #expect(live)
    await client.setLANAddress(lanURL)

    let upgradeTask = Task { await client.attemptDirectUpgrade() }
    let probeWaiting = await waitForCondition { hub.manualHelloCount == 1 }
    #expect(probeWaiting)

    hub.sockets(tag: "relay").first?.finish(URLError(.networkConnectionLost))
    let relayDown = await waitForCondition { !(await client.state().isLive) }
    #expect(relayDown)
    hub.answerManualHellos()

    let upgraded = await upgradeTask.value
    #expect(!upgraded)
    #expect(hub.sockets(tag: "lan").first?.wasCancelled == true)
    #expect(hub.sockets(tag: "lan").first?.sentMethods == [ProtocolV1.Method.hello])
    let awaitedValue7 = await client.currentConnectionOrigin() != lanURL
    #expect(awaitedValue7)
    await client.stop()
  }

  @Test("unlisted unknown write during probe blocks handover and is never replayed to direct")
  func unknownWriteDuringProbeBlocksHandover() async {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let method = "future.experimentalWrite"
    #expect(BridgeClient.isBusinessWrite(method))
    #expect(!BridgeClient.isBusinessWrite(ProtocolV1.Method.sessionList))

    let hub = FakeSocketHub()
    hub.setLANMode(.manual)
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
    await client.start()
    defer { Task { await client.stop() } }
    #expect(await waitForCondition { await client.state().isLive })
    await client.setLANAddress(lanURL)

    let upgradeTask = Task { await client.attemptDirectUpgrade() }
    #expect(await waitForCondition { hub.manualHelloCount == 1 })

    hub.hold(method)
    let writeTask = Task { _ = try? await client.request(method, payload: .object(["v": .int(1)])) }
    #expect(await waitForCondition { await client.pendingBusinessWriteCount() == 1 })
    hub.answerManualHellos()
    let upgradeResult = await upgradeTask.value
    #expect(!upgradeResult)
    #expect(hub.sockets(tag: "relay").first?.wasCancelled == false)
    #expect(hub.sockets(tag: "lan").first?.wasCancelled == true)

    hub.releaseHeld()
    await writeTask.value
    #expect(await waitForCondition { await client.pendingBusinessWriteCount() == 0 })
    let lanMethods = hub.sockets(tag: "lan").first?.sentMethods ?? []
    #expect(lanMethods == [ProtocolV1.Method.hello])
    let relayWriteCount = hub.sockets(tag: "relay").first?.sentMethods.filter { $0 == method }.count ?? 0
    #expect(relayWriteCount == 1)
    await client.stop()
  }

  @Test("active upgrade probe rejects wrong or missing proto and mismatched host identity without touching Relay")
  func probeProtoAndHostIdentityRefusalsKeepRelay() async {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    for badProto in [Int?(2), Int?(nil)] {
      let hub = FakeSocketHub()
      hub.lanProto = badProto
      let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
      await client.start()
      #expect(await waitForCondition { await client.state().isLive })
      await client.setLANAddress(lanURL)
      let attempt = await client.attemptDirectUpgrade()
      #expect(!attempt)
      #expect(hub.sockets(tag: "relay").first?.wasCancelled == false)
      #expect(hub.sockets(tag: "lan").last?.wasCancelled == true)
      #expect(await client.currentConnectionOrigin() == relayURL)
      await client.stop()
    }

    do {
      let hub = FakeSocketHub()
      hub.relayHostIdentity = "host-A"
      hub.lanHostIdentity = "host-B"
      let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
      await client.start()
      #expect(await waitForCondition { await client.state().isLive })
      await client.setLANAddress(lanURL)
      #expect(!(await client.attemptDirectUpgrade()))
      #expect(hub.sockets(tag: "relay").first?.wasCancelled == false)
      await client.stop()
    }
    do {
      let hub = FakeSocketHub()
      hub.relayHostIdentity = "host-A"
      hub.lanHostIdentity = "host-A"
      let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
      await client.start()
      #expect(await waitForCondition { await client.state().isLive })
      await client.setLANAddress(lanURL)
      #expect(await client.attemptDirectUpgrade())
      #expect(await client.currentConnectionOrigin() == lanURL)
      await client.stop()
    }
  }

  @Test("after handover pong replies on new socket and event seq restarts cleanly")
  func pongAndSequenceStayOnNewDirectSocket() async throws {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    let hub = FakeSocketHub()
    let client = makeClient(configuration: BridgeConfiguration(origin: relayURL, token: "tok"), hub: hub)
    let tape = SignalBox()
    await tape.start(client)
    await client.start()
    defer { Task { await client.stop(); await tape.stop() } }
    #expect(await waitForCondition { await client.state().isLive })

    let relaySocket = try #require(hub.sockets(tag: "relay").first)
    hub.pushToSocket(relaySocket, text: #"{"t":"ev","seq":1,"m":"test.tick","p":{}}"#)
    hub.pushToSocket(relaySocket, text: #"{"t":"ev","seq":2,"m":"test.tick","p":{}}"#)
    #expect(await waitForCondition { tape.eventSeqs().count >= 2 })

    await client.setLANAddress(lanURL)
    #expect(await client.attemptDirectUpgrade())
    let lanSocket = try #require(hub.sockets(tag: "lan").first)
    #expect(lanSocket.sentMethods == [ProtocolV1.Method.hello])

    hub.pushToSocket(lanSocket, text: #"{"t":"ev","seq":1,"m":"test.tick","p":{}}"#)
    #expect(await waitForCondition { tape.eventSeqs().last == 1 && tape.eventSeqs().count == 3 })

    hub.pushToSocket(lanSocket, text: try Envelope.ping(ts: 4242))
    #expect(await waitForCondition {
      lanSocket.plainSentTexts.contains { text in
        let body = decodeJSON(text)
        return body["t"]?.stringValue == "pong" && body["ts"]?.doubleValue == 4242
      }
    })
    #expect(relaySocket.plainSentTexts.allSatisfy { decodeJSON($0)["t"]?.stringValue != "pong" })
    #expect(relaySocket.wasCancelled)

    _ = try await client.request(ProtocolV1.Method.sessionList)
    #expect(lanSocket.sentMethods.contains(ProtocolV1.Method.sessionList))
    await client.stop()
    await tape.stop()
  }

  @Test("OriginFailover wording is direct-first and never blames the relay for a direct failure")
  func originFailoverDirectWording() throws {
    let pair = OriginFailover(relay: relayURL, lan: lanURL)
    let directFailure = LinkFailure(kind: .unreachable, detail: "connect timeout", origin: lanURL)
    let authFailure = LinkFailure(kind: .unauthorized, detail: "token-invalid", origin: lanURL, cause: .credentialRejected)

    #expect(pair.sentence(role: .lan, failure: directFailure, live: false) == directFailure.sentence)
    #expect(pair.sentence(role: .lan, failure: authFailure, live: false) == authFailure.sentence)
    let liveCopy = try #require(pair.sentence(role: .lan, failure: directFailure, live: true))
    #expect(liveCopy.contains("direct") && liveCopy.contains("before the relay"))
    #expect(!liveCopy.lowercased().contains("relay didn't answer"))

    let idleDirect = try #require(pair.sentence(role: .lan, failure: nil, live: false))
    #expect(!idleDirect.lowercased().contains("relay didn't answer") && idleDirect.contains("relay"))
    let diag = try #require(pair.diagnostic(role: .lan, failure: directFailure, live: false))
    #expect(diag.contains(lanURL.absoluteString) && diag.contains(relayURL.absoluteString))
    #expect(pair.sentence(role: .relay, failure: authFailure, live: false) == authFailure.sentence)
  }

  @Test("RouteBond records lastFailureReason when no live lane remains")
  func bondRecordsFailureReasonOnNoLiveLane() throws {
    let key = Data(repeating: 11, count: 32)
    let secret = Base64URL.encode(key)
    let offer: JSONValue = .object(["key": .string(secret), "edges": .array([.object([
      "origin": .string("https://region.example.org"), "slot": .string(secret), "phone": .string(secret)
    ])])])
    let fake = FakeBridgeSocket(taskIdentifier: 77)
    let createdBond = RouteBond(offer: offer, socket: fake, standby: false, startEdge: { _, _ in [] })
    let bond = try #require(createdBond)
    defer { bond.stop() }
    #expect(!bond.primaryLost())
    #expect(throws: BridgeClientError.self) {
      _ = try bond.process(.tick)
    }
    #expect(bond.lastFailureReason == "no-live-lane")
  }

  @Test("A delayed primary receipt keeps the live session and retries the sealed packet")
  func bondKeepsSessionWhilePrimaryReceiptIsDelayed() async throws {
    let key = Data(repeating: 12, count: 32)
    let secret = Base64URL.encode(key)
    let offer: JSONValue = .object(["key": .string(secret), "edges": .array([.object([
      "origin": .string("https://region.example.org"), "slot": .string(secret), "phone": .string(secret)
    ])])])
    let fake = FakeBridgeSocket(taskIdentifier: 78)
    let createdBond = RouteBond(offer: offer, socket: fake, standby: false,
      waitingTimeoutMs: 60, startEdge: { _, _ in [] })
    let bond = try #require(createdBond)
    defer { bond.stop() }
    try bond.send("{sealed}")
    // The receipt can sit behind a multi-megabyte ordered frame for longer than one window.
    for _ in 0..<10 {
      try await Task.sleep(for: .milliseconds(20))
      _ = try bond.process(.tick)
    }
    #expect(bond.lastFailureReason == nil)
    try bond.send("{after-delay}")
  }

  @Test("activateBondIfNeeded single-flights, buffers early W1 frames and survives bad inner frame")
  func bridgeClientSingleFlightsBondAndSurvivesMalformedInnerFrame() async throws {
    let saved = OriginLedger.announcement()
    defer { OriginLedger.setAnnouncement(saved) }
    final class BondHandoverHub: @unchecked Sendable {
      private let lock = NSLock()
      private let keyData = Data(repeating: 13, count: 32)
      private var c2sKey: Data?
      private var s2cKey: Data?
      private var transcript: Data?
      private var sendCounter: UInt64 = 0
      private var bondActive = false
      private var _bondRequests = 0
      private var _sawEarlyPong = false
      private var _sawW1SessionList = false
      private var _closeCodes: [URLSessionWebSocketTask.CloseCode] = []
      private let signedBundle: JSONValue

      var bondRequests: Int { lock.withLock { _bondRequests } }
      var sawEarlyPong: Bool { lock.withLock { _sawEarlyPong } }
      var sawW1SessionList: Bool { lock.withLock { _sawW1SessionList } }
      var closeCodes: [URLSessionWebSocketTask.CloseCode] { lock.withLock { _closeCodes } }

      init() throws {
        let hostKey = P256.Signing.PrivateKey()
        let spki = hostKey.publicKey.derRepresentation
        let identity = Base64URL.encode(Data(SHA256.hash(data: spki)))
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        var unsigned: [String: JSONValue] = [
          "version": .int(1),
          "hostIdentity": .string(identity),
          "hostPublicKey": .string(Base64URL.encode(spki)),
          "bootId": .string(Base64URL.encode(Data(repeating: 1, count: 16))),
          "generation": .int(1),
          "issuedAt": .int(Int(nowMs)),
          "expiresAt": .int(Int(nowMs + 60_000)),
          "capabilities": .array([.string(TransportCapabilityName.p2pV1)]),
          "candidates": .array([]),
          "nonce": .string(Base64URL.encode(Data(repeating: 2, count: 16))),
        ]
        var signingInput = Data(RendezvousBundleVerifier.signingPrefix.utf8)
        signingInput.append(try RendezvousBundleVerifier.canonicalJCS(.object(unsigned)))
        unsigned["sig"] = .string(Base64URL.encode(try hostKey.signature(for: signingInput).rawRepresentation))
        signedBundle = .object(unsigned)
      }

      private func hostPacket(_ kind: String, _ seq: Int, _ body: String = "") -> String {
        let mac = HMAC<SHA256>.authenticationCode(
          for: Data("H.\(kind).\(seq).\(body)".utf8),
          using: SymmetricKey(data: keyData))
        return "W1.\(kind).\(seq).\(Base64URL.encode(Data(mac))).\(body)"
      }

      private func seal(_ inner: String) -> String {
        lock.withLock {
          let counter = sendCounter
          sendCounter &+= 1
          let counterBytes = withUnsafeBytes(of: counter.bigEndian) { Data($0) }
          var aad = Data("dsh-remote-bridge/aead/v1".utf8)
          aad.append(transcript!)
          aad.append(2)
          aad.append(counterBytes)
          let nonce = try! AES.GCM.Nonce(data: Data([0, 0, 0, 0]) + counterBytes)
          let box = try! AES.GCM.seal(Data(inner.utf8), using: SymmetricKey(data: s2cKey!), nonce: nonce, authenticating: aad)
          var framed = Data([1])
          framed.append(counterBytes)
          framed.append(box.ciphertext)
          framed.append(box.tag)
          return try! Envelope.encode(.object(["t": .string("aead"), "d": .string(Base64URL.encode(framed))]))
        }
      }

      private func open(_ encoded: String) -> String? {
        guard let decoded = Base64URL.decode(encoded) else { return nil }
        let raw = [UInt8](decoded)
        guard raw.count >= 25, raw[0] == 1 else { return nil }
        let (c2s, tr) = lock.withLock { (c2sKey, transcript) }
        guard let c2s, let tr else { return nil }
        let counterBytes = Data(raw[1..<9])
        let ciphertext = Data(raw[9..<(raw.count - 16)])
        let tag = Data(raw[(raw.count - 16)..<raw.count])
        var aad = Data("dsh-remote-bridge/aead/v1".utf8)
        aad.append(tr)
        aad.append(1)
        aad.append(counterBytes)
        guard let nonce = try? AES.GCM.Nonce(data: Data([0, 0, 0, 0]) + counterBytes),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: c2s), authenticating: aad)
        else { return nil }
        return String(data: plain, encoding: .utf8)
      }

      private func sendApp(_ socket: FakeBridgeSocket, _ inner: String, nextDSeq: Int = 1) {
        let sealed = seal(inner)
        let active = lock.withLock { bondActive }
        socket.push(.string(active ? hostPacket("d", nextDSeq, sealed) : sealed))
      }

      func make(_ request: URLRequest) -> FakeBridgeSocket {
        let socket = FakeBridgeSocket(taskIdentifier: 901)
        socket.onCancelled = { [weak self] s in
          self?.lock.withLock { self?._closeCodes.append(s.closeCode) }
        }
        socket.onSend = { [weak self, weak socket] _, message in
          guard let self, let socket, case .string(let text) = message else { return }
          self.handle(socket: socket, text: text)
        }
        return socket
      }

      private func handle(socket: FakeBridgeSocket, text: String) {
        if text.hasPrefix("W1.") {
          let fields = text.split(separator: ".", maxSplits: 4, omittingEmptySubsequences: false)
          guard fields.count == 5, let seq = Int(fields[2]) else { return }
          switch fields[1] {
          case "r":
            if seq == 1 { lock.withLock { _sawEarlyPong = true } }
          case "p":
            socket.push(.string(hostPacket("r", seq)))
          case "d":
            socket.push(.string(hostPacket("a", seq)))
            let outer = decodeJSON(String(fields[4]))
            guard let d = outer["d"]?.stringValue, let plain = open(d) else { return }
            let inner = decodeJSON(plain)
            if inner["m"]?.stringValue == ProtocolV1.Method.sessionList, let id = inner["id"]?.intValue {
              lock.withLock { _sawW1SessionList = true }
              // Send one malformed inner JSON frame before the real response to prove consumeBond does not drop the link.
              sendApp(socket, "{not-valid-json", nextDSeq: 1)
              sendApp(socket, #"{"t":"res","id":\#(id),"ok":true,"r":{"sessions":[]}}"#, nextDSeq: 2)
            }
          default: break
          }
          return
        }
        let body = decodeJSON(text)
        guard let kind = body["t"]?.stringValue else { return }
        if kind == "aead.hi" {
          guard let epkText = body["epk"]?.stringValue, let epkI = Base64URL.decode(epkText),
                let nText = body["n"]?.stringValue, let nonceI = Base64URL.decode(nText) else { return }
          let privR = P256.KeyAgreement.PrivateKey()
          let pubR = privR.publicKey.x963Representation
          let nonceR = Data((0..<16).map { UInt8($0 + 5) })
          let secret = BridgeAeadSession.tokenHash("tok")
          guard let shared = try? BridgeAeadSession.sharedSecret(privateKey: privR, peerPublicKeyX963: epkI) else { return }
          let keys = BridgeAeadSession.deriveKeys(
            sharedSecret: shared, secret: secret, initiatorPublicKey: epkI,
            responderPublicKey: pubR, initiatorNonce: nonceI, responderNonce: nonceR)
          lock.withLock {
            c2sKey = keys.c2sKey; s2cKey = keys.s2cKey; transcript = keys.transcript
          }
          let accept = try! Envelope.encode(.object([
            "t": .string("aead.accept"), "v": .int(1),
            "epk": .string(Base64URL.encode(pubR)), "n": .string(Base64URL.encode(nonceR)),
            "cr": .string(Base64URL.encode(keys.confirmResponder)),
          ]))
          socket.push(.string(accept))
          return
        }
        if kind == "aead.confirm" { return }
        if kind == "aead", let d = body["d"]?.stringValue, let plain = open(d) {
          let inner = decodeJSON(plain)
          guard let id = inner["id"]?.intValue, let method = inner["m"]?.stringValue else { return }
          if method == ProtocolV1.Method.hello {
            let reply = try! Envelope.encode(.object([
              "t": .string("res"), "id": .int(id), "ok": .bool(true),
              "r": .object([
                "proto": .int(1), "minor": .int(23), "auth": .string("paired"),
                "capabilities": .array([
                  .string(TransportCapabilityName.p2pV1),
                  .string(ProtocolV1.transportRoutesCapability),
                  .string(ProtocolV1.Method.transportBond),
                  .string(ProtocolV1.autoDirectCapability),
                ]),
                "transport": signedBundle,
              ]),
            ]))
            sendApp(socket, reply)
          } else if method == ProtocolV1.Method.transportBond {
            lock.withLock { _bondRequests += 1 }
            let keyText = Base64URL.encode(keyData)
            Task { [weak self, weak socket] in
              try? await Task.sleep(for: .milliseconds(250))
              guard let self, let socket else { return }
              let reply = try! Envelope.encode(.object([
                "t": .string("res"), "id": .int(id), "ok": .bool(true),
                "r": .object([
                  "key": .string(keyText),
                  "edges": .array([]),
                  "auto": .string("lan"),
                ]),
              ]))
              self.sendApp(socket, reply)
              self.lock.withLock { self.bondActive = true }
              socket.push(.string(self.hostPacket("p", 1)))
            }
          }
        }
      }
    }

    let hub = try BondHandoverHub()
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: relayURL, token: "tok"),
      log: EventLog(),
      policy: ReconnectPolicy(baseDelay: .milliseconds(20), maximumDelay: .milliseconds(40), jitterFraction: 0, maximumAttempts: 5),
      requestTimeout: .seconds(4),
      relayTier: .inert,
      sessionFactory: { BridgeClient.makeSession() },
      socketFactory: { [hub] req in hub.make(req) },
      upgradeCheckInterval: .milliseconds(50))
    await client.start()
    defer { Task { await client.stop() } }
    #expect(await waitForCondition { await client.state().isLive })
    let initialWriter = await client.currentWriterGeneration()
    try? await Task.sleep(for: .milliseconds(500))
    let answer = try await client.request(ProtocolV1.Method.sessionList)
    #expect(answer["sessions"]?.arrayValue?.isEmpty == true)
    #expect(await client.currentWriterGeneration() == initialWriter)
    #expect(hub.bondRequests == 1)
    #expect(await waitForCondition { hub.sawEarlyPong })
    #expect(hub.sawW1SessionList)
    #expect(!hub.closeCodes.contains(.policyViolation))
    await client.stop()
  }
}
