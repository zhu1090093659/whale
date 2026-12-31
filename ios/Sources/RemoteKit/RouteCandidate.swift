import Foundation

public enum RouteTier: Int, Sendable, Equatable, Comparable, CaseIterable {
  case lan = 0
  case wanTcp = 1
  case wanUdp = 2
  case relay = 3

  public static func < (lhs: RouteTier, rhs: RouteTier) -> Bool { lhs.rawValue < rhs.rawValue }
}

public enum RouteMode: String, CaseIterable, Sendable {
  case automatic, lanOnly, directOnly, relayOnly, currentOnly

  func allows(_ candidate: RouteCandidate, lockedOrigin: URL?) -> Bool {
    switch self {
    case .automatic: true
    case .lanOnly: candidate.tier == .lan
    case .directOnly: candidate.tier == .lan || candidate.tier == .wanTcp
    case .relayOnly: candidate.tier == .relay
    case .currentOnly: candidate.origin == lockedOrigin
    }
  }
}

public struct RouteDiagnostics: Sendable, Equatable {
  public let mode: RouteMode
  public let tier: RouteTier?
  public let encrypted: Bool
  public let handshakeMs: Int64
  public let roundTripMs: Int64?
  public var carrier: String = "websocket"
  public let directCandidates: Int
  public var directDiagnostic: DirectDiagnostic? = nil
}

public enum TransportCapabilityName {
  public static let p2pV1 = "transport.p2p.v1"
  public static let quicV1 = "transport.quic.v1"
  public static let natHolePunchV1 = "transport.nat-hole-punch.v1"
  public static let forbiddenCurrentCapabilities: Set<String> = [quicV1, natHolePunchV1]
}

public struct RouteCandidate: Sendable, Equatable {
  public let candidateId: String
  public let origin: URL
  public let tier: RouteTier
  public let role: BridgeAddressRole
  public let expectedHostIdentity: String?
  public let source: String
  public let bootId: String?
  public let bundleGeneration: Int64
  public let expiresAt: Int64?

  public init(
    candidateId: String, origin: URL, tier: RouteTier, role: BridgeAddressRole,
    expectedHostIdentity: String? = nil, source: String = "legacy",
    bootId: String? = nil, bundleGeneration: Int64 = 0, expiresAt: Int64? = nil
  ) {
    self.candidateId = candidateId; self.origin = origin; self.tier = tier; self.role = role
    self.expectedHostIdentity = expectedHostIdentity
    self.source = source; self.bootId = bootId
    self.bundleGeneration = bundleGeneration; self.expiresAt = expiresAt
  }

  public var isLegacyHint: Bool {
    source == "legacy" || source == "bonjour" || source == "recent-success"
  }

  public var requiresP2PCapability: Bool { !isLegacyHint }

  public func withRoutingMetadata(
    source: String? = nil,
    expectedHostIdentity: String? = nil,
    bootId: String? = nil,
    bundleGeneration: Int64? = nil,
    expiresAt: Int64? = nil
  ) -> RouteCandidate {
    RouteCandidate(
      candidateId: candidateId, origin: origin, tier: tier, role: role,
      expectedHostIdentity: expectedHostIdentity ?? self.expectedHostIdentity,
      source: source ?? self.source,
      bootId: bootId ?? self.bootId,
      bundleGeneration: bundleGeneration ?? self.bundleGeneration,
      expiresAt: expiresAt ?? self.expiresAt
    )
  }

  public static func relay(origin rawOrigin: URL, expectedHostIdentity: String? = nil) -> RouteCandidate? {
    guard rawOrigin.user == nil, rawOrigin.password == nil,
          rawOrigin.query == nil, rawOrigin.fragment == nil,
          rawOrigin.path.isEmpty || rawOrigin.path == "/",
          var components = URLComponents(url: rawOrigin, resolvingAgainstBaseURL: false),
          let rawScheme = components.scheme?.lowercased(),
          let scheme = normalizedScheme(rawScheme),
          let host = components.host, !host.isEmpty else { return nil }
    let port = components.port ?? (scheme == "wss" ? 443 : 80)
    guard (1...65535).contains(port) else { return nil }
    components.scheme = scheme; components.path = ""; components.query = nil; components.fragment = nil
    guard let origin = components.url else { return nil }
    return RouteCandidate(
      candidateId: stableID(scheme: scheme, host: host, port: port, tier: .relay),
      origin: origin, tier: .relay, role: .relay,
      expectedHostIdentity: expectedHostIdentity, source: "legacy"
    )
  }

  public static func legacyDirect(origin rawOrigin: URL) -> RouteCandidate? {
    guard rawOrigin.user == nil, rawOrigin.password == nil, rawOrigin.query == nil, rawOrigin.fragment == nil else { return nil }
    guard rawOrigin.path.isEmpty || rawOrigin.path == "/" else { return nil }
    guard var components = URLComponents(url: rawOrigin, resolvingAgainstBaseURL: false),
          let rawScheme = components.scheme?.lowercased(),
          let scheme = normalizedScheme(rawScheme),
          let host = components.host, !host.isEmpty,
          (1...65535).contains(components.port ?? (scheme == "wss" ? 443 : 80)) else { return nil }
    let port = components.port ?? (scheme == "wss" ? 443 : 80)
    components.scheme = scheme; components.path = ""; components.query = nil; components.fragment = nil
    guard let origin = components.url else { return nil }
    if isLocalDirectHost(origin) {
      return RouteCandidate(candidateId: stableID(scheme: scheme, host: host, port: port, tier: .lan), origin: origin, tier: .lan, role: .lan)
    }
    guard scheme == "wss" else { return nil }
    return RouteCandidate(candidateId: stableID(scheme: scheme, host: host, port: port, tier: .wanTcp), origin: origin, tier: .wanTcp, role: .lan)
  }

  private static func normalizedScheme(_ scheme: String) -> String? {
    switch scheme {
    case "ws", "http": return "ws"
    case "wss", "https": return "wss"
    default: return nil
    }
  }

  private static func stableID(scheme: String, host: String, port: Int, tier: RouteTier) -> String {
    let tuple = "\(tier.rawValue)|\(scheme)|\(host.lowercased())|\(port)"
    var hash: UInt64 = 0xcbf29ce484222325
    for byte in tuple.utf8 { hash = (hash ^ UInt64(byte)) &* 0x100000001b3 }
    return String(format: "c-%016llx", hash)
  }

  public static func isLocalDirectHost(_ url: URL) -> Bool {
    guard var host = url.host?.lowercased(), !host.isEmpty else { return false }
    if host.hasPrefix("[") && host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
    if let scope = host.firstIndex(of: "%") { host = String(host[..<scope]) }
    if host == "localhost" || host == "::1" { return true }
    if host.contains(":") {
      guard let firstWord = UInt16(host.split(separator: ":", omittingEmptySubsequences: false).first.map(String.init) ?? "", radix: 16) else { return false }
      return (firstWord & 0xfe00) == 0xfc00 || (firstWord & 0xffc0) == 0xfe80
    }
    let parts = host.split(separator: ".", omittingEmptySubsequences: false)
    guard parts.count == 4 else { return false }
    var octets: [Int] = []
    for part in parts {
      guard let value = Int(part), (0...255).contains(value), String(value) == String(part) else { return false }
      octets.append(value)
    }
    let a = octets[0], b = octets[1]
    if a == 10 || a == 127 || (a == 192 && b == 168) || (a == 169 && b == 254) { return true }
    return a == 172 && (16...31).contains(b)
  }
}
