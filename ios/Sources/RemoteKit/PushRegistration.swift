import Foundation

public enum PushRegistration {
  public enum Environment: String, Sendable, Equatable {
    case sandbox, production
  }
  public static var buildEnvironment: Environment {
    #if DEBUG
    return .sandbox
    #else
    return .production
    #endif
  }
  public static func supported(by capabilities: Set<String>) -> Bool { capabilities.contains(ProtocolV1.pushCapability) }
  public struct LiveActivityToken: Sendable, Equatable {
    public let activityId: String
    public let token: String
    public let sessionID: String
    public init?(activityId: String, token: String, sessionID: String) {
      let id = activityId.trimmingCharacters(in: .whitespacesAndNewlines)
      let hex = token.trimmingCharacters(in: .whitespacesAndNewlines)
      let session = sessionID.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !id.isEmpty, !hex.isEmpty, !session.isEmpty else { return nil }
      self.activityId = id; self.token = hex; self.sessionID = session
    }
    var payload: JSONValue {
      .object(["activityId": .string(activityId), "token": .string(token), "sessionId": .string(sessionID)])
    }
  }
  public struct Request: Sendable, Equatable {
    public let deviceToken: String
    public let environment: Environment
    public let bundle: String
    public let locale: String?
    public let liveActivityTokens: [LiveActivityToken]
    public let relayToken: String?
    public init?(
      deviceToken: String,
      environment: Environment,
      bundle: String,
      locale: String? = nil,
      liveActivityTokens: [LiveActivityToken] = [],
      relayToken: String? = nil
    ) {
      guard let token = Self.normalisedToken(deviceToken) else { return nil }
      let topic = bundle.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !topic.isEmpty else { return nil }
      let tag = locale?.trimmingCharacters(in: .whitespacesAndNewlines)
      let relay = relayToken?.trimmingCharacters(in: .whitespacesAndNewlines)
      self.deviceToken = token; self.environment = environment; self.bundle = topic
      self.locale = (tag?.isEmpty == false) ? tag : nil; self.liveActivityTokens = liveActivityTokens
      self.relayToken = (relay?.isEmpty == false) ? relay : nil
    }
    public init?(
      token: Data,
      environment: Environment,
      bundle: String,
      locale: String? = nil,
      liveActivityTokens: [LiveActivityToken] = [],
      relayToken: String? = nil
    ) {
      self.init(
        deviceToken: PushRegistration.hex(token),
        environment: environment,
        bundle: bundle,
        locale: locale,
        liveActivityTokens: liveActivityTokens,
        relayToken: relayToken)
    }
    public var payload: JSONValue {
      var body: [String: JSONValue] = [
        "deviceToken": .string(deviceToken), "environment": .string(environment.rawValue), "bundle": .string(bundle),
      ]
      if !liveActivityTokens.isEmpty { body["liveActivityTokens"] = .array(liveActivityTokens.map(\.payload)) }
      if let locale { body["locale"] = .string(locale) }
      if let relayToken { body["relayToken"] = .string(relayToken) }
      return .object(body)
    }
    private static func normalisedToken(_ raw: String) -> String? {
      let token = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
      guard token.count >= 2, token.count.isMultiple(of: 2), token.allSatisfy({ $0.isHexDigit }) else { return nil }
      return token
    }
  }
  public static func hex(_ token: Data) -> String { token.map { String(format: "%02x", $0) }.joined() }
  public enum Sink: Sendable, Equatable {
    case registered
    case notSent(Reason)
    case failed(code: String?, retryable: Bool)
    public enum Reason: String, Sendable, Equatable {
      case hostSilent, noLiveLink, invalidRequest
    }
  }
  public static func isRetryable(code: String?) -> Bool {
    guard let code else { return true }
    return code == ProtocolV1.Code.internalError
  }
  public static func retryDelaySeconds(afterFailedAttempt attempt: Int) -> Double {
    let step = min(max(attempt, 1), 6)
    return min(2 * pow(2, Double(step - 1)), 60)
  }
  public struct Ledger: Sendable, Equatable {
    public enum Decision: Sendable, Equatable {
      case send, join, skip
    }
    public private(set) var epoch: Int = 0
    private var registered: Request?
    private var inFlight: [Request] = []
    public init() {}
    @discardableResult
    public mutating func nextEpoch() -> Int {
      epoch += 1
      registered = nil
      inFlight.removeAll()
      return epoch
    }
    public mutating func begin(epoch: Int, request: Request) -> Decision {
      guard epoch == self.epoch else { return .send }
      if registered == request { return .skip }
      if inFlight.contains(request) { return .join }
      inFlight.append(request)
      return .send
    }
    @discardableResult
    public mutating func settle(epoch: Int, request: Request, outcome: Sink) -> Bool {
      guard epoch == self.epoch else { return false }
      inFlight.removeAll { $0 == request }
      switch outcome {
      case .registered: registered = request
      case .failed, .notSent: break
      }
      return true
    }
  }
}

// MARK: - Device-level bridge push preferences
public enum PushPreferencesWire {
  public static let maxMutedSessions = 512
  public static let maxSessionIDCharacters = 200

  public static func cleanMutedSessions(_ ids: Set<String>) -> [String] {
    let cleaned = ids.compactMap { raw -> String? in
      let value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !value.isEmpty, value.count <= maxSessionIDCharacters else { return nil }
      let bad = value.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) }
      return bad ? nil : value
    }
    return Array(Set(cleaned).sorted().prefix(maxMutedSessions))
  }

  public static func payload(
    _ preferences: NotificationPreferences,
    timeZone: String? = TimeZone.current.identifier
  ) -> JSONValue {
    var body: [String: JSONValue] = [
      "tier": .string(preferences.tier.rawValue),
      "mutedSessions": .array(cleanMutedSessions(preferences.mutedSessionIDs).map { .string($0) }),
      "quietHours": .object([
        "enabled": .bool(preferences.quietHours.isEnabled),
        "startMinute": .int(preferences.quietHours.startMinute),
        "endMinute": .int(preferences.quietHours.endMinute),
      ]),
    ]
    if let zone = cleanTimeZone(timeZone) { body["timeZone"] = .string(zone) }
    return .object(body)
  }

  public static func requestPayload(
    _ preferences: NotificationPreferences,
    timeZone: String? = TimeZone.current.identifier
  ) -> JSONValue { payload(preferences, timeZone: timeZone) }

  public static func signature(
    _ preferences: NotificationPreferences,
    timeZone: String? = TimeZone.current.identifier
  ) -> String {
    guard let data = try? payload(preferences, timeZone: timeZone).encodeUTF8(sortedKeys: true) else { return "" }
    return String(decoding: data, as: UTF8.self)
  }

  public static func parsePreferences(_ body: JSONValue) -> NotificationPreferences? {
    let source = body["preferences"] ?? body
    guard let tierRaw = source["tier"]?.stringValue, let tier = NotificationPreferences.Tier(rawValue: tierRaw) else { return nil }
    let rawMuted = source["mutedSessions"]?.arrayValue?.compactMap { $0.stringValue } ?? []
    let muted = Set(cleanMutedSessions(Set(rawMuted)))
    let quietObject = source["quietHours"]?.objectValue
    let enabled = quietObject?["enabled"]?.boolValue ?? quietObject?["isEnabled"]?.boolValue ?? false
    let start = quietObject?["startMinute"]?.intValue ?? 22 * 60
    let end = quietObject?["endMinute"]?.intValue ?? 7 * 60
    let quiet = NotificationPreferences.QuietHours(isEnabled: enabled, startMinute: start, endMinute: end)
    return NotificationPreferences(tier: tier, mutedSessionIDs: muted, quietHours: quiet)
  }

  private static func cleanTimeZone(_ raw: String?) -> String? {
    guard let value = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty, value.count <= 100 else { return nil }
    guard !value.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) else { return nil }
    return value
  }
}

public enum PushPreferencesSyncOutcome: Equatable, Sendable {
  case synced(NotificationPreferences), unsupported, failed(code: String?, message: String)
}

public enum PushPreferencesSync {
  public static func send(
    transport: any OpsTransport,
    preferences: NotificationPreferences,
    timeZone: String? = TimeZone.current.identifier
  ) async -> PushPreferencesSyncOutcome {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(ProtocolV1.pushPrefsCapability) {
      return .unsupported
    }
    do {
      let body = try await transport.opsRequest(
        ProtocolV1.Method.pushPrefs,
        payload: PushPreferencesWire.requestPayload(preferences, timeZone: timeZone))
      guard let parsed = PushPreferencesWire.parsePreferences(body) else {
        return .failed(code: nil, message: "push.prefs answered an unreadable preferences body")
      }
      return .synced(parsed)
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap() { return .unsupported }
      return .failed(code: info.code, message: info.message)
    }
  }
}

public struct HostPushRegistrationStatus: Sendable, Equatable, Identifiable {
  public enum State: String, Sendable, Equatable {
    case pending, registered, unsupported, offline, failed
  }
  public let hostID: String
  public var state: State
  public var preferencesSynced: Bool
  public var detail: String?
  public var id: String { hostID }
  public init(hostID: String, state: State, preferencesSynced: Bool = false, detail: String? = nil) {
    self.hostID = hostID; self.state = state; self.preferencesSynced = preferencesSynced; self.detail = detail
  }
}
