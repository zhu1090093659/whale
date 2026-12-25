import Foundation

public struct MessageActor: Sendable, Equatable, Codable {
  public enum Kind: String, Sendable, Codable {
    case human, agent, system
  }
  public let kind: Kind
  public let sourceKind: String
  public let sessionID: String?
  public let label: String?
  public init(kind: Kind, sourceKind: String, sessionID: String? = nil, label: String? = nil) {
    self.kind = kind; self.sourceKind = sourceKind; self.sessionID = sessionID; self.label = label
  }
  public static let settledSourceKind = "subagent-settled"
}

extension MessageActor {
  public static func derived(fromSource source: JSONValue?) -> MessageActor? {
    guard let sourceKind = source?.string("kind"), !sourceKind.isEmpty else { return nil }
    let sender = source?.string("senderSessionId").flatMap { $0.isEmpty ? nil : $0 }
    switch sourceKind {
    case "user", "user-approval": return MessageActor(kind: .human, sourceKind: sourceKind)
    case "agent-message": return MessageActor(kind: .agent, sourceKind: sourceKind, sessionID: sender)
    case settledSourceKind: return MessageActor(kind: .agent, sourceKind: sourceKind, sessionID: sender)
    default: return MessageActor(kind: .system, sourceKind: sourceKind)
    }
  }
  public static func parse(_ json: JSONValue) -> MessageActor? {
    guard let rawKind = json.string("kind"), let kind = Kind(rawValue: rawKind) else { return nil }
    return MessageActor(
      kind: kind,
      sourceKind: json.string("sourceKind") ?? "",
      sessionID: json.string("sessionId").flatMap { $0.isEmpty ? nil : $0 },
      label: json.string("label").flatMap { $0.isEmpty ? nil : $0 }
    )
  }
  public static func from(entry: JSONValue, data: JSONValue) -> MessageActor? {
    if let explicit = entry["actor"] ?? data["actor"], let actor = parse(explicit) { return actor }
    return derived(fromSource: data["source"] ?? entry["source"])
  }
  public var isSettleNotice: Bool { sourceKind == Self.settledSourceKind }
  public var speaksForAChild: Bool { kind == .agent && sessionID != nil }
}

public struct SubagentSpawn: Sendable, Equatable {
  public let childID: String
  public let label: String?
  public let mode: String?
  public let callID: String?
  public init(childID: String, label: String? = nil, mode: String? = nil, callID: String? = nil) {
    self.childID = childID; self.label = label; self.mode = mode; self.callID = callID
  }
  public static func parse(_ payload: JSONValue) -> SubagentSpawn? {
    guard let childID = payload.string("childId"), !childID.isEmpty else { return nil }
    return SubagentSpawn(
      childID: childID,
      label: payload.string("label").flatMap { $0.isEmpty ? nil : $0 },
      mode: payload.string("mode").flatMap { $0.isEmpty ? nil : $0 },
      callID: payload.string("callId").flatMap { $0.isEmpty ? nil : $0 }
    )
  }
}

public struct SubagentThreadRow: Sendable, Equatable, Identifiable {
  public enum Kind: String, Sendable, Equatable {
    case reply, notice
  }
  public var seq: Int
  public var kind: Kind
  public var text: String
  public var actor: MessageActor?
  public var time: Double?
  public var id: Int { seq }
  public init(seq: Int, kind: Kind, text: String, actor: MessageActor? = nil, time: Double? = nil) {
    self.seq = seq; self.kind = kind; self.text = text; self.actor = actor; self.time = time
  }
}

public struct SubagentThread: Sendable, Equatable, Identifiable {
  public enum State: String, Sendable, Equatable, Codable {
    case restored, running, settled, failed
  }
  public var childID: String
  public var callID: String?
  public var label: String?
  public var mode: String?
  public var state: State
  var rosterManagedState = false
  public var anchorSeq: Int
  public var createdAt: Double?
  public var replies: [SubagentThreadRow]
  public var process: [TranscriptItem]
  public var id: String { childID }
  public init(
    childID: String,
    callID: String? = nil,
    label: String? = nil,
    mode: String? = nil,
    state: State = .restored,
    anchorSeq: Int = 0,
    createdAt: Double? = nil,
    replies: [SubagentThreadRow] = [],
    process: [TranscriptItem] = []
  ) {
    self.childID = childID; self.callID = callID; self.label = label; self.mode = mode; self.state = state
    self.anchorSeq = anchorSeq; self.createdAt = createdAt; self.replies = replies; self.process = process
  }
  public var title: String {
    if let label, !label.isEmpty { return label }
    return String(childID.suffix(8))
  }
  public var eventCount: Int { process.isEmpty ? replies.count : process.count }
  public var isLoaded: Bool { !process.isEmpty }
  public func elapsed(now: Date = Date()) -> TimeInterval? {
    guard let createdAt, createdAt > 0 else { return nil }
    let started = Date(timeIntervalSince1970: createdAt / 1000)
    return max(0, (endDate(now: now) ?? now).timeIntervalSince(started))
  }
  private func endDate(now: Date) -> Date? {
    guard state != .running else { return nil }
    guard let stamp = replies.last(where: { $0.kind == .notice })?.time, stamp > 0 else { return nil }
    return Date(timeIntervalSince1970: stamp / 1000)
  }
  public var tokens: Int? { process.compactMap(\.totalTokens).max() }
}

public struct ThreadAnchors: Sendable {
  private var computedAt: UInt64?
  private var callIDs: Set<String> = []
  public init() {}
  public mutating func unanchored(
    _ threads: [SubagentThread],
    in rows: [TranscriptItem],
    revision: UInt64
  ) -> [SubagentThread] {
    if computedAt != revision {
      callIDs = Set(rows.compactMap { $0.kind == .toolCall ? $0.callID : nil })
      computedAt = revision
    }
    let anchors = callIDs
    return threads.filter { thread in
      guard let callID = thread.callID else { return true }
      return !anchors.contains(callID)
    }
  }
}

public struct SubagentThreads: Sendable, Equatable {
  public static let concurrentLimit = 3
  public private(set) var threads: [SubagentThread] = []
  public private(set) var expanded: [String] = []
  public init() {}
  public var isEmpty: Bool { threads.isEmpty }
  public func thread(forCall callID: String) -> SubagentThread? {
    guard !callID.isEmpty else { return nil }
    return threads.first { $0.callID == callID }
  }
  public func thread(childID: String) -> SubagentThread? {
    guard !childID.isEmpty else { return nil }
    return threads.first { $0.childID == childID }
  }
  public func isExpanded(_ childID: String) -> Bool { expanded.contains(childID) }
  public mutating func catalog(
    childID: String,
    callID: String? = nil,
    label: String? = nil,
    mode: String? = nil,
    seq: Int = 0,
    createdAt: Double? = nil,
    restored: Bool = false
  ) {
    guard !childID.isEmpty else { return }
    if let index = threads.firstIndex(where: { $0.childID == childID }) {
      if threads[index].callID == nil, let callID { threads[index].callID = callID }
      if let label { threads[index].label = label }
      if let mode { threads[index].mode = mode }
      if let createdAt { threads[index].createdAt = createdAt }
      if !restored {
        if threads[index].state == .restored { threads[index].state = .running }
        threads[index].rosterManagedState = false
      }
      return
    }
    threads.append(SubagentThread(
      childID: childID, callID: callID, label: label, mode: mode, state: restored ? .restored : .running,
      anchorSeq: seq, createdAt: createdAt
    ))
  }
  public mutating func restoreRosterChildren(_ sessions: [RemoteSession], parentID: String) {
    for session in sessions
    where session.parentID == parentID && session.origin == RemoteSession.subagentOrigin {
      let rosterState: SubagentThread.State = session.agentRunning ? .running : .restored
      guard let index = threads.firstIndex(where: { $0.childID == session.id }) else {
        threads.append(SubagentThread(childID: session.id, state: rosterState))
        threads[threads.count - 1].rosterManagedState = true
        continue
      }
      if threads[index].state == .settled || threads[index].state == .failed {
        threads[index].rosterManagedState = false
        continue
      }
      if threads[index].rosterManagedState || threads[index].state == .restored {
        threads[index].state = rosterState
        threads[index].rosterManagedState = true
      }
    }
  }
  @discardableResult
  public mutating func reply(
    childID: String,
    seq: Int,
    text: String,
    actor: MessageActor? = nil,
    time: Double? = nil
  ) -> Bool {
    guard !childID.isEmpty, !text.isEmpty else { return false }
    guard let index = threads.firstIndex(where: { $0.childID == childID }) else {
      threads.append(SubagentThread(
        childID: childID, state: .running, anchorSeq: seq,
        replies: [SubagentThreadRow(seq: seq, kind: .reply, text: text, actor: actor, time: time)]
      ))
      return true
    }
    if threads[index].rosterManagedState {
      threads[index].rosterManagedState = false
      threads[index].state = .running
    }
    guard !threads[index].replies.contains(where: { $0.seq == seq }) else { return false }
    threads[index].replies.append(
      SubagentThreadRow(seq: seq, kind: .reply, text: text, actor: actor, time: time))
    return true
  }
  @discardableResult
  public mutating func settle(
    childID: String,
    seq: Int,
    text: String,
    time: Double? = nil
  ) -> Bool {
    guard !childID.isEmpty else { return false }
    guard let index = threads.firstIndex(where: { $0.childID == childID }) else { return false }
    if !threads[index].replies.contains(where: { $0.seq == seq }) {
      threads[index].replies.append(
        SubagentThreadRow(seq: seq, kind: .notice, text: text, time: time))
    }
    threads[index].rosterManagedState = false
    if threads[index].state != .failed { threads[index].state = .settled }
    return true
  }
  @discardableResult
  public mutating func settleUnattributed(seq: Int, text: String) -> Bool {
    let running = threads.filter { $0.state == .running }
    guard running.count == 1, let childID = running.first?.childID else { return false }
    return settle(childID: childID, seq: seq, text: text)
  }
  @discardableResult
  public mutating func failed(callID: String) -> Bool {
    guard let index = threads.firstIndex(where: { $0.callID == callID }) else { return false }
    threads[index].rosterManagedState = false
    threads[index].state = .failed
    return true
  }
  @discardableResult
  public mutating func attach(process rows: [TranscriptItem], to childID: String) -> Bool {
    guard let index = threads.firstIndex(where: { $0.childID == childID }) else { return false }
    threads[index].process = rows
    return true
  }
  public mutating func expand(_ childID: String) -> [String] {
    guard thread(childID: childID) != nil, !expanded.contains(childID) else { return [] }
    expanded.append(childID)
    var closed: [String] = []
    while expanded.count > Self.concurrentLimit { closed.append(expanded.removeFirst()) }
    return closed
  }
  public mutating func collapse(_ childID: String) {
    expanded.removeAll { $0 == childID }
  }
  public mutating func merge(_ incoming: [SubagentThread]) {
    for thread in incoming {
      guard let index = threads.firstIndex(where: { $0.childID == thread.childID }) else {
        threads.append(thread)
        continue
      }
      if threads[index].callID == nil, let callID = thread.callID { threads[index].callID = callID }
      if threads[index].label == nil { threads[index].label = thread.label }
      if threads[index].mode == nil { threads[index].mode = thread.mode }
      if threads[index].createdAt == nil { threads[index].createdAt = thread.createdAt }
      if threads[index].replies.isEmpty { threads[index].replies = thread.replies }
      if threads[index].state == .restored, thread.state != .restored {
        threads[index].state = thread.state
        if thread.state != .running { threads[index].rosterManagedState = false }
      }
      if threads[index].rosterManagedState, thread.state == .settled || thread.state == .failed {
        threads[index].state = thread.state
        threads[index].rosterManagedState = false
      }
    }
  }
  public mutating func clear() {
    threads = []; expanded = []
  }
}

@MainActor
public final class ThreadLoader {
  public typealias Request = (JSONValue) async throws -> JSONValue
  public typealias Deliver = (String, Result<SnapshotRenderer.Result, any Error>) -> Void
  private let deliver: Deliver
  private var inFlight: [String: Task<Void, Never>] = [:]
  public init(deliver: @escaping Deliver) { self.deliver = deliver }
  public var active: Set<String> { Set(inFlight.keys) }
  public func isActive(_ childID: String) -> Bool { inFlight[childID] != nil }
  public func expand(_ childID: String, request: @escaping Request) {
    guard !childID.isEmpty, inFlight[childID] == nil else { return }
    inFlight[childID] = Task { [weak self] in
      do {
        let payload = try await request(SessionHistory.snapshotRequest(sessionID: childID))
        if Task.isCancelled { return }
        let rendered = await Task.detached { SnapshotRenderer.render(payload) }.value
        if Task.isCancelled { return }
        self?.finish(childID, .success(rendered))
      } catch {
        if Task.isCancelled { return }
        self?.finish(childID, .failure(error))
      }
    }
  }
  public func collapse(_ childID: String) { inFlight.removeValue(forKey: childID)?.cancel() }
  public func cancelAll() {
    for task in inFlight.values { task.cancel() }
    inFlight.removeAll()
  }
  private func finish(_ childID: String, _ result: Result<SnapshotRenderer.Result, any Error>) {
    inFlight[childID] = nil
    deliver(childID, result)
  }
}
