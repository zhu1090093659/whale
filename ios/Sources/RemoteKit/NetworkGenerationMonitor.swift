import CryptoKit
import Foundation
import Network
#if canImport(Darwin)
import Darwin
#endif

public struct SubnetPrefix: Sendable, Equatable, Hashable {
  public let networkBytes: [UInt8]
  public let prefixLength: Int

  public init?(addressBytes: [UInt8], prefixLength: Int) {
    guard addressBytes.count == 4 || addressBytes.count == 16,
          (0...addressBytes.count * 8).contains(prefixLength) else { return nil }
    self.prefixLength = prefixLength
    var masked = addressBytes
    for i in masked.indices {
      let bitsFromHere = i * 8
      if bitsFromHere + 8 <= prefixLength { continue }
      if bitsFromHere >= prefixLength { masked[i] = 0 } else {
        let keep = prefixLength - bitsFromHere
        masked[i] &= UInt8((0xFF << (8 - keep)) & 0xFF)
      }
    }
    self.networkBytes = masked
  }

  public init?(cidr: String) {
    let parts = cidr.split(separator: "/", omittingEmptySubsequences: false)
    guard parts.count == 2, let len = Int(parts[1]),
          let ip = IPAddressInfo.parseAddress(host: String(parts[0])) else { return nil }
    self.init(addressBytes: ip.bytes, prefixLength: len)
  }

  public var isIPv6: Bool { networkBytes.count == 16 }
  public var cidrString: String { "\(IPAddressInfo(bytes: networkBytes)?.canonicalString ?? "")/\(prefixLength)" }

  public func contains(host: String) -> Bool {
    guard let ip = IPAddressInfo.parseAddress(host: host), ip.bytes.count == networkBytes.count,
          let maskedCandidate = SubnetPrefix(addressBytes: ip.bytes, prefixLength: prefixLength) else { return false }
    return maskedCandidate.networkBytes == networkBytes
  }
}

public struct NetworkEnvironmentFingerprint: Sendable, Equatable, Hashable {
  public let statusSatisfied: Bool
  public let defaultInterfaceName: String?
  public let defaultInterfaceType: String
  public let availableInterfaceTypes: [String]
  public let nonLinkLocalPrefixes: [String]
  public let wifiContextTag: String?

  public init(
    statusSatisfied: Bool,
    defaultInterfaceName: String?,
    defaultInterfaceType: String,
    availableInterfaceTypes: [String],
    nonLinkLocalPrefixes: [String],
    wifiContextTag: String? = nil
  ) {
    self.statusSatisfied = statusSatisfied
    self.defaultInterfaceName = defaultInterfaceName
    self.defaultInterfaceType = defaultInterfaceType
    self.availableInterfaceTypes = Array(Set(availableInterfaceTypes)).sorted()
    self.nonLinkLocalPrefixes = Array(Set(nonLinkLocalPrefixes)).sorted()
    self.wifiContextTag = wifiContextTag
  }

  /// Availability can recover on the same subnet without changing the route cache key.
  func offersNewPath(after previous: Self?) -> Bool {
    guard statusSatisfied, let previous else { return false }
    return !previous.statusSatisfied || networkContextKey != previous.networkContextKey
  }

  public var networkContextKey: String {
    let material = [
      defaultInterfaceType,
      nonLinkLocalPrefixes.joined(separator: ","),
      wifiContextTag ?? "",
    ].joined(separator: "|")
    return Base64URL.encode(Data(SHA256.hash(data: Data(material.utf8))))
  }
}

public struct NetworkPathSnapshot: Sendable, Equatable {
  public let generation: UInt64
  public let fingerprint: NetworkEnvironmentFingerprint
  public let subnets: [SubnetPrefix]
  public let usesWiFi: Bool
  public let usesCellular: Bool
  public let usesWiredEthernet: Bool
  public let isExpensive: Bool
  public let isConstrained: Bool

  public init(
    generation: UInt64,
    fingerprint: NetworkEnvironmentFingerprint,
    subnets: [SubnetPrefix],
    usesWiFi: Bool,
    usesCellular: Bool,
    usesWiredEthernet: Bool,
    isExpensive: Bool = false,
    isConstrained: Bool = false
  ) {
    self.generation = generation
    self.fingerprint = fingerprint
    self.subnets = subnets
    self.usesWiFi = usesWiFi
    self.usesCellular = usesCellular
    self.usesWiredEthernet = usesWiredEthernet
    self.isExpensive = isExpensive
    self.isConstrained = isConstrained
  }

  public var networkGeneration: UInt64 { generation }
  public var networkContextKey: String { fingerprint.networkContextKey }
  public var hasLANInterface: Bool { usesWiFi || usesWiredEthernet }

  public func supportsLANContext(host: String, allowLoopback: Bool = false) -> Bool {
    guard let ip = IPAddressInfo.parseAddress(host: host) else { return false }
    if ip.isLoopback { return allowLoopback }
    guard fingerprint.statusSatisfied, hasLANInterface else { return false }
    return subnets.contains(where: { $0.contains(host: host) })
  }
}

public struct NetworkGenerationDebouncer: Sendable, Equatable {
  public let debounceMs: Int64
  public private(set) var networkGeneration: UInt64 = 1
  public private(set) var currentFingerprint: NetworkEnvironmentFingerprint?
  private var pending: NetworkEnvironmentFingerprint?
  private var pendingDeadlineMs: Int64?

  public init(debounceMs: Int64 = 300) { self.debounceMs = max(0, debounceMs) }

  public var hasPendingChange: Bool { pending != nil }
  public var nextDeadlineMs: Int64? { pending != nil ? pendingDeadlineMs : nil }

  @discardableResult
  public mutating func ingest(_ fingerprint: NetworkEnvironmentFingerprint, nowMs: Int64) -> UInt64? {
    guard let applied = currentFingerprint else {
      currentFingerprint = fingerprint
      pending = nil
      pendingDeadlineMs = nil
      return networkGeneration
    }
    if fingerprint == applied {
      pending = nil
      pendingDeadlineMs = nil
      return nil
    }
    if pending != fingerprint {
      pending = fingerprint
      if pendingDeadlineMs == nil { pendingDeadlineMs = nowMs + debounceMs }
    }
    return flush(nowMs: nowMs)
  }

  @discardableResult
  public mutating func flush(nowMs: Int64) -> UInt64? {
    guard let pending, let deadline = pendingDeadlineMs, nowMs >= deadline else { return nil }
    self.pending = nil
    pendingDeadlineMs = nil
    guard pending != currentFingerprint else { return nil }
    currentFingerprint = pending
    networkGeneration &+= 1
    return networkGeneration
  }
}

public final class NetworkGenerationMonitor: @unchecked Sendable {
  public typealias SnapshotHandler = @Sendable (NetworkPathSnapshot) -> Void

  private let monitor: NWPathMonitor
  private let queue: DispatchQueue
  private let lock = NSLock()
  private var debouncer = NetworkGenerationDebouncer(debounceMs: 300)
  private var workItem: DispatchWorkItem?
  private var running = false
  private var cachedSnapshot: NetworkPathSnapshot?
  private var latestSubnets: [SubnetPrefix] = []
  private var latestFlags: (wifi: Bool, cellular: Bool, wired: Bool, expensive: Bool, constrained: Bool)?
  private let onChange: SnapshotHandler

  public init(
    debounceMs: Int64 = 300,
    queue: DispatchQueue = DispatchQueue(label: "dev.whale.network-generation-monitor"),
    onChange: @escaping SnapshotHandler
  ) {
    self.monitor = NWPathMonitor()
    self.debouncer = NetworkGenerationDebouncer(debounceMs: debounceMs)
    self.queue = queue
    self.onChange = onChange
  }

  deinit { monitor.cancel() }

  public var currentSnapshot: NetworkPathSnapshot? { lock.withLock { cachedSnapshot } }
  public var currentGeneration: UInt64 { lock.withLock { debouncer.networkGeneration } }

  public func start() {
    let shouldStart = lock.withLock { () -> Bool in
      if running { return false }
      running = true
      return true
    }
    guard shouldStart else { return }
    monitor.pathUpdateHandler = { [weak self] path in
      guard let self else { return }
      self.queue.async { self.handlePath(path) }
    }
    monitor.start(queue: queue)
  }

  public func stop() {
    lock.withLock {
      running = false
      workItem?.cancel()
      workItem = nil
    }
    monitor.cancel()
  }

  public func ingest(fingerprint: NetworkEnvironmentFingerprint, subnets: [SubnetPrefix], atMonotonicMs: Int64) -> NetworkPathSnapshot? {
    lock.withLock {
      guard let gen = debouncer.ingest(fingerprint, nowMs: atMonotonicMs) else { return nil }
      let snap = makeSnapshot(generation: gen, fingerprint: fingerprint, subnets: subnets)
      cachedSnapshot = snap
      return snap
    }
  }

  private func handlePath(_ path: NWPath) {
    guard lock.withLock({ running }) else { return }
    let observation = Self.observe(path)
    let nowMs = Int64(clamping: DispatchTime.now().uptimeNanoseconds / 1_000_000)
    var toEmit: NetworkPathSnapshot?
    lock.withLock {
      latestSubnets = observation.subnets
      latestFlags = (observation.usesWiFi, observation.usesCellular, observation.usesWiredEthernet, observation.isExpensive, observation.isConstrained)
      if let gen = debouncer.ingest(observation.fingerprint, nowMs: nowMs) {
        let snap = makeSnapshot(generation: gen, fingerprint: observation.fingerprint, subnets: observation.subnets, usesWiFi: observation.usesWiFi, usesCellular: observation.usesCellular, usesWiredEthernet: observation.usesWiredEthernet, isExpensive: observation.isExpensive, isConstrained: observation.isConstrained)
        cachedSnapshot = snap
        toEmit = snap
      }
      workItem?.cancel()
      workItem = nil
      if let deadline = debouncer.nextDeadlineMs {
        let delayMs = max(1, deadline - nowMs)
        let item = DispatchWorkItem { [weak self] in
          guard let self else { return }
          self.flushPending()
        }
        workItem = item
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(min(delayMs, 60_000))), execute: item)
      }
    }
    if let toEmit { onChange(toEmit) }
  }

  private func flushPending() {
    var toEmit: NetworkPathSnapshot?
    lock.withLock {
      guard running else { return }
      let nowMs = Int64(clamping: DispatchTime.now().uptimeNanoseconds / 1_000_000)
      if let gen = debouncer.flush(nowMs: nowMs), let current = debouncer.currentFingerprint {
        let flags = latestFlags
        let snap = NetworkPathSnapshot(
          generation: gen,
          fingerprint: current,
          subnets: latestSubnets,
          usesWiFi: flags?.wifi ?? current.availableInterfaceTypes.contains("wifi"),
          usesCellular: flags?.cellular ?? current.availableInterfaceTypes.contains("cellular"),
          usesWiredEthernet: flags?.wired ?? current.availableInterfaceTypes.contains("wiredEthernet"),
          isExpensive: flags?.expensive ?? false,
          isConstrained: flags?.constrained ?? false
        )
        cachedSnapshot = snap
        toEmit = snap
      }
      if debouncer.hasPendingChange {
        let deadline = debouncer.nextDeadlineMs ?? (nowMs + 50)
        let delayMs = max(1, deadline - nowMs)
        let item = DispatchWorkItem { [weak self] in self?.flushPending() }
        workItem = item
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(min(delayMs, 60_000))), execute: item)
      }
    }
    if let toEmit { onChange(toEmit) }
  }

  private func makeSnapshot(
    generation: UInt64,
    fingerprint: NetworkEnvironmentFingerprint,
    subnets: [SubnetPrefix],
    usesWiFi: Bool? = nil,
    usesCellular: Bool? = nil,
    usesWiredEthernet: Bool? = nil,
    isExpensive: Bool = false,
    isConstrained: Bool = false
  ) -> NetworkPathSnapshot {
    NetworkPathSnapshot(
      generation: generation,
      fingerprint: fingerprint,
      subnets: subnets,
      usesWiFi: usesWiFi ?? fingerprint.availableInterfaceTypes.contains("wifi"),
      usesCellular: usesCellular ?? fingerprint.availableInterfaceTypes.contains("cellular"),
      usesWiredEthernet: usesWiredEthernet ?? fingerprint.availableInterfaceTypes.contains("wiredEthernet"),
      isExpensive: isExpensive,
      isConstrained: isConstrained
    )
  }

  private struct PathObservation {
    let fingerprint: NetworkEnvironmentFingerprint
    let subnets: [SubnetPrefix]
    let usesWiFi: Bool
    let usesCellular: Bool
    let usesWiredEthernet: Bool
    let isExpensive: Bool
    let isConstrained: Bool
  }

  private static func interfaceTypeName(_ type: NWInterface.InterfaceType) -> String {
    switch type {
    case .wifi: return "wifi"
    case .cellular: return "cellular"
    case .wiredEthernet: return "wiredEthernet"
    case .loopback: return "loopback"
    default: return "other"
    }
  }

  private static func observe(_ path: NWPath) -> PathObservation {
    let interfaces = path.availableInterfaces
    let types = interfaces.map { interfaceTypeName($0.type) }
    let activeInterface = interfaces.first(where: { path.usesInterfaceType($0.type) }) ?? interfaces.first
    let defaultName = activeInterface?.name
    let defaultType = activeInterface.map { interfaceTypeName($0.type) } ?? "none"
    let collected = collectInterfacePrefixes()
    let usesWiFi = path.usesInterfaceType(.wifi)
    let usesCellular = path.usesInterfaceType(.cellular)
    let usesWired = path.usesInterfaceType(.wiredEthernet)
    let fingerprint = NetworkEnvironmentFingerprint(
      statusSatisfied: path.status == .satisfied,
      defaultInterfaceName: defaultName,
      defaultInterfaceType: defaultType,
      availableInterfaceTypes: types,
      nonLinkLocalPrefixes: collected.nonLinkLocalPrefixes
    )
    return PathObservation(
      fingerprint: fingerprint,
      subnets: collected.subnets,
      usesWiFi: usesWiFi,
      usesCellular: usesCellular,
      usesWiredEthernet: usesWired,
      isExpensive: path.isExpensive,
      isConstrained: path.isConstrained
    )
  }

  private static func collectInterfacePrefixes() -> (subnets: [SubnetPrefix], nonLinkLocalPrefixes: [String]) {
    var subnets: [SubnetPrefix] = []
    var nonLinkLocal: Set<String> = []
#if canImport(Darwin)
    var list: UnsafeMutablePointer<ifaddrs>? = nil
    guard getifaddrs(&list) == 0, let head = list else { return ([], []) }
    defer { freeifaddrs(head) }
    var cursor: UnsafeMutablePointer<ifaddrs>? = head
    while let current = cursor {
      let entry = current.pointee
      cursor = entry.ifa_next
      guard let addr = entry.ifa_addr, let mask = entry.ifa_netmask else { continue }
      guard (Int32(entry.ifa_flags) & Int32(IFF_UP)) != 0 else { continue }
      let family = Int32(addr.pointee.sa_family)
      if family == AF_INET {
        var sin = sockaddr_in()
        memcpy(&sin, addr, MemoryLayout<sockaddr_in>.size)
        var mSin = sockaddr_in()
        memcpy(&mSin, mask, MemoryLayout<sockaddr_in>.size)
        var ipBytes = [UInt8](repeating: 0, count: 4)
        var maskBytes = [UInt8](repeating: 0, count: 4)
        ipBytes = withUnsafeBytes(of: sin.sin_addr) { Array($0) }
        maskBytes = withUnsafeBytes(of: mSin.sin_addr) { Array($0) }
        guard let ip = IPAddressInfo(bytes: ipBytes),
              let prefix = SubnetPrefix(addressBytes: ipBytes, prefixLength: maskBytes.reduce(0) { $0 + $1.nonzeroBitCount }) else { continue }
        subnets.append(prefix)
        if !ip.isLoopback && !ip.isLinkLocal { nonLinkLocal.insert(prefix.cidrString) }
      } else if family == AF_INET6 {
        var sin6 = sockaddr_in6()
        memcpy(&sin6, addr, MemoryLayout<sockaddr_in6>.size)
        var mSin6 = sockaddr_in6()
        memcpy(&mSin6, mask, MemoryLayout<sockaddr_in6>.size)
        var ipBytes = [UInt8](repeating: 0, count: 16)
        var maskBytes = [UInt8](repeating: 0, count: 16)
        ipBytes = withUnsafeBytes(of: sin6.sin6_addr) { Array($0) }
        maskBytes = withUnsafeBytes(of: mSin6.sin6_addr) { Array($0) }
        guard let ip = IPAddressInfo(bytes: ipBytes),
              let prefix = SubnetPrefix(addressBytes: ipBytes, prefixLength: maskBytes.reduce(0) { $0 + $1.nonzeroBitCount }) else { continue }
        subnets.append(prefix)
        if !ip.isLoopback && !ip.isLinkLocal { nonLinkLocal.insert(prefix.cidrString) }
      }
    }
#endif
    return (subnets, Array(nonLinkLocal).sorted())
  }
}
