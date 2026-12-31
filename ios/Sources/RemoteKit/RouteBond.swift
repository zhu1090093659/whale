import CryptoKit
import Foundation

// A clean transport close can remove only the primary lane; an authenticated alternate may keep the AEAD session.
// Policy or protocol failures must still end the whole session even when a direct lane happens to be warm.
func primaryCloseAllowsAlternatePath(_ code: Int?) -> Bool {
  guard let code else { return true }
  return [1000, 1001, 1012, 1013, 4001, 4002].contains(code)
}

struct BondLane: Sendable {
  enum Kind: String, Sendable { case primary, region, udp, tcp, quic }
  let id = UUID()
  let kind: Kind
  let send: @Sendable (String) -> Bool
  var datagramLimit = 1200
  var confirmed: (@Sendable () -> Void)?
  var retire: (@Sendable () -> Void)?
}

enum BondEvent: Sendable {
  case up(BondLane), down(UUID), receive(UUID, String), tick
}

// State is confined to BridgeClient. All network tasks publish through one bounded stream.
final class RouteBond {
  private struct Status {
    let lane: BondLane
    let born = Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000)
    var seenProbe = false
    var avoid: Int64 = 0
    let timing: BondTiming
    init(lane: BondLane) {
      self.lane = lane
      timing = BondTiming(udp: lane.kind == .udp)
    }
  }
  private struct Pending {
    let packet: String
    let start: Int64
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
  private var autoTask: Task<Void, Never>?
  var detached: Bool { paths[primary] == nil }
  private var workers: [Task<Void, Never>] = []
  private(set) var lastKind = BondLane.Kind.primary
  private(set) var lastRTT: Int64 = 0
  private var now: Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }

  init?(offer: JSONValue, socket: any BridgeSocket, standby: Bool, allowDirect: Bool = false,
        allowAuto: Bool = false,
        startEdge: (BondEdge, BondEdge.Feed) -> [Task<Void, Never>] = { $0.start($1) }) {
    self.standby = standby
    guard let raw = offer.string("key"), let bytes = Base64URL.decode(raw), bytes.count == 32 else { return nil }
    let edges = offer.array("edges").prefix(3).compactMap { BondEdge($0) }
    let direct = allowDirect ? DirectQUIC(offer["direct"]) : nil
    let mode = offer.string("auto")
    let discovery = allowAuto && !standby && (mode == "lan" || mode == "all") ? mode : nil
    guard !edges.isEmpty || direct != nil || discovery != nil else { return nil }
    autoMode = discovery
    key = SymmetricKey(data: bytes)
    let (stream, events) = AsyncStream.makeStream(of: BondEvent.self, bufferingPolicy: .bufferingOldest(512))
    self.stream = stream; self.events = events
    let (outbound, writer) = AsyncStream.makeStream(of: String.self, bufferingPolicy: .bufferingOldest(256))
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
        do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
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

  func pauseAutomatic() {
    // Never tear down the only remaining live lane just because the scene went inactive.
    guard !detached else { return }
    autoTask?.cancel(); autoTask = nil
  }

  func refreshAutomatic(subnets: [SubnetPrefix], allowed: @escaping @Sendable () async -> Bool,
                        exchange: @escaping AutomaticDirect.Exchange) {
    guard let mode = autoMode, !detached else { return }
    pauseAutomatic()
    autoTask = AutomaticDirect(mode: mode, subnets: subnets, allowed: allowed, exchange: exchange).start(events)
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
  func primaryReceive(_ packet: String) { events.yield(.receive(primary, packet)) }

  private func packet(_ type: String, _ n: Int, _ body: String = "") -> String {
    let input = Data("C.\(type).\(n).\(body)".utf8)
    let tag = HMAC<SHA256>.authenticationCode(for: input, using: key)
    return "W1.\(type).\(n).\(Base64URL.encode(Data(tag))).\(body)"
  }
  private func best(_ size: Int, except: UUID? = nil) -> Status? {
    let clock = now
    var winner: Status?, score = Int64.max
    if standby, except != primary, let direct = paths[primary], direct.avoid <= clock { return direct }
    for s in paths.values {
      let lane = s.lane
      if lane.id == except || (lane.id != primary && (s.timing.last == 0 || clock - s.timing.last > 25_000)) { continue }
      if lane.kind == .udp && size > lane.datagramLimit || lane.kind == .tcp && size > 65536 { continue }
      let cost: Int64 = lane.kind == .quic ? -2 : (lane.kind == .region ? 10 : (lane.id == primary ? 5 : 0))
      let penalty: Int64 = s.avoid > clock || s.timing.suspect(clock) ? 10000 : 0
      let rank = (s.timing.rtt == 0 ? 500 : s.timing.rtt) + cost + penalty
      if rank < score { score = rank; winner = s }
    }
    return winner
  }
  func send(_ sealed: String) throws {
    outgoing += 1
    let data = packet("d", outgoing, sealed)
    used += data.utf8.count
    guard waiting.count < 256, used <= 24 << 20, var selected = best(data.utf8.count) else {
      throw BridgeClientError.disconnected
    }
    if !selected.lane.send(data) {
      guard let other = best(data.utf8.count, except: selected.lane.id), other.lane.send(data) else {
        throw BridgeClientError.disconnected
      }
      selected = other
    }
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
    case .down(let id): paths.removeValue(forKey: id)
    case .tick:
      let clock = now
      let primaryLast = paths[primary]?.timing.last ?? 0
      let canExchange = primaryLast != 0 && clock - primaryLast <= 15_000
      for (id, s) in paths {
        if canExchange, let retire = s.lane.retire, s.timing.suspect(clock), clock - s.timing.last >= 12_000 {
          paths.removeValue(forKey: id); retire(); continue
        }
        if (s.lane.kind == .udp || s.lane.kind == .tcp) && clock - max(s.timing.last, s.born) > 30000 {
          paths.removeValue(forKey: id); continue
        }
        if s.timing.probeDue(clock) { probe(id) }
      }
      guard best(0) != nil else { throw BridgeClientError.disconnected }
      var localRepairs = 4
      for (n, var item) in waiting {
        if clock - item.start > 12000 { throw BridgeClientError.disconnected }
        let size = item.packet.utf8.count
        if let state = paths[item.lane] {
          if clock - item.at < state.timing.repairAfter { continue }
          if !item.repaired, state.lane.kind == .udp, size <= 1024, localRepairs > 0,
             state.avoid <= clock, !state.timing.suspect(clock), state.lane.send(item.packet) {
            item.at = clock; item.repaired = true; waiting[n] = item; localRepairs -= 1; continue
          }
        }
        guard let other = best(size, except: item.lane) ?? (clock - item.at >= 1200 ? best(size) : nil) else { continue }
        if other.lane.id != item.lane { paths[item.lane]?.avoid = clock + 10000 }
        if other.lane.send(item.packet) {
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
          HMAC<SHA256>.isValidAuthenticationCode(tag, authenticating: Data("H.\(f[1]).\(n).\(f[4])".utf8), using: key)
    else { return [] }
    switch f[1] {
    case "p":
      _ = state.lane.send(packet("r", n))
      if id != primary, state.timing.last == 0, !state.seenProbe {
        paths[id]?.seenProbe = true; probe(id)
      }
    case "r":
      if state.timing.pong(n, at: now) { state.lane.confirmed?() }
    case "a":
      if let sent = waiting.removeValue(forKey: n) {
        if !sent.repaired, sent.lane == id, state.timing.receipt(sent: sent.at, at: now) { state.lane.confirmed?() }
        used -= sent.packet.utf8.count; lastKind = state.lane.kind; lastRTT = state.timing.rtt
      }
    case "d":
      guard n < next + 256, f[4].first == "{" else { return [] }
      if n >= next, buffered[n] == nil {
        used += f[4].utf8.count
        guard used <= 24 << 20 else { throw BridgeClientError.disconnected }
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
