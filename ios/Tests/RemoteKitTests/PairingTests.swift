import CryptoKit
import Foundation
import Testing
@testable import RemoteKit
@Suite("Pairing primitives & credentials") struct PairingTests {
  @Test func base64URLSignerNonceAndBootstrapToken() throws {
    let bytes = Data((0..<64).map { UInt8($0) }), enc = Base64URL.encode(bytes)
    #expect((!enc.contains("="), !enc.contains("+"), !enc.contains("/"), Base64URL.decode(enc)) == (true, true, true, bytes))
    for bad in ["", "ab=", "a b", "!!!!"] { #expect(Base64URL.decode(bad) == nil) }
    let signer = SoftwareSigner(), msg = Data("a-16-byte-nonce".utf8), spki = try signer.publicKeySPKI(), sig = try signer.sign(msg)
    let pub = try P256.Signing.PublicKey(derRepresentation: spki), parsedSig = try P256.Signing.ECDSASignature(rawRepresentation: sig)
    #expect((sig.count, pub.isValidSignature(parsedSig, for: msg), try SoftwareSigner(rawRepresentation: signer.rawRepresentation).publicKeySPKI() == spki) == (64, true, true))
    let b64 = try #require(NonceEncoding.base64url.bytes(of: "AAAAAAAAAAAAAAAAAAAAAA")), utf = try #require(NonceEncoding.utf8.bytes(of: "AAAAAAAAAAAAAAAAAAAAAA"))
    #expect((b64.count, utf.count, b64 != utf) == (16, 22, true))
    let p1 = try #require(BootstrapToken.parse("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"))
    let p2 = try #require(BootstrapToken.parse(#"{"token":"abc123","expiresAt":1760000030000,"url":"ws://127.0.0.1:19395/ios/v1?token=abc123"}"#))
    let p3 = try #require(BootstrapToken.parse(#"{"token":"abc123","url":"wss://8957f5eb13560cdc.dsh-market.com/ios/v1?token=abc123"}"#))
    let p4 = try #require(BootstrapToken.parse(#"{"token":"abc123","url":"ws://192.168.31.220:19395/ios/v1?token=abc123","origin":"wss://8957f5eb13560cdc.dsh-market.com"}"#))
    let p5 = try #require(BootstrapToken.parse(#"{"token":"abc123","origin":"wss://8957f5eb13560cdc.dsh-market.com"}"#))
    let p6 = try #require(BootstrapToken.parse("wss://8957f5eb13560cdc.dsh-market.com/ios/v1?token=sekrit"))
    #expect((p1.token, p1.origin == nil, p2.token, p2.origin?.absoluteString, p3.origin?.absoluteString, p3.origin?.scheme) == ("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc", true, "abc123", "ws://127.0.0.1:19395", "wss://8957f5eb13560cdc.dsh-market.com", "wss"))
    #expect((p4.origin?.absoluteString, p4.relayOrigin?.absoluteString, p5.origin?.absoluteString, p5.relayOrigin == nil, p6.token, p6.origin?.absoluteString) == ("ws://192.168.31.220:19395", "wss://8957f5eb13560cdc.dsh-market.com", "wss://8957f5eb13560cdc.dsh-market.com", true, "sekrit", "wss://8957f5eb13560cdc.dsh-market.com"))
    for bad in ["https://example.com/", "", "   "] { #expect(BootstrapToken.parse(bad) == nil) }
    #expect(BridgeConfiguration(origin: URL(string: "wss://example.dsh-market.com")!).socketURL.absoluteString == "wss://example.dsh-market.com/ios/v1")
  }
  @MainActor @Test func credentialLifecycleAndHostRefusal() async {
    let v1 = InMemCredentials(token: "tok-1", deviceID: "dev_1"), s1 = makeTestStore(credentialVault: v1, readTransport: nil)
    #expect((s1.credential, s1.paired) == (.unknown, false))
    await s1.adoptStoredToken(); #expect((s1.credential, s1.deviceID, s1.paired) == (.present, "dev_1", false))
    await s1.adoptLink(.live(paired: false)); #expect((s1.credential, s1.paired) == (.present, false))
    let s1b = makeTestStore(credentialVault: v1, readTransport: nil); await s1b.adoptStoredToken()
    #expect((s1b.credential, s1b.paired) == (.present, false))
    await s1.unpair(); #expect((s1.credential, s1.paired, s1.deviceID, v1.token, v1.deviceID) == (.absent, false, nil, nil, nil))
    let sEmpty = makeTestStore(credentialVault: InMemCredentials(), readTransport: nil); await sEmpty.adoptStoredToken()
    #expect((sEmpty.credential, sEmpty.paired, sEmpty.deviceID) == (.absent, false, nil))
    let sRef = makeTestStore(credentialVault: InMemCredentials(token: "tok-1", deviceID: "dev_1"), readTransport: FnReadTransport { m, _ in throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unpaired, message: "\(m): unpaired")) })
    await sRef.adoptStoredToken(); await sRef.adoptLink(.live(paired: false)); await sRef.open(sessionID: "A")
    #expect((sRef.credential, sRef.paired) == (.absent, false))
  }
}
