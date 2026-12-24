import Foundation

public struct UISurface: Codable, Sendable, Equatable {
  public enum State: String, Codable, Sendable, Equatable {
    case open, settled
  }
  public var sessionId: String
  public var callId: String
  public var state: UISurface.State
  public var title: String?
  public var html: String
  public var height: Double?
  public var expiresAt: Date?
  public init(
    sessionId: String,
    callId: String,
    state: State,
    title: String? = nil,
    html: String,
    height: Double? = nil,
    expiresAt: Date? = nil
  ) {
    self.sessionId = sessionId; self.callId = callId; self.state = state; self.title = title; self.html = html
    self.height = height; self.expiresAt = expiresAt
  }
  public var key: String { "\(sessionId)/\(callId)" }
}

public enum UISurfaces {
  public static let listRequest: JSONValue = .object([:])
  public static func parseRequest(_ payload: JSONValue) -> UISurface? {
    guard let sessionId = nonEmpty(payload["sessionId"]?.stringValue),
          let callId = nonEmpty(payload["callId"]?.stringValue)
    else { return nil }
    guard let rawState = payload["state"]?.stringValue,
          let state = UISurface.State(rawValue: rawState)
    else { return nil }
    return UISurface(
      sessionId: sessionId,
      callId: callId,
      state: state,
      title: nonEmpty(payload["title"]?.stringValue),
      html: payload["html"]?.stringValue ?? "",
      height: payload["height"]?.doubleValue,
      expiresAt: payload["expiresAt"]?.doubleValue.map { Date(timeIntervalSince1970: $0 / 1000) }
    )
  }
  public struct PendingRow: Sendable, Equatable {
    public let surface: UISurface
    public let payload: JSONValue
    public init(surface: UISurface, payload: JSONValue) { self.surface = surface; self.payload = payload }
  }
  public struct PendingList: Sendable, Equatable {
    public let rows: [PendingRow]
    public let complete: Bool
    public let unreadable: Int
    public init(rows: [PendingRow], complete: Bool, unreadable: Int) {
      self.rows = rows; self.complete = complete; self.unreadable = unreadable
    }
    public var isUsableForReconciliation: Bool { complete && unreadable == 0 }
    public var keys: Set<String> { Set(rows.map(\.surface.key)) }
  }
  public static func parseList(_ answer: JSONValue) -> PendingList? {
    guard let array = answer["cards"]?.arrayValue else { return nil }
    var rows: [PendingRow] = []
    var unreadable = 0
    var seen: Set<String> = []
    for value in array {
      guard let payload = value["payload"],
            let surface = parseRequest(payload),
            surface.state != .settled,
            seen.insert(surface.key).inserted
      else { unreadable += 1; continue }
      if let key = nonEmpty(value["key"]?.stringValue), key != surface.key {
        unreadable += 1
        continue
      }
      if let session = nonEmpty(value["sessionId"]?.stringValue), session != surface.sessionId {
        unreadable += 1
        continue
      }
      rows.append(PendingRow(surface: surface, payload: payload))
    }
    return PendingList(rows: rows, complete: answer["complete"]?.boolValue ?? false, unreadable: unreadable)
  }
  public static func eventRequest(
    sessionId: String,
    callId: String,
    type: String,
    payload: JSONValue?
  ) -> JSONValue {
    var event: [String: JSONValue] = ["type": .string(type)]
    if let payload { event["payload"] = payload }
    return .object(["sessionId": .string(sessionId), "callId": .string(callId), "event": .object(event)])
  }
  public static func isNoLongerLive(_ error: any Error) -> Bool {
    guard let failure = error as? BridgeRequestFailure,
          let bridge = failure.bridgeFailure
    else { return false }
    return bridge.code == ProtocolV1.Code.uiUnknown
  }
  private static func nonEmpty(_ value: String?) -> String? {
    guard let value, !value.isEmpty else { return nil }
    return value
  }
}
