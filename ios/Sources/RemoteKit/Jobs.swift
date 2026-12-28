import Foundation
import Observation

public protocol JobsTransport: Sendable {
  func jobsList(scope: JobScope, sessionID: String?) async throws -> JSONValue
}

extension BridgeClient: JobsTransport {
  public func jobsList(scope: JobScope, sessionID: String?) async throws -> JSONValue {
    try await request(
      ProtocolV1.Method.jobsList,
      payload: JobsRequest.payload(scope: scope, sessionID: sessionID))
  }
}

public enum JobsRequest {
  public static func payload(scope: JobScope, sessionID: String?) -> JSONValue {
    guard scope == .session, let sessionID, !sessionID.isEmpty else { return .object([:]) }
    return .object(["sessionId": .string(sessionID)])
  }
}

public enum JobScope: String, Sendable, Equatable, Codable {
  case session, unowned
}

public struct JobView: Sendable, Equatable, Identifiable {
  public let id: String
  public let kind: String
  public let label: String
  public let status: JobStatus
  public let ownerSessionID: String?
  public let startedAt: Double?
  public let finishedAt: Double?
  public init(
    id: String,
    kind: String,
    label: String,
    status: JobStatus,
    ownerSessionID: String? = nil,
    startedAt: Double? = nil,
    finishedAt: Double? = nil
  ) {
    self.id = id; self.kind = kind; self.label = label; self.status = status; self.ownerSessionID = ownerSessionID
    self.startedAt = startedAt; self.finishedAt = finishedAt
  }
  public var title: String {
    let named = label.trimmingCharacters(in: .whitespacesAndNewlines)
    if !named.isEmpty { return named }
    let tail = String(id.suffix(8))
    return kind.isEmpty ? tail : "\(kind) \(tail)"
  }
  public var isActive: Bool { status.isActive }
  public func elapsed(now: Date = Date()) -> TimeInterval? {
    guard let startedAt, startedAt > 0 else { return nil }
    let started = Date(timeIntervalSince1970: startedAt / 1000)
    guard let finishedAt, finishedAt > 0 else { return max(0, now.timeIntervalSince(started)) }
    return max(0, Date(timeIntervalSince1970: finishedAt / 1000).timeIntervalSince(started))
  }
  public static func parse(_ json: JSONValue) -> JobView? {
    guard let id = json.string("id"), !id.isEmpty else { return nil }
    let kind = json.string("kind") ?? ""
    let status = JobStatus(json.string("status") ?? "")
    return JobView(
      id: id,
      kind: kind,
      label: json.string("label") ?? "",
      status: status,
      ownerSessionID: json.string("ownerSessionId").flatMap { $0.isEmpty ? nil : $0 },
      startedAt: json["startedAt"]?.doubleValue,
      finishedAt: json["finishedAt"]?.doubleValue
    )
  }
}

public enum JobStatus: Sendable, Equatable {
  case running, stopping, completed, killed, failed
  case other(String)
  public init(_ raw: String) {
    switch raw {
    case "running": self = .running
    case "stopping": self = .stopping
    case "completed": self = .completed
    case "killed": self = .killed
    case "failed": self = .failed
    default: self = .other(raw)
    }
  }
  public var word: String {
    switch self {
    case .running: return "running"
    case .stopping: return "stopping"
    case .completed: return "completed"
    case .killed: return "killed"
    case .failed: return "failed"
    case .other(let raw): return raw.isEmpty ? "unknown" : raw
    }
  }
  public var isActive: Bool {
    switch self {
    case .running, .stopping: return true
    case .completed, .killed, .failed, .other: return false
    }
  }
}

extension JobStatus: Codable {
  public init(from decoder: Decoder) throws { self.init(try decoder.singleValueContainer().decode(String.self)) }
  public func encode(to encoder: Encoder) throws {
    var container = encoder.singleValueContainer()
    try container.encode(word)
  }
}

public struct JobsBox: Sendable, Equatable {
  public let sessionID: String?
  public let scope: JobScope
  public let jobs: [JobView]
  public init(sessionID: String?, scope: JobScope, jobs: [JobView]) {
    self.sessionID = sessionID; self.scope = scope; self.jobs = jobs
  }
  public static func parse(_ json: JSONValue) -> JobsBox? {
    guard let rawScope = json.string("scope"), let scope = JobScope(rawValue: rawScope) else { return nil }
    let sessionID = json.string("sessionId").flatMap { $0.isEmpty ? nil : $0 }
    let jobs = (json["jobs"]?.arrayValue ?? []).compactMap(JobView.parse)
    return JobsBox(sessionID: sessionID, scope: scope, jobs: jobs)
  }
  public var key: String { Self.key(scope: scope, sessionID: sessionID) }
  public static func key(scope: JobScope, sessionID: String?) -> String {
    guard scope == .session else { return JobScope.unowned.rawValue }
    return "\(JobScope.session.rawValue):\(sessionID ?? "")"
  }
}

@MainActor
@Observable
public final class JobsStore {
  public enum Availability: Sendable, Equatable {
    case unknown, available
    case unavailable(String)
    public var isUnavailable: Bool {
      if case .unavailable = self { return true }
      return false
    }
  }
  public private(set) var availability: Availability = .unknown
  public private(set) var scope: JobScope = .session
  public private(set) var sessionID: String?
  public private(set) var jobs: [JobView] = []
  public private(set) var loading = false
  public private(set) var errorMessage: String?
  private let transport: any JobsTransport
  private let log: EventLog
  private var requested: Set<String> = []
  private var wanted: String?
  public init(transport: any JobsTransport, log: EventLog = EventLog()) { self.transport = transport; self.log = log }
  public var opsTransport: (any OpsTransport)? { transport as? (any OpsTransport) }
  public var activeCount: Int { jobs.filter(\.isActive).count }
  public func load(scope: JobScope, sessionID: String? = nil) async {
    let targetSession = scope == .session ? sessionID : nil
    if scope == .session, (targetSession ?? "").isEmpty {
      log.write("WARN", "jobs.list asked for the session scope with no session; not sent")
      return
    }
    let key = JobsBox.key(scope: scope, sessionID: targetSession)
    self.scope = scope; self.sessionID = targetSession
    wanted = key
    requested.insert(key)
    loading = true
    defer { loading = false }
    do {
      let body = try await transport.jobsList(scope: scope, sessionID: targetSession)
      guard wanted == key else {
        log.write("SYNC", "jobs.list \(key) answered after the sheet moved on; dropped")
        return
      }
      guard let box = JobsBox.parse(body) else {
        errorMessage = "jobs.list: the host's reply is not a jobs box"
        log.write("ERROR", "jobs.list \(key): unparseable body")
        return
      }
      availability = .available; errorMessage = nil
      guard box.scope == scope else {
        log.write("WARN", "jobs.list \(key) answered with scope \(box.scope.rawValue); dropped")
        return
      }
      if let echoed = box.sessionID, scope == .session, echoed != targetSession {
        log.write("WARN", "jobs.list \(key) answered for session \(echoed); dropped")
        return
      }
      jobs = box.jobs
      log.write("SYNC", "jobs.list \(key) -> \(box.jobs.count) job(s), " + "\(activeCount) active")
    } catch {
      guard wanted == key else { return }
      settle(error, key: key)
    }
  }
  public func noteEvent(topic: String, payload: JSONValue) {
    guard topic == ProtocolV1.Topic.jobsChanged else { return }
    guard let box = JobsBox.parse(payload) else {
      log.write("WARN", "jobs.changed with a payload that is not a jobs box")
      return
    }
    let key = box.key
    guard requested.contains(key) else {
      log.write("EVENT", "jobs.changed \(key) ignored: no such scope was requested")
      return
    }
    availability = .available; errorMessage = nil
    guard key == wanted else {
      log.write("EVENT", "jobs.changed \(key) noted; the sheet is showing \(wanted ?? "-")")
      return
    }
    jobs = box.jobs
    log.write("EVENT", "jobs.changed \(key) -> \(box.jobs.count) job(s), \(activeCount) active")
  }
  public func forget() {
    jobs = []; requested = []; wanted = nil; sessionID = nil; errorMessage = nil
  }
  private func settle(_ error: any Error, key: String) {
    guard let failure = (error as? BridgeRequestFailure)?.bridgeFailure else {
      errorMessage = error.localizedDescription
      log.write("ERROR", "jobs.list \(key): \(error.localizedDescription)")
      return
    }
    if failure.code == ProtocolV1.Code.unknownMethod
      || failure.code == ProtocolV1.Code.jobsUnavailable {
      availability = .unavailable(failure.code); jobs = []
      requested.remove(key)
      errorMessage = nil
      log.write("SYNC", "jobs.list \(key): \(failure.code); the host exposes no jobs")
      return
    }
    errorMessage = "\(ProtocolV1.Method.jobsList): \(failure.code) — \(failure.message)"
    log.write("ERROR", "jobs.list \(key): \(failure.code) — \(failure.message)")
  }
}
