import Foundation
import Observation

public enum ServiceEndpoints {
  public static let accountServiceDefault = URL(string: "https://account.chatwithai.icu")!
  public static let teamHubDefault = URL(string: "https://hub.chatwithai.icu")!
}

public struct ServiceOrigin: Hashable, Sendable, CustomStringConvertible {
  public let url: URL
  public init(_ text: String) throws {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { throw ServiceAddressError.empty }
    guard !trimmed.contains(where: \.isWhitespace) else { throw ServiceAddressError.malformed }
    guard let components = URLComponents(string: trimmed) else { throw ServiceAddressError.malformed }
    guard let rawScheme = components.scheme, !rawScheme.isEmpty else { throw ServiceAddressError.missingScheme }
    let scheme = rawScheme.lowercased()
    guard scheme == "https" else { throw ServiceAddressError.schemeNotHTTPS(scheme) }
    guard components.user == nil, components.password == nil else { throw ServiceAddressError.credentialsNotAllowed }
    guard let host = components.host, !host.isEmpty else { throw ServiceAddressError.missingHost }
    let path = components.path
    guard path.isEmpty || path == "/" else { throw ServiceAddressError.pathNotAllowed(path) }
    if let query = components.query, !query.isEmpty { throw ServiceAddressError.queryNotAllowed }
    if let fragment = components.fragment, !fragment.isEmpty { throw ServiceAddressError.fragmentNotAllowed }
    var canonical = URLComponents()
    canonical.scheme = "https"; canonical.host = host.lowercased(); canonical.port = components.port
    guard let url = canonical.url else { throw ServiceAddressError.malformed }
    self.url = url
  }
  public init(validating url: URL) throws { try self.init(url.absoluteString) }
  public var absoluteString: String { url.absoluteString }
  public var host: String { url.host() ?? "" }
  public var description: String { absoluteString }
}

public enum ServiceAddressError: Error, Equatable, Sendable {
  case empty, malformed, missingScheme
  case schemeNotHTTPS(String)
  case credentialsNotAllowed, missingHost
  case pathNotAllowed(String)
  case queryNotAllowed, fragmentNotAllowed
}

extension ServiceAddressError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .empty:
      return "Enter an address, for example https://account.example.com."
    case .malformed:
      return "That isn't an address. Enter the server's origin, for example https://account.example.com."
    case .missingScheme:
      return "Start the address with https://."
    case .schemeNotHTTPS(let scheme):
      return "This address starts with \(scheme)://. It has to be https://, or the sign-in would travel in the clear."
    case .credentialsNotAllowed: return "Leave a user name and password out of the address."
    case .missingHost:
      return "That address has no server name after https://."
    case .pathNotAllowed(let path): return "Use the server's origin only: drop \(path) from the end."
    case .queryNotAllowed: return "Use the server's origin only: drop the ?… query."
    case .fragmentNotAllowed: return "Use the server's origin only: drop the #… fragment."
    }
  }
}

public struct ServiceAddresses: Codable, Equatable, Sendable {
  public let accountService: URL
  public let teamHub: URL
  public static let deployment = ServiceAddresses(
    accountService: ServiceEndpoints.accountServiceDefault,
    teamHub: ServiceEndpoints.teamHubDefault)
  public init(accountService: URL, teamHub: URL) { self.accountService = accountService; self.teamHub = teamHub }
  public var validated: ServiceAddresses? {
    guard let account = try? ServiceOrigin(validating: accountService),
          let hub = try? ServiceOrigin(validating: teamHub) else { return nil }
    return ServiceAddresses(accountService: account.url, teamHub: hub.url)
  }
  public func replacing(accountService: URL? = nil, teamHub: URL? = nil) -> ServiceAddresses {
    ServiceAddresses(
      accountService: accountService ?? self.accountService,
      teamHub: teamHub ?? self.teamHub)
  }
  public var hostLine: String {
    [accountService, teamHub].map { $0.host() ?? $0.absoluteString }.joined(separator: " · ")
  }
}

public struct ServiceAddressDraft: Equatable, Sendable {
  public var accountService: String
  public var teamHub: String
  public var isOpen: Bool
  public private(set) var failure: String?
  private var stored: ServiceAddresses
  public init(addresses: ServiceAddresses = .deployment) {
    accountService = addresses.accountService.absoluteString; teamHub = addresses.teamHub.absoluteString; isOpen = false
    failure = nil; stored = addresses
  }
  public mutating func saved(_ addresses: ServiceAddresses) {
    accountService = addresses.accountService.absoluteString; teamHub = addresses.teamHub.absoluteString
    stored = addresses; failure = nil; isOpen = false
  }
  public mutating func refused(_ error: any Error) {
    failure = (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription; isOpen = true
  }
  public mutating func reload(_ addresses: ServiceAddresses) {
    accountService = addresses.accountService.absoluteString; teamHub = addresses.teamHub.absoluteString
    stored = addresses
  }
  public var isDirty: Bool {
    Self.trimmed(accountService) != stored.accountService.absoluteString
      || Self.trimmed(teamHub) != stored.teamHub.absoluteString
  }
  public var summary: String { stored.hostLine }
  private static func trimmed(_ text: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines) }
}

// MARK: - Proving a changed address before it is dialled
public struct ServiceProbeVerdict: Equatable, Sendable {
  public enum Answer: Equatable, Sendable {
    case service(apple: Bool, github: Bool)
    case status(Int)
    case notJSON, noProviderKeys
    case unreachable(String)
  }
  public let origin: URL
  public let answer: Answer
  public let healthStatus: Int?
  public init(origin: URL, answer: Answer, healthStatus: Int? = nil) {
    self.origin = origin; self.answer = answer; self.healthStatus = healthStatus
  }
  public var isAccountService: Bool {
    if case .service = answer { return true }
    return false
  }
  public var reason: String? {
    let host = origin.host() ?? origin.absoluteString
    switch answer {
    case .service: return nil
    case .status(let code):
      return "\(host) answered /v1/auth/providers with \(code), so it isn't an account service." + healthClause
    case .notJSON: return "\(host) answered /v1/auth/providers with something that isn't JSON." + healthClause
    case .noProviderKeys: return "\(host) answered /v1/auth/providers without an apple or github entry." + healthClause
    case .unreachable(let detail): return "\(host) didn't answer: \(detail)"
    }
  }
  private var healthClause: String {
    healthStatus == 200 ? " Its /healthz answers, so the host is up and serving something else." : ""
  }
  public static func judge(origin: URL, providers: AccountHTTPResponse) -> ServiceProbeVerdict {
    ServiceProbeVerdict(origin: origin, answer: answer(of: providers.body, status: providers.status))
  }
  public func withHealth(_ status: Int?) -> ServiceProbeVerdict {
    ServiceProbeVerdict(origin: origin, answer: answer, healthStatus: status)
  }
  public static func unreachable(origin: URL, detail: String) -> ServiceProbeVerdict {
    ServiceProbeVerdict(origin: origin, answer: .unreachable(detail))
  }
  private static func answer(of body: Data, status: Int) -> Answer {
    guard status == 200 else { return .status(status) }
    guard let value = try? JSONDecoder().decode(JSONValue.self, from: body),
          case .object(let fields) = value
    else { return .notJSON }
    let apple = fields["apple"]?.boolValue
    let github = fields["github"]?.boolValue
    guard apple != nil || github != nil else { return .noProviderKeys }
    return .service(apple: apple ?? false, github: github ?? false)
  }
}

public struct ServiceProbe: Sendable {
  private let api: AccountAPI
  public init(origin: URL, transport: any AccountHTTPTransport = URLSessionAccountTransport()) {
    api = AccountAPI(baseURL: origin, transport: transport)
  }
  public func run() async -> ServiceProbeVerdict {
    var failure: (any Error)?
    for _ in 0..<Self.attempts {
      do {
        let verdict = ServiceProbeVerdict.judge(
          origin: api.baseURL, providers: try await providers())
        return verdict.isAccountService ? verdict : verdict.withHealth(await health())
      } catch { failure = error }
    }
    return .unreachable(origin: api.baseURL, detail: Self.sentence(failure))
  }
  private static let attempts = 2
  private static let timeout: TimeInterval = 15
  private func providers() async throws -> AccountHTTPResponse {
    guard let url = URL(string: "/v1/auth/providers", relativeTo: api.baseURL) else {
      throw AccountAPIError.malformed("GET /v1/auth/providers")
    }
    var request = URLRequest(url: url)
    request.httpMethod = "GET"; request.timeoutInterval = Self.timeout
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    return try await api.transport.send(request)
  }
  private func health() async -> Int? { try? await api.healthz() }
  private static func sentence(_ error: (any Error)?) -> String {
    guard let error else { return "no answer" }
    if let localized = error as? any LocalizedError, let text = localized.errorDescription { return text }
    return error.localizedDescription
  }
}

public struct ServiceProbeRefusal: Error, Equatable, Sendable {
  public let verdict: ServiceProbeVerdict
  public let canForce: Bool
  public init(verdict: ServiceProbeVerdict, canForce: Bool = true) { self.verdict = verdict; self.canForce = canForce }
  public var host: String { verdict.origin.host() ?? verdict.origin.absoluteString }
}

extension ServiceProbeRefusal: LocalizedError {
  public var errorDescription: String? { verdict.reason }
}

public struct ServiceSaveGate: Equatable, Sendable {
  public let candidate: ServiceAddresses
  public let probes: Bool
  public init(before: ServiceAddresses, candidate: ServiceAddresses) {
    self.candidate = candidate; probes = candidate.accountService != before.accountService
  }
  public func outcome(_ verdict: ServiceProbeVerdict, force: Bool) -> ServiceSaveOutcome {
    if verdict.isAccountService { return .write }
    let refusal = ServiceProbeRefusal(verdict: verdict)
    if !force { return .refuse(refusal) }
    return .forced(line: "forced: account service set to \(refusal.host), which the probe refused")
  }
}

public enum ServiceSaveOutcome: Equatable, Sendable {
  case write
  case forced(line: String)
  case refuse(ServiceProbeRefusal)
}

public struct SignInServerRow: Equatable, Sendable {
  public let accountFailure: String?
  public init(accountFailure: String?) { self.accountFailure = accountFailure }
  public var isOffered: Bool { accountFailure != nil }
}

public protocol ServiceAddressVault: Sendable {
  func load() throws -> ServiceAddresses?
  func save(_ addresses: ServiceAddresses) throws
}

public struct KeychainServiceAddressVault: ServiceAddressVault {
  public static let account = "service-addresses"
  private let secrets: SecretStore
  public init(secrets: SecretStore = SecretStore(service: SecretStore.appService)) { self.secrets = secrets }
  public func load() throws -> ServiceAddresses? {
    guard let data = try secrets.load(account: Self.account) else { return nil }
    return try? AccountAPI.decode(ServiceAddresses.self, from: data)
  }
  public func save(_ addresses: ServiceAddresses) throws {
    try secrets.save(try AccountAPI.encode(addresses), account: Self.account)
  }
}

@Observable
@MainActor
public final class ServiceAddressStore {
  public static let legacyHubKey = "WhaleTeamHubURL"
  public private(set) var addresses: ServiceAddresses
  private let vault: any ServiceAddressVault
  private let log: EventLog?
  public init(vault: any ServiceAddressVault = KeychainServiceAddressVault(), log: EventLog? = nil) {
    self.vault = vault; self.log = log
    var stored = ((try? vault.load()) ?? nil)?.validated
    if stored == nil, let adopted = Self.adoptLegacyHub() {
      try? vault.save(adopted)
      stored = adopted
      log?.write("ACCOUNT", "hub address adopted from the old preference: \(adopted.teamHub.absoluteString)")
    }
    self.addresses = stored ?? .deployment
  }
  public var accountService: URL { addresses.accountService }
  public var teamHub: URL { addresses.teamHub }
  @discardableResult
  public func save(accountService: String, teamHub: String) throws -> ServiceAddresses {
    let account = try ServiceOrigin(accountService)
    let hub = try ServiceOrigin(teamHub)
    let next = ServiceAddresses(accountService: account.url, teamHub: hub.url)
    guard next != addresses else { return addresses }
    try vault.save(next)
    addresses = next
    log?.write("ACCOUNT", "servers set: account=\(account.host) hub=\(hub.host)")
    return next
  }
  @discardableResult
  public func setTeamHub(_ origin: ServiceOrigin) throws -> ServiceAddresses {
    try save(
      accountService: addresses.accountService.absoluteString,
      teamHub: origin.absoluteString)
  }
  private static func adoptLegacyHub() -> ServiceAddresses? {
    guard let text = UserDefaults.standard.string(forKey: legacyHubKey),
          let origin = try? ServiceOrigin(text) else { return nil }
    UserDefaults.standard.removeObject(forKey: legacyHubKey)
    return ServiceAddresses.deployment.replacing(teamHub: origin.url)
  }
}
