import Foundation
import Network
import Testing
@testable import RemoteKit

private final class OneShotBox<T: Sendable>: @unchecked Sendable {
  private let lock = NSLock()
  private var continuation: CheckedContinuation<T, any Error>?

  init(_ continuation: CheckedContinuation<T, any Error>) {
    self.continuation = continuation
  }

  func resume(_ result: Result<T, any Error>) {
    let target: CheckedContinuation<T, any Error>? = lock.withLock {
      guard let current = continuation else { return nil }
      continuation = nil
      return current
    }
    target?.resume(with: result)
  }
}

private struct UdpServerSnapshot: Sendable {
  let sourcePorts: [UInt16]
  let bindingRequests: Int
  let rawCookieDatagrams: Int
  let received: Int
}

private final class LoopbackUdpPunchServer: @unchecked Sendable {
  private let queue = DispatchQueue(label: "dev.whale.test.udp-punch-server")
  private let lock = NSLock()
  private var listener: NWListener?
  private var connections: [NWConnection] = []
  private var stopped = false
  private var authorized: Set<Data>
  private var dropBinding = false
  private var injectStrays = false
  private var bindingDelayMs: Int64 = 0
  private var bindingError: (code: Int, reason: String)? = nil
  private var sourcePorts: [UInt16] = []
  private var bindingRequests = 0
  private var rawCookieDatagrams = 0
  private var received = 0

  init(authorized: Set<Data>) {
    self.authorized = authorized
  }

  deinit { stop() }

  var isStopped: Bool { lock.withLock { stopped } }

  func setDropBinding(_ value: Bool) { lock.withLock { dropBinding = value } }
  func setInjectStrays(_ value: Bool) { lock.withLock { injectStrays = value } }
  func setBindingDelayMs(_ value: Int64) { lock.withLock { bindingDelayMs = value } }
  func setBindingError(_ value: (code: Int, reason: String)?) { lock.withLock { bindingError = value } }

  func snapshot() -> UdpServerSnapshot {
    lock.withLock { UdpServerSnapshot(sourcePorts: sourcePorts, bindingRequests: bindingRequests, rawCookieDatagrams: rawCookieDatagrams, received: received) }
  }

  func start() async throws -> UInt16 {
    let params = NWParameters(dtls: nil, udp: NWProtocolUDP.Options())
    let listener = try NWListener(using: params, on: .any)
    let wasStopped: Bool = lock.withLock {
      if stopped { return true }
      self.listener = listener
      return false
    }
    if wasStopped {
      listener.cancel()
      throw UdpPunchError.cancelled
    }

    return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<UInt16, any Error>) in
      let once = OneShotBox(continuation)
      listener.stateUpdateHandler = { [weak listener] state in
        switch state {
        case .ready:
          if let port = listener?.port?.rawValue {
            once.resume(.success(port))
          } else {
            once.resume(.failure(UdpPunchError.invalidEndpoint))
          }
        case .failed(let error):
          once.resume(.failure(UdpPunchError.connectionFailed(error.localizedDescription)))
        default:
          break
        }
      }
      listener.newConnectionHandler = { [weak self] connection in
        self?.accept(connection)
      }
      listener.start(queue: queue)
      queue.asyncAfter(deadline: .now() + .seconds(2)) {
        once.resume(.failure(UdpPunchError.timedOut))
      }
    }
  }

  func stop() {
    lock.lock()
    guard !stopped else {
      lock.unlock()
      return
    }
    stopped = true
    let activeListener = listener
    listener = nil
    let activeConnections = connections
    connections.removeAll()
    lock.unlock()
    activeListener?.stateUpdateHandler = nil
    activeListener?.newConnectionHandler = nil
    activeListener?.cancel()
    for connection in activeConnections { connection.cancel() }
  }

  private func accept(_ connection: NWConnection) {
    lock.lock()
    guard !stopped else {
      lock.unlock()
      connection.cancel()
      return
    }
    connections.append(connection)
    lock.unlock()
    connection.start(queue: queue)
    receiveNext(connection)
  }

  private func receiveNext(_ connection: NWConnection) {
    connection.receiveMessage { [weak self, weak connection] content, _, _, error in
      guard let self, let connection, error == nil else { return }
      if let content, !content.isEmpty {
        self.handleDatagram(content, on: connection)
      }
      self.receiveNext(connection)
    }
  }

  private func handleDatagram(_ data: Data, on connection: NWConnection) {
    let remote = connection.currentPath?.remoteEndpoint ?? connection.endpoint
    let mapped = Self.mappedAddress(from: remote)
    lock.lock()
    guard !stopped else {
      lock.unlock()
      return
    }
    received += 1
    if let mapped { sourcePorts.append(mapped.port) }
    let drop = dropBinding
    let strays = injectStrays
    let delayMs = bindingDelayMs
    let errorSpec = bindingError
    lock.unlock()

    if data.count == WHLP.cookieByteCount {
      guard isAuthorized(data) else { return }
      lock.withLock { rawCookieDatagrams += 1 }
      send(data, on: connection)
      return
    }

    guard let request = try? STUNWire.parseBindingRequest(data), let mapped else { return }
    lock.withLock { bindingRequests += 1 }

    if let errorSpec, let errorData = try? STUNWire.encodeBindingError(
      transactionID: request.transactionID, code: errorSpec.code, reason: errorSpec.reason
    ) {
      send(errorData, on: connection)
      return
    }
    if drop { return }

    var echoed: Data? = nil
    if let cookie = request.punchCookie, isAuthorized(cookie) { echoed = cookie }
    guard let response = try? STUNWire.encodeBindingSuccess(
      transactionID: request.transactionID, mapped: mapped, echoedCookie: echoed
    ) else { return }

    if strays {
      let noiseCookie = WHLP.makeCookie()
      send(noiseCookie, on: connection)
      var wrongBytes = [UInt8](request.transactionID)
      wrongBytes[0] ^= 0xFF
      if let wrongTxResponse = try? STUNWire.encodeBindingSuccess(
        transactionID: Data(wrongBytes), mapped: mapped
      ) {
        send(wrongTxResponse, on: connection)
      }
    }

    if delayMs > 0 {
      queue.asyncAfter(deadline: .now() + .milliseconds(Int(min(delayMs, 5_000)))) { [weak self, weak connection] in
        guard let self, let connection, !self.isStopped else { return }
        self.send(response, on: connection)
      }
    } else {
      send(response, on: connection)
    }
  }

  private func isAuthorized(_ cookie: Data) -> Bool {
    lock.withLock { authorized.contains(cookie) }
  }

  private func send(_ data: Data, on connection: NWConnection) {
    connection.send(content: data, completion: .contentProcessed { _ in })
  }

  private static func mappedAddress(from endpoint: NWEndpoint) -> UdpMappedAddress? {
    guard case .hostPort(let host, let port) = endpoint else { return nil }
    let ip: IPAddressInfo?
    switch host {
    case .ipv4(let value): ip = IPAddressInfo(bytes: Array(value.rawValue))
    case .ipv6(let value): ip = IPAddressInfo(bytes: Array(value.rawValue))
    case .name(let name, _): ip = IPAddressInfo.parseAddress(host: name)
    @unknown default: ip = nil
    }
    guard let ip else { return nil }
    return UdpMappedAddress(ip: ip, port: port.rawValue)
  }
}

private final class KeepaliveRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var updates: [UdpPunchKeepaliveUpdate] = []

  func append(_ update: UdpPunchKeepaliveUpdate) {
    lock.withLock { updates.append(update) }
  }

  var count: Int { lock.withLock { updates.count } }
  var successMeasurements: [UdpBindingMeasurement] { lock.withLock { updates.compactMap(\.measurement) } }
}

private func eventually(
  timeoutMs: UInt64 = 1_500,
  condition: @escaping @Sendable () -> Bool
) async -> Bool {
  let deadline = DispatchTime.now().uptimeNanoseconds + timeoutMs * 1_000_000
  while DispatchTime.now().uptimeNanoseconds < deadline {
    if condition() { return true }
    try? await Task.sleep(for: .milliseconds(10))
  }
  return condition()
}

private func throwsPunchError<T: Sendable>(
  _ expected: UdpPunchError,
  operation: () async throws -> T
) async -> Bool {
  do {
    _ = try await operation()
    return false
  } catch let error as UdpPunchError {
    return error == expected
  } catch {
    return false
  }
}

private func syncThrowsPunchError<T>(
  _ expected: UdpPunchError,
  operation: () throws -> T
) -> Bool {
  do {
    _ = try operation()
    return false
  } catch let error as UdpPunchError {
    return error == expected
  } catch {
    return false
  }
}

private func containsByteSequence(_ haystack: [UInt8], _ needle: [UInt8]) -> Bool {
  guard !needle.isEmpty, needle.count <= haystack.count else { return false }
  for start in 0...(haystack.count - needle.count) {
    if Array(haystack[start..<(start + needle.count)]) == needle { return true }
  }
  return false
}

struct UdpPunchClientTests {
  @Test("RFC5389 Binding/XOR-MAPPED IPv4 IPv6, FINGERPRINT and error codec")
  func stunCodecRoundTripAndValidation() throws {
    let tx = Data([1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12])
    let cookie = WHLP.makeCookie()
    let mappedV4 = UdpMappedAddress(ip: IPAddressInfo(bytes: [1, 2, 3, 4])!, port: 0x1234)
    let success = try STUNWire.encodeBindingSuccess(
      transactionID: tx, mapped: mappedV4, echoedCookie: cookie
    )
    let parsed = try STUNWire.parseBindingResponse(success, expectedTransactionID: tx, expectedCookie: cookie)
    #expect(parsed.mappedAddress == mappedV4)
    #expect(parsed.echoedCookie == cookie)
    // XOR-MAPPED-ADDRESS value: 00 01 | 0x1234^0x2112 = 0x3326 | 1.2.3.4 ^ magic = 20 10 A7 46.
    #expect(containsByteSequence([UInt8](success), [0x00, 0x01, 0x33, 0x26, 0x20, 0x10, 0xA7, 0x46]))

    let mappedV6 = UdpMappedAddress(ip: IPAddressInfo(bytes: [0x20, 0x01, 0x0D, 0xB8] + [UInt8](repeating: 0, count: 11) + [1])!, port: 443)
    let v6Data = try STUNWire.encodeBindingSuccess(transactionID: tx, mapped: mappedV6)
    let parsedV6 = try STUNWire.parseBindingResponse(v6Data, expectedTransactionID: tx)
    #expect(parsedV6.mappedAddress == mappedV6)
    #expect(parsedV6.echoedCookie == nil)

    let requestData = try STUNWire.encodeBindingRequest(transactionID: tx, cookie: cookie)
    let parsedRequest = try STUNWire.parseBindingRequest(requestData)
    #expect(parsedRequest.transactionID == tx)
    #expect(parsedRequest.punchCookie == cookie)

    let errorData = try STUNWire.encodeBindingError(transactionID: tx, code: 420, reason: "Unknown Attribute")
    let errorMatched = syncThrowsPunchError(.bindingRejected(code: 420, reason: "Unknown Attribute")) {
      try STUNWire.parseBindingResponse(errorData, expectedTransactionID: tx)
    }
    #expect(errorMatched)

    var badMagic = [UInt8](success)
    badMagic[4] ^= 0x01
    #expect(syncThrowsPunchError(.malformedPacket("bad magic cookie")) {
      try STUNWire.parseBindingResponse(Data(badMagic), expectedTransactionID: tx)
    })

    var badLength = [UInt8](success)
    badLength[2] = 0
    badLength[3] = 0
    #expect(syncThrowsPunchError(.malformedPacket("STUN length mismatch")) {
      try STUNWire.parseBindingResponse(Data(badLength), expectedTransactionID: tx)
    })

    var badFingerprint = [UInt8](success)
    badFingerprint[badFingerprint.count - 1] ^= 0x01
    #expect(syncThrowsPunchError(.badFingerprint) {
      try STUNWire.parseBindingResponse(Data(badFingerprint), expectedTransactionID: tx)
    })

    let wrongTx = Data(repeating: 0xAA, count: 12)
    #expect(syncThrowsPunchError(.transactionIDMismatch) {
      try STUNWire.parseBindingResponse(success, expectedTransactionID: wrongTx)
    })
    let missingEcho = syncThrowsPunchError(.cookieEchoMismatch) {
      try STUNWire.parseBindingResponse(v6Data, expectedTransactionID: tx, expectedCookie: cookie)
    }
    #expect(missingEcho)
  }

  @Test("WHLP cookie validation, endpoint binding policy and no QUIC advertisement")
  func policyAndCookieBounds() {
    let valid = WHLP.makeCookie()
    #expect(valid.count == 32)
    #expect(WHLP.isValidCookie(valid))
    #expect(!WHLP.isValidCookie(Data(repeating: 0, count: 32)))
    #expect(!WHLP.isValidCookie(Data(repeating: 1, count: 31)))
    #expect(!WHLP.isValidCookie(Data(repeating: 1, count: 33)))
    #expect(syncThrowsPunchError(.invalidCookie) { try WHLP.makeCheckDatagram(Data(repeating: 0, count: 32)) })
    #expect(syncThrowsPunchError(.invalidCookie) { try STUNWire.encodeBindingRequest(transactionID: Data(count: 12), cookie: Data(count: 4)) })
    #expect(syncThrowsPunchError(.invalidTransactionID) { try STUNWire.encodeBindingRequest(transactionID: Data(count: 8)) })

    #expect(syncThrowsPunchError(.invalidEndpoint) {
      try UdpPunchClient(host: "127.0.0.1", port: 3478, configuration: UdpPunchConfiguration())
    })
    #expect(syncThrowsPunchError(.invalidEndpoint) {
      try UdpPunchClient(host: "127.0.0.1", port: 0, configuration: UdpPunchConfiguration(allowLoopback: true))
    })
    #expect(syncThrowsPunchError(.invalidEndpoint) {
      try UdpPunchClient(
        host: "127.0.0.1",
        port: 3478,
        configuration: UdpPunchConfiguration(requiredInterfaceTypeName: "ethernet-typo", allowLoopback: true)
      )
    })

    #expect(!UdpPunchClient.announcesQUIC)
    #expect(!UdpPunchClient.quicImplemented)
    #expect(!UdpPunchClient.advertisesNatHolePunchCapability)
    #expect(!UdpPunchClient.physicalDeviceVerified)
    #expect(UdpPunchClient.advertisedTransportCapabilities.isEmpty)
    #expect(!UdpPunchClient.advertisedTransportCapabilities.contains("transport.quic.v1"))
    #expect(!UdpPunchClient.advertisedTransportCapabilities.contains("transport.nat-hole-punch.v1"))
  }

  @Test("loopback NWListener STUN binding and WHLP cookie echo share one UDP channel")
  func loopbackBindingAndCookieSameChannel() async throws {
    let cookie = WHLP.makeCookie()
    let server = LoopbackUdpPunchServer(authorized: [cookie])
    defer { server.stop() }
    let serverPort = try await server.start()
    let client = try UdpPunchClient(
      host: "127.0.0.1",
      port: serverPort,
      configuration: UdpPunchConfiguration(
        networkGeneration: 7,
        networkContextKey: "ctx-wifi-a",
        allowLoopback: true,
        connectTimeoutMs: 1_500,
        bindingTimeoutMs: 1_000,
        cookieTimeoutMs: 1_000
      )
    )
    defer { client.cancel() }

    let binding = try await client.bindingRequest()
    #expect(binding.mappedAddress.ip.isLoopback)
    #expect(binding.localPort != nil)
    #expect(binding.mappedAddress.port == binding.localPort)
    #expect(binding.networkGeneration == 7)
    #expect(binding.networkContextKey == "ctx-wifi-a")

    let raw = try await client.checkCookie(cookie, mode: .rawDatagram)
    #expect(raw.cookie == cookie)
    #expect(raw.localPort == binding.localPort)
    #expect(raw.networkGeneration == 7)

    let viaSTUN = try await client.checkCookie(cookie, mode: .stunBinding)
    #expect(viaSTUN.cookie == cookie)
    #expect(viaSTUN.mappedAddress == binding.mappedAddress)
    #expect(viaSTUN.localPort == binding.localPort)
    #expect(viaSTUN.networkContextKey == "ctx-wifi-a")

    let serverStats = server.snapshot()
    #expect(Set(serverStats.sourcePorts).count == 1)
    #expect(serverStats.sourcePorts.first == binding.mappedAddress.port)
    #expect(serverStats.rawCookieDatagrams >= 1)

    client.cancel()
    let cancelledAfterCancel = await throwsPunchError(.cancelled) { try await client.bindingRequest() }
    #expect(cancelledAfterCancel)
  }

  @Test("stray cookies and wrong transaction IDs are ignored; unauthorized echo rejected")
  func strayPacketsAndUnauthorizedCookie() async throws {
    let cookie = WHLP.makeCookie()
    let server = LoopbackUdpPunchServer(authorized: [])
    defer { server.stop() }
    server.setInjectStrays(true)
    let serverPort = try await server.start()
    let client = try UdpPunchClient(
      host: "127.0.0.1",
      port: serverPort,
      configuration: UdpPunchConfiguration(allowLoopback: true, bindingTimeoutMs: 500, cookieTimeoutMs: 500)
    )
    defer { client.cancel() }

    let binding = try await client.bindingRequest()
    #expect(binding.mappedAddress.ip.isLoopback)

    let missingEcho = await throwsPunchError(.cookieEchoMismatch) {
      try await client.checkCookie(cookie, mode: .stunBinding, timeoutMs: 300)
    }
    #expect(missingEcho)

    let rawTimeout = await throwsPunchError(.timedOut) {
      try await client.checkCookie(cookie, mode: .rawDatagram, timeoutMs: 150)
    }
    #expect(rawTimeout)
  }

  @Test("binding timeout recovers on the same socket and maps Binding Error codes")
  func timeoutRecoveryAndBindingError() async throws {
    let server = LoopbackUdpPunchServer(authorized: [])
    defer { server.stop() }
    let serverPort = try await server.start()
    server.setDropBinding(true)
    let client = try UdpPunchClient(
      host: "127.0.0.1",
      port: serverPort,
      configuration: UdpPunchConfiguration(allowLoopback: true, bindingTimeoutMs: 150)
    )
    defer { client.cancel() }

    let start = DispatchTime.now().uptimeNanoseconds
    let timedOut = await throwsPunchError(.timedOut) { try await client.bindingRequest(timeoutMs: 150) }
    let elapsedMs = Int64((DispatchTime.now().uptimeNanoseconds - start) / 1_000_000)
    #expect(timedOut)
    #expect(elapsedMs < 1_500)

    server.setDropBinding(false)
    let recovered = try await client.bindingRequest(timeoutMs: 500)
    #expect(recovered.mappedAddress.ip.isLoopback)

    server.setBindingError((code: 400, reason: "Bad Request"))
    let rejected = await throwsPunchError(.bindingRejected(code: 400, reason: "Bad Request")) {
      try await client.bindingRequest(timeoutMs: 500)
    }
    #expect(rejected)
  }

  @Test("networkGeneration change cancels in-flight probe, drops stale reply and rebuilds socket")
  func networkGenerationCancelsInflight() async throws {
    let server = LoopbackUdpPunchServer(authorized: [])
    defer { server.stop() }
    server.setBindingDelayMs(300)
    let serverPort = try await server.start()
    let client = try UdpPunchClient(
      host: "127.0.0.1",
      port: serverPort,
      configuration: UdpPunchConfiguration(
        networkGeneration: 1,
        networkContextKey: "ctx-old",
        allowLoopback: true,
        bindingTimeoutMs: 1_000
      )
    )
    defer { client.cancel() }

    let task = Task { try await client.bindingRequest(timeoutMs: 1_000) }
    let sawRequest = await eventually(timeoutMs: 1_000) { server.snapshot().bindingRequests >= 1 }
    #expect(sawRequest)
    client.updateNetworkContext(networkGeneration: 2, networkContextKey: "ctx-new")

    let oldCancelled = await throwsPunchError(.networkContextChanged) { _ = try await task.value }
    #expect(oldCancelled)
    #expect(client.currentNetworkGeneration == 2)
    #expect(client.currentNetworkContextKey == "ctx-new")

    server.setBindingDelayMs(0)
    let fresh = try await client.bindingRequest(timeoutMs: 800)
    #expect(fresh.networkGeneration == 2)
    #expect(fresh.networkContextKey == "ctx-new")
    try? await Task.sleep(for: .milliseconds(350))
    #expect(client.activeLocalPort == fresh.localPort)
    #expect(server.snapshot().sourcePorts.count >= 2)
    let ports = server.snapshot().sourcePorts
    #expect(ports.contains(fresh.mappedAddress.port))
  }

  @Test("keepalive runs on the same UDP socket and stops cleanly")
  func keepaliveLifecycle() async throws {
    let server = LoopbackUdpPunchServer(authorized: [])
    defer { server.stop() }
    let serverPort = try await server.start()
    let client = try UdpPunchClient(
      host: "127.0.0.1",
      port: serverPort,
      configuration: UdpPunchConfiguration(
        networkGeneration: 5,
        networkContextKey: "keepalive-ctx",
        allowLoopback: true,
        bindingTimeoutMs: 500
      )
    )
    defer { client.cancel() }
    let recorder = KeepaliveRecorder()
    client.startKeepalive(intervalMs: 50) { update in recorder.append(update) }

    let gotThree = await eventually(timeoutMs: 1_500) { recorder.successMeasurements.count >= 3 }
    #expect(gotThree)
    let samples = recorder.successMeasurements
    #expect(samples.allSatisfy { $0.networkGeneration == 5 && $0.networkContextKey == "keepalive-ctx" })
    #expect(Set(samples.compactMap(\.localPort)).count == 1)

    client.stopKeepalive()
    try? await Task.sleep(for: .milliseconds(80))
    let settledCount = recorder.count
    try? await Task.sleep(for: .milliseconds(150))
    #expect(recorder.count == settledCount)
  }
}