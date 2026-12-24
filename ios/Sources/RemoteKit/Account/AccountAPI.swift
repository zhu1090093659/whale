import CryptoKit
import Foundation

public struct AccountAPI: Sendable {
  public static let defaultBaseURL = ServiceEndpoints.accountServiceDefault
  public static var privacyPolicyURL: URL { URL(string: "/legal/privacy", relativeTo: defaultBaseURL)! }
  public static var termsOfServiceURL: URL { URL(string: "/legal/terms", relativeTo: defaultBaseURL)! }
  public static let standardEULAURL = URL(string: "https://www.apple.com/legal/internet-services/itunes/dev/stdeula/")!
  public let baseURL: URL
  private let token: String?
  let transport: any AccountHTTPTransport
  public init(baseURL: URL = AccountAPI.defaultBaseURL, transport: any AccountHTTPTransport = URLSessionAccountTransport()) {
    self.baseURL = baseURL; self.token = nil; self.transport = transport
  }
  private init(baseURL: URL, token: String?, transport: any AccountHTTPTransport) {
    self.baseURL = baseURL; self.token = token; self.transport = transport
  }
  public func session(_ token: String) -> AccountAPI { AccountAPI(baseURL: baseURL, token: token, transport: transport) }

  // MARK: - Routes (§3)
  public func providers() async throws -> AuthProviders { try await fetch("GET", "/v1/auth/providers", authenticated: false) }
  public func healthz() async throws -> Int { try await send("GET", "/healthz", authenticated: false).status }
  public func signInWithApple(identityToken: String, nonce: String) async throws -> AccountBootstrap {
    try await fetch("POST", "/v1/auth/apple", body: ["identityToken": identityToken, "nonce": nonce], authenticated: false)
  }
  public func signInWithGitHub(code: String, redirectURI: String) async throws -> AccountBootstrap {
    let response = try await send("POST", "/v1/auth/github", body: try Self.encode(["code": code, "redirectUri": redirectURI]), authenticated: false)
    switch response.status {
    case 200: return try Self.decode(AccountBootstrap.self, from: response.body)
    case 401: throw AccountAPIError.githubRejected
    case 403: throw AccountAPIError.suspended
    case 503: throw AccountAPIError.notConfigured
    default: throw AccountAPIError.http(status: response.status, message: Self.errorText(response.body))
    }
  }
  @discardableResult
  public func link(provider: AccountIdentity.Provider, code: String, redirectURI: String) async throws -> AccountProfile? {
    guard provider == .github else { throw AccountAPIError.malformed("POST /v1/auth/link (github takes a code, apple a token)") }
    return try identityAnswer(try await send("POST", "/v1/auth/link", body: try Self.encode(["provider": provider.rawValue, "code": code, "redirectUri": redirectURI])))
  }
  @discardableResult
  public func linkApple(identityToken: String, nonce: String) async throws -> AccountProfile? {
    let payload = ["provider": AccountIdentity.Provider.apple.rawValue, "identityToken": identityToken, "nonce": nonce]
    return try identityAnswer(try await send("POST", "/v1/auth/link", body: try Self.encode(payload)))
  }
  @discardableResult
  public func unlink(provider: AccountIdentity.Provider) async throws -> AccountProfile? {
    try identityAnswer(try await send("DELETE", "/v1/auth/link/\(provider.rawValue)"))
  }
  public func assertion() async throws -> AccountAssertion { try await fetch("POST", "/v1/auth/assertion") }
  public func me() async throws -> AccountProfile { try await fetch("GET", "/v1/me") }
  public func syncAppStoreTransaction(signedTransactionInfo: String) async throws -> Entitlement {
    let body: EntitlementEnvelope = try await fetch(
      "POST", "/v1/billing/appstore/sync", body: ["signedTransactionInfo": signedTransactionInfo])
    return body.entitlement
  }
  public func signOut() async throws { try await expectStatus("POST", "/v1/auth/signout", status: 204) }
  public func deleteAccount() async throws { try await expectStatus("DELETE", "/v1/account", status: 204) }
  public func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws {
    try await expectStatus("POST", "/v1/pairing/vault", body: ["ciphertext": ciphertext, "nonce": nonce, "keyId": keyID], status: 204)
  }
  public func fetchVault() async throws -> PairingVaultRecord? {
    let response = try await send("GET", "/v1/pairing/vault")
    if response.status == 404 { return nil }
    try Self.expect(response, status: 200)
    return try Self.decode(PairingVaultRecord.self, from: response.body)
  }
  public func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws {
    try await expectStatus("POST", "/v1/pairing/vaults", body: ["hostId": hostID, "ciphertext": ciphertext, "nonce": nonce, "keyId": keyID], status: 204)
  }
  public func fetchVaults() async throws -> [PairingVaultHostRecord] {
    let body: VaultHostListBody = try await fetch("GET", "/v1/pairing/vaults")
    return body.vaults
  }
  public func deleteVault(hostID: String) async throws {
    let trimmed = hostID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { throw AccountAPIError.malformed("DELETE /v1/pairing/vaults/(no host id)") }
    try await expectStatus("DELETE", "/v1/pairing/vaults/\(trimmed)", status: 204)
  }
  public func registerPushDevice(_ body: PushRelay.Registration) async throws -> PushRelay.Ticket {
    try await fetch("POST", "/v1/push/devices", body: body)
  }
  public func unregisterPushDevice(token: String) async throws {
    let deviceToken = token.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !deviceToken.isEmpty else { throw AccountAPIError.malformed("DELETE /v1/push/devices/(no device token)") }
    try await expectStatus("DELETE", "/v1/push/devices/\(deviceToken)", status: 200)
  }
  public func relayGrant() async throws -> RelayGrant {
    let response = try await send("POST", "/v1/relay/grant")
    switch response.status {
    case 200: return try Self.decode(RelayGrant.self, from: response.body)
    case 401: throw AccountAPIError.unauthorized
    case 403:
      if Self.errorText(response.body) == "tier-required" { throw AccountAPIError.tierRequired }
      throw AccountAPIError.suspended
    default: throw AccountAPIError.http(status: response.status, message: Self.errorText(response.body))
    }
  }

  // MARK: - Wire
  private struct EntitlementEnvelope: Decodable { let entitlement: Entitlement }
  private struct VaultHostListBody: Decodable { let vaults: [PairingVaultHostRecord] }
  private struct ErrorBody: Decodable { let error: String? }
  private func fetch<T: Decodable>(_ method: String, _ path: String, authenticated: Bool = true, status: Int = 200) async throws -> T {
    let response = try await send(method, path, authenticated: authenticated)
    try Self.expect(response, status: status)
    return try Self.decode(T.self, from: response.body)
  }
  private func fetch<T: Decodable, B: Encodable>(_ method: String, _ path: String, body: B, authenticated: Bool = true, status: Int = 200) async throws -> T {
    let response = try await send(method, path, body: try Self.encode(body), authenticated: authenticated)
    try Self.expect(response, status: status)
    return try Self.decode(T.self, from: response.body)
  }
  private func expectStatus(_ method: String, _ path: String, status: Int) async throws {
    try Self.expect(try await send(method, path), status: status)
  }
  private func expectStatus<B: Encodable>(_ method: String, _ path: String, body: B, status: Int) async throws {
    try Self.expect(try await send(method, path, body: try Self.encode(body)), status: status)
  }
  private func send(_ method: String, _ path: String, body: Data? = nil, authenticated: Bool = true) async throws -> AccountHTTPResponse {
    guard let url = URL(string: path, relativeTo: baseURL) else { throw AccountAPIError.malformed("\(method) \(path)") }
    var request = URLRequest(url: url)
    request.httpMethod = method
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    if authenticated {
      guard let token else { throw AccountAPIError.missingSession }
      request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    }
    if let body {
      request.httpBody = body
      request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    do { return try await transport.send(request) }
    catch let error as AccountAPIError { throw error }
    catch { throw Self.failure(of: error) }
  }
  static func failure(of error: any Error) -> AccountAPIError {
    guard let urlError = error as? URLError else { return .transport(error.localizedDescription) }
    switch urlError.code {
    case .secureConnectionFailed, .serverCertificateUntrusted, .serverCertificateHasBadDate,
         .serverCertificateNotYetValid, .serverCertificateHasUnknownRoot, .clientCertificateRejected,
         .clientCertificateRequired, .appTransportSecurityRequiresSecureConnection:
      return .tlsRejected(detail: urlError.localizedDescription)
    case .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost, .networkConnectionLost,
         .notConnectedToInternet, .timedOut, .dataNotAllowed, .internationalRoamingOff,
         .callIsActive, .resourceUnavailable, .cannotLoadFromNetwork:
      return .unreachable(detail: urlError.localizedDescription)
    default: return .transport(urlError.localizedDescription)
    }
  }
  private static func expect(_ response: AccountHTTPResponse, status: Int) throws {
    guard response.status != status else { return }
    switch response.status {
    case 401: throw AccountAPIError.unauthorized
    case 403: throw AccountAPIError.suspended
    default: throw AccountAPIError.http(status: response.status, message: errorText(response.body))
    }
  }
  private func identityAnswer(_ response: AccountHTTPResponse) throws -> AccountProfile? {
    switch response.status {
    case 200: return response.body.isEmpty ? nil : try? Self.decode(AccountProfile.self, from: response.body)
    case 401: throw AccountAPIError.unauthorized
    case 403: throw AccountAPIError.suspended
    case 404: throw AccountAPIError.notFound
    case 409:
      switch Self.errorText(response.body) {
      case "identity_taken": throw AccountAPIError.identityTaken
      case "provider_already_linked": throw AccountAPIError.providerAlreadyLinked
      case "last_identity": throw AccountAPIError.lastIdentity
      default: throw AccountAPIError.http(status: 409, message: Self.errorText(response.body))
      }
    case 503: throw AccountAPIError.notConfigured
    default: throw AccountAPIError.http(status: response.status, message: Self.errorText(response.body))
    }
  }
  private static func errorText(_ body: Data) -> String? { (try? JSONDecoder().decode(ErrorBody.self, from: body))?.error }
  static func encode(_ value: some Encodable) throws -> Data {
    let encoder = JSONEncoder(); encoder.dateEncodingStrategy = .secondsSince1970
    do { return try encoder.encode(value) }
    catch { throw AccountAPIError.malformed("encode: \(error.localizedDescription)") }
  }
  static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
    do { return try decoder.decode(type, from: data) }
    catch { throw AccountAPIError.malformed("decode \(T.self): \(error.localizedDescription)") }
  }
  static var decoder: JSONDecoder { let d = JSONDecoder(); d.dateDecodingStrategy = .secondsSince1970; return d }
}

// MARK: - Types on the wire (§3, §7)
public struct AccountUser: Codable, Equatable, Sendable {
  public let id: String
  public let email, displayName: String?
  public let emailIsPrivate: Bool
  public let createdAt: Date
  public let appAccountToken: UUID?
  public init(id: String, email: String? = nil, emailIsPrivate: Bool = false, displayName: String? = nil, createdAt: Date, appAccountToken: UUID? = nil) {
    self.id = id; self.email = email; self.emailIsPrivate = emailIsPrivate
    self.displayName = displayName; self.createdAt = createdAt; self.appAccountToken = appAccountToken
  }
  public var resolvedAppAccountToken: UUID {
    if let appAccountToken { return appAccountToken }
    if let parsed = UUID(uuidString: id) { return parsed }
    var b = Array(SHA256.hash(data: Data(id.utf8)).prefix(16))
    b[6] = (b[6] & 0x0F) | 0x40; b[8] = (b[8] & 0x3F) | 0x80
    return UUID(uuid: (b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]))
  }
}

public struct Entitlement: Codable, Equatable, Sendable {
  public enum Tier: String, Codable, Sendable, CaseIterable, Comparable {
    case free, plus, pro
    init(wire: String?) { self = Tier(rawValue: (wire ?? "").lowercased()) ?? .free }
    private var rank: Int { switch self { case .free: 0; case .plus: 1; case .pro: 2 } }
    public static func < (lhs: Tier, rhs: Tier) -> Bool { lhs.rank < rhs.rank }
    public var title: String { switch self { case .free: "Free"; case .plus: "Plus"; case .pro: "Pro" } }
  }
  public let tier: Tier
  public let source: String?
  public let trialEndsAt, expiresAt: Date?
  public init(tier: Tier, source: String? = nil, trialEndsAt: Date? = nil, expiresAt: Date? = nil) {
    self.tier = tier; self.source = source; self.trialEndsAt = trialEndsAt; self.expiresAt = expiresAt
  }
  private enum CodingKeys: String, CodingKey { case tier, source, trialEndsAt, expiresAt }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    tier = Tier(wire: try box.decodeIfPresent(String.self, forKey: .tier))
    source = try box.decodeIfPresent(String.self, forKey: .source)
    trialEndsAt = try box.decodeIfPresent(Date.self, forKey: .trialEndsAt)
    expiresAt = try box.decodeIfPresent(Date.self, forKey: .expiresAt)
  }
  public func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(tier.rawValue, forKey: .tier); try box.encodeIfPresent(source, forKey: .source)
    try box.encodeIfPresent(trialEndsAt, forKey: .trialEndsAt); try box.encodeIfPresent(expiresAt, forKey: .expiresAt)
  }
}

public struct PairingVaultStamp: Codable, Equatable, Sendable {
  public let updatedAt: Date
  public init(updatedAt: Date) { self.updatedAt = updatedAt }
}

public struct PairingVaultRecord: Codable, Equatable, Sendable {
  public let ciphertext, nonce, keyID: String
  public let updatedAt: Date
  public init(ciphertext: String, nonce: String, keyID: String, updatedAt: Date) {
    self.ciphertext = ciphertext; self.nonce = nonce; self.keyID = keyID; self.updatedAt = updatedAt
  }
  private enum CodingKeys: String, CodingKey { case ciphertext, nonce, keyID = "keyId", updatedAt }
}

public struct AuthProviders: Equatable, Sendable {
  public let apple, github: Bool
  public static let appleOnly = AuthProviders(apple: true, github: false)
  public init(apple: Bool, github: Bool) { self.apple = apple; self.github = github }
}

extension AuthProviders: Decodable {
  private enum CodingKeys: String, CodingKey { case apple, github }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    apple = (try? box.decodeIfPresent(Bool.self, forKey: .apple)) ?? false
    github = (try? box.decodeIfPresent(Bool.self, forKey: .github)) ?? false
  }
}

public struct AccountIdentity: Decodable, Equatable, Hashable, Identifiable, Sendable {
  public enum Provider: String, Decodable, Sendable, CaseIterable {
    case apple, github
    public var title: String { self == .apple ? "Apple" : "GitHub" }
  }
  public let provider: Provider
  public let createdAt: Date
  public var id: String { provider.rawValue }
  public init(provider: Provider, createdAt: Date) { self.provider = provider; self.createdAt = createdAt }
  private enum CodingKeys: String, CodingKey { case provider, createdAt }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    provider = try box.decode(Provider.self, forKey: .provider)
    createdAt = try box.decode(Date.self, forKey: .createdAt)
  }
  public static func sorted(_ rows: [AccountIdentity]) -> [AccountIdentity] {
    rows.sorted { ($0.createdAt, $0.provider.rawValue) < ($1.createdAt, $1.provider.rawValue) }
  }
}

private struct WireIdentities: Decodable {
  let rows: [AccountIdentity]
  private struct Skip: Decodable { init(from decoder: any Decoder) throws {} }
  init(from decoder: any Decoder) throws {
    var c = try decoder.unkeyedContainer(), rows: [AccountIdentity] = []
    while !c.isAtEnd {
      if let row = try? c.decode(AccountIdentity.self) { rows.append(row) } else { _ = try? c.decode(Skip.self) }
    }
    self.rows = AccountIdentity.sorted(rows)
  }
  static func rows<K: CodingKey>(of key: K, in box: KeyedDecodingContainer<K>) -> [AccountIdentity] {
    (try? box.decodeIfPresent(WireIdentities.self, forKey: key))?.rows ?? []
  }
}

public struct AccountBootstrap: Decodable, Equatable, Sendable {
  public let sessionToken: String
  public let expiresAt: Date
  public let user: AccountUser
  public let entitlement: Entitlement
  public let pairingVault: PairingVaultStamp?
  public let identities: [AccountIdentity]
  private enum CodingKeys: String, CodingKey { case sessionToken, expiresAt, user, entitlement, pairingVault, identities }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    sessionToken = try box.decode(String.self, forKey: .sessionToken); expiresAt = try box.decode(Date.self, forKey: .expiresAt)
    user = try box.decode(AccountUser.self, forKey: .user); entitlement = try box.decode(Entitlement.self, forKey: .entitlement)
    pairingVault = try box.decodeIfPresent(PairingVaultStamp.self, forKey: .pairingVault)
    identities = WireIdentities.rows(of: .identities, in: box)
  }
}

public struct AccountAssertion: Decodable, Equatable, Sendable {
  public let assertion: String
  public let expiresAt: Date
  public init(assertion: String, expiresAt: Date) { self.assertion = assertion; self.expiresAt = expiresAt }
}

public struct RelayGrant: Decodable, Equatable, Sendable {
  public let grant: String
  public let expiresAt: Date
  public let tier: Entitlement.Tier
  public init(grant: String, expiresAt: Date, tier: Entitlement.Tier) { self.grant = grant; self.expiresAt = expiresAt; self.tier = tier }
  private enum CodingKeys: String, CodingKey { case grant, expiresAt, tier }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    grant = try box.decode(String.self, forKey: .grant); expiresAt = try box.decode(Date.self, forKey: .expiresAt)
    tier = Entitlement.Tier(wire: try box.decodeIfPresent(String.self, forKey: .tier))
  }
}

public struct AccountProfile: Decodable, Equatable, Sendable {
  public let user: AccountUser
  public let entitlement: Entitlement
  public let pairingVault: PairingVaultStamp?
  public let identities: [AccountIdentity]
  private enum CodingKeys: String, CodingKey { case user, entitlement, pairingVault, identities }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    user = try box.decode(AccountUser.self, forKey: .user); entitlement = try box.decode(Entitlement.self, forKey: .entitlement)
    pairingVault = try box.decodeIfPresent(PairingVaultStamp.self, forKey: .pairingVault)
    identities = WireIdentities.rows(of: .identities, in: box)
  }
}

public struct AccountSession: Codable, Equatable, Sendable {
  public let token: String
  public let expiresAt: Date
  public let user: AccountUser
  public init(token: String, expiresAt: Date, user: AccountUser) { self.token = token; self.expiresAt = expiresAt; self.user = user }
  init(bootstrap: AccountBootstrap) { self.init(token: bootstrap.sessionToken, expiresAt: bootstrap.expiresAt, user: bootstrap.user) }
}

// MARK: - Failures & Transport
public enum AccountAPIError: Error, Equatable, Sendable {
  case unauthorized, suspended, missingSession, githubRejected, notConfigured
  case identityTaken, providerAlreadyLinked, lastIdentity, notFound, tierRequired
  case http(status: Int, message: String?), unreachable(detail: String), transport(String), tlsRejected(detail: String), malformed(String)
}

extension AccountAPIError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .unauthorized: return "Sign-in couldn't be verified. Try again."
    case .suspended: return "This account is suspended. Contact support."
    case .missingSession: return "You aren't signed in"
    case .githubRejected: return "GitHub refused this sign-in. Try again, or use Sign in with Apple."
    case .notConfigured: return "GitHub sign-in is switched off on this server."
    case .identityTaken: return "That GitHub account already belongs to another Whale account. Sign in with it there."
    case .providerAlreadyLinked: return "This account already has a different GitHub login linked. Unlink that one first."
    case .lastIdentity: return "This is the only way into your account. Add another sign-in method before unlinking it."
    case .notFound: return "That sign-in method isn't linked to this account."
    case .tierRequired: return "The private relay is part of Plus and Pro."
    case .http(_, let message): return message ?? "The account service returned an error. Try again."
    case .unreachable: return "The account service couldn't be reached. Check this phone's network, then try again."
    case .transport(let detail): return detail
    case .tlsRejected: return "The secure connection to the account service failed. Turn off any VPN or proxy node, then try again; if it still fails, its certificate is the problem."
    case .malformed: return "The account service reply couldn't be read"
    }
  }
}

public struct AccountHTTPResponse: Equatable, Sendable {
  public let status: Int
  public let body: Data
  public init(status: Int, body: Data = Data()) { self.status = status; self.body = body }
}

public protocol AccountHTTPTransport: Sendable {
  func send(_ request: URLRequest) async throws -> AccountHTTPResponse
}

public struct URLSessionAccountTransport: AccountHTTPTransport {
  public init() {}
  public func send(_ request: URLRequest) async throws -> AccountHTTPResponse {
    let (data, response) = try await URLSession.shared.data(for: request)
    return AccountHTTPResponse(status: (response as? HTTPURLResponse)?.statusCode ?? 0, body: data)
  }
}

// MARK: - Nonce
public struct AppleNonce: Equatable, Sendable {
  public let raw: String
  public init(raw: String) { self.raw = raw }
  public var hashed: String { AppleNonce.sha256Hex(raw) }
  public static func make(byteCount: Int = 32) -> AppleNonce {
    let bytes = (0..<max(byteCount, 16)).map { _ in UInt8.random(in: .min ... .max) }
    return AppleNonce(raw: bytes.map { String(format: "%02x", $0) }.joined())
  }
  public static func sha256Hex(_ text: String) -> String {
    SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
  }
}
