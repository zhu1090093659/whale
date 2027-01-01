import CoreFoundation
import Foundation

// Host-to-client packet framing. Every piece is an ordinary independently authenticated W1
// record, so receipts and retransmissions cover bounded work; reassembly always precedes the
// existing envelope decoder and every expanded frame keeps the protocol's 10 MiB ceiling.
enum FramePacketError: Error, Equatable { case malformed(String) }

final class FramePacketAssembler: @unchecked Sendable {
  static let capability = "frame.packet.v1"
  static let chunkChars = 64 * 1024
  static let maxChunks = 256
  private static let prefix = #"{"t":"pkt","v":1,"#
  private static let maxRetainedChars = ProtocolV1.maxFrameBytes + 1024

  private struct Pending { let encoding: String; let total: Int; var parts: [String]; var chars: Int }
  private let lock = NSLock()
  private var pending: [String: Pending] = [:]
  private var retained = 0

  func reset() {
    lock.lock(); defer { lock.unlock() }
    pending.removeAll(keepingCapacity: false); retained = 0
  }

  /// A complete JSON frame, or nil while more authenticated pieces are required.
  func accept(_ text: String) throws -> String? {
    guard text.hasPrefix(Self.prefix) else { return text }
    let object: Any
    do { object = try JSONSerialization.jsonObject(with: Data(text.utf8)) }
    catch { throw FramePacketError.malformed("packet frame is not JSON") }
    guard let row = object as? [String: Any], (row["t"] as? String) == "pkt",
      let version = row["v"] as? NSNumber, version.intValue == 1, CFGetTypeID(version) != CFBooleanGetTypeID(),
      let encoding = row["e"] as? String, encoding == "raw" || encoding == "deflate",
      let id = row["id"] as? String, Self.validID(id),
      let totalNumber = row["n"] as? NSNumber, CFGetTypeID(totalNumber) != CFBooleanGetTypeID(),
      let indexNumber = row["i"] as? NSNumber, CFGetTypeID(indexNumber) != CFBooleanGetTypeID(),
      let data = row["d"] as? String, !data.isEmpty
    else { throw FramePacketError.malformed("packet frame fields are invalid") }
    let total = totalNumber.intValue, index = indexNumber.intValue
    guard total >= 1, total <= Self.maxChunks, index >= 0, index < total else {
      throw FramePacketError.malformed("packet frame index is out of bounds")
    }
    lock.lock(); defer { lock.unlock() }
    var entry = pending[id]
    if entry == nil {
      guard pending.count < 8 else { throw FramePacketError.malformed("too many concurrent packet frames") }
      entry = Pending(encoding: encoding, total: total, parts: [], chars: 0)
      pending[id] = entry
    }
    guard var current = entry, current.encoding == encoding, current.total == total,
      index == current.parts.count, retained + data.count <= Self.maxRetainedChars else {
      if let held = pending.removeValue(forKey: id) { retained -= held.chars }
      throw FramePacketError.malformed("packet frame sequence is invalid or too large")
    }
    current.parts.append(data); current.chars += data.count; retained += data.count
    pending[id] = current
    guard current.parts.count == current.total else { return nil }
    pending.removeValue(forKey: id); retained -= current.chars
    let decoded: String
    if encoding == "raw" { decoded = current.parts.joined() }
    else {
      guard let compressed = Base64URL.decode(current.parts.joined()) else {
        throw FramePacketError.malformed("packet frame compression is not base64url")
      }
      do { decoded = try Envelope.inflate(compressed) }
      catch { throw FramePacketError.malformed("packet frame compression is invalid or too large") }
    }
    guard decoded.utf8.count <= ProtocolV1.maxFrameBytes, decoded.hasPrefix("{"),
      !decoded.hasPrefix(Self.prefix) else {
      throw FramePacketError.malformed("packet frame expands past the protocol limit or nests packets")
    }
    return decoded
  }

  private static func validID(_ value: String) -> Bool {
    guard value.count >= 8, value.count <= 32 else { return false }
    return value.unicodeScalars.allSatisfy {
      ($0.value >= 48 && $0.value <= 57) || ($0.value >= 65 && $0.value <= 90) ||
        ($0.value >= 97 && $0.value <= 122) || $0.value == 95 || $0.value == 45
    }
  }
}
