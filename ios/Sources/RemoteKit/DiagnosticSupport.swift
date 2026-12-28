import Foundation

/// Shared RPC + event transport for the v23 mobile operations console.
/// BridgeClient conforms below; tests supply a small fake implementing only opsRequest.
public protocol OpsTransport: Sendable {
  func opsRequest(_ method: String, payload: JSONValue) async throws -> JSONValue
  func opsCapabilities() async -> Set<String>?
  func opsEventStream() async -> AsyncStream<BridgeSignal>
}

public extension OpsTransport {
  func opsCapabilities() async -> Set<String>? { nil }
  func opsEventStream() async -> AsyncStream<BridgeSignal> {
    AsyncStream { continuation in continuation.finish() }
  }
}

extension BridgeClient: OpsTransport {
  public nonisolated func opsRequest(_ method: String, payload: JSONValue) async throws -> JSONValue {
    try await request(method, payload: payload)
  }
  public nonisolated func opsCapabilities() async -> Set<String>? {
    await hostCapabilities()
  }
  public nonisolated func opsEventStream() async -> AsyncStream<BridgeSignal> {
    await signals()
  }
}

public struct OpsErrorInfo: Sendable, Equatable {
  public let code: String?
  public let message: String
  public init(code: String?, message: String) { self.code = code; self.message = message }
  public static func from(_ error: any Error) -> OpsErrorInfo {
    if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
      return OpsErrorInfo(code: failure.code, message: failure.message)
    }
    if let failure = error as? BridgeFailure {
      return OpsErrorInfo(code: failure.code, message: failure.message)
    }
    if let requestFailure = error as? BridgeRequestFailure {
      switch requestFailure {
      case .timeout(let method): return OpsErrorInfo(code: "timeout", message: "\(method) timed out")
      case .disconnected(let method): return OpsErrorInfo(code: "disconnected", message: "Connection dropped during \(method)")
      case .notConnected: return OpsErrorInfo(code: "not-connected", message: "This phone is not connected to the host")
      case .refused(let failure): return OpsErrorInfo(code: failure.code, message: failure.message)
      }
    }
    return OpsErrorInfo(code: nil, message: error.localizedDescription)
  }
  public func isCapabilityGap(_ domainCodes: [String] = []) -> Bool {
    if code == ProtocolV1.Code.unknownMethod { return true }
    if let code, domainCodes.contains(code) { return true }
    return false
  }
}

public enum OpsAvailability: Sendable, Equatable {
  case unknown
  case available
  case unavailable(String)
  public var isUnavailable: Bool {
    if case .unavailable = self { return true }
    return false
  }
}

/// Shared capability preflight. When capabilities are known and lack the required one, skip the RPC.
public func opsCapabilityPreflight(_ transport: any OpsTransport, required: String) async -> String? {
  guard let caps = await transport.opsCapabilities(), !caps.isEmpty else { return nil }
  return caps.contains(required) ? nil : "capability-missing:\(required)"
}