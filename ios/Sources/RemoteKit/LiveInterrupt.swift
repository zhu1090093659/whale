import CoreGraphics
import Foundation

public struct LiveInterruptRequest: Codable, Equatable, Sendable {
  public static let schemaVersion = 1
  public static let directoryName = "live-interrupts"
  public static let fileNameSuffix = ".json"
  public static let maximumAge: TimeInterval = 90
  public let version: Int
  public let sessionID: String
  public let requestedAt: Double
  public init(sessionID: String, requestedAt: Double) {
    self.version = Self.schemaVersion; self.sessionID = sessionID; self.requestedAt = requestedAt
  }
  public var requestedDate: Date { Date(timeIntervalSince1970: requestedAt / 1000) }
}

public struct LiveInterruptDrainReport: Equatable, Sendable {
  public let interrupted: [LiveInterruptRequest]
  public let expired: Int
  public let unreadable: Int
  public init(interrupted: [LiveInterruptRequest] = [], expired: Int = 0, unreadable: Int = 0) {
    self.interrupted = interrupted; self.expired = expired; self.unreadable = unreadable
  }
  public var isEmpty: Bool { interrupted.isEmpty && expired == 0 && unreadable == 0 }
}

public struct LiveInterruptStore: Sendable {
  public enum Failure: Error, Equatable, Sendable {
    case containerUnavailable(String)
    case writeFailed(String)
    case readFailed(String)
    case decodeFailed(String)
    case unsupportedVersion(found: Int, expected: Int)
    case listFailed(String)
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
  private let backing: AppGroupJSONStore<LiveInterruptRequest>
  public var groupID: String { backing.groupID }
  public var directoryURL: URL? { backing.directoryURL }
  public init(groupID: String = SharedSnapshot.appGroupID) {
    backing = AppGroupJSONStore(groupID: groupID, subdirectory: LiveInterruptRequest.directoryName)
  }
  public init(directory: URL) {
    backing = AppGroupJSONStore(directory: directory, subdirectory: LiveInterruptRequest.directoryName)
  }
  public init(groupID: String, container: @escaping @Sendable () -> URL?) {
    backing = AppGroupJSONStore(groupID: groupID, subdirectory: LiveInterruptRequest.directoryName, container: container)
  }
  public func fileURL(requestID: String) -> URL? {
    backing.fileURL(named: requestID + LiveInterruptRequest.fileNameSuffix)
  }
  public static func encoded(_ request: LiveInterruptRequest) throws -> Data {
    do { return try AppGroupJSONStore<LiveInterruptRequest>.encode(request) }
    catch let error as AppGroupJSONError { throw Failure(error) }
  }
  @discardableResult
  public func write(sessionID: String, at requestedAt: Double = Date().timeIntervalSince1970 * 1000) throws -> String {
    let id = UUID().uuidString.lowercased()
    do {
      try backing.write(
        LiveInterruptRequest(sessionID: sessionID, requestedAt: requestedAt),
        fileName: id + LiveInterruptRequest.fileNameSuffix,
        stagingName: ".live-interrupt-" + id + ".tmp")
      return id
    } catch let error as AppGroupJSONError { throw Failure(error) }
  }
  public func read(requestID: String) throws -> LiveInterruptRequest? {
    do {
      return try backing.read(
        fileName: requestID + LiveInterruptRequest.fileNameSuffix,
        expectedVersion: LiveInterruptRequest.schemaVersion,
        version: \.version)
    } catch let error as AppGroupJSONError { throw Failure(error) }
  }
  public static func isExpired(_ request: LiveInterruptRequest, now: Date = Date()) -> Bool {
    now.timeIntervalSince1970 - request.requestedAt / 1000 > LiveInterruptRequest.maximumAge
  }

  // MARK: - The drain
  @discardableResult
  public func drain(
    now: Date = Date(),
    interrupt: @Sendable (LiveInterruptRequest) async -> Void
  ) async throws -> LiveInterruptDrainReport {
    guard let directory = directoryURL else { throw Failure.containerUnavailable(groupID) }
    guard FileManager.default.fileExists(atPath: directory.path) else { return LiveInterruptDrainReport() }
    let entries: [URL]
    do {
      entries = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil, options: [.skipsHiddenFiles])
    } catch { throw Failure.listFailed(String(describing: error)) }
    var fresh: [(name: String, request: LiveInterruptRequest)] = []
    var expired = 0, unreadable = 0
    for entry in entries {
      do {
        let request = try JSONDecoder().decode(LiveInterruptRequest.self, from: Data(contentsOf: entry))
        guard request.version == LiveInterruptRequest.schemaVersion else { unreadable += 1; continue }
        if Self.isExpired(request, now: now) { expired += 1 }
        else { fresh.append((entry.lastPathComponent, request)) }
      } catch { unreadable += 1 }
    }
    // Delete all seen entries before delivering to guarantee at-most-once interrupts.
    for entry in entries { try? FileManager.default.removeItem(at: entry) }
    let ordered = fresh.sorted {
      $0.request.requestedAt != $1.request.requestedAt ? $0.request.requestedAt < $1.request.requestedAt : $0.name < $1.name
    }.map(\.request)
    for request in ordered { await interrupt(request) }
    return LiveInterruptDrainReport(interrupted: ordered, expired: expired, unreadable: unreadable)
  }
}

// MARK: - Which session a card may offer to interrupt
public struct SessionInterruptTarget: Equatable, Sendable {
  public let sessionID: String
  public let sessionName: String
  public init(sessionID: String, sessionName: String) { self.sessionID = sessionID; self.sessionName = sessionName }
  public var label: String { SessionActivityInterrupt.accessibilityLabel(name: sessionName) }
}

public enum SessionActivityInterrupt {
  public static let verb = "Interrupt"
  public static func accessibilityLabel(name: String) -> String {
    let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? verb : verb + " " + trimmed
  }
  public static func target(attributes: SessionActivityAttributes, state: SessionActivityState, isStale: Bool) -> SessionInterruptTarget? {
    guard !isStale, state.phase == .running, state.runningCount <= 1, state.rows.count <= 1 else { return nil }
    return SessionInterruptTarget(sessionID: attributes.sessionID, sessionName: attributes.displayName)
  }
}

public enum SessionActivityInterruptMetrics {
  public static let verb: CGFloat = 13
  public static let capsuleHeight: CGFloat = 32
  public static let hitSlop: CGFloat = 6
  public static let capsulePadding: CGFloat = 18
  public static let islandCapsulePadding: CGFloat = 10
}

public enum SessionActivityInterruptTint {
  public static let lightAlpha: CGFloat = 0.14
  public static let darkAlpha: CGFloat = 0.24
}
