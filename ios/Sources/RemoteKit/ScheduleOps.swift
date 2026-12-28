import Foundation
import Observation

public enum ScheduleOpsMethod {
  public static let deliveryLimits = ProtocolV1.Method.scheduleDeliveryLimits
  public static let catalog = ProtocolV1.Method.scheduleCatalog
  public static let create = ProtocolV1.Method.scheduleCreate
  public static let list = ProtocolV1.Method.scheduleList
  public static let view = ProtocolV1.Method.scheduleView
  public static let history = ProtocolV1.Method.scheduleHistory
  public static let run = ProtocolV1.Method.scheduleRun
  public static let deleteInactive = ProtocolV1.Method.scheduleDeleteInactive
  public static let edit = ProtocolV1.Method.scheduleEdit
  public static let capability = ProtocolV1.scheduleCapability
  public static let codeNotFound = "schedule_not_found"
  public static let codeConflict = "schedule_conflict"
  public static let codeExecutionPending = "schedule_execution_pending"
  public static let codeCursorNotFound = "delivery_cursor_not_found"
}

public struct ScheduleInputFailure: Error, Sendable, Equatable, LocalizedError {
  public let message: String
  public init(_ message: String) { self.message = message }
  public var errorDescription: String? { message }
}

public enum ScheduleTimingInput: Sendable, Equatable {
  case after(seconds: Int)
  case atRFC3339(String)
  case atLocal(date: String, time: String, timeZone: String)
  case every(seconds: Int)
  case daily(time: String, timeZone: String)
  case weekly(time: String, timeZone: String, weekdays: [Int])
  case cron(expression: String, timeZone: String)
  case rrule(String)

  public var json: JSONValue {
    switch self {
    case .after(let seconds):
      return .object(["kind": .string("after"), "after_seconds": .int(seconds)])
    case .atRFC3339(let instant):
      return .object(["kind": .string("at"), "at": .string(instant)])
    case .atLocal(let date, let time, let timeZone):
      return .object(["kind": .string("at"), "at": .object(["date": .string(date), "time": .string(time), "time_zone": .string(timeZone)])])
    case .every(let seconds):
      return .object(["kind": .string("every"), "every_seconds": .int(seconds)])
    case .daily(let time, let timeZone):
      return .object(["kind": .string("daily"), "daily": .object(["time": .string(time), "time_zone": .string(timeZone)])])
    case .weekly(let time, let timeZone, let weekdays):
      return .object(["kind": .string("weekly"), "weekly": .object(["time": .string(time), "time_zone": .string(timeZone), "weekdays": .array(weekdays.sorted().map { .int($0) })])])
    case .cron(let expression, let timeZone):
      return .object(["kind": .string("cron"), "cron": .object(["expression": .string(expression), "time_zone": .string(timeZone)])])
    case .rrule(let rule):
      return .object(["kind": .string("rrule"), "rrule": .string(rule)])
    }
  }

  /// Rebuilds an editable timing input from a stored ScheduleRecord JSON (camelCase fields).
  public static func fromRecord(_ record: JSONValue) -> ScheduleTimingInput? {
    switch record.string("kind") {
    case "after":
      guard let seconds = record.intFromNumber("afterSeconds") else { return nil }
      return .after(seconds: seconds)
    case "at":
      guard let instant = record.nonEmpty("scheduledAt") else { return nil }
      return .atRFC3339(instant)
    case "every":
      guard let seconds = record.intFromNumber("everySeconds") else { return nil }
      return .every(seconds: seconds)
    case "daily":
      guard let time = record.nonEmpty("time") else { return nil }
      return .daily(time: time, timeZone: record.nonEmpty("timeZone") ?? "UTC")
    case "weekly":
      guard let time = record.nonEmpty("time") else { return nil }
      let days = record.array("weekdays").compactMap { $0.intValue ?? ($0.doubleValue.map { Int($0) }) }
      return .weekly(time: time, timeZone: record.nonEmpty("timeZone") ?? "UTC", weekdays: days)
    case "cron":
      guard let expression = record.nonEmpty("expression") else { return nil }
      return .cron(expression: expression, timeZone: record.nonEmpty("timeZone") ?? "UTC")
    case "rrule":
      guard let rule = record.nonEmpty("rrule") else { return nil }
      return .rrule(rule)
    default: return nil
    }
  }

  public func validationMessage() -> String? {
    switch self {
    case .after(let seconds) where seconds <= 0:
      return String(localized: "Delay must be at least 1 second.")
    case .atRFC3339(let value) where value.trimmingCharacters(in: .whitespaces).isEmpty:
      return String(localized: "Enter a future time.")
    case .atLocal(let date, let time, let zone):
      if !Self.isValidLocalDate(date) { return String(localized: "Date must be YYYY-MM-DD.") }
      if !Self.isValidClockTime(time) { return String(localized: "Time must be HH:mm or HH:mm:ss.") }
      if zone.trimmingCharacters(in: .whitespaces).isEmpty { return String(localized: "Time zone is required.") }
      return nil
    case .every(let seconds) where seconds < 60:
      return String(localized: "Fixed intervals must be at least 60 seconds.")
    case .daily(let time, let zone), .weekly(let time, let zone, _):
      if !Self.isValidClockTime(time) { return String(localized: "Time must be HH:mm or HH:mm:ss.") }
      if zone.trimmingCharacters(in: .whitespaces).isEmpty { return String(localized: "Time zone is required.") }
      if case .weekly(_, _, let days) = self {
        let set = Set(days)
        if days.isEmpty || set.count != days.count || days.contains(where: { $0 < 1 || $0 > 7 }) {
          return String(localized: "Weekdays must be unique values from 1 (Monday) to 7 (Sunday).")
        }
      }
      return nil
    case .cron(let expression, let zone):
      if expression.split(separator: " ", omittingEmptySubsequences: true).count != 5 {
        return String(localized: "Cron needs five fields: minute hour day month weekday.")
      }
      if zone.trimmingCharacters(in: .whitespaces).isEmpty { return String(localized: "Time zone is required.") }
      return nil
    case .rrule(let rule) where rule.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty:
      return String(localized: "RRULE text cannot be empty.")
    default: return nil
    }
  }

  public static func isValidClockTime(_ value: String) -> Bool {
    let parts = value.split(separator: ":", omittingEmptySubsequences: false)
    guard parts.count == 2 || parts.count == 3, parts[0].count == 2, parts[1].count == 2,
          let hour = Int(parts[0]), let minute = Int(parts[1]), (0..<24).contains(hour), (0..<60).contains(minute) else { return false }
    if parts.count == 3 {
      let secondsPart = parts[2].prefix(2)
      guard secondsPart.count == 2, let second = Int(secondsPart), (0..<60).contains(second) else { return false }
    }
    return true
  }

  public static func isValidLocalDate(_ value: String) -> Bool {
    let parts = value.split(separator: "-", omittingEmptySubsequences: false)
    return parts.count == 3 && parts[0].count == 4 && parts[1].count == 2 && parts[2].count == 2
      && Int(parts[0]) != nil && Int(parts[1]) != nil && Int(parts[2]) != nil
  }
}

public enum ScheduleTargetInput: Sendable, Equatable {
  case session(sessionID: String)
  case newOnce(create: JSONValue?)
  case newSession(create: JSONValue?)

  public var json: JSONValue {
    switch self {
    case .session(let id): return .object(["kind": .string("session"), "sessionId": .string(id)])
    case .newOnce(let create):
      var body: [String: JSONValue] = ["kind": .string("new_once")]
      if let create { body["create"] = create }
      return .object(body)
    case .newSession(let create):
      var body: [String: JSONValue] = ["kind": .string("new")]
      if let create { body["create"] = create }
      return .object(body)
    }
  }
}

public struct ScheduleTask: Sendable, Equatable, Identifiable {
  public let id: String
  public let title: String
  public let prompt: String
  public let kind: String
  public let status: String
  public let scheduledAt: String?
  public let createdAt: String?
  public let updatedAt: String?
  public let targetKind: String
  public let targetSessionID: String?
  public let executionActive: Bool
  public let everySeconds: Int?
  public let time: String?
  public let timeZone: String?
  public let weekdays: [Int]
  public let expression: String?
  public let recordJSON: JSONValue
  public var isPaused: Bool { status == "paused" }
  public var isActive: Bool { status == "active" }
  public var isEnded: Bool { status == "ended" }

  public init(json: JSONValue) {
    id = json.nonEmpty("id") ?? ""
    title = json.nonEmpty("title") ?? String(localized: "Untitled schedule")
    prompt = json.string("prompt") ?? ""
    kind = json.string("kind") ?? "unknown"
    status = json.string("status") ?? "active"
    scheduledAt = json.string("scheduledAt")
    createdAt = json.string("createdAt")
    updatedAt = json.string("updatedAt")
    let target = json["target"] ?? .null
    targetKind = target.string("kind") ?? "unknown"
    targetSessionID = target.string("sessionId")
    executionActive = json.bool("executionActive") == true
    everySeconds = json.intFromNumber("everySeconds")
    time = json.string("time")
    timeZone = json.string("timeZone")
    weekdays = json.array("weekdays").compactMap { $0.intValue ?? ($0.doubleValue.map { Int($0) }) }
    expression = json.string("expression")
    recordJSON = json
  }
  public init(
    id: String, title: String, prompt: String, kind: String, status: String,
    scheduledAt: String? = nil, updatedAt: String? = nil, recordJSON: JSONValue = .object([:])
  ) {
    self.id = id; self.title = title; self.prompt = prompt; self.kind = kind; self.status = status
    self.scheduledAt = scheduledAt; self.updatedAt = updatedAt; self.createdAt = nil
    self.targetKind = "unknown"; self.targetSessionID = nil; self.executionActive = false
    self.everySeconds = nil; self.time = nil; self.timeZone = nil; self.weekdays = []; self.expression = nil
    self.recordJSON = recordJSON
  }
  public static func parse(_ json: JSONValue) -> ScheduleTask? {
    guard let id = json.nonEmpty("id"), json.string("code") == nil, json["kind"] != nil else { return nil }
    return ScheduleTask(json: json)
  }
  public var timing: ScheduleTimingInput? { ScheduleTimingInput.fromRecord(recordJSON) }
  public var targetInput: ScheduleTargetInput? {
    switch targetKind {
    case "session": guard let targetSessionID else { return nil }; return .session(sessionID: targetSessionID)
    case "new_once": return .newOnce(create: nil)
    case "new": return .newSession(create: nil)
    default: return nil
    }
  }
  public var timingSummary: String {
    switch kind {
    case "after": return String(format: NSLocalizedString("Once, delayed by %@", comment: ""), Self.durationText(recordJSON.intFromNumber("afterSeconds") ?? 0))
    case "at": return String(format: NSLocalizedString("At %@", comment: ""), scheduledAt ?? "—")
    case "every": return String(format: NSLocalizedString("Every %@", comment: ""), Self.durationText(everySeconds ?? 0))
    case "daily": return String(format: NSLocalizedString("Daily at %@ (%@)", comment: ""), time ?? "—", timeZone ?? "UTC")
    case "weekly":
      let days = weekdays.sorted().map(String.init).joined(separator: ",")
      return String(format: NSLocalizedString("Weekly (%@) at %@ (%@)", comment: ""), days, time ?? "—", timeZone ?? "UTC")
    case "cron": return String(format: NSLocalizedString("Cron %@ (%@)", comment: ""), expression ?? "—", timeZone ?? "UTC")
    case "rrule": return "RRULE"
    default: return kind
    }
  }
  public static func durationText(_ seconds: Int) -> String {
    if seconds < 60 { return "\(max(0, seconds))s" }
    if seconds < 3600 { return seconds % 60 == 0 ? "\(seconds / 60)m" : "\(seconds / 60)m \(seconds % 60)s" }
    if seconds < 86400 { return seconds % 3600 == 0 ? "\(seconds / 3600)h" : "\(seconds / 3600)h \((seconds % 3600) / 60)m" }
    return "\(seconds / 86400)d"
  }
}

public enum ScheduleActiveFilter: String, Sendable, CaseIterable, Equatable {
  case all, active, inactive
  public var activeArgument: Bool? {
    switch self { case .all: return nil; case .active: return true; case .inactive: return false }
  }
}

public struct ScheduleListPage: Sendable, Equatable {
  public let items: [ScheduleTask]
  public let shown: Int
  public let total: Int
  public let limit: Int
  public let offset: Int
  public var hasMore: Bool { shown > 0 && offset + shown < total }
  public static func parse(_ json: JSONValue) -> ScheduleListPage? {
    guard json["items"]?.arrayValue != nil else { return nil }
    let items = json.array("items").compactMap(ScheduleTask.parse)
    let shown = json.intFromNumber("shown") ?? items.count
    return ScheduleListPage(
      items: items, shown: shown, total: json.intFromNumber("total") ?? items.count,
      limit: json.intFromNumber("limit") ?? max(1, items.count), offset: json.intFromNumber("offset") ?? 0)
  }
}

public struct SchedulePatchInput: Sendable, Equatable {
  public var title: String?
  public var prompt: String?
  public var timing: ScheduleTimingInput?
  public var target: ScheduleTargetInput?
  public var active: Bool?
  public init(title: String? = nil, prompt: String? = nil, timing: ScheduleTimingInput? = nil, target: ScheduleTargetInput? = nil, active: Bool? = nil) {
    self.title = title; self.prompt = prompt; self.timing = timing; self.target = target; self.active = active
  }
  public func validatedJSON() -> Result<JSONValue, ScheduleInputFailure> {
    var patch: [String: JSONValue] = [:]
    if let title {
      let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
      if trimmed.isEmpty || trimmed.count > 120 { return .failure(ScheduleInputFailure("Title must be 1–120 characters.")) }
      patch["title"] = .string(title)
    }
    if let prompt {
      let trimmed = prompt.trimmingCharacters(in: .whitespacesAndNewlines)
      if trimmed.isEmpty || prompt.count > 65_536 { return .failure(ScheduleInputFailure("Prompt must be non-empty and at most 65,536 characters.")) }
      patch["prompt"] = .string(prompt)
    }
    if let timing {
      if let problem = timing.validationMessage() { return .failure(ScheduleInputFailure(problem)) }
      patch["timing"] = timing.json
    }
    if case .session(let id)? = target, id.trimmingCharacters(in: .whitespaces).isEmpty {
      return .failure(ScheduleInputFailure("Choose a target session."))
    }
    if let target { patch["target"] = target.json }
    if let active { patch["active"] = .bool(active) }
    guard !patch.isEmpty else { return .failure(ScheduleInputFailure("Nothing changed.")) }
    return .success(.object(patch))
  }
}

public struct ScheduleDeliveryRecord: Sendable, Equatable, Identifiable {
  public let scheduledAt: String
  public let deliveredAt: String
  public let messageID: String
  public let targetSessionID: String
  public let prompt: String?
  public var id: String { messageID }
  public init?(json: JSONValue) {
    guard let messageID = json.nonEmpty("messageId"), let targetSessionID = json.nonEmpty("targetSessionId") else { return nil }
    self.messageID = messageID; self.targetSessionID = targetSessionID
    self.scheduledAt = json.string("scheduledAt") ?? ""
    self.deliveredAt = json.string("deliveredAt") ?? self.scheduledAt
    self.prompt = json.string("prompt")
  }
}

public struct ScheduleHistoryPage: Sendable, Equatable {
  public let records: [ScheduleDeliveryRecord]
  public let nextBefore: String?
  public let missCode: String?
  public let earlierRecordsUnavailable: Bool
  public let earlierRecordsPruned: Bool
  public static func parse(_ json: JSONValue) -> ScheduleHistoryPage? {
    if let code = json.nonEmpty("code") {
      return ScheduleHistoryPage(records: [], nextBefore: nil, missCode: code, earlierRecordsUnavailable: false, earlierRecordsPruned: false)
    }
    guard json["records"]?.arrayValue != nil else { return nil }
    return ScheduleHistoryPage(
      records: json.array("records").compactMap(ScheduleDeliveryRecord.init),
      nextBefore: json.nonEmpty("nextBefore"), missCode: nil,
      earlierRecordsUnavailable: json.bool("earlierRecordsUnavailable") == true,
      earlierRecordsPruned: json.bool("earlierRecordsPruned") == true)
  }
}

public enum ScheduleEditOutcome: Sendable, Equatable {
  case updated(ScheduleTask)
  case deleted(id: String, removed: Bool)
  case notFound(id: String)
  case conflict(id: String)
  case executionPending(id: String)
  case unrecognized

  public static func parse(_ json: JSONValue, expectID: String? = nil) -> ScheduleEditOutcome {
    if json.nonEmpty("code") == ScheduleOpsMethod.codeConflict {
      return .conflict(id: json.nonEmpty("id") ?? expectID ?? "")
    }
    if json.nonEmpty("code") == ScheduleOpsMethod.codeExecutionPending {
      return .executionPending(id: json.nonEmpty("id") ?? expectID ?? "")
    }
    if json.nonEmpty("code") == ScheduleOpsMethod.codeNotFound || json.nonEmpty("code") == ScheduleOpsMethod.codeCursorNotFound {
      return .notFound(id: json.nonEmpty("id") ?? expectID ?? "")
    }
    if json.bool("deleted") != nil {
      return .deleted(id: json.nonEmpty("id") ?? expectID ?? "", removed: json.bool("deleted") == true)
    }
    if let task = ScheduleTask.parse(json) { return .updated(task) }
    return .unrecognized
  }
}

public struct ScheduleConflictState: Sendable, Equatable {
  public enum Action: Sendable, Equatable {
    case patch(SchedulePatchInput)
    case delete
  }
  public let taskID: String
  public let action: Action
  public init(taskID: String, action: Action) { self.taskID = taskID; self.action = action }
}

@MainActor
@Observable
public final class ScheduleOpsStore {
  public private(set) var availability: OpsAvailability = .unknown
  public private(set) var tasks: [ScheduleTask] = []
  public private(set) var total = 0
  public private(set) var offset = 0
  public private(set) var filter: ScheduleActiveFilter = .all
  public private(set) var loading = false
  public private(set) var loadingMore = false
  public private(set) var mutationInFlight = false
  public private(set) var errorMessage: String?
  public private(set) var noticeMessage: String?
  public private(set) var conflict: ScheduleConflictState?
  public private(set) var history: [ScheduleDeliveryRecord] = []
  public private(set) var historyNextBefore: String?
  public private(set) var historyLoading = false
  public private(set) var historyNotice: String?
  public private(set) var historyMissCode: String?
  public private(set) var newSessionIntervalSeconds: Int?
  public let pageSize: Int

  private let transport: any OpsTransport
  private var generation = 0
  private var signalTask: Task<Void, Never>?
  private var eventDebounceTask: Task<Void, Never>?
  private var wasOffline = false

  public init(transport: any OpsTransport, pageSize: Int = 50) {
    self.transport = transport; self.pageSize = max(1, min(500, pageSize))
  }

  public var hasMore: Bool { tasks.count < total }

  public func startObserving() {
    guard signalTask == nil else { return }
    signalTask = Task { [weak self] in
      guard let self else { return }
      let stream = await self.transport.opsEventStream()
      for await signal in stream {
        if Task.isCancelled { break }
        await self.handleSignal(signal)
      }
    }
  }

  public func stop() {
    signalTask?.cancel(); signalTask = nil
    eventDebounceTask?.cancel(); eventDebounceTask = nil
    generation &+= 1
  }

  public func handleSignal(_ signal: BridgeSignal) async {
    switch signal {
    case .event(_, let topic, _) where topic == ProtocolV1.Topic.scheduleChanged:
      eventDebounceTask?.cancel()
      eventDebounceTask = Task { [weak self] in
        try? await Task.sleep(for: .milliseconds(250))
        guard !Task.isCancelled, let self else { return }
        await self.refresh(silent: true)
      }
    case .link(let state):
      if state.isLive {
        if wasOffline { wasOffline = false; await refresh(silent: true) }
      } else {
        wasOffline = true
      }
    default: break
    }
  }

  public func load(filter newFilter: ScheduleActiveFilter? = nil) async {
    if let newFilter { filter = newFilter }
    generation &+= 1
    let gen = generation
    loading = true
    defer { if gen == generation { loading = false } }
    await preflight()
    guard gen == generation, !availability.isUnavailable else { return }
    offset = 0
    await fetchPage(offset: 0, replace: true, gen: gen)
    await loadDeliveryLimits()
    startObserving()
  }

  public func refresh(silent: Bool = true) async {
    guard !availability.isUnavailable else { return }
    if loading || mutationInFlight { return }
    let gen = generation
    if !silent { loading = true }
    defer { if !silent && gen == generation { loading = false } }
    await fetchPage(offset: 0, replace: true, gen: gen, limitOverride: min(500, max(pageSize, tasks.count)))
  }

  public func loadMore() async {
    guard hasMore, !loading, !loadingMore, !availability.isUnavailable else { return }
    loadingMore = true
    defer { loadingMore = false }
    let gen = generation
    await fetchPage(offset: tasks.count, replace: false, gen: gen)
  }

  public func view(id: String) async -> ScheduleTask? {
    do {
      let body = try await transport.opsRequest(ScheduleOpsMethod.view, payload: .object(["id": .string(id)]))
      if let task = ScheduleTask.parse(body) { return task }
      if let code = body.nonEmpty("code"), code == ScheduleOpsMethod.codeNotFound { return nil }
      return nil
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.scheduleUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.scheduleUnavailable)
      }
      return nil
    }
  }

  public func create(title: String, prompt: String, timing: ScheduleTimingInput, target: ScheduleTargetInput?) async -> Bool {
    guard !mutationInFlight else { return false }
    let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
    let trimmedPrompt = prompt.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmedTitle.isEmpty, trimmedTitle.count <= 120 else { errorMessage = "Title must be 1–120 characters."; return false }
    guard !trimmedPrompt.isEmpty, prompt.count <= 65_536 else { errorMessage = "Prompt must be non-empty and at most 65,536 characters."; return false }
    if let problem = timing.validationMessage() { errorMessage = problem; return false }
    if case .session(let id)? = target, id.trimmingCharacters(in: .whitespaces).isEmpty {
      errorMessage = "Choose a target session."; return false
    }
    var body: [String: JSONValue] = ["title": .string(title), "prompt": .string(prompt), "timing": timing.json]
    if let target { body["target"] = target.json }
    return await runWrite(ScheduleOpsMethod.create, payload: .object(body), successNotice: String(localized: "Schedule created")) { [weak self] in
      guard let self else { return }
      await self.reloadAfterWrite()
    }
  }

  public func update(id: String, patch: SchedulePatchInput, expectedUpdatedAt: String? = nil, successNotice: String? = nil) async -> Bool {
    guard !mutationInFlight else { return false }
    switch patch.validatedJSON() {
    case .failure(let failure): errorMessage = failure.message; return false
    case .success(let patchJSON):
      var body: [String: JSONValue] = ["id": .string(id), "action": .string("update"), "patch": patchJSON]
      let stamp = expectedUpdatedAt ?? tasks.first(where: { $0.id == id })?.updatedAt
      if let stamp { body["expectedUpdatedAt"] = .string(stamp) }
      conflict = nil
      return await runWrite(ScheduleOpsMethod.edit, payload: .object(body), successNotice: successNotice ?? String(localized: "Schedule saved"), conflictAction: .patch(patch)) { [weak self] in
        guard let self else { return }
        await self.reloadAfterWrite()
      }
    }
  }

  public func setPaused(_ paused: Bool, task: ScheduleTask) async -> Bool {
    await update(id: task.id, patch: SchedulePatchInput(active: !paused), expectedUpdatedAt: task.updatedAt,
                 successNotice: paused ? String(localized: "Schedule paused") : String(localized: "Schedule resumed"))
  }

  public func delete(task: ScheduleTask) async -> Bool {
    guard !mutationInFlight else { return false }
    var body: [String: JSONValue] = ["id": .string(task.id), "action": .string("delete")]
    if let stamp = task.updatedAt { body["expectedUpdatedAt"] = .string(stamp) }
    conflict = nil
    return await runWrite(ScheduleOpsMethod.edit, payload: .object(body), successNotice: String(localized: "Schedule deleted"), conflictAction: .delete) { [weak self] in
      guard let self else { return }
      self.tasks.removeAll { $0.id == task.id }
      await self.reloadAfterWrite()
    }
  }

  public func runNow(task: ScheduleTask) async -> Bool {
    guard !mutationInFlight, !availability.isUnavailable else { return false }
    mutationInFlight = true
    defer { mutationInFlight = false }
    do {
      let body = try await transport.opsRequest(ScheduleOpsMethod.run, payload: .object(["id": .string(task.id)]))
      switch ScheduleEditOutcome.parse(body, expectID: task.id) {
      case .updated(let fresh):
        replaceInList(fresh)
        noticeMessage = String(localized: "Run started — delivery was handed to the target.")
        errorMessage = nil
        return true
      case .executionPending:
        noticeMessage = String(localized: "A run for this schedule is already pending.")
        errorMessage = nil
        return false
      case .notFound:
        tasks.removeAll { $0.id == task.id }
        noticeMessage = String(localized: "This schedule no longer exists.")
        errorMessage = nil
        return false
      default:
        errorMessage = "schedule.run: unexpected host reply"
        return false
      }
    } catch {
      settleError(error, fallback: "schedule.run failed")
      return false
    }
  }

  public func deleteInactive() async -> Bool {
    guard !mutationInFlight, !availability.isUnavailable else { return false }
    mutationInFlight = true
    defer { mutationInFlight = false }
    do {
      let body = try await transport.opsRequest(ScheduleOpsMethod.deleteInactive, payload: .object([:]))
      let count = body.intFromNumber("deleted") ?? 0
      noticeMessage = String(format: NSLocalizedString("Removed %lld ended schedule(s)", comment: ""), count)
      errorMessage = nil
      await reloadAfterWrite()
      return true
    } catch {
      settleError(error, fallback: "schedule.deleteInactive failed")
      return false
    }
  }

  /// Explicit user choice after a conflict: read the latest task, then apply the kept action once against its fresh stamp.
  public func reapplyConflict() async -> Bool {
    guard let conflict, !mutationInFlight else { return false }
    guard let fresh = await view(id: conflict.taskID) else {
      self.conflict = nil
      noticeMessage = String(localized: "The schedule no longer exists; it was not modified.")
      return false
    }
    switch conflict.action {
    case .patch(let patch):
      return await update(id: fresh.id, patch: patch, expectedUpdatedAt: fresh.updatedAt, successNotice: String(localized: "Reapplied to the latest version"))
    case .delete:
      return await delete(task: fresh)
    }
  }

  public func loadHistory(id: String, reset: Bool = true) async {
    guard !historyLoading else { return }
    historyLoading = true
    defer { historyLoading = false }
    var payload: [String: JSONValue] = ["id": .string(id), "limit": .int(50)]
    if !reset, let before = historyNextBefore { payload["before"] = .string(before) }
    do {
      let body = try await transport.opsRequest(ScheduleOpsMethod.history, payload: .object(payload))
      guard let page = ScheduleHistoryPage.parse(body) else { historyNotice = "Unreadable history reply"; return }
      if let miss = page.missCode {
        if reset { history = []; historyNextBefore = nil }
        historyMissCode = miss
        historyNotice = miss == ScheduleOpsMethod.codeCursorNotFound ? String(localized: "That history cursor is no longer retained.") : String(localized: "This schedule no longer exists.")
        return
      }
      historyMissCode = nil
      if reset { history = page.records }
      else {
        let known = Set(history.map(\.messageID))
        history.append(contentsOf: page.records.filter { !known.contains($0.messageID) })
      }
      historyNextBefore = page.nextBefore
      historyNotice = (page.earlierRecordsUnavailable || page.earlierRecordsPruned)
        ? String(localized: "Older deliveries are unavailable or pruned by host retention.") : nil
    } catch {
      let info = OpsErrorInfo.from(error)
      historyNotice = info.message
    }
  }

  public func loadDeliveryLimits() async {
    guard !availability.isUnavailable else { return }
    do {
      let body = try await transport.opsRequest(ScheduleOpsMethod.deliveryLimits, payload: .object([:]))
      newSessionIntervalSeconds = body.intFromNumber("newSessionIntervalSeconds")
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.scheduleUnavailable]) {
        availability = .unavailable(info.code ?? ProtocolV1.Code.scheduleUnavailable)
      }
    }
  }

  public func clearFeedback() { errorMessage = nil; noticeMessage = nil }

  private func fetchPage(offset pageOffset: Int, replace: Bool, gen: Int, limitOverride: Int? = nil) async {
    var payload: [String: JSONValue] = ["limit": .int(limitOverride ?? pageSize), "offset": .int(pageOffset)]
    if let active = filter.activeArgument { payload["active"] = .bool(active) }
    do {
      let body = try await transport.opsRequest(ScheduleOpsMethod.list, payload: .object(payload))
      guard gen == generation, let page = ScheduleListPage.parse(body) else { return }
      availability = .available
      if replace { tasks = page.items }
      else {
        let known = Set(tasks.map(\.id))
        tasks.append(contentsOf: page.items.filter { !known.contains($0.id) })
      }
      total = page.total
      offset = page.offset
      errorMessage = nil
    } catch {
      guard gen == generation else { return }
      settleError(error, fallback: "schedule.list failed")
    }
  }

  private func preflight() async {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(ScheduleOpsMethod.capability) {
      availability = .unavailable(ScheduleOpsMethod.capability)
    }
  }

  private func runWrite(_ method: String, payload: JSONValue, successNotice: String, conflictAction: ScheduleConflictState.Action? = nil, afterSuccess: () async -> Void) async -> Bool {
    mutationInFlight = true
    defer { mutationInFlight = false }
    do {
      let body = try await transport.opsRequest(method, payload: payload)
      let id = payload.nonEmpty("id")
      switch ScheduleEditOutcome.parse(body, expectID: id) {
      case .updated(let task):
        conflict = nil; replaceInList(task); noticeMessage = successNotice; errorMessage = nil
        await afterSuccess(); return true
      case .deleted(_, let removed):
        conflict = nil
        noticeMessage = removed ? successNotice : String(localized: "Schedule was already removed")
        errorMessage = nil
        await afterSuccess(); return removed
      case .notFound(let missingID):
        conflict = nil
        tasks.removeAll { $0.id == missingID }
        noticeMessage = String(localized: "Schedule no longer exists on the host.")
        errorMessage = nil
        return false
      case .conflict(let conflictID):
        // Host reports optimistic concurrency conflicts as a normal reply body, not an RPC error.
        if method == ScheduleOpsMethod.edit, let action = conflictAction {
          conflict = ScheduleConflictState(taskID: conflictID, action: action)
        }
        errorMessage = String(localized: "This schedule changed on another device. Reload or reapply your change.")
        return false
      case .executionPending:
        noticeMessage = String(localized: "This schedule is already running.")
        errorMessage = nil
        return false
      case .unrecognized:
        if ScheduleTask.parse(body) != nil {
          if let task = ScheduleTask.parse(body) { replaceInList(task) }
          noticeMessage = successNotice; errorMessage = nil
          await afterSuccess(); return true
        }
        errorMessage = "\(method): the host reply could not be read"
        return false
      }
    } catch {
      settleError(error, fallback: method)
      return false
    }
  }

  private func reloadAfterWrite() async {
    let gen = generation
    await fetchPage(offset: 0, replace: true, gen: gen, limitOverride: min(500, max(pageSize, tasks.count)))
  }

  private func replaceInList(_ task: ScheduleTask) {
    if let index = tasks.firstIndex(where: { $0.id == task.id }) { tasks[index] = task }
  }

  private func settleError(_ error: any Error, fallback: String) {
    let info = OpsErrorInfo.from(error)
    if info.isCapabilityGap([ProtocolV1.Code.scheduleUnavailable]) {
      availability = .unavailable(info.code ?? ProtocolV1.Code.scheduleUnavailable)
      errorMessage = nil
    } else {
      errorMessage = "\(info.code.map { "\($0): " } ?? "\(fallback): ")\(info.message)"
    }
  }
}
