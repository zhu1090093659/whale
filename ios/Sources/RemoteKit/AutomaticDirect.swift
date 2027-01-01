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

enum AutoDirectConfig {
  static let socketBufferBytes: Int32 = 262_144
  static let defaultStunServers: [(host: String, port: UInt16)] = [
    ("stun.cloudflare.com", 3478),
    ("stun.l.google.com", 19302),
    ("stun1.l.google.com", 19302),
    ("stun.miwifi.com", 3478),
    ("stun.chat.bilibili.com", 3478),
    ("stun.hitv.com", 3478),
    ("stun.douyucdn.cn", 18000),
    ("stun.nextcloud.com", 443),
    ("stun.voip.blackberry.com", 3478),
    ("stun.hot-chilli.net", 3478),
    ("stun.voipbuster.com", 3478),
    ("stun.sipnet.net", 3478),
  ]
  static let backoffSeconds: [Int] = [3, 6, 12, 24, 45, 60]
  static let wanSymmetricBackoffSeconds: [Int64] = [60, 180, 300]

  static func chooseMappedEndpoint(_ samples: [UdpMappedAddress]) -> UdpMappedAddress? {
    let classified = classifyNatMapping(samples)
    return classified.endpoint ?? samples.last
  }
}

private struct StunObservationResult: Sendable {
  let mapped: UdpMappedAddress?
  let behavior: NatMappingBehavior
  let failureCode: DirectStatusCode?
}

private struct AutoAttemptResult: Sendable {
  let established: Bool
  let failureCode: DirectStatusCode?
  let natBehavior: NatMappingBehavior
  init(established: Bool, failureCode: DirectStatusCode? = nil, natBehavior: NatMappingBehavior = .unknown) {
    self.established = established
    self.failureCode = failureCode
    self.natBehavior = natBehavior
  }
}

private actor WanSuppressionState {
  private var network: UInt64 = .max
  private var suppressUntilMs: Int64 = 0
  private var symmetricStrikes = 0
  private var failureStreak = 0
  private(set) var lastBehavior: NatMappingBehavior = .unknown

  private var nowMs: Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }

  func resetIfNeeded(network current: UInt64, cache: StunDnsCache) {
    if network != current {
      network = current
      suppressUntilMs = 0
      symmetricStrikes = 0
      failureStreak = 0
      lastBehavior = .unknown
      cache.clear()
    }
  }

  func isSuppressed() -> Bool { nowMs < suppressUntilMs }

  func recordOutcome(_ result: AutoAttemptResult) {
    if result.natBehavior != .unknown { lastBehavior = result.natBehavior }
    if result.established {
      failureStreak = 0
      symmetricStrikes = 0
      suppressUntilMs = 0
      return
    }
    if result.natBehavior == .randomSymmetric {
      suppress()
    } else if result.failureCode == .probeTimeout || result.failureCode == .udpSendFailed {
      failureStreak += 1
      if failureStreak >= 3 {
        failureStreak = 0
        suppress()
      }
    }
  }

  private func suppress() {
    let backoff = AutoDirectConfig.wanSymmetricBackoffSeconds[min(symmetricStrikes, AutoDirectConfig.wanSymmetricBackoffSeconds.count - 1)]
    suppressUntilMs = nowMs + backoff * 1000
    symmetricStrikes = min(AutoDirectConfig.wanSymmetricBackoffSeconds.count - 1, symmetricStrikes + 1)
  }
}

struct AutomaticDirect: Sendable {
  typealias Exchange = @Sendable (JSONValue) async throws -> JSONValue
  let mode: String
  let subnets: [SubnetPrefix]
  var relayStunHost: String? = nil
  var customStunServers: [StunEndpoint] = []
  var networkGeneration: UInt64 = 0
  var lowPowerMode: @Sendable () -> Bool = { false }
  var onDiagnostic: (@Sendable (DirectDiagnostic) -> Void)? = nil
  let allowed: @Sendable () async -> Bool
  let exchange: Exchange

  func start(_ feed: BondEdge.Feed) -> Task<Void, Never> {
    let dnsCache = StunDnsCache()
    let wanState = WanSuppressionState()
    return Task {
      var attemptIndex = 0
      while !Task.isCancelled {
        let started = ContinuousClock.now
        guard !Task.isCancelled, await allowed(), !Task.isCancelled else { return }
        await wanState.resetIfNeeded(network: networkGeneration, cache: dnsCache)
        let lastBehavior = await wanState.lastBehavior
        if lowPowerMode() {
          onDiagnostic?(DirectDiagnostic(code: .lowPowerPaused, natBehavior: lastBehavior))
          do { try await Task.sleep(for: .seconds(1)) } catch { return }
          continue
        }
        onDiagnostic?(DirectDiagnostic(code: .probing, natBehavior: lastBehavior))
        let outcome: AutoAttemptResult
        if mode == "lan" {
          outcome = await runSingle("lan", feed: feed, dnsCache: dnsCache)
        } else {
          outcome = await runParallel(feed: feed, dnsCache: dnsCache, wanState: wanState)
        }
        if !outcome.established, let code = outcome.failureCode {
          var behavior = outcome.natBehavior
          if behavior == .unknown { behavior = await wanState.lastBehavior }
          onDiagnostic?(DirectDiagnostic(code: code, natBehavior: behavior))
        }
        let backoff = AutoDirectConfig.backoffSeconds[min(attemptIndex, AutoDirectConfig.backoffSeconds.count - 1)]
        let wait: Duration = outcome.established ? max(.zero, .seconds(5) - (ContinuousClock.now - started)) : .seconds(backoff)
        do { try await Task.sleep(for: wait) } catch { return }
        attemptIndex = outcome.established ? 0 : min(AutoDirectConfig.backoffSeconds.count - 1, attemptIndex + 1)
      }
    }
  }

  private func runSingle(_ kind: String, feed: BondEdge.Feed, dnsCache: StunDnsCache) async -> AutoAttemptResult {
    if kind == "lan" && subnets.isEmpty { return AutoAttemptResult(established: false, failureCode: .noLanCandidate) }
    let v6 = kind == "v6" ? AutoDirectIP.localIPv6() : nil
    if kind == "v6" && v6 == nil { return AutoAttemptResult(established: false, failureCode: .noPublicIpv6) }
    guard let socket = AutoSocket(v6: v6) else { return AutoAttemptResult(established: false, failureCode: .udpSendFailed) }
    return await withTaskCancellationHandler {
      await attempt(kind, socket, v6: v6, feed: feed, dnsCache: dnsCache)
    } onCancel: { socket.stop() }
  }

  private func runParallel(feed: BondEdge.Feed, dnsCache: StunDnsCache, wanState: WanSuppressionState) async -> AutoAttemptResult {
    let hasLan = !subnets.isEmpty
    let localV6 = AutoDirectIP.localIPv6()
    let lanGate = AsyncFlag()
    let wanSuppressed = await wanState.isSuppressed()
    let initialBehavior = await wanState.lastBehavior
    return await withTaskGroup(of: (String, AutoAttemptResult).self) { group in
      if hasLan {
        group.addTask {
          guard let socket = AutoSocket(v6: nil) else {
            return ("lan", AutoAttemptResult(established: false, failureCode: .udpSendFailed))
          }
          let result = await withTaskCancellationHandler {
            await attempt("lan", socket, v6: nil, feed: feed, dnsCache: dnsCache, onConfirmed: { await lanGate.signal() })
          } onCancel: { socket.stop() }
          return ("lan", result)
        }
      }
      if let localV6 {
        group.addTask {
          if hasLan, await lanGate.wait(milliseconds: 150) { return ("v6", AutoAttemptResult(established: false)) }
          do { try await Task.sleep(for: .milliseconds(30)) } catch { return ("v6", AutoAttemptResult(established: false)) }
          if await lanGate.isSet { return ("v6", AutoAttemptResult(established: false)) }
          guard let socket = AutoSocket(v6: localV6) else {
            return ("v6", AutoAttemptResult(established: false, failureCode: .udpSendFailed))
          }
          let result = await withTaskCancellationHandler {
            await attempt("v6", socket, v6: localV6, feed: feed, dnsCache: dnsCache)
          } onCancel: { socket.stop() }
          return ("v6", result)
        }
      }
      if !wanSuppressed {
        group.addTask {
          guard let socket = AutoSocket(v6: nil) else {
            return ("wan", AutoAttemptResult(established: false, failureCode: .udpSendFailed))
          }
          let result = await withTaskCancellationHandler {
            await attempt("wan", socket, v6: nil, feed: feed, dnsCache: dnsCache, lanGate: hasLan ? lanGate : nil)
          } onCancel: { socket.stop() }
          await wanState.recordOutcome(result)
          return ("wan", result)
        }
      }
      var established = false
      var lanResult: AutoAttemptResult?
      var v6Result: AutoAttemptResult?
      var wanResult: AutoAttemptResult? = wanSuppressed
        ? AutoAttemptResult(established: false, failureCode: .symmetricNatBackoff, natBehavior: initialBehavior)
        : nil
      for await (kind, result) in group {
        switch kind {
        case "lan": lanResult = result
        case "v6": v6Result = result
        default: wanResult = result
        }
        if result.established {
          established = true
          if kind == "lan" { group.cancelAll() }
        }
      }
      if established {
        return AutoAttemptResult(established: true, natBehavior: await wanState.lastBehavior)
      }
      let bestCode = wanResult?.failureCode
        ?? lanResult?.failureCode
        ?? v6Result?.failureCode
        ?? (!hasLan ? .noLanCandidate : (localV6 == nil ? .noPublicIpv6 : .probeTimeout))
      let fallbackBehavior = await wanState.lastBehavior
      return AutoAttemptResult(established: false, failureCode: bestCode, natBehavior: wanResult?.natBehavior ?? fallbackBehavior)
    }
  }

  private func attempt(
    _ kind: String, _ socket: AutoSocket, v6: IPAddressInfo?, feed: BondEdge.Feed, dnsCache: StunDnsCache,
    lanGate: AsyncFlag? = nil, onConfirmed: (@Sendable () async -> Void)? = nil
  ) async -> AutoAttemptResult {
    var query: [String: JSONValue] = ["kind": .string(kind)]
    var natBehavior: NatMappingBehavior = .unknown
    if kind != "lan" {
      let mapped: UdpMappedAddress?
      if let v6 { mapped = socket.localPort().map { UdpMappedAddress(ip: v6, port: $0) } }
      else {
        let stunHost = relayStunHost
        let custom = customStunServers
        let gen = networkGeneration
        let obs = await withCheckedContinuation { continuation in
          DispatchQueue.global(qos: .utility).async {
            continuation.resume(returning: socket.observe(relayStunHost: stunHost, customStunServers: custom, networkGeneration: gen, dnsCache: dnsCache))
          }
        }
        natBehavior = obs.behavior
        guard let found = obs.mapped else {
          return AutoAttemptResult(established: false, failureCode: obs.failureCode, natBehavior: obs.behavior)
        }
        mapped = found
      }
      guard let mapped, mapped.port >= 1024, AutoDirectIP.isPublic(mapped.ip) else {
        return AutoAttemptResult(established: false, failureCode: .stunUnroutable, natBehavior: natBehavior)
      }
      query["ip"] = .string(mapped.ip.canonicalString); query["port"] = .int(Int(mapped.port))
    }
    if let lanGate, await lanGate.wait(milliseconds: 150) {
      return AutoAttemptResult(established: false, natBehavior: natBehavior)
    }
    guard !Task.isCancelled else { return AutoAttemptResult(established: false, natBehavior: natBehavior) }
    let offer: JSONValue
    do {
      offer = try await exchange(.object(query))
    } catch {
      return AutoAttemptResult(established: false, failureCode: .exchangeFailed, natBehavior: natBehavior)
    }
    guard !Task.isCancelled,
          let slot = offer.string("slot"), slot.utf8.count == 22, Base64URL.decode(slot)?.count == 16,
          let number = offer.int("port"), let port = UInt16(exactly: number), port >= 1024 else {
      return AutoAttemptResult(established: false, failureCode: .exchangeFailed, natBehavior: natBehavior)
    }
    let target: IPAddressInfo?
    if kind == "lan" {
      target = offer.array("addresses").prefix(8).compactMap { $0.stringValue.flatMap(IPAddressInfo.parseIPv4Strict) }
        .first { AutoDirectIP.onLink($0, subnets) }
    } else {
      guard let host = offer.string("ip"), host.utf8.count <= 45,
            let ip = kind == "v6" ? IPAddressInfo.parseIPv6Bytes(host) : IPAddressInfo.parseIPv4Strict(host),
            AutoDirectIP.isPublic(ip) else {
        return AutoAttemptResult(established: false, failureCode: .stunUnroutable, natBehavior: natBehavior)
      }
      target = ip
    }
    guard let target else {
      return AutoAttemptResult(established: false, failureCode: kind == "lan" ? .noLanCandidate : .stunUnroutable, natBehavior: natBehavior)
    }
    let diagCallback = onDiagnostic
    let finalBehavior = natBehavior
    return await withCheckedContinuation { continuation in
      DispatchQueue.global(qos: .utility).async {
        let result = socket.run(target, port: port, slot: slot, isLAN: kind == "lan", feed: feed, onConfirmed: onConfirmed)
        if result.expired {
          diagCallback?(DirectDiagnostic(code: .mappingExpired, natBehavior: finalBehavior))
        }
        continuation.resume(returning: AutoAttemptResult(
          established: result.established,
          failureCode: result.established ? nil : result.failureCode,
          natBehavior: finalBehavior
        ))
      }
    }
  }
}

private actor AsyncFlag {
  private var signaled = false
  private var waiters: [CheckedContinuation<Bool, Never>] = []
  var isSet: Bool { signaled }
  func signal() {
    guard !signaled else { return }
    signaled = true
    let pending = waiters; waiters.removeAll()
    pending.forEach { $0.resume(returning: true) }
  }
  func wait(milliseconds: Int64) async -> Bool {
    if signaled { return true }
    return await withTaskGroup(of: Bool.self) { group in
      group.addTask {
        await withCheckedContinuation { continuation in
          Task { await self.register(continuation) }
        }
      }
      group.addTask {
        do { try await Task.sleep(for: .milliseconds(milliseconds)) } catch { return false }
        return false
      }
      let result = await group.next() ?? false
      group.cancelAll()
      return result
    }
  }
  private func register(_ continuation: CheckedContinuation<Bool, Never>) {
    if signaled { continuation.resume(returning: true) } else { waiters.append(continuation) }
  }
}

// A worker owns one unconnected socket from Binding to delivery. The receive queue never blocks BridgeClient.
private final class AutoSocket: @unchecked Sendable {
  private let fd: Int32
  private let lock = NSLock()
  private var stopped = false
  private var serial = 0
  private var last: Int64 = 0
  private var sendAttempted = false
  private var sendSucceeded = false
  private var now: Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }
  private let sendQueue: AsyncStream<@Sendable () -> Void>.Continuation
  private let sendTask: Task<Void, Never>

  init?(v6: IPAddressInfo?) {
    let descriptor = Darwin.socket(v6 == nil ? AF_INET : AF_INET6, SOCK_DGRAM, 0)
    guard descriptor >= 0 else { return nil }
    var bufferBytes = AutoDirectConfig.socketBufferBytes
    let optSize = socklen_t(MemoryLayout<Int32>.size)
    _ = setsockopt(descriptor, SOL_SOCKET, SO_RCVBUF, &bufferBytes, optSize)
    _ = setsockopt(descriptor, SOL_SOCKET, SO_SNDBUF, &bufferBytes, optSize)
    guard Self.endpoint(v6, port: 0, { Darwin.bind(descriptor, $0, $1) }) == 0,
          fcntl(descriptor, F_SETFL, O_NONBLOCK) == 0 else { Darwin.close(descriptor); return nil }
    fd = descriptor
    let (stream, continuation) = AsyncStream.makeStream(of: (@Sendable () -> Void).self, bufferingPolicy: .bufferingOldest(256))
    sendQueue = continuation
    sendTask = Task.detached(priority: .utility) {
      for await work in stream { work() }
    }
  }

  deinit { sendQueue.finish(); sendTask.cancel(); Darwin.close(fd) }
  func stop() {
    lock.withLock { stopped = true; sendQueue.finish(); _ = Darwin.shutdown(fd, SHUT_RDWR) }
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

  private func sendTo(_ data: Data, ip: IPAddressInfo, port: UInt16) -> Bool {
    data.withUnsafeBytes { raw in
      Self.endpoint(ip, port: port) { addr, len in
        Int32(Darwin.sendto(fd, raw.baseAddress, raw.count, 0, addr, len))
      } == Int32(raw.count)
    }
  }

  private func receiveFrom(timeoutMs: Int32 = 150) -> (Data, IPAddressInfo, UInt16)? {
    var input = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
    let status = Darwin.poll(&input, 1, timeoutMs)
    if status == 0 { return (Data(), IPAddressInfo(bytes: [0, 0, 0, 0])!, 0) }
    guard status > 0 else { return nil }
    var storage = sockaddr_storage()
    var addrLen = socklen_t(MemoryLayout<sockaddr_storage>.size)
    var buffer = [UInt8](repeating: 0, count: 1201)
    let count = buffer.withUnsafeMutableBytes { raw in
      withUnsafeMutablePointer(to: &storage) { ptr in
        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
          Darwin.recvfrom(fd, raw.baseAddress, raw.count, 0, $0, &addrLen)
        }
      }
    }
    guard count >= 0 else { return nil }
    guard count <= 1200 else { return (Data(), IPAddressInfo(bytes: [0, 0, 0, 0])!, 0) }
    let family = Int32(storage.ss_family)
    if family == AF_INET {
      var addr = sockaddr_in()
      memcpy(&addr, &storage, MemoryLayout<sockaddr_in>.size)
      guard let ip = IPAddressInfo(bytes: withUnsafeBytes(of: addr.sin_addr) { Array($0) }) else {
        return (Data(), IPAddressInfo(bytes: [0, 0, 0, 0])!, 0)
      }
      return (Data(buffer.prefix(count)), ip, UInt16(bigEndian: addr.sin_port))
    } else if family == AF_INET6 {
      var addr = sockaddr_in6()
      memcpy(&addr, &storage, MemoryLayout<sockaddr_in6>.size)
      guard let ip = IPAddressInfo(bytes: withUnsafeBytes(of: addr.sin6_addr) { Array($0) }) else {
        return (Data(), IPAddressInfo(bytes: [0, 0, 0, 0])!, 0)
      }
      return (Data(buffer.prefix(count)), ip, UInt16(bigEndian: addr.sin6_port))
    }
    return (Data(), IPAddressInfo(bytes: [0, 0, 0, 0])!, 0)
  }

  private static func resolveIPv4(_ host: String) -> IPAddressInfo? {
    var hints = addrinfo(), addresses: UnsafeMutablePointer<addrinfo>?
    hints.ai_family = AF_INET; hints.ai_socktype = SOCK_DGRAM
    guard getaddrinfo(host, nil, &hints, &addresses) == 0, let addresses else { return nil }
    defer { freeaddrinfo(addresses) }
    var cursor: UnsafeMutablePointer<addrinfo>? = addresses
    while let entry = cursor {
      cursor = entry.pointee.ai_next
      guard let raw = entry.pointee.ai_addr else { continue }
      var address = sockaddr_in()
      memcpy(&address, raw, MemoryLayout<sockaddr_in>.size)
      if let ip = IPAddressInfo(bytes: withUnsafeBytes(of: address.sin_addr) { Array($0) }),
         AutoDirectIP.isPublic(ip) {
        return ip
      }
    }
    return nil
  }

  private func resolveStunTargets(
    relayStunHost: String?, customStunServers: [StunEndpoint], networkGeneration: UInt64, dnsCache: StunDnsCache
  ) -> [(ip: IPAddressInfo, port: UInt16)] {
    var rawList: [(host: String, port: UInt16)] = []
    for item in customStunServers { rawList.append((item.host, item.port)) }
    if let relayStunHost, !relayStunHost.isEmpty { rawList.append((relayStunHost, 3478)) }
    rawList.append(contentsOf: AutoDirectConfig.defaultStunServers)
    var uniqueHosts = Set<String>()
    let list = rawList.filter { uniqueHosts.insert("\($0.host.lowercased()):\($0.port)").inserted }
    let group = DispatchGroup()
    final class ResolvedBox: @unchecked Sendable {
      let lock = NSLock()
      var items: [(Int, IPAddressInfo, UInt16)] = []
      func append(_ entry: (Int, IPAddressInfo, UInt16)) { lock.withLock { items.append(entry) } }
      func snapshot() -> [(Int, IPAddressInfo, UInt16)] { lock.withLock { items } }
    }
    let box = ResolvedBox()
    let nowMs = now
    for (index, item) in list.enumerated() {
      if let cached = dnsCache.get(networkGeneration: networkGeneration, host: item.host, nowMs: nowMs) {
        box.append((index, cached, item.port))
        continue
      }
      group.enter()
      let host = item.host
      let port = item.port
      DispatchQueue.global(qos: .utility).async {
        if let ip = Self.resolveIPv4(host) {
          let stamp = Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000)
          dnsCache.put(networkGeneration: networkGeneration, host: host, ip: ip, nowMs: stamp)
          box.append((index, ip, port))
        }
        group.leave()
      }
    }
    _ = group.wait(timeout: .now() + .milliseconds(1200))
    var seen = Set<IPAddressInfo>()
    var targets: [(ip: IPAddressInfo, port: UInt16)] = []
    for (_, ip, port) in box.snapshot().sorted(by: { $0.0 < $1.0 }) {
      if seen.insert(ip).inserted {
        targets.append((ip, port))
        if targets.count >= 12 { break }
      }
    }
    return targets
  }

  func observe(
    relayStunHost: String?, customStunServers: [StunEndpoint], networkGeneration: UInt64, dnsCache: StunDnsCache
  ) -> StunObservationResult {
    guard !lock.withLock({ stopped }) else {
      return StunObservationResult(mapped: nil, behavior: .unknown, failureCode: .stunTimeout)
    }
    let targets = resolveStunTargets(
      relayStunHost: relayStunHost, customStunServers: customStunServers,
      networkGeneration: networkGeneration, dnsCache: dnsCache
    )
    guard !targets.isEmpty else {
      return StunObservationResult(mapped: nil, behavior: .unknown, failureCode: .stunDnsFailed)
    }
    struct Probe { let ip: IPAddressInfo; let port: UInt16; let tx: Data; let packet: Data }
    var probes: [Probe] = []
    for target in targets {
      let tx = STUNWire.makeTransactionID()
      guard let request = try? STUNWire.encodeBindingRequest(transactionID: tx) else { continue }
      probes.append(Probe(ip: target.ip, port: target.port, tx: tx, packet: request))
    }
    guard !probes.isEmpty else {
      return StunObservationResult(mapped: nil, behavior: .unknown, failureCode: .udpSendFailed)
    }
    var sentCount = 0
    for probe in probes {
      if lock.withLock({ stopped }) {
        return StunObservationResult(mapped: nil, behavior: .unknown, failureCode: .stunTimeout)
      }
      if sendTo(probe.packet, ip: probe.ip, port: probe.port) { sentCount += 1 }
    }
    guard sentCount > 0 else {
      return StunObservationResult(mapped: nil, behavior: .unknown, failureCode: .udpSendFailed)
    }
    let started = now
    var firstSampleAt: Int64 = 0
    var resent1 = false
    var resent2 = false
    var sawUnroutable = false
    var answeredIPs = Set<IPAddressInfo>()
    var samples: [UdpMappedAddress] = []
    while !lock.withLock({ stopped }) {
      let clock = now
      if clock - started > 2400 { break }
      if firstSampleAt != 0 && clock - firstSampleAt >= 200 { break }
      if !resent1 && clock - started >= 300 {
        resent1 = true
        for probe in probes where !answeredIPs.contains(probe.ip) {
          _ = sendTo(probe.packet, ip: probe.ip, port: probe.port)
        }
      }
      if !resent2 && clock - started >= 900 {
        resent2 = true
        for probe in probes where !answeredIPs.contains(probe.ip) {
          _ = sendTo(probe.packet, ip: probe.ip, port: probe.port)
        }
      }
      guard let (data, srcIP, srcPort) = receiveFrom(timeoutMs: 150) else { break }
      if data.isEmpty || answeredIPs.contains(srcIP) { continue }
      guard let probe = probes.first(where: { $0.ip == srcIP && $0.port == srcPort }),
            let mapped = try? STUNWire.discoveryBinding(data, transactionID: probe.tx) else { continue }
      guard mapped.ip.isIPv4, mapped.port >= 1024, AutoDirectIP.isPublic(mapped.ip) else {
        sawUnroutable = true
        continue
      }
      answeredIPs.insert(srcIP)
      samples.append(mapped)
      if samples.count >= 2 { break }
      firstSampleAt = now
    }
    guard !samples.isEmpty else {
      return StunObservationResult(
        mapped: nil, behavior: .unknown,
        failureCode: sawUnroutable ? .stunUnroutable : .stunTimeout
      )
    }
    let classified = classifyNatMapping(samples)
    if classified.behavior == .randomSymmetric {
      return StunObservationResult(mapped: nil, behavior: .randomSymmetric, failureCode: .symmetricNatBackoff)
    }
    return StunObservationResult(mapped: classified.endpoint, behavior: classified.behavior, failureCode: nil)
  }

  private func enqueueSend(_ text: String, prefix: String, ip: IPAddressInfo, port: UInt16) -> Bool {
    let bytes = Array(text.utf8)
    guard bytes.count <= 65536 else { return false }
    let count = (bytes.count + 1023) / 1024
    return lock.withLock {
      guard !stopped else { return false }
      serial += 1
      let id = serial
      let result = sendQueue.yield { [weak self] in
        guard let self else { return }
        self.lock.withLock { self.sendAttempted = true }
        var ok = false
        for i in 0..<count {
          if self.lock.withLock({ self.stopped }) { return }
          var data = Data((prefix + String(id) + "." + String(i) + "." + String(count) + ".").utf8)
          data.append(contentsOf: bytes[i * 1024..<min(bytes.count, (i + 1) * 1024)])
          if self.sendTo(data, ip: ip, port: port) { ok = true }
          if count > 4 && (i & 3) == 3 && i + 1 < count {
            usleep(1000)
          }
        }
        if ok { self.lock.withLock { self.sendSucceeded = true } }
      }
      if case .enqueued = result { return true }
      return false
    }
  }

  private func confirmed(_ callback: (@Sendable () async -> Void)?) {
    let notify = lock.withLock { () -> Bool in
      let first = (last == 0)
      last = now
      return first
    }
    if notify, let callback {
      Task { await callback() }
    }
  }

  func run(
    _ target: IPAddressInfo, port: UInt16, slot: String, isLAN: Bool,
    feed: BondEdge.Feed, onConfirmed: (@Sendable () async -> Void)?
  ) -> (established: Bool, expired: Bool, failureCode: DirectStatusCode?) {
    guard !lock.withLock({ stopped }) else { return (false, false, .probeTimeout) }
    let prefix = "D1." + slot + "."
    let lane = BondLane(
      kind: .udp,
      send: { [weak self] in self?.enqueueSend($0, prefix: prefix, ip: target, port: port) == true },
      datagramLimit: 65536, isLAN: isLAN,
      confirmed: { [weak self] in self?.confirmed(onConfirmed) },
      retire: { [weak self] in self?.stop() }
    )
    var pieces = DirectPieces()
    let started = now
    var expired = false
    feed.yield(.up(lane))
    defer { feed.yield(.down(lane.id)) }
    while !lock.withLock({ stopped }) {
      let stamp = lock.withLock { last }
      if stamp == 0 && now - started > 2700 { break }
      if stamp != 0 && now - stamp > 24000 { expired = true; break }
      guard let (data, srcIP, srcPort) = receiveFrom(timeoutMs: 150) else { break }
      if data.isEmpty || srcIP != target || srcPort != port { continue }
      guard let frame = String(data: data, encoding: .ascii), frame.hasPrefix(prefix),
            let packet = pieces.accept(String(frame.dropFirst(prefix.count)), now: now) else { continue }
      feed.yield(.receive(lane.id, packet))
    }
    return lock.withLock {
      if last != 0 { return (true, expired, nil) }
      return (false, false, (sendAttempted && !sendSucceeded) ? .udpSendFailed : .probeTimeout)
    }
  }
}
