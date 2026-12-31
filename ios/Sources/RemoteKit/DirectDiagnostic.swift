import Foundation

public enum DirectStatusCode: String, Sendable, Equatable {
  case udpActive = "udp-active"
  case probing = "probing"
  case capabilityMissing = "capability-missing"
  case hostPolicyOff = "host-policy-off"
  case hostPolicyLanOnly = "host-policy-lan-only"
  case backgroundPaused = "background-paused"
  case lowPowerPaused = "low-power-paused"
  case routeModeRestricted = "route-mode-restricted"
  case noSignalingPath = "no-signaling-path"
  case noLanCandidate = "no-lan-candidate"
  case noPublicIpv6 = "no-public-ipv6"
  case stunDnsFailed = "stun-dns-failed"
  case stunTimeout = "stun-timeout"
  case stunUnroutable = "stun-unroutable"
  case symmetricNatBackoff = "symmetric-nat-backoff"
  case exchangeFailed = "exchange-failed"
  case udpSendFailed = "udp-send-failed"
  case probeTimeout = "probe-timeout"
  case authRejected = "auth-rejected"
  case mappingExpired = "mapping-expired"
  case udpCongested = "udp-congested"
}

public enum NatMappingBehavior: String, Sendable, Equatable {
  case unknown = "unknown"
  case singleSample = "single-sample"
  case cone = "cone"
  case linearSymmetric = "linear-symmetric"
  case randomSymmetric = "random-symmetric"
}

public struct DirectDiagnostic: Sendable, Equatable {
  public let code: DirectStatusCode
  public let natBehavior: NatMappingBehavior

  public init(code: DirectStatusCode, natBehavior: NatMappingBehavior = .unknown) {
    self.code = code
    self.natBehavior = natBehavior
  }

  // Strictly redacted: never include IP, port, tokens or certificates.
  public var logLine: String { "direct: code=\(code.rawValue) nat=\(natBehavior.rawValue)" }
}

public struct StunEndpoint: Sendable, Equatable, Hashable {
  public let host: String
  public let port: UInt16

  public init(host: String, port: UInt16 = 3478) {
    self.host = host
    self.port = port
  }
}

private func isLoopbackStunHost(_ host: String) -> Bool {
  let lower = host.lowercased()
  if lower == "localhost" || lower == "::1" || lower == "0.0.0.0" { return true }
  let parts = lower.split(separator: ".", omittingEmptySubsequences: false)
  if parts.count == 4, let first = Int(parts[0]), parts.allSatisfy({ Int($0).map { (0...255).contains($0) } == true }) {
    return first == 127
  }
  return false
}

private func isValidStunHost(_ host: String) -> Bool {
  guard !host.isEmpty, host.utf8.count <= 253, !host.hasPrefix("."), !host.hasSuffix("."), !host.contains("..") else {
    return false
  }
  return host.utf8.allSatisfy { b in
    (b >= 48 && b <= 57) || (b >= 65 && b <= 90) || (b >= 97 && b <= 122) || b == 45 || b == 46
  }
}

public func parseCustomStunServers(_ raw: String, allowLoopback: Bool = false) -> [StunEndpoint] {
  let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
  guard !trimmed.isEmpty else { return [] }
  let parts = trimmed.components(separatedBy: CharacterSet(charactersIn: ", \t\r\n"))
  var result: [StunEndpoint] = []
  var seen = Set<String>()
  for token in parts where !token.isEmpty {
    if token.contains("://") || token.contains("/") || token.contains("@") || token.contains("?") || token.contains("#") {
      continue
    }
    let host: String
    let port: UInt16
    if let colon = token.lastIndex(of: ":") {
      guard token.firstIndex(of: ":") == colon else { continue }
      host = String(token[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
      let portStr = String(token[token.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
      guard let parsed = UInt16(portStr), parsed >= 1, String(parsed) == portStr else { continue }
      port = parsed
    } else {
      host = token.trimmingCharacters(in: .whitespaces).lowercased()
      port = 3478
    }
    guard isValidStunHost(host), allowLoopback || !isLoopbackStunHost(host) else { continue }
    let key = "\(host):\(port)"
    if seen.insert(key).inserted {
      result.append(StunEndpoint(host: host, port: port))
      if result.count >= 6 { break }
    }
  }
  return result
}

struct NatClassification: Sendable, Equatable {
  let endpoint: UdpMappedAddress?
  let behavior: NatMappingBehavior
}

func classifyNatMapping(_ samples: [UdpMappedAddress]) -> NatClassification {
  guard !samples.isEmpty else { return NatClassification(endpoint: nil, behavior: .unknown) }
  guard samples.count >= 2 else { return NatClassification(endpoint: samples[0], behavior: .singleSample) }
  let first = samples[0], second = samples[1]
  if first.ip == second.ip && first.port == second.port {
    return NatClassification(endpoint: first, behavior: .cone)
  }
  if first.ip == second.ip && first.port != second.port {
    let delta = Int(second.port) - Int(first.port)
    let predicted = Int(second.port) + delta
    if (-4...4).contains(delta), delta != 0, (1024...65535).contains(predicted),
       let port = UInt16(exactly: predicted) {
      return NatClassification(endpoint: UdpMappedAddress(ip: second.ip, port: port), behavior: .linearSymmetric)
    }
  }
  return NatClassification(endpoint: nil, behavior: .randomSymmetric)
}

final class StunDnsCache: @unchecked Sendable {
  private struct Key: Hashable {
    let networkGeneration: UInt64
    let host: String
  }
  private struct Entry {
    let ip: IPAddressInfo
    let cachedAtMs: Int64
    var lastAccessMs: Int64
  }
  private let lock = NSLock()
  private let ttlMs: Int64
  private let maxEntries: Int
  private var entries: [Key: Entry] = [:]

  init(ttlMs: Int64 = 300_000, maxEntries: Int = 32) {
    self.ttlMs = ttlMs
    self.maxEntries = maxEntries
  }

  func get(networkGeneration: UInt64, host: String, nowMs: Int64) -> IPAddressInfo? {
    lock.withLock {
      let key = Key(networkGeneration: networkGeneration, host: host.lowercased())
      guard var entry = entries[key] else { return nil }
      guard nowMs >= entry.cachedAtMs, nowMs - entry.cachedAtMs <= ttlMs else {
        entries.removeValue(forKey: key)
        return nil
      }
      entry.lastAccessMs = nowMs
      entries[key] = entry
      return entry.ip
    }
  }

  func put(networkGeneration: UInt64, host: String, ip: IPAddressInfo, nowMs: Int64) {
    lock.withLock {
      entries = entries.filter { $0.key.networkGeneration == networkGeneration && nowMs - $0.value.cachedAtMs <= ttlMs }
      let key = Key(networkGeneration: networkGeneration, host: host.lowercased())
      entries[key] = Entry(ip: ip, cachedAtMs: nowMs, lastAccessMs: nowMs)
      while entries.count > maxEntries {
        if let oldest = entries.min(by: { $0.value.lastAccessMs < $1.value.lastAccessMs })?.key {
          entries.removeValue(forKey: oldest)
        } else {
          break
        }
      }
    }
  }

  func clear() {
    lock.withLock { entries.removeAll() }
  }
}
