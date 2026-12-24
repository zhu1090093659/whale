import Foundation

public struct TaskMessage: Sendable, Equatable, Codable {
  public enum Kind: String, Sendable, Codable {
    case relay, notice, sent
  }
  public enum Direction: String, Sendable, Codable {
    case inbound, outbound
  }
  public let kind: Kind
  public let peerSessionID: String?
  public let form: String?
  public let sourceKind: String?
  public let toolName: String?
  public let callID: String?
  public let count: Int
  public let seqs: [Int]
  public init(
    kind: Kind,
    peerSessionID: String? = nil,
    form: String? = nil,
    sourceKind: String? = nil,
    toolName: String? = nil,
    callID: String? = nil,
    count: Int = 1,
    seqs: [Int] = []
  ) {
    self.kind = kind; self.peerSessionID = peerSessionID; self.form = form; self.sourceKind = sourceKind
    self.toolName = toolName; self.callID = callID; self.count = count; self.seqs = seqs
  }
  public var direction: Direction { kind == .sent ? .outbound : .inbound }
  public var isNotice: Bool { kind == .notice }
  public var isMerged: Bool { count > 1 }
  public func covers(seq: Int?) -> Bool {
    guard let seq else { return false }
    return seqs.contains(seq)
  }
  public func merging(seq: Int?) -> TaskMessage {
    TaskMessage(
      kind: kind,
      peerSessionID: peerSessionID,
      form: form,
      sourceKind: sourceKind,
      toolName: toolName,
      callID: callID,
      count: count + 1,
      seqs: seqs + (seq.map { [$0] } ?? [])
    )
  }
  public func recording(seq: Int?) -> TaskMessage {
    TaskMessage(
      kind: kind,
      peerSessionID: peerSessionID,
      form: form,
      sourceKind: sourceKind,
      toolName: toolName,
      callID: callID,
      count: count,
      seqs: seqs + (seq.map { [$0] } ?? [])
    )
  }
  public func canMerge(with next: TaskMessage) -> Bool {
    guard kind == .relay, next.kind == .relay, direction == next.direction else { return false }
    guard let peer = peerSessionID else { return false }
    return peer == next.peerSessionID
  }
}

// MARK: - The wire's two spellings
extension TaskMessage {
  public static let outboundToolName = "send_message"
  public static func isOutboundTool(_ name: String) -> Bool { name == outboundToolName }
  public static func inbound(actor: MessageActor?, form: String?, text: String) -> TaskMessage? {
    guard let actor, actor.kind == .agent, !text.isEmpty else { return nil }
    return TaskMessage(
      kind: actor.isSettleNotice ? .notice : .relay,
      peerSessionID: actor.sessionID,
      form: form.flatMap { $0.isEmpty ? nil : $0 },
      sourceKind: actor.sourceKind
    )
  }
  public static func outbound(
    name: String,
    arguments: JSONValue?,
    callID: String?
  ) -> Sent? {
    guard isOutboundTool(name) else { return nil }
    return Sent(
      message: TaskMessage(
        kind: .sent,
        peerSessionID: arguments?.string("agent_id").flatMap { $0.isEmpty ? nil : $0 },
        sourceKind: "tool",
        toolName: name,
        callID: callID.flatMap { $0.isEmpty ? nil : $0 }
      ),
      text: arguments?.string("message") ?? ""
    )
  }
  public struct Sent: Sendable, Equatable {
    public let message: TaskMessage
    public let text: String
    public init(message: TaskMessage, text: String) { self.message = message; self.text = text }
  }
  public static func arguments(_ value: JSONValue?) -> JSONValue? {
    guard let value else { return nil }
    if value.objectValue != nil { return value }
    guard let raw = value.stringValue, !raw.isEmpty else { return nil }
    return JSONValue.parse(raw)
  }
}
