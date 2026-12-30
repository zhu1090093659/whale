import Foundation
import Network

public enum WHLP {
  public static let cookieByteCount = 32
  public static let protocolVersion = 1

  public static func makeCookie() -> Data {
    var generator = SystemRandomNumberGenerator()
    var bytes = (0..<cookieByteCount).map { _ in UInt8.random(in: 0...255, using: &generator) }
    if bytes.allSatisfy({ $0 == 0 }) { bytes[0] = 1 }
    return Data(bytes)
  }

  public static func isValidCookie(_ cookie: Data) -> Bool {
    cookie.count == cookieByteCount && cookie.contains(where: { $0 != 0 })
  }

  public static func makeCheckDatagram(_ cookie: Data) throws -> Data {
    guard isValidCookie(cookie) else { throw UdpPunchError.invalidCookie }
    return cookie
  }
}

public enum WHLPCookieCheckMode: String, Sendable, Equatable {
  case rawDatagram
  case stunBinding
}

public struct UdpMappedAddress: Sendable, Equatable, Hashable {
  public let ip: IPAddressInfo
  public let port: UInt16

  public init(ip: IPAddressInfo, port: UInt16) {
    self.ip = ip
    self.port = port
  }

  public var canonicalString: String {
    ip.isIPv6 ? "[\(ip.canonicalString)]:\(port)" : "\(ip.canonicalString):\(port)"
  }
}

public struct STUNParsedBinding: Sendable, Equatable {
  public let transactionID: Data
  public let mappedAddress: UdpMappedAddress
  public let echoedCookie: Data?
}

public struct STUNParsedRequest: Sendable, Equatable {
  public let transactionID: Data
  public let punchCookie: Data?
}

public enum UdpPunchError: Error, Sendable, Equatable {
  case invalidTransactionID
  case invalidCookie
  case invalidEndpoint
  case cancelled
  case networkContextChanged
  case timedOut
  case connectionFailed(String)
  case malformedPacket(String)
  case badFingerprint
  case transactionIDMismatch
  case missingXorMappedAddress
  case cookieEchoMismatch
  case unexpectedMessageType(UInt16)
  case bindingRejected(code: Int, reason: String)
}

public enum STUNWire {
  public static let headerSize = 20
  public static let magicCookie: UInt32 = 0x2112A442
  public static let typeBindingRequest: UInt16 = 0x0001
  public static let typeBindingSuccess: UInt16 = 0x0101
  public static let typeBindingError: UInt16 = 0x0111
  public static let attrErrorCode: UInt16 = 0x0009
  public static let attrXorMappedAddress: UInt16 = 0x0020
  public static let attrFingerprint: UInt16 = 0x8028
  public static let attrPunchCookie: UInt16 = 0xC001
  public static let fingerprintXor: UInt32 = 0x5354554E
  public static let transactionIDByteCount = 12
  public static let maxDatagramBytes = 1200

  private struct TLV {
    let type: UInt16
    let value: [UInt8]
  }

  public static func makeTransactionID() -> Data {
    var generator = SystemRandomNumberGenerator()
    return Data((0..<transactionIDByteCount).map { _ in UInt8.random(in: 0...255, using: &generator) })
  }

  public static func encodeRawCookieCheck(_ cookie: Data) throws -> Data {
    try WHLP.makeCheckDatagram(cookie)
  }

  public static func encodeBindingRequest(transactionID: Data, cookie: Data? = nil) throws -> Data {
    guard transactionID.count == transactionIDByteCount else { throw UdpPunchError.invalidTransactionID }
    var attrs: [(UInt16, [UInt8])] = []
    if let cookie {
      guard WHLP.isValidCookie(cookie) else { throw UdpPunchError.invalidCookie }
      attrs.append((attrPunchCookie, [UInt8](cookie)))
    }
    return encodeMessage(
      type: typeBindingRequest,
      transactionID: transactionID,
      attributes: attrs,
      includeFingerprint: true
    )
  }

  public static func encodeBindingSuccess(
    transactionID: Data,
    mapped: UdpMappedAddress,
    echoedCookie: Data? = nil
  ) throws -> Data {
    guard transactionID.count == transactionIDByteCount else { throw UdpPunchError.invalidTransactionID }
    let mappedValue = encodeMappedAddress(mapped, transactionID: transactionID)
    var attrs: [(UInt16, [UInt8])] = [(attrXorMappedAddress, mappedValue)]
    if let echoedCookie {
      guard echoedCookie.count == WHLP.cookieByteCount else { throw UdpPunchError.invalidCookie }
      attrs.append((attrPunchCookie, [UInt8](echoedCookie)))
    }
    return encodeMessage(
      type: typeBindingSuccess,
      transactionID: transactionID,
      attributes: attrs,
      includeFingerprint: true
    )
  }

  public static func encodeBindingError(transactionID: Data, code: Int, reason: String) throws -> Data {
    guard transactionID.count == transactionIDByteCount else { throw UdpPunchError.invalidTransactionID }
    let bounded = (300...699).contains(code) ? code : 400
    var value: [UInt8] = [0, 0, UInt8(bounded / 100), UInt8(bounded % 100)]
    value.append(contentsOf: Array(reason.utf8))
    return encodeMessage(
      type: typeBindingError,
      transactionID: transactionID,
      attributes: [(attrErrorCode, value)],
      includeFingerprint: true
    )
  }

  public static func parseBindingRequest(_ data: Data) throws -> STUNParsedRequest {
    let bytes = [UInt8](data)
    let parsed = try parseFraming(bytes, requireFingerprint: false)
    guard parsed.type == typeBindingRequest else { throw UdpPunchError.unexpectedMessageType(parsed.type) }
    if let cookieAttr = parsed.attributes.first(where: { $0.type == attrPunchCookie }) {
      guard cookieAttr.value.count == WHLP.cookieByteCount else {
        throw UdpPunchError.malformedPacket("invalid PUNCH_COOKIE length")
      }
      return STUNParsedRequest(transactionID: parsed.transactionID, punchCookie: Data(cookieAttr.value))
    }
    return STUNParsedRequest(transactionID: parsed.transactionID, punchCookie: nil)
  }

  // Public Binding servers may omit FINGERPRINT. parseFraming still verifies it whenever present.
  static func discoveryBinding(_ data: Data, transactionID: Data) throws -> UdpMappedAddress {
    let parsed = try parseFraming(Array(data), requireFingerprint: false)
    let mappings = parsed.attributes.filter { $0.type == attrXorMappedAddress }
    guard parsed.type == typeBindingSuccess, parsed.transactionID == transactionID,
          mappings.count == 1, let mapped = mappings.first else {
      throw UdpPunchError.malformedPacket("unmatched Binding response")
    }
    return try decodeMappedAddress(mapped.value, transactionID: transactionID)
  }

  public static func parseBindingResponse(
    _ data: Data,
    expectedTransactionID: Data,
    expectedCookie: Data? = nil
  ) throws -> STUNParsedBinding {
    guard expectedTransactionID.count == transactionIDByteCount else {
      throw UdpPunchError.invalidTransactionID
    }
    let bytes = [UInt8](data)
    let parsed = try parseFraming(bytes, requireFingerprint: true)
    guard parsed.transactionID == expectedTransactionID else { throw UdpPunchError.transactionIDMismatch }
    if parsed.type == typeBindingError {
      throw decodeBindingError(parsed.attributes)
    }
    guard parsed.type == typeBindingSuccess else { throw UdpPunchError.unexpectedMessageType(parsed.type) }
    guard let mappedTLV = parsed.attributes.first(where: { $0.type == attrXorMappedAddress }) else {
      throw UdpPunchError.missingXorMappedAddress
    }
    let mapped = try decodeMappedAddress(mappedTLV.value, transactionID: expectedTransactionID)
    let echoed = parsed.attributes.first(where: { $0.type == attrPunchCookie }).map { Data($0.value) }
    if let expectedCookie, echoed != expectedCookie {
      throw UdpPunchError.cookieEchoMismatch
    }
    return STUNParsedBinding(transactionID: parsed.transactionID, mappedAddress: mapped, echoedCookie: echoed)
  }

  private static func parseFraming(
    _ bytes: [UInt8],
    requireFingerprint: Bool
  ) throws -> (type: UInt16, transactionID: Data, attributes: [TLV]) {
    guard bytes.count >= headerSize, bytes.count <= maxDatagramBytes, (bytes[0] & 0xC0) == 0 else {
      throw UdpPunchError.malformedPacket("invalid STUN header")
    }
    guard readUInt32(bytes, at: 4) == magicCookie else {
      throw UdpPunchError.malformedPacket("bad magic cookie")
    }
    let declared = Int(readUInt16(bytes, at: 2))
    guard declared % 4 == 0, declared + headerSize == bytes.count else {
      throw UdpPunchError.malformedPacket("STUN length mismatch")
    }
    var attributes: [TLV] = []
    var offset = headerSize
    var fingerprintSeen = false
    while offset < bytes.count {
      guard !fingerprintSeen else {
        throw UdpPunchError.malformedPacket("attribute after FINGERPRINT")
      }
      guard offset + 4 <= bytes.count else {
        throw UdpPunchError.malformedPacket("truncated attribute header")
      }
      let type = readUInt16(bytes, at: offset)
      let length = Int(readUInt16(bytes, at: offset + 2))
      let end = offset + 4 + ((length + 3) & ~3)
      guard end <= bytes.count else {
        throw UdpPunchError.malformedPacket("truncated attribute value")
      }
      if type == attrFingerprint {
        guard length == 4, end == bytes.count else {
          throw UdpPunchError.malformedPacket("invalid FINGERPRINT placement")
        }
        let expectedCRC = crc32IEEE(bytes[0..<offset]) ^ fingerprintXor
        guard readUInt32(bytes, at: offset + 4) == expectedCRC else { throw UdpPunchError.badFingerprint }
        fingerprintSeen = true
      }
      attributes.append(TLV(type: type, value: Array(bytes[(offset + 4)..<(offset + 4 + length)])))
      offset = end
    }
    if requireFingerprint && !fingerprintSeen {
      throw UdpPunchError.malformedPacket("missing FINGERPRINT")
    }
    return (readUInt16(bytes, at: 0), Data(bytes[8..<20]), attributes)
  }

  private static func decodeMappedAddress(_ value: [UInt8], transactionID: Data) throws -> UdpMappedAddress {
    guard value.count >= 4, value[0] == 0 else {
      throw UdpPunchError.malformedPacket("invalid XOR-MAPPED-ADDRESS header")
    }
    let port = readUInt16(value, at: 2) ^ UInt16(magicCookie >> 16)
    switch value[1] {
    case 1:
      guard value.count == 8 else { throw UdpPunchError.malformedPacket("bad IPv4 XOR-MAPPED length") }
      let ipBytes = (0..<4).map { index -> UInt8 in
        let shift = UInt32(24 - index * 8)
        return value[4 + index] ^ UInt8((magicCookie >> shift) & 0xFF)
      }
      guard let ip = IPAddressInfo(bytes: ipBytes) else { throw UdpPunchError.missingXorMappedAddress }
      return UdpMappedAddress(ip: ip, port: port)
    case 2:
      guard value.count == 20 else { throw UdpPunchError.malformedPacket("bad IPv6 XOR-MAPPED length") }
      var mask: [UInt8] = [0x21, 0x12, 0xA4, 0x42]
      mask.append(contentsOf: [UInt8](transactionID))
      let ipBytes = (0..<16).map { value[4 + $0] ^ mask[$0] }
      guard let ip = IPAddressInfo(bytes: ipBytes) else { throw UdpPunchError.missingXorMappedAddress }
      return UdpMappedAddress(ip: ip, port: port)
    default:
      throw UdpPunchError.malformedPacket("unsupported XOR-MAPPED family")
    }
  }

  private static func encodeMappedAddress(_ mapped: UdpMappedAddress, transactionID: Data) -> [UInt8] {
    var out: [UInt8] = [0, mapped.ip.isIPv4 ? 1 : 2]
    appendUInt16(mapped.port ^ UInt16(magicCookie >> 16), to: &out)
    if mapped.ip.isIPv4 {
      for (index, byte) in mapped.ip.bytes.enumerated() {
        let shift = UInt32(24 - index * 8)
        out.append(byte ^ UInt8((magicCookie >> shift) & 0xFF))
      }
    } else {
      var mask: [UInt8] = [0x21, 0x12, 0xA4, 0x42]
      mask.append(contentsOf: [UInt8](transactionID))
      for index in 0..<16 { out.append(mapped.ip.bytes[index] ^ mask[index]) }
    }
    return out
  }

  private static func decodeBindingError(_ attributes: [TLV]) -> UdpPunchError {
    guard let attr = attributes.first(where: { $0.type == attrErrorCode }),
          attr.value.count >= 4, attr.value[2] >= 1, attr.value[2] <= 6, attr.value[3] < 100 else {
      return .bindingRejected(code: 400, reason: "Binding error")
    }
    let code = Int(attr.value[2]) * 100 + Int(attr.value[3])
    return .bindingRejected(code: code, reason: String(decoding: attr.value.dropFirst(4), as: UTF8.self))
  }

  private static func encodeMessage(
    type: UInt16,
    transactionID: Data,
    attributes: [(UInt16, [UInt8])],
    includeFingerprint: Bool
  ) -> Data {
    var body: [UInt8] = []
    for (attrType, value) in attributes {
      appendUInt16(attrType, to: &body)
      appendUInt16(UInt16(value.count), to: &body)
      body.append(contentsOf: value)
      let remainder = value.count % 4
      if remainder != 0 { body.append(contentsOf: [UInt8](repeating: 0, count: 4 - remainder)) }
    }
    let bodyLength = body.count + (includeFingerprint ? 8 : 0)
    var out: [UInt8] = []
    appendUInt16(type, to: &out)
    appendUInt16(UInt16(bodyLength), to: &out)
    appendUInt32(magicCookie, to: &out)
    out.append(contentsOf: [UInt8](transactionID))
    out.append(contentsOf: body)
    if includeFingerprint {
      let crc = crc32IEEE(out[0..<out.count]) ^ fingerprintXor
      appendUInt16(attrFingerprint, to: &out)
      appendUInt16(4, to: &out)
      appendUInt32(crc, to: &out)
    }
    return Data(out)
  }

  private static func appendUInt16(_ value: UInt16, to out: inout [UInt8]) {
    out.append(UInt8((value >> 8) & 0xFF))
    out.append(UInt8(value & 0xFF))
  }

  private static func appendUInt32(_ value: UInt32, to out: inout [UInt8]) {
    out.append(UInt8((value >> 24) & 0xFF))
    out.append(UInt8((value >> 16) & 0xFF))
    out.append(UInt8((value >> 8) & 0xFF))
    out.append(UInt8(value & 0xFF))
  }

  private static func readUInt16(_ bytes: [UInt8], at index: Int) -> UInt16 {
    (UInt16(bytes[index]) << 8) | UInt16(bytes[index + 1])
  }

  private static func readUInt32(_ bytes: [UInt8], at index: Int) -> UInt32 {
    (UInt32(bytes[index]) << 24) | (UInt32(bytes[index + 1]) << 16) | (UInt32(bytes[index + 2]) << 8) | UInt32(bytes[index + 3])
  }

  private static func crc32IEEE(_ slice: ArraySlice<UInt8>) -> UInt32 {
    var crc: UInt32 = 0xFFFF_FFFF
    for byte in slice {
      crc ^= UInt32(byte)
      for _ in 0..<8 {
        crc = (crc & 1) != 0 ? (crc >> 1) ^ 0xEDB8_8320 : (crc >> 1)
      }
    }
    return crc ^ 0xFFFF_FFFF
  }
}

public struct UdpPunchConfiguration: Sendable, Equatable {
  public var networkGeneration: UInt64
  public var networkContextKey: String
  public var requiredInterfaceTypeName: String?
  public var allowLoopback: Bool
  public var connectTimeoutMs: Int64
  public var bindingTimeoutMs: Int64
  public var cookieTimeoutMs: Int64
  public var keepaliveIntervalMs: Int64

  public init(
    networkGeneration: UInt64 = 1,
    networkContextKey: String = "default",
    requiredInterfaceTypeName: String? = nil,
    allowLoopback: Bool = false,
    connectTimeoutMs: Int64 = 3_000,
    bindingTimeoutMs: Int64 = 3_000,
    cookieTimeoutMs: Int64 = 3_000,
    keepaliveIntervalMs: Int64 = 15_000
  ) {
    self.networkGeneration = networkGeneration
    self.networkContextKey = networkContextKey
    self.requiredInterfaceTypeName = requiredInterfaceTypeName
    self.allowLoopback = allowLoopback
    self.connectTimeoutMs = max(50, connectTimeoutMs)
    self.bindingTimeoutMs = max(50, bindingTimeoutMs)
    self.cookieTimeoutMs = max(50, cookieTimeoutMs)
    self.keepaliveIntervalMs = max(20, keepaliveIntervalMs)
  }
}

public struct UdpBindingMeasurement: Sendable, Equatable {
  public let mappedAddress: UdpMappedAddress
  public let localPort: UInt16?
  public let rttMs: Int64
  public let networkGeneration: UInt64
  public let networkContextKey: String
}

public struct WHLPExchangeResult: Sendable, Equatable {
  public let mode: WHLPCookieCheckMode
  public let cookie: Data
  public let mappedAddress: UdpMappedAddress?
  public let localPort: UInt16?
  public let rttMs: Int64
  public let networkGeneration: UInt64
  public let networkContextKey: String
}

public struct UdpPunchStatistics: Sendable, Equatable {
  public var bindingCount: Int = 0
  public var keepaliveSent: Int = 0
  public var keepaliveSucceeded: Int = 0
  public var keepaliveFailed: Int = 0
  public var lastMappedAddress: UdpMappedAddress? = nil

  public init() {}
}

public struct UdpPunchKeepaliveUpdate: Sendable, Equatable {
  public let measurement: UdpBindingMeasurement?
  public let error: UdpPunchError?
}

private enum ExchangeKind {
  case binding(expectCookieEcho: Bool)
  case rawCookie(Data)
}

private enum ExchangePayload {
  case binding(UdpBindingMeasurement)
  case rawCookie(WHLPExchangeResult)
}

private final class PendingUdpExchange: @unchecked Sendable {
  let id = UUID()
  let socketID: UUID
  let epoch: UInt64
  let sequence: UInt64
  let kind: ExchangeKind
  let transactionID: Data?
  let expectedCookie: Data?
  let networkGeneration: UInt64
  let networkContextKey: String
  let startedUptimeNs: UInt64 = DispatchTime.now().uptimeNanoseconds

  private let lock = NSLock()
  private var continuation: CheckedContinuation<ExchangePayload, any Error>?
  private var timeoutItem: DispatchWorkItem?
  private var finished = false

  init(
    socketID: UUID,
    epoch: UInt64,
    sequence: UInt64,
    kind: ExchangeKind,
    transactionID: Data?,
    expectedCookie: Data?,
    networkGeneration: UInt64,
    networkContextKey: String,
    continuation: CheckedContinuation<ExchangePayload, any Error>
  ) {
    self.socketID = socketID
    self.epoch = epoch
    self.sequence = sequence
    self.kind = kind
    self.transactionID = transactionID
    self.expectedCookie = expectedCookie
    self.networkGeneration = networkGeneration
    self.networkContextKey = networkContextKey
    self.continuation = continuation
  }

  func setTimeoutItem(_ item: DispatchWorkItem) {
    let finishedNow: Bool = lock.withLock {
      if finished { return true }
      timeoutItem = item
      return false
    }
    if finishedNow { item.cancel() }
  }

  func finish(_ result: Result<ExchangePayload, any Error>) -> Bool {
    let extracted: (CheckedContinuation<ExchangePayload, any Error>, DispatchWorkItem?)? = lock.withLock {
      guard !finished, let continuation else { return nil }
      finished = true
      self.continuation = nil
      let item = timeoutItem
      timeoutItem = nil
      return (continuation, item)
    }
    guard let (continuation, item) = extracted else { return false }
    item?.cancel()
    continuation.resume(with: result)
    return true
  }
}

private final class ActiveUdpSocket: @unchecked Sendable {
  let id = UUID()
  let epoch: UInt64
  let networkGeneration: UInt64
  let networkContextKey: String
  let connection: NWConnection
  var ready = false
  var closed = false
  var receiveStarted = false
  var localPort: UInt16?
  var readyTimeoutItem: DispatchWorkItem?
  var readyWaiters: [CheckedContinuation<ActiveUdpSocket, any Error>] = []

  init(epoch: UInt64, networkGeneration: UInt64, networkContextKey: String, connection: NWConnection) {
    self.epoch = epoch
    self.networkGeneration = networkGeneration
    self.networkContextKey = networkContextKey
    self.connection = connection
  }
}

private struct UdpSocketTeardown {
  let socket: ActiveUdpSocket?
  let socketWaiters: [CheckedContinuation<ActiveUdpSocket, any Error>]
  let pending: [PendingUdpExchange]

  func execute(reason: UdpPunchError) {
    if let socket {
      socket.readyTimeoutItem?.cancel()
      socket.readyTimeoutItem = nil
      socket.connection.stateUpdateHandler = nil
      socket.connection.cancel()
    }
    for waiter in socketWaiters { waiter.resume(throwing: reason) }
    for exchange in pending { _ = exchange.finish(.failure(reason)) }
  }
}

public final class UdpPunchClient: @unchecked Sendable {
  // System HTTP/3 availability is not a UDP QUIC dataplane or NAT reachability proof.
  public static let announcesQUIC = false
  public static let quicImplemented = false
  public static let advertisesNatHolePunchCapability = false
  public static let physicalDeviceVerified = false
  public static let advertisedTransportCapabilities: Set<String> = []

  private let host: String
  private let port: UInt16
  private let configuration: UdpPunchConfiguration
  private let queue: DispatchQueue
  private let lock = NSLock()
  private var closed = false
  private var contextEpoch: UInt64 = 1
  private var sequence: UInt64 = 0
  private var networkGeneration: UInt64
  private var networkContextKey: String
  private var activeSocket: ActiveUdpSocket?
  private var pendingExchanges: [UUID: PendingUdpExchange] = [:]
  private var statistics = UdpPunchStatistics()
  private var keepaliveRunning = false
  private var keepaliveInFlight = false
  private var keepaliveToken: UInt64 = 0
  private var keepaliveCallback: (@Sendable (UdpPunchKeepaliveUpdate) -> Void)?

  public init(
    host: String,
    port: UInt16,
    configuration: UdpPunchConfiguration = UdpPunchConfiguration(),
    queue: DispatchQueue = DispatchQueue(label: "dev.whale.udp-punch-experiment")
  ) throws {
    guard port != 0, !host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      throw UdpPunchError.invalidEndpoint
    }
    let interfaceType = Self.interfaceType(for: configuration.requiredInterfaceTypeName)
    if configuration.requiredInterfaceTypeName != nil && interfaceType == nil {
      throw UdpPunchError.invalidEndpoint
    }
    let parsedIP = IPAddressInfo.parseAddress(host: host)
    let isLoopback = (parsedIP?.isLoopback ?? false) || host.lowercased() == "localhost"
    if isLoopback && !configuration.allowLoopback && interfaceType != .loopback {
      throw UdpPunchError.invalidEndpoint
    }
    self.host = host
    self.port = port
    self.configuration = configuration
    self.networkGeneration = configuration.networkGeneration
    self.networkContextKey = configuration.networkContextKey
    self.queue = queue
  }

  deinit { cancel() }

  public var currentNetworkGeneration: UInt64 { lock.withLock { networkGeneration } }
  public var currentNetworkContextKey: String { lock.withLock { networkContextKey } }
  public var currentStatistics: UdpPunchStatistics { lock.withLock { statistics } }
  public var activeLocalPort: UInt16? { lock.withLock { activeSocket?.localPort } }
  public var advertisedCapabilities: Set<String> { Self.advertisedTransportCapabilities }

  public func updateNetworkContext(networkGeneration: UInt64, networkContextKey: String) {
    let teardown: UdpSocketTeardown? = lock.withLock {
      guard !closed,
            self.networkGeneration != networkGeneration || self.networkContextKey != networkContextKey else {
        return nil
      }
      self.networkGeneration = networkGeneration
      self.networkContextKey = networkContextKey
      contextEpoch &+= 1
      return makeTeardownLocked()
    }
    teardown?.execute(reason: .networkContextChanged)
  }

  public func cancel() {
    let teardown: UdpSocketTeardown? = lock.withLock {
      guard !closed else { return nil }
      closed = true
      return makeTeardownLocked()
    }
    teardown?.execute(reason: .cancelled)
  }

  public func bindingRequest(timeoutMs: Int64? = nil) async throws -> UdpBindingMeasurement {
    let socket = try await ensureReadySocket()
    let requestID = STUNWire.makeTransactionID()
    let requestData = try STUNWire.encodeBindingRequest(transactionID: requestID)
    let payload = try await performExchange(
      on: socket,
      kind: .binding(expectCookieEcho: false),
      transactionID: requestID,
      expectedCookie: nil,
      requestData: requestData,
      timeoutMs: timeoutMs ?? configuration.bindingTimeoutMs
    )
    guard case .binding(let measurement) = payload else {
      throw UdpPunchError.unexpectedMessageType(STUNWire.typeBindingSuccess)
    }
    return measurement
  }

  public func checkCookie(
    _ cookie: Data,
    mode: WHLPCookieCheckMode = .rawDatagram,
    timeoutMs: Int64? = nil
  ) async throws -> WHLPExchangeResult {
    guard WHLP.isValidCookie(cookie) else { throw UdpPunchError.invalidCookie }
    let socket = try await ensureReadySocket()
    switch mode {
    case .rawDatagram:
      let payload = try await performExchange(
        on: socket,
        kind: .rawCookie(cookie),
        transactionID: nil,
        expectedCookie: nil,
        requestData: try WHLP.makeCheckDatagram(cookie),
        timeoutMs: timeoutMs ?? configuration.cookieTimeoutMs
      )
      guard case .rawCookie(let result) = payload else { throw UdpPunchError.cookieEchoMismatch }
      return result
    case .stunBinding:
      let requestID = STUNWire.makeTransactionID()
      let requestData = try STUNWire.encodeBindingRequest(transactionID: requestID, cookie: cookie)
      let payload = try await performExchange(
        on: socket,
        kind: .binding(expectCookieEcho: true),
        transactionID: requestID,
        expectedCookie: cookie,
        requestData: requestData,
        timeoutMs: timeoutMs ?? configuration.cookieTimeoutMs
      )
      guard case .binding(let binding) = payload else {
        throw UdpPunchError.cookieEchoMismatch
      }
      return WHLPExchangeResult(
        mode: .stunBinding,
        cookie: cookie,
        mappedAddress: binding.mappedAddress,
        localPort: binding.localPort,
        rttMs: binding.rttMs,
        networkGeneration: binding.networkGeneration,
        networkContextKey: binding.networkContextKey
      )
    }
  }

  public func startKeepalive(
    intervalMs: Int64? = nil,
    onUpdate: (@Sendable (UdpPunchKeepaliveUpdate) -> Void)? = nil
  ) {
    let interval = max(20, intervalMs ?? configuration.keepaliveIntervalMs)
    let token: UInt64 = lock.withLock {
      guard !closed else { return 0 }
      keepaliveToken &+= 1
      keepaliveRunning = true
      keepaliveInFlight = false
      keepaliveCallback = onUpdate
      return keepaliveToken
    }
    guard token != 0 else { return }
    scheduleKeepalive(token: token, intervalMs: interval)
  }

  public func stopKeepalive() {
    lock.withLock {
      keepaliveRunning = false
      keepaliveToken &+= 1
      keepaliveInFlight = false
      keepaliveCallback = nil
    }
  }

  private func makeTeardownLocked() -> UdpSocketTeardown {
    keepaliveRunning = false
    keepaliveToken &+= 1
    keepaliveInFlight = false
    keepaliveCallback = nil
    let socket = activeSocket
    activeSocket = nil
    var socketWaiters: [CheckedContinuation<ActiveUdpSocket, any Error>] = []
    if let socket {
      socket.closed = true
      socket.ready = false
      socketWaiters = socket.readyWaiters
      socket.readyWaiters.removeAll()
    }
    let pending = Array(pendingExchanges.values)
    pendingExchanges.removeAll()
    return UdpSocketTeardown(socket: socket, socketWaiters: socketWaiters, pending: pending)
  }

  private func ensureReadySocket() async throws -> ActiveUdpSocket {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<ActiveUdpSocket, any Error>) in
      var toStart: ActiveUdpSocket?
      var immediate: Result<ActiveUdpSocket, any Error>?
      lock.lock()
      if closed || Task.isCancelled {
        lock.unlock()
        continuation.resume(throwing: UdpPunchError.cancelled)
        return
      }
      if let existing = activeSocket, existing.epoch == contextEpoch, !existing.closed {
        if existing.ready {
          immediate = .success(existing)
        } else {
          existing.readyWaiters.append(continuation)
        }
      } else {
        let created = makeSocketLocked()
        activeSocket = created
        created.readyWaiters.append(continuation)
        toStart = created
      }
      lock.unlock()
      if let immediate { continuation.resume(with: immediate) }
      if let toStart { queue.async { self.startSocket(toStart) } }
    }
  }

  private func makeSocketLocked() -> ActiveUdpSocket {
    let params = NWParameters(dtls: nil, udp: NWProtocolUDP.Options())
    params.includePeerToPeer = false
    if let interfaceType = Self.interfaceType(for: configuration.requiredInterfaceTypeName) {
      params.requiredInterfaceType = interfaceType
    }
    let portValue = NWEndpoint.Port(rawValue: port) ?? .any
    let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(host), port: portValue)
    let connection = NWConnection(to: endpoint, using: params)
    return ActiveUdpSocket(
      epoch: contextEpoch,
      networkGeneration: networkGeneration,
      networkContextKey: networkContextKey,
      connection: connection
    )
  }

  private func startSocket(_ socket: ActiveUdpSocket) {
    let connectTimeoutMs = configuration.connectTimeoutMs
    socket.connection.stateUpdateHandler = { [weak self, weak socket] state in
      guard let self, let socket else { return }
      switch state {
      case .ready:
        self.handleSocketReady(socket)
      case .failed(let error):
        self.failSocket(socket, reason: .connectionFailed(error.localizedDescription))
      case .cancelled:
        self.failSocket(socket, reason: .cancelled)
      default:
        break
      }
    }
    lock.lock()
    guard !socket.closed, activeSocket?.id == socket.id else {
      lock.unlock()
      return
    }
    let timeoutItem = DispatchWorkItem { [weak self, weak socket] in
      guard let self, let socket else { return }
      self.failSocket(socket, reason: .timedOut, onlyIfNotReady: true)
    }
    socket.readyTimeoutItem = timeoutItem
    lock.unlock()
    socket.connection.start(queue: queue)
    queue.asyncAfter(deadline: .now() + .milliseconds(Int(connectTimeoutMs)), execute: timeoutItem)
  }

  private func handleSocketReady(_ socket: ActiveUdpSocket) {
    lock.lock()
    guard !socket.closed, activeSocket?.id == socket.id, socket.epoch == contextEpoch else {
      lock.unlock()
      socket.connection.cancel()
      return
    }
    socket.ready = true
    socket.localPort = Self.localPort(of: socket.connection)
    let timeoutItem = socket.readyTimeoutItem
    socket.readyTimeoutItem = nil
    let waiters = socket.readyWaiters
    socket.readyWaiters.removeAll()
    let shouldStartReceive = !socket.receiveStarted
    socket.receiveStarted = true
    lock.unlock()
    timeoutItem?.cancel()
    for waiter in waiters { waiter.resume(returning: socket) }
    if shouldStartReceive { receiveNext(on: socket) }
  }

  private func failSocket(
    _ socket: ActiveUdpSocket,
    reason: UdpPunchError,
    onlyIfNotReady: Bool = false
  ) {
    lock.lock()
    guard !socket.closed, !(onlyIfNotReady && socket.ready) else {
      lock.unlock()
      return
    }
    socket.closed = true
    socket.ready = false
    let timeoutItem = socket.readyTimeoutItem
    socket.readyTimeoutItem = nil
    let socketWaiters = socket.readyWaiters
    socket.readyWaiters.removeAll()
    if activeSocket?.id == socket.id { activeSocket = nil }
    var failedPending: [PendingUdpExchange] = []
    for (key, exchange) in pendingExchanges where exchange.socketID == socket.id {
      failedPending.append(exchange)
      pendingExchanges.removeValue(forKey: key)
    }
    lock.unlock()
    timeoutItem?.cancel()
    socket.connection.stateUpdateHandler = nil
    socket.connection.cancel()
    for waiter in socketWaiters { waiter.resume(throwing: reason) }
    for exchange in failedPending { _ = exchange.finish(.failure(reason)) }
  }

  private func receiveNext(on socket: ActiveUdpSocket) {
    let shouldReceive = lock.withLock {
      !socket.closed && socket.ready && activeSocket?.id == socket.id && socket.epoch == contextEpoch
    }
    guard shouldReceive else { return }
    socket.connection.receiveMessage { [weak self, weak socket] content, _, _, error in
      guard let self, let socket else { return }
      self.handleIncoming(content: content, error: error, on: socket)
    }
  }

  private func handleIncoming(content: Data?, error: NWError?, on socket: ActiveUdpSocket) {
    if let error {
      failSocket(socket, reason: .connectionFailed(error.localizedDescription))
      return
    }
    defer { receiveNext(on: socket) }
    guard let content, !content.isEmpty else { return }
    let nowNs = DispatchTime.now().uptimeNanoseconds

    if content.count == WHLP.cookieByteCount {
      lock.lock()
      guard isCurrentLocked(socket) else {
        lock.unlock()
        return
      }
      let matches = pendingExchanges.values.filter {
        if case .rawCookie(let expected) = $0.kind { return $0.socketID == socket.id && expected == content }
        return false
      }.sorted { $0.sequence < $1.sequence }
      guard let pending = matches.first else {
        lock.unlock()
        return
      }
      pendingExchanges.removeValue(forKey: pending.id)
      let localPort = socket.localPort
      lock.unlock()
      let result = WHLPExchangeResult(
        mode: .rawDatagram,
        cookie: content,
        mappedAddress: nil,
        localPort: localPort,
        rttMs: Self.elapsedMs(since: pending.startedUptimeNs, nowNs: nowNs),
        networkGeneration: pending.networkGeneration,
        networkContextKey: pending.networkContextKey
      )
      _ = pending.finish(.success(.rawCookie(result)))
      return
    }

    let bytes = [UInt8](content)
    guard bytes.count >= STUNWire.headerSize else { return }
    guard (UInt32(bytes[4]) << 24) | (UInt32(bytes[5]) << 16) | (UInt32(bytes[6]) << 8) | UInt32(bytes[7]) == STUNWire.magicCookie else {
      return
    }
    let transactionID = Data(bytes[8..<20])
    lock.lock()
    guard isCurrentLocked(socket) else {
      lock.unlock()
      return
    }
    let candidates = pendingExchanges.values.filter {
      $0.socketID == socket.id && $0.transactionID == transactionID
    }
    guard let pending = candidates.first else {
      lock.unlock()
      return
    }
    pendingExchanges.removeValue(forKey: pending.id)
    let localPort = socket.localPort
    lock.unlock()

    do {
      let parsed = try STUNWire.parseBindingResponse(
        content,
        expectedTransactionID: transactionID,
        expectedCookie: pending.expectedCookie
      )
      let measurement = UdpBindingMeasurement(
        mappedAddress: parsed.mappedAddress,
        localPort: localPort,
        rttMs: Self.elapsedMs(since: pending.startedUptimeNs, nowNs: nowNs),
        networkGeneration: pending.networkGeneration,
        networkContextKey: pending.networkContextKey
      )
      lock.withLock {
        statistics.bindingCount += 1
        statistics.lastMappedAddress = parsed.mappedAddress
      }
      _ = pending.finish(.success(.binding(measurement)))
    } catch let punchError as UdpPunchError {
      _ = pending.finish(.failure(punchError))
    } catch {
      _ = pending.finish(.failure(UdpPunchError.connectionFailed(error.localizedDescription)))
    }
  }

  private func isCurrentLocked(_ socket: ActiveUdpSocket) -> Bool {
    !closed && !socket.closed && activeSocket?.id == socket.id && socket.epoch == contextEpoch
  }

  private func performExchange(
    on socket: ActiveUdpSocket,
    kind: ExchangeKind,
    transactionID: Data?,
    expectedCookie: Data?,
    requestData: Data,
    timeoutMs: Int64
  ) async throws -> ExchangePayload {
    let timeoutMs = max(50, timeoutMs)
    return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<ExchangePayload, any Error>) in
      var pending: PendingUdpExchange?
      lock.lock()
      guard !closed, !Task.isCancelled else {
        lock.unlock()
        continuation.resume(throwing: UdpPunchError.cancelled)
        return
      }
      guard isCurrentLocked(socket) else {
        lock.unlock()
        continuation.resume(throwing: UdpPunchError.networkContextChanged)
        return
      }
      sequence &+= 1
      let created = PendingUdpExchange(
        socketID: socket.id,
        epoch: socket.epoch,
        sequence: sequence,
        kind: kind,
        transactionID: transactionID,
        expectedCookie: expectedCookie,
        networkGeneration: networkGeneration,
        networkContextKey: networkContextKey,
        continuation: continuation
      )
      pendingExchanges[created.id] = created
      pending = created
      lock.unlock()

      guard let pending else { return }
      let timeoutItem = DispatchWorkItem { [weak self, weak pending] in
        guard let self, let pending else { return }
        self.failPending(pending, error: .timedOut)
      }
      pending.setTimeoutItem(timeoutItem)
      queue.asyncAfter(deadline: .now() + .milliseconds(Int(timeoutMs)), execute: timeoutItem)
      socket.connection.send(content: requestData, completion: .contentProcessed { [weak self, weak pending] error in
        guard let error, let self, let pending else { return }
        self.failPending(pending, error: .connectionFailed(error.localizedDescription))
      })
    }
  }

  private func failPending(_ pending: PendingUdpExchange, error: UdpPunchError) {
    lock.withLock { pendingExchanges.removeValue(forKey: pending.id) }
    _ = pending.finish(.failure(error))
  }

  private func scheduleKeepalive(token: UInt64, intervalMs: Int64) {
    queue.asyncAfter(deadline: .now() + .milliseconds(Int(min(max(20, intervalMs), 60_000)))) { [weak self] in
      self?.runKeepaliveTick(token: token, intervalMs: intervalMs)
    }
  }

  private func runKeepaliveTick(token: UInt64, intervalMs: Int64) {
    let canRun = lock.withLock { () -> Bool in
      guard keepaliveRunning, keepaliveToken == token, !closed, !keepaliveInFlight else { return false }
      keepaliveInFlight = true
      statistics.keepaliveSent += 1
      return true
    }
    guard canRun else {
      let shouldReschedule = lock.withLock { keepaliveRunning && keepaliveToken == token && !closed }
      if shouldReschedule { scheduleKeepalive(token: token, intervalMs: intervalMs) }
      return
    }
    Task { [weak self] in
      guard let self else { return }
      do {
        let measurement = try await bindingRequest()
        completeKeepalive(token: token, intervalMs: intervalMs, update: UdpPunchKeepaliveUpdate(measurement: measurement, error: nil))
      } catch let punchError as UdpPunchError {
        completeKeepalive(token: token, intervalMs: intervalMs, update: UdpPunchKeepaliveUpdate(measurement: nil, error: punchError))
      } catch {
        completeKeepalive(token: token, intervalMs: intervalMs, update: UdpPunchKeepaliveUpdate(measurement: nil, error: .cancelled))
      }
    }
  }

  private func completeKeepalive(token: UInt64, intervalMs: Int64, update: UdpPunchKeepaliveUpdate) {
    let state: (callback: (@Sendable (UdpPunchKeepaliveUpdate) -> Void)?, shouldContinue: Bool) = lock.withLock {
      guard keepaliveRunning, keepaliveToken == token, !closed else { return (nil, false) }
      keepaliveInFlight = false
      if update.measurement != nil {
        statistics.keepaliveSucceeded += 1
      } else {
        statistics.keepaliveFailed += 1
      }
      return (keepaliveCallback, true)
    }
    guard state.shouldContinue else { return }
    if let callback = state.callback { callback(update) }
    scheduleKeepalive(token: token, intervalMs: intervalMs)
  }

  private static func localPort(of connection: NWConnection) -> UInt16? {
    guard let endpoint = connection.currentPath?.localEndpoint, case .hostPort(_, let port) = endpoint else {
      return nil
    }
    return port.rawValue
  }

  private static func interfaceType(for name: String?) -> NWInterface.InterfaceType? {
    switch name {
    case "wifi": return .wifi
    case "cellular": return .cellular
    case "wiredEthernet": return .wiredEthernet
    case "loopback": return .loopback
    default: return nil
    }
  }

  private static func elapsedMs(since startNs: UInt64, nowNs: UInt64) -> Int64 {
    Int64((nowNs >= startNs ? nowNs - startNs : 0) / 1_000_000)
  }
}
