// Confined to the bond event loop; all timestamps are monotonic milliseconds.
final class BondTiming {
  // ICE/DISCO-style fast progressive burst during initial UDP hole punching.
  static let initialUdpProbeBurstMs: [Int64] = [0, 40, 60, 100, 150, 250, 400, 600]
  private let udp: Bool
  private var probes: [(id: Int, sent: Int64)] = []
  private var deviation: Int64 = 0
  private(set) var last: Int64 = 0
  private(set) var rtt: Int64 = 0

  init(udp: Bool) { self.udp = udp }

  var repairAfter: Int64 {
    guard udp else { return max(250, 3 * rtt) }
    return min(1500, max(250, rtt + max(100, 4 * deviation)))
  }

  func sentProbe(_ id: Int, at now: Int64) {
    if !udp { probes.removeAll(keepingCapacity: true) }
    let limit = (udp && last == 0) ? 8 : 4
    if probes.count == limit { probes.removeFirst() }
    probes.append((id, now))
  }

  func probeDue(_ now: Int64, lowPower: Bool = false) -> Bool {
    let interval: Int64
    if !udp { interval = last == 0 ? 1000 : 10_000 }
    else if last == 0 {
      interval = probes.count < Self.initialUdpProbeBurstMs.count ? Self.initialUdpProbeBurstMs[probes.count] : 800
    }
    else if probes.isEmpty { interval = lowPower ? 20_000 : 8000 }
    else if probes.count < 3 { interval = max(1000, repairAfter) }
    else { interval = 3000 }
    return now - (probes.last?.sent ?? last) >= interval
  }

  func suspect(_ now: Int64) -> Bool {
    udp && last != 0 && probes.count >= 3 && now - probes[2].sent >= max(1000, repairAfter)
  }

  func pong(_ id: Int, at now: Int64) -> Bool {
    guard let sent = probes.first(where: { $0.id == id })?.sent else { return false }
    return confirm(sent, now)
  }

  // A receipt must not bootstrap a path or sample a retransmission.
  func receipt(sent: Int64, at now: Int64) -> Bool {
    udp && last != 0 && confirm(sent, now)
  }

  private func confirm(_ sent: Int64, _ now: Int64) -> Bool {
    let elapsed = now - sent
    guard elapsed >= 0, !udp || elapsed <= 3000 else { return false }
    let sample = max(1, elapsed)
    if !udp || rtt == 0 {
      rtt = sample; deviation = sample / 2
    } else {
      deviation = (3 * deviation + abs(rtt - sample) + 2) / 4
      rtt = (7 * rtt + sample + 4) / 8
    }
    probes.removeAll(keepingCapacity: true)
    last = now
    return true
  }
}
