import Foundation
import zlib

public enum ServerFrame: Sendable, Equatable {
  case response(id: Int, ok: Bool, result: JSONValue?, failure: BridgeFailure?)
  case event(seq: Int, topic: String, payload: JSONValue)
  case ping(ts: Double)
  case pong(ts: Double)
}

public enum EnvelopeError: Error, Sendable, Equatable, LocalizedError {
  case tooLarge(bytes: Int)
  case malformed(String)
  case directionViolation(String)
  public var errorDescription: String? {
    switch self {
    case .tooLarge(let bytes): "frame of \(bytes) bytes exceeds the \(ProtocolV1.maxFrameBytes) byte ceiling"
    case .malformed(let detail): "malformed frame: \(detail)"
    case .directionViolation(let detail): "direction violation: \(detail)"
    }
  }
}

public enum Envelope {
  private static let encoder: JSONEncoder = {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    return encoder
  }()
  public static func request(id: Int, method: String, payload: JSONValue) throws -> String {
    try encode(.object([
      "t": .string("req"),
      "id": .int(id),
      "m": .string(method),
      "p": payload,
    ]))
  }
  public static func pong(ts: Double) throws -> String {
    try encode(.object(["t": .string("pong"), "ts": .double(ts)]))
  }
  public static func ping(ts: Double) throws -> String {
    try encode(.object(["t": .string("ping"), "ts": .double(ts)]))
  }
  public static func encode(_ value: JSONValue) throws -> String {
    let data = try UTF8JSONSerializer.encode(value, sortedKeys: true)
    return String(decoding: data, as: UTF8.self)
  }
  public static func inflateData(_ data: Data) throws -> Data {
    guard !data.isEmpty else {
      throw EnvelopeError.malformed(shapeNote(of: data))
    }
    let ceiling = ProtocolV1.maxFrameBytes
    var output = Data()
    let status = decompressRawDeflate(data, maxBytes: ceiling, into: &output)
    if status == .tooLarge {
      throw EnvelopeError.tooLarge(bytes: ceiling + 1)
    }
    if status == .malformed {
      throw EnvelopeError.malformed(shapeNote(of: data))
    }
    return output
  }
  public static func inflate(_ data: Data) throws -> String {
    let output = try inflateData(data)
    guard let text = String(data: output, encoding: .utf8) else {
      throw EnvelopeError.malformed("frame is not valid UTF-8")
    }
    return text
  }
  private enum InflateOutcome {
    case ok
    case malformed
    case tooLarge
  }
  private static func decompressRawDeflate(
    _ data: Data,
    maxBytes: Int,
    into output: inout Data
  ) -> InflateOutcome {
    guard data.count <= Int(uInt.max) else { return .malformed }
    var stream = z_stream()
    let initStatus = inflateInit2_(
      &stream,
      -MAX_WBITS,
      ZLIB_VERSION,
      Int32(MemoryLayout<z_stream>.size)
    )
    guard initStatus == Z_OK else { return .malformed }
    defer { inflateEnd(&stream) }
    let chunkSize = 64 * 1024
    let scratch = UnsafeMutablePointer<UInt8>.allocate(capacity: chunkSize)
    defer { scratch.deallocate() }
    return data.withUnsafeBytes { rawBuffer in
      guard let base = rawBuffer.bindMemory(to: Bytef.self).baseAddress else {
        return .malformed
      }
      stream.next_in = UnsafeMutablePointer(mutating: base)
      stream.avail_in = uInt(rawBuffer.count)
      output.reserveCapacity(min(rawBuffer.count * 4, maxBytes))
      while true {
        let remainingBudget = (maxBytes + 1) - output.count
        if remainingBudget <= 0 {
          return .tooLarge
        }
        let stepLimit = min(chunkSize, remainingBudget)
        stream.next_out = scratch
        stream.avail_out = uInt(stepLimit)
        let status = zlib.inflate(&stream, Z_NO_FLUSH)
        let produced = stepLimit - Int(stream.avail_out)
        if produced > 0 {
          output.append(scratch, count: produced)
          if output.count > maxBytes {
            return .tooLarge
          }
        }
        switch status {
        case Z_STREAM_END:
          // RK-01: zlib restores exact unused bytes into avail_in on Z_STREAM_END;
          return stream.avail_in == 0 ? .ok : .malformed
        case Z_OK:
          if produced == 0 && stream.avail_in == 0 {
            return .malformed
          }
          continue
        default:
          return .malformed
        }
      }
    }
  }
  static func shapeNote(of data: Data) -> String {
    let count = data.count
    let head = data.prefix(4).map { String(format: "%02x", $0) }.joined()
    guard count > 0 else {
      return "binary frame is not raw DEFLATE (wire 0 bytes, empty payload)"
    }
    let first = data[data.startIndex]
    if first == 0x78, count >= 2 {
      let header = (UInt16(first) << 8) | UInt16(data[data.startIndex + 1])
      if header % 31 == 0 {
        return "binary frame is not raw DEFLATE (wire \(count) bytes, head \(head), zlib-wrapped)"
      }
    }
    if first == 0x1f, count >= 2, data[data.startIndex + 1] == 0x8b {
      return "binary frame is not raw DEFLATE (wire \(count) bytes, head \(head), gzip-wrapped)"
    }
    if first == 0x7b {
      return "binary frame is not raw DEFLATE (wire \(count) bytes, head \(head), looks like uncompressed JSON)"
    }
    if (first & 0x06) != 0x06 {
      return "binary frame is not raw DEFLATE (wire \(count) bytes, head \(head), looks like a DEFLATE stream that ended early or was damaged)"
    }
    return "binary frame is not raw DEFLATE (wire \(count) bytes, head \(head), unrecognised)"
  }
  public static func decode(_ data: Data) throws -> ServerFrame {
    let byteCount = data.count
    if byteCount > ProtocolV1.maxFrameBytes {
      throw EnvelopeError.tooLarge(bytes: byteCount)
    }
    guard let decoded = JSONValue.parse(data) else {
      throw EnvelopeError.malformed("frame is not JSON")
    }
    return try frame(from: decoded)
  }
  public static func decodeDeflated(_ data: Data) throws -> (frame: ServerFrame, utf8Data: Data) {
    let utf8Data = try inflateData(data)
    let decoded = try decode(utf8Data)
    return (decoded, utf8Data)
  }
  public static func decode(_ text: String) throws -> ServerFrame {
    let byteCount = text.utf8.count
    if byteCount > ProtocolV1.maxFrameBytes {
      throw EnvelopeError.tooLarge(bytes: byteCount)
    }
    guard let decoded = JSONValue.parse(text) else {
      throw EnvelopeError.malformed("frame is not JSON")
    }
    return try frame(from: decoded)
  }
  private static func frame(from decoded: JSONValue) throws -> ServerFrame {
    guard let object = decoded.objectValue else {
      throw EnvelopeError.malformed("frame is not a JSON object")
    }
    guard let kind = object["t"]?.stringValue else {
      throw EnvelopeError.malformed("frame has no known t discriminator")
    }
    switch kind {
    case "ping", "pong":
      guard let ts = object["ts"]?.doubleValue else {
        throw EnvelopeError.malformed("\(kind) requires a numeric ts")
      }
      return kind == "ping" ? .ping(ts: ts) : .pong(ts: ts)
    case "req":
      throw EnvelopeError.directionViolation("a server must not send a req frame")
    case "res":
      guard let id = object["id"]?.intValue else {
        throw EnvelopeError.malformed("res requires an integer id")
      }
      guard let ok = object["ok"]?.boolValue else {
        throw EnvelopeError.malformed("res requires a boolean ok")
      }
      if ok {
        return .response(id: id, ok: true, result: object["r"] ?? .null, failure: nil)
      }
      let failure = object["e"]
      return .response(
        id: id,
        ok: false,
        result: nil,
        failure: BridgeFailure(
          code: failure?.string("code") ?? ProtocolV1.Code.internalError,
          message: failure?.string("msg") ?? "the bridge refused without a message"
        )
      )
    case "ev":
      guard let seq = object["seq"]?.intValue else {
        throw EnvelopeError.malformed("ev requires an integer seq")
      }
      guard let topic = object["m"]?.stringValue, !topic.isEmpty else {
        throw EnvelopeError.malformed("ev requires a topic")
      }
      return .event(seq: seq, topic: topic, payload: object["p"] ?? .null)
    default:
      throw EnvelopeError.malformed("frame has no known t discriminator")
    }
  }
}
