import Foundation

public struct TeamMirrorLink: Equatable, Sendable {
  public let issueID: String
  public let issueNumber: Int
  public let agentName: String?
  public let agentID: String?
  public let leaseExpiresAt: Int?
  public init(
    issueID: String,
    issueNumber: Int,
    agentName: String? = nil,
    agentID: String? = nil,
    leaseExpiresAt: Int? = nil
  ) {
    self.issueID = issueID; self.issueNumber = issueNumber; self.agentName = agentName; self.agentID = agentID
    self.leaseExpiresAt = leaseExpiresAt
  }
  public init?(payload: BoardTeamPayload) {
    guard let issueNumber = payload.issueNumber else { return nil }
    self.init(
      issueID: payload.issueID, issueNumber: issueNumber,
      agentID: payload.agentID, leaseExpiresAt: payload.leaseExpiresAt)
  }
  public var reference: String { "#\(issueNumber)" }
  public func leaseWord() -> String? {
    guard let leaseExpiresAt else { return nil }
    let instant = Date(timeIntervalSince1970: TimeInterval(leaseExpiresAt) / 1000)
    return instant > Date()
      ? "lease ends " + RelativeTime.english(instant)
      : "lease ended " + RelativeTime.english(instant)
  }
  private static let pattern = try! NSRegularExpression(
    pattern: #"^Team issue (\S+) \(issue #(\d+)\) claimed for agent (.+)\.$"#)
  private static let lineOpening = "Team issue "
  public static func parse(prompt: String) -> TeamMirrorLink? {
    guard prompt.hasPrefix(lineOpening) else { return nil }
    let firstLine = prompt.split(separator: "\n", maxSplits: 1, omittingEmptySubsequences: false)
      .first.map(String.init) ?? ""
    let range = NSRange(firstLine.startIndex..., in: firstLine)
    guard let match = pattern.firstMatch(in: firstLine, range: range),
          let idRange = Range(match.range(at: 1), in: firstLine),
          let numberRange = Range(match.range(at: 2), in: firstLine),
          let number = Int(firstLine[numberRange])
    else { return nil }
    let agent = Range(match.range(at: 3), in: firstLine).map { String(firstLine[$0]) }
    return TeamMirrorLink(issueID: String(firstLine[idRange]), issueNumber: number, agentName: agent)
  }
  public static func of(_ card: BoardTask) -> TeamMirrorLink? {
    if let payload = card.team, let link = TeamMirrorLink(payload: payload) { return link }
    return parse(prompt: card.prompt)
  }
}

public enum WorkExecution: Equatable, Sendable {
  case thisHost(running: Bool)
  case anotherHost(hostID: String)
  case hostUnconfirmed(hostID: String)
  case noHost, person, unassigned
}

public enum WorkAssignee: Equatable, Sendable {
  case member(name: String, avatarURL: String?)
  case agent(name: String, hostOnline: Bool?)
  case unassigned, none
}

public struct WorkItem: Identifiable, Equatable, Sendable {
  public enum Source: Equatable, Sendable {
    case local, team, unresolvedMirror
  }
  public let source: Source
  public let card: BoardTask?
  public let issue: TeamIssue?
  public let link: TeamMirrorLink?
  public let assignee: WorkAssignee
  public let execution: WorkExecution
  public init(
    source: Source,
    card: BoardTask?,
    issue: TeamIssue?,
    link: TeamMirrorLink?,
    assignee: WorkAssignee,
    execution: WorkExecution
  ) {
    self.source = source; self.card = card; self.issue = issue; self.link = link; self.assignee = assignee
    self.execution = execution
  }
  public var id: String {
    if let issue { return "issue:" + issue.id }
    return "card:" + (card?.id ?? "")
  }
  public var isTeam: Bool { source != .local }
  public var issueID: String? { issue?.id ?? link?.issueID }
  public var teamReference: String? { issue?.reference ?? link?.reference }
  public var title: String {
    if let issue { return issue.title }
    guard let card else { return "" }
    if let link, card.title.hasPrefix(link.reference + " ") {
      return String(card.title.dropFirst(link.reference.count + 1))
    }
    return card.title
  }
  public var hubStatus: TeamIssueStatus? { issue?.statusKind }
  public var updatedAt: Date? {
    if let issue { return issue.updatedAt }
    return card?.updatedAt.map { Date(timeIntervalSince1970: TimeInterval($0) / 1000) }
  }
}

public enum WorkItems {
  public static func build(
    cards: [BoardTask],
    issues: [TeamIssue],
    members: [TeamMember],
    agents: [TeamHubAgent],
    boardKnown: Bool = true
  ) -> [WorkItem] {
    let byIssue = mirrors(in: cards)
    let issueByID = Dictionary(issues.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
    var result: [WorkItem] = []
    var placedIssues = Set<String>()
    for card in cards {
      guard let link = TeamMirrorLink.of(card) else {
        result.append(WorkItem(
          source: .local, card: card, issue: nil, link: nil, assignee: .none,
          execution: .thisHost(running: card.hasOpenExecution)))
        continue
      }
      if let issue = issueByID[link.issueID], byIssue[link.issueID]?.id == card.id, !placedIssues.contains(issue.id) {
        placedIssues.insert(issue.id)
        result.append(item(issue: issue, mirror: card, members: members, agents: agents))
      } else {
        result.append(WorkItem(
          source: .unresolvedMirror, card: card, issue: nil, link: link,
          assignee: mirrorAssignee(for: link, agents: agents),
          execution: .thisHost(running: card.hasOpenExecution)))
      }
    }
    let teamOnly = issues
      .filter { !placedIssues.contains($0.id) }
      .sorted { $0.updatedAt > $1.updatedAt }
    for issue in teamOnly {
      result.append(item(
        issue: issue, mirror: nil, members: members, agents: agents, boardKnown: boardKnown))
    }
    return result
  }
  public static func item(
    issue: TeamIssue,
    mirror: BoardTask?,
    members: [TeamMember],
    agents: [TeamHubAgent],
    boardKnown: Bool = true
  ) -> WorkItem {
    WorkItem(
      source: .team, card: mirror, issue: issue,
      link: mirror.flatMap(TeamMirrorLink.of),
      assignee: assignee(of: issue, members: members, agents: agents),
      execution: execution(of: issue, mirror: mirror, boardKnown: boardKnown))
  }
  public static func mirrorAssignee(for link: TeamMirrorLink, agents: [TeamHubAgent]) -> WorkAssignee {
    let known = link.agentID.flatMap { id in agents.first { $0.id == id } }
      ?? link.agentName.flatMap { name in agents.first { $0.name == name } }
    guard let name = known?.name ?? link.agentName else { return .unassigned }
    return .agent(name: name, hostOnline: known?.isHostOnline)
  }
  public static func mirrors(in cards: [BoardTask]) -> [String: BoardTask] {
    var chosen: [String: BoardTask] = [:]
    for card in cards {
      guard let link = TeamMirrorLink.of(card) else { continue }
      if let current = chosen[link.issueID], !prefers(card, over: current) { continue }
      chosen[link.issueID] = card
    }
    return chosen
  }
  private static func prefers(_ card: BoardTask, over other: BoardTask) -> Bool {
    if card.hasOpenExecution != other.hasOpenExecution { return card.hasOpenExecution }
    return (card.updatedAt ?? 0) > (other.updatedAt ?? 0)
  }
  public static func assignee(
    of issue: TeamIssue,
    members: [TeamMember],
    agents: [TeamHubAgent]
  ) -> WorkAssignee {
    switch issue.assigneeType {
    case .member:
      guard let id = issue.assigneeMemberID else { return .unassigned }
      let member = members.first { $0.id == id }
      return .member(name: member?.displayName ?? "A member", avatarURL: member?.avatarURL)
    case .agent:
      guard let id = issue.assigneeAgentID else { return .unassigned }
      let agent = agents.first { $0.id == id }
      return .agent(name: agent?.name ?? "An agent", hostOnline: agent?.isHostOnline)
    case .none: return .unassigned
    }
  }
  public static func execution(
    of issue: TeamIssue, mirror: BoardTask?, boardKnown: Bool = true
  ) -> WorkExecution {
    if let mirror { return .thisHost(running: mirror.hasOpenExecution) }
    if let host = issue.executingHostID, !host.isEmpty {
      return boardKnown ? .anotherHost(hostID: host) : .hostUnconfirmed(hostID: host)
    }
    switch issue.assigneeType {
    case .agent: return .noHost
    case .member: return .person
    case .none: return .unassigned
    }
  }
  public static func column(for status: TeamIssueStatus?) -> BoardColumn? {
    switch status {
    case .todo, .assigned, .waitingHost: return .todo
    case .running, .inReview: return .running
    case .done: return .done
    case .failed, .canceled: return .failed
    case .none: return nil
    }
  }
}

public struct AgentLens: Identifiable, Equatable, Sendable {
  public let agent: TeamHubAgent
  public let ownerName: String?
  public let current: TeamIssue?
  public let runsOnThisHost: Bool
  public let waiting: Int
  public var id: String { agent.id }
}

extension WorkItems {
  public static func agents(
    _ agents: [TeamHubAgent],
    members: [TeamMember],
    issues: [TeamIssue],
    cards: [BoardTask]
  ) -> [AgentLens] {
    let mirrors = mirrors(in: cards)
    return agents.map { agent in
      let assigned = issues.filter { $0.assigneeType == .agent && $0.assigneeAgentID == agent.id }
      let current = assigned
        .filter { $0.statusKind == .running }
        .max { $0.updatedAt < $1.updatedAt }
      return AgentLens(
        agent: agent,
        ownerName: members.first { $0.id == agent.ownerMemberID }?.displayName,
        current: current,
        runsOnThisHost: current.flatMap { mirrors[$0.id] }?.hasOpenExecution ?? false,
        waiting: assigned.filter { $0.statusKind == .waitingHost }.count)
    }
    .sorted { lhs, rhs in
      if lhs.agent.isHostOnline != rhs.agent.isHostOnline { return lhs.agent.isHostOnline }
      return lhs.agent.name.localizedCaseInsensitiveCompare(rhs.agent.name) == .orderedAscending
    }
  }
  public static func recent(_ issues: [TeamIssue], limit: Int = 8) -> [TeamIssue] {
    Array(issues.sorted { $0.updatedAt > $1.updatedAt }.prefix(limit))
  }
}
