import Darwin
import Foundation

// A direct path carries only intact, authenticated W1 frames. Never interpret a fragment as an RPC.
struct DirectPieces {
  private struct Parts {
    let started: Int64
    var bodies: [String?]
    var received = 0
  }
  private var open: [Int: Parts] = [:]

  mutating func accept(_ text: String, now: Int64) -> String? {
    let f = text.split(separator: ".", maxSplits: 3, omittingEmptySubsequences: false)
    guard f.count == 4, let id = Int(f[0]), (1...999_999_999_999_999).contains(id), String(id) == f[0],
          let index = Int(f[1]), String(index) == f[1], let count = Int(f[2]), String(count) == f[2],
          (1...64).contains(count), (0..<count).contains(index), (1...1024).contains(f[3].utf8.count),
          index == count - 1 || f[3].utf8.count == 1024 else { return nil }
    if count == 1 { return String(f[3]) }
    open = open.filter { now - $0.value.started <= 2000 }
    if open[id] == nil {
      guard open.count < 8 else { return nil }
      open[id] = Parts(started: now, bodies: Array(repeating: nil, count: count))
    }
    guard open[id]?.bodies.count == count, open[id]?.bodies[index] == nil else { return nil }
    open[id]?.bodies[index] = String(f[3]); open[id]?.received += 1
    guard open[id]?.received == count else { return nil }
    return open.removeValue(forKey: id)?.bodies.compactMap { $0 }.joined()
  }
}

enum AutoDirectIP {
  static func isPublic(_ ip: IPAddressInfo) -> Bool {
    let b = ip.bytes
    if ip.isIPv6 {
      guard (32...63).contains(b[0]), !b.starts(with: [32, 2]), !b.starts(with: [63, 255]) else { return false }
      return !b.starts(with: [32, 1, 0, 0]) && !b.starts(with: [32, 1, 13, 184])
    }
    guard !ip.isLANRange, !ip.isLoopback, (1...223).contains(b[0]) else { return false }
    if b[0] == 100 && (64...127).contains(b[1]) { return false }
    if b[0] == 198 && (18...19).contains(b[1]) { return false }
    return !b.starts(with: [192, 0, 0]) && !b.starts(with: [192, 0, 2]) && !b.starts(with: [192, 88, 99])
      && !b.starts(with: [198, 51, 100]) && !b.starts(with: [203, 0, 113])
  }

  static func onLink(_ ip: IPAddressInfo, _ networks: [SubnetPrefix]) -> Bool {
    guard ip.isIPv4, ip.isLANRange, !ip.isLinkLocal else { return false }
    let address = ip.bytes.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
    return networks.contains { prefix in
      guard (8...30).contains(prefix.prefixLength), prefix.contains(host: ip.canonicalString) else { return false }
      let mask = UInt32.max >> prefix.prefixLength
      return address & mask != 0 && address & mask != mask
    }
  }

  static func localIPv6() -> IPAddressInfo? {
    var list: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&list) == 0 else { return nil }
    defer { freeifaddrs(list) }
    var cursor = list
    while let entry = cursor?.pointee {
      cursor = entry.ifa_next
      guard let addr = entry.ifa_addr, Int32(addr.pointee.sa_family) == AF_INET6,
            entry.ifa_flags & UInt32(IFF_UP) != 0, let name = entry.ifa_name else { continue }
      let iface = String(cString: name)
      guard iface.hasPrefix("en") || iface.hasPrefix("pdp_ip") else { continue }
      var v6 = sockaddr_in6()
      memcpy(&v6, addr, MemoryLayout<sockaddr_in6>.size)
      if let ip = IPAddressInfo(bytes: withUnsafeBytes(of: v6.sin6_addr) { Array($0) }), isPublic(ip) { return ip }
    }
    return nil
  }
}

struct AutomaticDirect: Sendable {
  typealias Exchange = @Sendable (JSONValue) async throws -> JSONValue
  let mode: String
  let subnets: [SubnetPrefix]
  let allowed: @Sendable () async -> Bool
  let exchange: Exchange

  func start(_ feed: BondEdge.Feed) -> Task<Void, Never> {
    Task {
      var backoff = 5
      while !Task.isCancelled {
        let started = ContinuousClock.now
        var established = false
        for kind in mode == "lan" ? ["lan"] : ["lan", "v6", "wan"] {
          guard !Task.isCancelled, await allowed(), !Task.isCancelled else { return }
          if kind == "lan" && subnets.isEmpty { continue }
          let v6 = kind == "v6" ? AutoDirectIP.localIPv6() : nil
          if kind == "v6" && v6 == nil { continue }
          guard let socket = AutoSocket(v6: v6) else { continue }
          let reached = await withTaskCancellationHandler {
            await attempt(kind, socket, v6: v6, feed: feed)
          } onCancel: { socket.stop() }
          if reached { established = true; break }
        }
        let wait: Duration = established ? max(.zero, .seconds(5) - (ContinuousClock.now - started)) : .seconds(backoff)
        do { try await Task.sleep(for: wait) } catch { return }
        backoff = established ? 5 : min(120, backoff * 2)
      }
    }
  }

  private func attempt(_ kind: String, _ socket: AutoSocket, v6: IPAddressInfo?, feed: BondEdge.Feed) async -> Bool {
    var query: [String: JSONValue] = ["kind": .string(kind)]
    if kind != "lan" {
      let mapped: UdpMappedAddress?
      if let v6 { mapped = socket.localPort().map { UdpMappedAddress(ip: v6, port: $0) } }
      else {
        mapped = await withCheckedContinuation { continuation in
          DispatchQueue.global(qos: .utility).async { continuation.resume(returning: socket.observe()) }
        }
      }
      guard let mapped, mapped.port >= 1024, AutoDirectIP.isPublic(mapped.ip) else { return false }
      query["ip"] = .string(mapped.ip.canonicalString); query["port"] = .int(Int(mapped.port))
    }
    guard !Task.isCancelled, let offer = try? await exchange(.object(query)), !Task.isCancelled,
          let slot = offer.string("slot"), slot.utf8.count == 22, Base64URL.decode(slot)?.count == 16,
          let number = offer.int("port"), let port = UInt16(exactly: number), port >= 1024 else { return false }
    let target: IPAddressInfo?
    if kind == "lan" {
      target = offer.array("addresses").prefix(8).compactMap { $0.stringValue.flatMap(IPAddressInfo.parseIPv4Strict) }
        .first { AutoDirectIP.onLink($0, subnets) }
    } else {
      guard let host = offer.string("ip"), host.utf8.count <= 45,
            let ip = kind == "v6" ? IPAddressInfo.parseIPv6Bytes(host) : IPAddressInfo.parseIPv4Strict(host),
            AutoDirectIP.isPublic(ip) else { return false }
      target = ip
    }
    guard let target else { return false }
    return await withCheckedContinuation { continuation in
      DispatchQueue.global(qos: .utility).async {
        continuation.resume(returning: socket.run(target, port: port, slot: slot, feed: feed))
      }
    }
  }
}

// A worker owns one socket from Binding to delivery. The receive queue never blocks BridgeClient.
private final class AutoSocket: @unchecked Sendable {
  private let fd: Int32
  private let lock = NSLock()
  private var stopped = false
  private var serial = 0
  private var last: Int64 = 0
  private var now: Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }

  init?(v6: IPAddressInfo?) {
    let descriptor = Darwin.socket(v6 == nil ? AF_INET : AF_INET6, SOCK_DGRAM, 0)
    guard descriptor >= 0 else { return nil }
    guard Self.endpoint(v6, port: 0, { Darwin.bind(descriptor, $0, $1) }) == 0,
          fcntl(descriptor, F_SETFL, O_NONBLOCK) == 0 else { Darwin.close(descriptor); return nil }
    fd = descriptor
  }

  deinit { Darwin.close(fd) }
  func stop() {
    lock.withLock { stopped = true; _ = Darwin.shutdown(fd, SHUT_RDWR) }
  }

  private static func endpoint(
    _ ip: IPAddressInfo?, port: UInt16, _ operation: (UnsafePointer<sockaddr>, socklen_t) -> Int32
  ) -> Int32 {
    if let ip, ip.isIPv6 {
      var addr = sockaddr_in6()
      addr.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size); addr.sin6_family = sa_family_t(AF_INET6)
      addr.sin6_port = port.bigEndian
      guard inet_pton(AF_INET6, ip.canonicalString, &addr.sin6_addr) == 1 else { return -1 }
      return withUnsafePointer(to: &addr) { ptr in
        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { operation($0, socklen_t(MemoryLayout<sockaddr_in6>.size)) }
      }
    }
    var addr = sockaddr_in()
    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size); addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = port.bigEndian
    if let ip { addr.sin_addr.s_addr = inet_addr(ip.canonicalString) }
    return withUnsafePointer(to: &addr) { ptr in
      ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { operation($0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
    }
  }

  func localPort() -> UInt16? {
    var addr = sockaddr_storage(), size = socklen_t(MemoryLayout<sockaddr_storage>.size)
    let rc = withUnsafeMutablePointer(to: &addr) { ptr in
      ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &size) }
    }
    guard rc == 0 else { return nil }
    return withUnsafeBytes(of: addr) { UInt16($0[2]) << 8 | UInt16($0[3]) }
  }

  private func connect(_ ip: IPAddressInfo, _ port: UInt16) -> Bool {
    guard let bound = localPort() else { return false }
    func dial() -> Bool { Self.endpoint(ip, port: port) { Darwin.connect(fd, $0, $1) } == 0 }
    if dial() { return localPort() == bound }
    var empty = sockaddr()
    empty.sa_len = UInt8(MemoryLayout<sockaddr>.size); empty.sa_family = sa_family_t(AF_UNSPEC)
    _ = Darwin.connect(fd, &empty, socklen_t(MemoryLayout<sockaddr>.size))
    return dial() && localPort() == bound
  }

  private func receive() -> Data? {
    var input = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
    let status = Darwin.poll(&input, 1, 300)
    if status == 0 { return Data() }
    guard status > 0 else { return nil }
    var data = [UInt8](repeating: 0, count: 1201)
    let count = data.withUnsafeMutableBytes { Darwin.recv(fd, $0.baseAddress, $0.count, 0) }
    guard count >= 0 else { return nil }
    return count <= 1200 ? Data(data.prefix(count)) : Data()
  }

  func observe() -> UdpMappedAddress? {
    guard !lock.withLock({ stopped }) else { return nil }
    var hints = addrinfo(), addresses: UnsafeMutablePointer<addrinfo>?
    hints.ai_family = AF_INET; hints.ai_socktype = SOCK_DGRAM
    guard getaddrinfo("stun.cloudflare.com", nil, &hints, &addresses) == 0, let addresses else { return nil }
    defer { freeaddrinfo(addresses) }
    guard let raw = addresses.pointee.ai_addr else { return nil }
    var address = sockaddr_in()
    memcpy(&address, raw, MemoryLayout<sockaddr_in>.size)
    guard let ip = IPAddressInfo(bytes: withUnsafeBytes(of: address.sin_addr) { Array($0) }),
          AutoDirectIP.isPublic(ip), connect(ip, 3478) else { return nil }
    let tx = STUNWire.makeTransactionID()
    guard let request = try? STUNWire.encodeBindingRequest(transactionID: tx) else { return nil }
    for index in 0..<5 {
      if lock.withLock({ stopped }) { return nil }
      if index == 0 || index == 2 {
        let n = request.withUnsafeBytes { Darwin.send(fd, $0.baseAddress, $0.count, 0) }
        if n != request.count { return nil }
      }
      guard let data = receive() else { return nil }
      if let mapped = try? STUNWire.discoveryBinding(data, transactionID: tx), mapped.ip.isIPv4 { return mapped }
    }
    return nil
  }

  private func send(_ text: String, prefix: String) -> Bool {
    let bytes = Array(text.utf8)
    guard bytes.count <= 65536 else { return false }
    let count = (bytes.count + 1023) / 1024
    return lock.withLock {
      guard !stopped else { return false }
      serial += 1
      for i in 0..<count {
        var data = Data((prefix + String(serial) + "." + String(i) + "." + String(count) + ".").utf8)
        data.append(contentsOf: bytes[i * 1024..<min(bytes.count, (i + 1) * 1024)])
        if data.withUnsafeBytes({ Darwin.send(fd, $0.baseAddress, $0.count, 0) }) != data.count { return false }
      }
      return true
    }
  }

  private func confirmed() { lock.withLock { last = now } }

  func run(_ target: IPAddressInfo, port: UInt16, slot: String, feed: BondEdge.Feed) -> Bool {
    guard connect(target, port), !lock.withLock({ stopped }) else { return false }
    let prefix = "D1." + slot + "."
    let lane = BondLane(kind: .udp, send: { [weak self] in self?.send($0, prefix: prefix) == true },
                        datagramLimit: 65536, confirmed: { [weak self] in self?.confirmed() },
                        retire: { [weak self] in self?.stop() })
    var pieces = DirectPieces()
    let started = now
    feed.yield(.up(lane))
    defer { feed.yield(.down(lane.id)) }
    while !lock.withLock({ stopped }) {
      let stamp = lock.withLock { last }
      if stamp == 0 ? now - started > 2700 : now - stamp > 24000 { break }
      guard let data = receive() else { break }
      if data.isEmpty { continue }
      guard let frame = String(data: data, encoding: .ascii), frame.hasPrefix(prefix),
            let packet = pieces.accept(String(frame.dropFirst(prefix.count)), now: now) else { continue }
      feed.yield(.receive(lane.id, packet))
    }
    return lock.withLock { last != 0 }
  }
}
