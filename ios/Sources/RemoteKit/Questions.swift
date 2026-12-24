import Foundation

public struct QuestionOption: Sendable, Equatable, Hashable {
  public let label: String
  public let description: String?
  public init(label: String, description: String? = nil) { self.label = label; self.description = description }
}

public struct RemoteQuestion: Sendable, Equatable, Identifiable {
  public let id: String
  public let question: String
  public let header: String?
  public let detail: String?
  public let options: [QuestionOption]
  public let multiSelect: Bool
  public init(
    id: String,
    question: String,
    header: String? = nil,
    detail: String? = nil,
    options: [QuestionOption] = [],
    multiSelect: Bool = false
  ) {
    self.id = id; self.question = question; self.header = header; self.detail = detail; self.options = options
    self.multiSelect = multiSelect
  }
}

public struct QuestionRequest: Sendable, Equatable {
  public enum State: String, Sendable, Equatable {
    case open, continued
  }
  public let sessionID: String
  public let callID: String
  public let state: String
  public let questions: [RemoteQuestion]
  public let expiresAt: Double?
  public init(
    sessionID: String,
    callID: String,
    state: String,
    questions: [RemoteQuestion],
    expiresAt: Double? = nil
  ) {
    self.sessionID = sessionID; self.callID = callID; self.state = state; self.questions = questions
    self.expiresAt = expiresAt
  }
  public var isContinued: Bool { state == State.continued.rawValue }
  public static let settledState = "settled"
  public var key: String { "\(sessionID)/\(callID)" }
}

public struct QuestionAnswer: Sendable, Equatable {
  public let id: String
  public let selected: [String]
  public let custom: String?
  public init(id: String, selected: [String] = [], custom: String? = nil) {
    self.id = id; self.selected = selected; self.custom = custom
  }
}

public enum Questions {
  public static func parseRequest(_ payload: JSONValue) -> QuestionRequest? {
    guard let sessionID = nonEmpty(payload["sessionId"]?.stringValue),
          let callID = nonEmpty(payload["callId"]?.stringValue)
    else { return nil }
    let questions = (payload["questions"]?.arrayValue ?? []).compactMap(question)
    return QuestionRequest(
      sessionID: sessionID, callID: callID,
      state: payload["state"]?.stringValue ?? QuestionRequest.State.open.rawValue, questions: questions,
      expiresAt: payload["expiresAt"]?.doubleValue
    )
  }
  public struct PendingRow: Sendable, Equatable {
    public let request: QuestionRequest
    public let payload: JSONValue
    public init(request: QuestionRequest, payload: JSONValue) { self.request = request; self.payload = payload }
  }
  public struct PendingList: Sendable, Equatable {
    public let rows: [PendingRow]
    public let complete: Bool
    public let unreadable: Int
    public init(rows: [PendingRow], complete: Bool, unreadable: Int) {
      self.rows = rows; self.complete = complete; self.unreadable = unreadable
    }
    public var isUsableForReconciliation: Bool { complete && unreadable == 0 }
    public var keys: Set<String> { Set(rows.map(\.request.key)) }
  }
  public static let listRequest: JSONValue = .object([:])
  public static func parseList(_ answer: JSONValue) -> PendingList? {
    guard let array = answer["questions"]?.arrayValue else { return nil }
    var rows: [PendingRow] = []
    var unreadable = 0
    var seen: Set<String> = []
    for value in array {
      guard let payload = value["payload"],
            let request = parseRequest(payload),
            request.state != QuestionRequest.settledState,
            seen.insert(request.key).inserted
      else { unreadable += 1; continue }
      if let key = nonEmpty(value["key"]?.stringValue), key != request.key {
        unreadable += 1
        continue
      }
      if let session = nonEmpty(value["sessionId"]?.stringValue), session != request.sessionID {
        unreadable += 1
        continue
      }
      rows.append(PendingRow(request: request, payload: payload))
    }
    return PendingList(rows: rows, complete: answer["complete"]?.boolValue ?? false, unreadable: unreadable)
  }
  public static func answerRequest(
    sessionID: String,
    callID: String,
    answers: [QuestionAnswer]
  ) -> JSONValue {
    .object([
      "sessionId": .string(sessionID),
      "callId": .string(callID),
      "answers": .array(answers.map { answer in
        var object: [String: JSONValue] = [
          "id": .string(answer.id),
          "selected": .array(answer.selected.map { .string($0) }),
        ]
        if let custom = nonEmpty(answer.custom) { object["custom"] = .string(custom) }
        return .object(object)
      }),
    ])
  }
  private static func question(_ value: JSONValue) -> RemoteQuestion? {
    guard let id = nonEmpty(value["id"]?.stringValue) else { return nil }
    let options = (value["options"]?.arrayValue ?? []).compactMap { option -> QuestionOption? in
      guard let label = nonEmpty(option["label"]?.stringValue) else { return nil }
      return QuestionOption(label: label, description: option["description"]?.stringValue)
    }
    return RemoteQuestion(
      id: id, question: value["question"]?.stringValue ?? "", header: value["header"]?.stringValue,
      detail: value["detail"]?.stringValue, options: options, multiSelect: value["multiSelect"]?.boolValue ?? false
    )
  }
  public static func isNoLongerAnswerable(_ error: any Error) -> Bool {
    guard let failure = error as? BridgeRequestFailure,
          let bridge = failure.bridgeFailure
    else { return false }
    return bridge.code == ProtocolV1.Code.questionUnknown
  }
  private static func nonEmpty(_ value: String?) -> String? {
    guard let value, !value.isEmpty else { return nil }
    return value
  }
}
