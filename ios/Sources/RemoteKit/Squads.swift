import Foundation
import Observation

public protocol SquadsTransport: Sendable {
  func squadsState() async throws -> JSONValue
  func squadsList() async throws -> JSONValue
  func squadsRuns() async throws -> JSONValue
  func squadsRunMember(squadID: String, memberID: String, firstMessage: String?) async throws -> JSONValue
  func squadsRunSquad(squadID: String, goal: String?) async throws -> JSONValue
}

extension BridgeClient: SquadsTransport {
  public func squadsState() async throws -> JSONValue { try await request(ProtocolV1.Method.squadsState) }
  public func squadsList() async throws -> JSONValue { try await request(ProtocolV1.Method.squadsList) }
  public func squadsRuns() async throws -> JSONValue { try await request(ProtocolV1.Method.squadsRuns) }
  public func squadsRunMember(squadID: String, memberID: String, firstMessage: String?) async throws -> JSONValue {
    try await request(ProtocolV1.Method.squadsRunMember, payload: SquadsRequest.runMember(squadID: squadID, memberID: memberID, firstMessage: firstMessage))
  }
  public func squadsRunSquad(squadID: String, goal: String?) async throws -> JSONValue {
    try await request(ProtocolV1.Method.squadsRunSquad, payload: SquadsRequest.runSquad(squadID: squadID, goal: goal))
  }
}

public enum SquadsRequest {
  public static func runMember(squadID: String, memberID: String, firstMessage: String?) -> JSONValue {
    var payload: [String: JSONValue] = ["squadId": .string(squadID), "memberId": .string(memberID)]
    if let text = trimmed(firstMessage) { payload["firstMessage"] = .string(text) }
    return .object(payload)
  }
  public static func runSquad(squadID: String, goal: String?) -> JSONValue {
    var payload: [String: JSONValue] = ["squadId": .string(squadID)]
    if let text = trimmed(goal) { payload["goal"] = .string(text) }
    return .object(payload)
  }
  private static func trimmed(_ raw: String?) -> String? {
    let t = raw?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    return t.isEmpty ? nil : t
  }
}

// MARK: - Definitions
public struct Squad: Sendable, Equatable, Identifiable {
  public let id, name: String
  public let summary, workspaceID, leadPreset: String?
  public let order: Int?
  public let members: [SquadMember]
  public init(id: String, name: String, summary: String? = nil, workspaceID: String? = nil, leadPreset: String? = nil, order: Int? = nil, members: [SquadMember] = []) {
    self.id = id; self.name = name; self.summary = summary; self.workspaceID = workspaceID
    self.leadPreset = leadPreset; self.order = order; self.members = members
  }
  public var title: String {
    let named = name.trimmingCharacters(in: .whitespacesAndNewlines)
    return named.isEmpty ? id : named
  }
  public var memberCount: Int { members.count }
  public static func parse(_ json: JSONValue) -> Squad? {
    guard let id = json.nonEmpty("id") else { return nil }
    return Squad(
      id: id, name: json.string("name") ?? "", summary: json.trimmed("description"),
      workspaceID: json.trimmed("workspaceId"), leadPreset: json.trimmed("leadPreset"),
      order: json.int("order"), members: json.array("members").compactMap(SquadMember.parse))
  }
}

public struct SquadMember: Sendable, Equatable, Identifiable {
  public let id, name: String
  public let preset, permission, model, reasoningEffort, brief: String?
  public init(id: String, name: String, preset: String? = nil, permission: String? = nil, model: String? = nil, reasoningEffort: String? = nil, brief: String? = nil) {
    self.id = id; self.name = name; self.preset = preset; self.permission = permission
    self.model = model; self.reasoningEffort = reasoningEffort; self.brief = brief
  }
  public var title: String {
    let named = name.trimmingCharacters(in: .whitespacesAndNewlines)
    return named.isEmpty ? id : named
  }
  public static func parse(_ json: JSONValue) -> SquadMember? {
    guard let id = json.nonEmpty("id") else { return nil }
    return SquadMember(
      id: id, name: json.string("name") ?? "", preset: json.trimmed("preset"), permission: json.trimmed("permission"),
      model: json.trimmed("model"), reasoningEffort: json.trimmed("reasoningEffort"), brief: json.trimmed("brief"))
  }
}

// MARK: - Runs
public struct SquadRun: Sendable, Equatable, Identifiable {
  public let id, squadID: String
  public let kind: SquadRunKind
  public let memberID, sessionID, failure: String?
  public let createdAt: Int
  public let status: SquadRunStatus
  public init(id: String, squadID: String, kind: SquadRunKind, memberID: String? = nil, sessionID: String? = nil, createdAt: Int, status: SquadRunStatus, failure: String? = nil) {
    self.id = id; self.squadID = squadID; self.kind = kind; self.memberID = memberID
    self.sessionID = sessionID; self.createdAt = createdAt; self.status = status; self.failure = failure
  }
  public static func parse(_ json: JSONValue) -> SquadRun? {
    guard let id = json.nonEmpty("id"), let squadID = json.nonEmpty("squadId"),
          let kind = json.string("kind").flatMap(SquadRunKind.init(rawValue:)),
          let createdAt = json.int("createdAt") else { return nil }
    return SquadRun(
      id: id, squadID: squadID, kind: kind, memberID: json.trimmed("memberId"),
      sessionID: json.trimmed("sessionId"), createdAt: createdAt,
      status: SquadRunStatus(json.string("status") ?? ""), failure: json.trimmed("failure"))
  }
}

public enum SquadRunKind: String, Sendable, Equatable, CaseIterable {
  case squad, member
  public var word: String { rawValue }
}

public enum SquadRunStatus: Sendable, Equatable {
  case running, settled, failed, other(String)
  public init(_ raw: String) {
    switch raw {
    case "running": self = .running
    case "settled": self = .settled
    case "failed": self = .failed
    default: self = .other(raw)
    }
  }
  public var word: String {
    switch self {
    case .running: "running"
    case .settled: "settled"
    case .failed: "failed"
    case .other(let raw): raw.isEmpty ? "unknown" : raw
    }
  }
  public var isRunning: Bool { self == .running }
}

// MARK: - Bodies
public struct SquadsState: Sendable, Equatable {
  public let squads: [Squad]
  public let runs: [SquadRun]
  public let presets: [String]?
  public let ownerPid: Int?
  public init(squads: [Squad], runs: [SquadRun], presets: [String]? = nil, ownerPid: Int? = nil) {
    self.squads = squads; self.runs = runs; self.presets = presets; self.ownerPid = ownerPid
  }
  public static func parse(_ json: JSONValue) -> SquadsState? {
    guard let squads = json["squads"]?.arrayValue, let runs = json["runs"]?.arrayValue else { return nil }
    let presets = json["presets"]?.arrayValue.map { $0.compactMap(\.stringValue).filter { !$0.isEmpty } }
    return SquadsState(squads: squads.compactMap(Squad.parse), runs: runs.compactMap(SquadRun.parse), presets: presets, ownerPid: json["host"]?.int("ownerPid"))
  }
}

public enum SquadsHalf {
  public static func squads(_ json: JSONValue) -> [Squad]? { json["squads"]?.arrayValue?.compactMap(Squad.parse) }
  public static func runs(_ json: JSONValue) -> [SquadRun]? { json["runs"]?.arrayValue?.compactMap(SquadRun.parse) }
}

public enum SquadRunOutcome: Sendable, Equatable {
  case started(SquadRun), refused(BridgeFailure), notSent(String), unreadable(String), failed(String)
  public var run: SquadRun? { if case .started(let run) = self { return run }; return nil }
  public var failure: String? {
    switch self {
    case .started: return nil
    case .refused(let f): return "\(f.code) — \(f.message)"
    case .notSent(let r), .unreadable(let r), .failed(let r): return r
    }
  }
}

// MARK: - Store
@MainActor @Observable
public final class SquadsStore {
  public enum Availability: Sendable, Equatable {
    case unknown, available, unavailable(String)
    public var isUnavailable: Bool { if case .unavailable = self { return true }; return false }
  }
  public private(set) var availability: Availability = .unknown
  public private(set) var squads: [Squad] = []
  public private(set) var runs: [SquadRun] = []
  public private(set) var presets: [String]?
  public private(set) var ownerPid: Int?
  public private(set) var loading = false
  public private(set) var errorMessage: String?
  public private(set) var lastRun: SquadRun?
  public private(set) var runningMemberID: String?
  public private(set) var runningSquadID: String?
  private let transport: any SquadsTransport
  private let capabilities: @MainActor () -> Set<String>
  private let log: EventLog
  public init(transport: any SquadsTransport, capabilities: @escaping @MainActor () -> Set<String> = { [] }, log: EventLog = EventLog()) {
    self.transport = transport; self.capabilities = capabilities; self.log = log
  }
  public var isCapable: Bool { capabilities().contains(ProtocolV1.squadsCapability) }
  public var hasRunInFlight: Bool { runningMemberID != nil || runningSquadID != nil }
  public func squad(id: String) -> Squad? { squads.first { $0.id == id } }
  public func runs(for squadID: String) -> [SquadRun] {
    runs.enumerated().filter { $0.element.squadID == squadID }.sorted {
      $0.element.createdAt != $1.element.createdAt ? $0.element.createdAt > $1.element.createdAt : $0.offset < $1.offset
    }.map(\.element)
  }
  private func clearUnavailable(_ code: String) {
    availability = .unavailable(code); squads = []; runs = []; presets = nil; ownerPid = nil; errorMessage = nil
  }
  public func refresh() async {
    guard !loading else { log.write("SYNC", "squads.state already in flight; the second ask was dropped"); return }
    guard isCapable else {
      if availability != .unavailable(ProtocolV1.squadsCapability) {
        log.write("SYNC", "squads.state not sent: hello announced no squads.v1")
      }
      clearUnavailable(ProtocolV1.squadsCapability); return
    }
    loading = true; defer { loading = false }
    do {
      let body = try await transport.squadsState()
      guard let state = SquadsState.parse(body) else {
        errorMessage = "squads.state: the host's reply is not a squad state"
        log.write("ERROR", "squads.state: unparseable body"); return
      }
      availability = .available; errorMessage = nil
      squads = state.squads; runs = state.runs; presets = state.presets; ownerPid = state.ownerPid
      log.write("SYNC", "squads.state -> \(squads.count) squad(s), \(runs.count) run(s)" + (state.presets.map { ", \($0.count) preset(s)" } ?? ", no preset registry"))
      let ds = (body["squads"]?.arrayValue?.count ?? squads.count) - squads.count
      let dr = (body["runs"]?.arrayValue?.count ?? runs.count) - runs.count
      if ds > 0 || dr > 0 { log.write("WARN", "squads.state: dropped \(ds) unreadable squad row(s) and \(dr) unreadable run row(s)") }
    } catch { settleList(error) }
  }
  public func runMember(squadID: String, memberID: String, firstMessage: String? = nil) async -> SquadRunOutcome {
    var missing: [String] = []
    if squadID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { missing.append("squadId") }
    if memberID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { missing.append("memberId") }
    runningMemberID = memberID.isEmpty ? nil : memberID; defer { runningMemberID = nil }
    return await start(method: ProtocolV1.Method.squadsRunMember, missing: missing) {
      try await $0.squadsRunMember(squadID: squadID, memberID: memberID, firstMessage: firstMessage)
    }
  }
  public func runSquad(squadID: String, goal: String? = nil) async -> SquadRunOutcome {
    let missing = squadID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? ["squadId"] : []
    runningSquadID = squadID.isEmpty ? nil : squadID; defer { runningSquadID = nil }
    return await start(method: ProtocolV1.Method.squadsRunSquad, missing: missing) {
      try await $0.squadsRunSquad(squadID: squadID, goal: goal)
    }
  }
  private func start(method: String, missing: [String], send: (any SquadsTransport) async throws -> JSONValue) async -> SquadRunOutcome {
    guard isCapable else {
      log.write("WARN", "\(method) not sent: hello announced no squads.v1")
      return .notSent("This host doesn't run squads")
    }
    guard missing.isEmpty else {
      log.write("WARN", "\(method) not sent: \(missing.joined(separator: ", ")) empty")
      return .notSent("This run is missing its squad or member")
    }
    do {
      let body = try await send(transport)
      guard let run = body["run"].flatMap(SquadRun.parse) else {
        let reason = "The host's reply didn't include the run"
        errorMessage = reason; log.write("ERROR", "\(method): the reply carried no readable run")
        return .unreadable(reason)
      }
      availability = .available; errorMessage = nil; lastRun = run
      if let idx = runs.firstIndex(where: { $0.id == run.id }) { runs[idx] = run } else { runs.append(run) }
      log.write("ACTION", "\(method) -> \(run.id) \(run.kind.word) \(run.status.word), session \(run.sessionID ?? "-")")
      await readRuns()
      return .started(run)
    } catch {
      let failure = (error as? BridgeRequestFailure)?.bridgeFailure
      if let failure, failure.code == ProtocolV1.Code.unknownMethod { availability = .unavailable(failure.code) }
      let text = failure.map { "\($0.code) — \($0.message)" } ?? error.localizedDescription
      errorMessage = "\(method): \(text)"; log.write("ERROR", "\(method): \(text)")
      return failure.map(SquadRunOutcome.refused) ?? .failed(text)
    }
  }
  private func readRuns() async {
    do {
      let body = try await transport.squadsRuns()
      guard let rows = SquadsHalf.runs(body) else { log.write("WARN", "squads.runs: the reply carried no runs array"); return }
      runs = rows; log.write("SYNC", "squads.runs -> \(runs.count) run(s)")
    } catch {
      log.write("WARN", "squads.runs after a run: \((error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription)")
    }
  }
  private func settleList(_ error: any Error) {
    guard let f = (error as? BridgeRequestFailure)?.bridgeFailure else {
      errorMessage = error.localizedDescription; log.write("ERROR", "squads.state: \(error.localizedDescription)"); return
    }
    if f.code == ProtocolV1.Code.unknownMethod || f.code == ProtocolV1.Code.squadsUnavailable {
      clearUnavailable(f.code)
      log.write("SYNC", "squads.state: \(f.code); this host serves no squads"); return
    }
    errorMessage = "\(ProtocolV1.Method.squadsState): \(f.code) — \(f.message)"
    log.write("ERROR", "squads.state: \(f.code) — \(f.message)")
  }
}
