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
