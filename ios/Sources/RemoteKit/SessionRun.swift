import Foundation

public struct SessionRun: Sendable, Equatable {
  private let running: Set<String>
  private let extra: Set<String>
  private let childOnly: Set<String>
  private let workingUnder: [String: Set<String>]
  public init(
    sessions: [RemoteSession],
    liveTurnSessionID: String?,
    subagentRunningChildIDs: Set<String>,
    jobs: [JobView]
  ) {
    let lineage = Lineage(sessions)
    var ownAgent: Set<String> = []
    var rosterSubagents: Set<String> = []
    for session in sessions where session.agentRunning {
      ownAgent.insert(session.id)
      if session.origin == RemoteSession.subagentOrigin { rosterSubagents.insert(session.id) }
    }
    let childSeeds = subagentRunningChildIDs.filter { !$0.isEmpty }
    var seeds: Set<String> = childSeeds
    if let liveTurnSessionID, !liveTurnSessionID.isEmpty { seeds.insert(liveTurnSessionID) }
    for job in jobs {
      guard job.isActive, let owner = job.ownerSessionID, !owner.isEmpty else { continue }
      seeds.insert(owner)
    }
    var roster: Set<String> = []
    for id in ownAgent { lineage.light(id, into: &roster) }
    var extra: Set<String> = []
    var child: Set<String> = []
    for id in seeds {
      lineage.light(id, into: &extra)
      if childSeeds.contains(id) { lineage.lightAbove(id, into: &child) }
    }
    var ownTurn = ownAgent
    if let liveTurnSessionID, !liveTurnSessionID.isEmpty { ownTurn.insert(liveTurnSessionID) }
    var rosterChild: Set<String> = []
    for id in rosterSubagents { lineage.lightAbove(id, into: &rosterChild) }
    var workingUnder: [String: Set<String>] = [:]
    for id in rosterSubagents { lineage.fileUnderAncestors(id, into: &workingUnder) }
    for id in childSeeds { lineage.fileUnderAncestors(id, into: &workingUnder) }
    self.running = roster.union(extra); self.extra = extra
    self.childOnly = child.union(rosterChild).subtracting(ownTurn); self.workingUnder = workingUnder
  }
  public var runningIDs: Set<String> { running }
  public var extraRunningIDs: Set<String> { extra }
  public func runningSubagentIDs(of sessionID: String) -> Set<String> { workingUnder[sessionID] ?? [] }
  public func isRunning(_ sessionID: String) -> Bool { running.contains(sessionID) }
  public func isChildOnly(_ sessionID: String) -> Bool { childOnly.contains(sessionID) }
  public static let runningPhrase = "running"
  public static let subagentPhrase = "running a subagent"
  public func word(_ sessionID: String) -> String? {
    guard running.contains(sessionID) else { return nil }
    return childOnly.contains(sessionID) ? SessionRun.subagentPhrase : SessionRun.runningPhrase
  }
}

private struct Lineage {
  private let parent: [String: String]
  private let known: Set<String>
  init(_ sessions: [RemoteSession]) {
    var parent: [String: String] = [:]
    var known: Set<String> = []
    for session in sessions {
      known.insert(session.id)
      if let id = session.parentID { parent[session.id] = id }
    }
    self.parent = parent; self.known = known
  }
  func light(_ seed: String, into lit: inout Set<String>) {
    guard lit.insert(seed).inserted else { return }
    walk(from: seed, into: &lit)
  }
  func lightAbove(_ seed: String, into lit: inout Set<String>) { walk(from: seed, into: &lit) }
  func fileUnderAncestors(_ seed: String, into filed: inout [String: Set<String>]) {
    var cursor: String? = seed
    var seen: Set<String> = []
    while let id = cursor, known.contains(id), let up = parent[id] {
      guard known.contains(up), seen.insert(up).inserted else { break }
      filed[up, default: []].insert(seed)
      cursor = up
    }
  }
  private func walk(from seed: String, into lit: inout Set<String>) {
    var cursor: String? = seed
    while let id = cursor, known.contains(id), let up = parent[id] {
      guard known.contains(up), lit.insert(up).inserted else { break }
      cursor = up
    }
  }
}
