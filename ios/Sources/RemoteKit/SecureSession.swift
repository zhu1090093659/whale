import CryptoKit
import Foundation

// Whale secure.session.v1 client primitives (docs/transport-secure-v1.md).
// CryptoKit only; independent of BridgeClient so it can be unit-tested and later driven from BridgeClient's serial state.

public enum SecureSessionSpec {
  public static let capability = "secure.session.v1"
  public static let version: UInt8 = 1
  public static let magic = Data([0x57, 0x53, 0x45, 0x43])
  public static let msgClientHello: UInt8 = 0x01
  public static let msgServerHello: UInt8 = 0x02
  public static let msgClientFinish: UInt8 = 0x03
  public static let msgEncryptedRecord: UInt8 = 0x10
  public static let msgFlight1 = msgClientHello
  public static let msgFlight2 = msgServerHello
  public static let msgFlight3 = msgClientFinish
  public static let directionC2S: UInt8 = 0x01
  public static let directionS2C: UInt8 = 0x02
  public static let handshakeMaxBytes = 4096
  public static let flight2ByteCount = 199
  public static let flight3ByteCount = 102
  public static let recordHeaderByteCount = 19
  public static let innerKindJSON: UInt8 = 0x01
  public static let maxJSONByteCount = 10 * 1024 * 1024
  public static let maxRecordBodyByteCount = maxJSONByteCount + 17
  public static let maxRecordFrameByteCount = recordHeaderByteCount + maxRecordBodyByteCount
  public static let maxRecordsPerDirection: UInt64 = 0xFFFF_FFFF
  public static let maxSessionAgeSeconds: TimeInterval = 24 * 60 * 60
  public static let handshakeTimeoutSeconds: TimeInterval = 5
  public static let closePolicyViolation = 1008
  public static let closeNormal = 1000
}

public enum SecureSessionErrorCode: String, Sendable, Equatable, CaseIterable {
  case invalidFrame = "invalid_frame"
  case invalidLength = "invalid_length"
  case invalidPoint = "invalid_point"
  case invalidKey = "invalid_key"
  case invalidDeviceId = "invalid_device_id"
  case deviceIdMismatch = "device_id_mismatch"
  case invalidSignature = "invalid_signature"
  case confirmMismatch = "confirm_mismatch"
  case replay = "replay"
  case counterGap = "counter_gap"
  case counterExhausted = "counter_exhausted"
  case directionMismatch = "direction_mismatch"
  case decryptFailed = "decrypt_failed"
  case invalidInnerKind = "invalid_inner_kind"
  case invalidJSON = "invalid_json"
  case invalidState = "invalid_state"
  case sessionExpired = "session_expired"
}

public struct SecureSessionError: Error, Sendable, Equatable, LocalizedError {
  public let code: SecureSessionErrorCode
  public let message: String
  public let closeCode: Int

  public init(_ code: SecureSessionErrorCode, _ message: String, closeCode: Int = SecureSessionSpec.closePolicyViolation) {
    self.code = code
    self.message = message
    self.closeCode = closeCode
  }

  public var errorDescription: String? {
    "secure.session.v1 [\(code.rawValue)] \(message)"
  }
}

public enum SecureSessionRole: String, Sendable, Equatable {
  case client
  case host
}

public struct SecureFlight1Message: Sendable, Equatable {
  public let deviceId: String
  public let nonceC: Data
  public let clientEphPoint: Data

  public init(deviceId: String, nonceC: Data, clientEphPoint: Data) {
    self.deviceId = deviceId
    self.nonceC = nonceC
    self.clientEphPoint = clientEphPoint
  }
}

public struct SecureFlight2Message: Sendable, Equatable {
  public let nonceS: Data
  public let hostEphPoint: Data
  public let serverSig: Data
  public let serverConfirm: Data

  public init(nonceS: Data, hostEphPoint: Data, serverSig: Data, serverConfirm: Data) {
    self.nonceS = nonceS
    self.hostEphPoint = hostEphPoint
    self.serverSig = serverSig
    self.serverConfirm = serverConfirm
  }
}

public struct SecureFlight3Message: Sendable, Equatable {
  public let clientSig: Data
  public let clientConfirm: Data

  public init(clientSig: Data, clientConfirm: Data) {
    self.clientSig = clientSig
    self.clientConfirm = clientConfirm
  }
}

public struct SecureTranscript: Sendable, Equatable {
  public let transcriptBytes: Data
  public let transcriptHash: Data
  public let sessionId: String

  public init(transcriptBytes: Data, transcriptHash: Data, sessionId: String) {
    self.transcriptBytes = transcriptBytes
    self.transcriptHash = transcriptHash
    self.sessionId = sessionId
  }
}

public struct SecureSessionDerivedKeys: Sendable, Equatable {
  public var salt: Data
  public var prk: Data
  public var kConfirmC: Data
  public var kConfirmS: Data
  public var kC2S: Data
  public var kS2C: Data
  public var ivC2S: Data
  public var ivS2C: Data

  public init(salt: Data, prk: Data, kConfirmC: Data, kConfirmS: Data, kC2S: Data, kS2C: Data, ivC2S: Data, ivS2C: Data) {
    self.salt = salt
    self.prk = prk
    self.kConfirmC = kConfirmC
    self.kConfirmS = kConfirmS
    self.kC2S = kC2S
    self.kS2C = kS2C
    self.ivC2S = ivC2S
    self.ivS2C = ivS2C
  }

  public mutating func wipeIntermediateMaterial() {
    wipeBytes(&prk)
    wipeBytes(&kConfirmC)
    wipeBytes(&kConfirmS)
    wipeBytes(&salt)
  }
}

public enum ActiveInboundKind: String, Sendable, Equatable {
  case encryptedRecord = "encrypted-record"
  case textFrame = "text-frame"
  case handshakeFrame = "handshake-frame"
  case plaintextBinary = "plaintext-binary"
  case compressedOrNonWSECBinary = "compressed-or-non-wsec-binary"
  case invalidRecordHeader = "invalid-record-header"
}

public struct ActiveInboundInspection: Sendable, Equatable {
  public let allowed: Bool
  public let kind: ActiveInboundKind
  public let closeCode: Int

  public init(allowed: Bool, kind: ActiveInboundKind, closeCode: Int = SecureSessionSpec.closePolicyViolation) {
    self.allowed = allowed
    self.kind = kind
    self.closeCode = closeCode
  }
}

// MARK: - Pure crypto and wire helpers

public enum SecureSessionPrimitives {
  private static let pHex = "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"
  private static let bHex = "5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b"
  private static let nHex = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
  private static let primeLimbs = limbsFromHex32(pHex)
  private static let curveBLimbs = limbsFromHex32(bHex)
  private static let orderLimbs = limbsFromHex32(nHex)

  private static let labelTranscript = Data("WhaleSecureSessionTranscriptV1\n".utf8)
  private static let labelSessionID = Data("WhaleSecureSessionIdV1\n".utf8)
  private static let labelServerAuth = Data("WhaleSecureServerAuthV1\n".utf8)
  private static let labelClientAuth = Data("WhaleSecureClientAuthV1\n".utf8)
  private static let labelServerConfirm = Data("WhaleSecureServerConfirmV1\n".utf8)
  private static let labelClientConfirm = Data("WhaleSecureClientConfirmV1\n".utf8)
  private static let labelHKDFSalt = Data("WhaleSecureHKDFSaltV1\n".utf8)
  private static let labelAAD = Data("WhaleSecureAADv1\n".utf8)

  private static let hkdfLabelConfirmC = Data("WhaleSecureConfirmC".utf8)
  private static let hkdfLabelConfirmS = Data("WhaleSecureConfirmS".utf8)
  private static let hkdfLabelKeyC2S = Data("WhaleSecureKeyC2S".utf8)
  private static let hkdfLabelKeyS2C = Data("WhaleSecureKeyS2C".utf8)
  private static let hkdfLabelIVC2S = Data("WhaleSecureIVC2S".utf8)
  private static let hkdfLabelIVS2C = Data("WhaleSecureIVS2C".utf8)

  // MARK: P-256 scalar, point, ECDH, ECDSA

  public static func isValidP256Scalar(_ scalar: Data) -> Bool {
    guard scalar.count == 32 else { return false }
    let limbs = limbsFromBEBytes([UInt8](scalar))
    return compareLimbs(limbs, [0, 0, 0, 0]) > 0 && compareLimbs(limbs, orderLimbs) < 0
  }

  public static func isValidP256UncompressedPoint(_ point: Data) -> Bool {
    let bytes = [UInt8](point)
    guard bytes.count == 65, bytes[0] == 0x04 else { return false }
    let xBytes = Array(bytes[1..<33])
    let yBytes = Array(bytes[33..<65])
    let xLimbs = limbsFromBEBytes(xBytes)
    let yLimbs = limbsFromBEBytes(yBytes)
    guard compareLimbs(xLimbs, primeLimbs) < 0, compareLimbs(yLimbs, primeLimbs) < 0 else { return false }
    let left = mulMod(yLimbs, yLimbs)
    let x2 = mulMod(xLimbs, xLimbs)
    let x3 = mulMod(x2, xLimbs)
    let threeX = addMod(addMod(xLimbs, xLimbs), xLimbs)
    let right = addMod(subMod(x3, threeX), curveBLimbs)
    return left == right
  }

  public static func p256PublicPointFromScalar(_ scalar: Data) throws -> Data {
    guard isValidP256Scalar(scalar) else {
      throw SecureSessionError(.invalidKey, "P-256 scalar is out of range")
    }
    guard let key = try? P256.KeyAgreement.PrivateKey(rawRepresentation: scalar) else {
      throw SecureSessionError(.invalidKey, "P-256 key agreement private key is invalid")
    }
    let point = key.publicKey.x963Representation
    guard isValidP256UncompressedPoint(point) else {
      throw SecureSessionError(.invalidKey, "derived P-256 public point is invalid")
    }
    return point
  }

  public static func computeP256ECDHZ(privateScalar: Data, peerPoint: Data) throws -> Data {
    guard isValidP256Scalar(privateScalar) else {
      throw SecureSessionError(.invalidKey, "P-256 scalar is out of range")
    }
    guard let key = try? P256.KeyAgreement.PrivateKey(rawRepresentation: privateScalar) else {
      throw SecureSessionError(.invalidKey, "P-256 key agreement private key is invalid")
    }
    return try computeP256ECDHZ(privateKey: key, peerPoint: peerPoint)
  }

  public static func computeP256ECDHZ(privateKey: P256.KeyAgreement.PrivateKey, peerPoint: Data) throws -> Data {
    let peer = try requireSec1Point(peerPoint)
    guard let peerPublicKey = try? P256.KeyAgreement.PublicKey(x963Representation: peer) else {
      throw SecureSessionError(.invalidPoint, "peer ECDH public point is not accepted by CryptoKit")
    }
    let secret: SharedSecret
    do {
      secret = try privateKey.sharedSecretFromKeyAgreement(with: peerPublicKey)
    } catch {
      throw SecureSessionError(.invalidPoint, "ECDH shared secret computation failed")
    }
    let raw = secret.withUnsafeBytes { Data($0) }
    guard raw.count <= 32 else {
      throw SecureSessionError(.invalidKey, "ECDH shared secret exceeds 32 bytes")
    }
    if raw.count == 32 { return raw }
    return joinedData([Data(repeating: 0, count: 32 - raw.count), raw])
  }

  public static func isValidRawES256Signature(_ signature: Data) -> Bool {
    (try? validateRawES256Signature(signature)) != nil
  }

  @discardableResult
  public static func validateRawES256Signature(_ signature: Data) throws -> Data {
    let bytes = [UInt8](signature)
    guard bytes.count == 64 else {
      throw SecureSessionError(.invalidSignature, "ES256 signature must be 64-byte raw r||s")
    }
    let rLimbs = limbsFromBEBytes(Array(bytes[0..<32]))
    let sLimbs = limbsFromBEBytes(Array(bytes[32..<64]))
    let rValid = compareLimbs(rLimbs, [0, 0, 0, 0]) > 0 && compareLimbs(rLimbs, orderLimbs) < 0
    let sValid = compareLimbs(sLimbs, [0, 0, 0, 0]) > 0 && compareLimbs(sLimbs, orderLimbs) < 0
    guard rValid && sValid else {
      throw SecureSessionError(.invalidSignature, "ES256 signature scalar is out of range")
    }
    return signature
  }

  public static func verifyRawES256(publicKey: P256.Signing.PublicKey, message: Data, signature: Data) -> Bool {
    guard isValidRawES256Signature(signature) else { return false }
    guard let parsed = try? P256.Signing.ECDSASignature(rawRepresentation: signature) else { return false }
    return publicKey.isValidSignature(parsed, for: message)
  }

  public static func parseP256PublicKeySPKI(_ spkiDER: Data, expectedIdentity: String? = nil) throws -> P256.Signing.PublicKey {
    guard spkiDER.count > 0 && spkiDER.count <= 512 else {
      throw SecureSessionError(.invalidKey, "P-256 SPKI length is invalid")
    }
    guard let key = try? P256.Signing.PublicKey(derRepresentation: spkiDER), key.derRepresentation == spkiDER else {
      throw SecureSessionError(.invalidKey, "SPKI is not a canonical P-256 public key DER")
    }
    if let expectedIdentity {
      guard expectedIdentity.utf8.count == 43, let digest = Base64URL.decode(expectedIdentity), digest.count == 32 else {
        throw SecureSessionError(.invalidKey, "expected hostIdentity is not 43-character canonical base64url")
      }
      let actualDigest = Data(SHA256.hash(data: spkiDER))
      guard constantTimeEqual(actualDigest, digest) else {
        throw SecureSessionError(.invalidKey, "host SPKI does not match pinned hostIdentity")
      }
    }
    return key
  }

  public static func parseP256PublicKeySPKIBase64URL(_ text: String, expectedIdentity: String? = nil) throws -> P256.Signing.PublicKey {
    guard let der = Base64URL.decode(text) else {
      throw SecureSessionError(.invalidKey, "P-256 SPKI is not canonical base64url")
    }
    return try parseP256PublicKeySPKI(der, expectedIdentity: expectedIdentity)
  }

  public static func hostIdentityDigest(spkiDER: Data) -> Data {
    Data(SHA256.hash(data: spkiDER))
  }

  public static func constantTimeEqual(_ left: Data, _ right: Data) -> Bool {
    let a = [UInt8](left)
    let b = [UInt8](right)
    guard a.count == b.count else { return false }
    var diff: UInt8 = 0
    for i in 0..<a.count { diff |= (a[i] ^ b[i]) }
    return diff == 0
  }

  // MARK: deviceId

  public static func validateDeviceId(_ deviceId: String) throws -> Data {
    let bytes = Data(deviceId.utf8)
    try validateDeviceIdBytes(bytes)
    return bytes
  }

  @discardableResult
  public static func validateDeviceIdBytes(_ bytes: Data) throws -> String {
    guard bytes.count >= 1 && bytes.count <= 128 else {
      throw SecureSessionError(.invalidDeviceId, "deviceId byte length must be 1...128")
    }
    guard let text = String(data: bytes, encoding: .utf8), Data(text.utf8) == bytes else {
      throw SecureSessionError(.invalidDeviceId, "deviceId is not strict UTF-8")
    }
    for scalar in text.unicodeScalars {
      let value = scalar.value
      if value <= 0x1F || (0x7F...0x9F).contains(value) || value == 0xFEFF || scalar.properties.isWhitespace {
        throw SecureSessionError(.invalidDeviceId, "deviceId contains whitespace or control characters")
      }
    }
    return text
  }

  // MARK: Flight 1/2/3 wire codecs and authentication

  public static func buildFlight1(deviceId: String, nonceC: Data, clientEphPoint: Data) throws -> Data {
    let deviceBytes = try validateDeviceId(deviceId)
    guard nonceC.count == 32 else { throw SecureSessionError(.invalidLength, "nonceC must be 32 bytes") }
    let point = try requireSec1Point(clientEphPoint)
    var out = headerBytes(msgType: SecureSessionSpec.msgClientHello)
    out.append(contentsOf: uint16BEBytes(UInt16(deviceBytes.count)))
    out.append(contentsOf: [UInt8](deviceBytes))
    out.append(contentsOf: [UInt8](nonceC))
    out.append(contentsOf: [UInt8](point))
    return Data(out)
  }

  public static func parseFlight1(_ frame: Data) throws -> SecureFlight1Message {
    let bytes = [UInt8](frame)
    guard bytes.count >= 106, bytes.count <= SecureSessionSpec.handshakeMaxBytes else {
      throw SecureSessionError(.invalidLength, "Flight 1 length is out of bounds")
    }
    try checkHandshakeHeader(bytes, expectedMsgType: SecureSessionSpec.msgClientHello)
    let deviceLength = Int((UInt16(bytes[6]) << 8) | UInt16(bytes[7]))
    guard deviceLength >= 1 && deviceLength <= 128, bytes.count == 105 + deviceLength else {
      throw SecureSessionError(.invalidLength, "Flight 1 deviceId length does not match frame length")
    }
    let deviceData = Data(bytes[8..<(8 + deviceLength)])
    let deviceString = try validateDeviceIdBytes(deviceData)
    let nonceC = Data(bytes[(8 + deviceLength)..<(40 + deviceLength)])
    let point = try requireSec1Point(Data(bytes[(40 + deviceLength)..<(105 + deviceLength)]))
    return SecureFlight1Message(deviceId: deviceString, nonceC: nonceC, clientEphPoint: point)
  }

  public static func verifyFlight1DeviceId(_ frame: Data, expectedDeviceId: String) throws -> SecureFlight1Message {
    let parsed = try parseFlight1(frame)
    let expectedBytes = try validateDeviceId(expectedDeviceId)
    guard constantTimeEqual(Data(parsed.deviceId.utf8), expectedBytes) else {
      throw SecureSessionError(.deviceIdMismatch, "Flight 1 deviceId differs from expected deviceId")
    }
    return parsed
  }

  public static func parseFlight2(_ frame: Data) throws -> SecureFlight2Message {
    try checkHandshakeHeader(frame, expectedMsgType: SecureSessionSpec.msgServerHello, exactByteCount: SecureSessionSpec.flight2ByteCount)
    let bytes = [UInt8](frame)
    let nonceS = Data(bytes[6..<38])
    let hostPoint = try requireSec1Point(Data(bytes[38..<103]))
    let sig = try validateRawES256Signature(Data(bytes[103..<167]))
    let confirm = Data(bytes[167..<199])
    return SecureFlight2Message(nonceS: nonceS, hostEphPoint: hostPoint, serverSig: sig, serverConfirm: confirm)
  }

  public static func buildFlight3(clientSig: Data, clientConfirm: Data) throws -> Data {
    let sig = try validateRawES256Signature(clientSig)
    guard clientConfirm.count == 32 else { throw SecureSessionError(.invalidLength, "clientConfirm must be 32 bytes") }
    return Data(headerBytes(msgType: SecureSessionSpec.msgClientFinish) + [UInt8](sig) + [UInt8](clientConfirm))
  }

  public static func parseFlight3(_ frame: Data) throws -> SecureFlight3Message {
    try checkHandshakeHeader(frame, expectedMsgType: SecureSessionSpec.msgClientFinish, exactByteCount: SecureSessionSpec.flight3ByteCount)
    let bytes = [UInt8](frame)
    let sig = try validateRawES256Signature(Data(bytes[6..<70]))
    let confirm = Data(bytes[70..<102])
    return SecureFlight3Message(clientSig: sig, clientConfirm: confirm)
  }

  public static func computeSecureTranscript(
    hostIdentityDigest: Data,
    deviceId: String,
    nonceC: Data,
    nonceS: Data,
    clientEphPoint: Data,
    hostEphPoint: Data,
    devicePublicKeySPKI: Data
  ) throws -> SecureTranscript {
    guard hostIdentityDigest.count == 32 else { throw SecureSessionError(.invalidLength, "hostIdentityDigest must be 32 bytes") }
    let deviceBytes = try validateDeviceId(deviceId)
    guard nonceC.count == 32, nonceS.count == 32 else { throw SecureSessionError(.invalidLength, "handshake nonces must be 32 bytes") }
    let clientPoint = try requireSec1Point(clientEphPoint)
    let hostPoint = try requireSec1Point(hostEphPoint)
    var transcript = [UInt8](labelTranscript)
    transcript.append(SecureSessionSpec.version)
    transcript.append(contentsOf: [UInt8](hostIdentityDigest))
    transcript.append(contentsOf: uint16BEBytes(UInt16(deviceBytes.count)))
    transcript.append(contentsOf: [UInt8](deviceBytes))
    transcript.append(contentsOf: [UInt8](nonceC))
    transcript.append(contentsOf: [UInt8](nonceS))
    transcript.append(contentsOf: [UInt8](clientPoint))
    transcript.append(contentsOf: [UInt8](hostPoint))
    transcript.append(contentsOf: [UInt8](Data(SHA256.hash(data: devicePublicKeySPKI))))
    let transcriptBytes = Data(transcript)
    let transcriptHash = Data(SHA256.hash(data: transcriptBytes))
    let sessionId = Base64URL.encode(Data(SHA256.hash(data: joinedData([labelSessionID, transcriptBytes]))))
    return SecureTranscript(transcriptBytes: transcriptBytes, transcriptHash: transcriptHash, sessionId: sessionId)
  }

  public static func deriveSecureSessionKeys(z: Data, nonceC: Data, nonceS: Data, transcriptHash: Data) throws -> SecureSessionDerivedKeys {
    guard z.count == 32 else { throw SecureSessionError(.invalidLength, "ECDH shared secret Z must be 32 bytes") }
    guard nonceC.count == 32, nonceS.count == 32 else { throw SecureSessionError(.invalidLength, "handshake nonces must be 32 bytes") }
    guard transcriptHash.count == 32 else { throw SecureSessionError(.invalidLength, "transcriptHash must be 32 bytes") }
    let salt = Data(SHA256.hash(data: joinedData([labelHKDFSalt, nonceC, nonceS])))
    let prk = Data(HMAC<SHA256>.authenticationCode(for: z, using: SymmetricKey(data: salt)))
    func expand(_ label: Data, _ count: Int) -> Data {
      hkdfExpandSHA256(prk: prk, info: joinedData([label, transcriptHash]), outputByteCount: count)
    }
    return SecureSessionDerivedKeys(
      salt: salt,
      prk: prk,
      kConfirmC: expand(hkdfLabelConfirmC, 32),
      kConfirmS: expand(hkdfLabelConfirmS, 32),
      kC2S: expand(hkdfLabelKeyC2S, 32),
      kS2C: expand(hkdfLabelKeyS2C, 32),
      ivC2S: expand(hkdfLabelIVC2S, 12),
      ivS2C: expand(hkdfLabelIVS2C, 12)
    )
  }

  public static func serverAuthMessage(transcriptHash: Data) throws -> Data {
    guard transcriptHash.count == 32 else { throw SecureSessionError(.invalidLength, "transcriptHash must be 32 bytes") }
    return joinedData([labelServerAuth, transcriptHash])
  }

  public static func clientAuthMessage(transcriptHash: Data) throws -> Data {
    guard transcriptHash.count == 32 else { throw SecureSessionError(.invalidLength, "transcriptHash must be 32 bytes") }
    return joinedData([labelClientAuth, transcriptHash])
  }

  public static func computeServerConfirm(kConfirmS: Data, transcriptHash: Data) throws -> Data {
    guard kConfirmS.count == 32 else { throw SecureSessionError(.invalidKey, "kConfirmS must be 32 bytes") }
    guard transcriptHash.count == 32 else { throw SecureSessionError(.invalidLength, "transcriptHash must be 32 bytes") }
    return Data(HMAC<SHA256>.authenticationCode(for: joinedData([labelServerConfirm, transcriptHash]), using: SymmetricKey(data: kConfirmS)))
  }

  public static func computeClientConfirm(kConfirmC: Data, transcriptHash: Data) throws -> Data {
    guard kConfirmC.count == 32 else { throw SecureSessionError(.invalidKey, "kConfirmC must be 32 bytes") }
    guard transcriptHash.count == 32 else { throw SecureSessionError(.invalidLength, "transcriptHash must be 32 bytes") }
    return Data(HMAC<SHA256>.authenticationCode(for: joinedData([labelClientConfirm, transcriptHash]), using: SymmetricKey(data: kConfirmC)))
  }

  public static func verifyServerFlight2(
    _ frame: Data,
    hostPublicKeySPKI: Data,
    expectedHostIdentity: String? = nil,
    transcriptHash: Data,
    kConfirmS: Data
  ) throws -> SecureFlight2Message {
    let parsed = try parseFlight2(frame)
    let hostKey = try parseP256PublicKeySPKI(hostPublicKeySPKI, expectedIdentity: expectedHostIdentity)
    let message = try serverAuthMessage(transcriptHash: transcriptHash)
    guard verifyRawES256(publicKey: hostKey, message: message, signature: parsed.serverSig) else {
      throw SecureSessionError(.invalidSignature, "Flight 2 server signature verification failed")
    }
    let expectedConfirm = try computeServerConfirm(kConfirmS: kConfirmS, transcriptHash: transcriptHash)
    guard constantTimeEqual(parsed.serverConfirm, expectedConfirm) else {
      throw SecureSessionError(.confirmMismatch, "Flight 2 serverConfirm verification failed")
    }
    return parsed
  }

  public static func verifyFlight3(
    _ frame: Data,
    devicePublicKeySPKI: Data,
    transcriptHash: Data,
    kConfirmC: Data
  ) throws -> SecureFlight3Message {
    let parsed = try parseFlight3(frame)
    let deviceKey = try parseP256PublicKeySPKI(devicePublicKeySPKI)
    let message = try clientAuthMessage(transcriptHash: transcriptHash)
    let sigOK = verifyRawES256(publicKey: deviceKey, message: message, signature: parsed.clientSig)
    let expectedConfirm = try computeClientConfirm(kConfirmC: kConfirmC, transcriptHash: transcriptHash)
    let confirmOK = constantTimeEqual(parsed.clientConfirm, expectedConfirm)
    guard sigOK else { throw SecureSessionError(.invalidSignature, "Flight 3 client signature verification failed") }
    guard confirmOK else { throw SecureSessionError(.confirmMismatch, "Flight 3 clientConfirm verification failed") }
    return parsed
  }

  // MARK: Record nonce, AAD, and Active inbound classification

  public static func secureRecordNonce(ivBase: Data, counter: UInt64) throws -> Data {
    let iv = [UInt8](ivBase)
    guard iv.count == 12 else { throw SecureSessionError(.invalidLength, "AES-GCM base IV must be 12 bytes") }
    let counterBytes = uint64BEBytes(counter)
    var block = [UInt8](repeating: 0, count: 4)
    block.append(contentsOf: counterBytes)
    var nonce = [UInt8](repeating: 0, count: 12)
    for i in 0..<12 { nonce[i] = iv[i] ^ block[i] }
    return Data(nonce)
  }

  public static func buildSecureRecordAAD(sessionId: String, directionByte: UInt8, counter: UInt64) throws -> Data {
    let sessionIdBytes = try requireSessionIdUTF8(sessionId)
    guard directionByte == SecureSessionSpec.directionC2S || directionByte == SecureSessionSpec.directionS2C else {
      throw SecureSessionError(.directionMismatch, "unknown secure record direction")
    }
    var out = [UInt8](labelAAD)
    out.append(contentsOf: uint16BEBytes(UInt16(sessionIdBytes.count)))
    out.append(contentsOf: [UInt8](sessionIdBytes))
    out.append(directionByte)
    out.append(contentsOf: uint64BEBytes(counter))
    return Data(out)
  }

  public static func inspectActiveInbound(data: Data, isTextFrame: Bool = false) -> ActiveInboundInspection {
    if isTextFrame { return ActiveInboundInspection(allowed: false, kind: .textFrame) }
    let bytes = [UInt8](data)
    let magicBytes = [UInt8](SecureSessionSpec.magic)
    if bytes.count < 4 || Array(bytes[0..<4]) != magicBytes {
      var index = 0
      while index < bytes.count && (bytes[index] == 0x20 || bytes[index] == 0x09 || bytes[index] == 0x0A || bytes[index] == 0x0D) {
        index += 1
      }
      let kind: ActiveInboundKind = (index < bytes.count && bytes[index] == 0x7B) ? .plaintextBinary : .compressedOrNonWSECBinary
      return ActiveInboundInspection(allowed: false, kind: kind)
    }
    if bytes.count < 6 || bytes[4] != SecureSessionSpec.version || bytes[5] != SecureSessionSpec.msgEncryptedRecord {
      if bytes.count >= 6, bytes[4] == SecureSessionSpec.version,
         bytes[5] == SecureSessionSpec.msgClientHello || bytes[5] == SecureSessionSpec.msgServerHello || bytes[5] == SecureSessionSpec.msgClientFinish {
        return ActiveInboundInspection(allowed: false, kind: .handshakeFrame)
      }
      return ActiveInboundInspection(allowed: false, kind: .invalidRecordHeader)
    }
    guard bytes.count >= SecureSessionSpec.recordHeaderByteCount + 18, bytes.count <= SecureSessionSpec.maxRecordFrameByteCount else {
      return ActiveInboundInspection(allowed: false, kind: .invalidRecordHeader)
    }
    let direction = bytes[6]
    guard direction == SecureSessionSpec.directionC2S || direction == SecureSessionSpec.directionS2C else {
      return ActiveInboundInspection(allowed: false, kind: .invalidRecordHeader)
    }
    let bodyLength = readUInt32BE(bytes, at: 15)
    guard bodyLength >= 18, bodyLength <= UInt32(SecureSessionSpec.maxRecordBodyByteCount),
          Int(bodyLength) == bytes.count - SecureSessionSpec.recordHeaderByteCount else {
      return ActiveInboundInspection(allowed: false, kind: .invalidRecordHeader)
    }
    return ActiveInboundInspection(allowed: true, kind: .encryptedRecord)
  }

  public static func inspectActiveInboundText() -> ActiveInboundInspection {
    inspectActiveInbound(data: Data(), isTextFrame: true)
  }

  public static func isAllowedActiveInbound(data: Data, isTextFrame: Bool = false) -> Bool {
    inspectActiveInbound(data: data, isTextFrame: isTextFrame).allowed
  }

  // MARK: Inner JSON validation

  static func validateInnerJSON(_ jsonBytes: Data) throws -> (text: String, value: JSONValue) {
    guard jsonBytes.count >= 1 && jsonBytes.count <= SecureSessionSpec.maxJSONByteCount else {
      throw SecureSessionError(.invalidLength, "inner JSON byte length is out of bounds")
    }
    let bytes = [UInt8](jsonBytes)
    if bytes.count >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
      throw SecureSessionError(.invalidJSON, "inner JSON must not start with a UTF-8 BOM")
    }
    guard let text = String(data: jsonBytes, encoding: .utf8), Data(text.utf8) == jsonBytes else {
      throw SecureSessionError(.invalidJSON, "inner JSON is not strict UTF-8")
    }
    guard let value = UTF8JSONParser.parse(jsonBytes) else {
      throw SecureSessionError(.invalidJSON, "inner payload is not a single JSON value")
    }
    guard case .object = value else {
      throw SecureSessionError(.invalidJSON, "inner JSON payload must be an object")
    }
    return (text, value)
  }

  // MARK: Private byte and limb arithmetic

  private static func requireSec1Point(_ point: Data) throws -> Data {
    guard isValidP256UncompressedPoint(point) else {
      throw SecureSessionError(.invalidPoint, "ephemeral public key is not a valid uncompressed P-256 point")
    }
    guard (try? P256.KeyAgreement.PublicKey(x963Representation: point)) != nil else {
      throw SecureSessionError(.invalidPoint, "ephemeral public key is not accepted by CryptoKit")
    }
    return point
  }

  private static func requireSessionIdUTF8(_ sessionId: String) throws -> Data {
    guard sessionId.utf8.count == 43, sessionId.count == 43,
          let decoded = Base64URL.decode(sessionId), decoded.count == 32 else {
      throw SecureSessionError(.invalidFrame, "sessionId must be canonical 43-character base64url of 32 bytes")
    }
    return Data(sessionId.utf8)
  }

  private static func headerBytes(msgType: UInt8) -> [UInt8] {
    var out = [UInt8](SecureSessionSpec.magic)
    out.append(SecureSessionSpec.version)
    out.append(msgType)
    return out
  }

  private static func checkHandshakeHeader(_ bytes: [UInt8], expectedMsgType: UInt8) throws {
    guard bytes.count <= SecureSessionSpec.handshakeMaxBytes else {
      throw SecureSessionError(.invalidLength, "handshake frame exceeds 4 KiB")
    }
    guard bytes.count >= 6, Array(bytes[0..<4]) == [UInt8](SecureSessionSpec.magic),
          bytes[4] == SecureSessionSpec.version, bytes[5] == expectedMsgType else {
      throw SecureSessionError(.invalidFrame, "WSEC handshake header is invalid")
    }
  }

  private static func checkHandshakeHeader(_ frame: Data, expectedMsgType: UInt8, exactByteCount: Int) throws {
    guard frame.count <= SecureSessionSpec.handshakeMaxBytes, frame.count == exactByteCount else {
      throw SecureSessionError(.invalidLength, "handshake frame has an invalid total length")
    }
    try checkHandshakeHeader([UInt8](frame), expectedMsgType: expectedMsgType)
  }

  static func uint16BEBytes(_ value: UInt16) -> [UInt8] {
    [UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
  }

  static func uint32BEBytes(_ value: UInt32) -> [UInt8] {
    [UInt8((value >> 24) & 0xFF), UInt8((value >> 16) & 0xFF), UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
  }

  static func uint64BEBytes(_ value: UInt64) -> [UInt8] {
    var out = [UInt8](repeating: 0, count: 8)
    for i in 0..<8 { out[i] = UInt8((value >> UInt64((7 - i) * 8)) & 0xFF) }
    return out
  }

  static func readUInt32BE(_ bytes: [UInt8], at offset: Int) -> UInt32 {
    (UInt32(bytes[offset]) << 24) | (UInt32(bytes[offset + 1]) << 16) | (UInt32(bytes[offset + 2]) << 8) | UInt32(bytes[offset + 3])
  }

  static func readUInt64BE(_ bytes: [UInt8], at offset: Int) -> UInt64 {
    var value: UInt64 = 0
    for i in 0..<8 { value = (value << 8) | UInt64(bytes[offset + i]) }
    return value
  }

  private static func hkdfExpandSHA256(prk: Data, info: Data, outputByteCount: Int) -> Data {
    guard outputByteCount >= 0, outputByteCount <= 255 * 32 else { return Data() }
    let key = SymmetricKey(data: prk)
    var previous = Data()
    var output = Data()
    var counter: UInt8 = 1
    while output.count < outputByteCount {
      previous = Data(HMAC<SHA256>.authenticationCode(for: joinedData([previous, info, Data([counter])]), using: key))
      output.append(previous)
      counter &+= 1
    }
    return Data(output.prefix(outputByteCount))
  }

  private static func hexNibble(_ byte: UInt8) -> UInt8 {
    switch byte {
    case 0x30...0x39: return byte - 0x30
    case 0x61...0x66: return byte - 0x61 + 10
    case 0x41...0x46: return byte - 0x41 + 10
    default: return 0
    }
  }

  private static func limbsFromHex32(_ hex: String) -> [UInt64] {
    let chars = [UInt8](hex.utf8)
    var bytes = [UInt8](repeating: 0, count: 32)
    for i in 0..<32 { bytes[i] = (hexNibble(chars[2 * i]) << 4) | hexNibble(chars[2 * i + 1]) }
    return limbsFromBEBytes(bytes)
  }

  private static func limbsFromBEBytes(_ bytes: [UInt8]) -> [UInt64] {
    var limbs = [UInt64](repeating: 0, count: 4)
    for i in 0..<4 {
      let start = (3 - i) * 8
      var value: UInt64 = 0
      for j in 0..<8 { value = (value << 8) | UInt64(bytes[start + j]) }
      limbs[i] = value
    }
    return limbs
  }

  private static func compareLimbs(_ a: [UInt64], _ b: [UInt64]) -> Int {
    var index = 3
    while index >= 0 {
      if a[index] < b[index] { return -1 }
      if a[index] > b[index] { return 1 }
      index -= 1
    }
    return 0
  }

  private static func addLimbsRaw(_ a: [UInt64], _ b: [UInt64]) -> (sum: [UInt64], carry: UInt64) {
    var sum = [UInt64](repeating: 0, count: 4)
    var carry: UInt64 = 0
    for i in 0..<4 {
      let (s1, o1) = a[i].addingReportingOverflow(b[i])
      let (s2, o2) = s1.addingReportingOverflow(carry)
      sum[i] = s2
      carry = UInt64(o1 ? 1 : 0) + UInt64(o2 ? 1 : 0)
    }
    return (sum, carry)
  }

  private static func subLimbsRaw(_ a: [UInt64], _ b: [UInt64]) -> (diff: [UInt64], borrow: UInt64) {
    var diff = [UInt64](repeating: 0, count: 4)
    var borrow: UInt64 = 0
    for i in 0..<4 {
      let (d1, b1) = a[i].subtractingReportingOverflow(b[i])
      let (d2, b2) = d1.subtractingReportingOverflow(borrow)
      diff[i] = d2
      borrow = UInt64(b1 ? 1 : 0) + UInt64(b2 ? 1 : 0)
    }
    return (diff, borrow)
  }

  private static func addMod(_ a: [UInt64], _ b: [UInt64]) -> [UInt64] {
    let (sum, carry) = addLimbsRaw(a, b)
    let (diff, borrow) = subLimbsRaw(sum, primeLimbs)
    return (carry == 1 || borrow == 0) ? diff : sum
  }

  private static func subMod(_ a: [UInt64], _ b: [UInt64]) -> [UInt64] {
    let (diff, borrow) = subLimbsRaw(a, b)
    if borrow == 1 { return addLimbsRaw(diff, primeLimbs).sum }
    return diff
  }

  private static func mulMod(_ a: [UInt64], _ b: [UInt64]) -> [UInt64] {
    var result: [UInt64] = [0, 0, 0, 0]
    var addend = a
    for bit in 0..<256 {
      if (b[bit / 64] >> (bit % 64)) & 1 == 1 { result = addMod(result, addend) }
      addend = addMod(addend, addend)
    }
    return result
  }
}

private func joinedData(_ parts: [Data]) -> Data {
  var out = Data()
  for part in parts { out.append(contentsOf: part) }
  return out
}

private func wipeBytes(_ data: inout Data) {
  guard !data.isEmpty else { return }
  data.withUnsafeMutableBytes { raw in
    for i in 0..<raw.count { raw[i] = 0 }
  }
  data = Data()
}

private extension NSLock {
  @inline(__always)
  func locked<R>(_ body: () throws -> R) rethrows -> R {
    lock()
    defer { unlock() }
    return try body()
  }
}

// MARK: - Record codec

public final class SecureRecordCodec: @unchecked Sendable {
  public let role: SecureSessionRole
  public let sessionId: String
  public let sendDirection: UInt8
  public let recvDirection: UInt8

  private let lock = NSLock()
  private var sendKeyData: Data
  private var recvKeyData: Data
  private var sendIVData: Data
  private var recvIVData: Data
  private let now: @Sendable () -> Date
  private let startedAt: Date
  private let maxAge: TimeInterval
  private var _nextSendCounter: UInt64
  private var _expectedRecvCounter: UInt64
  private var _closed = false

  public var nextSendCounter: UInt64 { lock.locked { _nextSendCounter } }
  public var expectedRecvCounter: UInt64 { lock.locked { _expectedRecvCounter } }
  public var closed: Bool { lock.locked { _closed } }

  public init(
    role: SecureSessionRole,
    sessionId: String,
    kC2S: Data,
    kS2C: Data,
    ivC2S: Data,
    ivS2C: Data,
    now: @escaping @Sendable () -> Date = { Date() },
    startedAt: Date? = nil,
    maxAge: TimeInterval = SecureSessionSpec.maxSessionAgeSeconds,
    initialSendCounter: UInt64 = 1,
    initialRecvCounter: UInt64 = 1
  ) throws {
    guard sessionId.utf8.count == 43, sessionId.count == 43,
          let decodedSessionId = Base64URL.decode(sessionId), decodedSessionId.count == 32 else {
      throw SecureSessionError(.invalidFrame, "sessionId must be canonical 43-character base64url of 32 bytes")
    }
    guard kC2S.count == 32, kS2C.count == 32 else {
      throw SecureSessionError(.invalidKey, "AES-256 keys must be 32 bytes")
    }
    guard ivC2S.count == 12, ivS2C.count == 12 else {
      throw SecureSessionError(.invalidKey, "AES-GCM base IVs must be 12 bytes")
    }
    guard initialSendCounter >= 1, initialSendCounter <= SecureSessionSpec.maxRecordsPerDirection,
          initialRecvCounter >= 1, initialRecvCounter <= SecureSessionSpec.maxRecordsPerDirection else {
      throw SecureSessionError(.counterExhausted, "initial record counter is outside usable bounds")
    }
    self.role = role
    self.sessionId = sessionId
    switch role {
    case .client:
      self.sendDirection = SecureSessionSpec.directionC2S
      self.recvDirection = SecureSessionSpec.directionS2C
      self.sendKeyData = kC2S
      self.recvKeyData = kS2C
      self.sendIVData = ivC2S
      self.recvIVData = ivS2C
    case .host:
      self.sendDirection = SecureSessionSpec.directionS2C
      self.recvDirection = SecureSessionSpec.directionC2S
      self.sendKeyData = kS2C
      self.recvKeyData = kC2S
      self.sendIVData = ivS2C
      self.recvIVData = ivC2S
    }
    self.now = now
    self.startedAt = startedAt ?? now()
    self.maxAge = maxAge
    self._nextSendCounter = initialSendCounter
    self._expectedRecvCounter = initialRecvCounter
  }

  public convenience init(
    role: SecureSessionRole,
    sessionId: String,
    keys: SecureSessionDerivedKeys,
    now: @escaping @Sendable () -> Date = { Date() },
    startedAt: Date? = nil,
    maxAge: TimeInterval = SecureSessionSpec.maxSessionAgeSeconds,
    initialSendCounter: UInt64 = 1,
    initialRecvCounter: UInt64 = 1
  ) throws {
    try self.init(
      role: role,
      sessionId: sessionId,
      kC2S: keys.kC2S,
      kS2C: keys.kS2C,
      ivC2S: keys.ivC2S,
      ivS2C: keys.ivS2C,
      now: now,
      startedAt: startedAt,
      maxAge: maxAge,
      initialSendCounter: initialSendCounter,
      initialRecvCounter: initialRecvCounter
    )
  }

  public func sealJSON(_ value: JSONValue) throws -> Data {
    guard case .object = value else {
      throw SecureSessionError(.invalidJSON, "sealJSON requires a JSON object")
    }
    let encoded: Data
    do {
      encoded = try value.encodeUTF8()
    } catch {
      throw SecureSessionError(.invalidJSON, "payload cannot be serialized as JSON")
    }
    guard let text = String(data: encoded, encoding: .utf8) else {
      throw SecureSessionError(.invalidJSON, "serialized JSON is not UTF-8")
    }
    return try sealJSONText(text)
  }

  public func sealJSONText(_ json: String) throws -> Data {
    let result: Data = try lock.locked {
      try assertUsable()
      try assertCounterUsable(_nextSendCounter)
      let jsonBytes = Data(json.utf8)
      _ = try SecureSessionPrimitives.validateInnerJSON(jsonBytes)
      var plaintext = [UInt8]([SecureSessionSpec.innerKindJSON])
      plaintext.append(contentsOf: [UInt8](jsonBytes))
      let counter = _nextSendCounter
      let nonce = try SecureSessionPrimitives.secureRecordNonce(ivBase: sendIVData, counter: counter)
      let aad = try SecureSessionPrimitives.buildSecureRecordAAD(sessionId: sessionId, directionByte: sendDirection, counter: counter)
      let box: AES.GCM.SealedBox
      do {
        let aesNonce = try AES.GCM.Nonce(data: nonce)
        box = try AES.GCM.seal(Data(plaintext), using: SymmetricKey(data: sendKeyData), nonce: aesNonce, authenticating: aad)
      } catch {
        throw SecureSessionError(.decryptFailed, "AES-GCM sealing failed")
      }
      let body = joinedData([box.ciphertext, box.tag])
      guard body.count >= 18, body.count <= SecureSessionSpec.maxRecordBodyByteCount else {
        throw SecureSessionError(.invalidLength, "encrypted record body length is out of bounds")
      }
      var header = [UInt8](SecureSessionSpec.magic)
      header.append(SecureSessionSpec.version)
      header.append(SecureSessionSpec.msgEncryptedRecord)
      header.append(sendDirection)
      header.append(contentsOf: SecureSessionPrimitives.uint64BEBytes(counter))
      header.append(contentsOf: SecureSessionPrimitives.uint32BEBytes(UInt32(body.count)))
      _nextSendCounter = counter + 1
      return joinedData([Data(header), body])
    }
    return result
  }

  public func open(_ frame: Data) throws -> JSONValue {
    try openRecord(frame).value
  }

  public func openText(_ frame: Data) throws -> String {
    try openRecord(frame).text
  }

  public func close() {
    lock.locked {
      guard !_closed else { return }
      _closed = true
      wipeBytes(&sendKeyData)
      wipeBytes(&recvKeyData)
      wipeBytes(&sendIVData)
      wipeBytes(&recvIVData)
    }
  }

  private func openRecord(_ frame: Data) throws -> (text: String, value: JSONValue) {
    let result: (text: String, value: JSONValue) = try lock.locked {
      try assertUsable()
      let minimumBody = 18
      guard frame.count <= SecureSessionSpec.maxRecordFrameByteCount,
            frame.count >= SecureSessionSpec.recordHeaderByteCount + minimumBody else {
        throw SecureSessionError(.invalidLength, "encrypted record frame length is out of bounds")
      }
      let bytes = [UInt8](frame)
      guard Array(bytes[0..<4]) == [UInt8](SecureSessionSpec.magic),
            bytes[4] == SecureSessionSpec.version, bytes[5] == SecureSessionSpec.msgEncryptedRecord else {
        throw SecureSessionError(.invalidFrame, "frame is not a WSEC encrypted record")
      }
      let directionByte = bytes[6]
      guard directionByte == recvDirection else {
        throw SecureSessionError(.directionMismatch, "encrypted record direction is not accepted on this channel")
      }
      let bodyLength = SecureSessionPrimitives.readUInt32BE(bytes, at: 15)
      guard bodyLength >= UInt32(minimumBody), bodyLength <= UInt32(SecureSessionSpec.maxRecordBodyByteCount),
            Int(bodyLength) == bytes.count - SecureSessionSpec.recordHeaderByteCount else {
        throw SecureSessionError(.invalidLength, "encrypted record bodyLen does not match frame length")
      }
      let counter = SecureSessionPrimitives.readUInt64BE(bytes, at: 7)
      try assertCounterUsable(_expectedRecvCounter)
      guard counter >= _expectedRecvCounter else {
        throw SecureSessionError(.replay, "encrypted record counter was already consumed")
      }
      guard counter <= _expectedRecvCounter else {
        throw SecureSessionError(.counterGap, "encrypted record counter skipped a value")
      }
      try assertCounterUsable(counter)
      let nonce = try SecureSessionPrimitives.secureRecordNonce(ivBase: recvIVData, counter: counter)
      let aad = try SecureSessionPrimitives.buildSecureRecordAAD(sessionId: sessionId, directionByte: directionByte, counter: counter)
      let body = Data(bytes[SecureSessionSpec.recordHeaderByteCount..<bytes.count])
      let ciphertext = Data(body.prefix(body.count - 16))
      let tag = Data(body.suffix(16))
      let plaintext: Data
      do {
        let aesNonce = try AES.GCM.Nonce(data: nonce)
        let box = try AES.GCM.SealedBox(nonce: aesNonce, ciphertext: ciphertext, tag: tag)
        plaintext = try AES.GCM.open(box, using: SymmetricKey(data: recvKeyData), authenticating: aad)
      } catch {
        throw SecureSessionError(.decryptFailed, "encrypted record AEAD authentication failed")
      }
      guard plaintext.first == SecureSessionSpec.innerKindJSON else {
        throw SecureSessionError(.invalidInnerKind, "encrypted record innerKind is not supported")
      }
      let validated = try SecureSessionPrimitives.validateInnerJSON(Data(plaintext.dropFirst()))
      _expectedRecvCounter = _expectedRecvCounter + 1
      return validated
    }
    return result
  }

  private func assertCounterUsable(_ counter: UInt64) throws {
    guard counter >= 1, counter <= SecureSessionSpec.maxRecordsPerDirection else {
      throw SecureSessionError(.counterExhausted, "secure session record counter limit reached")
    }
  }

  private func assertUsable() throws {
    if _closed { throw SecureSessionError(.invalidState, "secure session codec is closed") }
    if now().timeIntervalSince(startedAt) >= maxAge {
      throw SecureSessionError(.sessionExpired, "secure session lifetime limit reached")
    }
  }
}

// MARK: - Client handshake

public final class ClientSecureHandshake: @unchecked Sendable {
  public enum State: String, Sendable, Equatable {
    case idle
    case awaitingFlight2
    case active
    case failed
    case closed
  }

  public let deviceId: String
  public let devicePublicKeySPKI: Data
  public let hostPublicKeySPKI: Data
  public let hostIdentity: String

  private let lock = NSLock()
  private let deviceIdBytes: Data
  private let hostIdentityDigest: Data
  private let hostSigningPublicKey: P256.Signing.PublicKey
  private let deviceSigningPublicKey: P256.Signing.PublicKey
  private let signDevice: @Sendable (Data) throws -> Data
  private let now: @Sendable () -> Date
  private var ephemeralPrivateKey: P256.KeyAgreement.PrivateKey?
  private let ephemeralPublicPoint: Data
  private let nonceC: Data
  private var _state: State = .idle
  private var _sessionId: String?
  private var _codec: SecureRecordCodec?

  public var state: State { lock.locked { _state } }
  public var sessionId: String? { lock.locked { _sessionId } }
  public var activeCodec: SecureRecordCodec? { lock.locked { _codec } }

  public init(
    deviceId: String,
    devicePublicKeySPKI: Data,
    hostPublicKeySPKI: Data,
    hostIdentity: String,
    signDevice: @escaping @Sendable (Data) throws -> Data,
    ephemeralPrivateKey: Data? = nil,
    nonceC: Data? = nil,
    now: @escaping @Sendable () -> Date = { Date() }
  ) throws {
    let deviceBytes = try SecureSessionPrimitives.validateDeviceId(deviceId)
    let deviceKey = try SecureSessionPrimitives.parseP256PublicKeySPKI(devicePublicKeySPKI)
    let hostKey = try SecureSessionPrimitives.parseP256PublicKeySPKI(hostPublicKeySPKI, expectedIdentity: hostIdentity)

    let ephKey: P256.KeyAgreement.PrivateKey
    if let scalar = ephemeralPrivateKey {
      guard SecureSessionPrimitives.isValidP256Scalar(scalar), let key = try? P256.KeyAgreement.PrivateKey(rawRepresentation: scalar) else {
        throw SecureSessionError(.invalidKey, "ephemeral P-256 private scalar is out of range")
      }
      ephKey = key
    } else {
      ephKey = P256.KeyAgreement.PrivateKey()
    }
    let ephPoint = ephKey.publicKey.x963Representation
    guard SecureSessionPrimitives.isValidP256UncompressedPoint(ephPoint) else {
      throw SecureSessionError(.invalidKey, "ephemeral P-256 public point is invalid")
    }
    let nonceData: Data
    if let nonceC {
      guard nonceC.count == 32 else { throw SecureSessionError(.invalidLength, "nonceC must be 32 bytes") }
      nonceData = nonceC
    } else {
      nonceData = Self.makeNonceC()
    }

    self.deviceId = deviceId
    self.deviceIdBytes = deviceBytes
    self.devicePublicKeySPKI = devicePublicKeySPKI
    self.deviceSigningPublicKey = deviceKey
    self.hostPublicKeySPKI = hostPublicKeySPKI
    self.hostIdentity = hostIdentity
    self.hostIdentityDigest = Data(SHA256.hash(data: hostPublicKeySPKI))
    self.hostSigningPublicKey = hostKey
    self.signDevice = signDevice
    self.now = now
    self.ephemeralPrivateKey = ephKey
    self.ephemeralPublicPoint = ephPoint
    self.nonceC = nonceData
  }

  public convenience init(
    deviceId: String,
    deviceSigner: any DeviceSigner,
    hostPublicKeySPKI: Data,
    hostIdentity: String,
    ephemeralPrivateKey: Data? = nil,
    nonceC: Data? = nil,
    now: @escaping @Sendable () -> Date = { Date() }
  ) throws {
    let spki = try deviceSigner.publicKeySPKI()
    try self.init(
      deviceId: deviceId,
      devicePublicKeySPKI: spki,
      hostPublicKeySPKI: hostPublicKeySPKI,
      hostIdentity: hostIdentity,
      signDevice: { message in try deviceSigner.sign(message) },
      ephemeralPrivateKey: ephemeralPrivateKey,
      nonceC: nonceC,
      now: now
    )
  }

  public func makeFlight1() throws -> Data {
    let frame: Data = try lock.locked {
      guard _state == .idle else {
        throw SecureSessionError(.invalidState, "Flight 1 is not accepted in the current handshake state")
      }
      let flight1 = try SecureSessionPrimitives.buildFlight1(deviceId: deviceId, nonceC: nonceC, clientEphPoint: ephemeralPublicPoint)
      _state = .awaitingFlight2
      return flight1
    }
    return frame
  }

  public func receiveFlight2(_ frame: Data) throws -> (flight3: Data, codec: SecureRecordCodec) {
    let result: (flight3: Data, codec: SecureRecordCodec) = try lock.locked {
      guard _state == .awaitingFlight2, ephemeralPrivateKey != nil else {
        throw SecureSessionError(.invalidState, "Flight 2 is not accepted in the current handshake state")
      }
      do {
        let parsed = try SecureSessionPrimitives.parseFlight2(frame)
        guard let ephKey = ephemeralPrivateKey else {
          throw SecureSessionError(.invalidState, "ephemeral ECDH key is no longer available")
        }
        var z: Data
        do {
          z = try SecureSessionPrimitives.computeP256ECDHZ(privateKey: ephKey, peerPoint: parsed.hostEphPoint)
        } catch {
          ephemeralPrivateKey = nil
          throw error
        }
        ephemeralPrivateKey = nil
        defer { wipeBytes(&z) }

        let transcript = try SecureSessionPrimitives.computeSecureTranscript(
          hostIdentityDigest: hostIdentityDigest,
          deviceId: deviceId,
          nonceC: nonceC,
          nonceS: parsed.nonceS,
          clientEphPoint: ephemeralPublicPoint,
          hostEphPoint: parsed.hostEphPoint,
          devicePublicKeySPKI: devicePublicKeySPKI
        )
        var derived = try SecureSessionPrimitives.deriveSecureSessionKeys(
          z: z, nonceC: nonceC, nonceS: parsed.nonceS, transcriptHash: transcript.transcriptHash
        )
        defer { derived.wipeIntermediateMaterial() }

        guard Data(SHA256.hash(data: hostPublicKeySPKI)) == hostIdentityDigest else {
          throw SecureSessionError(.invalidKey, "pinned host SPKI digest mismatch")
        }
        let serverMessage = try SecureSessionPrimitives.serverAuthMessage(transcriptHash: transcript.transcriptHash)
        guard SecureSessionPrimitives.verifyRawES256(publicKey: hostSigningPublicKey, message: serverMessage, signature: parsed.serverSig) else {
          throw SecureSessionError(.invalidSignature, "Flight 2 server signature verification failed")
        }
        let expectedServerConfirm = try SecureSessionPrimitives.computeServerConfirm(
          kConfirmS: derived.kConfirmS, transcriptHash: transcript.transcriptHash
        )
        guard SecureSessionPrimitives.constantTimeEqual(parsed.serverConfirm, expectedServerConfirm) else {
          throw SecureSessionError(.confirmMismatch, "Flight 2 serverConfirm verification failed")
        }

        let clientMessage = try SecureSessionPrimitives.clientAuthMessage(transcriptHash: transcript.transcriptHash)
        let clientSig: Data
        do {
          clientSig = try signDevice(clientMessage)
        } catch {
          throw SecureSessionError(.invalidSignature, "device static signing closure failed")
        }
        try SecureSessionPrimitives.validateRawES256Signature(clientSig)
        guard SecureSessionPrimitives.verifyRawES256(publicKey: deviceSigningPublicKey, message: clientMessage, signature: clientSig) else {
          throw SecureSessionError(.invalidSignature, "device signer signature does not verify with devicePublicKey")
        }
        let clientConfirm = try SecureSessionPrimitives.computeClientConfirm(
          kConfirmC: derived.kConfirmC, transcriptHash: transcript.transcriptHash
        )
        let flight3 = try SecureSessionPrimitives.buildFlight3(clientSig: clientSig, clientConfirm: clientConfirm)
        let codec = try SecureRecordCodec(
          role: .client, sessionId: transcript.sessionId, keys: derived, now: now, startedAt: now()
        )
        _sessionId = transcript.sessionId
        _codec = codec
        _state = .active
        return (flight3: flight3, codec: codec)
      } catch let error as SecureSessionError {
        _codec = nil
        _state = .failed
        throw error
      } catch {
        _codec = nil
        _state = .failed
        throw SecureSessionError(.invalidFrame, "secure handshake failed")
      }
    }
    return result
  }

  public func abort() {
    lock.locked {
      ephemeralPrivateKey = nil
      _codec?.close()
      _codec = nil
      if _state != .closed { _state = .failed }
    }
  }

  public func close() {
    lock.locked {
      ephemeralPrivateKey = nil
      _codec?.close()
      _state = .closed
    }
  }

  private static func makeNonceC() -> Data {
    var generator = SystemRandomNumberGenerator()
    var bytes = [UInt8](repeating: 0, count: 32)
    for i in 0..<bytes.count { bytes[i] = UInt8.random(in: UInt8.min...UInt8.max, using: &generator) }
    return Data(bytes)
  }
}
