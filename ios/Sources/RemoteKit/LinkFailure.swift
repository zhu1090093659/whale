import Foundation

public struct LinkFailure: Sendable, Equatable {
  public enum Kind: String, Sendable, Equatable, CaseIterable {
    case dns, unreachable, routeMissing, upgradeRejected, tls, unauthorized, refused, unknown
    public var isAddressFault: Bool {
      switch self {
      case .dns, .unreachable, .routeMissing, .upgradeRejected, .tls: return true
      case .unauthorized, .refused, .unknown: return false
      }
    }
  }
  public enum Cause: String, Sendable, Equatable, CaseIterable {
    case certificateRefused = "certificate-refused"
    case handshakeInterrupted = "handshake-interrupted"
    case credentialUnpaired = "credential-unpaired"
    case credentialRejected = "credential-rejected"
  }
  public let kind: Kind
  public let detail: String
  public let origin: URL?
  public let httpStatus: Int?
  public let relayFailure: RelayFailure?
  public let cause: Cause?
  public let standaloneFailure: StandaloneRelayFailure?
  public init(
    kind: Kind,
    detail: String,
    origin: URL? = nil,
    httpStatus: Int? = nil,
    relayFailure: RelayFailure? = nil,
    cause: Cause? = nil,
    standaloneFailure: StandaloneRelayFailure? = nil
  ) {
    self.kind = kind; self.detail = detail; self.origin = origin; self.httpStatus = httpStatus
    self.relayFailure = relayFailure; self.cause = cause; self.standaloneFailure = standaloneFailure
  }
  public var summary: String {
    let where_ = origin?.absoluteString ?? "unknown address"
    let status = httpStatus.map { " http=\($0)" } ?? ""
    let qualifier = cause.map { "/\($0.rawValue)" } ?? ""
    return "\(kind.rawValue)\(qualifier) \(where_)\(status): \(detail)"
  }
  public var isRetryableInterruption: Bool { relayFailure?.disposition == .reconnectNow }
  /// Only an actual HTTP response can identify the gateway. Do not infer it from peer text.
  public var gatewayStatus: Int? {
    guard kind == .upgradeRejected || kind == .unreachable || kind == .unknown,
          relayFailure?.disposition != .fatal, let httpStatus else { return nil }
    switch httpStatus {
    case 502, 503, 504, 520...524, 530: return httpStatus
    default: return nil
    }
  }
  public var sentence: String {
    if let standaloneFailure { return standaloneFailure.sentence }
    if let gatewayStatus {
      return String(format: NSLocalizedString(
        "The gateway could not connect (HTTP %lld). Check that the host is online and its relay is connected, then try again.",
        comment: ""), Int64(gatewayStatus))
    }
    switch kind {
    case .dns: return "The host address didn't resolve. Check the address, then try again."
    case .unreachable: return "The host didn't answer. If this is the Mac's LAN address, join the Mac's network."
    case .routeMissing: return "Something else is answering at this address. Check that it points to the bridge."
    case .upgradeRejected: return "This address answered, but not as a bridge. Check that it points to the bridge."
    case .tls:
      switch cause {
      case .some(.certificateRefused):
        return "The secure connection to the host failed on its certificate. If a VPN or proxy node is on, turn it off and try again; otherwise the host's certificate is the thing to renew."
      case .some(.handshakeInterrupted):
        return "The secure connection to the host broke off mid-handshake. Turn off any VPN or proxy node, then try again."
      case _:
        return "The secure connection to the host failed. Turn off any VPN or proxy node, then try again; if it still fails, the host's certificate is the problem."
      }
    case .unauthorized:
      if cause == .credentialUnpaired { return "This phone isn't paired with this host. Pair it again." }
      return "The host no longer accepts this phone. Pair this phone again."
    case .refused: return "The host refused the connection"
    case .unknown: return "Couldn't connect to the host"
    }
  }
}

extension LinkFailure {
  public static func classify(
    _ error: any Error,
    httpStatus: Int? = nil,
    origin: URL? = nil,
    socketError: (any Error)? = nil,
    relayFailure: RelayFailure? = nil
  ) -> LinkFailure {
    let base = make(from: error, httpStatus: httpStatus, origin: origin, socketError: socketError)
    guard let relayFailure else { return base }
    return LinkFailure(
      kind: base.kind,
      detail: base.detail,
      origin: base.origin,
      httpStatus: base.httpStatus,
      relayFailure: relayFailure,
      cause: base.cause,
      standaloneFailure: base.standaloneFailure)
  }
  private static func make(
    from error: any Error,
    httpStatus: Int?,
    origin: URL?,
    socketError: (any Error)?
  ) -> LinkFailure {
    if let aead = error as? BridgeAeadError {
      return LinkFailure(
        kind: .refused,
        detail: "\(aead.refusalCode): \(aead.errorDescription ?? "AEAD failure")",
        origin: origin,
        httpStatus: httpStatus)
    }
    if let request = error as? BridgeRequestFailure {
      if let refusal = request.bridgeFailure {
        let kind: Kind = isAuthorizationCode(refusal.code) ? .unauthorized : .refused
        return LinkFailure(
          kind: kind,
          detail: "\(refusal.code): \(refusal.message)",
          origin: origin,
          httpStatus: httpStatus,
          cause: cause(forRefusalCode: refusal.code))
      }
      switch request {
      case .timeout(let method):
        return naming(
          .unreachable,
          detail: "\(method) timed out",
          socketError: socketError,
          httpStatus: httpStatus,
          origin: origin)
      case .disconnected(let method):
        if let httpStatus, httpStatus != 101 {
          return LinkFailure(
            kind: kind(forHTTPStatus: httpStatus),
            detail: "WebSocket upgrade failed with HTTP \(httpStatus) during \(method)",
            origin: origin,
            httpStatus: httpStatus)
        }
        return naming(
          .unreachable,
          detail: "\(method) was cut off by a dropped connection",
          socketError: socketError,
          httpStatus: httpStatus,
          origin: origin)
      case .notConnected:
        return LinkFailure(
          kind: .unknown,
          detail: "no socket to write to",
          origin: origin,
          httpStatus: httpStatus)
      case .refused: return LinkFailure(kind: .refused, detail: request.localizedDescription, origin: origin)
      }
    }
    if let client = error as? BridgeClientError {
      switch client {
      case .upgradeRejected(let status):
        return LinkFailure(
          kind: kind(forHTTPStatus: httpStatus ?? status),
          detail: client.localizedDescription,
          origin: origin,
          httpStatus: httpStatus ?? status)
      case .disconnected:
        return naming(
          .unreachable,
          detail: client.localizedDescription,
          socketError: socketError,
          httpStatus: httpStatus,
          origin: origin)
      case .aeadFailed(let detail):
        return LinkFailure(kind: .refused, detail: detail, origin: origin, httpStatus: httpStatus)
      }
    }
    if let urlError = error as? URLError {
      let statusPrefix = httpStatus.flatMap { $0 != 101 ? "HTTP \($0): " : nil } ?? ""
      return LinkFailure(
        kind: kind(forURLError: urlError, httpStatus: httpStatus),
        detail: statusPrefix + urlError.localizedDescription,
        origin: origin,
        httpStatus: httpStatus,
        cause: cause(forURLError: urlError))
    }
    if let httpStatus {
      return LinkFailure(
        kind: kind(forHTTPStatus: httpStatus),
        detail: error.localizedDescription,
        origin: origin,
        httpStatus: httpStatus)
    }
    return LinkFailure(kind: .unknown, detail: error.localizedDescription, origin: origin)
  }
  private static func naming(
    _ fallback: Kind,
    detail: String,
    socketError: (any Error)?,
    httpStatus: Int?,
    origin: URL?
  ) -> LinkFailure {
    let summary = LinkFailure(
      kind: fallback, detail: detail, origin: origin, httpStatus: httpStatus)
    guard let socketError else { return summary }
    let named = make(from: socketError, httpStatus: httpStatus, origin: origin, socketError: nil)
    if socketError is BridgeAeadError || socketError is BridgeRequestFailure { return named }
    guard named.kind != .unknown else { return summary }
    return LinkFailure(
      kind: named.kind,
      detail: "\(detail): \(named.detail)",
      origin: origin,
      httpStatus: httpStatus,
      cause: named.cause)
  }
  static func isAuthorizationCode(_ code: String) -> Bool {
    code == ProtocolV1.Code.unpaired || code == ProtocolV1.Code.tokenInvalid
  }
  static func cause(forRefusalCode code: String) -> Cause? {
    switch code {
    case ProtocolV1.Code.unpaired: return .credentialUnpaired
    case ProtocolV1.Code.tokenInvalid: return .credentialRejected
    default: return nil
    }
  }
  static func cause(forURLError error: URLError) -> Cause? {
    switch error.code {
    case .serverCertificateUntrusted, .serverCertificateHasBadDate,
         .serverCertificateNotYetValid, .serverCertificateHasUnknownRoot:
      return .certificateRefused
    case .secureConnectionFailed, .clientCertificateRejected, .clientCertificateRequired: return .handshakeInterrupted
    default: return nil
    }
  }
  static func kind(forHTTPStatus status: Int) -> Kind {
    switch status {
    case 401, 403: return .unauthorized
    case 404, 410: return .routeMissing
    case 101: return .unknown
    default: return .upgradeRejected
    }
  }
  static func kind(forURLError error: URLError, httpStatus: Int?) -> Kind {
    switch error.code {
    case .cannotFindHost, .dnsLookupFailed: return .dns
    case .cannotConnectToHost, .networkConnectionLost, .notConnectedToInternet, .timedOut,
         .dataNotAllowed, .internationalRoamingOff, .callIsActive, .resourceUnavailable,
         .cannotLoadFromNetwork, .backgroundSessionWasDisconnected:
      return .unreachable
    case .secureConnectionFailed, .serverCertificateUntrusted, .serverCertificateHasBadDate,
         .serverCertificateNotYetValid, .serverCertificateHasUnknownRoot,
         .clientCertificateRejected, .clientCertificateRequired,
         .appTransportSecurityRequiresSecureConnection:
      return .tls
    case .badServerResponse: return httpStatus.map { kind(forHTTPStatus: $0) } ?? .upgradeRejected
    default: return httpStatus.map { kind(forHTTPStatus: $0) } ?? .unknown
    }
  }
}
