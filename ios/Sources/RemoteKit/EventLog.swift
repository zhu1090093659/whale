import Foundation

public final class EventLog: @unchecked Sendable {
  public let fileURL: URL
  private let lock = NSLock()
  private var handle: FileHandle?
  private var writtenLines = 0
  private var bytesSent = 0
  private var bytesReceived = 0
  private var framesSent = 0
  private var framesReceived = 0
  private let originNanos = DispatchTime.now().uptimeNanoseconds
  private let iso = Date.ISO8601FormatStyle(includingFractionalSeconds: true)
  public init() { fileURL = URL(fileURLWithPath: "/dev/null") }
  public init(fileStem: String, documents: URL? = nil) {
    let directory = documents
      ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    fileURL = directory.appendingPathComponent("\(fileStem).txt")
    FileManager.default.createFile(atPath: fileURL.path, contents: nil)
    handle = try? FileHandle(forWritingTo: fileURL)
  }
  public var lineCount: Int {
    lock.withLock { writtenLines }
  }
  public var trafficSummary: String {
    lock.withLock { "traffic sent=\(bytesSent)B/\(framesSent)f recv=\(bytesReceived)B/\(framesReceived)f" }
  }
  public var elapsedSeconds: Double { Double(DispatchTime.now().uptimeNanoseconds - originNanos) / 1_000_000_000 }
  public func write(_ tag: String, _ message: String) {
    let offset = String(format: "%.3f", elapsedSeconds)
    append("[\(iso.format(Date()))] t=+\(offset)s \(tag) \(message)")
  }
  public func writeSent(_ text: String, detail: String) {
    let bytes = text.utf8.count
    lock.withLock {
      bytesSent += bytes
      framesSent += 1
    }
    write("SEND", "bytes=\(bytes) \(detail) frame=\(Self.body(text))")
  }
  public func writeReceived(_ text: String, detail: String) {
    let bytes = text.utf8.count
    lock.withLock {
      bytesReceived += bytes
      framesReceived += 1
    }
    write("RECV", "bytes=\(bytes) \(detail) frame=\(Self.body(text))")
  }
  func writeReceived(utf8Data data: Data, detail: String) {
    let bytes = data.count
    lock.withLock {
      bytesReceived += bytes
      framesReceived += 1
    }
    let preview: String
    if bytes <= 700 {
      preview = String(decoding: data, as: UTF8.self)
    } else { let head = String(decoding: data.prefix(700), as: UTF8.self); preview = head + "…[+\(bytes - 700) bytes]" }
    write("RECV", "bytes=\(bytes) \(detail) frame=\(preview)")
  }
  static func body(_ text: String, limit: Int = 700) -> String {
    guard text.utf8.count > limit else { return text }
    let characters = text.count
    guard characters > limit else { return text }
    return String(text.prefix(limit)) + "…[+\(characters - limit) chars]"
  }
  public func writeTrafficSummary() { write("STAT", trafficSummary) }
  public func close() {
    lock.withLock {
      try? handle?.close()
      handle = nil
    }
  }
  static let tailWindowBytes = 8 * 1024
  public func lastLines(count: Int) -> String {
    guard count > 0, let handle = try? FileHandle(forReadingFrom: fileURL) else { return "" }
    defer { try? handle.close() }
    guard let end = try? handle.seekToEnd() else { return "" }
    var start: UInt64 = 0
    var seen = 0
    var cursor = end
    scan: while cursor > 0 {
      let length = min(UInt64(Self.tailWindowBytes), cursor)
      let windowStart = cursor - length
      guard (try? handle.seek(toOffset: windowStart)) != nil,
        let window = try? handle.read(upToCount: Int(length))
      else { return "" }
      var index = window.count - 1
      while index >= 0 {
        if window[window.startIndex + index] == 0x0A {
          seen += 1
          if seen == count {
            start = windowStart + UInt64(index) + 1
            break scan
          }
        }
        index -= 1
      }
      cursor = windowStart
    }
    guard (try? handle.seek(toOffset: start)) != nil,
      let tail = try? handle.readToEnd()
    else { return "" }
    return String(data: tail, encoding: .utf8) ?? ""
  }
  private func append(_ line: String) {
    let data = Data((line + "\n").utf8)
    lock.withLock {
      if let handle { _ = try? handle.write(contentsOf: data) }
      writtenLines += 1
    }
    _ = try? FileHandle.standardOutput.write(contentsOf: data)
  }
}

enum MonotonicClock {
  static func now() -> UInt64 { DispatchTime.now().uptimeNanoseconds }
  static func milliseconds(since start: UInt64) -> Int { Int((now() - start) / 1_000_000) }
  static func seconds(since start: UInt64) -> Double { Double(now() - start) / 1_000_000_000 }
}
