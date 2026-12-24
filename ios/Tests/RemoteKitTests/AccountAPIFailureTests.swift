import Foundation
import Testing
@testable import RemoteKit
private struct FailingAccountTransport: AccountHTTPTransport {
  let error: any Error
  func send(_ request: URLRequest) async throws -> AccountHTTPResponse { throw error }
}
private struct NeverAskedHubTransport: TeamHubHTTPTransport {
  struct Asked: Error {}
  func send(_ request: URLRequest) async throws -> TeamHubHTTPResponse { throw Asked() }
}
@Suite("account API transport failures") struct AccountAPIFailureTests {
  private let origin = URL(string: "https://account.chatwithai.icu")!, hub = URL(string: "https://hub.chatwithai.icu")!
  private func failure(_ error: any Error) async -> AccountAPIError? {
    do { _ = try await AccountAPI(baseURL: origin, transport: FailingAccountTransport(error: error)).providers(); return nil }
    catch let e as AccountAPIError { return e }
    catch { Issue.record("unexpected \(error)"); return nil }
  }
  @Test func transportLayerClassification() async {
    let hostErr = URLError(.cannotFindHost), tlsErr = URLError(.serverCertificateUntrusted)
    if case .unreachable(let detail)? = await failure(hostErr) {
      let s = AccountAPIError.unreachable(detail: detail).errorDescription ?? ""
      #expect((detail, s.contains("account service"), s.contains("network"), !s.contains(hostErr.localizedDescription)) == (hostErr.localizedDescription, true, true, true))
    } else { Issue.record("expected unreachable") }
    if case .tlsRejected(let detail)? = await failure(tlsErr) {
      let s = AccountAPIError.tlsRejected(detail: detail).errorDescription ?? ""
      #expect((detail, s.contains("account service"), s.contains("VPN") || s.contains("proxy"), s != AccountAPIError.unreachable(detail: detail).errorDescription) == (tlsErr.localizedDescription, true, true, true))
    } else { Issue.record("expected tlsRejected") }
    if case .unreachable? = await failure(URLError(.notConnectedToInternet)) {} else { Issue.record("airplane mode must be unreachable") }
    struct Odd: Error {}
    #expect(AccountAPI.failure(of: Odd()).errorDescription == Odd().localizedDescription)
    let host = URL(string: "wss://91bfa271f7be2172.dsh-market.com")!
    let sents = [AccountAPIError.unreachable(detail: "-").errorDescription ?? "", AccountAPIError.tlsRejected(detail: "-").errorDescription ?? "", LinkFailure.classify(tlsErr, origin: host).sentence, LinkFailure.classify(BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unpaired, message: "pair first")), origin: host).sentence]
    #expect((Set(sents).count, sents[0].contains("account service"), sents[3].contains("host")) == (4, true, true))
  }
  @Test func teamChainPreservesAccountLayerErrors() async {
    let addrs = ServiceAddresses(accountService: origin, teamHub: hub)
    let e1 = URLError(.cannotFindHost)
    do { _ = try await TeamHubAccountSignIn(accountTransport: FailingAccountTransport(error: e1), hubTransport: NeverAskedHubTransport()).signIn(accountSessionToken: "session-token", addresses: addrs); Issue.record("must fail") }
    catch let f as TeamHubAccountSignInError {
      if case .unreachable(let svc, let detail) = f {
        let s = f.errorDescription ?? ""
        #expect((svc, detail, s.contains("could not be reached"), !s.contains("reply")) == (.accountService, e1.localizedDescription, true, true))
      } else { Issue.record("wrong \(f)") }
    } catch { Issue.record("unexpected \(error)") }
    let e2 = URLError(.serverCertificateUntrusted)
    do { _ = try await TeamHubAccountSignIn(accountTransport: FailingAccountTransport(error: e2), hubTransport: NeverAskedHubTransport()).signIn(accountSessionToken: "session-token", addresses: addrs); Issue.record("must fail") }
    catch let f as TeamHubAccountSignInError {
      if case .accountServiceTLSIntercepted(let detail) = f {
        let s = f.errorDescription ?? ""
        #expect((detail, s.contains("VPN") || s.contains("proxy"), s.contains("certificate"), s != TeamHubAccountSignInError.unreachable(.accountService, detail: detail).errorDescription) == (e2.localizedDescription, true, true, true))
      } else { Issue.record("wrong \(f)") }
    } catch { Issue.record("unexpected \(error)") }
  }
}
