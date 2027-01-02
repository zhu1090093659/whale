import CryptoKit
import Foundation

public struct BridgeAeadKeyMaterial: Sendable, Equatable {
  public let transcript: Data
  public let c2sKey: Data
  public let s2cKey: Data
  public let confirmInitiator: Data
  public let confirmResponder: Data
  public init(transcript: Data, c2sKey: Data, s2cKey: Data, confirmInitiator: Data, confirmResponder: Data) {
    self.transcript = transcript; self.c2sKey = c2sKey; self.s2cKey = s2cKey
    self.confirmInitiator = confirmInitiator; self.confirmResponder = confirmResponder
  }
}

public struct BridgeAeadWireOutcome: Sendable, Equatable {
  public let outboundControl: [String]
  public let innerTexts: [String]
  public let becameReady: Bool
  public init(outboundControl: [String] = [], innerTexts: [String] = [], becameReady: Bool = false) {
    self.outboundControl = outboundControl; self.innerTexts = innerTexts; self.becameReady = becameReady
  }
  public static let empty = BridgeAeadWireOutcome()
}

public enum BridgeAeadError: Error, Sendable, Equatable, LocalizedError {
  case refused(code: String)
  case handshakeFailed(String)
  case frameIntegrity(String)
  case frameInvalid(String)
  case unsealedFrame
  case pairingRequired
  case timedOut

  public var errorDescription: String? {
    switch self {
    case .refused(let code): return "AEAD handshake refused: \(code)"
    case .handshakeFailed(let detail): return "AEAD handshake failed: \(detail)"
    case .frameIntegrity(let detail): return detail.isEmpty ? "AEAD frame integrity check failed" : detail
    case .frameInvalid(let detail): return detail
    case .unsealedFrame: return "unsealed frame on AEAD session"
    case .pairingRequired: return "pairing required: a bootstrap token or device token is needed for public AEAD"
    case .timedOut: return "AEAD handshake timed out"
    }
  }

  public var refusalCode: String {
    switch self {
    case .refused(let code): return code.isEmpty ? "handshake-failed" : code
    case .pairingRequired: return "pairing-required"
    default: return "handshake-failed"
    }
  }

  public var bridgeFailure: BridgeFailure {
    if case .refused = self { return BridgeFailure(code: refusalCode, message: "AEAD handshake refused") }
    return BridgeFailure(code: refusalCode, message: errorDescription ?? "AEAD failure")
  }

  public var requestFailure: BridgeRequestFailure {
    .refused(bridgeFailure)
  }
}

struct AeadReplayWindow {
  static let capacity: UInt64 = 1024
  private var next: UInt64 = 0
  private var seen = [UInt32](repeating: 0, count: 32)

  enum Status: Equatable { case fresh, replay, stale }

  func status(_ counter: UInt64) -> Status {
    if counter >= next { return .fresh }
    if next - counter > Self.capacity { return .stale }
    let index = Int(counter % Self.capacity)
    return ((seen[index >> 5] >> UInt32(index & 31)) & 1) == 0 ? .fresh : .replay
  }

  mutating func accept(_ counter: UInt64) {
    if counter >= next {
      let skipped = counter - next
      if skipped >= Self.capacity {
        seen = [UInt32](repeating: 0, count: 32)
      } else {
        var slot = Int(next % Self.capacity)
        var remaining = Int(skipped)
        while remaining > 0 {
          seen[slot >> 5] &= ~(UInt32(1) << UInt32(slot & 31))
          slot = (slot + 1) % Int(Self.capacity)
          remaining -= 1
        }
      }
      next = counter &+ 1
    }
    let index = Int(counter % Self.capacity)
    seen[index >> 5] |= UInt32(1) << UInt32(index & 31)
  }
}

public final class BridgeAeadSession {
  // A single carrier message must fit the sealed envelope and optional W1 sequence and tag.
  static func wireBytes(plainBytes: Int, bonded: Bool) -> Int {
    let outer = #"{"t":"aead","d":""}"#.utf8.count
    let bond = bonded ? "W1.d.\(Int.max)..".utf8.count + 43 : 0
    return outer + bond + ((plainBytes + 9 + 16) * 4 + 2) / 3
  }

  static let label = Data("dsh-remote-bridge/aead/v1".utf8)
  static let routingSalt = Data("dsh-remote-bridge/aead/v1/routing".utf8)
  static let routingInfo = Data("routing-id".utf8)

  private enum State { case idle, awaitAccept, ready, failed }

  private let secret: String
  private let privateKey: P256.KeyAgreement.PrivateKey
  private let nonceI: Data
  private var state: State = .idle
  public var ready: Bool { state == .ready }
  private var c2sKey: Data?
  private var s2cKey: Data?
  private var transcript: Data?
  private var sendCounter: UInt64 = 0
  private var recvWindow = AeadReplayWindow()

  public convenience init(secret: String) {
    self.init(
      secret: secret,
      privateKey: P256.KeyAgreement.PrivateKey(),
      nonce: SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) })
  }

  init(secret: String, privateKey: P256.KeyAgreement.PrivateKey, nonce: Data) {
    self.secret = secret; self.privateKey = privateKey; self.nonceI = nonce
  }

  public var routingId: String { Self.routingId(secret: secret) }

  public static func sha256(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }

  public static func sha256Hex(_ text: String) -> String {
    hexString(sha256(Data(text.utf8)))
  }

  public static func hexString(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
  }

  public static func tokenHash(_ token: String) -> String { sha256Hex(token) }

  public static func routingId(secret: String) -> String {
    let ikm = sha256(Data(secret.utf8))
    let out = hkdf(ikm: ikm, salt: routingSalt, info: routingInfo, count: 16)
    return Base64URL.encode(out)
  }

  public static func sharedSecret(privateKey: P256.KeyAgreement.PrivateKey, peerPublicKeyX963: Data) throws -> Data {
    let peer = try P256.KeyAgreement.PublicKey(x963Representation: peerPublicKeyX963)
    let shared = try privateKey.sharedSecretFromKeyAgreement(with: peer)
    return shared.withUnsafeBytes { Data($0) }
  }

  public static func deriveKeys(
    sharedSecret: Data,
    secret: String,
    initiatorPublicKey: Data,
    responderPublicKey: Data,
    initiatorNonce: Data,
    responderNonce: Data
  ) -> BridgeAeadKeyMaterial {
    var transcriptInput = Data(label)
    transcriptInput.append(initiatorPublicKey)
    transcriptInput.append(responderPublicKey)
    transcriptInput.append(initiatorNonce)
    transcriptInput.append(responderNonce)
    transcriptInput.append(Data([0, 0, 0, 0]))
    let transcript = sha256(transcriptInput)
    let salt = sha256(Data(secret.utf8))
    func derive(_ suffix: String) -> Data {
      var info = Data(label)
      info.append(Data(suffix.utf8))
      info.append(transcript)
      return hkdf(ikm: sharedSecret, salt: salt, info: info, count: 32)
    }
    return BridgeAeadKeyMaterial(
      transcript: transcript,
      c2sKey: derive("c2s"),
      s2cKey: derive("s2c"),
      confirmInitiator: derive("confirm-i"),
      confirmResponder: derive("confirm-r"))
  }

  static func hkdf(ikm: Data, salt: Data, info: Data, count: Int) -> Data {
    let key = HKDF<SHA256>.deriveKey(
      inputKeyMaterial: SymmetricKey(data: ikm), salt: salt, info: info, outputByteCount: count)
    return key.withUnsafeBytes { Data($0) }
  }

  static func constantTimeEqual(_ left: Data, _ right: Data) -> Bool {
    guard left.count == right.count else { return false }
    var difference: UInt8 = 0
    for (a, b) in zip(left, right) { difference |= a ^ b }
    return difference == 0
  }

  private static func bigEndianCounter(_ counter: UInt64) -> Data {
    withUnsafeBytes(of: counter.bigEndian) { Data($0) }
  }

  private static func readCounter(_ bytes: Data) -> UInt64 {
    var value: UInt64 = 0
    for offset in 0..<8 {
      value = (value << 8) | UInt64(bytes[bytes.startIndex + 1 + offset])
    }
    return value
  }

  private static func nonceData(for counter: UInt64) -> Data {
    var data = Data([0, 0, 0, 0])
    data.append(bigEndianCounter(counter))
    return data
  }

  private static func aad(directionByte: UInt8, transcript: Data, counter: UInt64) -> Data {
    var data = Data(label)
    data.append(transcript)
    data.append(directionByte)
    data.append(bigEndianCounter(counter))
    return data
  }

  public func start() throws -> String {
    guard state == .idle else { throw BridgeAeadError.handshakeFailed("handshake already started") }
    let trimmed = secret.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { state = .failed; throw BridgeAeadError.pairingRequired }
    let hi = try Envelope.encode(.object([
      "t": .string("aead.hi"),
      "v": .int(1),
      "rid": .string(routingId),
      "epk": .string(Base64URL.encode(privateKey.publicKey.x963Representation)),
      "n": .string(Base64URL.encode(nonceI)),
    ]))
    state = .awaitAccept
    return hi
  }

  public func handleWireText(_ text: String) throws -> BridgeAeadWireOutcome {
    guard state != .failed else { throw BridgeAeadError.handshakeFailed("session is already failed") }
    let object = JSONValue.parse(text)?.objectValue
    let kind = object?["t"]?.stringValue

    if kind == "aead.refused" {
      let code = object?["code"]?.stringValue ?? ""
      state = .failed
      throw BridgeAeadError.refused(code: code)
    }

    if kind == "aead.accept" {
      guard state == .awaitAccept else {
        state = .failed
        throw BridgeAeadError.handshakeFailed("unexpected aead.accept in current state")
      }
      guard object?["v"]?.intValue == 1 else { return try failHandshake("aead.accept version is not 1") }
      guard let epkText = object?["epk"]?.stringValue, let epk = Base64URL.decode(epkText),
            epk.count == 65, epk.first == 4 else {
        return try failHandshake("aead.accept epk is not a 65-byte uncompressed point")
      }
      guard let nText = object?["n"]?.stringValue, let nonceR = Base64URL.decode(nText), nonceR.count == 16 else {
        return try failHandshake("aead.accept nonce must be 16 bytes")
      }
      guard let crText = object?["cr"]?.stringValue, let cr = Base64URL.decode(crText), cr.count == 32 else {
        return try failHandshake("aead.accept cr must be 32 bytes")
      }
      let pubI = privateKey.publicKey.x963Representation
      guard let shared = try? Self.sharedSecret(privateKey: privateKey, peerPublicKeyX963: epk), shared.count == 32 else {
        return try failHandshake("ECDH key agreement failed")
      }
      let keys = Self.deriveKeys(
        sharedSecret: shared, secret: secret, initiatorPublicKey: pubI,
        responderPublicKey: epk, initiatorNonce: nonceI, responderNonce: nonceR)
      guard Self.constantTimeEqual(cr, keys.confirmResponder) else {
        return try failHandshake("confirm tag mismatch")
      }
      let confirm = try Envelope.encode(.object([
        "t": .string("aead.confirm"),
        "ci": .string(Base64URL.encode(keys.confirmInitiator)),
      ]))
      c2sKey = keys.c2sKey
      s2cKey = keys.s2cKey
      transcript = keys.transcript
      sendCounter = 0
      recvWindow = AeadReplayWindow()
      state = .ready
      return BridgeAeadWireOutcome(outboundControl: [confirm], innerTexts: [], becameReady: true)
    }

    if kind == "aead" {
      guard state == .ready, let s2cKey, let transcript else {
        return try failHandshake("sealed frame outside an established AEAD session")
      }
      guard let d = object?["d"]?.stringValue, let bytes = Base64URL.decode(d) else {
        state = .failed
        throw BridgeAeadError.frameInvalid("AEAD frame version/length invalid: undecodable d")
      }
      guard bytes.count >= 25, bytes[bytes.startIndex] == 1 else {
        state = .failed
        throw BridgeAeadError.frameInvalid("AEAD frame version/length invalid")
      }
      let counter = Self.readCounter(bytes)
      let freshness = recvWindow.status(counter)
      if freshness == .replay || freshness == .stale { return .empty }
      let headerEnd = bytes.startIndex + 9
      let tagStart = bytes.endIndex - 16
      let ciphertext = Data(bytes[headerEnd..<tagStart])
      let tag = Data(bytes[tagStart..<bytes.endIndex])
      let plain: Data
      do {
        let nonce = try AES.GCM.Nonce(data: Self.nonceData(for: counter))
        let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag)
        plain = try AES.GCM.open(
          box, using: SymmetricKey(data: s2cKey),
          authenticating: Self.aad(directionByte: 2, transcript: transcript, counter: counter))
      } catch {
        state = .failed
        throw BridgeAeadError.frameIntegrity("AEAD frame integrity check failed")
      }
      guard let inner = String(data: plain, encoding: .utf8) else {
        state = .failed
        throw BridgeAeadError.frameInvalid("AEAD inner frame is not valid UTF-8")
      }
      recvWindow.accept(counter)
      return BridgeAeadWireOutcome(outboundControl: [], innerTexts: [inner], becameReady: false)
    }

    if let kind, kind.hasPrefix("aead") {
      return try failHandshake("unexpected \(kind) control frame")
    }
    if state == .ready {
      state = .failed
      throw BridgeAeadError.unsealedFrame
    }
    return try failHandshake("unexpected plaintext or non-AEAD frame during handshake")
  }

  private func failHandshake(_ detail: String) throws -> BridgeAeadWireOutcome {
    state = .failed
    throw BridgeAeadError.handshakeFailed(detail)
  }

  public func sealInner(_ text: String) throws -> String {
    guard state == .ready, let c2sKey, let transcript else {
      throw BridgeAeadError.handshakeFailed("cannot seal before AEAD ready")
    }
    let counter = sendCounter
    let nonce = try AES.GCM.Nonce(data: Self.nonceData(for: counter))
    let sealed = try AES.GCM.seal(
      Data(text.utf8), using: SymmetricKey(data: c2sKey), nonce: nonce,
      authenticating: Self.aad(directionByte: 1, transcript: transcript, counter: counter))
    var framed = Data([1])
    framed.append(Self.bigEndianCounter(counter))
    framed.append(sealed.ciphertext)
    framed.append(sealed.tag)
    sendCounter = counter &+ 1
    return try Envelope.encode(.object([
      "t": .string("aead"),
      "d": .string(Base64URL.encode(framed)),
    ]))
  }
}
