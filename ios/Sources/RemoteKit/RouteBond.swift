import CryptoKit
import Foundation

// A clean transport close can remove only the primary lane; an authenticated alternate may keep the AEAD session.
// Policy or protocol failures must still end the whole session even when a direct lane happens to be warm.
func primaryCloseAllowsAlternatePath(_ code: Int?) -> Bool {
  guard let code else { return true }
  return [1000, 1001, 1012, 1013, 4001, 4002].contains(code)
}

struct BondLane: Sendable {
  enum Kind: String, Sendable { case primary, region, udp, tcp, quic, webrtc }
  let id = UUID()
  let kind: Kind
  let send: @Sendable (String) -> Bool
  var datagramLimit = 1200
  var isLAN = false
  var confirmed: (@Sendable () -> Void)?
  var retire: (@Sendable () -> Void)?
}

enum BondEvent: Sendable {
  case up(BondLane), down(UUID), receive(UUID, String), tick
}

// State is confined to BridgeClient. All network tasks publish through one unbounded stream
// while payload memory remains strictly bounded by waiting/used limits.
final class RouteBond {
  static let largeUdpSplitBytes = 12_288
  static let localRepairPacketLimit = 8_192
  static let localRepairByteBudget = 16_384
  static let waitingTimeoutMs: Int64 = 15_000
  static let minUdpCwndBytes = 8 * 1024
  static let initialUdpCwndBytes = 24 * 1024
  static let udpSsthreshBytes = 64 * 1024
  static let maxUdpCwndBytes = 128 * 1024
  static let avoidBackoffMs: [Int64] = [1_500, 3_000, 6_000, 10_000]

  private final class Status {
    let lane: BondLane
    let born = Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000)
    var seenProbe = false
    var avoid: Int64 = 0
    var consecutiveAvoids = 0
    var inflightBytes = 0
    var cwndBytes = RouteBond.initialUdpCwndBytes
    var authRejections = 0
    let timing: BondTiming
    init(lane: BondLane) {
      self.lane = lane
      timing = BondTiming(udp: lane.kind == .udp)
    }
  }
  private struct Pending {
    let packet: String
    var start: Int64
    var at: Int64
    var lane: UUID
    var repaired = false
  }
  private let key: SymmetricKey
  private var paths: [UUID: Status] = [:]
  private var waiting: [Int: Pending] = [:]
  private var buffered: [Int: String] = [:]
  private var next = 1, outgoing = 0, used = 0, pingID = 0
  private let events: AsyncStream<BondEvent>.Continuation
  let stream: AsyncStream<BondEvent>
  private let primary: UUID
  private let standby: Bool
  private let autoMode: String?
  private let relayStunHost: String?
  private let lowPowerMode: @Sendable () -> Bool
  private let onDiagnostic: (@Sendable (DirectDiagnostic) -> Void)?
  private let waitingTimeoutMs: Int64
  private var customStunServers: [StunEndpoint]
  private var autoTask: Task<Void, Never>?
  var detached: Bool { paths[primary] == nil }
  var hasReliableSignalingPath: Bool {
    let clock = now
    return paths.values.contains {
      $0.lane.kind != .udp && $0.timing.last != 0 && clock - $0.timing.last <= 15_000 &&
        $0.avoid <= clock && !$0.timing.suspect(clock)
    }
  }
  private var workers: [Task<Void, Never>] = []
  private(set) var lastKind = BondLane.Kind.primary
  private(set) var lastRTT: Int64 = 0
  private(set) var lastVerifiedInboundAt: Int64 = 0
  private(set) var lastFailureReason: String? = nil
  private var lastVerifiedDirectAt: Int64 = 0
  private var now: Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }

  init?(offer: JSONValue, socket: any BridgeSocket, standby: Bool, allowDirect: Bool = false,
        allowAuto: Bool = false, allowWebRtc: Bool = false, relayStunHost: String? = nil,
        customStunServers: [StunEndpoint] = [],
        lowPowerMode: @escaping @Sendable () -> Bool = { false },
        onDiagnostic: (@Sendable (DirectDiagnostic) -> Void)? = nil,
        waitingTimeoutMs: Int64 = RouteBond.waitingTimeoutMs,
        startEdge: (BondEdge, BondEdge.Feed) -> [Task<Void, Never>] = { $0.start($1) }) {
    self.standby = standby
    self.relayStunHost = relayStunHost
    self.customStunServers = customStunServers
    self.lowPowerMode = lowPowerMode
    self.onDiagnostic = onDiagnostic
    self.waitingTimeoutMs = waitingTimeoutMs
    guard let raw = offer.string("key"), let bytes = Base64URL.decode(raw), bytes.count == 32 else { return nil }
    let edges = offer.array("edges").prefix(3).compactMap { BondEdge($0) }
    let direct = allowDirect ? DirectQUIC(offer["direct"]) : nil
    let mode = offer.string("auto")
    let discovery = allowAuto && !standby && (mode == "lan" || mode == "all") ? mode : nil
    let webRtc = allowWebRtc && offer.bool("webrtc") == true
    guard !edges.isEmpty || direct != nil || discovery != nil || webRtc else { return nil }
    autoMode = discovery
    key = SymmetricKey(data: bytes)
    let (stream, events) = AsyncStream.makeStream(of: BondEvent.self, bufferingPolicy: .unbounded)
    self.stream = stream; self.events = events
    let (outbound, writer) = AsyncStream.makeStream(of: String.self, bufferingPolicy: .unbounded)
    let lane = BondLane(kind: .primary, send: { packet in
      if case .enqueued = writer.yield(packet) { return true }
      return false
    })
    primary = lane.id
    workers.append(Task {
      do {
        for await packet in outbound { try await socket.send(.string(packet)) }
      } catch { events.yield(.down(lane.id)) }
    })
    workers.append(Task {
      while !Task.isCancelled {
        do { try await Task.sleep(for: .milliseconds(50)) } catch { return }
        events.yield(.tick)
      }
    })
    paths[lane.id] = Status(lane: lane); probe(lane.id)
    if let direct { workers.append(direct.start(events)) }
    for edge in edges { workers.append(contentsOf: startEdge(edge, events)) }
  }

  var hasRecentAutomatic: Bool {
    let clock = now
    return autoTask != nil && paths.values.contains {
      $0.lane.retire != nil && $0.timing.last != 0 && clock - $0.timing.last < 10_000
    }
  }

  func hasRecentDirectActivity(windowMs: Int64 = 15_000) -> Bool {
    lastVerifiedDirectAt != 0 && now - lastVerifiedDirectAt < windowMs
  }

  func updateCustomStunServers(_ servers: [StunEndpoint]) {
    customStunServers = servers
  }

  func udpCwndForTest(_ id: UUID) -> Int? { paths[id]?.cwndBytes }
  func udpInflightForTest(_ id: UUID) -> Int? { paths[id]?.inflightBytes }

  func pauseAutomatic() {
    // Never tear down the only remaining live lane just because the scene went inactive.
    guard !detached || hasReliableSignalingPath else { return }
    autoTask?.cancel(); autoTask = nil
  }

  func refreshAutomatic(subnets: [SubnetPrefix], networkGeneration: UInt64 = 0,
                        allowed: @escaping @Sendable () async -> Bool,
                        exchange: @escaping AutomaticDirect.Exchange) {
    guard let mode = autoMode, (!detached || hasReliableSignalingPath) else { return }
    pauseAutomatic()
    autoTask = AutomaticDirect(
      mode: mode, subnets: subnets, relayStunHost: relayStunHost,
      customStunServers: customStunServers, networkGeneration: networkGeneration,
      lowPowerMode: lowPowerMode, onDiagnostic: onDiagnostic,
      allowed: allowed, exchange: exchange
    ).start(events)
  }

  func stop() {
    autoTask?.cancel(); autoTask = nil
    events.finish(); workers.forEach { $0.cancel() }; workers.removeAll()
    paths.removeAll(); waiting.removeAll(); buffered.removeAll()
  }
  deinit { stop() }

  func primaryLost() -> Bool {
    paths.removeValue(forKey: primary)
    return best(0) != nil
  }
  // The WebRTC adapter runs on native threads; AsyncStream is the only safe entry into this state.
  func adopt(_ lane: BondLane) { events.yield(.up(lane)) }
  func drop(_ id: UUID) { events.yield(.down(id)) }
  func receiveLane(_ id: UUID, _ packet: String) { events.yield(.receive(id, packet)) }
  func primaryReceive(_ packet: String) { events.yield(.receive(primary, packet)) }

  private func packet(_ type: String, _ n: Int, _ body: String = "") -> String {
    let input = Data("C.\(type).\(n).\(body)".utf8)
    let tag = HMAC<SHA256>.authenticationCode(for: input, using: key)
    return "W1.\(type).\(n).\(Base64URL.encode(Data(tag))).\(body)"
  }
  private func laneWeight(_ lane: BondLane) -> Int64 {
    switch lane.kind {
    case .udp: lane.isLAN ? -25 : -15
    case .quic: -15
    case .webrtc: -20
    case .tcp: -10
    case .region: 30
    case .primary: 45
    }
  }
  private func best(_ size: Int, except: UUID? = nil) -> Status? {
    let clock = now
    if standby, except != primary, let direct = paths[primary], direct.avoid <= clock { return direct }
    var eligible: [Status] = []
    for s in paths.values {
      let lane = s.lane
      if lane.id == except || (lane.id != primary && (s.timing.last == 0 || clock - s.timing.last > 25_000)) { continue }
      if lane.kind == .udp && size > lane.datagramLimit || lane.kind == .tcp && size > 65536 ||
         lane.kind == .webrtc && size > lane.datagramLimit { continue }
      eligible.append(s)
    }
    let hasHealthyReliable = eligible.contains {
      $0.lane.kind != .udp && $0.avoid <= clock && !$0.timing.suspect(clock)
    }
    let splitLarge = size > Self.largeUdpSplitBytes && hasHealthyReliable
    var congestedUdp = false
    var winner: Status?, score = Int64.max
    for s in eligible {
      let largeUdpPenalty: Int64 = (splitLarge && s.lane.kind == .udp) ? 2000 : 0
      let isCongested = hasHealthyReliable && s.lane.kind == .udp && s.inflightBytes + size > s.cwndBytes
      if isCongested { congestedUdp = true }
      let congestionPenalty: Int64 = isCongested ? 2000 : 0
      let penalty: Int64 = s.avoid > clock || s.timing.suspect(clock) ? 10000 : 0
      let rank = (s.timing.rtt == 0 ? 500 : s.timing.rtt) + laneWeight(s.lane) + largeUdpPenalty + congestionPenalty + penalty
      if rank < score { score = rank; winner = s }
    }
    if congestedUdp, let winner, winner.lane.kind != .udp {
      onDiagnostic?(DirectDiagnostic(code: .udpCongested))
    }
    return winner
  }
  private func retireRedundantWanUdp(keep id: UUID) {
    for (otherID, status) in paths where otherID != id && !status.lane.isLAN && status.lane.kind == .udp {
      guard let retire = status.lane.retire else { continue }
      status.inflightBytes = 0
      paths.removeValue(forKey: otherID)
      retire()
    }
  }
  func send(_ sealed: String) throws {
    outgoing += 1
    let data = packet("d", outgoing, sealed)
    let size = data.utf8.count
    used += size
    guard waiting.count < 256, used <= 24 << 20 else {
      lastFailureReason = "send-buffer-limit"
      throw BridgeClientError.disconnected
    }
    guard var selected = best(size) else {
      lastFailureReason = "no-send-lane"
      throw BridgeClientError.disconnected
    }
    if !selected.lane.send(data) {
      guard let other = best(size, except: selected.lane.id), other.lane.send(data) else {
        lastFailureReason = "no-send-lane"
        throw BridgeClientError.disconnected
      }
      selected = other
    }
    selected.inflightBytes += size
    waiting[outgoing] = Pending(packet: data, start: now, at: now, lane: selected.lane.id)
  }
  private func probe(_ id: UUID) {
    guard let state = paths[id] else { return }
    pingID += 1; state.timing.sentProbe(pingID, at: now)
    _ = state.lane.send(packet("p", pingID))
  }
  func process(_ event: BondEvent) throws -> [String] {
    switch event {
    case .up(let lane): paths[lane.id] = Status(lane: lane); probe(lane.id)
    case .down(let id):
      paths[id]?.inflightBytes = 0
      paths.removeValue(forKey: id)
    case .tick:
      let clock = now
      let canExchange = hasReliableSignalingPath
      let lowPower = lowPowerMode()
      for (id, s) in paths {
        if canExchange, let retire = s.lane.retire, s.timing.suspect(clock), clock - s.timing.last >= 12_000 {
          s.inflightBytes = 0
          onDiagnostic?(DirectDiagnostic(code: .mappingExpired))
          paths.removeValue(forKey: id); retire(); continue
        }
        if (s.lane.kind == .udp || s.lane.kind == .tcp) && clock - max(s.timing.last, s.born) > 30000 {
          s.inflightBytes = 0
          if s.lane.kind == .udp && s.timing.last != 0 {
            onDiagnostic?(DirectDiagnostic(code: .mappingExpired))
          }
          paths.removeValue(forKey: id); continue
        }
        if s.lane.kind == .webrtc, clock - max(s.timing.last, s.born) > 45000 {
          s.inflightBytes = 0
          paths.removeValue(forKey: id); s.lane.retire?(); continue
        }
        if s.timing.probeDue(clock, lowPower: lowPower) { probe(id) }
      }
      guard best(0) != nil else {
        lastFailureReason = "no-live-lane"
        throw BridgeClientError.disconnected
      }
      var localRepairs = 4
      var localRepairBytes = Self.localRepairByteBudget
      for (n, var item) in waiting {
        if clock - item.start > waitingTimeoutMs {
          // A delayed receipt is congestion, not session death: a large ordered frame can hold
          // this acknowledgement behind it. Move only the sealed W1 packet to primary when
          // possible; otherwise keep retrying it instead of tearing down the live session.
          if item.lane != primary, let fallback = paths[primary], fallback.lane.send(item.packet) {
            if let previous = paths[item.lane] {
              let size = item.packet.utf8.count
              previous.inflightBytes = max(0, previous.inflightBytes - size)
              let index = min(Self.avoidBackoffMs.count - 1, max(0, previous.consecutiveAvoids))
              previous.avoid = clock + Self.avoidBackoffMs[index]
              previous.consecutiveAvoids = min(Self.avoidBackoffMs.count - 1, previous.consecutiveAvoids + 1)
            }
            fallback.inflightBytes += item.packet.utf8.count
            item.lane = primary
            item.at = clock
            item.start = clock
            item.repaired = true
            waiting[n] = item
            continue
          }
          item.start = clock
        }
        let size = item.packet.utf8.count
        if let state = paths[item.lane] {
          if clock - item.at < state.timing.repairAfter { continue }
          if !item.repaired, state.lane.kind == .udp, size <= Self.localRepairPacketLimit,
             localRepairs > 0, localRepairBytes >= size,
             state.avoid <= clock, !state.timing.suspect(clock), state.lane.send(item.packet) {
            state.cwndBytes = max(Self.minUdpCwndBytes, state.cwndBytes / 2)
            item.at = clock; item.repaired = true; waiting[n] = item
            localRepairs -= 1; localRepairBytes -= size; continue
          }
        }
        guard let other = best(size, except: item.lane) ?? (clock - item.at >= 1200 ? best(size) : nil) else { continue }
        if other.lane.id != item.lane, let previous = paths[item.lane] {
          if previous.lane.kind == .udp {
            previous.cwndBytes = max(Self.minUdpCwndBytes, previous.cwndBytes / 2)
          }
          let index = min(Self.avoidBackoffMs.count - 1, max(0, previous.consecutiveAvoids))
          previous.avoid = clock + Self.avoidBackoffMs[index]
          previous.consecutiveAvoids = min(Self.avoidBackoffMs.count - 1, previous.consecutiveAvoids + 1)
        }
        if other.lane.send(item.packet) {
          if other.lane.id != item.lane {
            if let previous = paths[item.lane] {
              previous.inflightBytes = max(0, previous.inflightBytes - size)
            }
            other.inflightBytes += size
          }
          if other.lane.id != item.lane { item.start = clock }
          item.lane = other.lane.id; item.at = clock; item.repaired = true; waiting[n] = item
        }
      }
    case .receive(let id, let raw): return try receive(id, raw)
    }
    return []
  }

  private func receive(_ id: UUID, _ raw: String) throws -> [String] {
    guard let state = paths[id], raw.utf8.count <= 10 << 20 else { return [] }
    let f = raw.split(separator: ".", maxSplits: 4, omittingEmptySubsequences: false)
    guard f.count == 5, f[0] == "W1", let n = Int(f[2]), n > 0, String(n) == String(f[2]),
          f[3].count == 43, let tag = Base64URL.decode(String(f[3])), (f[1] == "d") == !f[4].isEmpty,
          HMAC<SHA256>.isValidAuthenticationCode(tag, authenticating: Data("H.\(f[1]).\(n).\(f[4])".utf8), using: key) else {
      if state.lane.kind == .udp {
        state.authRejections += 1
        if state.timing.last == 0 || state.authRejections >= 3 {
          onDiagnostic?(DirectDiagnostic(code: .authRejected))
        }
      }
      return []
    }
    let clock = now
    lastVerifiedInboundAt = clock
    if id != primary { lastVerifiedDirectAt = clock }
    switch f[1] {
    case "p":
      _ = state.lane.send(packet("r", n))
      if id != primary, state.timing.last == 0, !state.seenProbe {
        state.seenProbe = true; probe(id)
      }
    case "r":
      if state.timing.pong(n, at: clock) {
        state.avoid = 0
        state.consecutiveAvoids = 0
        state.lane.confirmed?()
        if id != primary, state.lane.isLAN, state.lane.kind == .udp {
          retireRedundantWanUdp(keep: id)
        }
      }
    case "a":
      if let sent = waiting.removeValue(forKey: n) {
        let ackedBytes = sent.packet.utf8.count
        if let owner = paths[sent.lane] {
          owner.inflightBytes = max(0, owner.inflightBytes - ackedBytes)
        }
        if !sent.repaired, sent.lane == id, state.timing.receipt(sent: sent.at, at: clock) {
          state.avoid = 0
          state.consecutiveAvoids = 0
          if state.lane.kind == .udp {
            if state.cwndBytes < Self.udpSsthreshBytes {
              state.cwndBytes = min(Self.maxUdpCwndBytes, state.cwndBytes + min(ackedBytes, 4_096))
            } else {
              state.cwndBytes = min(Self.maxUdpCwndBytes, state.cwndBytes + max(1_024, (ackedBytes * 1_024) / state.cwndBytes))
            }
          }
          state.lane.confirmed?()
        }
        used -= ackedBytes; lastKind = state.lane.kind; lastRTT = state.timing.rtt
        if state.lane.kind == .udp { onDiagnostic?(DirectDiagnostic(code: .udpActive)) }
      }
    case "d":
      guard n < next + 256, f[4].first == "{" else { return [] }
      if n >= next, buffered[n] == nil {
        used += f[4].utf8.count
        guard used <= 24 << 20 else {
          lastFailureReason = "recv-buffer-limit"
          throw BridgeClientError.disconnected
        }
        buffered[n] = String(f[4])
      }
      _ = state.lane.send(packet("a", n))
      var output: [String] = []
      while let message = buffered.removeValue(forKey: next) {
        next += 1; used -= message.utf8.count; output.append(message)
      }
      return output
    default: break
    }
    return []
  }
}
