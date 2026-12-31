import Foundation
import Testing
@testable import RemoteKit
@Suite("link failure diagnosis") struct LinkFailureDiagnosisTests {
  private let relay = URL(string: "wss://91bfa271f7be2172.dsh-market.com")!, lan = URL(string: "ws://192.168.31.220:19395")!
  @Test func gatewayResponseRemainsAnAddressFaultWithoutBlamingThePhoneOrPairing() {
    for status in [502, 503, 504, 520, 522, 524, 530] {
      let failure = LinkFailure.classify(URLError(.badServerResponse), httpStatus: status, origin: relay)
      #expect(failure.gatewayStatus == status)
      #expect(failure.kind.isAddressFault)
      #expect(failure.sentence.contains("HTTP \(status)"))
      #expect(!failure.sentence.contains(relay.absoluteString))
    }
    let interrupted = LinkFailure.classify(BridgeRequestFailure.disconnected(method: "hello"), httpStatus: 530, origin: relay)
    #expect(interrupted.gatewayStatus == 530)
    for status in [101, 401, 403, 404, 429, 525, 526] {
      #expect(LinkFailure.classify(URLError(.badServerResponse), httpStatus: status).gatewayStatus == nil)
    }
    #expect(LinkFailure(kind: .refused, detail: "HTTP 530").gatewayStatus == nil)
    #expect(LinkFailure.classify(URLError(.serverCertificateUntrusted), httpStatus: 530).gatewayStatus == nil)
  }

  @Test func tlsBucketsRefusalsAndDistinctLayerSentences() {
    let ref = LinkFailure.classify(URLError(.serverCertificateUntrusted), origin: relay), cut = LinkFailure.classify(URLError(.secureConnectionFailed), origin: relay)
    #expect((ref.kind, cut.kind, ref.kind.isAddressFault == cut.kind.isAddressFault, ref.cause, cut.cause, ref.sentence != cut.sentence) == (.tls, .tls, true, .certificateRefused, .handshakeInterrupted, true))
    for f in [ref, cut] { #expect(f.sentence.contains("secure connection") && f.sentence.contains("VPN") && !f.sentence.contains("another network")) }
    #expect((ref.summary.contains("tls/certificate-refused"), cut.summary.contains("tls/handshake-interrupted")) == (true, true))
    for code in [URLError.Code.serverCertificateUntrusted, .serverCertificateHasBadDate, .serverCertificateNotYetValid, .serverCertificateHasUnknownRoot] { #expect(LinkFailure.classify(URLError(code), origin: relay).cause == .certificateRefused) }
    for code in [URLError.Code.secureConnectionFailed, .clientCertificateRejected, .clientCertificateRequired] { #expect(LinkFailure.classify(URLError(code), origin: relay).cause == .handshakeInterrupted) }
    for err in [URLError(.appTransportSecurityRequiresSecureConnection), URLError(.cannotFindHost), URLError(.cannotConnectToHost)] { #expect(LinkFailure.classify(err, origin: relay).cause == nil) }
    #expect(LinkFailure.classify(URLError(.badServerResponse), httpStatus: 404, origin: lan).cause == nil)
    let unp = LinkFailure.classify(BridgeRequestFailure.refused(.init(code: ProtocolV1.Code.unpaired, message: "pair first")), origin: relay)
    let rep = LinkFailure.classify(BridgeRequestFailure.refused(.init(code: ProtocolV1.Code.tokenInvalid, message: "bad")), origin: relay)
    let inv = LinkFailure.classify(BridgeRequestFailure.refused(.init(code: ProtocolV1.Code.invalidArgs, message: "args")), origin: lan)
    #expect((unp.kind, rep.kind, unp.kind.isAddressFault, rep.kind.isAddressFault, unp.cause, rep.cause) == (.unauthorized, .unauthorized, false, false, .credentialUnpaired, .credentialRejected))
    #expect((unp.sentence.contains("isn't paired"), rep.sentence.contains("no longer accepts"), unp.sentence != rep.sentence, inv.kind, inv.cause, inv.sentence) == (true, true, true, .refused, nil, "The host refused the connection"))
    let aUnr = AccountAPIError.unreachable(detail: "whatever the platform said").errorDescription ?? ""
    let aTLS = AccountAPIError.tlsRejected(detail: "whatever the platform said").errorDescription ?? ""
    let sents = [aUnr, aTLS, unp.sentence, ref.sentence]
    #expect((Set(sents).count, aUnr.contains("account service"), aTLS.contains("account service"), !aUnr.contains("whatever the platform said"), !aTLS.contains("whatever the platform said")) == (4, true, true, true, true))
  }
}
