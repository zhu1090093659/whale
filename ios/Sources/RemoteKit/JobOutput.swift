import Foundation
import Observation

public enum JobOpsCapability {
  public static let output = ProtocolV1.jobsOutputCapability
  public static let kill = ProtocolV1.jobsKillCapability
  public static let outputMaxBytes = 256 * 1024
  public static let defaultMaxBytes = 64 * 1024
}

public struct JobOutputChunk: Sendable, Equatable {
  public let at: Int
  public let text: String
  public let channel: String?
  public let gapBefore: Bool
  public init(at: Int, text: String, channel: String? = nil, gapBefore: Bool = false) {
    self.at = at; self.text = text; self.channel = channel; self.gapBefore = gapBefore
  }
  public var utf8Count: Int { text.utf8.count }
  public static func parse(_ json: JSONValue) -> JobOutputChunk? {
    guard let at = json.intFromNumber("at"), at >= 0, let text = json.string("text") else { return nil }
    return JobOutputChunk(at: at, text: text, channel: json.string("channel"), gapBefore: json.bool("gapBefore") == true)
  }
}

public struct JobOutputPage: Sendable, Equatable {
  public let jobId: String
  public let from: Int
  public let next: Int
  public let chunks: [JobOutputChunk]
  public let text: String
  public let bytes: Int
  public let eof: Bool
  public let lossy: Bool
  public let job: JobView?
  public static func parse(_ json: JSONValue) -> JobOutputPage? {
    guard let jobId = json.nonEmpty("jobId"), let from = json.intFromNumber("from"), from >= 0,
          let next = json.intFromNumber("next"), next >= from else { return nil }
    let chunks = json.array("chunks").compactMap(JobOutputChunk.parse)
    return JobOutputPage(
      jobId: jobId, from: from, next: next, chunks: chunks,
      text: json.string("text") ?? chunks.map(\.text).joined(),
      bytes: json.intFromNumber("bytes") ?? chunks.reduce(0) { $0 + $1.utf8Count },
      eof: json.bool("eof") == true, lossy: json.bool("lossy") == true,
      job: json["job"].flatMap(JobView.parse))
  }
}

public enum JobOutputRequest {
  public static func payload(jobId: String, sessionID: String?, from: Int?, maxBytes: Int = JobOpsCapability.defaultMaxBytes) -> JSONValue {
    var body: [String: JSONValue] = ["jobId": .string(jobId)]
    if let sessionID, !sessionID.isEmpty { body["sessionId"] = .string(sessionID) }
    if let from, from >= 0 { body["from"] = .int(from) }
    let budget = max(1, min(JobOpsCapability.outputMaxBytes, maxBytes))
    body["maxBytes"] = .int(budget)
    return .object(body)
  }
  public static func killPayload(jobId: String, sessionID: String) -> JSONValue {
    .object(["jobId": .string(jobId), "sessionId": .string(sessionID)])
  }
}

/// Drops whole UTF-8 bytes from the front of a string, advancing to a Character boundary if the cut splits one.
public func droppingLeadingUTF8Bytes(_ count: Int, from text: String) -> String {
  guard count > 0 else { return text }
  var seen = 0
  var index = text.startIndex
  while index < text.endIndex, seen < count {
    seen += String(text[index]).utf8.count
    index = text.index(after: index)
  }
  return String(text[index...])
}

/// Pure cursor accumulator for jobs.output byte windows. Never duplicates overlapping bytes and keeps version state monotonic.
public struct JobOutputBuffer: Sendable, Equatable {
  public let maxCharacters: Int
  public private(set) var text = ""
  public private(set) var nextCursor: Int?
  public private(set) var eof = false
  public private(set) var lossy = false
  public private(set) var gapDetected = false
  public private(set) var appliedPages = 0
  public init(maxCharacters: Int = 262_144) { self.maxCharacters = max(1024, maxCharacters) }

  @discardableResult
  public mutating func apply(_ page: JobOutputPage) -> Bool {
    var cursor = nextCursor ?? page.from
    let ordered = page.chunks.enumerated().sorted { lhs, rhs in
      if lhs.element.at != rhs.element.at { return lhs.element.at < rhs.element.at }
      return lhs.offset < rhs.offset
    }.map(\.element)
    for chunk in ordered {
      if chunk.gapBefore { gapDetected = true; lossy = true }
      let endAt = chunk.at + chunk.utf8Count
      if endAt <= cursor { continue }
      if chunk.at > cursor {
        gapDetected = true; lossy = true
      }
      let piece = chunk.at < cursor ? droppingLeadingUTF8Bytes(cursor - chunk.at, from: chunk.text) : chunk.text
      text.append(piece)
      if endAt > cursor { cursor = endAt }
    }
    if page.next > cursor { cursor = page.next }
    nextCursor = max(nextCursor ?? page.from, cursor)
    lossy = lossy || page.lossy
    eof = eof || page.eof
    appliedPages += 1
    let overflow = text.count - maxCharacters
    if overflow > 0 { text = String(text.dropFirst(overflow)) }
    return true
  }
}

public struct JobKillReceipt: Sendable, Equatable {
  public let jobId: String
  public let sessionID: String
  public let outcome: String
  public let at: Date
  public init(jobId: String, sessionID: String, outcome: String, at: Date = Date()) {
    self.jobId = jobId; self.sessionID = sessionID; self.outcome = outcome; self.at = at
  }
  public var summary: String {
    switch outcome {
    case "requested": return String(localized: "Stop requested on the host")
    case "already-finished": return String(localized: "Job had already finished")
    default: return String(format: NSLocalizedString("Host returned %@", comment: ""), outcome)
    }
  }
}

@MainActor
@Observable
public final class JobOpsStore {
  public private(set) var outputAvailability: OpsAvailability = .unknown
  public private(set) var killAvailability: OpsAvailability = .unknown
  public private(set) var job: JobView?
  public private(set) var sessionID: String?
  public private(set) var buffer = JobOutputBuffer()
  public private(set) var outputLoading = false
  public private(set) var outputLoadingMore = false
  public private(set) var outputError: String?
  public private(set) var following = false
  public private(set) var killInFlight = false
  public private(set) var lastKillReceipt: JobKillReceipt?
  public private(set) var killError: String?
  public private(set) var killNotice: String?
  public var outputText: String { buffer.text }
  public var outputEof: Bool { buffer.eof }
  public var outputLossy: Bool { buffer.lossy }

  private let transport: any OpsTransport
  private var generation = 0
  private var followTask: Task<Void, Never>?
  private var maxBytes: Int

  public init(transport: any OpsTransport, maxBytes: Int = JobOpsCapability.defaultMaxBytes) {
    self.transport = transport; self.maxBytes = max(1024, min(JobOpsCapability.outputMaxBytes, maxBytes))
  }

  public func open(job: JobView, sessionID: String?) async {
    followTask?.cancel()
    generation &+= 1
    let gen = generation
    self.job = job
    self.sessionID = sessionID ?? job.ownerSessionID
    buffer = JobOutputBuffer()
    outputError = nil; killError = nil; killNotice = nil
    await preflight()
    guard gen == generation else { return }
    await reloadOutput()
  }

  public func updateKnownJob(_ job: JobView) {
    guard self.job?.id == job.id else { return }
    self.job = job
  }

  public func preflight() async {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty {
      if !caps.contains(JobOpsCapability.output) { outputAvailability = .unavailable(JobOpsCapability.output) }
      else if !outputAvailability.isUnavailable { outputAvailability = .available }
      if !caps.contains(JobOpsCapability.kill) { killAvailability = .unavailable(JobOpsCapability.kill) }
      else if !killAvailability.isUnavailable { killAvailability = .available }
    }
  }

  public func reloadOutput() async {
    guard let jobID = job?.id, !outputAvailability.isUnavailable else { return }
    generation &+= 1
    let gen = generation
    outputLoading = true
    defer { if gen == generation { outputLoading = false } }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.jobsOutput, payload: JobOutputRequest.payload(
        jobId: jobID, sessionID: sessionID ?? job?.ownerSessionID, from: nil, maxBytes: maxBytes))
      guard gen == generation else { return }
      guard let page = JobOutputPage.parse(body), page.jobId == jobID else {
        outputError = "jobs.output: the host reply could not be read"; return
      }
      var next = buffer
      next.apply(page)
      buffer = next
      if let updated = page.job { job = updated }
      outputAvailability = .available
      outputError = nil
    } catch {
      guard gen == generation else { return }
      settleOutputError(error)
    }
  }

  public func loadMoreOutput() async {
    guard let jobID = job?.id, !outputAvailability.isUnavailable, !outputLoading, !outputLoadingMore else { return }
    let gen = generation
    outputLoadingMore = true
    defer { if gen == generation { outputLoadingMore = false } }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.jobsOutput, payload: JobOutputRequest.payload(
        jobId: jobID, sessionID: sessionID ?? job?.ownerSessionID, from: buffer.nextCursor, maxBytes: maxBytes))
      guard gen == generation else { return }
      guard let page = JobOutputPage.parse(body), page.jobId == jobID else {
        outputError = "jobs.output: the host reply could not be read"; return
      }
      var next = buffer
      next.apply(page)
      buffer = next
      if let updated = page.job { job = updated }
      outputAvailability = .available
      outputError = nil
    } catch {
      guard gen == generation else { return }
      settleOutputError(error)
    }
  }

  public func setFollowing(_ enabled: Bool) {
    following = enabled
    followTask?.cancel()
    followTask = nil
    guard enabled, !outputAvailability.isUnavailable else { return }
    followTask = Task { [weak self] in
      guard let self else { return }
      while !Task.isCancelled, self.following {
        if !self.outputEof { await self.loadMoreOutput() }
        if !self.following || Task.isCancelled || self.outputEof { break }
        try? await Task.sleep(for: .milliseconds(1200))
      }
      if self.outputEof { self.following = false }
    }
  }

  /// Single attempt only: job/kill has no host idempotency key, so failures never blind-retry.
  @discardableResult
  public func kill(sessionID overrideSessionID: String? = nil) async -> JobKillReceipt? {
    guard let jobID = job?.id, !killInFlight, !killAvailability.isUnavailable else { return nil }
    let effectiveSession = overrideSessionID ?? sessionID ?? job?.ownerSessionID
    guard let sid = effectiveSession, !sid.isEmpty else {
      killError = String(localized: "Stopping this job needs its session; unowned jobs cannot be stopped from this page.")
      return nil
    }
    killInFlight = true; killError = nil; killNotice = nil
    defer { killInFlight = false }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.jobsKill, payload: JobOutputRequest.killPayload(jobId: jobID, sessionID: sid))
      guard let outcome = body.string("outcome") ?? (body.bool("ok") == true ? "requested" : nil) else {
        killError = "jobs.kill: unexpected reply"
        return nil
      }
      let receipt = JobKillReceipt(jobId: jobID, sessionID: sid, outcome: outcome)
      lastKillReceipt = receipt
      killNotice = receipt.summary
      killAvailability = .available
      return receipt
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.jobsUnavailable]) {
        killAvailability = .unavailable(info.code ?? "jobs-unavailable")
        killError = nil
      } else if info.code == "job/not-found" {
        killNotice = String(localized: "The host no longer lists this job. Refreshing output.")
        killError = nil
      } else {
        killError = "\(info.message) (not retried automatically — check the job status before trying again)"
      }
      return nil
    }
  }

  public func stop() {
    following = false
    followTask?.cancel()
    followTask = nil
    generation &+= 1
  }

  private func settleOutputError(_ error: any Error) {
    let info = OpsErrorInfo.from(error)
    if info.isCapabilityGap([ProtocolV1.Code.jobsUnavailable]) {
      outputAvailability = .unavailable(info.code ?? ProtocolV1.Code.jobsUnavailable)
      following = false
      followTask?.cancel()
      outputError = nil
    } else {
      outputError = "\(info.code.map { "\($0): " } ?? "")\(info.message)"
      following = false
    }
  }
}