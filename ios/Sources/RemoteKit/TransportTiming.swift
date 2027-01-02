import Foundation

struct TransportTiming: Sendable, Equatable {
  var transactions: Int
  var networkProtocol: String?
  var reused: Bool
  var preMs: Int?
  var dnsMs: Int?
  var tcpMs: Int?
  var tlsMs: Int?
  var waitMs: Int?
  var readyMs: Int?
  var logLine: String {
    "tx=\(transactions) proto=\(networkProtocol ?? "-") reuse=\(reused ? "y" : "n") "
      + "pre=\(Self.field(preMs)) dns=\(Self.field(dnsMs)) tcp=\(Self.field(tcpMs)) "
      + "tls=\(Self.field(tlsMs)) wait=\(Self.field(waitMs)) ready=\(Self.field(readyMs))"
  }
  struct Phases: Sendable, Equatable {
    var fetchStart: Date?
    var domainLookupStart: Date?
    var domainLookupEnd: Date?
    var connectStart: Date?
    var connectEnd: Date?
    var secureConnectionStart: Date?
    var secureConnectionEnd: Date?
    var requestStart: Date?
    var responseStart: Date?
    var networkProtocol: String?
    var reused: Bool
    init(
      fetchStart: Date? = nil,
      domainLookupStart: Date? = nil,
      domainLookupEnd: Date? = nil,
      connectStart: Date? = nil,
      connectEnd: Date? = nil,
      secureConnectionStart: Date? = nil,
      secureConnectionEnd: Date? = nil,
      requestStart: Date? = nil,
      responseStart: Date? = nil,
      networkProtocol: String? = nil,
      reused: Bool = false
    ) {
      self.fetchStart = fetchStart; self.domainLookupStart = domainLookupStart; self.domainLookupEnd = domainLookupEnd
      self.connectStart = connectStart; self.connectEnd = connectEnd
      self.secureConnectionStart = secureConnectionStart; self.secureConnectionEnd = secureConnectionEnd
      self.requestStart = requestStart; self.responseStart = responseStart; self.networkProtocol = networkProtocol
      self.reused = reused
    }
  }
  init(phases: [Phases], dialStart: Date?) {
    transactions = phases.count
    let carried = phases.last
    let first = phases.first
    networkProtocol = carried?.networkProtocol; reused = carried?.reused ?? false
    preMs = Self.delta(dialStart, first?.fetchStart)
    dnsMs = Self.delta(carried?.domainLookupStart, carried?.domainLookupEnd)
    tcpMs = Self.delta(carried?.connectStart, carried?.connectEnd)
    tlsMs = Self.delta(carried?.secureConnectionStart, carried?.secureConnectionEnd ?? carried?.connectEnd)
    waitMs = Self.delta(carried?.requestStart, carried?.responseStart)
    readyMs = Self.delta(first?.fetchStart, carried?.responseStart)
  }
  private static func delta(_ start: Date?, _ end: Date?) -> Int? {
    guard let start, let end else { return nil }
    let seconds = end.timeIntervalSince(start)
    guard seconds >= 0 else { return nil }
    return Int((seconds * 1000).rounded())
  }
  private static func field(_ value: Int?) -> String { value.map { "\($0)ms" } ?? "-" }
}

extension TransportTiming.Phases {
  init(_ metrics: URLSessionTaskTransactionMetrics) {
    self.init(
      fetchStart: metrics.fetchStartDate, domainLookupStart: metrics.domainLookupStartDate,
      domainLookupEnd: metrics.domainLookupEndDate, connectStart: metrics.connectStartDate,
      connectEnd: metrics.connectEndDate, secureConnectionStart: metrics.secureConnectionStartDate,
      secureConnectionEnd: metrics.secureConnectionEndDate, requestStart: metrics.requestStartDate,
      responseStart: metrics.responseStartDate, networkProtocol: metrics.networkProtocolName,
      reused: metrics.isReusedConnection
    )
  }
}

struct WebSocketClose: Sendable, Equatable {
  var code: Int?
  var reason: String?
}

final class TransportMetricsDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
  private let log: EventLog
  private let lock = NSLock()
  private var dialStarts: [Int: Date] = [:]
  private var statuses: [Int: Int] = [:]
  private var closes: [Int: WebSocketClose] = [:]
  private var onClose: (@Sendable (Int, WebSocketClose) async -> Void)?
  private var standaloneTLS: StandaloneTLSContext?
  private var forbidRedirects = false
  init(log: EventLog) {
    self.log = log
    super.init()
  }
  func noteDialStart(task: Int, at date: Date = Date()) {
    lock.withLock { dialStarts[task] = date }
  }
  func takeHTTPStatus(task: Int) -> Int? {
    lock.withLock { statuses.removeValue(forKey: task) }
  }
  func takeClose(task: Int) -> WebSocketClose? {
    lock.withLock { closes.removeValue(forKey: task) }
  }
  func setCloseHandler(_ handler: (@Sendable (Int, WebSocketClose) async -> Void)?) {
    lock.withLock { onClose = handler }
  }
  func setStandaloneTLS(_ context: StandaloneTLSContext?) {
    lock.withLock { standaloneTLS = context }
  }
  func setForbidRedirects(_ forbid: Bool) {
    lock.withLock { forbidRedirects = forbid }
  }
  private func noteStatus(_ status: Int?, task: Int) {
    guard let status, status != 101 else { return }
    lock.withLock { statuses[task] = status }
  }
  func takeDialStart(task: Int) -> Date? {
    lock.withLock { dialStarts.removeValue(forKey: task) }
  }
  func urlSession(
    _ session: URLSession,
    didReceive challenge: URLAuthenticationChallenge,
    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
  ) {
    handleServerTrust(nil, challenge, completionHandler)
  }
  func urlSession(
    _ session: URLSession,
    task: URLSessionTask,
    didReceive challenge: URLAuthenticationChallenge,
    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
  ) {
    handleServerTrust(task, challenge, completionHandler)
  }
  func urlSession(
    _ session: URLSession,
    task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void
  ) {
    let forbid = lock.withLock { forbidRedirects }
    if forbid {
      noteStatus(response.statusCode, task: task.taskIdentifier)
      completionHandler(nil)
    } else {
      completionHandler(request)
    }
  }
  private func handleServerTrust(
    _ task: URLSessionTask?, _ challenge: URLAuthenticationChallenge,
    _ completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
  ) {
    let context = lock.withLock { standaloneTLS }
    let space = challenge.protectionSpace
    guard let context,
          space.authenticationMethod == NSURLAuthenticationMethodServerTrust,
          let trust = space.serverTrust,
          StandaloneTLSVerifier.matchesContext(
            taskURL: task.flatMap { $0.originalRequest?.url ?? $0.currentRequest?.url },
            challengeHost: space.host, challengePort: space.port,
            context: context) else {
      completionHandler(.performDefaultHandling, nil)
      return
    }
    // Pinned scope only: exact bound IP and port. A mismatch never falls back to system trust.
    if StandaloneTLSVerifier.evaluate(trust: trust, context: context) {
      completionHandler(.useCredential, URLCredential(trust: trust))
    } else {
      completionHandler(.cancelAuthenticationChallenge, nil)
    }
  }
  func urlSession(
    _ session: URLSession,
    task: URLSessionTask,
    didFinishCollecting metrics: URLSessionTaskMetrics
  ) {
    let start = takeDialStart(task: task.taskIdentifier)
    let timing = TransportTiming(
      phases: metrics.transactionMetrics.map(TransportTiming.Phases.init), dialStart: start
    )
    noteStatus(
      metrics.transactionMetrics.last?.response.flatMap { ($0 as? HTTPURLResponse)?.statusCode },
      task: task.taskIdentifier)
    log.write("LINK", "transport task=\(task.taskIdentifier) \(timing.logLine)")
  }
  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    noteStatus((task.response as? HTTPURLResponse)?.statusCode, task: task.taskIdentifier)
  }
}

// MARK: - The peer's own reason for ending a socket
extension TransportMetricsDelegate: URLSessionWebSocketDelegate {
  func urlSession(
    _ session: URLSession,
    webSocketTask: URLSessionWebSocketTask,
    didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
    reason: Data?
  ) {
    let record = WebSocketClose(
      code: closeCode == .invalid ? nil : closeCode.rawValue,
      reason: reason.flatMap { String(data: $0, encoding: .utf8) })
    let task = webSocketTask.taskIdentifier
    let handler: (@Sendable (Int, WebSocketClose) async -> Void)? = lock.withLock {
      closes[task] = record
      return onClose
    }
    guard let handler else { return }
    Task { await handler(task, record) }
  }
}
