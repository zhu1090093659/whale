import Foundation

public enum BoardColumn: String, Sendable, CaseIterable, Hashable {
  case backlog, todo, running, done, failed
  public static let displayOrder: [BoardColumn] = [.backlog, .todo, .running, .done, .failed]
  public var title: String {
    switch self {
    case .backlog: "Backlog"
    case .todo: "Todo"
    case .running: "Running"
    case .done: "Done"
    case .failed: "Failed"
    }
  }
}

public struct BoardTag: Sendable, Equatable, Hashable {
  public let name: String
  public let promptPrefix: String?
  public init(name: String, promptPrefix: String? = nil) { self.name = name; self.promptPrefix = promptPrefix }
  public var json: JSONValue {
    var object: [String: JSONValue] = ["name": .string(name)]
    if let promptPrefix, !promptPrefix.isEmpty { object["promptPrefix"] = .string(promptPrefix) }
    return .object(object)
  }
  static func parse(_ value: JSONValue) -> BoardTag? {
    guard let name = value.nonEmpty("name") else { return nil }
    return BoardTag(name: name, promptPrefix: value.nonEmpty("promptPrefix"))
  }
}

public struct BoardTeamPayload: Equatable, Sendable {
  public let issueID: String
  public let issueNumber: Int?
  public let leaseExpiresAt: Int?
  public let agentID: String?
  public init(issueID: String, issueNumber: Int? = nil, leaseExpiresAt: Int? = nil, agentID: String? = nil) {
    self.issueID = issueID; self.issueNumber = issueNumber; self.leaseExpiresAt = leaseExpiresAt; self.agentID = agentID
  }
  static func parse(_ value: JSONValue?) -> BoardTeamPayload? {
    guard let p = value?["task-board-team"], let issueID = p.nonEmpty("issueId") else { return nil }
    return BoardTeamPayload(
      issueID: issueID, issueNumber: BoardNumber.milliseconds(p["issueNumber"]),
      leaseExpiresAt: BoardNumber.milliseconds(p["leaseExpiresAt"]), agentID: p.nonEmpty("agentId"))
  }
}

public struct BoardTask: Sendable, Equatable, Identifiable {
  public let id, title, description, prompt: String
  public internal(set) var status: String
  public let createdAt, updatedAt: Int?
  public let parentID: String?
  public let tags: [BoardTag]
  public let schedule: BoardSchedule?
  public let executions: [BoardExecution]
  public let workspaceID, mode, permission, model, reasoningEffort: String?
  public let reuseSession, teamRun, goalRun: Bool
  public let skipVerification: Bool?
  public internal(set) var archivedAt: Int?
  public let hidden: Bool
  public let team: BoardTeamPayload?
  public init(
    id: String, title: String, description: String = "", prompt: String = "", status: String,
    createdAt: Int? = nil, updatedAt: Int? = nil, parentID: String? = nil, tags: [BoardTag] = [],
    schedule: BoardSchedule? = nil, executions: [BoardExecution] = [], workspaceID: String? = nil,
    mode: String? = nil, permission: String? = nil, model: String? = nil, reasoningEffort: String? = nil,
    reuseSession: Bool = false, teamRun: Bool = false, goalRun: Bool = false,
    skipVerification: Bool? = nil, archivedAt: Int? = nil, hidden: Bool = false, team: BoardTeamPayload? = nil
  ) {
    self.id = id; self.title = title; self.description = description; self.prompt = prompt; self.status = status
    self.createdAt = createdAt; self.updatedAt = updatedAt; self.parentID = parentID; self.tags = tags
    self.schedule = schedule; self.executions = executions; self.workspaceID = workspaceID; self.mode = mode
    self.permission = permission; self.model = model; self.reasoningEffort = reasoningEffort
    self.reuseSession = reuseSession; self.teamRun = teamRun; self.goalRun = goalRun
    self.skipVerification = skipVerification; self.archivedAt = archivedAt; self.hidden = hidden; self.team = team
  }
  func applying(_ patch: BoardTaskPatch, now: Int) -> BoardTask {
    func target(_ value: String?) -> String? {
      guard let value else { return nil }
      let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
      return trimmed.isEmpty ? nil : trimmed
    }
    let nextTags: [BoardTag]
    switch patch.tags {
    case .unchanged: nextTags = tags
    case .clear: nextTags = []
    case .set(let list): nextTags = list
    }
    return BoardTask(
      id: id,
      title: patch.title.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) } ?? title,
      description: patch.description.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) } ?? description,
      prompt: patch.prompt.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) } ?? prompt,
      status: status,
      createdAt: createdAt,
      updatedAt: now,
      parentID: parentID,
      tags: nextTags,
      schedule: schedule,
      executions: executions,
      workspaceID: patch.workspaceID != nil ? target(patch.workspaceID) : workspaceID,
      mode: patch.mode != nil ? target(patch.mode) : mode,
      permission: patch.permission != nil ? target(patch.permission) : permission,
      model: patch.model != nil ? target(patch.model) : model,
      reasoningEffort: patch.reasoningEffort != nil ? target(patch.reasoningEffort) : reasoningEffort,
      reuseSession: patch.reuseSession ?? reuseSession,
      teamRun: patch.teamRun ?? teamRun,
      goalRun: patch.goalRun ?? goalRun,
      skipVerification: patch.skipVerification ?? skipVerification,
      archivedAt: archivedAt,
      hidden: hidden,
      team: team
    )
  }
  public var column: BoardColumn? { BoardColumn(rawValue: status) }
  public var isArchived: Bool { archivedAt != nil }
  public var isOnBoard: Bool { !isArchived && !hidden }
  public var latestExecution: BoardExecution? { executions.last }
  public var hasOpenExecution: Bool { executions.contains(where: \.isOpen) }
  static func parse(_ v: JSONValue) -> BoardTask? {
    guard let id = v.nonEmpty("id") else { return nil }
    return BoardTask(
      id: id, title: v.string("title") ?? "", description: v.string("description") ?? "",
      prompt: v.string("prompt") ?? "", status: v.string("status") ?? "",
      createdAt: BoardNumber.milliseconds(v["createdAt"]), updatedAt: BoardNumber.milliseconds(v["updatedAt"]),
      parentID: v.string("parentId"), tags: v.array("tags").compactMap(BoardTag.parse),
      schedule: v["schedule"].flatMap(BoardSchedule.parse), executions: v.array("executions").compactMap(BoardExecution.parse),
      workspaceID: v.string("workspaceId"), mode: v.string("mode"), permission: v.string("permission"),
      model: v.string("model"), reasoningEffort: v.string("reasoningEffort"),
      reuseSession: v.bool("reuseSession") ?? false, teamRun: v.bool("teamRun") ?? false,
      goalRun: v.bool("goalRun") ?? false, skipVerification: v.bool("skipVerification"),
      archivedAt: BoardNumber.milliseconds(v["archivedAt"]), hidden: v.bool("hidden") ?? false,
      team: BoardTeamPayload.parse(v["integrations"]))
  }
}

public struct BoardSchedule: Sendable, Equatable {
  public let enabled: Bool
  public let mode: String
  public let cron, timeZone, endedReason, skippedReason: String?
  public let at, nextRunAt, lastTriggeredAt, maxRuns, endedAt, skippedAt: Int?
  public let runCount: Int
  public init(
    enabled: Bool, mode: String = "cron", cron: String? = nil, at: Int? = nil, timeZone: String? = nil,
    nextRunAt: Int? = nil, lastTriggeredAt: Int? = nil, runCount: Int = 0, maxRuns: Int? = nil,
    endedAt: Int? = nil, endedReason: String? = nil, skippedAt: Int? = nil, skippedReason: String? = nil
  ) {
    self.enabled = enabled; self.mode = mode; self.cron = cron; self.at = at; self.timeZone = timeZone
    self.nextRunAt = nextRunAt; self.lastTriggeredAt = lastTriggeredAt; self.runCount = runCount
    self.maxRuns = maxRuns; self.endedAt = endedAt; self.endedReason = endedReason
    self.skippedAt = skippedAt; self.skippedReason = skippedReason
  }
  public var isOnce: Bool { mode == "once" }
  public var plannedAt: Int? { isOnce ? at : nextRunAt }
  public var runBudget: Int? { isOnce ? 1 : maxRuns }
  public var isExhausted: Bool { runBudget.map { runCount >= $0 } ?? false }
  static func parse(_ v: JSONValue) -> BoardSchedule? {
    guard v.objectValue != nil else { return nil }
    return BoardSchedule(
      enabled: v.bool("enabled") ?? false, mode: v.string("mode") ?? "cron", cron: v.string("cron"),
      at: BoardNumber.milliseconds(v["at"]), timeZone: v.string("timeZone"),
      nextRunAt: BoardNumber.milliseconds(v["nextRunAt"]), lastTriggeredAt: BoardNumber.milliseconds(v["lastTriggeredAt"]),
      runCount: v.int("runCount") ?? 0, maxRuns: v.int("maxRuns"),
      endedAt: BoardNumber.milliseconds(v["endedAt"]), endedReason: v.string("endedReason"),
      skippedAt: BoardNumber.milliseconds(v["skippedAt"]), skippedReason: v.string("skippedReason"))
  }
}

public struct BoardExecutionSummary: Sendable, Equatable {
  public let text: String
  public let seq: Int
  public init(text: String, seq: Int) { self.text = text; self.seq = seq }
  static func parse(_ v: JSONValue) -> BoardExecutionSummary? {
    guard v.objectValue != nil, let text = v.string("text"), let seq = v.int("seq") else { return nil }
    return BoardExecutionSummary(text: text, seq: seq)
  }
}

public struct BoardExecution: Sendable, Equatable, Identifiable {
  public let id: String
  public let sessionID, result, error, initiatedBy: String?
  public let startedAt, endedAt: Int?
  public let external: Bool
  public let verification: BoardVerification?
  public let summary: BoardExecutionSummary?
  public init(
    id: String, sessionID: String? = nil, startedAt: Int? = nil, endedAt: Int? = nil,
    result: String? = nil, error: String? = nil, initiatedBy: String? = nil,
    external: Bool = false, verification: BoardVerification? = nil, summary: BoardExecutionSummary? = nil
  ) {
    self.id = id; self.sessionID = sessionID; self.startedAt = startedAt; self.endedAt = endedAt
    self.result = result; self.error = error; self.initiatedBy = initiatedBy
    self.external = external; self.verification = verification; self.summary = summary
  }
  public var isOpen: Bool { endedAt == nil }
  public var isExternal: Bool { external }
  static func parse(_ v: JSONValue) -> BoardExecution? {
    guard let id = v.nonEmpty("id") else { return nil }
    return BoardExecution(
      id: id, sessionID: v.string("sessionId"), startedAt: BoardNumber.milliseconds(v["startedAt"]),
      endedAt: BoardNumber.milliseconds(v["endedAt"]), result: v.string("result"),
      error: v.string("error"), initiatedBy: v.string("initiatedBy"),
      external: v.bool("external") ?? false, verification: v["verification"].flatMap(BoardVerification.parse),
      summary: v["summary"].flatMap(BoardExecutionSummary.parse))
  }
}

public struct BoardModelRoute: Sendable, Equatable, Hashable {
  public let provider, model: String
  public let reasoningEffort: String?
  public init(provider: String, model: String, reasoningEffort: String? = nil) {
    self.provider = provider; self.model = model; self.reasoningEffort = reasoningEffort
  }
  public var qualifiedModel: String { "\(provider)/\(model)" }
  static func parse(_ v: JSONValue) -> BoardModelRoute? {
    guard let provider = v.nonEmpty("provider"), let model = v.nonEmpty("model") else { return nil }
    return BoardModelRoute(provider: provider, model: model, reasoningEffort: v.nonEmpty("reasoningEffort"))
  }
}

public struct BoardModelCatalog: Sendable, Equatable {
  public let defaultRoute: BoardModelRoute?
  public let groups: [ModelProviderGroup]
  public init(defaultRoute: BoardModelRoute? = nil, groups: [ModelProviderGroup] = []) {
    self.defaultRoute = defaultRoute; self.groups = groups
  }
  public func model(provider: String, model: String) -> ModelChoice? {
    groups.first { $0.id == provider }?.models.first { $0.id == model }
  }
  public func efforts(provider: String, model: String) -> [ReasoningEffort] {
    self.model(provider: provider, model: model)?.reasoning?.efforts ?? []
  }
  public func defaultEffort(provider: String, model: String) -> String? {
    self.model(provider: provider, model: model)?.reasoning?.defaultEffort
  }
  static func parse(_ v: JSONValue) -> BoardModelCatalog {
    BoardModelCatalog(
      defaultRoute: v["default"].flatMap(BoardModelRoute.parse),
      groups: ModelProviderGroup.parseList(v.array("groups"), includeChoiceExtras: false))
  }
}

public struct BoardVerificationContract: Sendable, Equatable {
  public let enabled: Bool
  public let modelSource, requestedEffort, preset: String?
  public let route: BoardModelRoute?
  public let threshold: Double?
  public init(
    enabled: Bool, modelSource: String? = nil, route: BoardModelRoute? = nil,
    requestedEffort: String? = nil, preset: String? = nil, threshold: Double? = nil
  ) {
    self.enabled = enabled; self.modelSource = modelSource; self.route = route
    self.requestedEffort = requestedEffort; self.preset = preset; self.threshold = threshold
  }
  static func parse(_ v: JSONValue) -> BoardVerificationContract? {
    guard v.objectValue != nil else { return nil }
    return BoardVerificationContract(
      enabled: v.bool("enabled") ?? false, modelSource: v.string("modelSource"),
      route: v["route"].flatMap(BoardModelRoute.parse), requestedEffort: v.string("requestedEffort"),
      preset: v.string("preset"), threshold: v.double("threshold"))
  }
}

public struct BoardVerificationAttempt: Sendable, Equatable {
  public let index: Int
  public let at: Int?
  public let stage: String
  public let passed: Bool
  public let score, baseline: Double
  public let error, invalidReason: String?
  public init(
    index: Int = 0, at: Int? = nil, stage: String, passed: Bool = false,
    score: Double = 0, baseline: Double = 0, error: String? = nil, invalidReason: String? = nil
  ) {
    self.index = index; self.at = at; self.stage = stage; self.passed = passed
    self.score = score; self.baseline = baseline; self.error = error; self.invalidReason = invalidReason
  }
  static func parse(_ v: JSONValue) -> BoardVerificationAttempt? {
    guard v.objectValue != nil else { return nil }
    return BoardVerificationAttempt(
      index: v.int("index") ?? 0, at: BoardNumber.milliseconds(v["at"]), stage: v.string("stage") ?? "",
      passed: v.bool("passed") ?? false, score: v.double("score") ?? 0, baseline: v.double("baseline") ?? 0,
      error: v.string("error"), invalidReason: v.string("invalidReason"))
  }
}

public struct BoardVerification: Sendable, Equatable {
  public let contract: BoardVerificationContract?
  public let attempts: [BoardVerificationAttempt]
  public let inFlight: Bool
  public let applicability, failedReason: String?
  public let failedAt: Int?
  public init(
    contract: BoardVerificationContract? = nil, attempts: [BoardVerificationAttempt] = [],
    inFlight: Bool = false, applicability: String? = nil, failedReason: String? = nil, failedAt: Int? = nil
  ) {
    self.contract = contract; self.attempts = attempts; self.inFlight = inFlight
    self.applicability = applicability; self.failedReason = failedReason; self.failedAt = failedAt
  }
  public var isInFlight: Bool { inFlight }
  public var latestAttempt: BoardVerificationAttempt? { attempts.last }
  public var hasPassingQualityAttempt: Bool { attempts.contains { $0.stage == "quality" && $0.passed } }
  static func parse(_ v: JSONValue) -> BoardVerification? {
    guard v.objectValue != nil else { return nil }
    return BoardVerification(
      contract: v["contract"].flatMap(BoardVerificationContract.parse),
      attempts: v.array("attempts").compactMap(BoardVerificationAttempt.parse),
      inFlight: v.bool("inFlight") ?? false, applicability: v.string("applicability"),
      failedReason: v.string("failedReason"), failedAt: BoardNumber.milliseconds(v["failedAt"]))
  }
}

public struct BoardVerificationSettings: Sendable, Equatable {
  public let enabled: Bool
  public let model, reasoningEffort: String
  public init(enabled: Bool, model: String = "", reasoningEffort: String = "") {
    self.enabled = enabled; self.model = model; self.reasoningEffort = reasoningEffort
  }
  static func parse(_ v: JSONValue) -> BoardVerificationSettings? {
    guard v.objectValue != nil else { return nil }
    return BoardVerificationSettings(
      enabled: v.bool("enabled") ?? false, model: v.string("model") ?? "", reasoningEffort: v.string("reasoningEffort") ?? "")
  }
}

public struct BoardAcceptanceOptions: Sendable, Equatable {
  public let settings: BoardVerificationSettings?
  public let contract: BoardVerificationContract?
  public let catalog: BoardModelCatalog
  public init(
    settings: BoardVerificationSettings? = nil, contract: BoardVerificationContract? = nil,
    catalog: BoardModelCatalog = BoardModelCatalog()
  ) { self.settings = settings; self.contract = contract; self.catalog = catalog }
  static func parse(_ v: JSONValue) -> BoardAcceptanceOptions? {
    guard v.objectValue != nil else { return nil }
    return BoardAcceptanceOptions(
      settings: v["settings"].flatMap(BoardVerificationSettings.parse),
      contract: v["contract"].flatMap(BoardVerificationContract.parse),
      catalog: v["catalog"].map(BoardModelCatalog.parse) ?? BoardModelCatalog())
  }
}

public struct BoardCardDefaults: Sendable, Equatable {
  public let mode, permission, model, reasoningEffort: String?
  public init(mode: String? = nil, permission: String? = nil, model: String? = nil, reasoningEffort: String? = nil) {
    self.mode = mode; self.permission = permission; self.model = model; self.reasoningEffort = reasoningEffort
  }
  static func parse(_ v: JSONValue) -> BoardCardDefaults? {
    guard v.objectValue != nil else { return nil }
    return BoardCardDefaults(mode: v.string("mode"), permission: v.string("permission"), model: v.string("model"), reasoningEffort: v.string("reasoningEffort"))
  }
}

public struct BoardPower: Sendable, Equatable {
  public let phase: String
  public let enabled: Bool
  public let runningSessions, armedSchedules: Int
  public init(phase: String, enabled: Bool, runningSessions: Int = 0, armedSchedules: Int = 0) {
    self.phase = phase; self.enabled = enabled; self.runningSessions = runningSessions; self.armedSchedules = armedSchedules
  }
  static func parse(_ v: JSONValue) -> BoardPower? {
    guard v.objectValue != nil else { return nil }
    return BoardPower(
      phase: v.string("phase") ?? "", enabled: v.bool("enabled") ?? false,
      runningSessions: v.int("runningSessions") ?? 0, armedSchedules: v.int("armedSchedules") ?? 0)
  }
}

public struct BoardScheduler: Sendable, Equatable {
  public let timeZone: String
  public init(timeZone: String = "") { self.timeZone = timeZone }
  static func parse(_ v: JSONValue) -> BoardScheduler? {
    guard v.objectValue != nil else { return nil }
    return BoardScheduler(timeZone: v.string("timeZone") ?? "")
  }
}

public struct BoardSnapshot: Sendable, Equatable {
  public let schemaVersion: Int?
  public let revision: Int
  public internal(set) var tasks: [BoardTask]
  public let scheduler: BoardScheduler?
  public let power: BoardPower?
  public let sessionDefaultPermission: String?
  public let maxSubtaskDepth: Int?
  public let teamRunAvailable, goalRunEnabled: Bool?
  public let cardDefaults: BoardCardDefaults?
  public init(
    revision: Int, tasks: [BoardTask] = [], schemaVersion: Int? = nil, scheduler: BoardScheduler? = nil,
    power: BoardPower? = nil, sessionDefaultPermission: String? = nil, maxSubtaskDepth: Int? = nil,
    teamRunAvailable: Bool? = nil, goalRunEnabled: Bool? = nil, cardDefaults: BoardCardDefaults? = nil
  ) {
    self.revision = revision; self.tasks = tasks; self.schemaVersion = schemaVersion; self.scheduler = scheduler
    self.power = power; self.sessionDefaultPermission = sessionDefaultPermission; self.maxSubtaskDepth = maxSubtaskDepth
    self.teamRunAvailable = teamRunAvailable; self.goalRunEnabled = goalRunEnabled; self.cardDefaults = cardDefaults
  }
  public func task(id: String) -> BoardTask? { tasks.first { $0.id == id } }
  public var onBoardTasks: [BoardTask] { tasks.filter(\.isOnBoard) }
  public var archivedTasks: [BoardTask] { tasks.filter(\.isArchived) }
  public func groups(_ query: BoardQuery = BoardQuery()) -> [BoardGroup] {
    BoardColumn.displayOrder.map { col in BoardGroup(column: col, tasks: tasks.filter { $0.column == col && query.matches($0) }) }
  }
  public func merging(_ incoming: BoardSnapshot) -> BoardSnapshot {
    BoardSnapshot(
      revision: incoming.revision, tasks: RowMerge.merge(cached: tasks, incoming: incoming.tasks).rows,
      schemaVersion: incoming.schemaVersion ?? schemaVersion, scheduler: incoming.scheduler ?? scheduler,
      power: incoming.power ?? power, sessionDefaultPermission: incoming.sessionDefaultPermission ?? sessionDefaultPermission,
      maxSubtaskDepth: incoming.maxSubtaskDepth ?? maxSubtaskDepth, teamRunAvailable: incoming.teamRunAvailable ?? teamRunAvailable,
      goalRunEnabled: incoming.goalRunEnabled ?? goalRunEnabled, cardDefaults: incoming.cardDefaults ?? cardDefaults)
  }
  public func replacing(rows: [BoardTask], revision: Int) -> BoardSnapshot {
    BoardSnapshot(
      revision: revision, tasks: rows, schemaVersion: schemaVersion, scheduler: scheduler, power: power,
      sessionDefaultPermission: sessionDefaultPermission, maxSubtaskDepth: maxSubtaskDepth,
      teamRunAvailable: teamRunAvailable, goalRunEnabled: goalRunEnabled, cardDefaults: cardDefaults)
  }
  public static func parseResponse(_ payload: JSONValue) -> BoardSnapshot? {
    payload["snapshot"].flatMap { parse($0, fallbackRevision: payload.int("revision")) }
  }
  public static func parse(_ v: JSONValue, fallbackRevision: Int? = nil) -> BoardSnapshot? {
    guard v.objectValue != nil, let revision = v.int("revision") ?? fallbackRevision else { return nil }
    return BoardSnapshot(
      revision: revision, tasks: v.array("tasks").compactMap(BoardTask.parse),
      schemaVersion: v.int("schemaVersion"), scheduler: v["scheduler"].flatMap(BoardScheduler.parse),
      power: v["power"].flatMap(BoardPower.parse), sessionDefaultPermission: v.string("sessionDefaultPermission"),
      maxSubtaskDepth: v.int("maxSubtaskDepth"), teamRunAvailable: v.bool("teamRunAvailable"),
      goalRunEnabled: v.bool("goalRunEnabled"), cardDefaults: v["cardDefaults"].flatMap(BoardCardDefaults.parse))
  }
  public static func revision(in payload: JSONValue) -> Int? { payload.int("revision") }
  public func projecting(_ action: BoardAction) -> BoardSnapshot? {
    switch action {
    case .move(let taskID, let status):
      guard let i = tasks.firstIndex(where: { $0.id == taskID }) else { return nil }
      var next = self; next.tasks[i].status = status.rawValue; return next
    case .archive(let taskID):
      guard let i = tasks.firstIndex(where: { $0.id == taskID }), tasks[i].archivedAt == nil else { return nil }
      var next = self; next.tasks[i].archivedAt = BoardClock.now(); return next
    case .restore(let taskID):
      guard let i = tasks.firstIndex(where: { $0.id == taskID }), tasks[i].archivedAt != nil else { return nil }
      var next = self; next.tasks[i].archivedAt = nil; return next
    case .delete(let taskID):
      guard tasks.contains(where: { $0.id == taskID }) else { return nil }
      var next = self; next.tasks.removeAll { $0.id == taskID }; return next
    case .update(let taskID, let patch):
      guard let i = tasks.firstIndex(where: { $0.id == taskID }) else { return nil }
      var next = self; next.tasks[i] = tasks[i].applying(patch, now: BoardClock.now()); return next
    case .create, .settle, .resetVerification, .recordExternalOutcome, .run, .rerun, .setSchedule: return nil
    }
  }
}

public struct BoardGroup: Sendable, Equatable, Identifiable {
  public let column: BoardColumn
  public let tasks: [BoardTask]
  public init(column: BoardColumn, tasks: [BoardTask] = []) { self.column = column; self.tasks = tasks }
  public var id: String { column.rawValue }
  public var title: String { column.title }
  public var isEmpty: Bool { tasks.isEmpty }
}

public struct BoardQuery: Sendable, Equatable {
  public var tag: String?
  public var needle: String
  public var includeArchived: Bool
  public init(tag: String? = nil, needle: String = "", includeArchived: Bool = false) {
    self.tag = tag; self.needle = needle; self.includeArchived = includeArchived
  }
  public var isDefault: Bool {
    tag == nil && needle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !includeArchived
  }
  public func matches(_ task: BoardTask) -> Bool {
    if task.hidden || (task.isArchived && !includeArchived) { return false }
    if let tag, !tag.isEmpty, !task.tags.contains(where: { $0.name == tag }) { return false }
    let trimmed = needle.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return true }
    return task.title.localizedCaseInsensitiveContains(trimmed)
      || task.description.localizedCaseInsensitiveContains(trimmed)
      || task.prompt.localizedCaseInsensitiveContains(trimmed)
      || task.tags.contains { $0.name.localizedCaseInsensitiveContains(trimmed) }
  }
}

public struct BoardOptions: Sendable, Equatable {
  public let acceptance: BoardAcceptanceOptions?
  public let catalog: BoardModelCatalog?
  public let sessionDefaultPermission: String?
  public let cardDefaults: BoardCardDefaults?
  public let maxSubtaskDepth: Int?
  public let teamRunAvailable, goalRunEnabled: Bool?
  public init(
    acceptance: BoardAcceptanceOptions? = nil, catalog: BoardModelCatalog? = nil,
    sessionDefaultPermission: String? = nil, cardDefaults: BoardCardDefaults? = nil, maxSubtaskDepth: Int? = nil,
    teamRunAvailable: Bool? = nil, goalRunEnabled: Bool? = nil
  ) {
    self.acceptance = acceptance; self.catalog = catalog ?? acceptance?.catalog
    self.sessionDefaultPermission = sessionDefaultPermission
    self.cardDefaults = cardDefaults; self.maxSubtaskDepth = maxSubtaskDepth
    self.teamRunAvailable = teamRunAvailable; self.goalRunEnabled = goalRunEnabled
  }
  public static func parse(_ v: JSONValue) -> BoardOptions? {
    guard v.objectValue != nil else { return nil }
    let meta = v["meta"]
    let acceptance = v["verification"].flatMap(BoardAcceptanceOptions.parse)
    var directCatalog: BoardModelCatalog?
    if let raw = v["catalog"], raw.objectValue != nil {
      let parsed = BoardModelCatalog.parse(raw)
      if parsed.defaultRoute != nil || !parsed.groups.isEmpty { directCatalog = parsed }
    }
    return BoardOptions(
      acceptance: acceptance,
      catalog: directCatalog ?? acceptance?.catalog,
      sessionDefaultPermission: meta?.string("sessionDefaultPermission") ?? v.string("sessionDefaultPermission"),
      cardDefaults: meta?["cardDefaults"].flatMap(BoardCardDefaults.parse) ?? v["cardDefaults"].flatMap(BoardCardDefaults.parse),
      maxSubtaskDepth: meta?.int("maxSubtaskDepth") ?? v.int("maxSubtaskDepth"),
      teamRunAvailable: meta?.bool("teamRunAvailable") ?? v.bool("teamRunAvailable"),
      goalRunEnabled: meta?.bool("goalRunEnabled") ?? v.bool("goalRunEnabled"))
  }
}

enum BoardNumber {
  static func milliseconds(_ value: JSONValue?) -> Int? {
    guard let value else { return nil }
    if let int = value.intValue { return int }
    guard let double = value.doubleValue, double.isFinite, abs(double) < 9.0e15 else { return nil }
    return Int(double.rounded())
  }
}

enum BoardClock {
  static func now() -> Int { Int((Date().timeIntervalSince1970 * 1000).rounded()) }
}
