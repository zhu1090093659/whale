import Foundation

public enum DeepLink: Equatable, Sendable {
  case root
  case session(id: String)
  case new(workspace: String?, preset: String?)
  case answer(sessionID: String, key: String)
  case send(draft: String)
  case running(focus: String?)
  public static let scheme = "whale"
  public static let maximumIdentifierLength = 200
  public static let approvalNotificationName = Notification.Name("dev.dsh.Whale.approvalDeepLink")
}

public enum DeepLinkError: Error, Equatable, Sendable {
  case notWhale
  case malformedURL(String)
  case unknownRoute(String)
  case missingParameter(String)
  case invalidParameter(field: String, value: String)
  case duplicateParameter(String)
  case unsupportedForm(String)
  case mismatchedKey(session: String, key: String)
}

extension DeepLink {
  public static func parse(_ url: URL) throws -> DeepLink {
    guard url.scheme?.lowercased() == scheme else { throw DeepLinkError.notWhale }
    guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
      throw DeepLinkError.unknownRoute(url.absoluteString)
    }
    let segments = components.path
      .split(separator: "/", omittingEmptySubsequences: true)
      .map(String.init)
    let parameters = DeepLinkParameters(components.queryItems ?? [])
    let host = components.host ?? ""
    guard !host.isEmpty else {
      guard segments.isEmpty else { throw DeepLinkError.unknownRoute(url.absoluteString) }
      return .root
    }
    switch host.lowercased() {
    case "session":
      guard segments.count <= 1 else { throw DeepLinkError.unsupportedForm(components.path) }
      guard let raw = segments.first else { throw DeepLinkError.missingParameter("id") }
      let sessionID = try identifier(raw, field: "id", allowsSlash: false)
      let primary = try parameters.optionalIdentifier("aid")
      let secondary = try parameters.optionalIdentifier("approvalId")
      if let primary, let secondary, primary != secondary {
        throw DeepLinkError.invalidParameter(field: "aid", value: secondary)
      }
      if let aid = primary ?? secondary {
        ApprovalDeepLinkInbox.shared.record(sessionID: sessionID, approvalID: aid)
      }
      return .session(id: sessionID)
    case "new":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      return .new(
        workspace: try parameters.optionalIdentifier("workspace"),
        preset: try parameters.optionalIdentifier("preset"))
    case "answer":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      let session = try identifier(try parameters.required("session"),
                                   field: "session", allowsSlash: false)
      let key = try identifier(try parameters.required("key"), field: "key", allowsSlash: true)
      guard let separator = key.firstIndex(of: "/"), String(key[key.startIndex..<separator]) == session else {
        throw DeepLinkError.mismatchedKey(session: session, key: key)
      }
      return .answer(sessionID: session, key: key)
    case "send":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      return .send(draft: try identifier(
        try parameters.required("draft"), field: "draft", allowsSlash: false))
    case "running":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      return .running(focus: try parameters.optionalIdentifier("focus"))
    default: throw DeepLinkError.unknownRoute(host)
    }
  }
  public static func parse(_ text: String) throws -> DeepLink {
    guard let url = URL(string: text) else { throw DeepLinkError.malformedURL(text) }
    return try parse(url)
  }

  // Approval deep links keep whale://session/<id> compatibility and carry aid in a query parameter.
  public static func approvalURL(sessionID: String, approvalID: String) -> URL? {
    guard let session = try? identifier(sessionID, field: "id", allowsSlash: false),
          let aid = try? identifier(approvalID, field: "aid", allowsSlash: false) else { return nil }
    var components = URLComponents()
    components.scheme = scheme
    components.host = "session"
    components.path = "/" + session
    components.queryItems = [URLQueryItem(name: "aid", value: aid)]
    return components.url
  }

  public static func consumeApprovalID(sessionID: String) -> String? {
    ApprovalDeepLinkInbox.shared.take(sessionID: sessionID)
  }

  public static func approvalTarget(userInfo: [AnyHashable: Any]) -> (sessionID: String, approvalID: String?)? {
    guard let session = userInfo["s"] as? String, !session.isEmpty else { return nil }
    let primary = (userInfo["aid"] as? String).flatMap { $0.isEmpty ? nil : $0 }
    let secondary = (userInfo["approvalId"] as? String).flatMap { $0.isEmpty ? nil : $0 }
    return (session, primary ?? secondary)
  }
  static func identifier(_ raw: String, field: String, allowsSlash: Bool) throws -> String {
    guard !raw.isEmpty else { throw DeepLinkError.missingParameter(field) }
    let rejected = raw.count > maximumIdentifierLength
      || raw.unicodeScalars.contains { scalar in
        CharacterSet.controlCharacters.contains(scalar)
          || CharacterSet.whitespacesAndNewlines.contains(scalar)
          || (scalar == "/" && !allowsSlash)
      }
    guard !rejected else { throw DeepLinkError.invalidParameter(field: field, value: raw) }
    return raw
  }
}

final class ApprovalDeepLinkInbox: @unchecked Sendable {
  static let shared = ApprovalDeepLinkInbox()
  static let notificationName = DeepLink.approvalNotificationName
  private let lock = NSLock()
  private var values: [String: String] = [:]
  private var order: [String] = []

  func record(sessionID: String, approvalID: String) {
    lock.lock()
    if values[sessionID] == nil { order.append(sessionID) }
    values[sessionID] = approvalID
    while order.count > 32 { let oldest = order.removeFirst(); values.removeValue(forKey: oldest) }
    lock.unlock()
    let name = Self.notificationName
    DispatchQueue.main.async {
      NotificationCenter.default.post(name: name, object: nil)
    }
  }

  func take(sessionID: String) -> String? {
    lock.lock(); defer { lock.unlock() }
    let value = values.removeValue(forKey: sessionID)
    order.removeAll { $0 == sessionID }
    return value
  }

  func clear() {
    lock.lock(); defer { lock.unlock() }
    values.removeAll(); order.removeAll()
  }
}

// Notification action identifier bound to a specific approval id (aid).
public struct ApprovalNotificationAction: Equatable, Sendable {
  public let approvalID: String
  public let decision: String
  public static let identifierPrefix = "dev.dsh.Whale.approval.v2."

  public init?(approvalID: String, decision: String) {
    guard !approvalID.isEmpty, approvalID.count <= 200,
          (try? DeepLink.identifier(approvalID, field: "aid", allowsSlash: false)) != nil,
          NotificationDecision.isKnownApprovalDecision(decision) else { return nil }
    self.approvalID = approvalID; self.decision = decision
  }

  public var identifier: String {
    let token = decision == ProtocolV1.ApprovalDecision.allowedOnce ? "allow" : "reject"
    let encoded = Data(approvalID.utf8).base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
    return Self.identifierPrefix + token + "." + encoded
  }

  public static func parse(_ identifier: String) -> ApprovalNotificationAction? {
    guard identifier.hasPrefix(identifierPrefix) else { return nil }
    let rest = String(identifier.dropFirst(identifierPrefix.count))
    let parts = rest.split(separator: ".", omittingEmptySubsequences: false)
    guard parts.count == 2 else { return nil }
    let decision: String
    switch parts[0] {
    case "allow": decision = ProtocolV1.ApprovalDecision.allowedOnce
    case "reject": decision = ProtocolV1.ApprovalDecision.rejected
    default: return nil
    }
    var base64 = String(parts[1]).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
    let remainder = base64.count % 4
    if remainder > 0 { base64 += String(repeating: "=", count: 4 - remainder) }
    guard let data = Data(base64Encoded: base64), let aid = String(data: data, encoding: .utf8) else { return nil }
    return ApprovalNotificationAction(approvalID: aid, decision: decision)
  }
}

private struct DeepLinkParameters {
  private let values: [String: [String]]
  init(_ items: [URLQueryItem]) {
    var collected: [String: [String]] = [:]
    for item in items { collected[item.name.lowercased(), default: []].append(item.value ?? "") }
    values = collected
  }
  func required(_ name: String) throws -> String {
    guard let value = try optional(name) else { throw DeepLinkError.missingParameter(name) }
    return value
  }
  func optionalIdentifier(_ name: String) throws -> String? {
    guard let value = try optional(name) else { return nil }
    if value.isEmpty { return nil }
    return try DeepLink.identifier(value, field: name, allowsSlash: false)
  }
  private func optional(_ name: String) throws -> String? {
    guard let all = values[name] else { return nil }
    guard all.count == 1 else { throw DeepLinkError.duplicateParameter(name) }
    return all[0]
  }
}
