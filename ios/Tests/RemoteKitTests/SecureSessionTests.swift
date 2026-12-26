import CryptoKit
import Foundation
import Testing
@testable import RemoteKit

private struct SecureSessionVectors: Decodable {
  struct Scalars: Decodable {
    let skHostStatic: String
    let skClientStatic: String
    let eC: String
    let eS: String
  }

  struct PublicKeys: Decodable {
    let hostSPKIDERHex: String
    let hostPublicKeyBase64Url: String
    let hostIdentity: String
    let hostIdentityDigestHex: String
    let deviceSPKIDERHex: String
    let devicePublicKeyBase64Url: String
    let clientEphPointHex: String
    let hostEphPointHex: String
  }

  struct HandshakeInputs: Decodable {
    let deviceId: String
    let deviceIdUtf8Hex: String
    let nonceCHex: String
    let nonceSHex: String
  }

  struct ECDH: Decodable {
    let zHex: String
  }

  struct Transcript: Decodable {
    let bytesHex: String
    let byteLength: Int
    let hashHex: String
    let hashBase64Url: String
    let sessionId: String
  }

  struct HKDF: Decodable {
    let saltHex: String
    let prkHex: String
    let kConfirmCHex: String
    let kConfirmSHex: String
    let kC2SHex: String
    let kS2CHex: String
    let ivC2SHex: String
    let ivS2CHex: String
  }

  struct Auth: Decodable {
    let serverMessageHex: String
    let clientMessageHex: String
    let serverConfirmHex: String
    let clientConfirmHex: String
  }

  struct HandshakeFrames: Decodable {
    let flight1Hex: String
    let flight2SampleHex: String
    let flight3SampleHex: String
  }

  struct AEADVector: Decodable {
    let name: String
    let direction: String
    let directionByte: Int
    let counter: String
    let counterHex16: String
    let keyHex: String
    let ivBaseHex: String
    let nonceHex: String
    let aadHex: String
    let jsonUtf8: String
    let jsonUtf8Hex: String
    let plaintextHex: String
    let ciphertextHex: String
    let tagHex: String
    let bodyHex: String
    let frameHex: String
  }

  struct Negative: Decodable {
    let compressedPrefixPointHex: String
    let infinityPrefixPointHex: String
    let offCurvePointHex: String
    let xCoordinateEqualsPPointHex: String
    let wrongDeviceId: String
    let badClientConfirmFlight3Hex: String
  }

  let format: String
  let version: Int
  let contract: String
  let scalarsHex: Scalars
  let publicKeys: PublicKeys
  let handshakeInputs: HandshakeInputs
  let ecdh: ECDH
  let transcript: Transcript
  let hkdf: HKDF
  let auth: Auth
  let handshakeFrames: HandshakeFrames
  let aead: [AEADVector]
  let negative: Negative
}

private func hexData(_ hex: String) -> Data {
  precondition(hex.count % 2 == 0, "hex string must have even length")
  var out = Data(capacity: hex.count / 2)
  var index = hex.startIndex
  while index < hex.endIndex {
    let next = hex.index(index, offsetBy: 2)
    out.append(UInt8(hex[index..<next], radix: 16)!)
    index = next
  }
  return out
}

private func loadSecureVectors() throws -> SecureSessionVectors {
  let fileManager = FileManager.default
  let testFileURL = URL(fileURLWithPath: #filePath)
  let packageDir = testFileURL
    .deletingLastPathComponent()
    .deletingLastPathComponent()
    .deletingLastPathComponent()
  let repoRoot = packageDir.deletingLastPathComponent()
  let cwd = URL(fileURLWithPath: fileManager.currentDirectoryPath)
  let candidates = [
    repoRoot.appendingPathComponent("docs/transport-secure-v1-vectors.json"),
    cwd.appendingPathComponent("docs/transport-secure-v1-vectors.json"),
    cwd.deletingLastPathComponent().appendingPathComponent("docs/transport-secure-v1-vectors.json"),
  ]
  for url in candidates where fileManager.fileExists(atPath: url.path) {
    let data = try Data(contentsOf: url)
    return try JSONDecoder().decode(SecureSessionVectors.self, from: data)
  }
  throw SecureSessionError(.invalidFrame, "docs/transport-secure-v1-vectors.json not found from \(fileManager.currentDirectoryPath)")
}

private func expectSecureError(
  _ code: SecureSessionErrorCode,
  sourceLocation: SourceLocation = #_sourceLocation,
  _ body: () throws -> Void
) {
  do {
    try body()
    Issue.record("Expected SecureSessionError \(code.rawValue), but call succeeded", sourceLocation: sourceLocation)
  } catch let error as SecureSessionError {
    #expect(error.code == code, "expected \(code.rawValue), got \(error.code.rawValue): \(error.message)", sourceLocation: sourceLocation)
    #expect(error.closeCode == SecureSessionSpec.closePolicyViolation, sourceLocation: sourceLocation)
  } catch {
    Issue.record("Expected SecureSessionError \(code.rawValue), got \(error)", sourceLocation: sourceLocation)
  }
}

private func derivedKeys(_ v: SecureSessionVectors) throws -> SecureSessionDerivedKeys {
  try SecureSessionPrimitives.deriveSecureSessionKeys(
    z: hexData(v.ecdh.zHex),
    nonceC: hexData(v.handshakeInputs.nonceCHex),
    nonceS: hexData(v.handshakeInputs.nonceSHex),
    transcriptHash: hexData(v.transcript.hashHex)
  )
}

private func makeHostCodec(
  _ v: SecureSessionVectors,
  initialSendCounter: UInt64 = 1,
  initialRecvCounter: UInt64 = 1
) throws -> SecureRecordCodec {
  try SecureRecordCodec(
    role: .host,
    sessionId: v.transcript.sessionId,
    keys: derivedKeys(v),
    initialSendCounter: initialSendCounter,
    initialRecvCounter: initialRecvCounter
  )
}

private func makeClientCodec(
  _ v: SecureSessionVectors,
  initialSendCounter: UInt64 = 1,
  initialRecvCounter: UInt64 = 1
) throws -> SecureRecordCodec {
  try SecureRecordCodec(
    role: .client,
    sessionId: v.transcript.sessionId,
    keys: derivedKeys(v),
    initialSendCounter: initialSendCounter,
    initialRecvCounter: initialRecvCounter
  )
}

@Suite("secure.session.v1 shared vectors")
struct SecureSessionVectorTests {
  @Test("P-256 public points and ECDH Z match shared vectors and reject bad points")
  func ecdhAndPointValidation() throws {
    let v = try loadSecureVectors()
    #expect(v.contract == "secure.session.v1" && v.version == 1 && !v.format.isEmpty)
    let eC = hexData(v.scalarsHex.eC)
    let eS = hexData(v.scalarsHex.eS)
    let clientPoint = hexData(v.publicKeys.clientEphPointHex)
    let hostPoint = hexData(v.publicKeys.hostEphPointHex)
    #expect(try SecureSessionPrimitives.p256PublicPointFromScalar(eC) == clientPoint)
    #expect(try SecureSessionPrimitives.p256PublicPointFromScalar(eS) == hostPoint)
    #expect(try SecureSessionPrimitives.computeP256ECDHZ(privateScalar: eC, peerPoint: hostPoint) == hexData(v.ecdh.zHex))
    #expect(try SecureSessionPrimitives.computeP256ECDHZ(privateScalar: eS, peerPoint: clientPoint) == hexData(v.ecdh.zHex))

    #expect(SecureSessionPrimitives.isValidP256UncompressedPoint(clientPoint))
    #expect(SecureSessionPrimitives.isValidP256UncompressedPoint(hostPoint))
    let badPoints = [
      v.negative.compressedPrefixPointHex,
      v.negative.infinityPrefixPointHex,
      v.negative.offCurvePointHex,
      v.negative.xCoordinateEqualsPPointHex,
    ]
    for hex in badPoints {
      let point = hexData(hex)
      #expect(!SecureSessionPrimitives.isValidP256UncompressedPoint(point))
      expectSecureError(.invalidPoint) { _ = try SecureSessionPrimitives.computeP256ECDHZ(privateScalar: eC, peerPoint: point) }
    }
    let shortPoint = clientPoint.dropLast()
    #expect(!SecureSessionPrimitives.isValidP256UncompressedPoint(Data(shortPoint)))

    let zeroScalar = Data(repeating: 0, count: 32)
    let maxScalar = Data(repeating: 0xFF, count: 32)
    #expect(!SecureSessionPrimitives.isValidP256Scalar(zeroScalar))
    #expect(!SecureSessionPrimitives.isValidP256Scalar(maxScalar))
    #expect(!SecureSessionPrimitives.isValidP256Scalar(eC.dropLast()))
    expectSecureError(.invalidKey) { _ = try SecureSessionPrimitives.p256PublicPointFromScalar(zeroScalar) }
    expectSecureError(.invalidKey) { _ = try SecureSessionPrimitives.computeP256ECDHZ(privateScalar: maxScalar, peerPoint: hostPoint) }
  }

  @Test("SPKI, hostIdentity, transcript, sessionId and Flight1 match shared vectors")
  func transcriptAndIdentity() throws {
    let v = try loadSecureVectors()
    let hostSPKI = hexData(v.publicKeys.hostSPKIDERHex)
    let deviceSPKI = hexData(v.publicKeys.deviceSPKIDERHex)
    let clientStatic = try P256.Signing.PrivateKey(rawRepresentation: hexData(v.scalarsHex.skClientStatic))
    let hostStatic = try P256.Signing.PrivateKey(rawRepresentation: hexData(v.scalarsHex.skHostStatic))
    #expect(clientStatic.publicKey.derRepresentation == deviceSPKI)
    #expect(hostStatic.publicKey.derRepresentation == hostSPKI)
    #expect(Base64URL.encode(hostSPKI) == v.publicKeys.hostPublicKeyBase64Url)
    #expect(Base64URL.encode(deviceSPKI) == v.publicKeys.devicePublicKeyBase64Url)
    #expect(Base64URL.decode(v.publicKeys.hostPublicKeyBase64Url) == hostSPKI)
    #expect(Base64URL.decode(v.publicKeys.devicePublicKeyBase64Url) == deviceSPKI)
    let digest = SecureSessionPrimitives.hostIdentityDigest(spkiDER: hostSPKI)
    #expect(digest == hexData(v.publicKeys.hostIdentityDigestHex))
    #expect(Base64URL.encode(digest) == v.publicKeys.hostIdentity)
    _ = try SecureSessionPrimitives.parseP256PublicKeySPKIBase64URL(v.publicKeys.hostPublicKeyBase64Url, expectedIdentity: v.publicKeys.hostIdentity)
    expectSecureError(.invalidKey) {
      _ = try SecureSessionPrimitives.parseP256PublicKeySPKI(deviceSPKI, expectedIdentity: v.publicKeys.hostIdentity)
    }

    let transcript = try SecureSessionPrimitives.computeSecureTranscript(
      hostIdentityDigest: digest,
      deviceId: v.handshakeInputs.deviceId,
      nonceC: hexData(v.handshakeInputs.nonceCHex),
      nonceS: hexData(v.handshakeInputs.nonceSHex),
      clientEphPoint: hexData(v.publicKeys.clientEphPointHex),
      hostEphPoint: hexData(v.publicKeys.hostEphPointHex),
      devicePublicKeySPKI: deviceSPKI
    )
    #expect(transcript.transcriptBytes == hexData(v.transcript.bytesHex))
    #expect(transcript.transcriptBytes.count == v.transcript.byteLength)
    #expect(transcript.transcriptHash == hexData(v.transcript.hashHex))
    #expect(Base64URL.encode(transcript.transcriptHash) == v.transcript.hashBase64Url)
    #expect(transcript.sessionId == v.transcript.sessionId)

    let flight1Data = hexData(v.handshakeFrames.flight1Hex)
    let parsed1 = try SecureSessionPrimitives.parseFlight1(flight1Data)
    #expect(parsed1.deviceId == v.handshakeInputs.deviceId)
    #expect(parsed1.nonceC == hexData(v.handshakeInputs.nonceCHex))
    #expect(parsed1.clientEphPoint == hexData(v.publicKeys.clientEphPointHex))
    #expect(try SecureSessionPrimitives.buildFlight1(deviceId: v.handshakeInputs.deviceId, nonceC: parsed1.nonceC, clientEphPoint: parsed1.clientEphPoint) == flight1Data)
    #expect(try SecureSessionPrimitives.verifyFlight1DeviceId(flight1Data, expectedDeviceId: v.handshakeInputs.deviceId) == parsed1)
    expectSecureError(.deviceIdMismatch) {
      _ = try SecureSessionPrimitives.verifyFlight1DeviceId(flight1Data, expectedDeviceId: v.negative.wrongDeviceId)
    }
  }

  @Test("HKDF outputs, auth messages and confirms match shared vectors")
  func hkdfAndConfirms() throws {
    let v = try loadSecureVectors()
    let keys = try derivedKeys(v)
    #expect(keys.salt == hexData(v.hkdf.saltHex))
    #expect(keys.prk == hexData(v.hkdf.prkHex))
    #expect(keys.kConfirmC == hexData(v.hkdf.kConfirmCHex))
    #expect(keys.kConfirmS == hexData(v.hkdf.kConfirmSHex))
    #expect(keys.kC2S == hexData(v.hkdf.kC2SHex))
    #expect(keys.kS2C == hexData(v.hkdf.kS2CHex))
    #expect(keys.ivC2S == hexData(v.hkdf.ivC2SHex))
    #expect(keys.ivS2C == hexData(v.hkdf.ivS2CHex))

    let hash = hexData(v.transcript.hashHex)
    #expect(try SecureSessionPrimitives.serverAuthMessage(transcriptHash: hash) == hexData(v.auth.serverMessageHex))
    #expect(try SecureSessionPrimitives.clientAuthMessage(transcriptHash: hash) == hexData(v.auth.clientMessageHex))
    #expect(try SecureSessionPrimitives.computeServerConfirm(kConfirmS: keys.kConfirmS, transcriptHash: hash) == hexData(v.auth.serverConfirmHex))
    #expect(try SecureSessionPrimitives.computeClientConfirm(kConfirmC: keys.kConfirmC, transcriptHash: hash) == hexData(v.auth.clientConfirmHex))
  }

  @Test("AES-GCM AEAD vectors match nonce, AAD and exact sealed frames in both directions")
  func aeadVectors() throws {
    let v = try loadSecureVectors()
    #expect(v.aead.count >= 4)
    for vector in v.aead {
      let counter = try #require(UInt64(vector.counter))
      let direction = try #require(UInt8(exactly: vector.directionByte))
      #expect(direction == vKeyDirection(vector.direction))
      let nonce = try SecureSessionPrimitives.secureRecordNonce(ivBase: hexData(vector.ivBaseHex), counter: counter)
      #expect(nonce == hexData(vector.nonceHex))
      let aad = try SecureSessionPrimitives.buildSecureRecordAAD(
        sessionId: v.transcript.sessionId, directionByte: direction, counter: counter
      )
      #expect(aad == hexData(vector.aadHex))
      #expect(hexData(vector.plaintextHex) == hexData("01" + vector.jsonUtf8Hex))
      #expect(hexData(vector.bodyHex) == hexData(vector.ciphertextHex) + hexData(vector.tagHex))
      #expect(hexData(vector.frameHex).count == 19 + hexData(vector.bodyHex).count)

      let isC2S = vector.direction == "c2s"
      let senderRole: SecureSessionRole = isC2S ? .client : .host
      let receiverRole: SecureSessionRole = isC2S ? .host : .client
      let sender = try SecureRecordCodec(
        role: senderRole, sessionId: v.transcript.sessionId, keys: derivedKeys(v),
        initialSendCounter: counter, initialRecvCounter: 1
      )
      let receiver = try SecureRecordCodec(
        role: receiverRole, sessionId: v.transcript.sessionId, keys: derivedKeys(v),
        initialSendCounter: 1, initialRecvCounter: counter
      )
      let sealed = try sender.sealJSONText(vector.jsonUtf8)
      #expect(sealed == hexData(vector.frameHex), "sealed frame mismatch for \(vector.name)")
      #expect(sender.nextSendCounter == counter + 1)
      #expect(try receiver.openText(sealed) == vector.jsonUtf8)
      #expect(receiver.expectedRecvCounter == counter + 1)
      let receiverJSON = try SecureRecordCodec(
        role: receiverRole, sessionId: v.transcript.sessionId, keys: derivedKeys(v),
        initialSendCounter: 1, initialRecvCounter: counter
      )
      #expect(try receiverJSON.open(sealed) == JSONValue.parse(vector.jsonUtf8))
      #expect(receiverJSON.expectedRecvCounter == counter + 1)
      #expect(SecureSessionPrimitives.inspectActiveInbound(data: sealed).allowed)
      #expect(SecureSessionPrimitives.inspectActiveInbound(data: sealed).kind == .encryptedRecord)
    }
  }

  private func vKeyDirection(_ direction: String) -> UInt8 {
    direction == "c2s" ? SecureSessionSpec.directionC2S : SecureSessionSpec.directionS2C
  }
}

@Suite("secure.session.v1 handshake and record negatives")
struct SecureSessionHandshakeTests {
  private func makeClientHandshake(
    _ v: SecureSessionVectors,
    hostSPKI: Data? = nil,
    hostIdentity: String? = nil,
    signDevice: (@Sendable (Data) throws -> Data)? = nil
  ) throws -> ClientSecureHandshake {
    let deviceSigningKey = try P256.Signing.PrivateKey(rawRepresentation: hexData(v.scalarsHex.skClientStatic))
    let signer: @Sendable (Data) throws -> Data = signDevice ?? { message in
      try deviceSigningKey.signature(for: message).rawRepresentation
    }
    return try ClientSecureHandshake(
      deviceId: v.handshakeInputs.deviceId,
      devicePublicKeySPKI: hexData(v.publicKeys.deviceSPKIDERHex),
      hostPublicKeySPKI: hostSPKI ?? hexData(v.publicKeys.hostSPKIDERHex),
      hostIdentity: hostIdentity ?? v.publicKeys.hostIdentity,
      signDevice: signer,
      ephemeralPrivateKey: hexData(v.scalarsHex.eC),
      nonceC: hexData(v.handshakeInputs.nonceCHex)
    )
  }

  @Test("Client Flight1/2/3 handshake completes and yields interoperable active codecs")
  func fullHandshakeHappyPath() throws {
    let v = try loadSecureVectors()
    let flight1Expected = hexData(v.handshakeFrames.flight1Hex)
    let flight2Data = hexData(v.handshakeFrames.flight2SampleHex)
    let flight3Sample = hexData(v.handshakeFrames.flight3SampleHex)
    let keys = try derivedKeys(v)

    _ = try SecureSessionPrimitives.verifyServerFlight2(
      flight2Data,
      hostPublicKeySPKI: hexData(v.publicKeys.hostSPKIDERHex),
      expectedHostIdentity: v.publicKeys.hostIdentity,
      transcriptHash: hexData(v.transcript.hashHex),
      kConfirmS: keys.kConfirmS
    )
    _ = try SecureSessionPrimitives.verifyFlight3(
      flight3Sample,
      devicePublicKeySPKI: hexData(v.publicKeys.deviceSPKIDERHex),
      transcriptHash: hexData(v.transcript.hashHex),
      kConfirmC: keys.kConfirmC
    )

    let handshake = try makeClientHandshake(v)
    #expect(handshake.state == .idle)
    expectSecureError(.invalidState) { _ = try handshake.receiveFlight2(flight2Data) }
    #expect(handshake.state == .idle)
    #expect(try handshake.makeFlight1() == flight1Expected)
    #expect(handshake.state == .awaitingFlight2)
    expectSecureError(.invalidState) { _ = try handshake.makeFlight1() }

    let (flight3, clientCodec) = try handshake.receiveFlight2(flight2Data)
    #expect(handshake.state == .active)
    #expect(handshake.sessionId == v.transcript.sessionId)
    #expect(handshake.activeCodec === clientCodec)
    let parsed3 = try SecureSessionPrimitives.verifyFlight3(
      flight3,
      devicePublicKeySPKI: hexData(v.publicKeys.deviceSPKIDERHex),
      transcriptHash: hexData(v.transcript.hashHex),
      kConfirmC: keys.kConfirmC
    )
    #expect(parsed3.clientConfirm == hexData(v.auth.clientConfirmHex))

    let hostCodec = try makeHostCodec(v)
    let c2s = try clientCodec.sealJSONText("{\"t\":\"ping\",\"n\":1}")
    #expect(try hostCodec.openText(c2s) == "{\"t\":\"ping\",\"n\":1}")
    let s2c = try hostCodec.sealJSON(.object(["t": .string("pong"), "ok": .bool(true)]))
    let opened = try clientCodec.open(s2c)
    #expect(opened == JSONValue.object(["t": .string("pong"), "ok": .bool(true)]))
    #expect(clientCodec.nextSendCounter == 2)
    #expect(clientCodec.expectedRecvCounter == 2)
    #expect(hostCodec.nextSendCounter == 2)
    #expect(hostCodec.expectedRecvCounter == 2)

    handshake.close()
    #expect(handshake.state == .closed)
    #expect(clientCodec.closed)
    expectSecureError(.invalidState) { _ = try clientCodec.sealJSONText("{}") }
  }

  @Test("Tampered Flight2 signature, confirm and signer identity fail closed")
  func flight2Tampering() throws {
    let v = try loadSecureVectors()
    let flight2Bytes = [UInt8](hexData(v.handshakeFrames.flight2SampleHex))

    var badSig = flight2Bytes
    badSig[120] ^= 0x01
    let badSigHandshake = try makeClientHandshake(v)
    _ = try badSigHandshake.makeFlight1()
    expectSecureError(.invalidSignature) { _ = try badSigHandshake.receiveFlight2(Data(badSig)) }
    #expect(badSigHandshake.state == .failed)
    #expect(badSigHandshake.activeCodec == nil)

    var badConfirm = flight2Bytes
    badConfirm[180] ^= 0x01
    let badConfirmHandshake = try makeClientHandshake(v)
    _ = try badConfirmHandshake.makeFlight1()
    expectSecureError(.confirmMismatch) { _ = try badConfirmHandshake.receiveFlight2(Data(badConfirm)) }
    #expect(badConfirmHandshake.state == .failed)

    let wrongHostKey = P256.Signing.PrivateKey().publicKey.derRepresentation
    let wrongHostDigest = SecureSessionPrimitives.hostIdentityDigest(spkiDER: wrongHostKey)
    let wrongHostIdentity = Base64URL.encode(wrongHostDigest)
    let wrongKeyHandshake = try makeClientHandshake(v, hostSPKI: wrongHostKey, hostIdentity: wrongHostIdentity)
    _ = try wrongKeyHandshake.makeFlight1()
    expectSecureError(.invalidSignature) { _ = try wrongKeyHandshake.receiveFlight2(hexData(v.handshakeFrames.flight2SampleHex)) }
    #expect(wrongKeyHandshake.state == .failed)

    let mismatchedPin = P256.Signing.PrivateKey().publicKey.derRepresentation
    expectSecureError(.invalidKey) {
      _ = try SecureSessionPrimitives.parseP256PublicKeySPKI(
        hexData(v.publicKeys.hostSPKIDERHex),
        expectedIdentity: Base64URL.encode(SecureSessionPrimitives.hostIdentityDigest(spkiDER: mismatchedPin))
      )
    }

    let attackerSigningKey = try P256.Signing.PrivateKey()
    let wrongSignerHandshake = try makeClientHandshake(v, signDevice: { message in
      try attackerSigningKey.signature(for: message).rawRepresentation
    })
    _ = try wrongSignerHandshake.makeFlight1()
    expectSecureError(.invalidSignature) { _ = try wrongSignerHandshake.receiveFlight2(hexData(v.handshakeFrames.flight2SampleHex)) }
    #expect(wrongSignerHandshake.state == .failed)

    let keys = try derivedKeys(v)
    let hash = hexData(v.transcript.hashHex)
    expectSecureError(.confirmMismatch) {
      _ = try SecureSessionPrimitives.verifyFlight3(
        hexData(v.negative.badClientConfirmFlight3Hex),
        devicePublicKeySPKI: hexData(v.publicKeys.deviceSPKIDERHex),
        transcriptHash: hash,
        kConfirmC: keys.kConfirmC
      )
    }
    var badF3Sig = [UInt8](hexData(v.handshakeFrames.flight3SampleHex))
    badF3Sig[10] ^= 0x40
    expectSecureError(.invalidSignature) {
      _ = try SecureSessionPrimitives.verifyFlight3(
        Data(badF3Sig),
        devicePublicKeySPKI: hexData(v.publicKeys.deviceSPKIDERHex),
        transcriptHash: hash,
        kConfirmC: keys.kConfirmC
      )
    }
  }

  @Test("Handshake frame lengths, headers and deviceId constraints are strictly enforced")
  func frameLengthAndHeaderValidation() throws {
    let v = try loadSecureVectors()
    let flight1 = hexData(v.handshakeFrames.flight1Hex)
    let flight2 = hexData(v.handshakeFrames.flight2SampleHex)
    let flight3 = hexData(v.handshakeFrames.flight3SampleHex)
    #expect(flight2.count == SecureSessionSpec.flight2ByteCount)
    #expect(flight3.count == SecureSessionSpec.flight3ByteCount)

    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.parseFlight2(flight2.dropLast()) }
    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.parseFlight2(flight2 + Data([0])) }
    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.parseFlight3(flight3.dropLast()) }
    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.parseFlight3(flight3 + Data([0])) }
    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.parseFlight1(flight1.dropLast()) }
    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.parseFlight1(flight1 + Data([0])) }

    var wrongType = [UInt8](flight2)
    wrongType[5] = SecureSessionSpec.msgClientHello
    expectSecureError(.invalidFrame) { _ = try SecureSessionPrimitives.parseFlight2(Data(wrongType)) }
    var wrongMagic = [UInt8](flight1)
    wrongMagic[0] = 0x00
    expectSecureError(.invalidFrame) { _ = try SecureSessionPrimitives.parseFlight1(Data(wrongMagic)) }

    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.buildFlight1(deviceId: v.handshakeInputs.deviceId, nonceC: Data(count: 31), clientEphPoint: hexData(v.publicKeys.clientEphPointHex)) }
    expectSecureError(.invalidDeviceId) { _ = try SecureSessionPrimitives.buildFlight1(deviceId: "", nonceC: Data(count: 32), clientEphPoint: hexData(v.publicKeys.clientEphPointHex)) }
    expectSecureError(.invalidDeviceId) { _ = try SecureSessionPrimitives.buildFlight1(deviceId: "bad device id", nonceC: Data(count: 32), clientEphPoint: hexData(v.publicKeys.clientEphPointHex)) }
    expectSecureError(.invalidDeviceId) { _ = try SecureSessionPrimitives.buildFlight1(deviceId: "bad\u{0}id", nonceC: Data(count: 32), clientEphPoint: hexData(v.publicKeys.clientEphPointHex)) }
    expectSecureError(.invalidSignature) { _ = try SecureSessionPrimitives.buildFlight3(clientSig: Data(count: 63), clientConfirm: Data(count: 32)) }
    expectSecureError(.invalidLength) { _ = try SecureSessionPrimitives.buildFlight3(clientSig: Data(repeating: 1, count: 64), clientConfirm: Data(count: 31)) }
    expectSecureError(.invalidSignature) { _ = try SecureSessionPrimitives.validateRawES256Signature(Data(count: 64)) }
    expectSecureError(.invalidSignature) { _ = try SecureSessionPrimitives.validateRawES256Signature(Data(repeating: 0xFF, count: 64)) }
  }

  @Test("Replay, counter gap and tampered tags do not advance receive counter")
  func replayGapAndTamper() throws {
    let v = try loadSecureVectors()
    let hostSender = try makeHostCodec(v)
    let clientReceiver = try makeClientCodec(v)
    let frame1 = try hostSender.sealJSONText("{\"seq\":1}")
    let frame2 = try hostSender.sealJSONText("{\"seq\":2}")

    #expect(try clientReceiver.openText(frame1) == "{\"seq\":1}")
    #expect(clientReceiver.expectedRecvCounter == 2)
    expectSecureError(.replay) { _ = try clientReceiver.open(frame1) }
    #expect(clientReceiver.expectedRecvCounter == 2)

    var tampered = [UInt8](frame2)
    tampered[tampered.count - 1] ^= 0x80
    expectSecureError(.decryptFailed) { _ = try clientReceiver.open(Data(tampered)) }
    #expect(clientReceiver.expectedRecvCounter == 2)
    #expect(try clientReceiver.openText(frame2) == "{\"seq\":2}")
    #expect(clientReceiver.expectedRecvCounter == 3)

    let skippedSender = try makeHostCodec(v, initialSendCounter: 5)
    let skippedFrame = try skippedSender.sealJSONText("{\"seq\":5}")
    let freshClient = try makeClientCodec(v)
    expectSecureError(.counterGap) { _ = try freshClient.open(skippedFrame) }
    #expect(freshClient.expectedRecvCounter == 1)

    let c2sSender = try makeClientCodec(v)
    let c2sFrame = try c2sSender.sealJSONText("{}")
    expectSecureError(.directionMismatch) { _ = try clientReceiver.open(c2sFrame) }
    var badDirection = [UInt8](c2sFrame)
    badDirection[6] = 0x09
    expectSecureError(.directionMismatch) { _ = try makeHostCodec(v).open(Data(badDirection)) }

    var badBodyLen = [UInt8](frame1)
    badBodyLen[18] &+= 1
    expectSecureError(.invalidLength) { _ = try makeClientCodec(v).open(Data(badBodyLen)) }
    expectSecureError(.invalidLength) { _ = try makeClientCodec(v).open(Data(count: 36)) }
    expectSecureError(.invalidLength) { _ = try makeClientCodec(v).open(frame1 + Data([0])) }
    var badRecordType = [UInt8](frame1)
    badRecordType[5] = 0x11
    expectSecureError(.invalidFrame) { _ = try makeClientCodec(v).open(Data(badRecordType)) }
  }

  @Test("Wrong key, IV and sessionId fail AEAD authentication")
  func wrongKeyAndSessionId() throws {
    let v = try loadSecureVectors()
    let keys = try derivedKeys(v)
    let hostSender = try makeHostCodec(v)
    let s2cFrame = try hostSender.sealJSONText("{\"a\":1}")

    let wrongKey = Data(repeating: 0xAB, count: 32)
    let wrongKeyCodec = try SecureRecordCodec(
      role: .client, sessionId: v.transcript.sessionId,
      kC2S: keys.kC2S, kS2C: wrongKey, ivC2S: keys.ivC2S, ivS2C: keys.ivS2C
    )
    expectSecureError(.decryptFailed) { _ = try wrongKeyCodec.open(s2cFrame) }

    var wrongIVBytes = [UInt8](keys.ivS2C)
    wrongIVBytes[0] ^= 0x01
    let wrongIVCodec = try SecureRecordCodec(
      role: .client, sessionId: v.transcript.sessionId,
      kC2S: keys.kC2S, kS2C: keys.kS2C, ivC2S: keys.ivC2S, ivS2C: Data(wrongIVBytes)
    )
    expectSecureError(.decryptFailed) { _ = try wrongIVCodec.open(s2cFrame) }

    let otherSessionId = Base64URL.encode(Data(repeating: 0x42, count: 32))
    let otherSessionCodec = try SecureRecordCodec(
      role: .client, sessionId: otherSessionId,
      kC2S: keys.kC2S, kS2C: keys.kS2C, ivC2S: keys.ivC2S, ivS2C: keys.ivS2C
    )
    expectSecureError(.decryptFailed) { _ = try otherSessionCodec.open(s2cFrame) }

    expectSecureError(.invalidKey) {
      _ = try SecureRecordCodec(
        role: .client, sessionId: v.transcript.sessionId,
        kC2S: Data(count: 16), kS2C: keys.kS2C, ivC2S: keys.ivC2S, ivS2C: keys.ivS2C
      )
    }
    expectSecureError(.invalidFrame) {
      _ = try SecureRecordCodec(
        role: .client, sessionId: "not-a-session-id",
        kC2S: keys.kC2S, kS2C: keys.kS2C, ivC2S: keys.ivC2S, ivS2C: keys.ivS2C
      )
    }
  }

  @Test("innerKind, strict UTF-8, single JSON object and BOM rules are enforced")
  func innerPayloadValidation() throws {
    let v = try loadSecureVectors()
    let keys = try derivedKeys(v)
    let hostReceiver = try makeHostCodec(v)
    func sealRawPlaintext(_ plaintext: Data) throws -> Data {
      let nonce = try SecureSessionPrimitives.secureRecordNonce(ivBase: keys.ivC2S, counter: 1)
      let aad = try SecureSessionPrimitives.buildSecureRecordAAD(
        sessionId: v.transcript.sessionId, directionByte: SecureSessionSpec.directionC2S, counter: 1
      )
      let box = try AES.GCM.seal(plaintext, using: SymmetricKey(data: keys.kC2S), nonce: AES.GCM.Nonce(data: nonce), authenticating: aad)
      var header: [UInt8] = [0x57, 0x53, 0x45, 0x43, 0x01, SecureSessionSpec.msgEncryptedRecord, SecureSessionSpec.directionC2S]
      header.append(contentsOf: [0, 0, 0, 0, 0, 0, 0, 1])
      let bodyCount = UInt32(box.ciphertext.count + 16)
      header.append(contentsOf: [UInt8((bodyCount >> 24) & 0xFF), UInt8((bodyCount >> 16) & 0xFF), UInt8((bodyCount >> 8) & 0xFF), UInt8(bodyCount & 0xFF)])
      return Data(header) + box.ciphertext + box.tag
    }

    expectSecureError(.invalidInnerKind) { _ = try hostReceiver.open(sealRawPlaintext(Data([0x02]) + Data("{}".utf8))) }
    expectSecureError(.invalidJSON) { _ = try hostReceiver.open(sealRawPlaintext(Data([0x01]) + Data("[1,2]".utf8))) }
    expectSecureError(.invalidJSON) { _ = try hostReceiver.open(sealRawPlaintext(Data([0x01]) + Data("{} {}".utf8))) }
    expectSecureError(.invalidJSON) { _ = try hostReceiver.open(sealRawPlaintext(Data([0x01, 0xFF, 0x7B]))) }
    expectSecureError(.invalidJSON) { _ = try hostReceiver.open(sealRawPlaintext(Data([0x01, 0xEF, 0xBB, 0xBF]) + Data("{}".utf8))) }
    #expect(hostReceiver.expectedRecvCounter == 1)
    #expect(try hostReceiver.openText(sealRawPlaintext(Data([0x01]) + Data("{}".utf8))) == "{}")
    #expect(hostReceiver.expectedRecvCounter == 2)

    let sender = try makeClientCodec(v)
    expectSecureError(.invalidJSON) { _ = try sender.sealJSONText("[1]") }
    expectSecureError(.invalidJSON) { _ = try sender.sealJSONText("{\"a\":1} trailing") }
    expectSecureError(.invalidJSON) { _ = try sender.sealJSON(.array([.int(1)])) }
    #expect(sender.nextSendCounter == 1)
  }

  @Test("Active inbound classification rejects text, plaintext, handshake and malformed frames")
  func activeInboundClassification() throws {
    let v = try loadSecureVectors()
    let frame = hexData(v.aead[0].frameHex)
    #expect(SecureSessionPrimitives.isAllowedActiveInbound(data: frame))

    let text = SecureSessionPrimitives.inspectActiveInbound(data: Data("{}".utf8), isTextFrame: true)
    #expect(!text.allowed && text.kind == .textFrame && text.closeCode == 1008)
    #expect(SecureSessionPrimitives.inspectActiveInboundText().kind == .textFrame)
    let plain = SecureSessionPrimitives.inspectActiveInbound(data: Data("  {\"t\":1}".utf8))
    #expect(!plain.allowed && plain.kind == .plaintextBinary && plain.closeCode == 1008)
    let compressed = SecureSessionPrimitives.inspectActiveInbound(data: Data([0x1F, 0x8B, 0x08, 0x00]))
    #expect(!compressed.allowed && compressed.kind == .compressedOrNonWSECBinary)

    for hex in [v.handshakeFrames.flight1Hex, v.handshakeFrames.flight2SampleHex, v.handshakeFrames.flight3SampleHex] {
      let inspection = SecureSessionPrimitives.inspectActiveInbound(data: hexData(hex))
      #expect(!inspection.allowed && inspection.kind == .handshakeFrame && inspection.closeCode == 1008)
    }
    var unknownType = [UInt8](frame)
    unknownType[5] = 0x7F
    #expect(SecureSessionPrimitives.inspectActiveInbound(data: Data(unknownType)).kind == .invalidRecordHeader)
    #expect(SecureSessionPrimitives.inspectActiveInbound(data: frame.dropLast()).kind == .invalidRecordHeader)
    var badDir = [UInt8](frame)
    badDir[6] = 0x03
    #expect(SecureSessionPrimitives.inspectActiveInbound(data: Data(badDir)).kind == .invalidRecordHeader)
  }

  @Test("Session lifetime, record counter exhaustion and close wipe state")
  func lifetimeCounterAndClose() throws {
    let v = try loadSecureVectors()
    let start = Date(timeIntervalSince1970: 1_000_000)
    let agedCodec = try SecureRecordCodec(
      role: .client, sessionId: v.transcript.sessionId, keys: derivedKeys(v),
      now: { start.addingTimeInterval(SecureSessionSpec.maxSessionAgeSeconds) }, startedAt: start
    )
    expectSecureError(.sessionExpired) { _ = try agedCodec.sealJSONText("{}") }
    #expect(agedCodec.nextSendCounter == 1)

    let lastCounter = try makeClientCodec(v, initialSendCounter: SecureSessionSpec.maxRecordsPerDirection)
    _ = try lastCounter.sealJSONText("{}")
    expectSecureError(.counterExhausted) { _ = try lastCounter.sealJSONText("{}") }
    expectSecureError(.counterExhausted) { _ = try makeClientCodec(v, initialSendCounter: 0) }
    expectSecureError(.counterExhausted) { _ = try makeClientCodec(v, initialSendCounter: SecureSessionSpec.maxRecordsPerDirection + 1) }

    let codec = try makeClientCodec(v)
    codec.close()
    codec.close()
    #expect(codec.closed)
    expectSecureError(.invalidState) { _ = try codec.open(Data()) }

    let abortHandshake = try ClientSecureHandshake(
      deviceId: v.handshakeInputs.deviceId,
      devicePublicKeySPKI: hexData(v.publicKeys.deviceSPKIDERHex),
      hostPublicKeySPKI: hexData(v.publicKeys.hostSPKIDERHex),
      hostIdentity: v.publicKeys.hostIdentity,
      signDevice: { _ in Data() }
    )
    _ = try abortHandshake.makeFlight1()
    abortHandshake.abort()
    #expect(abortHandshake.state == .failed)
  }
}
