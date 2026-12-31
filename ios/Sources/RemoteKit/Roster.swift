import Foundation

public enum RosterGrouping: String, CaseIterable, Sendable {
  case single
  case workspace
  case workspaceTree
}

public enum RosterOrdering: String, CaseIterable, Sendable {
  case recent
  case manual
}

public struct RosterFilters: Equatable, Sendable {
  public var hideBlank: Bool
  public var hideSubagent: Bool
  public init(hideBlank: Bool = false, hideSubagent: Bool = false) {
    self.hideBlank = hideBlank
    self.hideSubagent = hideSubagent
  }
}

public struct RosterQuery: Equatable, Sendable {
  public var needle: String
  public var runningOnly: Bool
  public var filters: RosterFilters
  public var grouping: RosterGrouping
  public var ordering: RosterOrdering
  public var manualOrder: [String]
  public var names: [String: String]
  public var hostReach: SessionActivityReach
  public var pinned: [String]?
  public init(
    needle: String = "",
    runningOnly: Bool = false,
    filters: RosterFilters = RosterFilters(),
    grouping: RosterGrouping = .single,
    ordering: RosterOrdering = .recent,
    manualOrder: [String] = [],
    names: [String: String] = [:],
    pinned: [String]? = nil,
    hostReach: SessionActivityReach = .unknown
  ) {
    self.needle = needle
    self.runningOnly = runningOnly
    self.filters = filters
    self.grouping = grouping
    self.ordering = ordering
    self.manualOrder = manualOrder
    self.names = names
    self.pinned = pinned
    self.hostReach = hostReach
  }
}

public struct RosterRow: Identifiable, Sendable, Equatable {
  public let id: String
  public let label: String
  public let hasName: Bool
  public let workspaceShort: String?
  public let updatedAt: Double
  public let agentRunning: Bool
  public let subagentRunning: Bool
  public let connectionRunning: Bool
  public let waitingOnYou: Bool
  public let depth: Int
  public let hostReach: SessionActivityReach
  public let isSubagent: Bool
  public init(
    id: String,
    label: String,
    hasName: Bool,
    workspaceShort: String?,
    updatedAt: Double,
    agentRunning: Bool,
    subagentRunning: Bool = false,
    connectionRunning: Bool = false,
    waitingOnYou: Bool = false,
    depth: Int,
    hostReach: SessionActivityReach = .unknown,
    isSubagent: Bool = false
  ) {
    self.id = id
    self.label = label
    self.hasName = hasName
    self.workspaceShort = workspaceShort
    self.updatedAt = updatedAt
    self.agentRunning = agentRunning
    self.subagentRunning = subagentRunning
    self.connectionRunning = connectionRunning
    self.waitingOnYou = waitingOnYou
    self.depth = depth
    self.hostReach = hostReach
    self.isSubagent = isSubagent
  }
  public enum RunClaim: String, Hashable, Sendable {
    case running
    case unreachable
    case idle
  }
  public var runClaim: RunClaim {
    let lit = agentRunning || subagentRunning || connectionRunning
    guard lit else { return .idle }
    return hostReach.isSilent ? .unreachable : .running
  }
  public var isRunning: Bool { runClaim == .running }
  public var runningWord: String? {
    switch runClaim {
    case .running:
      if agentRunning || connectionRunning { return SessionRun.runningPhrase }
      return subagentRunning ? SessionRun.subagentPhrase : nil
    case .unreachable:
      return SessionPhaseWord.unreachable.word
    case .idle:
      return nil
    }
  }
  public var updatedDate: Date? {
    updatedAt > 0 ? Date(timeIntervalSince1970: updatedAt / 1000) : nil
  }
}

public enum RosterSectionHeader: Sendable, Equatable {
  case none
  case workspace(String)
  case unlabeledWorkspace
  public var title: String? {
    switch self {
    case .none: return nil
    case .workspace(let name): return name
    case .unlabeledWorkspace: return "Unlabeled workspace"
    }
  }
}

public struct RosterSection: Identifiable, Sendable, Equatable {
  public let id: String
  public let header: RosterSectionHeader
  public let rows: [RosterRow]
  public init(id: String, header: RosterSectionHeader, rows: [RosterRow]) {
    self.id = id
    self.header = header
    self.rows = rows
  }
}

public enum Roster {
  public static let maximumDepth = 4
  public static func runningIDs(_ sessions: [RemoteSession]) -> Set<String> {
    SessionRun(
      sessions: sessions,
      liveTurnSessionID: nil,
      subagentRunningChildIDs: [],
      jobs: []
    ).runningIDs
  }
  /// Only confirmed subagent edges participate in a cascade; forks and archived branches stay untouched.
  public static func subagentDescendants(_ sessions: [RemoteSession], of root: String) -> [String] {
    var children: [String: [String]] = [:]
    for row in sessions where row.isSubagent && row.archived != true {
      if let parent = row.parentID { children[parent, default: []].append(row.id) }
    }
    var seen: Set<String> = [root]
    var queue = [root]
    var index = 0
    while index < queue.count {
      for child in children[queue[index]] ?? [] where seen.insert(child).inserted { queue.append(child) }
      index += 1
    }
    return Array(queue.dropFirst())
  }

  // Deleting a registration does not delete session logs. Only the list projection drops a stale cwd.
  public static func displaySessions(
    _ sessions: [RemoteSession], workspaces: WorkspaceList?, names: [String: String],
    run: SessionRun? = nil, waiting: Set<String> = [], selectedID: String? = nil
  ) -> [RemoteSession] {
    guard let workspaces else { return sessions }
    let paths = Set(workspaces.workspaces.map { pathKey($0.path) })
    var keep = Set(sessions.compactMap(\.parentID))
    keep.formUnion(workspaces.pinnedSessionIDs)
    keep.formUnion(waiting)
    return sessions.compactMap { row in
      guard let path = row.workspacePath, !paths.contains(pathKey(path)) else { return row }
      if row.blank == true, !hasName(row, names: names), !row.agentRunning, run?.isRunning(row.id) != true,
         !row.isSubagent, row.parentID == nil, !keep.contains(row.id), row.id != selectedID { return nil }
      return RemoteSession(
        id: row.id, title: row.title, updatedAt: row.updatedAt, agentRunning: row.agentRunning,
        parentSessionId: row.parentSessionId, origin: row.origin, blank: row.blank, archived: row.archived)
    }
  }

  private static func pathKey(_ path: String) -> String {
    var key = path.trimmingCharacters(in: .whitespacesAndNewlines)
    if key.hasPrefix("\\\\") || (key.first?.isLetter == true && key.dropFirst().first == ":") {
      key = key.replacingOccurrences(of: "\\", with: "/").lowercased()
    }
    while key.count > 1 && key.hasSuffix("/") { key.removeLast() }
    return key
  }

  public static func sections(
    _ sessions: [RemoteSession],
    query: RosterQuery,
    run: SessionRun? = nil,
    pending: PendingInbox? = nil
  ) -> [RosterSection] {
    let running = runningIDs(sessions).union(run?.extraRunningIDs ?? [])
    let needle = nonEmpty(query.needle) ?? ""
    // Project badges onto visible ancestors without changing inbox counts or action targets.
    var pending = pending
    if query.filters.hideSubagent, let inbox = pending, !inbox.isEmpty {
      let parents = Dictionary(sessions.compactMap { row -> (String, String)? in
        guard row.isSubagent, let parent = row.parentID else { return nil }
        return (row.id, parent)
      }, uniquingKeysWith: { first, _ in first })
      var waiting = inbox.waitingSessionIDs
      for id in inbox.waitingSessionIDs {
        var current = id
        while let parent = parents[current], waiting.insert(parent).inserted { current = parent }
      }
      pending = PendingInbox(questions: inbox.questions, approvals: inbox.approvals,
                             waitingSessionIDs: waiting, runningCount: inbox.runningCount)
    }
    let kept = filtered(sessions, query: query, needle: needle, running: running)
    let ordered = ordered(
      kept,
      ordering: query.ordering,
      manualOrder: query.manualOrder,
      pinned: query.pinned ?? []
    )
    switch query.grouping {
    case .single:
      let rows = tree(ordered).map { session, depth in
        row(session, query: query, running: running, run: run, pending: pending, depth: depth)
      }
      return rows.isEmpty ? [] : [RosterSection(id: "all", header: .none, rows: rows)]
    case .workspace, .workspaceTree:
      return workspaceSections(
        ordered, query: query, running: running, run: run, pending: pending)
    }
  }
  public static func label(for session: RemoteSession, names: [String: String]) -> String {
    if let name = nonEmpty(names[session.id]) { return name }
    if let title = nonEmpty(session.title) { return title }
    if session.isSubagent { return SessionHeader.untitledSubagent }
    if let workspace = workspaceShortName(session.workspacePath) { return workspace }
    return SessionHeader.untitled
  }
  // Number of root (non-child) rows a roster draws; subagent children do not inflate the count.
  public static func topLevelRowCount(_ sections: [RosterSection]) -> Int {
    sections.reduce(0) { total, section in total + section.rows.filter { $0.depth == 0 }.count }
  }
  public static func topLevelSessionCount(_ sessions: [RemoteSession]) -> Int {
    let present = Set(sessions.map { $0.id })
    return sessions.filter { session in
      guard let parent = session.parentID else { return true }
      return !present.contains(parent)
    }.count
  }
  public static func hasName(_ session: RemoteSession, names: [String: String]) -> Bool {
    nonEmpty(names[session.id]) != nil || nonEmpty(session.title) != nil
  }
  private static func nonEmpty(_ text: String?) -> String? {
    guard let text, !text.isEmpty else { return nil }
    let utf8 = text.utf8
    if let first = utf8.first, let last = utf8.last,
       first > 0x20 && first < 0x80 && last > 0x20 && last < 0x80 {
      return text
    }
    let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
    return value.isEmpty ? nil : value
  }
  public static func workspaceShortName(_ cwd: String?) -> String? {
    guard let cwd, !cwd.isEmpty else { return nil }
    let path: String
    let utf8 = cwd.utf8
    if let first = utf8.first, let last = utf8.last,
       first > 0x20 && first < 0x80 && last > 0x20 && last < 0x80 {
      path = cwd
    } else {
      path = cwd.trimmingCharacters(in: .whitespaces)
    }
    guard !path.isEmpty else { return nil }
    var end = path.utf8.endIndex
    let start = path.utf8.startIndex
    while end > path.utf8.index(after: start), path.utf8[path.utf8.index(before: end)] == 0x2F {
      end = path.utf8.index(before: end)
    }
    if end == path.utf8.index(after: start), path.utf8[start] == 0x2F { return "/" }
    var slash = end
    while slash > start {
      let prev = path.utf8.index(before: slash)
      if path.utf8[prev] == 0x2F {
        return String(path[slash..<end])
      }
      slash = prev
    }
    return String(path[start..<end])
  }
  public static func workspaceNames(_ paths: [String]) -> [String] {
    let shorts = paths.map { workspaceShortName($0) ?? $0 }
    var uses: [String: Int] = [:]
    for short in shorts { uses[short, default: 0] += 1 }
    return zip(paths, shorts).map { path, short in
      uses[short] == 1 ? short : qualifiedName(path, short: short)
    }
  }
  public static func ordered(
    _ sessions: [RemoteSession],
    ordering: RosterOrdering,
    manualOrder: [String],
    pinned: [String] = []
  ) -> [RemoteSession] {
    let base: [RemoteSession]
    switch ordering {
    case .recent:
      base = sessions.sorted(by: recencyFirst)
    case .manual:
      var rank: [String: Int] = [:]
      for (index, id) in manualOrder.enumerated() where rank[id] == nil { rank[id] = index }
      base = sessions.sorted { lhs, rhs in
        let left = rank[lhs.id] ?? Int.max
        let right = rank[rhs.id] ?? Int.max
        if left != right { return left < right }
        return recencyFirst(lhs, rhs)
      }
    }
    guard !pinned.isEmpty else { return base }
    var position: [String: Int] = [:]
    for (index, id) in pinned.enumerated() where position[id] == nil { position[id] = index }
    let promoted = base.filter { position[$0.id] != nil }
    let rest = base.filter { position[$0.id] == nil }
    return promoted.sorted { (position[$0.id] ?? 0) < (position[$1.id] ?? 0) } + rest
  }
  private static func recencyFirst(_ lhs: RemoteSession, _ rhs: RemoteSession) -> Bool {
    if lhs.updatedAt != rhs.updatedAt { return lhs.updatedAt > rhs.updatedAt }
    return lhs.id < rhs.id
  }
  public static func spliced(_ order: [String], visible: [String]) -> [String] {
    let onScreen = Set(visible)
    var out: [String] = []
    var inserted = false
    for id in order {
      if onScreen.contains(id) {
        if !inserted {
          out.append(contentsOf: visible)
          inserted = true
        }
      } else {
        out.append(id)
      }
    }
    if !inserted { out.append(contentsOf: visible) }
    return out
  }
  public static func moved(
    _ ids: [String],
    fromOffsets source: IndexSet,
    toOffset destination: Int
  ) -> [String] {
    let lifted = source.filter { ids.indices.contains($0) }.sorted()
    guard !lifted.isEmpty else { return ids }
    let moving = lifted.map { ids[$0] }
    var remaining = ids
    for index in lifted.reversed() { remaining.remove(at: index) }
    let before = lifted.filter { $0 < destination }.count
    let insertAt = max(0, min(remaining.count, destination - before))
    remaining.insert(contentsOf: moving, at: insertAt)
    return remaining
  }

  // MARK: - Internals
  private static func baseEligible(_ session: RemoteSession, filters: RosterFilters) -> Bool {
    if session.archived == true { return false }
    if filters.hideBlank, session.blank == true { return false }
    if filters.hideSubagent, session.isSubagent { return false }
    return true
  }
  private static func filtered(
    _ sessions: [RemoteSession],
    query: RosterQuery,
    needle: String,
    running: Set<String>
  ) -> [RemoteSession] {
    let eligible = sessions.filter { baseEligible($0, filters: query.filters) }
    guard query.runningOnly || !needle.isEmpty else { return eligible }
    let byID = Dictionary(sessions.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
    let eligibleIDs = Set(eligible.map { $0.id })
    var keep: Set<String> = []
    var matched: [String] = []
    for session in eligible {
      if query.runningOnly, !running.contains(session.id) { continue }
      if !needle.isEmpty, !searchableText(session, query: query).localizedCaseInsensitiveContains(needle) { continue }
      keep.insert(session.id)
      matched.append(session.id)
    }
    // Ancestor chain keeps a matching subagent grouped under its parent(s).
    for id in matched {
      var cursor = byID[id]?.parentID
      var seen: Set<String> = [id]
      while let current = cursor, seen.insert(current).inserted {
        if eligibleIDs.contains(current) { keep.insert(current) }
        cursor = byID[current]?.parentID
      }
    }
    // A matching parent's subagent subtree stays available for search drill-down.
    if !needle.isEmpty {
      var children: [String: [String]] = [:]
      for session in eligible {
        if session.isSubagent, let parent = session.parentID { children[parent, default: []].append(session.id) }
      }
      var frontier = matched
      while !frontier.isEmpty {
        var next: [String] = []
        for parent in frontier {
          for child in children[parent] ?? [] where keep.insert(child).inserted {
            next.append(child)
          }
        }
        frontier = next
      }
    }
    return sessions.filter { keep.contains($0.id) }
  }
  private static func searchableText(_ session: RemoteSession, query: RosterQuery) -> String {
    let workspace = workspaceShortName(session.workspacePath) ?? ""
    return session.id + "\n" + label(for: session, names: query.names) + "\n" + workspace
  }
  private static func row(
    _ session: RemoteSession,
    query: RosterQuery,
    running: Set<String>,
    run: SessionRun?,
    pending: PendingInbox?,
    depth: Int,
    precomputedWorkspaceShort: String?? = nil
  ) -> RosterRow {
    let lit = !session.agentRunning && running.contains(session.id)
    let childReason = run.map { $0.isChildOnly(session.id) } ?? true
    let wsShort: String? = if let precomputedWorkspaceShort {
      precomputedWorkspaceShort
    } else {
      workspaceShortName(session.workspacePath)
    }
    let resolvedName = nonEmpty(query.names[session.id]) ?? nonEmpty(session.title)
    let rowLabel = resolvedName ?? (session.isSubagent ? SessionHeader.untitledSubagent : (wsShort ?? SessionHeader.untitled))
    return RosterRow(
      id: session.id,
      label: rowLabel,
      hasName: resolvedName != nil,
      workspaceShort: wsShort,
      updatedAt: session.updatedAt,
      agentRunning: session.agentRunning,
      subagentRunning: lit && childReason,
      connectionRunning: lit && !childReason,
      waitingOnYou: pending?.isWaiting(session.id) ?? false,
      depth: min(depth, maximumDepth),
      hostReach: query.hostReach,
      isSubagent: session.isSubagent
    )
  }
  private static func sectionID(for path: String?) -> String {
    guard let path else { return "cwd:<unlabeled>" }
    return "cwd:" + path
  }
  private static func qualifiedName(_ path: String, short: String) -> String {
    var trimmed = path.trimmingCharacters(in: .whitespaces)
    while trimmed.count > 1, trimmed.hasSuffix("/") { trimmed.removeLast() }
    let parts = trimmed.split(separator: "/").map(String.init)
    guard parts.count >= 2 else { return short }
    return parts.suffix(2).joined(separator: "/")
  }
  private static func workspaceSections(
    _ sessions: [RemoteSession],
    query: RosterQuery,
    running: Set<String>,
    run: SessionRun?,
    pending: PendingInbox?
  ) -> [RosterSection] {
    var order: [String] = []
    var groups: [String: [RemoteSession]] = [:]
    for session in sessions {
      let id = sectionID(for: session.workspacePath)
      if groups[id] == nil { order.append(id) }
      groups[id, default: []].append(session)
    }
    var uses: [String: Int] = [:]
    for id in order {
      let short = workspaceShortName(groups[id]?.first?.workspacePath) ?? ""
      uses[short, default: 0] += 1
    }
    return order.compactMap { id in
      guard let members = groups[id], let first = members.first else { return nil }
      let path = first.workspacePath
      let groupShort = path.flatMap { workspaceShortName($0) }
      let header: RosterSectionHeader
      if let path, let short = groupShort {
        header = .workspace(uses[short] == 1 ? short : qualifiedName(path, short: short))
      } else {
        header = .unlabeledWorkspace
      }
      let flattened: [(RemoteSession, Int)] = tree(members)
      let rows = flattened.map {
        row($0.0, query: query, running: running, run: run, pending: pending, depth: $0.1,
            precomputedWorkspaceShort: .some(groupShort))
      }
      return RosterSection(id: id, header: header, rows: rows)
    }
  }
  private static func tree(_ sessions: [RemoteSession]) -> [(RemoteSession, Int)] {
    let present = Set(sessions.map(\.id))
    var children: [String: [RemoteSession]] = [:]
    var roots: [RemoteSession] = []
    for session in sessions {
      if let parent = session.parentID, present.contains(parent) {
        children[parent, default: []].append(session)
      } else {
        roots.append(session)
      }
    }
    var out: [(RemoteSession, Int)] = []
    var seen: Set<String> = []
    func walk(_ session: RemoteSession, _ depth: Int) {
      guard seen.insert(session.id).inserted else { return }
      out.append((session, depth))
      for child in children[session.id] ?? [] { walk(child, depth + 1) }
    }
    for root in roots { walk(root, 0) }
    for session in sessions where !seen.contains(session.id) { walk(session, 0) }
    return out
  }
}

public enum RosterRender {
  public enum Empty: Sendable, Equatable {
    case notConnected
    case listing
    case noSessions
    case noMatches
  }
  public enum Body: Sendable, Equatable {
    case rows
    case empty(Empty)
  }
  public static func body(
    rowCount: Int,
    sessionsEmpty: Bool,
    link: LinkState,
    rosterAsked: Bool
  ) -> Body {
    rowCount > 0
      ? .rows
      : .empty(empty(sessionsEmpty: sessionsEmpty, link: link, rosterAsked: rosterAsked))
  }
  public static func empty(
    sessionsEmpty: Bool,
    link: LinkState,
    rosterAsked: Bool
  ) -> Empty {
    if sessionsEmpty && !link.isLive { return .notConnected }
    if sessionsEmpty && !rosterAsked { return .listing }
    if sessionsEmpty { return .noSessions }
    return .noMatches
  }
  public static func showsControls(rowCount: Int, link: LinkState) -> Bool {
    link.isLive || rowCount > 0
  }
}

public enum SessionHeader {
  public static let untitled = "Untitled session"
  public static let untitledSubagent = "Subagent session"
  public static func name(_ hostName: String?) -> String {
    let trimmed = hostName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    return trimmed.isEmpty ? untitled : trimmed
  }
}

public enum RosterRowAction: String, Sendable, Equatable, CaseIterable {
  case pin
  case unpin
  case rename
  case fork
  case archive
  case copySessionID
}

public struct RosterRowMenuItem: Identifiable, Sendable, Equatable {
  public let action: RosterRowAction
  public let title: String
  public var id: String { action.rawValue }
  public init(action: RosterRowAction, title: String) {
    self.action = action
    self.title = title
  }
}

public enum RosterRowMenu {
  public static func items(
    capabilities: Set<String>,
    pinnedSessionIDs: [String]?,
    sessionID: String,
    isRunning: Bool
  ) -> [RosterRowMenuItem] {
    let admin = capabilities.contains(ProtocolV1.sessionAdminCapability)
    var items: [RosterRowMenuItem] = []
    if admin, let pinnedSessionIDs {
      let isPinned = pinnedSessionIDs.contains(sessionID)
      items.append(RosterRowMenuItem(action: isPinned ? .unpin : .pin, title: isPinned ? "Unpin" : "Pin"))
    }
    if admin {
      items.append(RosterRowMenuItem(action: .rename, title: "Rename…"))
    }
    if capabilities.contains(ProtocolV1.forkCapability) {
      items.append(RosterRowMenuItem(action: .fork, title: "Fork into a new session"))
    }
    if admin {
      items.append(RosterRowMenuItem(
        action: .archive,
        title: isRunning ? "Archive… (stops this run)" : "Archive…"
      ))
    }
    items.append(RosterRowMenuItem(action: .copySessionID, title: "Copy Session ID"))
    return items
  }
  public static func archiveMessage(isRunning: Bool, name: String) -> String {
    if isRunning {
      return "\(name) is running. Archiving it stops this run first, then takes the session off "
        + "the list. It can be unarchived from the desktop; this phone offers no undo here."
    }
    return "\(name) is taken off the roster. The host keeps it, and archiving is reversible from "
      + "the desktop; this phone offers no undo here."
  }
}

public struct Workspace: Sendable, Equatable, Identifiable {
  public let id: String
  public let path: String
  public let title: String
  public let createdAt: Double?
  public let updatedAt: Double?
  public init(
    id: String,
    path: String,
    title: String? = nil,
    createdAt: Double? = nil,
    updatedAt: Double? = nil
  ) {
    self.id = id
    self.path = path
    let stated = title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    self.title = stated.isEmpty ? (Roster.workspaceShortName(path) ?? path) : stated
    self.createdAt = createdAt
    self.updatedAt = updatedAt
  }
  public static func parse(_ value: JSONValue) -> Workspace? {
    guard let object = value.objectValue else { return nil }
    guard let id = object["id"]?.stringValue, !id.isEmpty else { return nil }
    guard let raw = object["path"]?.stringValue else { return nil }
    let path = raw.trimmingCharacters(in: .whitespaces)
    guard !path.isEmpty else { return nil }
    let stated = object["title"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
    return Workspace(
      id: id,
      path: path,
      title: (stated?.isEmpty ?? true) ? nil : stated,
      createdAt: object["createdAt"]?.doubleValue,
      updatedAt: object["updatedAt"]?.doubleValue
    )
  }
}

public struct WorkspaceList: Sendable, Equatable {
  public let workspaces: [Workspace]
  public let archivedSessionIDs: [String]
  public let pinnedSessionIDs: [String]
  public init(
    workspaces: [Workspace] = [],
    archivedSessionIDs: [String] = [],
    pinnedSessionIDs: [String] = []
  ) {
    self.workspaces = workspaces
    self.archivedSessionIDs = archivedSessionIDs
    self.pinnedSessionIDs = pinnedSessionIDs
  }
  public var isEmpty: Bool { workspaces.isEmpty }
  public func workspace(id: String) -> Workspace? { workspaces.first { $0.id == id } }
  public static func parse(_ payload: JSONValue) -> WorkspaceList? {
    guard let object = payload.objectValue, let rows = object["workspaces"]?.arrayValue else {
      return nil
    }
    func ids(_ key: String) -> [String] {
      (object[key]?.arrayValue ?? []).compactMap { $0.stringValue }
    }
    return WorkspaceList(
      workspaces: rows.compactMap(Workspace.parse),
      archivedSessionIDs: ids("archivedSessionIds"),
      pinnedSessionIDs: ids("pinnedSessionIds")
    )
  }
}

public enum SessionTitles {
  public static let maximumBatch = 100
  public static let pageSize = 50
  public static func request(ids: [String]) -> JSONValue {
    .object(["ids": .array(ids.map { .string($0) })])
  }
  public static func parse(_ payload: JSONValue) -> [String: String] {
    guard let titles = payload["titles"]?.objectValue else { return [:] }
    return titles.mapValues { $0.stringValue ?? "" }
  }
  public static func frontier(_ displayed: [String], requested: Set<String>) -> Int {
    var index = 0
    while index < displayed.count, requested.contains(displayed[index]) { index += 1 }
    return index
  }
  public static func nextBatch(
    _ displayed: [String],
    requested: Set<String>,
    startingAt index: Int,
    limit: Int = SessionTitles.pageSize
  ) -> [String] {
    guard index >= 0, index < displayed.count, limit > 0 else { return [] }
    let cap = min(limit, maximumBatch)
    var batch: [String] = []
    var seen: Set<String> = []
    var cursor = index
    while cursor < displayed.count, batch.count < cap {
      let id = displayed[cursor]
      if !requested.contains(id), seen.insert(id).inserted { batch.append(id) }
      cursor += 1
    }
    return batch
  }
}
