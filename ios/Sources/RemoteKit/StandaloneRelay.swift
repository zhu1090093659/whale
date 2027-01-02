import CryptoKit
import Foundation

public enum StandaloneRelayError: Error, Sendable, Equatable, LocalizedError {
  case invalidOrigin
  case officialOriginForbidden
  case invalidToken
  case invalidRoute
  case invalidPin
  case pinRequiresIPOrigin
  case unsupportedVersion
  case duplicateField
  case unknownField
  case malformedFragment
  case queryForbidden
  case missingField
  case invalidLANHint
  case incompleteBinding
  case identityConflict
  case insecureOriginForbidden
  case routeHeaderNotAllowed
  case redirectForbidden
  case tlsPinMismatch
  case tlsCertificateInvalid
  case payloadTooLarge

  public var errorDescription: String? {
    switch self {
    case .invalidOrigin:
      return String(localized: "This personal relay address is invalid. Use a canonical wss:// address without a path, query, or credentials.")
    case .officialOriginForbidden:
      return String(localized: "Official relay domains cannot be configured as a personal relay.")
    case .invalidToken:
      return String(localized: "This pairing code is missing a valid one-time token. Scan a fresh code from the host.")
    case .invalidRoute:
      return String(localized: "This pairing code has an invalid or missing personal relay route. Scan a new code; no route was guessed.")
    case .invalidPin:
      return String(localized: "The certificate fingerprint in this code is invalid. Scan a fresh code from the host.")
    case .pinRequiresIPOrigin:
      return String(localized: "A certificate fingerprint pin is only allowed with a direct IP personal relay address.")
    case .unsupportedVersion:
      return String(localized: "This personal relay code version isn't supported. Upgrade Whale or scan a code from an updated host.")
    case .duplicateField:
      return String(localized: "This personal relay code repeats a field. Scan a fresh, unmodified code.")
    case .unknownField:
      return String(localized: "This personal relay code contains a field this app doesn't recognize. Upgrade Whale or scan an unmodified code.")
    case .malformedFragment:
      return String(localized: "This pairing code's personal relay fields are malformed. Use the complete QR code from the host, never an invite or partial link.")
    case .queryForbidden:
      return String(localized: "Personal relay parameters must be in the local link fragment, not URL query parameters. Scan the original code from the host.")
    case .missingField:
      return String(localized: "This personal relay code is missing its route or provider field. Scan a fresh code from the host.")
    case .invalidLANHint:
      return String(localized: "The local network hint in this code is invalid.")
    case .incompleteBinding:
      return String(localized: "This personal relay binding is incomplete or from a newer version. Saved fields were kept; scan a new code from the host to use it.")
    case .identityConflict:
      return String(localized: "This route is already saved on this phone with a different device or host identity. Existing records and credentials were not changed. Verify the host, or explicitly Forget the old entry on this phone before pairing again.")
    case .insecureOriginForbidden:
      return String(localized: "A personal relay requires WSS for its public entry and encrypted frames on every path.")
    case .routeHeaderNotAllowed:
      return String(localized: "The personal relay route header can only be sent to this host's exact personal relay address.")
    case .redirectForbidden:
      return String(localized: "The personal relay tried to redirect the connection, which is not allowed.")
    case .tlsPinMismatch:
      return String(localized: "The relay's certificate key fingerprint did not match. Pairing stopped without sending to another relay; re-confirm the fingerprint on the host.")
    case .tlsCertificateInvalid:
      return String(localized: "The relay's certificate failed validity or IP address checks for its pinned key.")
    case .payloadTooLarge:
      return String(localized: "This message is too large to schedule safely.")
    }
  }
}

public enum StandaloneRelayFailure: String, Sendable, Equatable {
  case routeRequired
  case unknownRoute
  case originMismatch
  case connectorOffline
  case rateLimited
  case pinMismatch
  case redirectForbidden
  case tlsUntrusted
  case pairingRejected
  case credentialRejected
  case bindingIncomplete

  public var sentence: String {
    switch self {
    case .routeRequired:
      return String(localized: "The relay rejected the request because a valid route header is missing (HTTP 400). Update Whale or scan a new code from an updated host.")
    case .unknownRoute:
      return String(localized: "This relay does not recognize the route (HTTP 404), or it is not running personal relay mode. The host may be unbound or offline. Scan a new code from the host or ask its owner to upgrade.")
    case .originMismatch:
      return String(localized: "The server address does not match this host's personal relay identity (HTTP 421). Sending credentials was stopped. Verify the relay address on the host and scan a new code.")
    case .connectorOffline:
      return String(localized: "The personal relay is reachable, but the host's connector is offline (HTTP 502). Check that the host is running and connected to the relay, then tap Reconnect.")
    case .rateLimited:
      return String(localized: "The personal relay is rate limiting new connections (HTTP 429). Wait a moment, then tap Reconnect.")
    case .pinMismatch:
      return String(localized: "The relay's certificate did not match its pinned key or IP address. The connection was stopped. If the relay key changed, re-confirm it on the host and scan a new code.")
    case .redirectForbidden:
      return String(localized: "The personal relay answered with an HTTP redirect, which is not allowed. Verify the address on the host and scan a new code.")
    case .tlsUntrusted:
      return String(localized: "The personal relay's certificate is not trusted for this address (check its validity and IP SAN, or use a code with the host's confirmed key fingerprint).")
    case .pairingRejected:
      return String(localized: "The encrypted pairing handshake was refused. A one-time code may have expired or already been used, or the bridge or relay needs an update. Get a fresh code on the host and scan it again.")
    case .credentialRejected:
      return String(localized: "This phone's credential is no longer accepted by this personal-relay host. Scan a fresh pairing code from the host to pair again; nothing was sent to another relay.")
    case .bindingIncomplete:
      return String(localized: "The saved personal relay binding is incomplete or from a newer version. Scan a new code from the host to reconnect; no route or server identity is guessed.")
    }
  }
}

public enum StandaloneRelay {
  public static let provider = "standalone-v1"
  public static let routeHeaderField = "X-Whale-Route"
  public static let scheduleCapability = "relay.schedule.v1"
  public static let maxOriginBytes = 300
  public static let maxTokenBytes = 1024
  public static let maxRetainedUplinkBytes = 64 * 1024 * 1024
  public static let packetChunkBytes = 48 * 1024
  public static let officialDomains = ["dsh-market.com", "relay.chatwithai.icu"]

  public static func isOfficialHost(_ rawHost: String) -> Bool {
    var host = rawHost.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    if host.hasPrefix("[") && host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
    return officialDomains.contains { host == $0 || host.hasSuffix("." + $0) }
  }

  public static func isOfficialOrigin(_ url: URL) -> Bool {
    isOfficialHost(url.host(percentEncoded: false) ?? "")
  }

  // Strict IPv4 or IPv6 literal parser. Never strips a zone identifier; callers must reject '%'.
  public static func canonicalIP(_ host: String) -> IPAddressInfo? {
    var value = host
    if value.hasPrefix("[") && value.hasSuffix("]") { value = String(value.dropFirst().dropLast()) }
    guard !value.isEmpty, !value.contains("%"), !value.contains(" ") else { return nil }
    if value.contains(":"), value.contains("."),
       let lastColon = value.lastIndex(of: ":"),
       let v4 = IPAddressInfo.parseIPv4Strict(String(value[value.index(after: lastColon)...])) {
      let w1 = (Int(v4.bytes[0]) << 8) | Int(v4.bytes[1])
      let w2 = (Int(v4.bytes[2]) << 8) | Int(v4.bytes[3])
      let replaced = value[..<value.index(after: lastColon)] + String(format: "%x:%x", w1, w2)
      return IPAddressInfo.parseIPv6Bytes(String(replaced))
    }
    if value.contains(":") { return IPAddressInfo.parseIPv6Bytes(value) }
    return IPAddressInfo.parseIPv4Strict(value)
  }

  public static func isIPLiteralHost(_ host: String) -> Bool { canonicalIP(host) != nil }

  private static func isForbiddenPublicIP(_ ip: IPAddressInfo) -> Bool {
    if ip.isLoopback || ip.isUnspecified { return true }
    if ip.isIPv4MappedIPv6 {
      let tail = Array(ip.bytes.suffix(4))
      if let mapped = IPAddressInfo(bytes: tail), mapped.isLoopback || mapped.isUnspecified { return true }
    }
    return false
  }

  // Canonical wss://host[:port]: lowercase DNS (A-label), compressed IPv6 in brackets, port 443 omitted.
  public static func normalizePublicOrigin(_ raw: String) -> String? {
    guard !raw.isEmpty, raw.utf8.count <= maxOriginBytes else { return nil }
    guard raw.unicodeScalars.allSatisfy({ $0.value >= 0x21 && $0.value <= 0x7E }) else { return nil }
    guard raw.hasPrefix("wss://") || raw.hasPrefix("WSS://") else { return nil }
    guard let schemeEnd = raw.range(of: "://") else { return nil }
    let authority = String(raw[schemeEnd.upperBound...])
    guard !authority.isEmpty,
          !authority.contains("/"), !authority.contains("?"), !authority.contains("#"),
          !authority.contains("@"), !authority.contains("*") else { return nil }

    var hostCanonical = ""
    var hostForURL = ""
    var explicitPort: Int? = nil

    if authority.hasPrefix("[") {
      guard let close = authority.firstIndex(of: "]"),
            !authority[authority.index(after: close)...].contains("]") else { return nil }
      let inner = String(authority[authority.index(authority.startIndex, offsetBy: 1)..<close])
      let rest = String(authority[authority.index(after: close)...])
      if !rest.isEmpty {
        guard rest.hasPrefix(":"), rest.count >= 2 else { return nil }
        explicitPort = parsePort(String(rest.dropFirst()))
        guard explicitPort != nil else { return nil }
      }
      guard let ip = canonicalIP(inner), ip.isIPv6, !isForbiddenPublicIP(ip) else { return nil }
      hostCanonical = ip.canonicalString
      hostForURL = "[" + hostCanonical + "]"
    } else {
      guard !authority.contains("[") && !authority.contains("]") else { return nil }
      let pieces = authority.split(separator: ":", omittingEmptySubsequences: false)
      guard pieces.count == 1 || pieces.count == 2 else { return nil }
      let hostPart = String(pieces[0])
      if pieces.count == 2 {
        explicitPort = parsePort(String(pieces[1]))
        guard explicitPort != nil else { return nil }
      }
      guard !hostPart.isEmpty else { return nil }
      if hostPart.contains(":") { return nil }
      if let ip = canonicalIP(hostPart) {
        guard ip.isIPv4, !isForbiddenPublicIP(ip) else { return nil }
        hostCanonical = ip.canonicalString
        hostForURL = hostCanonical
      } else {
        // Anything made only of digits and dots is a malformed IPv4 literal, never DNS.
        let digitsAndDots = hostPart.allSatisfy { ($0 >= "0" && $0 <= "9") || $0 == "." }
        if digitsAndDots { return nil }
        let lower = hostPart.lowercased()
        guard isValidDNSName(lower) else { return nil }
        hostCanonical = lower
        hostForURL = lower
      }
    }
    guard !isOfficialHost(hostCanonical) else { return nil }
    let port = explicitPort ?? 443
    let result = "wss://" + hostForURL + (port == 443 ? "" : ":\(port)")
    guard result.utf8.count <= maxOriginBytes, result.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else { return nil }
    return result
  }

  private static func parsePort(_ raw: String) -> Int? {
    guard !raw.isEmpty, raw.utf8.allSatisfy({ $0 >= 48 && $0 <= 57 }),
          raw.count <= 5, !(raw.count > 1 && raw.hasPrefix("0")),
          let value = Int(raw), (1...65535).contains(value) else { return nil }
    return value
  }

  private static func isValidDNSName(_ host: String) -> Bool {
    guard host.utf8.count <= 253, !host.hasSuffix(".") else { return false }
    let labels = host.split(separator: ".", omittingEmptySubsequences: false)
    guard labels.count >= 2 else { return false }
    for label in labels {
      guard label.count >= 1, label.count <= 63,
            label.first != "-", label.last != "-" else { return false }
      let bytesOK = label.utf8.allSatisfy { byte in
        (byte >= 97 && byte <= 122) || (byte >= 48 && byte <= 57) || byte == 45
      }
      guard bytesOK else { return false }
      if label.hasPrefix("xn--") && label.count <= 4 { return false }
    }
    guard let last = labels.last, !last.allSatisfy({ $0 >= "0" && $0 <= "9" }) else { return false }
    return true
  }

  public static func publicOrigin(of url: URL) -> String? {
    guard url.scheme?.lowercased() == "wss", url.user == nil, url.password == nil,
          var host = url.host(percentEncoded: false), !host.isEmpty else { return nil }
    if host.hasPrefix("[") && host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
    let authorityHost = host.contains(":") ? "[" + host + "]" : host
    let portPart = url.port.map { ":\($0)" } ?? ""
    return normalizePublicOrigin("wss://\(authorityHost)\(portPart)")
  }

  public static func isValidRouteId(_ text: String) -> Bool {
    guard text.utf8.count == 22, text.count == 22 else { return false }
    let alphabetOK = text.utf8.allSatisfy { byte in
      (byte >= 65 && byte <= 90) || (byte >= 97 && byte <= 122) || (byte >= 48 && byte <= 57)
        || byte == 95 || byte == 45
    }
    // 16 random bytes unpadded base64url: canonical encoding (zero pad bits) too.
    guard alphabetOK, let decoded = Base64URL.decode(text), decoded.count == 16 else { return false }
    return Base64URL.encode(decoded) == text
  }

  public static func isValidPin(_ text: String) -> Bool {
    guard text.utf8.count == 43, text.count == 43 else { return false }
    let alphabetOK = text.utf8.allSatisfy { byte in
      (byte >= 65 && byte <= 90) || (byte >= 97 && byte <= 122) || (byte >= 48 && byte <= 57)
        || byte == 95 || byte == 45
    }
    guard alphabetOK, let data = Base64URL.decode(text), data.count == 32 else { return false }
    return Base64URL.encode(data) == text
  }

  public static func isValidToken(_ text: String) -> Bool {
    guard !text.isEmpty, text.utf8.count <= maxTokenBytes else { return false }
    return !text.unicodeScalars.contains {
      $0.value < 0x20 || $0.value == 0x7F || $0.properties.isWhitespace
    }
  }

  // §41.5 / §46.2 local LAN hint: ws://<canonical private/local IPv4>:<port>, no path or query.
  public static func normalizeLANHint(_ raw: String) -> String? {
    guard let url = URL(string: raw), url.scheme?.lowercased() == "ws",
          url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
          url.path.isEmpty || url.path == "/",
          raw.hasPrefix("ws://") else { return nil }
    // The canonical form forbids a trailing slash and requires an explicit canonical port.
    guard raw.hasPrefix("ws://"),
          let authorityRange = raw.range(of: "://").map({ $0.upperBound..<raw.endIndex }),
          String(raw[authorityRange]).contains(":"),
          !raw.dropFirst(5).contains("/") else { return nil }
    guard let host = url.host(percentEncoded: false),
          let ip = IPAddressInfo.parseIPv4Strict(host), ip.isLANRange, !ip.isLoopback,
          let port = url.port, (1...65535).contains(port) else { return nil }
    let canonical = "ws://\(ip.canonicalString):\(port)"
    return canonical == raw ? canonical : nil
  }

  public static func bindingGroup(
    provider: String?, publicOrigin: String?, routeId: String?, pin: String?
  ) -> StandaloneBindingGroup {
    if provider == nil, publicOrigin == nil, routeId == nil, pin == nil { return .absent }
    guard provider == Self.provider, let publicOrigin, let routeId else { return .invalid }
    guard let binding = StandaloneRelayBinding(
      provider: provider!, publicOrigin: publicOrigin, routeId: routeId, pin: pin) else { return .invalid }
    return .valid(binding)
  }

  // Route header is only ever attached to the exact bound standalone WSS origin in relay role.
  public static func routeHeaderValue(origin: URL, role: BridgeAddressRole, binding: StandaloneRelayBinding?) -> String? {
    guard let binding, role == .relay, origin.scheme?.lowercased() == "wss",
          binding.matchesSocketOrigin(origin) else { return nil }
    return binding.routeId
  }

  // Switching from, to, or re-pairing a standalone host must not drop unconfirmed business writes.
  public static func switchNeedsPendingWriteClearance(from leaving: PairedHost?, to target: PairedHost) -> Bool {
    leaving?.hasRelayBindingMetadata == true || target.hasRelayBindingMetadata
  }

  // Pre-commit generation and initiating-context check for standalone pairing.
  public static func pairingCommitContextValid(
    attemptGeneration: UInt64, currentGeneration: UInt64,
    startingActiveID: String?, currentActiveID: String?
  ) -> Bool {
    attemptGeneration == currentGeneration && startingActiveID == currentActiveID
  }

  // Candidate scope for standalone hosts: relay is always the exact bound WSS origin; LAN is the
  // bound QR LAN hint or signed inband LAN matching the pinned host identity; WAN is signed inband
  // with matching pinned identity only. The client forces text AEAD on every path and never attaches
  // X-Whale-Route to direct/LAN candidates.
  public static func allowsStandaloneCandidate(
    _ candidate: RouteCandidate, binding: StandaloneRelayBinding,
    pinnedHostIdentity: String?, nowMs: Int64
  ) -> Bool {
    if let expiry = candidate.expiresAt, expiry <= nowMs { return false }
    guard candidate.origin.user == nil, candidate.origin.password == nil,
          candidate.origin.query == nil, candidate.origin.fragment == nil,
          let host = candidate.origin.host(percentEncoded: false), !host.isEmpty else { return false }

    if candidate.tier == .relay || candidate.role == .relay {
      return candidate.tier == .relay && candidate.role == .relay
        && candidate.origin.scheme?.lowercased() == "wss"
        && StandaloneRelay.publicOrigin(of: candidate.origin) == binding.publicOrigin
    }

    guard candidate.tier != .wanUdp, !isOfficialHost(host),
          RelayAnnouncement.hostID(in: candidate.origin) == nil else { return false }
    if let po = StandaloneRelay.publicOrigin(of: candidate.origin), po == binding.publicOrigin { return false }

    let scheme = candidate.origin.scheme?.lowercased() ?? ""
    let pinned = pinnedHostIdentity.flatMap { $0.isEmpty ? nil : $0 }
    let expectedMatchesPin: Bool = {
      guard let expected = candidate.expectedHostIdentity, !expected.isEmpty, let pinned else { return false }
      return expected == pinned
    }()
    let expectedDoesNotConflict: Bool = {
      guard let expected = candidate.expectedHostIdentity, !expected.isEmpty, let pinned else { return true }
      return expected == pinned
    }()

    // Canonical ws://<private IPv4>:<explicit port> string for LAN comparisons.
    let canonicalLANWS: String? = {
      guard scheme == "ws", let h = candidate.origin.host(percentEncoded: false),
            let p = candidate.origin.port, (1...65535).contains(p),
            candidate.origin.path.isEmpty || candidate.origin.path == "/" else { return nil }
      return StandaloneRelay.normalizeLANHint("ws://\(h):\(p)")
    }()

    if candidate.tier == .lan {
      if let canonicalLANWS, let boundLAN = binding.lanHint, canonicalLANWS == boundLAN {
        return expectedDoesNotConflict
      }
      guard candidate.source == "inband", !candidate.isLegacyHint, expectedMatchesPin else { return false }
      if scheme == "ws" { return canonicalLANWS != nil }
      return scheme == "wss"
    }

    if candidate.tier == .wanTcp {
      guard candidate.role == .lan, candidate.source == "inband", !candidate.isLegacyHint,
            expectedMatchesPin else { return false }
      return scheme == "ws" || scheme == "wss"
    }
    return false
  }

  public static func normalizedLinkFailure(
    _ base: LinkFailure, httpStatus: Int?, onBoundRelay: Bool, hasPin: Bool
  ) -> LinkFailure {
    var kind = base.kind
    var tag: StandaloneRelayFailure? = nil
    if onBoundRelay, let httpStatus {
      switch httpStatus {
      case 400:
        kind = .refused; tag = .routeRequired
      case 404:
        kind = .refused; tag = .unknownRoute
      case 421:
        kind = .unauthorized; tag = .originMismatch
      case 502:
        tag = .connectorOffline
      case 429:
        tag = .rateLimited
      case 300...399:
        kind = .refused; tag = .redirectForbidden
      default:
        break
      }
    }
    if tag == nil, onBoundRelay {
      if base.kind == .tls {
        kind = .refused
        tag = hasPin ? .pinMismatch : .tlsUntrusted
      } else if base.kind == .unauthorized {
        tag = .credentialRejected
      } else if base.kind == .refused, httpStatus == nil || httpStatus == 101 {
        kind = .refused
        tag = .pairingRejected
      }
    }
    guard tag != nil || onBoundRelay else { return base }
    return LinkFailure(
      kind: kind, detail: base.detail, origin: base.origin,
      httpStatus: httpStatus ?? base.httpStatus, relayFailure: base.relayFailure,
      cause: tag == nil ? base.cause : nil, standaloneFailure: tag)
  }

  public enum TransportDisplay: String, Sendable, Equatable {
    case udpDirect, quicDirect, webRTCDirect, tcpDirect, localNetwork, directWSS, personalRelayWSS, officialRelay, regionalRelay, notConnected
  }

  public static func transportDisplay(route: RouteDiagnostics, standaloneConfigured: Bool) -> TransportDisplay {
    guard let tier = route.tier else { return .notConnected }
    switch route.carrier {
    case "udp": return .udpDirect
    case "quic": return .quicDirect
    case "webrtc": return .webRTCDirect
    case "tcp": return .tcpDirect
    case "region": return standaloneConfigured ? .personalRelayWSS : .regionalRelay
    default:
      if tier == .relay { return standaloneConfigured ? .personalRelayWSS : .officialRelay }
      if tier == .lan { return .localNetwork }
      return .directWSS
    }
  }
}

public struct StandaloneRelayBinding: Sendable, Equatable, Hashable {
  public let provider: String
  public let publicOrigin: String
  public let routeId: String
  public let pin: String?
  public let lanHint: String?

  public init?(provider: String = StandaloneRelay.provider, publicOrigin: String, routeId: String, pin: String? = nil, lanHint: String? = nil) {
    guard provider == StandaloneRelay.provider,
          let normalizedOrigin = StandaloneRelay.normalizePublicOrigin(publicOrigin),
          StandaloneRelay.isValidRouteId(routeId) else { return nil }
    if let pin {
      guard StandaloneRelay.isValidPin(pin) else { return nil }
      guard let url = URL(string: normalizedOrigin),
            let host = url.host(percentEncoded: false),
            StandaloneRelay.isIPLiteralHost(host) else { return nil }
    }
    var normalizedLAN: String? = nil
    if let lanHint {
      guard let value = StandaloneRelay.normalizeLANHint(lanHint) else { return nil }
      normalizedLAN = value
    }
    self.provider = provider
    self.publicOrigin = normalizedOrigin
    self.routeId = routeId
    self.pin = pin
    self.lanHint = normalizedLAN
  }

  public var originURL: URL { URL(string: publicOrigin)! }
  public var lanURL: URL? { lanHint.flatMap(URL.init(string:)) }
  public var isIPOrigin: Bool {
    guard let host = originURL.host(percentEncoded: false) else { return false }
    return StandaloneRelay.isIPLiteralHost(host)
  }
  public var effectivePort: Int { originURL.port ?? 443 }
  public var ipHost: String? {
    guard let host = originURL.host(percentEncoded: false) else { return nil }
    return StandaloneRelay.canonicalIP(host)?.canonicalString
  }
  public func with(lanHint: String?) -> StandaloneRelayBinding {
    StandaloneRelayBinding(provider: provider, publicOrigin: publicOrigin, routeId: routeId, pin: pin, lanHint: lanHint)!
  }
  public func matchesSocketOrigin(_ url: URL) -> Bool {
    url.scheme?.lowercased() == "wss" && StandaloneRelay.publicOrigin(of: url) == publicOrigin
  }
}

public enum StandaloneBindingGroup: Sendable, Equatable {
  case absent
  case valid(StandaloneRelayBinding)
  case invalid

  public var binding: StandaloneRelayBinding? {
    if case .valid(let value) = self { return value }
    return nil
  }
  public var isInvalid: Bool { self == .invalid }
}

public enum PairingInputClassification: Sendable, Equatable {
  case standalone(BootstrapToken)
  case invalidStandalone(StandaloneRelayError)
  case other
}

extension BootstrapToken {
  // Classifies standalone-marked inputs strictly. Once any standalone marker appears,
  // malformed input returns invalidStandalone and never falls back to legacy parsing.
  public static func classifyPairingInput(_ raw: String) -> PairingInputClassification {
    let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { return .other }
    if let object = JSONValue.parse(text)?.objectValue {
      let markers: Set<String> = ["relay", "relayProvider", "route", "routeId", "pin", "relayPin", "publicOrigin"]
      if !Set(object.keys).isDisjoint(with: markers) {
        return .invalidStandalone(.malformedFragment)
      }
      return .other
    }
    guard let hashIndex = text.firstIndex(of: "#") else {
      // Standalone markers in a query without fragment are still rejected, never legacy-parsed.
      if let queryPart = queryPart(beforeFragment: text),
         !Set(rawFieldNames(queryPart)).isDisjoint(with: ["relay", "route", "pin"]) {
        return .invalidStandalone(.queryForbidden)
      }
      if text.contains("://") {
        // A wss URL carrying no fragment cannot carry standalone credentials anyway.
        return .other
      }
      return .other
    }
    let fragment = String(text[text.index(after: hashIndex)...])
    let beforeFragment = String(text[..<hashIndex])
    let fragmentRawNames = rawFieldNames(fragment)
    let queryRawNames = queryPart(beforeFragment: beforeFragment).map(rawFieldNames) ?? []
    let markers: Set<String> = ["relay", "route", "pin"]
    let marked = !Set(fragmentRawNames).isDisjoint(with: markers) || !Set(queryRawNames).isDisjoint(with: markers)
    guard marked else { return .other }
    do {
      return .standalone(try parseStrictStandaloneURL(text))
    } catch let error as StandaloneRelayError {
      return .invalidStandalone(error)
    } catch {
      return .invalidStandalone(.malformedFragment)
    }
  }

  private static func queryPart(beforeFragment text: String) -> String? {
    guard let q = text.firstIndex(of: "?") else { return nil }
    return String(text[text.index(after: q)...])
  }

  private static func rawFieldNames(_ encoded: String) -> [String] {
    encoded.split(separator: "&", omittingEmptySubsequences: false).map { segment in
      let rawKey = segment.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? String(segment)
      return lenientPercentDecodeKey(rawKey)
    }
  }

  // Decodes every valid %XX triplet independently; an invalid escape elsewhere in the key
  // never hides a percent-encoded "route" / "relay" / "pin" marker from classification.
  private static func lenientPercentDecodeKey(_ raw: String) -> String {
    let bytes = Array(raw.utf8)
    var out = [UInt8]()
    out.reserveCapacity(bytes.count)
    var i = 0
    while i < bytes.count {
      if bytes[i] == 37, i + 2 < bytes.count, let hi = hexValue(bytes[i + 1]), let lo = hexValue(bytes[i + 2]) {
        out.append((hi << 4) | lo)
        i += 3
      } else {
        out.append(bytes[i])
        i += 1
      }
    }
    return String(decoding: out, as: UTF8.self)
  }

  private static func decodeComponent(_ raw: String) throws -> String {
    guard !raw.contains("%") || validPercentEscapes(raw),
          let decoded = raw.removingPercentEncoding else { throw StandaloneRelayError.malformedFragment }
    return decoded
  }

  private static func validPercentEscapes(_ text: String) -> Bool {
    let chars = Array(text.utf8)
    var index = 0
    while index < chars.count {
      if chars[index] == 37 {
        guard index + 2 < chars.count,
              hexValue(chars[index + 1]) != nil, hexValue(chars[index + 2]) != nil else { return false }
        index += 3
      } else {
        index += 1
      }
    }
    return true
  }

  private static func hexValue(_ byte: UInt8) -> UInt8? {
    switch byte {
    case 48...57: return byte - 48
    case 65...70: return byte - 65 + 10
    case 97...102: return byte - 97 + 10
    default: return nil
    }
  }

  private static func parseStrictStandaloneURL(_ text: String) throws -> BootstrapToken {
    guard text.hasPrefix("wss://"),
          let schemeRange = text.range(of: "://"),
          let slashIndex = text[schemeRange.upperBound...].firstIndex(of: "/") else {
      throw StandaloneRelayError.invalidOrigin
    }
    let rawAuthority = String(text[schemeRange.upperBound..<slashIndex])
    guard let hashIndex = text.firstIndex(of: "#") else { throw StandaloneRelayError.missingField }
    let pathWithQuery = String(text[slashIndex..<hashIndex])
    guard pathWithQuery == ProtocolV1.wsPath, !pathWithQuery.contains("?") else {
      if pathWithQuery.contains("?") { throw StandaloneRelayError.queryForbidden }
      throw StandaloneRelayError.invalidOrigin
    }
    // Nothing after the fragment payload: fragment must run to end of string.
    guard text[hashIndex...].filter({ $0 == "#" }).count == 1 else { throw StandaloneRelayError.malformedFragment }
    guard let publicOrigin = StandaloneRelay.normalizePublicOrigin("wss://" + rawAuthority) else {
      if StandaloneRelay.isOfficialHost(String(rawAuthority.split(separator: ":").first ?? "")) {
        throw StandaloneRelayError.officialOriginForbidden
      }
      throw StandaloneRelayError.invalidOrigin
    }
    let fragment = String(text[text.index(after: hashIndex)...])
    guard !fragment.isEmpty else { throw StandaloneRelayError.missingField }
    let segments = fragment.split(separator: "&", omittingEmptySubsequences: false)
    var fields: [String: String] = [:]
    let allowed: Set<String> = ["token", "relay", "route", "pin", "lan"]
    for segment in segments {
      guard !segment.isEmpty else { throw StandaloneRelayError.malformedFragment }
      let pair = segment.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
      guard pair.count == 2 else { throw StandaloneRelayError.malformedFragment }
      let key = try decodeComponent(String(pair[0]))
      if pair[1].contains("=") {
        throw key == "route" ? StandaloneRelayError.invalidRoute : StandaloneRelayError.malformedFragment
      }
      let value = try decodeComponent(String(pair[1]))
      guard allowed.contains(key) else { throw StandaloneRelayError.unknownField }
      guard fields[key] == nil else { throw StandaloneRelayError.duplicateField }
      guard !value.isEmpty else { throw StandaloneRelayError.missingField }
      fields[key] = value
    }
    guard let relay = fields["relay"] else { throw StandaloneRelayError.missingField }
    guard relay == StandaloneRelay.provider else { throw StandaloneRelayError.unsupportedVersion }
    guard let token = fields["token"], let route = fields["route"] else { throw StandaloneRelayError.missingField }
    guard StandaloneRelay.isValidToken(token) else {
      throw StandaloneRelayError.invalidToken
    }
    guard StandaloneRelay.isValidRouteId(route) else {
      throw StandaloneRelayError.invalidRoute
    }
    guard let publicOriginURL = URL(string: publicOrigin) else { throw StandaloneRelayError.invalidOrigin }
    let pin = fields["pin"]
    if let pin {
      guard StandaloneRelay.isValidPin(pin) else { throw StandaloneRelayError.invalidPin }
      guard let host = publicOriginURL.host(percentEncoded: false),
            StandaloneRelay.isIPLiteralHost(host) else { throw StandaloneRelayError.pinRequiresIPOrigin }
    }
    var lanURL: URL? = nil
    if let lanRaw = fields["lan"] {
      guard let canonicalLAN = StandaloneRelay.normalizeLANHint(lanRaw) else { throw StandaloneRelayError.invalidLANHint }
      lanURL = URL(string: canonicalLAN)
    }
    return BootstrapToken(
      token: token, origin: publicOriginURL, relayOrigin: publicOriginURL,
      relayProvider: StandaloneRelay.provider, publicOrigin: publicOrigin,
      routeId: route, relayPin: pin, lanOrigin: lanURL)
  }
}

public extension BridgeConfiguration {
  // Single factory shared by main store, pool, shortcuts and roster probes. Never turns a
  // partial or unknown relay group into a legacy or official address.
  static func forHost(
    _ host: PairedHost, token: String? = nil, customStunServers: [StunEndpoint] = [],
    launched: URL? = nil
  ) -> BridgeConfiguration {
    switch host.standaloneGroup {
    case .valid(let rawBinding):
      let lan = host.standaloneLANOrigin
      let binding = rawBinding.with(lanHint: lan?.absoluteString)
      return BridgeConfiguration(
        origin: binding.originURL, token: token, lanOrigin: lan, pinnedOrigin: false,
        deviceID: host.deviceID.isEmpty ? nil : host.deviceID,
        hostPublicKey: host.hostPublicKey, hostIdentity: host.hostIdentity,
        customStunServers: customStunServers,
        standalone: binding, bindingBlocked: false)
    case .invalid:
      let placeholder = host.publicOrigin.flatMap { URL(string: $0) }
        ?? URL(string: "wss://standalone-binding.invalid")!
      return BridgeConfiguration(
        origin: placeholder, token: nil, lanOrigin: nil, pinnedOrigin: true,
        customStunServers: customStunServers,
        standalone: nil, bindingBlocked: true)
    case .absent:
      guard let stored = OriginFailover.normaliseOrigin(host.origin) else {
        return BridgeConfiguration(
          origin: URL(string: "wss://unusable-host-origin.invalid")!, token: nil,
          pinnedOrigin: true, customStunServers: customStunServers,
          standalone: nil, bindingBlocked: true)
      }
      let relay = host.relayOrigin.flatMap(OriginFailover.normaliseOrigin)
      let launchPick = launched.flatMap { LaunchCache.namesSameHost($0, stored) ? $0 : nil }
      let pair = OriginFailover.standard(stored: stored, relay: relay, launched: launchPick)
      return BridgeConfiguration(
        origin: pair.relay, token: token, lanOrigin: pair.lan, pinnedOrigin: pair.pinned,
        deviceID: host.deviceID.isEmpty ? nil : host.deviceID,
        hostPublicKey: host.hostPublicKey, hostIdentity: host.hostIdentity,
        customStunServers: customStunServers)
    }
  }
}

public extension SecureBridgeOptions {
  static func forHost(_ host: PairedHost) -> SecureBridgeOptions {
    SecureBridgeOptions(
      deviceID: host.deviceID.isEmpty ? nil : host.deviceID,
      hostPublicKey: host.hostPublicKey, hostIdentity: host.hostIdentity,
      securePinned: host.securePinned, autoDiscoverPairing: true)
  }
}
