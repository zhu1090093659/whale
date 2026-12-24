import Foundation
@testable import RemoteKit
func accOK(_ body: Data) -> AccountHTTPResponse { AccountHTTPResponse(status: 200, body: body) }
func accResp(_ status: Int, _ json: String = "") -> AccountHTTPResponse { AccountHTTPResponse(status: status, body: Data(json.utf8)) }
final class ScriptedTransport: AccountHTTPTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var pending: [AccountHTTPResponse]
  private var sent: [URLRequest] = []
  private let unreachable: Bool
  init(_ answers: AccountHTTPResponse...) { self.pending = answers; self.unreachable = false }
  static func unreachable() -> ScriptedTransport { ScriptedTransport(pending: [], unreachable: true) }
  private init(pending: [AccountHTTPResponse], unreachable: Bool) { self.pending = pending; self.unreachable = unreachable }
  func send(_ request: URLRequest) async throws -> AccountHTTPResponse {
    let answer: AccountHTTPResponse? = lock.withLock { sent.append(request); return pending.isEmpty ? nil : pending.removeFirst() }
    if unreachable { throw URLError(.notConnectedToInternet) }
    guard let answer else { throw ScriptedTransportError.noAnswerScripted }
    return answer
  }
  var requests: [URLRequest] { lock.withLock { sent } }
  var lastRequest: URLRequest? { lock.withLock { sent.last } }
}
enum ScriptedTransportError: Error { case noAnswerScripted }
final class MemoryAccountVault: AccountVault, @unchecked Sendable {
  private let lock = NSLock()
  private var session: AccountSession?; private var clears = 0
  init(_ session: AccountSession? = nil) { self.session = session }
  var stored: AccountSession? { lock.withLock { session } }
  var clearCount: Int { lock.withLock { clears } }
  func load() throws -> AccountSession? { lock.withLock { session } }
  func save(_ session: AccountSession) throws { lock.withLock { self.session = session } }
  func clear() throws { lock.withLock { session = nil; clears += 1 } }
}
enum AccountFixture {
  static let userID = "11111111-1111-4111-8111-111111111111"
  static let sessionToken = "fixture-session-token"
  static let expiresAt = Date(timeIntervalSince1970: 1_767_225_600)
  static let createdAt = Date(timeIntervalSince1970: 1_766_000_000)
  static let user = AccountUser(id: userID, email: "someone@privaterelay.appleid.com", emailIsPrivate: true, displayName: "Someone", createdAt: createdAt)
  static let session = AccountSession(token: sessionToken, expiresAt: expiresAt, user: user)
  private static let userJSON = #"{"id":"\#(userID)","email":"someone@privaterelay.appleid.com","emailIsPrivate":true,"displayName":"Someone","createdAt":1766000000}"#
  static var bootstrapJSON: Data { Data(#"{"sessionToken":"\#(sessionToken)","expiresAt":1767225600,"user":\#(userJSON),"entitlement":{"tier":"plus","source":"appstore","trialEndsAt":1766611200,"expiresAt":1767225600},"pairingVault":{"updatedAt":1766000123}}"#.utf8) }
  static var profileJSON: Data { Data(#"{"user":\#(userJSON),"entitlement":{"tier":"pro","source":"appstore","expiresAt":1767225600},"pairingVault":{"updatedAt":1766000123}}"#.utf8) }
  static func profileJSON(identities: String) -> Data { Data(#"{"user":\#(userJSON),"entitlement":{"tier":"pro","source":"appstore","expiresAt":1767225600},"pairingVault":{"updatedAt":1766000123},"identities":\#(identities)}"#.utf8) }
  static var profileWithIdentitiesJSON: Data { profileJSON(identities: #"[{"provider":"github","createdAt":1766003600,"subject":"4242"},{"provider":"apple","createdAt":1766000000,"subject":"001234.abcdef.0"}]"#) }
  static var emptyIdentitiesProfileJSON: Data { profileJSON(identities: "[]") }
  static var bootstrapWithIdentitiesJSON: Data { Data(#"{"sessionToken":"\#(sessionToken)","expiresAt":1767225600,"user":\#(userJSON),"entitlement":{"tier":"plus","source":"appstore"},"pairingVault":{"updatedAt":1766000123},"identities":[{"provider":"apple","createdAt":1766000000}]}"#.utf8) }
  static var identityTaken: AccountHTTPResponse { accResp(409, #"{"error":"identity_taken"}"#) }
  static var providerAlreadyLinked: AccountHTTPResponse { accResp(409, #"{"error":"provider_already_linked"}"#) }
  static var lastIdentity: AccountHTTPResponse { accResp(409, #"{"error":"last_identity"}"#) }
  static var notFound: AccountHTTPResponse { accResp(404, #"{"error":"not_found"}"#) }
  static var vaultJSON: Data { Data(#"{"ciphertext":"ZmFrZS1jaXBoZXJ0ZXh0","nonce":"ZmFrZS1ub25jZQ","keyId":"00010203","updatedAt":1766000123}"#.utf8) }
  static var unauthorized: AccountHTTPResponse { accResp(401, #"{"error":"unauthorized"}"#) }
  static var suspended: AccountHTTPResponse { accResp(403, #"{"error":"suspended"}"#) }
  static var signedOut: AccountHTTPResponse { AccountHTTPResponse(status: 204) }
}
