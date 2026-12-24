import Foundation

public struct SharedSnapshot: Codable, Equatable, Sendable {
  public static let appGroupID = "group.dev.dsh.Whale"
  public static let fileName = "shared-snapshot.json"
  public static let schemaVersion = 1
  public let version: Int
  public let writtenAt: Double
  public let sessions: [Session]
  public let questions: [PendingQuestion]
  public let connection: Connection
  public init(writtenAt: Double, sessions: [Session], questions: [PendingQuestion], connection: Connection) {
    self.version = Self.schemaVersion; self.writtenAt = writtenAt; self.sessions = sessions
    self.questions = questions; self.connection = connection
  }
  public struct Session: Codable, Equatable, Sendable, Identifiable {
    public let id: String
    public let name: String
    public let workspaceShort: String?
    public let agentRunning: Bool
    public let updatedAt: Double
    public init(id: String, name: String, workspaceShort: String?, agentRunning: Bool, updatedAt: Double) {
      self.id = id; self.name = name; self.workspaceShort = workspaceShort
      self.agentRunning = agentRunning; self.updatedAt = updatedAt
    }
  }
  public struct PendingQuestion: Codable, Equatable, Sendable {
    public let key: String
    public let sessionID: String
    public let header: String?
    public let questionCount: Int
    public init(key: String, sessionID: String, header: String?, questionCount: Int) {
      self.key = key; self.sessionID = sessionID; self.header = header; self.questionCount = questionCount
    }
  }
  public struct Connection: Codable, Equatable, Sendable {
    public enum State: String, Codable, Equatable, Sendable {
      case idle, connecting, live, liveUnpaired, retrying, failed, closed
    }
    public let state: State
    public init(state: State) { self.state = state }
    public init(link: LinkState) {
      switch link {
      case .idle: state = .idle
      case .connecting: state = .connecting
      case .live(let paired): state = paired ? .live : .liveUnpaired
      case .retrying: state = .retrying
      case .failed: state = .failed
      case .closed: state = .closed
      }
    }
  }
}

extension SharedSnapshot {
  public init(
    roster: [RemoteSession],
    questions: [QuestionRequest],
    link: LinkState,
    names: [String: String] = [:],
    writtenAt: Date = Date()
  ) {
    self.init(
      writtenAt: writtenAt.timeIntervalSince1970 * 1000,
      sessions: roster.map {
        Session(id: $0.id, name: Roster.label(for: $0, names: names), workspaceShort: Roster.workspaceShortName($0.workspacePath), agentRunning: $0.agentRunning, updatedAt: $0.updatedAt)
      },
      questions: questions.map {
        PendingQuestion(key: $0.key, sessionID: $0.sessionID, header: $0.questions.first?.header, questionCount: $0.questions.count)
      },
      connection: Connection(link: link))
  }
}

public struct SharedSnapshotStore: Sendable {
  public enum Failure: Error, Equatable, Sendable {
    case containerUnavailable(String)
    case writeFailed(String)
    case readFailed(String)
    case decodeFailed(String)
    case unsupportedVersion(found: Int, expected: Int)
    init(_ error: AppGroupJSONError) {
      switch error {
      case .containerUnavailable(let id): self = .containerUnavailable(id)
      case .writeFailed(let msg): self = .writeFailed(msg)
      case .readFailed(let msg): self = .readFailed(msg)
      case .decodeFailed(let msg): self = .decodeFailed(msg)
      case .unsupportedVersion(let f, let e): self = .unsupportedVersion(found: f, expected: e)
      }
    }
  }
  private let backing: AppGroupJSONStore<SharedSnapshot>
  public var groupID: String { backing.groupID }
  public var fileURL: URL? { backing.fileURL(named: SharedSnapshot.fileName) }
  public init(groupID: String = SharedSnapshot.appGroupID) { backing = AppGroupJSONStore(groupID: groupID) }
  public init(directory: URL) { backing = AppGroupJSONStore(directory: directory) }
  public init(groupID: String, container: @escaping @Sendable () -> URL?) { backing = AppGroupJSONStore(groupID: groupID, container: container) }
  public static func encoded(_ snapshot: SharedSnapshot) throws -> Data {
    do { return try AppGroupJSONStore<SharedSnapshot>.encode(snapshot) }
    catch let error as AppGroupJSONError { throw Failure(error) }
  }
  public func write(_ snapshot: SharedSnapshot) throws {
    do {
      try backing.write(snapshot, fileName: SharedSnapshot.fileName, stagingName: ".\(SharedSnapshot.fileName).\(UUID().uuidString).tmp")
    } catch let error as AppGroupJSONError { throw Failure(error) }
  }
  public func read() throws -> SharedSnapshot? {
    do {
      return try backing.read(fileName: SharedSnapshot.fileName, expectedVersion: SharedSnapshot.schemaVersion, version: \.version)
    } catch let error as AppGroupJSONError { throw Failure(error) }
  }
}
