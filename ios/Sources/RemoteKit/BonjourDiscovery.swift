import Foundation
import Network

public struct BonjourTXTHint: Sendable, Equatable {
  public let hostIdentityHint: String?
  public let versionHint: String?

  public init(hostIdentityHint: String? = nil, versionHint: String? = nil) {
    self.hostIdentityHint = hostIdentityHint
    self.versionHint = versionHint
  }

  public static func parse(_ values: [String: String]) -> BonjourTXTHint {
    let rawIdentity = values["hostIdentity"]
    let identity: String?
    if let rawIdentity, RendezvousBundleVerifier.isValidHostIdentity(rawIdentity) {
      identity = rawIdentity
    } else {
      identity = nil
    }
    let rawVersion = values["v"] ?? values["version"]
    let version: String?
    if let rawVersion, rawVersion.utf8.count <= 32,
       rawVersion.allSatisfy({ $0.asciiValue.map { $0 >= 0x20 && $0 < 0x7F } ?? false }) {
      version = rawVersion
    } else {
      version = nil
    }
    return BonjourTXTHint(hostIdentityHint: identity, versionHint: version)
  }
}

public struct BonjourDiscoveredCandidate: Sendable, Equatable {
  public let candidate: RouteCandidate
  public let originSource: String
  public let serviceName: String?
  public let txtHint: BonjourTXTHint
  public let pinnedHostIdentity: String?
  public let networkGeneration: UInt64
  public let networkContextKey: String

  public var isVerified: Bool { false }
  public var origin: URL { candidate.origin }
  public var originString: String { candidate.canonicalOriginString }
  public var candidateId: String { candidate.candidateId }

  public var matchesPinnedIdentityHint: Bool? {
    guard let txtIdentity = txtHint.hostIdentityHint else { return nil }
    guard let pinned = pinnedHostIdentity else { return nil }
    return txtIdentity == pinned
  }
}

public final class BonjourDiscovery: @unchecked Sendable {
  public static let serviceType = "_whale-remote._tcp"

  private let queue: DispatchQueue
  private let lock = NSLock()
  private let onUpdate: @Sendable ([BonjourDiscoveredCandidate]) -> Void
  private let onDiagnostic: (@Sendable (String) -> Void)?

  private var browser: NWBrowser?
  private var running = false
  private var epoch: UInt64 = 0
  private var generation: UInt64
  private var contextKey: String
  private let pinnedHostIdentity: String?
  private let allowLoopback: Bool
  private var hints: [String: BonjourDiscoveredCandidate] = [:]
  private var resolves: [UUID: BonjourResolveSession] = [:]

  public init(
    pinnedHostIdentity: String? = nil,
    networkGeneration: UInt64 = 1,
    networkContextKey: String = "initial",
    allowLoopback: Bool = false,
    queue: DispatchQueue = DispatchQueue(label: "dev.whale.bonjour-discovery"),
    onDiagnostic: (@Sendable (String) -> Void)? = nil,
    onUpdate: @escaping @Sendable ([BonjourDiscoveredCandidate]) -> Void
  ) {
    self.pinnedHostIdentity = pinnedHostIdentity
    self.generation = networkGeneration
    self.contextKey = networkContextKey
    self.allowLoopback = allowLoopback
    self.queue = queue
    self.onDiagnostic = onDiagnostic
    self.onUpdate = onUpdate
  }

  deinit {
    lock.withLock {
      browser?.cancel()
      resolves.values.forEach { $0.cancel() }
      browser = nil
      resolves.removeAll()
    }
  }

  public var currentCandidates: [BonjourDiscoveredCandidate] {
    lock.withLock { hints.values.sorted { $0.candidateId < $1.candidateId } }
  }

  public func start() {
    let launch = lock.withLock { () -> Bool in
      if running { return false }
      running = true
      epoch &+= 1
      return true
    }
    guard launch else { return }
    queue.async { self.startBrowserOnQueue() }
  }

  public func stop() {
    lock.withLock {
      running = false
      epoch &+= 1
      browser?.cancel()
      browser = nil
      resolves.values.forEach { $0.cancel() }
      resolves.removeAll()
      hints.removeAll()
    }
  }

  public func updateNetworkContext(networkGeneration: UInt64, networkContextKey: String) {
    let restart = lock.withLock { () -> Bool in
      if generation == networkGeneration && contextKey == networkContextKey { return false }
      generation = networkGeneration
      contextKey = networkContextKey
      epoch &+= 1
      resolves.values.forEach { $0.cancel() }
      resolves.removeAll()
      hints.removeAll()
      return running
    }
    guard restart else { return }
    queue.async {
      self.browser?.cancel()
      self.browser = nil
      self.startBrowserOnQueue()
    }
  }

  public static func makeCandidate(
    host: String,
    port: Int,
    pinnedHostIdentity: String? = nil,
    serviceName: String? = nil,
    txtHint: BonjourTXTHint = BonjourTXTHint(),
    networkGeneration: UInt64,
    networkContextKey: String,
    allowLoopback: Bool = false
  ) -> BonjourDiscoveredCandidate? {
    guard (1...65535).contains(port) else { return nil }
    if host.contains("%") { return nil }
    guard let ip = IPAddressInfo.parseAddress(host: host),
          !ip.isUnspecified, !ip.isMulticast else { return nil }
    if ip.isLoopback && !allowLoopback { return nil }
    let canonicalHost = ip.canonicalString
    let authorityHost = canonicalHost.contains(":") ? "[\(canonicalHost)]" : canonicalHost
    guard let url = URL(string: "ws://\(authorityHost):\(port)"),
          RouteCandidate.isLocalDirectHost(url) || (ip.isLoopback && allowLoopback),
          let base = RouteCandidate.legacyDirect(origin: url) else { return nil }
    let candidate = RouteCandidate(
      candidateId: base.candidateId,
      origin: base.origin,
      tier: base.tier,
      role: base.role,
      expectedHostIdentity: pinnedHostIdentity
    )
    return BonjourDiscoveredCandidate(
      candidate: candidate,
      originSource: "bonjour",
      serviceName: serviceName,
      txtHint: txtHint,
      pinnedHostIdentity: pinnedHostIdentity,
      networkGeneration: networkGeneration,
      networkContextKey: networkContextKey
    )
  }

  private func startBrowserOnQueue() {
    let shouldRun = lock.withLock { running }
    guard shouldRun else { return }
    let params = NWParameters(tls: nil, tcp: NWProtocolTCP.Options())
    let browser = NWBrowser(for: .bonjourWithTXTRecord(type: Self.serviceType, domain: nil), using: params)
    lock.withLock { self.browser = browser }

    browser.stateUpdateHandler = { [weak self] state in
      guard let self else { return }
      switch state {
      case .failed:
        self.onDiagnostic?("bonjour_browser_failed")
        self.lock.withLock {
          self.running = false
          self.epoch &+= 1
          self.browser = nil
          self.hints.removeAll()
        }
        browser.cancel()
      case .waiting:
        self.onDiagnostic?("bonjour_waiting")
      default:
        break
      }
    }
    browser.browseResultsChangedHandler = { [weak self] results, _ in
      self?.handleBrowseResults(Array(results))
    }
    browser.start(queue: queue)
  }

  private func handleBrowseResults(_ results: [NWBrowser.Result]) {
    let context = lock.withLock { () -> (UInt64, UInt64, String)? in
      guard running else { return nil }
      return (epoch, generation, contextKey)
    }
    guard let (epoch, networkGeneration, contextKey) = context else { return }
    var activeKeys = Set<String>()

    for result in results {
      guard case .service = result.endpoint else {
        if case .hostPort(let host, let port) = result.endpoint,
           let hostString = Self.hostString(host) {
          let key = "\(hostString):\(port.rawValue)"
          activeKeys.insert(key)
          if let hint = Self.makeCandidate(
            host: hostString, port: Int(port.rawValue), pinnedHostIdentity: pinnedHostIdentity,
            txtHint: Self.txtHint(from: result), networkGeneration: networkGeneration,
            networkContextKey: contextKey, allowLoopback: allowLoopback
          ) {
            lock.withLock {
              guard self.epoch == epoch else { return }
              hints[hint.originString] = hint
            }
          }
        }
        continue
      }
      let serviceName: String?
      if case .service(let name, _, _, _) = result.endpoint { serviceName = name } else { serviceName = nil }
      let txt = Self.txtHint(from: result)
      let sessionID = UUID()
      let session = BonjourResolveSession(endpoint: result.endpoint, queue: queue, timeoutSeconds: 3.0) { [weak self] host, port in
        guard let self else { return }
        let stillValid = self.lock.withLock { () -> Bool in
          guard self.running, self.epoch == epoch, self.generation == networkGeneration else { return false }
          return true
        }
        self.lock.withLock { self.resolves[sessionID] = nil }
        guard stillValid else { return }
        guard let candidate = Self.makeCandidate(
          host: host,
          port: port,
          pinnedHostIdentity: self.pinnedHostIdentity,
          serviceName: serviceName,
          txtHint: txt,
          networkGeneration: networkGeneration,
          networkContextKey: contextKey,
          allowLoopback: self.allowLoopback
        ) else {
          self.onDiagnostic?("bonjour_resolve_unusable_address")
          return
        }
        self.lock.withLock {
          guard self.epoch == epoch, self.generation == networkGeneration else { return }
          self.hints[candidate.originString] = candidate
        }
        let snapshot = self.lock.withLock { self.hints.values.sorted { $0.candidateId < $1.candidateId } }
        self.onUpdate(snapshot)
      }
      _ = serviceName
      _ = activeKeys
      lock.withLock {
        guard self.epoch == epoch, self.running else {
          session.cancel()
          return
        }
        self.resolves[sessionID] = session
      }
      session.start()
    }
    _ = activeKeys
  }

  private static func txtHint(from result: NWBrowser.Result) -> BonjourTXTHint {
    guard case .bonjour(let txt) = result.metadata else { return BonjourTXTHint() }
    var allowlisted: [String: String] = [:]
    if let identity = txt["hostIdentity"] { allowlisted["hostIdentity"] = identity }
    if let version = txt["v"] ?? txt["version"] { allowlisted["v"] = version }
    return BonjourTXTHint.parse(allowlisted)
  }

  private static func hostString(_ host: NWEndpoint.Host) -> String? {
    switch host {
    case .name(let name, _): return name
    case .ipv4(let address):
      let bytes = Array(address.rawValue)
      return bytes.count == 4 ? IPAddressInfo(bytes: bytes)?.canonicalString : address.debugDescription
    case .ipv6(let address):
      let bytes = Array(address.rawValue)
      return bytes.count == 16 ? IPAddressInfo(bytes: bytes)?.canonicalString : address.debugDescription
    @unknown default:
      return nil
    }
  }
}

private final class BonjourResolveSession: @unchecked Sendable {
  private let connection: NWConnection
  private let queue: DispatchQueue
  private let timeoutSeconds: TimeInterval
  private let lock = NSLock()
  private var finished = false
  private let completion: (String, Int) -> Void

  init(endpoint: NWEndpoint, queue: DispatchQueue, timeoutSeconds: TimeInterval, completion: @escaping (String, Int) -> Void) {
    self.connection = NWConnection(to: endpoint, using: NWParameters(tls: nil, tcp: NWProtocolTCP.Options()))
    self.queue = queue
    self.timeoutSeconds = timeoutSeconds
    self.completion = completion
  }

  func start() {
    connection.stateUpdateHandler = { [weak self] state in
      guard let self else { return }
      switch state {
      case .failed, .cancelled:
        self.finish(host: nil, port: nil)
      default:
        if let remote = self.connection.currentPath?.remoteEndpoint,
           case .hostPort(let host, let port) = remote,
           let hostString = BonjourDiscovery.hostStringForResolution(host),
           IPAddressInfo.parseAddress(host: hostString) != nil {
          self.finish(host: hostString, port: Int(port.rawValue))
        }
      }
    }
    connection.start(queue: queue)
    queue.asyncAfter(deadline: .now() + timeoutSeconds) { [weak self] in
      self?.finish(host: nil, port: nil)
    }
  }

  func cancel() { finish(host: nil, port: nil) }

  private func finish(host: String?, port: Int?) {
    let shouldDeliver = lock.withLock { () -> Bool in
      if finished { return false }
      finished = true
      return true
    }
    guard shouldDeliver else { return }
    connection.stateUpdateHandler = nil
    connection.cancel()
    if let host, let port { completion(host, port) }
  }
}

private extension BonjourDiscovery {
  static func hostStringForResolution(_ host: NWEndpoint.Host) -> String? {
    switch host {
    case .name(let name, _): return name
    case .ipv4(let address): return IPAddressInfo(bytes: Array(address.rawValue))?.canonicalString
    case .ipv6(let address): return IPAddressInfo(bytes: Array(address.rawValue))?.canonicalString
    @unknown default: return nil
    }
  }
}
