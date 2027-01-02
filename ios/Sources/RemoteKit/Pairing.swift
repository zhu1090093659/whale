import Foundation

public struct PairingOutcome: Sendable, Equatable {
  public let deviceToken: String
  public let deviceID: String
  public let signerKind: DeviceSignerKind
}

public enum NonceEncoding: String, Sendable, CaseIterable {
  case base64url, utf8
  public func bytes(of nonce: String) -> Data? {
    switch self {
    case .base64url: return Base64URL.decode(nonce)
    case .utf8: return Data(nonce.utf8)
    }
  }
}

public enum PairingError: Error, Sendable, LocalizedError {
  case emptyToken, nonceMissing
  case nonceUndecodable(String)
  case rejected(BridgeFailure)
  public var errorDescription: String? {
    switch self {
    case .emptyToken: "no bootstrap token was given"
    case .nonceMissing: "pair.begin answered without a nonce"
    case .nonceUndecodable(let text): "the nonce is not \(text) text"
    case .rejected(let failure): failure.errorDescription
    }
  }
}

public enum PairingService {
  public static func pair(
    client: BridgeClient,
    bootstrapToken: String,
    signer: any DeviceSigner,
    log: EventLog,
    nonceEncoding: NonceEncoding = .base64url
  ) async throws -> PairingOutcome {
    let token = bootstrapToken.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !token.isEmpty else { throw PairingError.emptyToken }
    let beginStart = Date()
    let begun = try await call(client, method: ProtocolV1.Method.pairBegin, payload: ["token": .string(token)])
    let beginMilliseconds = Date().timeIntervalSince(beginStart) * 1000
    guard let nonce = begun["nonce"]?.stringValue, !nonce.isEmpty else { throw PairingError.nonceMissing }
    log.write("PAIR", String(format: "pair.begin ok in %.0fms nonce=%d chars", beginMilliseconds, nonce.count))
    guard let message = nonceEncoding.bytes(of: nonce) else {
      throw PairingError.nonceUndecodable(nonceEncoding.rawValue)
    }
    let spki = try signer.publicKeySPKI()
    let signature = try signer.sign(message)
    log.write("PAIR", "signed \(message.count) nonce bytes (\(nonceEncoding.rawValue)) with \(signer.kind.rawValue), signature=\(signature.count)B spki=\(spki.count)B")
    let finishStart = Date()
    let finished = try await call(client, method: ProtocolV1.Method.pairFinish, payload: [
      "devicePubKey": .string(Base64URL.encode(spki)), "signature": .string(Base64URL.encode(signature)),
    ])
    let finishMilliseconds = Date().timeIntervalSince(finishStart) * 1000
    guard let deviceToken = finished["deviceToken"]?.stringValue, !deviceToken.isEmpty else {
      throw PairingError.rejected(BridgeFailure(
        code: ProtocolV1.Code.internalError, message: "pair.finish answered without a device token"
      ))
    }
    let deviceID = finished["deviceId"]?.stringValue ?? "unknown"
    log.write("PAIR", String(format: "pair.finish ok in %.0fms deviceId=%@ total=%.0fms",
      finishMilliseconds, deviceID, beginMilliseconds + finishMilliseconds))
    return PairingOutcome(deviceToken: deviceToken, deviceID: deviceID, signerKind: signer.kind)
  }
  private static func call(_ client: BridgeClient, method: String, payload: JSONValue) async throws -> JSONValue {
    do { return try await client.request(method, payload: payload) } catch let failure as BridgeRequestFailure {
      if let bridge = failure.bridgeFailure { throw PairingError.rejected(bridge) }
      throw failure
    }
  }
}

public struct BootstrapToken: Sendable, Equatable {
  public let token: String
  public let origin: URL?
  public let relayOrigin: URL?
  public let relayProvider: String?
  public let publicOrigin: String?
  public let routeId: String?
  public let relayPin: String?
  public let lanOrigin: URL?
  public init(
    token: String, origin: URL? = nil, relayOrigin: URL? = nil,
    relayProvider: String? = nil, publicOrigin: String? = nil,
    routeId: String? = nil, relayPin: String? = nil, lanOrigin: URL? = nil
  ) {
    self.token = token; self.origin = origin; self.relayOrigin = relayOrigin
    self.relayProvider = relayProvider; self.publicOrigin = publicOrigin
    self.routeId = routeId; self.relayPin = relayPin; self.lanOrigin = lanOrigin
  }
  public var standaloneBinding: StandaloneRelayBinding? {
    guard relayProvider == StandaloneRelay.provider,
          let publicOrigin, let routeId else { return nil }
    return StandaloneRelayBinding(
      provider: relayProvider!, publicOrigin: publicOrigin,
      routeId: routeId, pin: relayPin, lanHint: lanOrigin?.absoluteString)
  }
  public static func parse(_ raw: String) -> BootstrapToken? {
    let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { return nil }
    switch classifyPairingInput(text) {
    case .standalone(let parsed): return parsed
    case .invalidStandalone: return nil
    case .other: break
    }
    if let object = JSONValue.parse(text), let token = object["token"]?.stringValue, !token.isEmpty {
      let dial = object["url"]?.stringValue.flatMap(origin(of:))
      let relay = object["origin"]?.stringValue.flatMap(origin(of:))
      if let dial { return BootstrapToken(token: token, origin: dial, relayOrigin: relay) }
      return BootstrapToken(token: token, origin: relay)
    }
    if let url = URL(string: text), let scheme = url.scheme?.lowercased(),
       ["ws", "wss", "http", "https"].contains(scheme) {
      if let port = url.port, !(1...65535).contains(port) { return nil }
      let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
      if let token = components?.queryItems?.first(where: { $0.name == "token" && !($0.value ?? "").isEmpty })?.value {
        return BootstrapToken(token: token, origin: origin(of: text))
      }
      if let fragment = components?.percentEncodedFragment, !fragment.isEmpty {
        for field in fragment.split(separator: "&", omittingEmptySubsequences: true) {
          let pair = field.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
          guard pair.count == 2, pair[0] == "token" else { continue }
          let rawValue = String(pair[1])
          let value = rawValue.removingPercentEncoding ?? rawValue
          guard !value.isEmpty else { continue }
          let primary = origin(of: text)
          if scheme == "wss", let primary, BridgeClient.isPublicAEADOrigin(primary), url.user == nil,
             let field = fragment.split(separator: "&").first(where: { $0.hasPrefix("lan=") }),
             let rawLAN = String(field.dropFirst(4)).removingPercentEncoding,
             let direct = URL(string: rawLAN), let host = direct.host, let port = direct.port,
             (1...65535).contains(port), let ip = IPAddressInfo.parseAddress(host: host), ip.isIPv4, ip.isLANRange,
             rawLAN == "ws://\(ip.canonicalString):\(port)" {
            return BootstrapToken(token: value, origin: direct, relayOrigin: primary)
          }
          return BootstrapToken(token: value, origin: primary)
        }
      }
      return nil
    }
    // Never treat a malformed scheme:// URL or JSON-looking blob as a bare token.
    guard !text.contains("://"), !text.hasPrefix("{"), !text.hasPrefix("["),
          !text.contains(where: \.isWhitespace) else { return nil }
    return BootstrapToken(token: text)
  }
  private static func origin(of text: String) -> URL? {
    guard let url = URL(string: text),
          let scheme = url.scheme?.lowercased(),
          ["ws", "wss", "http", "https"].contains(scheme),
          let host = url.host(percentEncoded: false), !host.isEmpty
    else { return nil }
    var components = URLComponents()
    components.scheme = scheme; components.host = host; components.port = url.port
    guard let origin = components.url else { return nil }
    return origin
  }
}
