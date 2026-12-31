import CryptoKit
import Darwin
import Foundation

private final class NoEdgeRedirects: NSObject, URLSessionTaskDelegate {
  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest) async -> URLRequest? { nil }
}

struct BondEdge: Sendable {
  typealias Feed = AsyncStream<BondEvent>.Continuation
  private let url: URL
  private let slot: String
  private let phone: String
  private let match: String?

  init?(_ obj: JSONValue) {
    guard let raw = obj.string("origin"), let origin = URL(string: raw), origin.scheme == "https",
          let host = origin.host(percentEncoded: false), host.contains("."), !host.contains(":"),
          origin.user == nil, origin.password == nil, origin.path.isEmpty, origin.query == nil, origin.fragment == nil,
          (1...65535).contains(origin.port ?? 443), BridgeClient.isPublicAEADOrigin(origin),
          let address = URL(string: raw + ProtocolV1.wsPath),
          let slot = obj.string("slot"), Base64URL.decode(slot)?.count == 32,
          let phone = obj.string("phone"), Base64URL.decode(phone)?.count == 32 else { return nil }
    url = address; self.slot = slot; self.phone = phone; match = obj.string("match")
  }

  func start(_ feed: Feed) -> [Task<Void, Never>] {
    let (packets, sender) = AsyncStream.makeStream(of: String.self, bufferingPolicy: .bufferingOldest(128))
    let lane = BondLane(kind: .region, send: { text in
      if case .enqueued = sender.yield(text) { return true }
      return false
    })
    let config = URLSessionConfiguration.ephemeral
    config.httpShouldSetCookies = false; config.urlCache = nil; config.urlCredentialStorage = nil
    config.timeoutIntervalForResource = 25
    let session = URLSession(configuration: config, delegate: NoEdgeRedirects(), delegateQueue: nil)
    feed.yield(.up(lane))
    let tx = Task {
      for await raw in packets {
        if Task.isCancelled { break }
        _ = try? await transfer(session, raw)
      }
    }
    let rx = Task {
      defer { session.invalidateAndCancel(); sender.finish(); feed.yield(.down(lane.id)) }
      while !Task.isCancelled {
        do {
          if let raw = try await transfer(session, nil) { feed.yield(.receive(lane.id, raw)) }
        } catch {
          do { try await Task.sleep(for: .seconds(1)) } catch { break }
        }
      }
    }
    var workers = [tx, rx]
    if let match, let dst = BondAddress(match) {
      for kind in [BondLane.Kind.udp, .tcp] {
        let worker = PunchSocket()
        workers.append(Task {
          await withTaskCancellationHandler {
            await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
              DispatchQueue.global(qos: .utility).async {
                worker.run(kind, dst, phone, feed); done.resume()
              }
            }
          } onCancel: { worker.stop() }
        })
      }
    }
    return workers
  }

  private func transfer(_ session: URLSession, _ body: String?) async throws -> String? {
    var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: body == nil ? 21 : 5)
    request.assumesHTTP3Capable = true
    request.httpMethod = body == nil ? "GET" : "POST"
    request.setValue("Bearer " + slot, forHTTPHeaderField: "Authorization")
    if let body {
      request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
      request.httpBody = Data(body.utf8)
    }
    let (bytes, response) = try await session.bytes(for: request)
    guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
    if http.statusCode == 204 { return nil }
    guard body == nil, http.statusCode == 200 else { throw URLError(.badServerResponse) }
    var data = Data()
    for try await byte in bytes {
      guard data.count < 10 << 20 else { throw URLError(.dataLengthExceedsMaximum) }
      data.append(byte)
    }
    return String(data: data, encoding: .utf8)
  }
}

private struct BondAddress: Sendable {
  let host: String
  let port: UInt16
  init?(_ value: String) {
    let fields = value.split(separator: ":", omittingEmptySubsequences: false)
    guard fields.count == 2, let ip = IPAddressInfo.parseIPv4Strict(String(fields[0])),
          let port = UInt16(fields[1]), port >= 1024, !ip.isLoopback, !ip.isLANRange,
          ip.bytes[0] > 0, ip.bytes[0] < 224, !(ip.bytes[0] == 100 && (64...127).contains(ip.bytes[1])) else { return nil }
    self.port = port; host = ip.canonicalString
  }
  func connect(_ fd: Int32) -> Bool {
    var address = sockaddr_in()
    address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size); address.sin_family = sa_family_t(AF_INET)
    address.sin_port = port.bigEndian; address.sin_addr.s_addr = inet_addr(host)
    let status = withUnsafePointer(to: &address) { ptr in
      ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
    }
    if status == 0 { return true }
    guard errno == EINPROGRESS else { return false }
    var out = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
    var code: Int32 = -1, size = socklen_t(MemoryLayout<Int32>.size)
    return Darwin.poll(&out, 1, 3500) == 1 && getsockopt(fd, SOL_SOCKET, SO_ERROR, &code, &size) == 0 && code == 0
  }
}

// The worker owns descriptor lifetime; cancellation only wakes it, never reuses an fd under a reader.
private final class PunchSocket: @unchecked Sendable {
  private let lock = NSLock()
  private var current: Int32 = -1
  private var stopped = false
  private var active: Bool { lock.withLock { !stopped } }
  func stop() {
    lock.withLock {
      stopped = true
      if current >= 0 { _ = Darwin.shutdown(current, SHUT_RDWR) }
    }
  }
  private func open(_ kind: Int32, port: UInt16 = 0) -> Int32 {
    let fd = Darwin.socket(AF_INET, kind, 0)
    guard fd >= 0 else { return -1 }
    var yes: Int32 = 1
    var bufferBytes = AutoDirectConfig.socketBufferBytes
    let size = socklen_t(MemoryLayout<Int32>.size)
    _ = setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, size)
    _ = setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, size)
    _ = setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &bufferBytes, size)
    _ = setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &bufferBytes, size)
    var address = sockaddr_in()
    address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size); address.sin_family = sa_family_t(AF_INET)
    address.sin_port = port.bigEndian
    let status = withUnsafePointer(to: &address) { ptr in
      ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
    }
    guard status == 0, fcntl(fd, F_SETFL, O_NONBLOCK) == 0 else { Darwin.close(fd); return -1 }
    return lock.withLock {
      if stopped { Darwin.close(fd); return -1 }
      current = fd; return fd
    }
  }
  private func closeFD() {
    lock.withLock {
      if current >= 0 { Darwin.close(current); current = -1 }
    }
  }
  private func write(_ packet: String) -> Bool {
    let data = Data(packet.utf8)
    return lock.withLock {
      guard !stopped, current >= 0 else { return false }
      let count = data.withUnsafeBytes { Darwin.send(current, $0.baseAddress, $0.count, 0) }
      if count > 0, count != data.count { stopped = true; _ = Darwin.shutdown(current, SHUT_RDWR) }
      return count == data.count
    }
  }
  private func read(_ fd: Int32, timeout: Int32) -> Data? {
    var input = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
    if Darwin.poll(&input, 1, timeout) == 0 { return Data() }
    var bytes = [UInt8](repeating: 0, count: 8192)
    let count = bytes.withUnsafeMutableBytes { Darwin.recv(fd, $0.baseAddress, $0.count, 0) }
    guard count > 0 else { return nil }
    return Data(bytes.prefix(count))
  }
  private func localPort(_ fd: Int32) -> UInt16? {
    var address = sockaddr_in(), size = socklen_t(MemoryLayout<sockaddr_in>.size)
    let result = withUnsafeMutablePointer(to: &address) { ptr in
      ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &size) }
    }
    return result == 0 ? UInt16(bigEndian: address.sin_port) : nil
  }
  private func handle(_ ticket: String) -> String {
    Base64URL.encode(Data(SHA256.hash(data: Data(ticket.utf8))))
  }
  private func observed(_ reply: String, ticket: String, kind: String) -> BondAddress? {
    let fields = reply.split(separator: ".", maxSplits: 2, omittingEmptySubsequences: false)
    guard fields.count == 3, fields[0] == "WA1", let tag = Base64URL.decode(String(fields[1])) else { return nil }
    let address = String(fields[2])
    let proof = HMAC<SHA256>.authenticationCode(for: Data((kind + "." + address).utf8),
      using: SymmetricKey(data: Data(ticket.utf8)))
    guard tag == Data(proof.prefix(16)) else { return nil }
    return BondAddress(address)
  }

  private func matchUDP(_ fd: Int32, _ at: BondAddress, _ token: String) -> Bool {
    guard at.connect(fd) else { return false }
    var suffix = ""
    for _ in 0..<24 {
      guard active, write("WM1." + handle(token) + suffix), let data = read(fd, timeout: 180) else { return false }
      let reply = String(decoding: data, as: UTF8.self)
      if reply.hasPrefix("WC1."), Base64URL.decode(String(reply.dropFirst(4)))?.count == 16 {
        suffix = String(reply.dropFirst(3))
      } else if !suffix.isEmpty, let peer = observed(reply, ticket: token, kind: "udp") {
        // A connected datagram socket can change destination without releasing its local port.
        guard let port = localPort(fd) else { return false }
        if peer.connect(fd) { return localPort(fd) == port }
        var empty = sockaddr()
        empty.sa_len = UInt8(MemoryLayout<sockaddr>.size); empty.sa_family = sa_family_t(AF_UNSPEC)
        _ = Darwin.connect(fd, &empty, socklen_t(MemoryLayout<sockaddr>.size))
        return peer.connect(fd) && localPort(fd) == port
      }
    }
    return false
  }
  private func matchTCP(_ at: BondAddress, _ token: String) -> Int32 {
    let observer = open(SOCK_STREAM)
    guard observer >= 0, at.connect(observer), let port = localPort(observer), port != 0,
          write("WM1." + handle(token) + "\n") else { return -1 }
    var data = Data()
    while active, data.count < 64 {
      guard let part = read(observer, timeout: 5000), !part.isEmpty else { return -1 }
      data.append(part)
      if data.last == 10 { break }
    }
    let reply = String(decoding: data.dropLast(), as: UTF8.self)
    guard let peer = observed(reply, ticket: token, kind: "tcp") else { return -1 }
    closeFD()
    let fd = open(SOCK_STREAM, port: port)
    guard fd >= 0, peer.connect(fd) else { return -1 }
    var yes: Int32 = 1
    _ = setsockopt(fd, Int32(IPPROTO_TCP), TCP_NODELAY, &yes, socklen_t(MemoryLayout<Int32>.size))
    return fd
  }
  func run(_ kind: BondLane.Kind, _ at: BondAddress, _ ticket: String, _ feed: BondEdge.Feed) {
    defer { closeFD() }
    let fd: Int32
    if kind == .udp {
      fd = open(SOCK_DGRAM)
      guard fd >= 0, matchUDP(fd, at, ticket) else { return }
    } else {
      fd = matchTCP(at, ticket)
      guard fd >= 0 else { return }
    }
    let lane = BondLane(kind: kind, send: { [weak self] packet in
      guard packet.utf8.count <= (kind == .udp ? 1200 : 65536) else { return false }
      return self?.write(kind == .udp ? packet : packet + "\n") == true
    })
    feed.yield(.up(lane))
    defer { feed.yield(.down(lane.id)) }
    var buffer = Data()
    while active, let part = read(fd, timeout: 500) {
      if part.isEmpty { continue }
      if kind == .udp {
        if part.count <= 1200 { feed.yield(.receive(lane.id, String(decoding: part, as: UTF8.self))) }
      } else {
        buffer.append(part)
        while let i = buffer.firstIndex(of: 10) {
          let line = buffer[..<i]
          guard line.count <= 65536 else { return }
          feed.yield(.receive(lane.id, String(decoding: line, as: UTF8.self)))
          buffer.removeSubrange(...i)
        }
        if buffer.count > 65536 { return }
      }
    }
  }
}
