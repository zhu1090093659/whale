import Foundation

// Shared with the host adapter and Android client: SCTP is ordered, so the one-byte
// binary header only marks a non-final chunk (1) or the final/whole message (0).
enum WebRtcWire {
  static let label = "whale-webrtc-v1"
  static let chunkBytes = 60_000
  static let maxMessageBytes = 10 * 1024 * 1024
  static let maxSdpBytes = 128 * 1024
  static let sendBufferLimit: UInt64 = 4 * 1024 * 1024
  static let gatherTimeoutSeconds: Double = 6
  static let disconnectGraceSeconds: Double = 5

  static func encode(_ text: String) -> [Data] {
    let body = Array(text.utf8)
    guard !body.isEmpty, body.count <= maxMessageBytes else { return [] }
    let count = (body.count + chunkBytes - 1) / chunkBytes
    return (0..<count).map { index in
      let start = index * chunkBytes
      let end = min(body.count, start + chunkBytes)
      var frame = Data([index == count - 1 ? 0 : 1])
      frame.append(contentsOf: body[start..<end])
      return frame
    }
  }
}

struct WebRtcFrameAssembler {
  private var pending = Data()
  private(set) var broken = false

  mutating func reset() {
    pending.removeAll(keepingCapacity: false)
    broken = false
  }

  mutating func accept(_ frame: Data) -> String? {
    guard !broken, !frame.isEmpty, frame.count <= WebRtcWire.chunkBytes + 1 else { return corrupt() }
    let header = frame[0]
    guard header == 0 || header == 1 else { return corrupt() }
    let chunk = Data(frame.dropFirst())
    if header == 1 {
      guard !chunk.isEmpty, pending.count + chunk.count <= WebRtcWire.maxMessageBytes else { return corrupt() }
      pending.append(chunk)
      return nil
    }
    var whole = pending
    whole.append(chunk)
    let total = whole.count
    pending.removeAll(keepingCapacity: false)
    guard total > 0, total <= WebRtcWire.maxMessageBytes, let text = String(data: whole, encoding: .utf8) else { return corrupt() }
    return text
  }

  private mutating func corrupt() -> String? {
    pending.removeAll(keepingCapacity: false)
    broken = true
    return nil
  }
}
