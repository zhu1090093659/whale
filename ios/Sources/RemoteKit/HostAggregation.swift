import Foundation

// MARK: - hostId deep links
public enum HostDeepLink {
  public static func sessionURL(
    sessionID: String,
    hostID: String? = nil,
    approvalID: String? = nil,
    questionKey: String? = nil
  ) -> URL? {
    guard let session = try? DeepLink.identifier(sessionID, field: "id", allowsSlash: false) else { return nil }
    var components = URLComponents()
    components.scheme = DeepLink.scheme
    components.host = "session"
    components.path = "/" + session
    var items: [URLQueryItem] = []
    if let raw = clean(approvalID) {
      guard let aid = try? DeepLink.identifier(raw, field: "aid", allowsSlash: false) else { return nil }
      items.append(URLQueryItem(name: "aid", value: aid))
    }
    if let raw = clean(hostID) {
      guard let host = try? DeepLink.identifier(raw, field: "hostId", allowsSlash: false) else { return nil }
      items.append(URLQueryItem(name: "hostId", value: host))
    }
    if let raw = clean(questionKey) {
      guard let key = try? DeepLink.identifier(raw, field: "key", allowsSlash: true) else { return nil }
      items.append(URLQueryItem(name: "key", value: key))
    }
    components.queryItems = items.isEmpty ? nil : items
    return components.url
  }

  public static func pushOpenURL(userInfo: [AnyHashable: Any]) -> URL? {
    let direct = clean(userInfo["s"] as? String)
    let fromURL: String? = {
      guard let raw = clean(userInfo["url"] as? String), let url = URL(string: raw),
            url.scheme?.lowercased() == DeepLink.scheme, url.host?.lowercased() == "session" else { return nil }
      return url.pathComponents.last
    }()
    guard let session = direct ?? fromURL else { return nil }
    let primary = clean(userInfo["aid"] as? String)
    let secondary = clean(userInfo["approvalId"] as? String)
    if let primary, let secondary, primary != secondary { return nil }
    let aid = primary ?? secondary
    let hostID = clean(userInfo["hostId"] as? String) ?? clean(userInfo["hostID"] as? String)
    let questionKey = clean(userInfo["questionKey"] as? String)
    guard var url = sessionURL(sessionID: session, hostID: hostID, approvalID: aid, questionKey: questionKey) else { return nil }
    guard let tag = clean(userInfo["hostTag"] as? String),
          let comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return url }
    var extra = comps
    var items = extra.queryItems ?? []
    items.append(URLQueryItem(name: "hostTag", value: tag))
    extra.queryItems = items
    url = extra.url ?? url
    return url
  }

  public static func hostID(from url: URL) -> String? { queryValue("hostId", in: url) }
  public static func hostTag(from url: URL) -> String? { queryValue("hostTag", in: url) }
  public static func questionKey(from url: URL) -> String? { queryValue("key", in: url) }
  public static func approvalID(from url: URL) -> String? { queryValue("aid", in: url) ?? queryValue("approvalId", in: url) }

  public static func urlRemovingApprovalAndHost(_ url: URL) -> URL {
    guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return url }
    let drop: Set<String> = ["aid", "approvalid", "hostid", "hosttag", "key"]
    components.queryItems = components.queryItems?.filter { !drop.contains($0.name.lowercased()) }
    if components.queryItems?.isEmpty == true { components.queryItems = nil }
    return components.url ?? url
  }

  private static func clean(_ raw: String?) -> String? {
    guard let value = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty else { return nil }
    return value
  }

  private static func queryValue(_ name: String, in url: URL) -> String? {
    guard let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems else { return nil }
    let matches = items.filter { $0.name.lowercased() == name.lowercased() }
    guard matches.count == 1 else { return nil }
    return clean(matches.first?.value)
  }
}

// MARK: - Pure multi-host aggregation models
public struct HostSessionSummaryRow: Equatable, Sendable, Identifiable {
  public let hostID: String
  public let sessionID: String
  public let title: String
  public let running: Bool
  public let updatedAt: Double
  public var id: String { "\(hostID):\(sessionID)" }
  public init(hostID: String, sessionID: String, title: String, running: Bool, updatedAt: Double) {
    self.hostID = hostID; self.sessionID = sessionID; self.title = title; self.running = running; self.updatedAt = updatedAt
  }
  public var deepLinkURL: URL? { HostDeepLink.sessionURL(sessionID: sessionID, hostID: hostID) }
}

public struct HostApprovalSummary: Equatable, Sendable {
  public let hostID: String
  public let approvalID: String
  public let sessionID: String
  public let toolName: String
  public let summary: String
  public let createdAt: Double?
  public var id: String { "\(hostID):\(approvalID)" }
  public init(hostID: String, approvalID: String, sessionID: String, toolName: String, summary: String, createdAt: Double? = nil) {
    self.hostID = hostID; self.approvalID = approvalID; self.sessionID = sessionID
    self.toolName = toolName; self.summary = summary; self.createdAt = createdAt
  }
}

public struct HostQuestionSummary: Equatable, Sendable {
  public let hostID: String
  public let key: String
  public let sessionID: String
  public let questionID: String
  public let title: String
  public init(hostID: String, key: String, sessionID: String, questionID: String, title: String) {
    self.hostID = hostID; self.key = key; self.sessionID = sessionID; self.questionID = questionID; self.title = title
  }
}

public struct HostFailureSummary: Equatable, Sendable {
  public let hostID: String
  public let jobID: String
  public let sessionID: String?
  public let label: String
  public let finishedAt: Double?
  public var id: String { "\(hostID):\(jobID)" }
  public init(hostID: String, jobID: String, sessionID: String?, label: String, finishedAt: Double?) {
    self.hostID = hostID; self.jobID = jobID; self.sessionID = sessionID; self.label = label; self.finishedAt = finishedAt
  }
}

public struct HostAggregateSummary: Equatable, Sendable {
  public let hostID: String
  public var isLive: Bool
  public var linkWord: String
  public var sessions: [HostSessionSummaryRow]
  public var approvals: [HostApprovalSummary]
  public var questions: [HostQuestionSummary]
  public var failedJobs: [HostFailureSummary]
  public var hostTag: String?
  public var lastUpdatedAt: Date?
  public var failureText: String?

  public init(
    hostID: String, isLive: Bool, linkWord: String,
    sessions: [HostSessionSummaryRow] = [], approvals: [HostApprovalSummary] = [],
    questions: [HostQuestionSummary] = [], failedJobs: [HostFailureSummary] = [],
    hostTag: String? = nil, lastUpdatedAt: Date? = nil, failureText: String? = nil
  ) {
    self.hostID = hostID; self.isLive = isLive; self.linkWord = linkWord
    self.sessions = sessions; self.approvals = approvals; self.questions = questions
    self.failedJobs = failedJobs; self.hostTag = hostTag; self.lastUpdatedAt = lastUpdatedAt; self.failureText = failureText
  }

  public var runningCount: Int { sessions.filter(\.running).count }
  public var waitingCount: Int { approvals.count + questions.count }
  public var failureCount: Int { failedJobs.count + (failureText == nil ? 0 : 1) }
  public var hasAttention: Bool { waitingCount > 0 || failureCount > 0 }

  public var statusLine: String {
    var parts: [String] = []
    if runningCount > 0 { parts.append("\(runningCount) running") }
    if approvals.count > 0 { parts.append("\(approvals.count) approval\(approvals.count == 1 ? "" : "s")") }
    if questions.count > 0 { parts.append("\(questions.count) question\(questions.count == 1 ? "" : "s")") }
    if failureCount > 0 { parts.append("\(failureCount) failed") }
    if parts.isEmpty { return isLive ? String(localized: "Idle") : linkWord }
    return parts.joined(separator: " · ")
  }

  public static func build(
    hostID: String, isLive: Bool, linkWord: String,
    sessions rawSessions: [RemoteSession],
    approvals rawApprovals: [SessionStore.ApprovalPrompt],
    questions rawQuestions: [QuestionRequest],
    jobs rawJobs: [JobView] = [],
    hostTag: String? = nil,
    lastUpdatedAt: Date? = Date(),
    failureText: String? = nil
  ) -> HostAggregateSummary {
    let visible = rawSessions.filter { $0.archived != true }
    let running = Roster.runningIDs(visible)
    let rows = visible.map {
      HostSessionSummaryRow(hostID: hostID, sessionID: $0.id, title: $0.title, running: !$0.isSubagent && running.contains($0.id), updatedAt: $0.updatedAt)
    }
    let approvals = rawApprovals.filter { !$0.isSettled && !$0.id.isEmpty && !$0.sessionID.isEmpty }.map {
      HostApprovalSummary(hostID: hostID, approvalID: $0.id, sessionID: $0.sessionID, toolName: $0.toolName, summary: $0.summary, createdAt: $0.createdAt)
    }
    let questions = rawQuestions.filter { !$0.key.isEmpty }.map { request in
      let first = request.questions.first
      let label = first?.header?.trimmingCharacters(in: .whitespacesAndNewlines)
      let title = (label?.isEmpty == false ? label! : (first?.question ?? request.key))
      return HostQuestionSummary(
        hostID: hostID, key: request.key, sessionID: request.sessionID,
        questionID: first?.id ?? "", title: title)
    }
    let failures = rawJobs.filter { $0.status == .failed }.sorted {
      ($0.finishedAt ?? $0.startedAt ?? 0) > ($1.finishedAt ?? $1.startedAt ?? 0)
    }.prefix(20).map {
      HostFailureSummary(hostID: hostID, jobID: $0.id, sessionID: $0.ownerSessionID, label: $0.title, finishedAt: $0.finishedAt)
    }
    return HostAggregateSummary(
      hostID: hostID, isLive: isLive, linkWord: linkWord, sessions: rows,
      approvals: approvals, questions: questions, failedJobs: Array(failures),
      hostTag: hostTag, lastUpdatedAt: lastUpdatedAt, failureText: failureText)
  }
}

public struct HostTodoItem: Equatable, Sendable, Identifiable {
  public enum Kind: String, Sendable, Equatable { case approval, question, failedJob, hostFailure }
  public let hostID: String
  public let hostAlias: String
  public let kind: Kind
  public let targetID: String
  public let sessionID: String?
  public let approvalID: String?
  public let questionKey: String?
  public let title: String
  public let detail: String
  public let timestamp: Double
  public var id: String { "\(hostID)|\(kind.rawValue)|\(targetID)" }
  public var deepLinkURL: URL? {
    guard let sessionID else { return nil }
    return HostDeepLink.sessionURL(sessionID: sessionID, hostID: hostID, approvalID: approvalID, questionKey: questionKey)
  }
  public init(
    hostID: String, hostAlias: String, kind: Kind, targetID: String,
    sessionID: String?, approvalID: String?, questionKey: String?,
    title: String, detail: String, timestamp: Double
  ) {
    self.hostID = hostID; self.hostAlias = hostAlias; self.kind = kind; self.targetID = targetID
    self.sessionID = sessionID; self.approvalID = approvalID; self.questionKey = questionKey
    self.title = title; self.detail = detail; self.timestamp = timestamp
  }
}

public struct MultiHostOverview: Equatable, Sendable {
  public let hostCount: Int
  public let liveHostCount: Int
  public let runningCount: Int
  public let waitingCount: Int
  public let failureCount: Int
  public let todos: [HostTodoItem]
  public let runningRows: [HostSessionSummaryRow]
}

public enum MultiHostAggregator {
  public static func overview(
    summaries: [HostAggregateSummary],
    aliases: [String: String],
    preferredOrder: [String] = []
  ) -> MultiHostOverview {
    var byID: [String: HostAggregateSummary] = [:]
    for summary in summaries { byID[summary.hostID] = summary }
    let orderedIDs = preferredOrder.filter { byID[$0] != nil } + byID.keys.filter { !preferredOrder.contains($0) }.sorted()
    let ordered = orderedIDs.compactMap { byID[$0] }
    var todos: [HostTodoItem] = []
    for summary in ordered {
      let stamp = (summary.lastUpdatedAt?.timeIntervalSince1970 ?? 0) * 1000
      let alias = aliases[summary.hostID] ?? summary.hostTag ?? summary.hostID
      for approval in summary.approvals {
        todos.append(HostTodoItem(
          hostID: summary.hostID, hostAlias: alias, kind: .approval, targetID: approval.approvalID,
          sessionID: approval.sessionID, approvalID: approval.approvalID, questionKey: nil,
          title: approval.summary, detail: approval.toolName,
          timestamp: approval.createdAt ?? stamp))
      }
      for question in summary.questions {
        todos.append(HostTodoItem(
          hostID: summary.hostID, hostAlias: alias, kind: .question, targetID: question.key,
          sessionID: question.sessionID, approvalID: nil, questionKey: question.key,
          title: question.title, detail: String(localized: "Waiting for an answer"), timestamp: stamp))
      }
      for failure in summary.failedJobs {
        todos.append(HostTodoItem(
          hostID: summary.hostID, hostAlias: alias, kind: .failedJob, targetID: failure.jobID,
          sessionID: failure.sessionID, approvalID: nil, questionKey: nil,
          title: failure.label, detail: String(localized: "Background job failed"), timestamp: failure.finishedAt ?? 0))
      }
      if let failure = summary.failureText, !summary.isLive {
        todos.append(HostTodoItem(
          hostID: summary.hostID, hostAlias: alias, kind: .hostFailure, targetID: summary.hostID,
          sessionID: nil, approvalID: nil, questionKey: nil,
          title: failure, detail: String(localized: "Host unreachable"), timestamp: stamp))
      }
    }
    let rank: [HostTodoItem.Kind: Int] = [.approval: 0, .question: 1, .failedJob: 2, .hostFailure: 3]
    let sorted = todos.sorted { left, right in
      let lr = rank[left.kind] ?? 9, rr = rank[right.kind] ?? 9
      if lr != rr { return lr < rr }
      if left.timestamp != right.timestamp { return left.timestamp > right.timestamp }
      if left.hostID != right.hostID { return left.hostID < right.hostID }
      return left.targetID < right.targetID
    }
    let runningRows = ordered.flatMap(\.sessions).filter(\.running).sorted {
      if $0.updatedAt != $1.updatedAt { return $0.updatedAt > $1.updatedAt }
      return $0.id < $1.id
    }
    return MultiHostOverview(
      hostCount: ordered.count,
      liveHostCount: ordered.filter(\.isLive).count,
      runningCount: ordered.reduce(0) { $0 + $1.runningCount },
      waitingCount: ordered.reduce(0) { $0 + $1.waitingCount },
      failureCount: ordered.reduce(0) { $0 + $1.failureCount },
      todos: sorted,
      runningRows: runningRows)
  }
}

public struct HostRefreshPolicy: Equatable, Sendable {
  public var autoInterval: TimeInterval
  public var eventMinimumGap: TimeInterval
  public init(autoInterval: TimeInterval = 20, eventMinimumGap: TimeInterval = 10) {
    self.autoInterval = autoInterval; self.eventMinimumGap = eventMinimumGap
  }
  public func shouldAutoRefresh(now: Date, lastAttempt: Date?) -> Bool {
    guard let lastAttempt else { return true }
    return now.timeIntervalSince(lastAttempt) >= autoInterval
  }
  public func shouldRefreshForEvent(now: Date, lastEventRefresh: Date?) -> Bool {
    guard let lastEventRefresh else { return true }
    return now.timeIntervalSince(lastEventRefresh) >= eventMinimumGap
  }
}
