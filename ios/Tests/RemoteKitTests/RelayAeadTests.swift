import CryptoKit
import Foundation
import Testing
@testable import RemoteKit

private func hexToData(_ hex: String) -> Data {
  var out = Data()
  var index = hex.startIndex
  while index < hex.endIndex {
    let next = hex.index(index, offsetBy: 2)
    out.append(UInt8(hex[index..<next], radix: 16)!)
    index = next
  }
  return out
}

private func privateScalarData(_ hex: String) -> Data {
  let raw = hexToData(hex)
  guard raw.count < 32 else { return raw }
  return Data(repeating: 0, count: 32 - raw.count) + raw
}

private func parseJSON(_ text: String) throws -> JSONValue {
  try JSONDecoder().decode(JSONValue.self, from: Data(text.utf8))
}

private func outerSealed(_ d: String) throws -> String {
  try Envelope.encode(.object(["t": .string("aead"), "d": .string(d)]))
}

private func sealS2CFrame(
  counter: UInt64, plaintext: String, keyHex: String, transcriptHex: String, version: UInt8 = 1
) throws -> String {
  let key = SymmetricKey(data: hexToData(keyHex))
  var nonceBytes = Data([0, 0, 0, 0])
  nonceBytes.append(withUnsafeBytes(of: counter.bigEndian) { Data($0) })
  let nonce = try AES.GCM.Nonce(data: nonceBytes)
  var aad = Data("dsh-remote-bridge/aead/v1".utf8)
  aad.append(hexToData(transcriptHex))
  aad.append(2)
  aad.append(withUnsafeBytes(of: counter.bigEndian) { Data($0) })
  let sealed = try AES.GCM.seal(Data(plaintext.utf8), using: key, nonce: nonce, authenticating: aad)
  var bytes = Data([version])
  bytes.append(withUnsafeBytes(of: counter.bigEndian) { Data($0) })
  bytes.append(sealed.ciphertext)
  bytes.append(sealed.tag)
  return try outerSealed(Base64URL.encode(bytes))
}

@Suite("Bridge AEAD vectors and session")
struct RelayAeadTests {
  private func scenarios() throws -> [JSONValue] {
    let root = try parseJSON(AeadGoldenVectors.json)
    return try #require(root["scenarios"]?.arrayValue)
  }

  @Test("golden vectors: routing id, ECDH, transcript, HKDF keys and confirm tags")
  func goldenKeyDerivation() throws {
    let list = try scenarios()
    #expect(list.count == 2)
    #expect(BridgeAeadSession.sha256Hex("abc") == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    for scenario in list {
      let secret = try #require(scenario["secret"]?.stringValue)
      let rid = try #require(scenario["rid"]?.stringValue)
      #expect(BridgeAeadSession.routingId(secret: secret) == rid)
      #expect(rid.count == 22)

      let privRaw = privateScalarData(try #require(scenario["initiatorPrivateKeyHex"]?.stringValue))
      let respRaw = privateScalarData(try #require(scenario["responderPrivateKeyHex"]?.stringValue))
      let priv = try P256.KeyAgreement.PrivateKey(rawRepresentation: privRaw)
      let resp = try P256.KeyAgreement.PrivateKey(rawRepresentation: respRaw)
      let pubI = priv.publicKey.x963Representation
      let pubR = resp.publicKey.x963Representation
      #expect(pubI.count == 65 && pubI.first == 4)
      #expect(Base64URL.encode(pubI) == scenario["initiatorPublicKeyB64"]?.stringValue)
      #expect(Base64URL.encode(pubR) == scenario["responderPublicKeyB64"]?.stringValue)

      let shared = try BridgeAeadSession.sharedSecret(privateKey: priv, peerPublicKeyX963: pubR)
      #expect(shared.count == 32)
      #expect(BridgeAeadSession.hexString(shared) == scenario["sharedSecretHex"]?.stringValue)

      let nonceI = hexToData(try #require(scenario["initiatorNonceHex"]?.stringValue))
      let nonceR = hexToData(try #require(scenario["responderNonceHex"]?.stringValue))
      let keys = BridgeAeadSession.deriveKeys(
        sharedSecret: shared, secret: secret, initiatorPublicKey: pubI,
        responderPublicKey: pubR, initiatorNonce: nonceI, responderNonce: nonceR)
      #expect(BridgeAeadSession.hexString(keys.transcript) == scenario["transcriptHex"]?.stringValue)
      #expect(BridgeAeadSession.hexString(BridgeAeadSession.sha256(Data(secret.utf8))) == scenario["saltHex"]?.stringValue)
      #expect(BridgeAeadSession.hexString(keys.c2sKey) == scenario["c2sKeyHex"]?.stringValue)
      #expect(BridgeAeadSession.hexString(keys.s2cKey) == scenario["s2cKeyHex"]?.stringValue)
      #expect(Base64URL.encode(keys.confirmInitiator) == scenario["confirmInitiatorB64"]?.stringValue)
      #expect(Base64URL.encode(keys.confirmResponder) == scenario["confirmResponderB64"]?.stringValue)
    }
  }

  @Test("golden vectors: full initiator session handshake, sealInner and open s2c")
  func goldenSessionFlow() throws {
    for scenario in try scenarios() {
      let secret = try #require(scenario["secret"]?.stringValue)
      let priv = try P256.KeyAgreement.PrivateKey(
        rawRepresentation: privateScalarData(try #require(scenario["initiatorPrivateKeyHex"]?.stringValue)))
      let nonceI = hexToData(try #require(scenario["initiatorNonceHex"]?.stringValue))
      let session = BridgeAeadSession(secret: secret, privateKey: priv, nonce: nonceI)
      #expect(!session.ready)
      let hi = try session.start()
      let hiJSON = try parseJSON(hi)
      #expect(hiJSON["t"]?.stringValue == "aead.hi")
      #expect(hiJSON["v"]?.intValue == 1)
      #expect(hiJSON["rid"]?.stringValue == scenario["rid"]?.stringValue)
      #expect(hiJSON["epk"]?.stringValue == scenario["initiatorPublicKeyB64"]?.stringValue)
      #expect(hiJSON["n"]?.stringValue == Base64URL.encode(nonceI))

      let frames = try #require(scenario["frames"]?.objectValue)
      let acceptText = try #require(frames["accept"]?.stringValue)
      let confirmVectorJSON = try parseJSON(try #require(frames["confirm"]?.stringValue))

      let outcome = try session.handleWireText(acceptText)
      #expect(outcome.becameReady)
      #expect(session.ready)
      #expect(outcome.innerTexts.isEmpty)
      #expect(outcome.outboundControl.count == 1)
      let confirmJSON = try parseJSON(try #require(outcome.outboundControl.first))
      #expect(confirmJSON["t"]?.stringValue == "aead.confirm")
      #expect(confirmJSON["ci"]?.stringValue == scenario["confirmInitiatorB64"]?.stringValue)
      #expect(confirmJSON["ci"]?.stringValue == confirmVectorJSON["ci"]?.stringValue)

      let c2sSealed = try #require(scenario["c2sSealed"]?.arrayValue)
      for item in c2sSealed {
        let plain = try #require(item["plaintext"]?.stringValue)
        let expectedD = try #require(item["d"]?.stringValue)
        let wire = try session.sealInner(plain)
        #expect(BridgeAeadSession.wireBytes(plainBytes: plain.utf8.count, bonded: false) == wire.utf8.count)
        let wireJSON = try parseJSON(wire)
        #expect(wireJSON["t"]?.stringValue == "aead")
        #expect(wireJSON["d"]?.stringValue == expectedD)
        let rawBytes = try #require(Base64URL.decode(expectedD))
        #expect(rawBytes.count == 9 + plain.utf8.count + 16)
      }

      let s2cSealed = try #require(scenario["s2cSealed"]?.arrayValue)
      for item in s2cSealed {
        let plain = try #require(item["plaintext"]?.stringValue)
        let d = try #require(item["d"]?.stringValue)
        let opened = try session.handleWireText(outerSealed(d))
        #expect(!opened.becameReady)
        #expect(opened.outboundControl.isEmpty)
        #expect(opened.innerTexts == [plain])
        let decoded = try Envelope.decode(try #require(opened.innerTexts.first))
        if case .response = decoded {} else { Issue.record("expected inner res frame") }
      }
    }
  }

  @Test("replay is ignored without closing and next s2c counter still opens")
  func replayIgnoredAndWindowAdvances() throws {
    let scenario = try #require(try scenarios().first)
    let session = try makeReadySession(scenario)
    let s2c = try #require(scenario["s2cSealed"]?.arrayValue)
    #expect(s2c.count >= 2)
    let d0 = try #require(s2c[0]["d"]?.stringValue)
    let p0 = try #require(s2c[0]["plaintext"]?.stringValue)
    let d1 = try #require(s2c[1]["d"]?.stringValue)
    let p1 = try #require(s2c[1]["plaintext"]?.stringValue)

    let first = try session.handleWireText(outerSealed(d0))
    #expect(first.innerTexts == [p0])
    let replay = try session.handleWireText(outerSealed(d0))
    #expect(replay.innerTexts.isEmpty)
    #expect(replay.outboundControl.isEmpty)
    #expect(session.ready)
    let second = try session.handleWireText(outerSealed(d1))
    #expect(second.innerTexts == [p1])
    #expect(session.ready)
  }

  @Test("stale frame outside 1024 window is ignored and session stays ready")
  func staleIgnored() throws {
    let scenario = try #require(try scenarios().first)
    let session = try makeReadySession(scenario)
    let s2cKeyHex = try #require(scenario["s2cKeyHex"]?.stringValue)
    let transcriptHex = try #require(scenario["transcriptHex"]?.stringValue)
    let future = try sealS2CFrame(counter: 5000, plaintext: #"{"t":"pong","ts":1}"#, keyHex: s2cKeyHex, transcriptHex: transcriptHex)
    #expect(try session.handleWireText(future).innerTexts == [#"{"t":"pong","ts":1}"#])
    let stale = try sealS2CFrame(counter: 0, plaintext: #"{"t":"pong","ts":2}"#, keyHex: s2cKeyHex, transcriptHex: transcriptHex)
    #expect(try session.handleWireText(stale).innerTexts.isEmpty)
    #expect(session.ready)
    let nextCounter = try sealS2CFrame(counter: 5001, plaintext: #"{"t":"pong","ts":3}"#, keyHex: s2cKeyHex, transcriptHex: transcriptHex)
    #expect(try session.handleWireText(nextCounter).innerTexts.count == 1)
  }

  @Test("s2c tag tamper, c2s negatives and bad version all throw fatal errors")
  func integrityAndVersionFailures() throws {
    for scenario in try scenarios() {
      let s2cKeyHex = try #require(scenario["s2cKeyHex"]?.stringValue)
      let transcriptHex = try #require(scenario["transcriptHex"]?.stringValue)

      let s2cSession = try makeReadySession(scenario)
      let tamperedWire = try sealS2CFrame(counter: 0, plaintext: #"{"t":"pong","ts":7}"#, keyHex: s2cKeyHex, transcriptHex: transcriptHex)
      let tamperedJSON = try parseJSON(tamperedWire)
      let dString = try #require(tamperedJSON["d"]?.stringValue)
      var raw = try #require(Base64URL.decode(dString))
      raw[raw.count - 1] ^= 0x01
      let tamperedD = Base64URL.encode(raw)
      do {
        _ = try s2cSession.handleWireText(outerSealed(tamperedD))
        Issue.record("expected s2c tag tamper to throw")
      } catch let error as BridgeAeadError {
        #expect(error == .frameIntegrity("AEAD frame integrity check failed"))
        #expect(error.errorDescription?.contains("AEAD frame integrity") == true)
      }
      #expect(!s2cSession.ready)

      let negative = try #require(scenario["negative"]?.objectValue)
      for key in ["tamperedD", "wrongKeyD"] {
        let fresh = try makeReadySession(scenario)
        let d = try #require(negative[key]?.stringValue)
        #expect(throws: (any Error).self) { _ = try fresh.handleWireText(outerSealed(d)) }
        #expect(!fresh.ready)
      }

      for badVersion in [try #require(negative["badVersionD"]?.stringValue), try sealS2CFrame(counter: 0, plaintext: #"{"t":"pong","ts":9}"#, keyHex: s2cKeyHex, transcriptHex: transcriptHex, version: 2)] {
        let fresh = try makeReadySession(scenario)
        do {
          _ = try fresh.handleWireText(outerSealed(badVersion))
          Issue.record("expected bad version to throw")
        } catch let error as BridgeAeadError {
          guard case .frameInvalid(let detail) = error else { Issue.record("expected frameInvalid, got \(error)"); continue }
          #expect(detail.contains("version/length invalid"))
          #expect(detail.contains("AEAD frame"))
        }
      }

      let shortFrame = try outerSealed(Base64URL.encode(Data(repeating: 1, count: 24)))
      let shortSession = try makeReadySession(scenario)
      #expect(throws: BridgeAeadError.self) { _ = try shortSession.handleWireText(shortFrame) }
    }
  }

  @Test("unsealed plaintext after ready and refused and confirm mismatch fail closed")
  func protocolViolationsAndRefusal() throws {
    let scenario = try #require(try scenarios().first)
    for plain in [#"{"t":"res","id":1,"ok":true,"r":{}}"#, #"{"t":"ping","ts":12}"#] {
      let session = try makeReadySession(scenario)
      do {
        _ = try session.handleWireText(plain)
        Issue.record("expected unsealed frame to throw")
      } catch let error as BridgeAeadError {
        #expect(error == .unsealedFrame)
        #expect(error.errorDescription == "unsealed frame on AEAD session")
      }
    }

    for code in ["aead-required", "handshake-failed"] {
      let session = BridgeAeadSession(secret: "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc")
      _ = try session.start()
      do {
        _ = try session.handleWireText(#"{"t":"aead.refused","code":"\#(code)"}"#)
        Issue.record("expected refused to throw")
      } catch let error as BridgeAeadError {
        #expect(error == .refused(code: code))
        #expect(error.errorDescription == "AEAD handshake refused: \(code)")
        #expect(error.requestFailure.bridgeFailure?.requiresRepairing == false)
      }
    }

    let mismatch = BridgeAeadSession(secret: try #require(scenario["secret"]?.stringValue))
    _ = try mismatch.start()
    let frames = try #require(scenario["frames"]?.objectValue)
    let acceptText = try #require(frames["accept"]?.stringValue)
    let accept = try parseJSON(acceptText)
    let crString = try #require(accept["cr"]?.stringValue)
    var badCR = try #require(Base64URL.decode(crString))
    badCR[0] ^= 0xFF
    let badAccept = try Envelope.encode(.object([
      "t": .string("aead.accept"), "v": .int(1),
      "epk": accept["epk"] ?? .null, "n": accept["n"] ?? .null,
      "cr": .string(Base64URL.encode(badCR)),
    ]))
    do {
      _ = try mismatch.handleWireText(badAccept)
      Issue.record("expected confirm tag mismatch")
    } catch let error as BridgeAeadError {
      #expect(error == .handshakeFailed("confirm tag mismatch"))
      #expect(error.errorDescription == "AEAD handshake failed: confirm tag mismatch")
    }
    #expect(!mismatch.ready)
  }

  @Test("handshake state guards reject double start and sealed before ready")
  func handshakeStateGuards() throws {
    let scenario = try #require(try scenarios().first)
    let secret = try #require(scenario["secret"]?.stringValue)
    let session = BridgeAeadSession(secret: secret)
    #expect(throws: BridgeAeadError.self) { _ = try session.sealInner(#"{"t":"ping","ts":1}"#) }
    _ = try session.start()
    #expect(throws: BridgeAeadError.self) { _ = try session.start() }
    let s2c = try #require(scenario["s2cSealed"]?.arrayValue)
    let earlySealed = try outerSealed(try #require(s2c[0]["d"]?.stringValue))
    #expect(throws: BridgeAeadError.self) { _ = try session.handleWireText(earlySealed) }

    let emptySecret = BridgeAeadSession(secret: "   ")
    do {
      _ = try emptySecret.start()
      Issue.record("expected pairing required")
    } catch let error as BridgeAeadError {
      #expect(error == .pairingRequired)
      #expect(error.errorDescription?.contains("pairing required") == true)
    }
  }

  @Test("replay window bitmap semantics")
  func replayWindowUnit() {
    var window = AeadReplayWindow()
    #expect(window.status(0) == .fresh)
    window.accept(2)
    #expect(window.status(0) == .fresh)
    #expect(window.status(1) == .fresh)
    #expect(window.status(2) == .replay)
    window.accept(0)
    #expect(window.status(0) == .replay)
    #expect(window.status(1) == .fresh)
    #expect(window.status(1025) == .fresh)
    window.accept(2000)
    #expect(window.status(3) == .stale)
    window.accept(1025)
    #expect(window.status(1) == .stale || window.status(1) == .replay)
  }

  private func makeReadySession(_ scenario: JSONValue) throws -> BridgeAeadSession {
    let priv = try P256.KeyAgreement.PrivateKey(
      rawRepresentation: privateScalarData(try #require(scenario["initiatorPrivateKeyHex"]?.stringValue)))
    let nonceI = hexToData(try #require(scenario["initiatorNonceHex"]?.stringValue))
    let session = BridgeAeadSession(
      secret: try #require(scenario["secret"]?.stringValue), privateKey: priv, nonce: nonceI)
    _ = try session.start()
    let accept = try #require(scenario["frames"]?.objectValue?["accept"]?.stringValue)
    let outcome = try session.handleWireText(accept)
    #expect(session.ready && outcome.becameReady)
    return session
  }
}

@Suite("BridgeClient AEAD policy and link failure detail")
struct BridgeAeadPolicyTests {
  private let publicOrigin = URL(string: "wss://1bb8b6dd3624a967.dsh-market.com")!

  @Test("local and LAN host classification matches contract section 1")
  func localHostClassification() {
    for host in ["localhost", "0.0.0.0", "127.0.0.1", "127.88.99.100", "::1", "[::1]", "MacBook.local", "10.1.2.3", "192.168.31.220", "172.16.0.1", "172.31.255.254", "169.254.10.9", "fc00::1", "fdab::1234", "[fd00::2]", "fe80::1", "fe90::1", "feaf::1", "febf::1"] {
      #expect(BridgeClient.isLocalOrLanHost(host), "expected local: \(host)")
    }
    for host in ["172.15.0.1", "172.32.0.1", "8.8.8.8", "11.0.0.1", "1bb8b6dd3624a967.dsh-market.com", "foo-bar.trycloudflare.com", "example.com", "fec0::1", "fe70::1", "2001:db8::1"] {
      #expect(!BridgeClient.isLocalOrLanHost(host), "expected public: \(host)")
    }
    #expect(!BridgeClient.isPublicAEADOrigin(URL(string: "ws://192.168.1.10:8080")!))
    #expect(BridgeClient.isPublicAEADOrigin(publicOrigin))
  }

  @Test("public dial URLRequest is clean /ios/v1 with no query fragment or Authorization")
  func publicDialRequestShape() throws {
    for raw in [
      "wss://1bb8b6dd3624a967.dsh-market.com",
      "wss://1bb8b6dd3624a967.dsh-market.com/ios/v1?token=leak-me#token=also-leak",
      "wss://1bb8b6dd3624a967.dsh-market.com/some/other/path?foo=bar#frag",
    ] {
      let origin = try #require(URL(string: raw))
      let request = try BridgeClient.makeDialRequest(origin: origin, token: "device-secret", useAead: true, dialTimeout: .seconds(8))
      let url = try #require(request.url)
      let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
      #expect(url.path == "/ios/v1")
      #expect(components?.path == "/ios/v1")
      #expect(components?.query == nil && url.query == nil)
      #expect(components?.fragment == nil && url.fragment == nil)
      #expect(request.value(forHTTPHeaderField: "Authorization") == nil)
      #expect(url.absoluteString == "wss://1bb8b6dd3624a967.dsh-market.com/ios/v1")
    }

    let lanOrigin = try #require(URL(string: "ws://192.168.1.10:19395"))
    #expect(!BridgeClient.isPublicAEADOrigin(lanOrigin))
    let lanRequest = try BridgeClient.makeDialRequest(origin: lanOrigin, token: "device-secret", useAead: false, dialTimeout: .seconds(8))
    #expect(lanRequest.url?.absoluteString == "ws://192.168.1.10:19395/ios/v1")
    #expect(lanRequest.value(forHTTPHeaderField: "Authorization") == "Bearer device-secret")
    for host in ["ws://127.0.0.1:19395", "ws://localhost:19395"] {
      let origin = try #require(URL(string: host))
      #expect(!BridgeClient.isPublicAEADOrigin(origin))
    }

    do {
      _ = try BridgeClient.makeDialRequest(origin: URL(string: "ws://1bb8b6dd3624a967.dsh-market.com")!, token: nil, useAead: true, dialTimeout: .seconds(8))
      Issue.record("expected cleartext public ws to be rejected")
    } catch {
      #expect(error.localizedDescription.contains("cleartext ws is only allowed for loopback, LAN or .local hosts"))
    }
  }

  @Test("AEAD secret priority bootstrap then sha256Hex(deviceToken) then pairingRequired")
  func secretSelection() throws {
    let bootstrap = "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"
    #expect(try BridgeClient.aeadSecret(pairingBootstrapToken: "  \(bootstrap)\n", deviceToken: "device-tok") == bootstrap)
    #expect(try BridgeClient.aeadSecret(pairingBootstrapToken: bootstrap, deviceToken: nil) == bootstrap)
    let hashed = try BridgeClient.aeadSecret(pairingBootstrapToken: nil, deviceToken: "device-tok")
    #expect(hashed.count == 64)
    #expect(hashed.allSatisfy { $0.isHexDigit && !$0.isUppercase })
    #expect(hashed == BridgeAeadSession.sha256Hex("device-tok"))
    #expect(try BridgeClient.aeadSecret(pairingBootstrapToken: "   ", deviceToken: "device-tok") == hashed)
    let pairs: [(String?, String?)] = [(nil, nil), ("  ", ""), ("", "   ")]
    for (boot, dev) in pairs {
      do {
        _ = try BridgeClient.aeadSecret(pairingBootstrapToken: boot, deviceToken: dev)
        Issue.record("expected pairingRequired")
      } catch let error as BridgeAeadError {
        #expect(error == .pairingRequired)
        #expect(error.errorDescription?.contains("pairing required") == true)
      }
    }
  }

  @Test("LinkFailure surfaces AEAD codes without address switch, unpair or cut-off text")
  func linkFailureAeadClassification() {
    for code in ["aead-required", "handshake-failed"] {
      for error in [
        BridgeAeadError.refused(code: code) as any Error,
        BridgeAeadError.refused(code: code).requestFailure as any Error,
      ] {
        let failure = LinkFailure.classify(error, origin: publicOrigin)
        #expect(failure.kind == .refused)
        #expect(!failure.kind.isAddressFault)
        #expect(failure.kind != .unauthorized)
        #expect(failure.cause == nil)
        #expect(failure.detail.contains(code))
        #expect(failure.summary.contains(code))
        #expect(!failure.detail.contains("was cut off by a dropped connection"))
      }
      let viaSocket = LinkFailure.classify(
        BridgeRequestFailure.disconnected(method: "hello"), origin: publicOrigin,
        socketError: BridgeAeadError.refused(code: code))
      #expect(viaSocket.kind == .refused)
      #expect(viaSocket.detail.contains(code))
      #expect(!viaSocket.detail.contains("hello was cut off"))
      #expect(!viaSocket.summary.contains("hello was cut off"))
    }

    let mismatch = LinkFailure.classify(BridgeAeadError.handshakeFailed("confirm tag mismatch"), origin: publicOrigin)
    #expect(mismatch.kind == .refused && !mismatch.kind.isAddressFault)
    #expect(mismatch.detail.contains("confirm tag mismatch") && mismatch.cause == nil)

    let integrity = LinkFailure.classify(BridgeAeadError.frameIntegrity("AEAD frame integrity check failed"), origin: publicOrigin)
    #expect(integrity.kind == .refused && integrity.detail.contains("AEAD frame integrity"))

    let pairing = LinkFailure.classify(BridgeAeadError.pairingRequired, origin: publicOrigin)
    #expect(pairing.kind == .refused && !pairing.kind.isAddressFault && pairing.cause == nil)
    #expect(pairing.detail.contains("pairing required"))

    let forbidden = LinkFailure.classify(BridgeRequestFailure.disconnected(method: "hello"), httpStatus: 403, origin: publicOrigin)
    #expect(forbidden.detail.contains("HTTP 403") && forbidden.httpStatus == 403)
    #expect(!forbidden.detail.contains("was cut off"))
    let badGateway = LinkFailure.classify(BridgeRequestFailure.disconnected(method: "hello"), httpStatus: 502, origin: publicOrigin)
    #expect(badGateway.detail.contains("502") && badGateway.kind.isAddressFault)
    let urlStatus = LinkFailure.classify(URLError(.badServerResponse), httpStatus: 403, origin: publicOrigin)
    #expect(urlStatus.detail.contains("HTTP 403"))
  }

  @Test("public origin without secret emits pairing-required linkFailure before dialling network")
  func publicMissingSecretLinkFailureSignal() async throws {
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: publicOrigin),
      log: EventLog(),
      policy: ReconnectPolicy(baseDelay: .milliseconds(50), maximumDelay: .milliseconds(50), jitterFraction: 0, maximumAttempts: 2))
    let signals = await client.signals()
    await client.start()
    defer { Task { await client.stop() } }
    let collector = Task<[BridgeSignal], Never> {
      var seen: [BridgeSignal] = []
      for await signal in signals {
        seen.append(signal)
        if seen.contains(where: { if case .link(.retrying) = $0 { return true }; return false }) { break }
      }
      return seen
    }
    let seen = await collector.value
    let failures = seen.compactMap { signal -> LinkFailure? in
      if case .linkFailure(let f) = signal { return f }
      return nil
    }
    let first = try #require(failures.first)
    #expect(first.kind == .refused && !first.kind.isAddressFault)
    #expect(first.detail.contains("pairing required"))
    #expect(!first.summary.contains("was cut off"))
    let retryReasons = seen.compactMap { signal -> String? in
      if case .link(.retrying(_, _, let reason)) = signal { return reason }
      return nil
    }
    #expect(retryReasons.contains { $0.contains("pairing required") })
    await client.stop()
  }
}
