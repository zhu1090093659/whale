import Foundation

public enum UplinkScheduleClass: Int, CaseIterable, Sendable, Comparable {
  case control = 0
  case interactive = 1
  case realtime = 2
  case history = 3
  case background = 4

  public static func < (lhs: UplinkScheduleClass, rhs: UplinkScheduleClass) -> Bool {
    lhs.rawValue < rhs.rawValue
  }
}

// Negotiated by relay.schedule.v1 + frame.packet.v1 on standalone sessions only.
// Schedules plaintext JSON / raw pkt pieces BEFORE AEAD sealing and W1 sequencing, so
// encryption counters and sequence numbers follow exact wire emission order and
// retransmissions only ever repeat an already sealed W1 packet.
//
// Receiver budget invariants (§41.12 / §46.3):
// - At most ONE fragmented message is active at any moment, so at most 1 pkt ID is
//   incomplete on the peer (well under the 8-frame limit) and retained incomplete
//   characters never exceed one message (≤ 10 MiB).
// - Once a fragmented item emits piece 0 it owns the fragment token until its final
//   piece is returned; enqueued items are never dropped or partially deleted.
// - Short (unfragmented) messages and heartbeat/control never need the fragment token,
//   so independent short commands and heartbeats interleave between bulk pieces.
public struct RelayUplinkScheduler: Sendable {
  public struct DequeuedFrame: Equatable, Sendable {
    public let ticketID: UUID
    public let text: String
    public let finishedItem: Bool
    public let itemOriginalBytes: Int
  }

  private struct ScheduledItem {
    let ticketID: UUID
    let causalKey: String
    let parts: [String]
    let packetID: String?
    let originalBytes: Int
    var cursor: Int = 0
    var isFragmented: Bool { packetID != nil }
  }

  // Weighted fixed rotation of one 16-slot cycle: I=8, R=4, H=3, B=1.
  // Pointer lives strictly in 0..<16 and advances over empty/blocked slots, so an idle
  // lane never accumulates debt and never monopolizes on wake; any non-empty slot is
  // revisited within one bounded cycle. Low priority gets 1 turn per 16 active slots.
  private static let rotationTable: [UplinkScheduleClass] = [
    .interactive, .realtime, .interactive, .history,
    .interactive, .realtime, .interactive, .history,
    .interactive, .realtime, .interactive, .background,
    .interactive, .history, .interactive, .realtime,
  ]
  private static let maxControlBurst = 8
  private static let maxPendingItems = 512

  private let packetizeCharThreshold: Int
  private let chunkByteBudget: Int
  private let maxFrameBytes: Int
  private let makePacketID: @Sendable () -> String

  private var lanes: [UplinkScheduleClass: [ScheduledItem]] = [:]
  private var wrrIndex: Int = 0
  private var lastServedTicketByLane: [UplinkScheduleClass: UUID] = [:]
  private var activeFragmentTicket: UUID?
  private var activePacketIDs: Set<String> = []
  private var consecutiveControl = 0
  private var retainedBytes = 0

  public init(
    packetizeCharThreshold: Int = 64 * 1024,
    chunkByteBudget: Int = StandaloneRelay.packetChunkBytes,
    maxFrameBytes: Int = ProtocolV1.maxFrameBytes,
    makePacketID: @escaping @Sendable () -> String = {
      UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }
  ) {
    self.packetizeCharThreshold = packetizeCharThreshold
    self.chunkByteBudget = max(1, chunkByteBudget)
    self.maxFrameBytes = maxFrameBytes
    self.makePacketID = makePacketID
  }

  public var pendingItemCount: Int {
    lanes.values.reduce(0) { $0 + $1.count }
  }

  public var pendingPieceCount: Int {
    lanes.values.reduce(0) { partial, items in
      partial + items.reduce(0) { $0 + ($1.parts.count - $1.cursor) }
    }
  }

  // Called only when the underlying socket is being discarded/replaced. Per §41.12 the
  // peer discards incomplete state on connection rebuild; never call for live-socket drops.
  public mutating func reset() {
    lanes.removeAll(keepingCapacity: false)
    wrrIndex = 0
    lastServedTicketByLane.removeAll(keepingCapacity: false)
    activeFragmentTicket = nil
    activePacketIDs.removeAll(keepingCapacity: false)
    consecutiveControl = 0
    retainedBytes = 0
  }

  public mutating func enqueue(
    ticketID: UUID = UUID(), text: String, method: String, payload: JSONValue,
    isBusinessWrite: Bool
  ) throws {
    let bytes = text.utf8.count
    guard bytes <= maxFrameBytes else { throw StandaloneRelayError.payloadTooLarge }
    // Overload rejects only this new unqueued item; already-enqueued items are untouched.
    guard pendingItemCount < Self.maxPendingItems,
          retainedBytes + bytes <= StandaloneRelay.maxRetainedUplinkBytes else {
      throw StandaloneRelayError.payloadTooLarge
    }
    let lane = Self.lane(for: method, isBusinessWrite: isBusinessWrite)
    let causalKey = Self.causalKey(for: method, payload: payload, isBusinessWrite: isBusinessWrite)
    if text.count > packetizeCharThreshold || text.utf8.count > packetizeCharThreshold {
      let parts = Self.rawParts(text, byteBudget: chunkByteBudget)
      guard !parts.isEmpty, parts.count <= FramePacketAssembler.maxChunks else {
        throw StandaloneRelayError.payloadTooLarge
      }
      var pid = makePacketID()
      var attempts = 0
      while (pid.count < 8 || pid.count > 32 || activePacketIDs.contains(pid)), attempts < 16 {
        pid = makePacketID()
        attempts += 1
      }
      guard pid.count >= 8, pid.count <= 32, !activePacketIDs.contains(pid) else {
        throw StandaloneRelayError.payloadTooLarge
      }
      activePacketIDs.insert(pid)
      lanes[lane, default: []].append(ScheduledItem(
        ticketID: ticketID, causalKey: causalKey,
        parts: parts, packetID: pid, originalBytes: bytes))
    } else {
      lanes[lane, default: []].append(ScheduledItem(
        ticketID: ticketID, causalKey: causalKey,
        parts: [text], packetID: nil, originalBytes: bytes))
    }
    retainedBytes += bytes
  }

  public mutating func next() -> DequeuedFrame? {
    let controlAvailable = controlHeadEligible()
    let hasNonControlWork = hasAnyEligibleNonControlItem()
    if controlAvailable,
       consecutiveControl < Self.maxControlBurst || !hasNonControlWork,
       let frame = popControlHead() {
      consecutiveControl += 1
      return frame
    }

    // Fixed 16-slot cycle: at most 16 table positions inspected, zero unbounded passes.
    for offset in 0..<Self.rotationTable.count {
      let pos = (wrrIndex + offset) % Self.rotationTable.count
      let lane = Self.rotationTable[pos]
      if let frame = popEligible(in: lane) {
        wrrIndex = (pos + 1) % Self.rotationTable.count
        consecutiveControl = 0
        return frame
      }
    }

    // All non-control work is either absent or waiting; control still progresses.
    if controlAvailable, let frame = popControlHead() {
      consecutiveControl += 1
      return frame
    }
    // Defensive: non-control items existed but none matched the first scan (cannot happen
    // while fragment token owner is always eligible; keep deterministic drain).
    for lane in [UplinkScheduleClass.interactive, .realtime, .history, .background] {
      if let frame = popEligible(in: lane, ignoringRotationPreference: true) {
        consecutiveControl = 0
        return frame
      }
    }
    return nil
  }

  // MARK: - Eligibility (one linear pass per lane, O(N), never O(N²))

  private func fragmentAllows(_ item: ScheduledItem) -> Bool {
    guard item.isFragmented else { return true } // short frames never consume receiver pkt slots
    if item.ticketID == activeFragmentTicket { return true } // token owner always progresses
    return activeFragmentTicket == nil // unstarted fragments may acquire free token
  }

  private func controlHeadEligible() -> Bool {
    guard let head = lanes[.control]?.first else { return false }
    return fragmentAllows(head)
  }

  private func hasAnyEligibleNonControlItem() -> Bool {
    for lane in [UplinkScheduleClass.interactive, .realtime, .history, .background] {
      guard let items = lanes[lane], !items.isEmpty else { continue }
      var seen = Set<String>()
      for item in items {
        let causalOK = !seen.contains(item.causalKey)
        seen.insert(item.causalKey)
        if causalOK, fragmentAllows(item) { return true }
      }
    }
    return false
  }

  private mutating func popControlHead() -> DequeuedFrame? {
    guard var items = lanes[.control], !items.isEmpty, fragmentAllows(items[0]) else { return nil }
    return finishStep(in: .control, items: &items, index: 0)
  }

  private mutating func popEligible(
    in lane: UplinkScheduleClass, ignoringRotationPreference: Bool = false
  ) -> DequeuedFrame? {
    guard var items = lanes[lane], !items.isEmpty else { return nil }
    var seen = Set<String>(minimumCapacity: items.count)
    var eligible = [Bool](repeating: false, count: items.count)
    for index in items.indices {
      let key = items[index].causalKey
      let causalOK = !seen.contains(key)
      seen.insert(key)
      eligible[index] = causalOK && fragmentAllows(items[index])
    }

    var chosen: Int? = nil
    if !ignoringRotationPreference,
       let lastID = lastServedTicketByLane[lane],
       let lastPos = items.firstIndex(where: { $0.ticketID == lastID }) {
      for offset in 1...items.count {
        let candidate = (lastPos + offset) % items.count
        if eligible[candidate] { chosen = candidate; break }
      }
    }
    if chosen == nil {
      for index in items.indices where eligible[index] { chosen = index; break }
    }
    guard let index = chosen else { return nil }
    return finishStep(in: lane, items: &items, index: index)
  }

  private mutating func finishStep(
    in lane: UplinkScheduleClass, items: inout [ScheduledItem], index: Int
  ) -> DequeuedFrame? {
    var item = items[index]
    let partIndex = item.cursor
    guard partIndex < item.parts.count else { return nil }
    lastServedTicketByLane[lane] = item.ticketID
    if item.isFragmented, activeFragmentTicket == nil {
      activeFragmentTicket = item.ticketID // acquire token on first emitted piece
    }
    let text: String
    if let pid = item.packetID {
      text = Self.makePacketJSON(id: pid, index: partIndex, count: item.parts.count, data: item.parts[partIndex])
    } else {
      text = item.parts[partIndex]
    }
    item.cursor += 1
    let finished = item.cursor >= item.parts.count
    if finished {
      items.remove(at: index)
      retainedBytes = max(0, retainedBytes - item.originalBytes)
      if let pid = item.packetID { activePacketIDs.remove(pid) }
      if activeFragmentTicket == item.ticketID { activeFragmentTicket = nil } // release token on final piece
    } else {
      items[index] = item
    }
    lanes[lane] = items
    return DequeuedFrame(
      ticketID: item.ticketID, text: text,
      finishedItem: finished, itemOriginalBytes: item.originalBytes)
  }

  // MARK: - Classification and framing

  public static func lane(for method: String, isBusinessWrite: Bool) -> UplinkScheduleClass {
    if isBusinessWrite { return .interactive }
    switch method {
    case "ping", "pong", ProtocolV1.Method.hello, ProtocolV1.Method.pairBegin, ProtocolV1.Method.pairFinish,
         ProtocolV1.Method.transportBond, ProtocolV1.Method.transportWebRtc,
         ProtocolV1.Method.transportRoutes, ProtocolV1.Method.transportRendezvous:
      return .control
    default:
      if method.hasPrefix("terminal.") { return .realtime }
      if method.hasPrefix("session.history") || method.hasPrefix("session.attachment")
        || method == ProtocolV1.Method.sessionSnapshot
        || method.hasPrefix("files.read") {
        return .history
      }
      if method.hasPrefix("usage.") || method == ProtocolV1.Method.sessionList
        || method == ProtocolV1.Method.sessionTitles || method.hasPrefix("push.") {
        return .background
      }
      return .interactive
    }
  }

  public static func causalKey(for method: String, payload: JSONValue, isBusinessWrite: Bool) -> String {
    guard isBusinessWrite else { return "read:\(UUID().uuidString)" }
    if let session = payload.string("sessionId"), !session.isEmpty {
      return "session:\(session)"
    }
    if method.hasPrefix("board.") { return "board" }
    return "writes:global"
  }

  static func rawParts(_ text: String, byteBudget: Int) -> [String] {
    guard byteBudget > 0 else { return [text] }
    var parts: [String] = []
    var current = ""
    var currentBytes = 0
    for character in text {
      let size = character.utf8.count
      if currentBytes > 0, currentBytes + size > byteBudget {
        parts.append(current)
        current = ""
        currentBytes = 0
      }
      current.append(character)
      currentBytes += size
    }
    if !current.isEmpty { parts.append(current) }
    return parts
  }

  public static func makePacketJSON(id: String, index: Int, count: Int, data: String) -> String {
    // Field order is contract-fixed: {"t":"pkt","v":1,... and uplink e is always "raw".
    "{\"t\":\"pkt\",\"v\":1,\"e\":\"raw\",\"id\":\"\(id)\",\"i\":\(index),\"n\":\(count),\"d\":\(jsonStringLiteral(data))}"
  }

  static func jsonStringLiteral(_ value: String) -> String {
    var out = "\""
    for scalar in value.unicodeScalars {
      switch scalar.value {
      case 0x22: out += "\\\""
      case 0x5C: out += "\\\\"
      case 0x08: out += "\\b"
      case 0x0C: out += "\\f"
      case 0x0A: out += "\\n"
      case 0x0D: out += "\\r"
      case 0x09: out += "\\t"
      case 0x00...0x1F:
        out += String(format: "\\u%04x", scalar.value)
      default:
        out.unicodeScalars.append(scalar)
      }
    }
    out += "\""
    return out
  }
}