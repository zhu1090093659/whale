import Foundation

public protocol ToolImageTransport: Sendable {
  func sessionAttachmentPath(sessionID: String, path: String) async throws -> JSONValue
}

extension BridgeClient: ToolImageTransport {}

public struct ToolImageReply: Equatable, Sendable {
  public let path: String
  public let mediaType: String?
  public let bytes: Int?
  public let width: Int?
  public let height: Int?
  public let name: String?
  public let data: Data?
  public static func request(sessionID: String, path: String) -> JSONValue {
    .object(["sessionId": .string(sessionID), "path": .string(path)])
  }
  public static func parse(_ payload: JSONValue) -> ToolImageReply? {
    guard let block = payload["image"], let path = block.string("path"), !path.isEmpty else { return nil }
    return ToolImageReply(
      path: path,
      mediaType: block.string("mediaType"),
      bytes: block.int("bytes"),
      width: block.int("width"),
      height: block.int("height"),
      name: block.string("name"),
      data: payload.string("data").flatMap { Data(base64Encoded: $0) })
  }
}

public enum ToolImageFailureCode {
  public static let emptyAnswer = "empty-answer"
  public static let timeout = "timeout"
  public static let disconnected = "disconnected"
  public static let notConnected = "not-connected"
}

public enum ToolImageOutcome: Equatable, Sendable {
  case image(Data)
  case failed(code: String)
  case tooLarge, unsupported
  public static func classify(_ error: any Error) -> ToolImageOutcome {
    guard let failure = error as? BridgeRequestFailure else { return .failed(code: ToolImageFailureCode.disconnected) }
    switch failure {
    case .refused(let refusal):
      switch refusal.code {
      case ProtocolV1.Code.unknownMethod: return .unsupported
      case ProtocolV1.Code.frameTooLarge: return .tooLarge
      default: return .failed(code: refusal.code)
      }
    case .timeout: return .failed(code: ToolImageFailureCode.timeout)
    case .disconnected: return .failed(code: ToolImageFailureCode.disconnected)
    case .notConnected: return .failed(code: ToolImageFailureCode.notConnected)
    }
  }
}

public enum ToolImagePresentation: Equatable, Sendable {
  case chip, waiting, loading
  case failed(code: String)
  case tooLarge
  case image(Data)
  public var sentence: String? {
    switch self {
    case .failed(let code): Self.failureSentence(code)
    case .tooLarge: "Larger than the \(ProtocolV1.maxFrameBytes / (1024 * 1024)) MB single-frame limit, so it isn't sent"
    case .chip, .waiting, .loading, .image: nil
    }
  }
  public static func failureSentence(_ code: String) -> String {
    switch code {
    case "path-not-in-session": "Not an image this session names"
    case "not-found": "The file is gone from the host"
    case "not-an-image": "Not an image file"
    case ToolImageFailureCode.timeout: "The host didn't answer in time"
    case ToolImageFailureCode.disconnected, ToolImageFailureCode.notConnected: "Not connected to the host"
    case ToolImageFailureCode.emptyAnswer: "The host sent no image"
    default: "Couldn't load the image (\(code))"
    }
  }
}

public struct ToolImageCache: Equatable, Sendable {
  public static let defaultByteLimit = 24 * 1024 * 1024
  public static let defaultCountLimit = 32
  public let byteLimit: Int
  public let countLimit: Int
  private var entries: [String: Data] = [:]
  private var order: [String] = []
  public private(set) var totalBytes = 0
  public init(byteLimit: Int = defaultByteLimit, countLimit: Int = defaultCountLimit) {
    self.byteLimit = byteLimit; self.countLimit = countLimit
  }
  public var count: Int { entries.count }
  public func data(for path: String) -> Data? { entries[path] }
  public func contains(_ path: String) -> Bool { entries[path] != nil }
  public mutating func touch(_ path: String) {
    guard entries[path] != nil, let index = order.firstIndex(of: path) else { return }
    order.remove(at: index)
    order.append(path)
  }
  public mutating func insert(_ data: Data, for path: String) {
    if let old = entries[path] {
      totalBytes -= old.count
      order.removeAll { $0 == path }
    }
    entries[path] = data
    order.append(path)
    totalBytes += data.count
    while (totalBytes > byteLimit || entries.count > countLimit), order.count > 1 {
      let oldest = order.removeFirst()
      totalBytes -= entries.removeValue(forKey: oldest)?.count ?? 0
    }
  }
  public mutating func removeAll() {
    entries = [:]; order = []; totalBytes = 0
  }
}

public struct ToolImageBook: Equatable, Sendable {
  public static let maxConcurrent = 2
  public enum Pending: Equatable, Sendable {
    case queued, fetching
    case failed(code: String)
    case tooLarge
  }
  public private(set) var pending: [String: Pending] = [:]
  public private(set) var cache: ToolImageCache
  private var queue: [String] = []
  public private(set) var active = 0
  public private(set) var generation = 0
  public var hostRefusedMethod = false
  public init(cache: ToolImageCache = ToolImageCache()) { self.cache = cache }
  public static func isRequestable(_ path: String) -> Bool { path.hasPrefix("/") }
  public mutating func enqueue(_ path: String) -> [String] {
    guard Self.isRequestable(path), !hostRefusedMethod else { return [] }
    if cache.contains(path) {
      cache.touch(path)
      return []
    }
    guard pending[path] == nil else { return [] }
    pending[path] = .queued
    queue.append(path)
    return drain()
  }
  public mutating func retry(_ path: String) -> [String] {
    guard case .failed = pending[path] else { return [] }
    pending[path] = nil
    return enqueue(path)
  }
  public mutating func finish(path: String, outcome: ToolImageOutcome) -> [String] {
    active = max(0, active - 1)
    switch outcome {
    case .image(let data):
      pending[path] = nil
      cache.insert(data, for: path)
    case .failed(let code): pending[path] = .failed(code: code)
    case .tooLarge: pending[path] = .tooLarge
    case .unsupported:
      hostRefusedMethod = true
      pending = pending.filter { _, state in state == .fetching }
      pending[path] = nil; queue = []
    }
    return drain()
  }
  private mutating func drain() -> [String] {
    var started: [String] = []
    while active < Self.maxConcurrent, !queue.isEmpty {
      let path = queue.removeFirst()
      pending[path] = .fetching
      active += 1
      started.append(path)
    }
    return started
  }
  mutating func onLinkDown() {
    pending = pending.filter { $0.value == .tooLarge }
    queue = []; active = 0; hostRefusedMethod = false
    generation += 1
  }
  public mutating func reset() {
    pending = [:]
    cache.removeAll()
    queue = []; active = 0
    generation += 1
  }
  public func presentation(path: String, served: Bool) -> ToolImagePresentation {
    guard served, !hostRefusedMethod, Self.isRequestable(path) else { return .chip }
    if let data = cache.data(for: path) { return .image(data) }
    switch pending[path] {
    case .none, .queued: return .waiting
    case .fetching: return .loading
    case .failed(let code): return .failed(code: code)
    case .tooLarge: return .tooLarge
    }
  }
}
