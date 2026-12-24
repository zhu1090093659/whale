import Foundation

public struct PendingInbox: Sendable, Equatable {
  public enum Kind: String, Sendable, Equatable {
    case question, approval
  }
  public struct Item: Identifiable, Sendable, Equatable {
    public let kind: Kind
    public let key: String
    public let sessionID: String
    public let sessionLabel: String
    public let headline: String
    public let detail: String?
    public var id: String { "\(kind.rawValue)/\(key)" }
    public init(
      kind: Kind,
      key: String,
      sessionID: String,
      sessionLabel: String,
      headline: String,
      detail: String? = nil
    ) {
      self.kind = kind; self.key = key; self.sessionID = sessionID; self.sessionLabel = sessionLabel
      self.headline = headline; self.detail = detail
    }
  }
  public let questions: [Item]
  public let approvals: [Item]
  public let waitingSessionIDs: Set<String>
  public let runningCount: Int
  public var waitingCount: Int { waitingSessionIDs.count }
  public var isEmpty: Bool { questions.isEmpty && approvals.isEmpty }
  public func isWaiting(_ sessionID: String) -> Bool { waitingSessionIDs.contains(sessionID) }
  public var items: [Item] { questions + approvals }
  public static func build(
    sessions: [RemoteSession],
    questions: [QuestionRequest],
    approvals: [SessionStore.ApprovalPrompt],
    names: [String: String],
    run: SessionRun
  ) -> PendingInbox {
    var byID: [String: RemoteSession] = [:]
    for session in sessions { byID[session.id] = session }
    var waiting: Set<String> = []
    func label(_ sessionID: String) -> String {
      if let session = byID[sessionID] { return Roster.label(for: session, names: names) }
      let stated = names[sessionID]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      return stated.isEmpty ? SessionHeader.untitled : stated
    }
    let questionItems = questions.map { request -> Item in
      waiting.insert(request.sessionID)
      let count = request.questions.count
      return Item(
        kind: .question, key: request.key, sessionID: request.sessionID, sessionLabel: label(request.sessionID),
        headline: headline(of: request), detail: count > 1 ? "Question 1 of \(count)" : nil
      )
    }
    var newest: [String: SessionStore.ApprovalPrompt] = [:]
    var approvalOrder: [String] = []
    for approval in approvals {
      waiting.insert(approval.sessionID)
      if newest[approval.sessionID] == nil { approvalOrder.append(approval.sessionID) }
      newest[approval.sessionID] = approval
    }
    let approvalItems = approvalOrder.compactMap { sessionID -> Item? in
      guard let approval = newest[sessionID] else { return nil }
      let tool = approval.toolName.trimmingCharacters(in: .whitespacesAndNewlines)
      return Item(
        kind: .approval, key: approval.id, sessionID: approval.sessionID, sessionLabel: label(approval.sessionID),
        headline: approval.summary.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        ? "A tool is asking for permission" : approval.summary, detail: tool.isEmpty ? nil : tool
      )
    }
    let running = sessions.reduce(0) { total, session in
      guard session.archived != true, run.isRunning(session.id) else { return total }
      return total + 1
    }
    return PendingInbox(
      questions: questionItems, approvals: approvalItems, waitingSessionIDs: waiting, runningCount: running
    )
  }
  public init(
    questions: [Item],
    approvals: [Item],
    waitingSessionIDs: Set<String>,
    runningCount: Int
  ) {
    self.questions = questions; self.approvals = approvals; self.waitingSessionIDs = waitingSessionIDs
    self.runningCount = runningCount
  }
  private static func headline(of request: QuestionRequest) -> String {
    for question in request.questions {
      let text = question.question.trimmingCharacters(in: .whitespacesAndNewlines)
      if !text.isEmpty { return text }
    }
    let header = request.questions.first?.header?.trimmingCharacters(in: .whitespacesAndNewlines)
    return (header?.isEmpty == false ? header : nil) ?? "A question is waiting"
  }
}
