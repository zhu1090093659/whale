import Foundation

public struct WireAnswer: Sendable, Equatable {
  public let payload: JSONValue
  public let bytes: Int
  public init(payload: JSONValue, bytes: Int) { self.payload = payload; self.bytes = bytes }
}

public struct DeltaFrame: Sendable, Equatable {
  public enum Mode: String, Sendable, Equatable {
    case reset, delta
  }
  public let mode: Mode
  public let token: String
  public let revision: Int?
  public init(mode: Mode, token: String, revision: Int? = nil) {
    self.mode = mode; self.token = token; self.revision = revision
  }
  public static func parse(_ payload: JSONValue) -> DeltaFrame {
    DeltaFrame(
      mode: payload["mode"]?.stringValue == Mode.delta.rawValue ? .delta : .reset,
      token: payload["token"]?.stringValue ?? "", revision: payload["revision"]?.intValue
    )
  }
}

public struct RosterAnswer: Sendable, Equatable {
  public enum Body: Sendable, Equatable {
    case reset([RemoteSession])
    case delta(changed: [RemoteSession], removed: [String])
  }
  public let frame: DeltaFrame
  public let body: Body
  public init(frame: DeltaFrame, body: Body) { self.frame = frame; self.body = body }
  public static func parse(_ payload: JSONValue) -> RosterAnswer {
    let frame = DeltaFrame.parse(payload)
    switch frame.mode {
    case .reset: return RosterAnswer(frame: frame, body: .reset(RemoteSession.list(from: payload)))
    case .delta:
      return RosterAnswer(frame: frame, body: .delta(
        changed: RemoteSession.rows(in: payload["changed"]), removed: DeltaFrame.removedIDs(payload)
      ))
    }
  }
}

public struct BoardDelta: Sendable, Equatable {
  public let revision: Int?
  public let changed: [BoardTask]
  public let removed: [String]
  public init(revision: Int?, changed: [BoardTask], removed: [String]) {
    self.revision = revision; self.changed = changed; self.removed = removed
  }
}

public struct BoardAnswer: Sendable, Equatable {
  public enum Body: Sendable, Equatable {
    case reset(BoardSnapshot)
    case delta(BoardDelta)
  }
  public let frame: DeltaFrame
  public let body: Body
  public init(frame: DeltaFrame, body: Body) { self.frame = frame; self.body = body }
  public static func parse(_ payload: JSONValue) -> BoardAnswer? {
    let frame = DeltaFrame.parse(payload)
    switch frame.mode {
    case .reset:
      guard let snapshot = BoardAnswer.resetSnapshot(payload) else { return nil }
      return BoardAnswer(frame: frame, body: .reset(snapshot))
    case .delta:
      return BoardAnswer(frame: frame, body: .delta(BoardDelta(
        revision: frame.revision, changed: (payload["changed"]?.arrayValue ?? []).compactMap(BoardTask.parse),
        removed: DeltaFrame.removedIDs(payload)
      )))
    }
  }
  static func resetSnapshot(_ payload: JSONValue) -> BoardSnapshot? {
    if let snapshot = BoardSnapshot.parseResponse(payload) { return snapshot }
    guard let revision = payload["revision"]?.intValue else { return nil }
    return BoardSnapshot(revision: revision, tasks: (payload["tasks"]?.arrayValue ?? []).compactMap(BoardTask.parse))
  }
}

extension DeltaFrame {
  static func removedIDs(_ payload: JSONValue) -> [String] {
    (payload["removed"]?.arrayValue ?? []).compactMap(\.stringValue)
  }
}

public struct WireRows: Sendable, Equatable {
  private var byID: [String: JSONValue]
  public init(_ rows: [JSONValue]) {
    var byID: [String: JSONValue] = [:]
    for row in rows {
      guard let id = row["id"]?.stringValue, !id.isEmpty, byID[id] == nil else { continue }
      byID[id] = row
    }
    self.byID = byID
  }
  public mutating func fold(changed: [JSONValue], removed: [String]) {
    // CE-17 / RK-11: first-wins on duplicate IDs in changed, and removed uniformly wins over changed ∩ removed.
    var seenChanged: Set<String> = []
    for row in changed {
      guard let id = row["id"]?.stringValue, !id.isEmpty, seenChanged.insert(id).inserted else { continue }
      byID[id] = row
    }
    for id in removed { byID.removeValue(forKey: id) }
  }
  public func array(ordered ids: [String]) -> [JSONValue]? {
    var rows: [JSONValue] = []
    rows.reserveCapacity(ids.count)
    for id in ids {
      guard let row = byID[id] else { return nil }
      rows.append(row)
    }
    return rows
  }
}

public enum DeltaLog {
  public static func action(
    _ method: String,
    base: String,
    frame: DeltaFrame,
    counts: String,
    bytes: Int,
    milliseconds: Double,
    tail: String
  ) -> String {
    String(
      format: "%@ (%@) -> mode=%@ %@, %dB in %.0fms; %@",
      method, base, frame.mode.rawValue, counts, bytes, milliseconds, tail
    )
  }
  public static func base(_ since: String?) -> String { (since?.isEmpty == false) ? "since" : "no base" }
}

public protocol SessionListTransport: Sendable {
  func sessionList(since: String?) async throws -> WireAnswer
}

extension BridgeClient: SessionListTransport {}

enum SincePayload {
  static func make(_ token: String?) -> JSONValue {
    guard let token, !token.isEmpty else { return .object([:]) }
    return .object(["since": .string(token)])
  }
}
