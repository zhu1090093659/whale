import Foundation

public enum BoardExternalResult: String, Sendable, Hashable {
  case succeeded, failed
}

public enum BoardTagUpdate: Sendable, Equatable {
  case unchanged, clear
  case set([BoardTag])
}

public struct BoardTaskPatch: Sendable, Equatable {
  public var title: String?
  public var description: String?
  public var prompt: String?
  public var workspaceID: String?
  public var mode: String?
  public var permission: String?
  public var model: String?
  public var reasoningEffort: String?
  public var reuseSession: Bool?
  public var teamRun: Bool?
  public var goalRun: Bool?
  public var skipVerification: Bool?
  public var tags: BoardTagUpdate
  public init(
    title: String? = nil,
    description: String? = nil,
    prompt: String? = nil,
    workspaceID: String? = nil,
    mode: String? = nil,
    permission: String? = nil,
    model: String? = nil,
    reasoningEffort: String? = nil,
    reuseSession: Bool? = nil,
    teamRun: Bool? = nil,
    goalRun: Bool? = nil,
    skipVerification: Bool? = nil,
    tags: BoardTagUpdate = .unchanged
  ) {
    self.title = title; self.description = description; self.prompt = prompt; self.workspaceID = workspaceID
    self.mode = mode; self.permission = permission; self.model = model; self.reasoningEffort = reasoningEffort
    self.reuseSession = reuseSession; self.teamRun = teamRun; self.goalRun = goalRun
    self.skipVerification = skipVerification; self.tags = tags
  }
  public var isEmpty: Bool {
    guard tags == .unchanged else { return false }
    return title == nil && description == nil && prompt == nil && workspaceID == nil
      && mode == nil && permission == nil && model == nil && reasoningEffort == nil
      && reuseSession == nil && teamRun == nil && goalRun == nil && skipVerification == nil
  }
  public var json: JSONValue {
    var object: [String: JSONValue] = [:]
    if let title { object["title"] = .string(title) }
    if let description { object["description"] = .string(description) }
    if let prompt { object["prompt"] = .string(prompt) }
    if let workspaceID { object["workspaceId"] = .string(workspaceID) }
    if let mode { object["mode"] = .string(mode) }
    if let permission { object["permission"] = .string(permission) }
    if let model { object["model"] = .string(model) }
    if let reasoningEffort { object["reasoningEffort"] = .string(reasoningEffort) }
    if let reuseSession { object["reuseSession"] = .bool(reuseSession) }
    if let teamRun { object["teamRun"] = .bool(teamRun) }
    if let goalRun { object["goalRun"] = .bool(goalRun) }
    if let skipVerification { object["skipVerification"] = .bool(skipVerification) }
    switch tags {
    case .unchanged: break
    case .clear: object["tags"] = .null
    case .set(let list): object["tags"] = list.isEmpty ? .null : .array(list.map(\.json))
    }
    return .object(object)
  }
}

public struct BoardNewTaskInput: Sendable, Equatable {
  public var title: String
  public var description: String
  public var prompt: String
  public var parentID: String?
  public var workspaceID: String?
  public var mode: String?
  public var permission: String?
  public var model: String?
  public var reasoningEffort: String?
  public var reuseSession: Bool?
  public var teamRun: Bool?
  public var goalRun: Bool?
  public var skipVerification: Bool?
  public var tags: [BoardTag]?
  public var schedule: BoardScheduleRule?
  public init(
    title: String,
    description: String = "",
    prompt: String = "",
    parentID: String? = nil,
    workspaceID: String? = nil,
    mode: String? = nil,
    permission: String? = nil,
    model: String? = nil,
    reasoningEffort: String? = nil,
    reuseSession: Bool? = nil,
    teamRun: Bool? = nil,
    goalRun: Bool? = nil,
    skipVerification: Bool? = nil,
    tags: [BoardTag]? = nil,
    schedule: BoardScheduleRule? = nil
  ) {
    self.title = title; self.description = description; self.prompt = prompt; self.parentID = parentID
    self.workspaceID = workspaceID; self.mode = mode; self.permission = permission; self.model = model
    self.reasoningEffort = reasoningEffort; self.reuseSession = reuseSession; self.teamRun = teamRun
    self.goalRun = goalRun; self.skipVerification = skipVerification; self.tags = tags; self.schedule = schedule
  }
  public var json: JSONValue {
    var object: [String: JSONValue] = [
      "title": .string(title), "description": .string(description), "prompt": .string(prompt),
    ]
    if let parentID, !parentID.isEmpty { object["parentId"] = .string(parentID) }
    if let workspaceID { object["workspaceId"] = .string(workspaceID) }
    if let mode { object["mode"] = .string(mode) }
    if let permission { object["permission"] = .string(permission) }
    if let model { object["model"] = .string(model) }
    if let reasoningEffort { object["reasoningEffort"] = .string(reasoningEffort) }
    if let reuseSession { object["reuseSession"] = .bool(reuseSession) }
    if let teamRun { object["teamRun"] = .bool(teamRun) }
    if let goalRun { object["goalRun"] = .bool(goalRun) }
    if let skipVerification { object["skipVerification"] = .bool(skipVerification) }
    if let tags, !tags.isEmpty { object["tags"] = .array(tags.map(\.json)) }
    if let schedule { object["schedule"] = schedule.json }
    return .object(object)
  }
}

public enum BoardAction: Sendable, Equatable {
  case create(id: String, input: BoardNewTaskInput)
  case update(taskID: String, patch: BoardTaskPatch)
  case move(taskID: String, status: BoardColumn)
  case archive(taskID: String)
  case restore(taskID: String)
  case delete(taskID: String)
  case settle(taskID: String)
  case recordExternalOutcome(taskID: String, result: BoardExternalResult, initiatedBy: String, summary: String?)
  case resetVerification(taskID: String)
  case run(taskID: String)
  case rerun(taskID: String)
  case setSchedule(taskID: String, patch: BoardSchedulePatch)
  public static func createTask(
    input: BoardNewTaskInput,
    id: String = UUID().uuidString.lowercased()
  ) -> BoardAction { .create(id: id, input: input) }
  public var kind: String {
    switch self {
    case .create: "create"
    case .update: "update"
    case .move: "move"
    case .archive: "archive"
    case .restore: "restore"
    case .delete: "delete"
    case .settle: "settle"
    case .run: "run"
    case .rerun: "rerun"
    case .recordExternalOutcome: "record-external-outcome"
    case .resetVerification: "reset-verification"
    case .setSchedule: "set-schedule"
    }
  }
  public var json: JSONValue {
    switch self {
    case .create(let id, let input): return .object(["kind": .string(kind), "id": .string(id), "input": input.json])
    case .update(let taskID, let patch):
      return .object(["kind": .string(kind), "taskId": .string(taskID), "patch": patch.json])
    case .move(let taskID, let status):
      return .object(["kind": .string(kind), "taskId": .string(taskID), "status": .string(status.rawValue)])
    case .archive(let taskID), .restore(let taskID), .delete(let taskID),
         .settle(let taskID), .run(let taskID), .rerun(let taskID),
         .resetVerification(let taskID):
      return .object(["kind": .string(kind), "taskId": .string(taskID)])
    case .recordExternalOutcome(let taskID, let result, let initiatedBy, let summary):
      var object: [String: JSONValue] = [
        "kind": .string(kind), "taskId": .string(taskID), "result": .string(result.rawValue),
        "initiatedBy": .string(initiatedBy),
      ]
      if let summary, !summary.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        object["summary"] = .string(summary)
      }
      return .object(object)
    case .setSchedule(let taskID, let patch):
      return .object(["kind": .string(kind), "taskId": .string(taskID), "patch": patch.json])
    }
  }
}

public struct BoardCommand: Sendable, Equatable, Identifiable {
  public let requestID: String
  public let action: BoardAction
  public init(action: BoardAction, requestID: String = BoardCommand.makeRequestID()) {
    self.action = action; self.requestID = requestID
  }
  public var id: String { requestID }
  public static func makeRequestID() -> String { UUID().uuidString.lowercased() }
  public var payload: JSONValue { .object(["requestId": .string(requestID), "action": action.json]) }
}
