#if DEBUG
import Foundation

public struct JobsFixture: JobsTransport {
  public enum Shape: String, Sendable {
    case session, unowned, empty, unsupported
  }
  public let shape: Shape
  public init(shape: Shape) { self.shape = shape }
  public static func armedTransport(log: EventLog) -> (any JobsTransport)? {
    guard let raw = UserDefaults.standard.string(forKey: "WhaleJobsFixture"),
          let shape = Shape(rawValue: raw)
    else { return nil }
    log.write("AUTO", "jobs fixture armed: shape=\(shape.rawValue)")
    return JobsFixture(shape: shape)
  }
  public func jobsList(scope: JobScope, sessionID: String?) async throws -> JSONValue {
    if shape == .unsupported {
      throw BridgeRequestFailure.refused(
        BridgeFailure( code: ProtocolV1.Code.unknownMethod, message: "jobs.list: this bridge serves no jobs.v1")
      )
    }
    guard shape == .unowned || scope == .unowned else {
      return Self.box(shape: shape, scope: .session, sessionID: sessionID)
    }
    return Self.box(shape: shape, scope: .unowned, sessionID: nil)
  }
  public static func box(shape: Shape, scope: JobScope, sessionID: String?) -> JSONValue {
    let now = Date().timeIntervalSince1970 * 1000
    let unowned: [JSONValue] = [
      job(
        id: "job-unowned-index",
        kind: "index",
        label: "Re-index the session archive",
        status: "running",
        owner: nil,
        startedAt: now - 96_000,
        finishedAt: nil),
      job(
        id: "job-unowned-cache",
        kind: "cache",
        label: "Evict stale transcript caches",
        status: "completed",
        owner: nil,
        startedAt: now - 420_000,
        finishedAt: now - 402_000),
    ]
    let session: [JSONValue] = [
      job(
        id: "job-session-build",
        kind: "pty",
        label: "make check",
        status: "running",
        owner: sessionID,
        startedAt: now - 236_000,
        finishedAt: nil),
      job(
        id: "job-session-test",
        kind: "subagent",
        label: "WhaleUITests · TaskBoardUITests",
        status: "stopping",
        owner: sessionID,
        startedAt: now - 611_000,
        finishedAt: nil),
      job(
        id: "job-session-probe",
        kind: "pty",
        label: "scripts/ios-probe.mjs",
        status: "completed",
        owner: sessionID,
        startedAt: now - 900_000,
        finishedAt: now - 810_000),
    ]
    let jobs: [JSONValue]
    switch shape {
    case .empty, .unsupported: jobs = []
    case .session: jobs = session
    case .unowned: jobs = unowned
    }
    var body: [String: JSONValue] = ["scope": .string(scope.rawValue), "jobs": .array(jobs)]
    if let sessionID, !sessionID.isEmpty { body["sessionId"] = .string(sessionID) }
    return .object(body)
  }
  private static func job(
    id: String,
    kind: String,
    label: String,
    status: String,
    owner: String?,
    startedAt: Double?,
    finishedAt: Double?
  ) -> JSONValue {
    var body: [String: JSONValue] = [
      "id": .string(id), "kind": .string(kind), "label": .string(label), "status": .string(status),
    ]
    if let owner, !owner.isEmpty { body["ownerSessionId"] = .string(owner) }
    if let startedAt { body["startedAt"] = .int(Int(startedAt)) }
    if let finishedAt { body["finishedAt"] = .int(Int(finishedAt)) }
    return .object(body)
  }
}
#endif
