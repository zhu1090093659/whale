import Foundation

// MARK: - Events
public enum TeamHubEventName: String, Sendable, Equatable, CaseIterable {
  case issueCreated = "issue.created"
  case issueUpdated = "issue.updated"
  case issueStatusChanged = "issue.status_changed"
  case issueClaimed = "issue.claimed"
  case issueRework = "issue.rework"
  case commentCreated = "comment.created"
  case commentMentioned = "comment.mentioned"
  case questionCreated = "question.created"
  case questionAnswered = "question.answered"
  case questionExpired = "question.expired"
  case questionWithdrawn = "question.withdrawn"
  case hostStatusChanged = "host.status_changed"
}

public struct TeamHubEvent: Equatable, Sendable {
  public let name: TeamHubEventName?
  public let rawName: String
  public let seq: Int
  public let payload: JSONValue
  public let timestampMilliseconds: Int
  public init(name: TeamHubEventName?, rawName: String, seq: Int, payload: JSONValue, timestampMilliseconds: Int) {
    self.name = name; self.rawName = rawName; self.seq = seq; self.payload = payload
    self.timestampMilliseconds = timestampMilliseconds
  }
}

// MARK: - Frames
public enum TeamHubChannelUpdate: Equatable, Sendable {
  case event(TeamHubEvent)
  case resyncRequired(reason: String, latestSeq: Int)
  case pong(timestampMilliseconds: Int)
  case ignored(type: String)
}

public enum TeamHubFrameCodec {
  public static func ping(timestampMilliseconds: Int) -> String {
    encode(["t": .string("ping"), "ts": .int(timestampMilliseconds)])
  }
  public static func resume(sinceSeq: Int) -> String {
    encode(["t": .string("resume"), "since_seq": .int(max(sinceSeq, 0))])
  }
  static func encode(_ object: [String: JSONValue]) -> String {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    guard let data = try? encoder.encode(JSONValue.object(object)) else { return "{}" }
    return String(decoding: data, as: UTF8.self)
  }
  public static func decode(_ text: String) throws -> TeamHubChannelUpdate {
    guard let payload = JSONValue.parse(text),
          case .object(let fields) = payload,
          case .string(let type)? = fields["t"] else {
      throw TeamHubError.malformed("frame is not a JSON object with a type")
    }
    switch type {
    case "event":
      guard let seq = fields["seq"]?.intValue, let name = fields["event"]?.stringValue else {
        throw TeamHubError.malformed("event frame has no seq or name")
      }
      return .event(TeamHubEvent(
        name: TeamHubEventName(rawValue: name),
        rawName: name,
        seq: seq,
        payload: fields["payload"] ?? .object([:]),
        timestampMilliseconds: fields["ts"]?.intValue ?? 0))
    case "resync_required":
      let reason = fields["reason"]?.stringValue ?? ""
      return .resyncRequired(reason: reason, latestSeq: fields["latest_seq"]?.intValue ?? 0)
    case "pong": return .pong(timestampMilliseconds: fields["ts"]?.intValue ?? 0)
    default: return .ignored(type: type)
    }
  }
}

// MARK: - The cursor (§9's resumption rule)
public struct TeamHubCursor: Equatable, Sendable {
  public enum Outcome: Equatable, Sendable {
    case applied, duplicate
    case gap(expected: Int, received: Int)
  }
  public private(set) var lastSeq: Int = 0
  public private(set) var resyncCount = 0
  public init(lastSeq: Int = 0) { self.lastSeq = max(lastSeq, 0) }
  public mutating func accept(_ seq: Int) -> Outcome {
    if seq <= lastSeq { return .duplicate }
    if seq > lastSeq + 1 {
      let outcome = Outcome.gap(expected: lastSeq + 1, received: seq)
      lastSeq = seq
      return outcome
    }
    lastSeq = seq
    return .applied
  }
  public mutating func requireResync() {
    lastSeq = 0
    resyncCount += 1
  }
  public mutating func reset() { lastSeq = 0 }
}

// MARK: - The socket seam
public enum TeamHubSocketMessage: Equatable, Sendable {
  case text(String)
  case binary(Data)
  case closed(code: TeamHubCloseCode?, reason: String?)
}

public enum TeamHubCloseCode: Int, Sendable, Equatable {
  case rateLimited = 1008
  case payloadTooLarge = 1009
}

public protocol TeamHubSocket: Sendable {
  func receive() async throws -> TeamHubSocketMessage
  func send(_ text: String) async throws
  func close()
}

public protocol TeamHubSocketFactory: Sendable {
  func open(_ request: URLRequest) -> any TeamHubSocket
}

// MARK: - The channel
public actor TeamHubChannel {
  private let client: TeamHubClient
  private let teamID: String
  private let token: String
  private let factory: any TeamHubSocketFactory
  private let log: EventLog?
  private var socket: (any TeamHubSocket)?
  private var cursor: TeamHubCursor
  private var connectionURL: URL?
  public init(
    client: TeamHubClient,
    teamID: String,
    token: String,
    sinceSeq: Int = 0,
    factory: any TeamHubSocketFactory = URLSessionTeamHubSocketFactory(),
    log: EventLog? = nil
  ) {
    self.client = client; self.teamID = teamID; self.token = token; self.factory = factory; self.log = log
    self.cursor = TeamHubCursor(lastSeq: sinceSeq)
  }
  public var sinceSeq: Int { cursor.lastSeq }
  public var resyncCount: Int { cursor.resyncCount }
  @discardableResult
  public func connect() throws -> URL {
    guard let request = client.channelRequest(teamID: teamID, token: token, sinceSeq: cursor.lastSeq),
          let url = request.url else { throw TeamHubError.malformed("channel handshake for team \(teamID)") }
    socket?.close()
    socket = factory.open(request); connectionURL = url
    log?.write("TEAM", "channel opening from seq \(cursor.lastSeq)")
    return url
  }
  public func receive() async throws -> TeamHubChannelUpdate {
    guard let socket else { throw TeamHubError.transport("the channel is not connected") }
    let message = try await socket.receive()
    switch message {
    case .closed(let code, let reason):
      switch code {
      case .rateLimited: throw TeamHubError.transport("the hub closed the channel: rate limited")
      case .payloadTooLarge: throw TeamHubError.transport("the hub closed the channel: frame too large")
      case nil: throw TeamHubError.transport(reason ?? "the channel closed")
      }
    case .binary(let data): return try TeamHubFrameCodec.decode(String(decoding: data, as: UTF8.self))
    case .text(let text):
      let update = try TeamHubFrameCodec.decode(text)
      switch update {
      case .event(let event):
        switch cursor.accept(event.seq) {
        case .applied: return update
        case .duplicate: return .ignored(type: "duplicate \(event.seq)")
        case .gap(let expected, let received):
          log?.write("TEAM", "sequence gap: expected \(expected), received \(received)")
          return update
        }
      case .resyncRequired(let reason, let latestSeq):
        cursor.requireResync()
        log?.write("TEAM", "resync required (\(reason)); cursor cleared, latest seq \(latestSeq)")
        return update
      case .pong, .ignored: return update
      }
    }
  }
  public func ping(at date: Date = Date()) async throws {
    guard let socket else { throw TeamHubError.transport("the channel is not connected") }
    let stamp = Int(date.timeIntervalSince1970 * 1000)
    try await socket.send(TeamHubFrameCodec.ping(timestampMilliseconds: stamp))
  }
  public func resume() async throws {
    guard let socket else { throw TeamHubError.transport("the channel is not connected") }
    try await socket.send(TeamHubFrameCodec.resume(sinceSeq: cursor.lastSeq))
  }
  public func close() {
    socket?.close()
    socket = nil; connectionURL = nil
  }
}

// MARK: - The shipping socket
public struct URLSessionTeamHubSocket: TeamHubSocket {
  private let session: URLSession
  private let task: URLSessionWebSocketTask
  private let recorder: CloseRecorder
  public init(request: URLRequest) {
    let recorder = CloseRecorder()
    let configuration = URLSessionConfiguration.default
    configuration.timeoutIntervalForRequest = 30
    let session = URLSession(
      configuration: configuration, delegate: recorder, delegateQueue: nil)
    self.recorder = recorder; self.session = session
    self.task = session.webSocketTask(with: request)
    self.task.resume()
  }
  public func receive() async throws -> TeamHubSocketMessage {
    do {
      let message = try await task.receive()
      switch message {
      case .string(let text): return .text(text)
      case .data(let data): return .binary(data)
      @unknown default: return .closed(code: nil, reason: "unknown message kind")
      }
    } catch { return .closed(code: recorder.closeCode, reason: error.localizedDescription) }
  }
  public func send(_ text: String) async throws { try await task.send(.string(text)) }
  public func close() {
    task.cancel(with: .goingAway, reason: nil)
    session.invalidateAndCancel()
  }
}

final class CloseRecorder: NSObject, URLSessionWebSocketDelegate, @unchecked Sendable {
  private let lock = NSLock()
  private var code: Int?
  private var reason: String?
  var closeCode: TeamHubCloseCode? {
    lock.withLock { code.flatMap(TeamHubCloseCode.init(rawValue:)) }
  }
  var closeReason: String? { lock.withLock { reason } }
  func urlSession(
    _ session: URLSession,
    webSocketTask: URLSessionWebSocketTask,
    didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
    reason: Data?
  ) {
    lock.withLock {
      self.code = closeCode.rawValue
      self.reason = reason.map { String(decoding: $0, as: UTF8.self) }
    }
  }
}

public struct URLSessionTeamHubSocketFactory: TeamHubSocketFactory {
  public init() {}
  public func open(_ request: URLRequest) -> any TeamHubSocket { URLSessionTeamHubSocket(request: request) }
}
