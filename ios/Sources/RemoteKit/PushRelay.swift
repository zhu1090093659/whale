import CryptoKit
import Foundation

public enum PushRelay {
  public struct Registration: Encodable, Sendable, Equatable {
    public let deviceToken: String
    public let environment: PushRegistration.Environment
    public let bundle: String
    public let fingerprint: String
    public let liveActivities: [PushRegistration.LiveActivityToken]
    public static let platform = "ios"
    public init?(
      deviceToken: String,
      environment: PushRegistration.Environment,
      bundle: String,
      fingerprint: String,
      liveActivities: [PushRegistration.LiveActivityToken] = []
    ) {
      guard let token = Self.hex(deviceToken), let print = Self.hex(fingerprint) else { return nil }
      let topic = bundle.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !topic.isEmpty else { return nil }
      self.deviceToken = token; self.environment = environment; self.bundle = topic; self.fingerprint = print
      self.liveActivities = liveActivities
    }
    private enum CodingKeys: String, CodingKey {
      case deviceToken, environment, bundle, platform, fingerprint, liveActivities
    }
    private struct Activity: Encodable {
      let activityId: String
      let token: String
      let sessionId: String
    }
    public func encode(to encoder: any Encoder) throws {
      var box = encoder.container(keyedBy: CodingKeys.self)
      try box.encode(deviceToken, forKey: .deviceToken)
      try box.encode(environment.rawValue, forKey: .environment)
      try box.encode(bundle, forKey: .bundle)
      try box.encode(Self.platform, forKey: .platform)
      try box.encode(fingerprint, forKey: .fingerprint)
      if !liveActivities.isEmpty {
        try box.encode(liveActivities.map {
          Activity(activityId: $0.activityId, token: $0.token, sessionId: $0.sessionID)
        }, forKey: .liveActivities)
      }
    }
    private static func hex(_ raw: String) -> String? {
      let text = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
      guard !text.isEmpty, text.count.isMultiple(of: 2), text.allSatisfy({ $0.isHexDigit }) else { return nil }
      return text
    }
  }
  public struct Ticket: Decodable, Sendable, Equatable {
    public let relayToken: String
    public let expiresAt: Date
    private enum CodingKeys: String, CodingKey {
      case relayToken, expiresAt
    }
    public init(from decoder: any Decoder) throws {
      let box = try decoder.container(keyedBy: CodingKeys.self)
      relayToken = try box.decode(String.self, forKey: .relayToken)
      expiresAt = Date(timeIntervalSince1970: try box.decode(Double.self, forKey: .expiresAt) / 1000)
    }
  }
  public enum Outcome: Sendable, Equatable {
    case registered(expiresAt: Date)
    case reused(expiresAt: Date)
    case noSession
    case failed(String)
  }
  public static func fingerprint(spki: Data) -> String { PushRegistration.hex(Data(SHA256.hash(data: spki))) }
}
