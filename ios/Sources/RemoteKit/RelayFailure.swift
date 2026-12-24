import Foundation

public enum RelayFailureCode: String, Sendable, Equatable, Hashable, CaseIterable {
  case instanceOffline = "instance-offline"
  case relayStorageUnavailable = "relay-storage-unavailable"
  case connectorReplaced = "connector-replaced"
  case connectorClosed = "connector-closed"
  case streamStalled = "stream-stalled"
  case invalidRegistration = "invalid-registration"
  case rateLimited = "rate-limited"
  public var httpStatus: Int? {
    switch self {
    case .instanceOffline, .relayStorageUnavailable, .connectorReplaced: return 503
    case .connectorClosed, .invalidRegistration: return 502
    case .streamStalled: return 504
    case .rateLimited: return 429
    }
  }
  public var isRetryableWithoutHeader: Bool {
    switch self {
    case .instanceOffline, .relayStorageUnavailable, .connectorReplaced, .connectorClosed,
      .streamStalled, .rateLimited:
      return true
    case .invalidRegistration: return false
    }
  }
}

public enum RelayRetryDisposition: Sendable, Equatable {
  case reconnectNow, fatal
}

public struct RelayFailure: Error, Sendable, Equatable, Hashable, LocalizedError {
  public static let retryableHeader = "x-relay-retryable"
  public let code: String
  public let knownCode: RelayFailureCode?
  public let message: String
  public let httpStatus: Int?
  public let retryable: Bool
  public init(code: String, message: String, httpStatus: Int? = nil, retryable: Bool? = nil) {
    let known = RelayFailureCode(rawValue: code)
    self.code = code; self.knownCode = known; self.message = message; self.httpStatus = httpStatus
    self.retryable = retryable ?? (known?.isRetryableWithoutHeader ?? false)
  }
  public var disposition: RelayRetryDisposition { retryable ? .reconnectNow : .fatal }
  public var isUnknownCode: Bool { knownCode == nil }
  public var errorDescription: String? { "\(code): \(message)" }
  public var summary: String {
    let status = httpStatus.map { " http=\($0)" } ?? ""
    return "relay \(code)\(status) \(retryable ? "retryable" : "fatal"): \(message)"
  }
}

extension RelayFailure {
  public static func parse(
    _ body: Data,
    status: Int? = nil,
    retryableHeader: String? = nil
  ) -> RelayFailure? {
    guard !body.isEmpty,
          let decoded = JSONValue.parse(body),
          let object = decoded.objectValue,
          object["ok"]?.boolValue == false,
          let code = object["code"]?.stringValue, !code.isEmpty
    else { return nil }
    return RelayFailure(
      code: code,
      message: object["message"]?.stringValue ?? "the relay refused without a message",
      httpStatus: status,
      retryable: retryableFlag(retryableHeader)
        ?? RelayFailureCode(rawValue: code)?.isRetryableWithoutHeader)
  }
  public static func parse(
    _ body: Data,
    status: Int?,
    headers: [String: String]
  ) -> RelayFailure? { parse(body, status: status, retryableHeader: header(named: retryableHeader, in: headers)) }
  static func header(named name: String, in headers: [String: String]) -> String? {
    if let exact = headers[name] { return exact }
    let wanted = name.lowercased()
    for (key, value) in headers where key.lowercased() == wanted { return value }
    return nil
  }
  static func retryableFlag(_ value: String?) -> Bool? {
    switch value?.trimmingCharacters(in: .whitespaces) {
    case "1": return true
    case "0": return false
    default: return nil
    }
  }
}

public enum RelayCloseCode: Int, Sendable, Equatable, CaseIterable {
  case connectorReplaced = 4001
  case streamStalled = 4002
  public var failureCode: RelayFailureCode {
    switch self {
    case .connectorReplaced: return .connectorReplaced
    case .streamStalled: return .streamStalled
    }
  }
  public static func failure(for closeCode: Int?, reason: String? = nil) -> RelayFailure? {
    guard let closeCode, let named = RelayCloseCode(rawValue: closeCode) else { return nil }
    let sent = (reason ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    return RelayFailure(
      code: named.failureCode.rawValue,
      message: sent.isEmpty ? named.sentence : sent,
      httpStatus: named.failureCode.httpStatus,
      retryable: true)
  }
  var sentence: String {
    switch self {
    case .connectorReplaced: return "the relay replaced this connector"
    case .streamStalled: return "the stream stalled with no drain progress"
    }
  }
}
