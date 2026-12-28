import Foundation

public enum NotificationDecisions {}

// MARK: - What one tap means
public enum NotificationDecision: Equatable, Sendable {
  case answer(key: String, questionID: String, option: String)
  case approval(decision: String)
  public static let identifierPrefix = "dev.dsh.Whale.decision."
  public var identifier: String { Self.identifierPrefix + Self.encode(self) }
  public static func parse(_ identifier: String) -> NotificationDecision? {
    guard identifier.hasPrefix(identifierPrefix) else { return nil }
    let payload = String(identifier.dropFirst(identifierPrefix.count))
    return decode(payload)
  }
  public static func isKnownApprovalDecision(_ value: String) -> Bool {
    value == ProtocolV1.ApprovalDecision.allowedOnce || value == ProtocolV1.ApprovalDecision.rejected
  }
}

// MARK: - How it travels in an identifier
extension NotificationDecision {
  private struct Wire: Codable {
    var version = 1
    var kind: String
    var key: String?
    var question: String?
    var option: String?
    var decision: String?
  }
  private static let answerKind = "answer"
  private static let approvalKind = "approval"
  private static func encode(_ decision: NotificationDecision) -> String {
    let wire: Wire
    switch decision {
    case .answer(let key, let questionID, let option):
      wire = Wire(kind: answerKind, key: key, question: questionID, option: option)
    case .approval(let value): wire = Wire(kind: approvalKind, decision: value)
    }
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    guard let data = try? encoder.encode(wire) else { return "" }
    return base64URL(data)
  }
  private static func decode(_ payload: String) -> NotificationDecision? {
    guard !payload.isEmpty, let data = base64URLDecoded(payload),
          let wire = try? JSONDecoder().decode(Wire.self, from: data), wire.version == 1
    else { return nil }
    switch wire.kind {
    case answerKind:
      guard let key = wire.key, !key.isEmpty,
            let questionID = wire.question, !questionID.isEmpty,
            let option = wire.option, !option.isEmpty
      else { return nil }
      return .answer(key: key, questionID: questionID, option: option)
    case approvalKind:
      guard let value = wire.decision, isKnownApprovalDecision(value) else { return nil }
      return .approval(decision: value)
    default: return nil
    }
  }
  static func base64URL(_ data: Data) -> String {
    data.base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
  }
  static func base64URLDecoded(_ text: String) -> Data? {
    var padded = text
      .replacingOccurrences(of: "-", with: "+")
      .replacingOccurrences(of: "_", with: "/")
    let remainder = padded.count % 4
    if remainder > 0 { padded += String(repeating: "=", count: 4 - remainder) }
    return Data(base64Encoded: padded)
  }
}

// MARK: - The categories
public struct NotificationButton: Equatable, Sendable {
  public let identifier: String
  public let title: String
  public let decision: NotificationDecision
  public init(decision: NotificationDecision, title: String) {
    self.identifier = decision.identifier; self.title = title; self.decision = decision
  }
}

public struct NotificationCategory: Equatable, Sendable {
  public let identifier: String
  public let buttons: [NotificationButton]
  public init(identifier: String, buttons: [NotificationButton]) { self.identifier = identifier; self.buttons = buttons }
}

public enum NotificationCategories {
  public static let approvalIdentifier = "dev.dsh.Whale.category.approval"
  public static let approveTitle = "批准"
  public static let rejectTitle = "拒绝"
  public static let optionLimit = 4
  public static let titleLimit = 24
  public static func approvalCategory() -> NotificationCategory {
    NotificationCategory(
      identifier: approvalIdentifier,
      buttons: [
        NotificationButton( decision: .approval(decision: ProtocolV1.ApprovalDecision.allowedOnce), title: approveTitle),
        NotificationButton( decision: .approval(decision: ProtocolV1.ApprovalDecision.rejected), title: rejectTitle),
      ])
  }
  public static func questionCategory(
    _ request: QuestionRequest
  ) -> Result<NotificationCategory, ShortcutFailure> {
    if let refusal = ShortcutQuestion.unpickable(request) { return .failure(refusal) }
    guard let question = request.questions.first else {
      return .failure(.needsTheApp(sentence: "这个提问没有问题可答，请在 App 里看一眼。"))
    }
    guard !question.multiSelect else { return .failure(.needsTheApp(sentence: ShortcutQuestion.multiSelectNeedsTheApp)) }
    guard question.options.count <= optionLimit else {
      return .failure(.needsTheApp(sentence:
        "这个提问有 \(question.options.count) 个选项，通知上放不下，请在 App 里回答。"))
    }
    let buttons = question.options.map { option in
      NotificationButton(
        decision: .answer(key: request.key, questionID: question.id, option: option.label),
        title: shortened(option.label))
    }
    return .success(NotificationCategory(identifier: identifier(for: request), buttons: buttons))
  }
  public static func categories(
    for requests: [QuestionRequest]
  ) -> (categories: [NotificationCategory], refusals: [(key: String, failure: ShortcutFailure)]) {
    var categories = [approvalCategory()]
    var refusals: [(key: String, failure: ShortcutFailure)] = []
    for request in requests {
      switch questionCategory(request) {
      case .success(let category): categories.append(category)
      case .failure(let failure): refusals.append((request.key, failure))
      }
    }
    return (categories, refusals)
  }
  public static func identifier(for request: QuestionRequest) -> String {
    "dev.dsh.Whale.category.question." + digest(request.key)
  }
  public static func digest(_ text: String) -> String {
    var hash: UInt64 = 0xcbf2_9ce4_8422_2325
    for byte in text.utf8 {
      hash ^= UInt64(byte)
      hash = hash &* 0x0000_0100_0000_01b3
    }
    return String(hash, radix: 16)
  }
  static func shortened(_ label: String) -> String {
    let trimmed = label.trimmingCharacters(in: .whitespacesAndNewlines)
    guard trimmed.count > titleLimit else { return trimmed }
    return String(trimmed.prefix(titleLimit)) + "…"
  }
}

extension NotificationCategories {
  public static let questionCategoryPrefix = "dev.dsh.Whale.category.question."
  public static func isQuestionCategory(_ identifier: String) -> Bool {
    identifier.hasPrefix(questionCategoryPrefix)
  }
}

// MARK: - Notification action resolution (strict approval id reconciliation)
public enum ResolvedNotificationAction: Equatable, Sendable {
  case approval(sessionID: String, approvalID: String, decision: String, hostID: String?, hostTag: String?)
  case answer(key: String, questionID: String, option: String, hostID: String?, hostTag: String?)
  case openSession(url: URL, hostID: String?, hostTag: String?)
  case ignore(reason: String)
}

public enum NotificationActionResolver {
  public static let defaultActionIdentifier = "com.apple.UNNotificationDefaultActionIdentifier"
  public static let dismissActionIdentifier = "com.apple.UNNotificationDismissActionIdentifier"

  public static func resolve(
    actionIdentifier: String,
    categoryIdentifier: String = "",
    userInfo: [AnyHashable: Any]
  ) -> ResolvedNotificationAction {
    let hostID = firstString(userInfo, ["hostId", "hostID"])
    let hostTag = firstString(userInfo, ["hostTag"])
    if actionIdentifier == dismissActionIdentifier {
      return .ignore(reason: "notification dismissed")
    }
    if let exact = ApprovalNotificationAction.parse(actionIdentifier) {
      guard let session = firstString(userInfo, ["s"]) else {
        return .ignore(reason: "approval action carried no session id")
      }
      if let fromBody = DeepLink.approvalTarget(userInfo: userInfo),
         let bodyAid = fromBody.approvalID, bodyAid != exact.approvalID {
        return .ignore(reason: "approval action id did not match push approvalId")
      }
      return .approval(
        sessionID: session, approvalID: exact.approvalID, decision: exact.decision,
        hostID: hostID, hostTag: hostTag)
    }
    if let parsed = NotificationDecision.parse(actionIdentifier) {
      switch parsed {
      case .approval(let value):
        guard NotificationDecision.isKnownApprovalDecision(value) else {
          return .ignore(reason: "unknown approval decision")
        }
        guard let target = DeepLink.approvalTarget(userInfo: userInfo),
              let aid = target.approvalID, !aid.isEmpty else {
          return .ignore(reason: "approval button carried no approvalId; never falling back to latest")
        }
        return .approval(
          sessionID: target.sessionID, approvalID: aid, decision: value,
          hostID: hostID, hostTag: hostTag)
      case .answer(let key, let questionID, let option):
        guard !key.isEmpty, !questionID.isEmpty, !option.isEmpty else {
          return .ignore(reason: "question button carried incomplete identifiers")
        }
        return .answer(
          key: key, questionID: questionID, option: option, hostID: hostID, hostTag: hostTag)
      }
    }
    if actionIdentifier == defaultActionIdentifier || actionIdentifier.isEmpty {
      return openTarget(userInfo: userInfo, hostID: hostID, hostTag: hostTag)
    }
    // Stale or unregistered question categories can only navigate to the session, never send an answer.
    if NotificationCategories.isQuestionCategory(categoryIdentifier) {
      return openTarget(userInfo: userInfo, hostID: hostID, hostTag: hostTag)
    }
    return .ignore(reason: "unrecognized notification action")
  }

  private static func openTarget(
    userInfo: [AnyHashable: Any], hostID: String?, hostTag: String?
  ) -> ResolvedNotificationAction {
    guard let url = HostDeepLink.pushOpenURL(userInfo: userInfo) else {
      return .ignore(reason: "notification carried no session deep link")
    }
    return .openSession(url: url, hostID: hostID, hostTag: hostTag)
  }

  private static func firstString(_ userInfo: [AnyHashable: Any], _ keys: [String]) -> String? {
    for key in keys {
      if let raw = userInfo[key] as? String {
        let value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if !value.isEmpty { return value }
      }
    }
    return nil
  }
}

// MARK: - Re-read host truth before sending one exact decision
public enum NotificationApprovalSettleOutcome: Equatable, Sendable {
  case resolved, notOpen, notSent(String), uncertain(String)
}

public enum NotificationApprovalSettler {
  public static func settle(
    transport: any OpsTransport,
    sessionID: String,
    approvalID: String,
    decision: String,
    linkIsLive: Bool = true
  ) async -> NotificationApprovalSettleOutcome {
    guard linkIsLive else { return .notSent("host link is not live") }
    guard !sessionID.isEmpty, !approvalID.isEmpty,
          NotificationDecision.isKnownApprovalDecision(decision) else {
      return .notSent("approval settlement arguments are invalid")
    }
    let listBody: JSONValue
    do {
      listBody = try await transport.opsRequest(ProtocolV1.Method.approvalList, payload: .object([:]))
    } catch {
      let info = OpsErrorInfo.from(error)
      return .notSent(info.message)
    }
    guard let page = SessionStore.ApprovalListPage.parse(listBody) else {
      return .notSent("approval.list returned an unreadable body")
    }
    guard page.prompts.contains(where: { !$0.isSettled && $0.id == approvalID && $0.sessionID == sessionID }) else {
      return .notOpen
    }
    do {
      _ = try await transport.opsRequest(ProtocolV1.Method.approvalResolve, payload: .object([
        "id": .string(approvalID), "decision": .string(decision),
      ]))
      return .resolved
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.code == ProtocolV1.Code.approvalUnknown { return .notOpen }
      if info.code == "timeout" || info.code == "disconnected" { return .uncertain(info.message) }
      return .notSent(info.message)
    }
  }
}

public enum NotificationQuestionSettleOutcome: Equatable, Sendable {
  case resolved, notOpen, notSent(String), uncertain(String)
}

public enum NotificationQuestionSettler {
  public static func settle(
    transport: any OpsTransport,
    sessionID: String?,
    key: String,
    questionID: String,
    option: String,
    linkIsLive: Bool = true
  ) async -> NotificationQuestionSettleOutcome {
    guard linkIsLive else { return .notSent("host link is not live") }
    let parts = key.split(separator: "/", omittingEmptySubsequences: false)
    guard parts.count == 2, !parts[0].isEmpty, !parts[1].isEmpty else {
      return .notSent("question key is malformed")
    }
    let expectedSession = sessionID ?? String(parts[0])
    guard expectedSession == String(parts[0]) else { return .notSent("question session did not match") }
    let listBody: JSONValue
    do {
      listBody = try await transport.opsRequest(ProtocolV1.Method.questionList, payload: Questions.listRequest)
    } catch {
      return .notSent(OpsErrorInfo.from(error).message)
    }
    guard let list = Questions.parseList(listBody),
          let request = list.rows.map(\.request).first(where: { $0.key == key && $0.sessionID == expectedSession }),
          let question = request.questions.first(where: { $0.id == questionID }),
          !question.multiSelect,
          question.options.contains(where: { $0.label == option }) else {
      return .notOpen
    }
    do {
      _ = try await transport.opsRequest(ProtocolV1.Method.questionAnswer, payload: Questions.answerRequest(
        sessionID: request.sessionID, callID: request.callID,
        answers: [QuestionAnswer(id: question.id, selected: [option])]))
      return .resolved
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.code == ProtocolV1.Code.questionUnknown || Questions.isNoLongerAnswerable(error) { return .notOpen }
      if info.code == "timeout" || info.code == "disconnected" { return .uncertain(info.message) }
      return .notSent(info.message)
    }
  }
}
