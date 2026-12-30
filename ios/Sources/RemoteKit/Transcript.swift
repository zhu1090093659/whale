import Foundation
import Synchronization

public struct StepTiming: Sendable, Equatable, Codable {
  public let startedAt: Double
  public let firstTokenAt: Double
  public let completedAt: Double
  public init(startedAt: Double, firstTokenAt: Double, completedAt: Double) {
    self.startedAt = startedAt; self.firstTokenAt = firstTokenAt; self.completedAt = completedAt
  }
  public var decodeMilliseconds: Double { max(0, completedAt - firstTokenAt) }
  public var firstTokenDelayMilliseconds: Double { max(0, firstTokenAt - startedAt) }
}

public struct TranscriptItem: Identifiable, Sendable, Equatable, Codable {
  public enum Kind: String, Sendable, Codable {
    case user, assistant, reasoning
    case toolCall = "tool-call"
    case toolResult = "tool-result"
    case notice
  }
  private static let eqTokenCounter = Atomic<UInt64>(1)
  @inline(__always)
  private static func nextEqToken() -> UInt64 { eqTokenCounter.wrappingAdd(1, ordering: .relaxed).oldValue }
  internal struct StreamingJSONState: Sendable {
    var trackedBytes: Int = 0
    var started: Bool = false
    var failed: Bool = false
    var depth: Int32 = 0
    var inString: Bool = false
    var escaped: Bool = false
    var firstByte: UInt8 = 0
    var lastNonWS: UInt8 = 0
    var nonWSCount: Int = 0
    var closedAtZero: Bool = false
    mutating func feed(_ chunk: String) {
      guard !failed else { trackedBytes += chunk.utf8.count; return }
      let done = chunk.utf8.withContiguousStorageIfAvailable { buf -> Bool in
        feedBytes(buf)
        return true
      }
      if done == nil {
        let arr = Array(chunk.utf8)
        arr.withUnsafeBufferPointer { feedBytes($0) }
      }
    }
    private mutating func feedBytes(_ buf: UnsafeBufferPointer<UInt8>) {
      let n = buf.count
      trackedBytes += n
      guard let base = buf.baseAddress else { return }
      for i in 0..<n {
        let b = base[i]
        let isWS = (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D)
        if !started {
          if isWS { continue }
          started = true; firstByte = b; lastNonWS = b; nonWSCount = 1
          if b == 0x7B || b == 0x5B {
            depth = 1
          } else if b == 0x22 {
            inString = true
          } else if !(b == 0x74 || b == 0x66 || b == 0x6E || b == 0x2D || (b >= 0x30 && b <= 0x39)) {
            failed = true
            return
          }
          continue
        }
        if !isWS {
          lastNonWS = b
          nonWSCount += 1
        }
        if firstByte == 0x7B || firstByte == 0x5B {
          if closedAtZero {
            if !isWS { failed = true; return }
            continue
          }
          if inString {
            if escaped {
              escaped = false
            } else if b == 0x5C {
              escaped = true
            } else if b == 0x22 { inString = false }
          } else {
            if b == 0x22 {
              inString = true
            } else if b == 0x7B || b == 0x5B {
              depth += 1
            } else if b == 0x7D || b == 0x5D {
              depth -= 1
              if depth < 0 { failed = true; return }
              if depth == 0 { closedAtZero = true }
            }
          }
        }
      }
    }
    var isPotentiallyComplete: Bool {
      guard started && !failed else { return false }
      switch firstByte {
      case 0x7B: return closedAtZero && !inString && depth == 0 && lastNonWS == 0x7D
      case 0x5B: return closedAtZero && !inString && depth == 0 && lastNonWS == 0x5D
      case 0x22: return nonWSCount >= 2 && lastNonWS == 0x22
      default: return true
      }
    }
  }
  private final class Extras: @unchecked Sendable {
    var card: ToolCard?
    var attachments: [MessageAttachment]?
    var time: Double?
    var totalTokens: Int?
    var usage: TokenUsage?
    var step: Int?
    var timing: StepTiming?
    var sourceKind: String?
    var task: TaskMessage?
    var jobNotice: JobNotice?
    var deliveryFailure: String?
    var jsonState: StreamingJSONState?
    var outboxEntryID: String?
    init(
      card: ToolCard? = nil,
      attachments: [MessageAttachment]? = nil,
      time: Double? = nil,
      totalTokens: Int? = nil,
      usage: TokenUsage? = nil,
      step: Int? = nil,
      timing: StepTiming? = nil,
      sourceKind: String? = nil,
      task: TaskMessage? = nil,
      jobNotice: JobNotice? = nil,
      deliveryFailure: String? = nil,
      jsonState: StreamingJSONState? = nil,
      outboxEntryID: String? = nil
    ) {
      self.card = card; self.attachments = attachments; self.time = time; self.totalTokens = totalTokens
      self.usage = usage; self.step = step; self.timing = timing; self.sourceKind = sourceKind; self.task = task
      self.jobNotice = jobNotice; self.deliveryFailure = deliveryFailure; self.jsonState = jsonState
      self.outboxEntryID = outboxEntryID
    }
    func copy() -> Extras {
      Extras(
        card: card, attachments: attachments, time: time, totalTokens: totalTokens,
        usage: usage, step: step, timing: timing, sourceKind: sourceKind,
        task: task, jobNotice: jobNotice, deliveryFailure: deliveryFailure,
        jsonState: jsonState, outboxEntryID: outboxEntryID
      )
    }
    func equals(_ other: Extras) -> Bool {
      if self === other { return true }
      return card == other.card
        && attachments == other.attachments
        && time == other.time
        && totalTokens == other.totalTokens
        && usage == other.usage
        && step == other.step
        && timing == other.timing
        && sourceKind == other.sourceKind
        && task == other.task
        && jobNotice == other.jobNotice
        && deliveryFailure == other.deliveryFailure
    }
    var isAllNil: Bool {
      card == nil && attachments == nil && time == nil && totalTokens == nil && usage == nil
        && step == nil && timing == nil && sourceKind == nil && task == nil
        && jobNotice == nil && deliveryFailure == nil
    }
  }
  private var _eqToken: UInt64 = TranscriptItem.nextEqToken()
  private var _extras: Extras? = nil
  @inline(__always)
  private mutating func mutableExtras() -> Extras {
    if _extras == nil {
      let created = Extras()
      _extras = created
      return created
    }
    if !isKnownUniquelyReferenced(&_extras) { _extras = _extras!.copy() }
    return _extras!
  }
  internal var _streamingJSONState: StreamingJSONState? {
    get { _extras?.jsonState }
    set {
      if newValue == nil && _extras == nil { return }
      mutableExtras().jsonState = newValue
    }
  }
  internal var _outboxEntryID: String? {
    get { _extras?.outboxEntryID }
    set {
      if newValue == nil && _extras == nil { return }
      mutableExtras().outboxEntryID = newValue
    }
  }
  private enum CodingKeys: String, CodingKey {
    case id, kind, text, callID, toolName, card, isError, streaming
    case attachments, time, totalTokens, usage, step, timing
    case fromPerson, sourceKind, seq, turn, task, jobNotice
    case delivery, deliveryFailure
  }
  public var id = UUID() { didSet { _eqToken = Self.nextEqToken() } }
  public var kind: Kind { didSet { _eqToken = Self.nextEqToken() } }
  public var text: String { didSet { _eqToken = Self.nextEqToken() } }
  public var callID: String = "" { didSet { _eqToken = Self.nextEqToken() } }
  public var toolName: String = "" { didSet { _eqToken = Self.nextEqToken() } }
  public var isError = false { didSet { _eqToken = Self.nextEqToken() } }
  public var streaming = false { didSet { _eqToken = Self.nextEqToken() } }
  public var fromPerson: Bool? { didSet { _eqToken = Self.nextEqToken() } }
  public var seq: Int? { didSet { _eqToken = Self.nextEqToken() } }
  public var turn: Int? { didSet { _eqToken = Self.nextEqToken() } }
  public var delivery: Delivery? { didSet { _eqToken = Self.nextEqToken() } }
  public var card: ToolCard? {
    get { _extras?.card }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().card = newValue; _eqToken = Self.nextEqToken() }
  }
  public var attachments: [MessageAttachment]? {
    get { _extras?.attachments }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().attachments = newValue; _eqToken = Self.nextEqToken() }
  }
  public var time: Double? {
    get { _extras?.time }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().time = newValue; _eqToken = Self.nextEqToken() }
  }
  public var totalTokens: Int? {
    get { _extras?.totalTokens }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().totalTokens = newValue; _eqToken = Self.nextEqToken() }
  }
  public var usage: TokenUsage? {
    get { _extras?.usage }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().usage = newValue; _eqToken = Self.nextEqToken() }
  }
  public var step: Int? {
    get { _extras?.step }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().step = newValue; _eqToken = Self.nextEqToken() }
  }
  public var timing: StepTiming? {
    get { _extras?.timing }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().timing = newValue; _eqToken = Self.nextEqToken() }
  }
  public var sourceKind: String? {
    get { _extras?.sourceKind }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().sourceKind = newValue; _eqToken = Self.nextEqToken() }
  }
  public var task: TaskMessage? {
    get { _extras?.task }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().task = newValue; _eqToken = Self.nextEqToken() }
  }
  public var jobNotice: JobNotice? {
    get { _extras?.jobNotice }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().jobNotice = newValue; _eqToken = Self.nextEqToken() }
  }
  public var deliveryFailure: String? {
    get { _extras?.deliveryFailure }
    set { if newValue == nil && _extras == nil { return }; mutableExtras().deliveryFailure = newValue; _eqToken = Self.nextEqToken() }
  }
  public static func == (lhs: TranscriptItem, rhs: TranscriptItem) -> Bool {
    if lhs._eqToken == rhs._eqToken { return true }
    guard lhs.id == rhs.id,
          lhs.kind == rhs.kind,
          lhs.streaming == rhs.streaming,
          lhs.isError == rhs.isError,
          lhs.fromPerson == rhs.fromPerson,
          lhs.seq == rhs.seq,
          lhs.turn == rhs.turn,
          lhs.delivery == rhs.delivery,
          lhs.text == rhs.text,
          lhs.callID == rhs.callID,
          lhs.toolName == rhs.toolName
    else { return false }
    switch (lhs._extras, rhs._extras) {
    case (nil, nil): return true
    case (let l?, let r?): return l.equals(r)
    case (let l?, nil): return l.isAllNil
    case (nil, let r?): return r.isAllNil
    }
  }
  public init(from decoder: any Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    self.id = try c.decode(UUID.self, forKey: .id)
    self.kind = try c.decode(Kind.self, forKey: .kind)
    self.text = try c.decode(String.self, forKey: .text)
    self.callID = try c.decode(String.self, forKey: .callID)
    self.toolName = try c.decode(String.self, forKey: .toolName)
    self.isError = try c.decode(Bool.self, forKey: .isError)
    self.streaming = try c.decode(Bool.self, forKey: .streaming)
    self.fromPerson = try c.decodeIfPresent(Bool.self, forKey: .fromPerson)
    self.seq = try c.decodeIfPresent(Int.self, forKey: .seq)
    self.turn = try c.decodeIfPresent(Int.self, forKey: .turn)
    self.delivery = try c.decodeIfPresent(Delivery.self, forKey: .delivery)
    let card = try c.decodeIfPresent(ToolCard.self, forKey: .card)
    let attachments = try c.decodeIfPresent([MessageAttachment].self, forKey: .attachments)
    let time = try c.decodeIfPresent(Double.self, forKey: .time)
    let totalTokens = try c.decodeIfPresent(Int.self, forKey: .totalTokens)
    let usage = try c.decodeIfPresent(TokenUsage.self, forKey: .usage)
    let step = try c.decodeIfPresent(Int.self, forKey: .step)
    let timing = try c.decodeIfPresent(StepTiming.self, forKey: .timing)
    let sourceKind = try c.decodeIfPresent(String.self, forKey: .sourceKind)
    let task = try c.decodeIfPresent(TaskMessage.self, forKey: .task)
    let jobNotice = try c.decodeIfPresent(JobNotice.self, forKey: .jobNotice)
    let deliveryFailure = try c.decodeIfPresent(String.self, forKey: .deliveryFailure)
    if card != nil || attachments != nil || time != nil || totalTokens != nil || usage != nil
        || step != nil || timing != nil || sourceKind != nil || task != nil
        || jobNotice != nil || deliveryFailure != nil {
      self._extras = Extras(
        card: card, attachments: attachments, time: time, totalTokens: totalTokens,
        usage: usage, step: step, timing: timing, sourceKind: sourceKind,
        task: task, jobNotice: jobNotice, deliveryFailure: deliveryFailure
      )
    }
  }
  public func encode(to encoder: any Encoder) throws {
    var c = encoder.container(keyedBy: CodingKeys.self)
    try c.encode(id, forKey: .id)
    try c.encode(kind, forKey: .kind)
    try c.encode(text, forKey: .text)
    try c.encode(callID, forKey: .callID)
    try c.encode(toolName, forKey: .toolName)
    try c.encode(isError, forKey: .isError)
    try c.encode(streaming, forKey: .streaming)
    try c.encodeIfPresent(fromPerson, forKey: .fromPerson)
    try c.encodeIfPresent(seq, forKey: .seq)
    try c.encodeIfPresent(turn, forKey: .turn)
    try c.encodeIfPresent(delivery, forKey: .delivery)
    if let e = _extras {
      try c.encodeIfPresent(e.card, forKey: .card)
      try c.encodeIfPresent(e.attachments, forKey: .attachments)
      try c.encodeIfPresent(e.time, forKey: .time)
      try c.encodeIfPresent(e.totalTokens, forKey: .totalTokens)
      try c.encodeIfPresent(e.usage, forKey: .usage)
      try c.encodeIfPresent(e.step, forKey: .step)
      try c.encodeIfPresent(e.timing, forKey: .timing)
      try c.encodeIfPresent(e.sourceKind, forKey: .sourceKind)
      try c.encodeIfPresent(e.task, forKey: .task)
      try c.encodeIfPresent(e.jobNotice, forKey: .jobNotice)
      try c.encodeIfPresent(e.deliveryFailure, forKey: .deliveryFailure)
    }
  }
  public enum Delivery: String, Sendable, Codable, Equatable {
    case queued, failed
  }
  public init(
    kind: Kind,
    text: String,
    callID: String = "",
    toolName: String = "",
    card: ToolCard? = nil,
    isError: Bool = false,
    streaming: Bool = false,
    attachments: [MessageAttachment]? = nil,
    time: Double? = nil,
    totalTokens: Int? = nil,
    usage: TokenUsage? = nil,
    step: Int? = nil,
    timing: StepTiming? = nil,
    fromPerson: Bool? = nil,
    turn: Int? = nil,
    sourceKind: String? = nil,
    seq: Int? = nil,
    task: TaskMessage? = nil,
    jobNotice: JobNotice? = nil,
    delivery: Delivery? = nil,
    deliveryFailure: String? = nil
  ) {
    self.init(
      id: UUID(), kind: kind, text: text, callID: callID, toolName: toolName, card: card,
      isError: isError, streaming: streaming, attachments: attachments, time: time,
      totalTokens: totalTokens, usage: usage, step: step, timing: timing,
      fromPerson: fromPerson, turn: turn, sourceKind: sourceKind, seq: seq,
      task: task, jobNotice: jobNotice, delivery: delivery, deliveryFailure: deliveryFailure
    )
  }
  internal init(
    id: UUID,
    kind: Kind,
    text: String,
    callID: String = "",
    toolName: String = "",
    card: ToolCard? = nil,
    isError: Bool = false,
    streaming: Bool = false,
    attachments: [MessageAttachment]? = nil,
    time: Double? = nil,
    totalTokens: Int? = nil,
    usage: TokenUsage? = nil,
    step: Int? = nil,
    timing: StepTiming? = nil,
    fromPerson: Bool? = nil,
    turn: Int? = nil,
    sourceKind: String? = nil,
    seq: Int? = nil,
    task: TaskMessage? = nil,
    jobNotice: JobNotice? = nil,
    delivery: Delivery? = nil,
    deliveryFailure: String? = nil
  ) {
    self.id = id; self.kind = kind; self.text = text; self.callID = callID; self.toolName = toolName
    self.isError = isError; self.streaming = streaming; self.fromPerson = fromPerson; self.seq = seq; self.turn = turn
    self.delivery = delivery
    if card != nil || attachments != nil || time != nil || totalTokens != nil || usage != nil
        || step != nil || timing != nil || sourceKind != nil || task != nil
        || jobNotice != nil || deliveryFailure != nil {
      self._extras = Extras(
        card: card, attachments: attachments, time: time, totalTokens: totalTokens,
        usage: usage, step: step, timing: timing, sourceKind: sourceKind,
        task: task, jobNotice: jobNotice, deliveryFailure: deliveryFailure
      )
    }
  }
  public var isFromPerson: Bool { fromPerson == true }
  public func isExpanded(byOperator choice: Bool?) -> Bool {
    guard kind == .reasoning else { return true }
    return choice ?? streaming
  }
  public var isLiveThought: Bool { kind == .reasoning && streaming }
  public enum Author: String, Sendable {
    case person, agent, tool, host
    public var label: String {
      switch self {
      case .person: return "You"
      case .agent: return "Agent"
      case .tool: return "Tool"
      case .host: return "Host"
      }
    }
    public var symbol: String {
      switch self {
      case .person: return "person.fill"
      case .agent: return "sparkles"
      case .tool: return "terminal"
      case .host: return "gearshape"
      }
    }
  }
  public var author: Author {
    if task != nil { return .agent }
    switch sourceKind {
    case "user", "user-approval": return InjectedContext.isInjected(text, sourceKind: sourceKind) ? .host : .person
    case "im": return kind == .user && IMMessageEnvelope.isHumanUser(text: text) ? .person : .host
    case "ptc-mode", "tool", "tool-result", "tool-jobs": return .tool
    case "model", "agent-message", "subagent-settled": return .agent
    case .some: return .host
    case .none:
      switch kind {
      case .user: return isFromPerson ? .person : .host
      case .assistant, .reasoning: return .agent
      case .toolCall, .toolResult: return .tool
      case .notice: return .host
      }
    }
  }
  /// Text shown for prose rows: strips the `dsh-im` routing envelope while leaving other rows untouched.
  public var displayText: String {
    sourceKind == "im" ? IMMessageEnvelope.displayBody(text: text) : text
  }
  public var attachmentList: [MessageAttachment] { attachments ?? [] }
  public func attaching(result: String, isError: Bool, meta: JSONValue?) -> TranscriptItem {
    var row = self
    row.isError = isError; row.streaming = false
    guard task == nil, !TaskMessage.isOutboundTool(toolName) else { return row }
    row.card = ToolPresenters.card(for: ToolCallInput(
      name: toolName, arguments: text, result: result, isError: isError, hasResult: true, meta: meta
    ))
    return row
  }
  public var header: String { Self.toolHeader(name: toolName, callID: callID) }
  public static func toolHeader(name: String, callID: String) -> String {
    [name, callID].filter { !$0.isEmpty }.joined(separator: " ")
  }
}

public struct RemoteSession: Identifiable, Sendable, Equatable {
  public let id: String
  public let title: String
  public let updatedAt: Double
  public internal(set) var agentRunning: Bool
  public let cwd: String?
  public let parentSessionId: String?
  public let origin: String?
  public let blank: Bool?
  public let archived: Bool?
  public init(
    id: String,
    title: String,
    updatedAt: Double,
    agentRunning: Bool,
    cwd: String? = nil,
    parentSessionId: String? = nil,
    origin: String? = nil,
    blank: Bool? = nil,
    archived: Bool? = nil
  ) {
    self.id = id; self.title = title; self.updatedAt = updatedAt; self.agentRunning = agentRunning; self.cwd = cwd
    self.parentSessionId = parentSessionId; self.origin = origin; self.blank = blank; self.archived = archived
  }
  public static let subagentOrigin = "subagent"
  public var workspacePath: String? {
    guard let cwd, !cwd.isEmpty else { return nil }
    let utf8 = cwd.utf8
    if let first = utf8.first, let last = utf8.last,
       first > 0x20 && first < 0x80 && last > 0x20 && last < 0x80 { return cwd }
    let trimmed = cwd.trimmingCharacters(in: .whitespaces)
    return trimmed.isEmpty ? nil : trimmed
  }
  public var parentID: String? {
    guard let parentSessionId, !parentSessionId.isEmpty else { return nil }
    return parentSessionId
  }
  // Forks also have a parent ID. Only the origin marks a background run.
  public var isSubagent: Bool { origin == Self.subagentOrigin }
  public var updatedDate: Date? { updatedAt > 0 ? Date(timeIntervalSince1970: updatedAt / 1000) : nil }
  public func provenanceLine(names: [String: String]) -> String? {
    guard isSubagent else { return nil }
    guard let parent = parentID else { return "Subagent session" }
    let name = names[parent].flatMap { $0.isEmpty ? nil : $0 } ?? parent
    return "Subagent session · derived from \(name)"
  }
  public static func list(from payload: JSONValue) -> [RemoteSession] { rows(in: payload["sessions"]) }
  public static func rows(in value: JSONValue?) -> [RemoteSession] { (value?.arrayValue ?? []).compactMap(parse) }
  public static func parse(_ row: JSONValue) -> RemoteSession? {
    guard let id = row["id"]?.stringValue, !id.isEmpty else { return nil }
    return RemoteSession(
      id: id, title: row["title"]?.stringValue ?? "", updatedAt: row["updatedAt"]?.doubleValue ?? 0,
      agentRunning: row["agentRunning"]?.boolValue ?? false, cwd: row["cwd"]?.stringValue,
      parentSessionId: row["parentSessionId"]?.stringValue, origin: row["origin"]?.stringValue,
      blank: row["blank"]?.boolValue, archived: row["archived"]?.boolValue
    )
  }
}

public enum SnapshotRenderer {
  public struct Result: Sendable {
    public var items: [TranscriptItem]
    public var lastSeq: Int
    public var unknownTypes: [String]
    public var emptyByDesign: Bool?
    public var threads = SubagentThreads()
    public var foldedResults: [FoldedResult] = []
  }
  public struct FoldedResult: Sendable, Equatable {
    public var callID: String
    public var text: String
    public var isError: Bool
    public var meta: JSONValue?
  }
  public static func render(_ payload: JSONValue, carriedCalls: Set<String> = []) -> Result {
    var items: [TranscriptItem] = []
    var unknown: Set<String> = []
    var toolNames: [String: String] = [:]
    var callRows: [String: Int] = [:]
    var openCards: [Int] = []
    var threads = SubagentThreads()
    var foldedResults: [FoldedResult] = []
    let lastSeq = payload["lastSeq"]?.intValue ?? 0
    for turn in payload["turns"]?.arrayValue ?? [] {
      for entry in turn["entries"]?.arrayValue ?? [] {
        guard let type = entry["type"]?.stringValue else { continue }
        let data = entry["data"] ?? .null
        let time = entry["time"]?.doubleValue
        switch type {
        case "user/message":
          let text = messageText(data)
          let actor = MessageActor.from(entry: entry, data: data)
          let seq = entry["seq"]?.intValue
          if let actor, let childID = actor.sessionID, actor.kind == .agent {
            if actor.isSettleNotice {
              threads.settle(childID: childID, seq: seq ?? 0, text: text, time: time)
            } else { threads.reply(childID: childID, seq: seq ?? 0, text: text, actor: actor, time: time) }
          }
          if let task = TaskMessage.inbound(
            actor: actor, form: data["source"]?.string("form"), text: text) {
            items.appendTaskMessage(task, text: text, time: time, turn: data["turn"]?.intValue, seq: seq)
          } else if !text.isEmpty {
            let sourceKind = actor?.sourceKind ?? data["source"]?.string("kind")
            items.append(TranscriptItem(
              kind: .user,
              text: text,
              time: time,
              fromPerson: actor?.kind == .human,
              turn: data["turn"]?.intValue,
              sourceKind: sourceKind,
              seq: entry["seq"]?.intValue,
              jobNotice: JobNotice.matching(sourceKind: sourceKind, text: text)))
          }
        case "subagent/catalog":
          threads.catalog(
            childID: data["childId"]?.stringValue ?? "", callID: (data["callId"] ?? entry["callId"])?.stringValue,
            label: data["label"]?.stringValue, mode: data["mode"]?.stringValue, seq: entry["seq"]?.intValue ?? 0,
            createdAt: data["childCreatedAt"]?.doubleValue, restored: true
          )
        case "assistant/message": items.append(contentsOf: assistantRows(data, time: time, seq: entry["seq"]?.intValue))
        case "tool/call":
          let callID = data["callId"]?.stringValue ?? ""
          let name = data["name"]?.stringValue ?? ""
          let arguments = data["arguments"]?.stringValue ?? ""
          if !callID.isEmpty { toolNames[callID] = name }
          if let sent = TaskMessage.outbound(
            name: name, arguments: TaskMessage.arguments(data["arguments"]), callID: callID) {
            if !callID.isEmpty { callRows[callID] = items.count }
            items.appendTaskMessage(
              sent.message, text: sent.text, time: time,
              turn: data["turn"]?.intValue, seq: entry["seq"]?.intValue)
            break
          }
          if !callID.isEmpty {
            callRows[callID] = items.count
            openCards.append(items.count)
          }
          items.append(TranscriptItem(
            kind: .toolCall, text: arguments, callID: callID, toolName: name, card: callID.isEmpty
            ? ToolPresenters.card(for: ToolCallInput(name: name, arguments: arguments)) : nil, time: time,
            turn: data["turn"]?.intValue, sourceKind: "tool", seq: entry["seq"]?.intValue
          ))
        case "tool/result":
          let message = data["message"] ?? .null
          let callID = message["toolCallId"]?.stringValue ?? ""
          let text = messageText(data)
          let isError = message["isError"]?.boolValue ?? data["isError"]?.boolValue ?? false
          let meta = data["meta"]
          if !callID.isEmpty, let index = callRows[callID] {
            items[index] = items[index].attaching(result: text, isError: isError, meta: meta)
            items[index].seq = entry["seq"]?.intValue ?? items[index].seq
          } else if !callID.isEmpty, carriedCalls.contains(callID) {
            foldedResults.append(FoldedResult(callID: callID, text: text, isError: isError, meta: meta))
          } else {
            let name = toolNames[callID] ?? ""
            items.append(TranscriptItem(
              kind: .toolResult, text: text, callID: callID, toolName: name,
              card: ToolPresenters.card(for: ToolCallInput(
              name: name, arguments: "", result: text, isError: isError, hasResult: true, meta: meta
            )),
              isError: isError,
              time: time,
              turn: data["turn"]?.intValue,
              sourceKind: "tool",
              seq: entry["seq"]?.intValue
            ))
          }
        case "tool/ptc-dispatch-start", "tool/ptc-dispatch":
          guard let name = data["name"]?.stringValue, TaskMessage.isOutboundTool(name) else {
            unknown.insert(type)
            break
          }
          let callID = data["subCallId"]?.stringValue ?? ""
          guard let sent = TaskMessage.outbound(
            name: name, arguments: TaskMessage.arguments(data["arguments"]), callID: callID)
          else { break }
          let placed = items.appendTaskMessage(
            sent.message, text: sent.text, time: time,
            turn: data["turn"]?.intValue, seq: entry["seq"]?.intValue)
          if !placed, let isError = data["isError"]?.boolValue,
             let index = items.lastIndex(where: { $0.task?.callID == callID }) { items[index].isError = isError }
        case "turn/start", "turn/end", "session/title": break
        default: unknown.insert(type)
        }
      }
    }
    for index in openCards where items[index].card == nil {
      items[index].card = ToolPresenters.card(for: ToolCallInput(
        name: items[index].toolName, arguments: items[index].text
      ))
    }
    return Result(
      items: items, lastSeq: lastSeq, unknownTypes: unknown.sorted(), emptyByDesign: payload["empty"]?.boolValue,
      threads: threads, foldedResults: foldedResults
    )
  }
  private static func assistantRows(
    _ data: JSONValue,
    time: Double?,
    seq: Int? = nil
  ) -> [TranscriptItem] {
    let turn = data["turn"]?.intValue
    let step = data["step"]?.intValue
    let message = data["message"] ?? data
    let usage = TokenUsage.parse(data["usage"] ?? .null)
    let tokens = usage.countedTotal
    var reading = usage.isEmpty ? nil : usage
    var stamps = stepTiming(data)
    func row(_ kind: TranscriptItem.Kind, _ text: String) -> TranscriptItem {
      let item = TranscriptItem(
        kind: kind, text: text, time: time, totalTokens: tokens, usage: reading,
        step: step, timing: stamps, turn: turn, seq: seq)
      reading = nil; stamps = nil
      return item
    }
    guard let blocks = message["content"]?.arrayValue else {
      let text = messageText(data)
      return text.isEmpty ? [] : [row(.assistant, text)]
    }
    var rows: [TranscriptItem] = []
    for block in blocks {
      let text = block["text"]?.stringValue ?? ""
      guard !text.isEmpty else { continue }
      switch block["type"]?.stringValue {
      case "reasoning": rows.append(row(.reasoning, text))
      case "text": rows.append(row(.assistant, text))
      default: break
      }
    }
    return rows
  }
  static func stepTiming(_ data: JSONValue) -> StepTiming? {
    guard let stream = data["stream"]?.arrayValue, !stream.isEmpty else { return nil }
    var startedAt: Double?
    var firstTokenAt: Double?
    var completedAt: Double?
    for event in stream {
      if let stamp = event["time"]?.doubleValue {
        startedAt = min(startedAt ?? stamp, stamp)
        completedAt = max(completedAt ?? stamp, stamp)
      }
      guard let first = event["time0"]?.doubleValue else { continue }
      switch event["type"]?.stringValue {
      case "text-chunks", "reasoning-chunks", "tool-call-chunks":
        firstTokenAt = min(firstTokenAt ?? first, first)
        let spans = event["dt"]?.arrayValue?.compactMap(\.doubleValue) ?? []
        let end = first + spans.reduce(0, +)
        completedAt = max(completedAt ?? end, end)
      default: break
      }
    }
    guard let startedAt, let firstTokenAt, let completedAt else { return nil }
    return StepTiming(startedAt: startedAt, firstTokenAt: firstTokenAt, completedAt: completedAt)
  }
  static func messageText(_ data: JSONValue) -> String {
    if let direct = data["text"]?.stringValue, !direct.isEmpty { return direct }
    let message = data["message"] ?? data
    if let direct = message["text"]?.stringValue, !direct.isEmpty { return direct }
    guard let blocks = message["content"]?.arrayValue else { return "" }
    return blocks.compactMap { block in
      guard block["type"]?.stringValue == "text" else { return nil }
      return block["text"]?.stringValue
    }.joined(separator: "\n")
  }
}

public enum SnapshotMerge {
  public static func merged(
    prefix: [TranscriptItem],
    appending rendered: SnapshotRenderer.Result
  ) -> [TranscriptItem] {
    var rows = prefix
    for folded in rendered.foldedResults {
      let index = rows.lastIndex { $0.kind == .toolCall && $0.callID == folded.callID }
      guard let index else { continue }
      rows[index] = rows[index].attaching(result: folded.text, isError: folded.isError, meta: folded.meta)
    }
    let placed = prefix.compactMap(\.task)
    for row in rendered.items {
      if let task = row.task, task.seqs.contains(where: { seq in placed.contains { $0.covers(seq: seq) } }) { continue }
      rows.append(row)
    }
    return rows
  }
  public static func carriedCalls(in rows: [TranscriptItem]) -> Set<String> {
    Set(rows.compactMap { $0.kind == .toolCall && !$0.callID.isEmpty ? $0.callID : nil })
  }
}
