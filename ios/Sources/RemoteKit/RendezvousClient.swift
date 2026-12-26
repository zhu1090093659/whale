import CryptoKit
import Foundation

public struct IPAddressInfo: Sendable, Equatable, Hashable {
  public let bytes: [UInt8]

  public init?(bytes: [UInt8]) {
    guard bytes.count == 4 || bytes.count == 16 else { return nil }
    self.bytes = bytes
  }

  public var isIPv4: Bool { bytes.count == 4 }
  public var isIPv6: Bool { bytes.count == 16 }

  public var canonicalString: String {
    if isIPv4 { return bytes.map(String.init).joined(separator: ".") }
    var words: [UInt16] = []
    for i in stride(from: 0, to: 16, by: 2) { words.append((UInt16(bytes[i]) << 8) | UInt16(bytes[i + 1])) }
    var bestStart = -1
    var bestLen = 0
    var i = 0
    while i < 8 {
      if words[i] == 0 {
        var j = i
        while j < 8, words[j] == 0 { j += 1 }
        if j - i > bestLen { bestLen = j - i; bestStart = i }
        i = j
      } else { i += 1 }
    }
    guard bestLen >= 2 else { return words.map { String($0, radix: 16) }.joined(separator: ":") }
    let left = (0..<bestStart).map { String(words[$0], radix: 16) }.joined(separator: ":")
    let right = (bestStart + bestLen..<8).map { String(words[$0], radix: 16) }.joined(separator: ":")
    return left + "::" + right
  }

  public var isUnspecified: Bool { bytes.allSatisfy { $0 == 0 } }

  public var isLoopback: Bool {
    if isIPv4 { return bytes[0] == 127 }
    return bytes.dropLast().allSatisfy { $0 == 0 } && bytes[15] == 1
  }

  public var isMulticast: Bool {
    if isIPv4 { return (224...239).contains(bytes[0]) }
    return bytes[0] == 0xFF
  }

  public var isLinkLocal: Bool {
    if isIPv4 { return bytes[0] == 169 && bytes[1] == 254 }
    return bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80
  }

  public var isLANRange: Bool {
    if isIPv4 {
      if bytes[0] == 10 || isLinkLocal { return true }
      return bytes[0] == 192 && bytes[1] == 168 || bytes[0] == 172 && (16...31).contains(bytes[1])
    }
    return (bytes[0] & 0xFE) == 0xFC || isLinkLocal
  }

  public var isIPv4MappedIPv6: Bool {
    guard isIPv6 else { return false }
    return bytes.prefix(10).allSatisfy { $0 == 0 } && bytes[10] == 0xFF && bytes[11] == 0xFF
  }

  public static func parseIPv4Strict(_ text: String) -> IPAddressInfo? {
    let parts = text.split(separator: ".", omittingEmptySubsequences: false)
    guard parts.count == 4 else { return nil }
    var out: [UInt8] = []
    for part in parts {
      guard !part.isEmpty, part.count <= 3, part.allSatisfy({ $0 >= "0" && $0 <= "9" }) else { return nil }
      if part.count > 1 && part.first == "0" { return nil }
      guard let value = Int(part), value <= 255 else { return nil }
      out.append(UInt8(value))
    }
    return IPAddressInfo(bytes: out)
  }

  public static func parseIPv6Bytes(_ text: String) -> IPAddressInfo? {
    guard !text.isEmpty, !text.contains("%") else { return nil }
    let lower = text.lowercased()
    let halves = lower.split(separator: "::", omittingEmptySubsequences: false)
    guard halves.count <= 2 else { return nil }
    func parseGroups(_ s: Substring) -> [UInt16]? {
      if s.isEmpty { return [] }
      let items = s.split(separator: ":", omittingEmptySubsequences: false)
      var result: [UInt16] = []
      for item in items {
        guard !item.isEmpty, item.count <= 4,
              item.allSatisfy({ ($0 >= "0" && $0 <= "9") || ($0 >= "a" && $0 <= "f") }),
              let v = UInt16(item, radix: 16) else { return nil }
        result.append(v)
      }
      return result
    }
    guard let left = parseGroups(halves[0]) else { return nil }
    if halves.count == 1 {
      guard left.count == 8 else { return nil }
      var bytes: [UInt8] = []
      for w in left { bytes.append(UInt8(w >> 8)); bytes.append(UInt8(w & 0xFF)) }
      return IPAddressInfo(bytes: bytes)
    }
    guard let right = parseGroups(halves[1]), left.count + right.count < 8 else { return nil }
    var words = left + Array(repeating: UInt16(0), count: 8 - left.count - right.count) + right
    guard words.count == 8 else { return nil }
    var bytes: [UInt8] = []
    for w in words { bytes.append(UInt8(w >> 8)); bytes.append(UInt8(w & 0xFF)) }
    words.removeAll(keepingCapacity: false)
    return IPAddressInfo(bytes: bytes)
  }

  public static func parseCanonicalLiteral(_ text: String) -> IPAddressInfo? {
    if text.contains(":") {
      guard let ip = parseIPv6Bytes(text), ip.canonicalString == text else { return nil }
      return ip
    }
    return parseIPv4Strict(text)
  }

  public static func parseAddress(host: String) -> IPAddressInfo? {
    var h = host
    if h.hasPrefix("[") && h.hasSuffix("]") { h = String(h.dropFirst().dropLast()) }
    if let pct = h.firstIndex(of: "%") { h = String(h[..<pct]) }
    if let v4 = parseIPv4Strict(h) { return v4 }
    return parseIPv6Bytes(h)
  }
}

enum StrictJSONValue {
  case null
  case bool(Bool)
  case int(Int64)
  case string(String)
  case array([StrictJSONValue])
  case object([(key: String, keyBytes: [UInt8], value: StrictJSONValue)])

  func get(_ key: String) -> StrictJSONValue? {
    guard case .object(let entries) = self else { return nil }
    let target = Array(key.utf8)
    return entries.first(where: { $0.keyBytes == target })?.value
  }

  var isNull: Bool {
    if case .null = self { return true }
    return false
  }

  var stringValue: String? {
    guard case .string(let s) = self else { return nil }
    return s
  }

  var intValue: Int64? {
    guard case .int(let n) = self else { return nil }
    return n
  }

  var arrayValue: [StrictJSONValue]? {
    guard case .array(let a) = self else { return nil }
    return a
  }

  var objectEntries: [(key: String, keyBytes: [UInt8], value: StrictJSONValue)]? {
    guard case .object(let e) = self else { return nil }
    return e
  }
}

enum RendezvousJCS {
  static let maxSafeInteger: Int64 = 9_007_199_254_740_991
  static let maxDepth = 64

  static func data(for value: StrictJSONValue) throws -> Data {
    var out = Data()
    try write(value, depth: 1, into: &out)
    return out
  }

  static func data(for value: JSONValue) throws -> Data {
    try data(for: convert(value))
  }

  private static func convert(_ value: JSONValue) throws -> StrictJSONValue {
    switch value {
    case .null: return .null
    case .bool(let b): return .bool(b)
    case .int(let n):
      guard Int64(n) >= -maxSafeInteger, Int64(n) <= maxSafeInteger else { throw RendezvousBundleError.invalidBundle }
      return .int(Int64(n))
    case .double(let d):
      guard d.isFinite, let n = Int64(exactly: d), n >= -maxSafeInteger, n <= maxSafeInteger else { throw RendezvousBundleError.invalidBundle }
      return .int(n)
    case .string(let s): return .string(s)
    case .array(let a): return .array(try a.map(convert))
    case .object(let o):
      return .object(try o.map { k, v in (key: k, keyBytes: Array(k.utf8), value: try convert(v)) })
    }
  }

  private static func write(_ value: StrictJSONValue, depth: Int, into out: inout Data) throws {
    guard depth <= 256 else { throw RendezvousBundleError.invalidBundle }
    switch value {
    case .null:
      out.append(contentsOf: [0x6E, 0x75, 0x6C, 0x6C])
    case .bool(let b):
      out.append(contentsOf: Array((b ? "true" : "false").utf8))
    case .int(let n):
      guard n >= -maxSafeInteger, n <= maxSafeInteger else { throw RendezvousBundleError.invalidBundle }
      out.append(contentsOf: Array(String(n).utf8))
    case .string(let s):
      writeString(s, into: &out)
    case .array(let items):
      out.append(0x5B)
      for (idx, item) in items.enumerated() {
        if idx > 0 { out.append(0x2C) }
        try write(item, depth: depth + 1, into: &out)
      }
      out.append(0x5D)
    case .object(let entries):
      out.append(0x7B)
      let sorted = entries.sorted { a, b in
        let au = Array(a.key.utf16)
        let bu = Array(b.key.utf16)
        for i in 0..<min(au.count, bu.count) where au[i] != bu[i] { return au[i] < bu[i] }
        return au.count < bu.count
      }
      for (idx, entry) in sorted.enumerated() {
        if idx > 0 { out.append(0x2C) }
        writeString(entry.key, into: &out)
        out.append(0x3A)
        try write(entry.value, depth: depth + 1, into: &out)
      }
      out.append(0x7D)
    }
  }

  private static func writeString(_ s: String, into out: inout Data) {
    let hex = Array("0123456789abcdef".utf8)
    out.append(0x22)
    for b in s.utf8 {
      switch b {
      case 0x22: out.append(contentsOf: [0x5C, 0x22])
      case 0x5C: out.append(contentsOf: [0x5C, 0x5C])
      case 0x08: out.append(contentsOf: [0x5C, 0x62])
      case 0x0C: out.append(contentsOf: [0x5C, 0x66])
      case 0x0A: out.append(contentsOf: [0x5C, 0x6E])
      case 0x0D: out.append(contentsOf: [0x5C, 0x72])
      case 0x09: out.append(contentsOf: [0x5C, 0x74])
      case 0..<0x20:
        out.append(contentsOf: [0x5C, 0x75, 0x30, 0x30, hex[Int(b >> 4)], hex[Int(b & 0x0F)]])
      default:
        out.append(b)
      }
    }
    out.append(0x22)
  }
}

struct StrictJSONParser {
  private let bytes: [UInt8]
  private var pos = 0
  private static let maxSafeInteger: Int64 = 9_007_199_254_740_991
  private static let maxDepth = 64

  init(data: Data) { self.bytes = Array(data) }

  static func parseObject(_ data: Data) throws -> StrictJSONValue {
    var parser = StrictJSONParser(data: data)
    return try parser.parseRootObject()
  }

  mutating func parseRootObject() throws -> StrictJSONValue {
    guard bytes.count <= 32 * 1024 else { throw RendezvousBundleError.bodyTooLarge }
    guard !(bytes.count >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF) else {
      throw RendezvousBundleError.invalidBundle
    }
    skipWhitespace()
    let value = try parseValue(depth: 1)
    skipWhitespace()
    guard pos == bytes.count, case .object = value else { throw RendezvousBundleError.invalidBundle }
    return value
  }

  private mutating func skipWhitespace() {
    while pos < bytes.count {
      switch bytes[pos] {
      case 0x20, 0x09, 0x0A, 0x0D: pos += 1
      default: return
      }
    }
  }

  private mutating func parseValue(depth: Int) throws -> StrictJSONValue {
    guard depth <= Self.maxDepth, pos < bytes.count else { throw RendezvousBundleError.invalidBundle }
    switch bytes[pos] {
    case 0x7B: return try parseObjectBody(depth: depth)
    case 0x5B: return try parseArrayBody(depth: depth)
    case 0x22: return .string(try parseString())
    case 0x74:
      try expectLiteral([0x74, 0x72, 0x75, 0x65])
      return .bool(true)
    case 0x66:
      try expectLiteral([0x66, 0x61, 0x6C, 0x73, 0x65])
      return .bool(false)
    case 0x6E:
      try expectLiteral([0x6E, 0x75, 0x6C, 0x6C])
      return .null
    case 0x2D, 0x30...0x39:
      return .int(try parseNumber())
    default:
      throw RendezvousBundleError.invalidBundle
    }
  }

  private mutating func expectLiteral(_ lit: [UInt8]) throws {
    guard pos + lit.count <= bytes.count, Array(bytes[pos..<(pos + lit.count)]) == lit else {
      throw RendezvousBundleError.invalidBundle
    }
    pos += lit.count
  }

  private mutating func parseObjectBody(depth: Int) throws -> StrictJSONValue {
    pos += 1
    skipWhitespace()
    if pos < bytes.count, bytes[pos] == 0x7D { pos += 1; return .object([]) }
    var entries: [(key: String, keyBytes: [UInt8], value: StrictJSONValue)] = []
    var seen = Set<[UInt8]>()
    while true {
      guard pos < bytes.count, bytes[pos] == 0x22 else { throw RendezvousBundleError.invalidBundle }
      let key = try parseString()
      let keyBytes = Array(key.utf8)
      guard seen.insert(keyBytes).inserted else { throw RendezvousBundleError.invalidBundle }
      skipWhitespace()
      guard pos < bytes.count, bytes[pos] == 0x3A else { throw RendezvousBundleError.invalidBundle }
      pos += 1
      skipWhitespace()
      let value = try parseValue(depth: depth + 1)
      entries.append((key: key, keyBytes: keyBytes, value: value))
      skipWhitespace()
      guard pos < bytes.count else { throw RendezvousBundleError.invalidBundle }
      if bytes[pos] == 0x2C { pos += 1; skipWhitespace(); continue }
      if bytes[pos] == 0x7D { pos += 1; return .object(entries) }
      throw RendezvousBundleError.invalidBundle
    }
  }

  private mutating func parseArrayBody(depth: Int) throws -> StrictJSONValue {
    pos += 1
    skipWhitespace()
    if pos < bytes.count, bytes[pos] == 0x5D { pos += 1; return .array([]) }
    var items: [StrictJSONValue] = []
    while true {
      skipWhitespace()
      items.append(try parseValue(depth: depth + 1))
      skipWhitespace()
      guard pos < bytes.count else { throw RendezvousBundleError.invalidBundle }
      if bytes[pos] == 0x2C { pos += 1; skipWhitespace(); continue }
      if bytes[pos] == 0x5D { pos += 1; return .array(items) }
      throw RendezvousBundleError.invalidBundle
    }
  }

  private mutating func parseHex4() throws -> UInt32 {
    guard pos + 4 <= bytes.count else { throw RendezvousBundleError.invalidBundle }
    var value: UInt32 = 0
    for _ in 0..<4 {
      let b = bytes[pos]
      pos += 1
      switch b {
      case 0x30...0x39: value = value * 16 + UInt32(b - 0x30)
      case 0x61...0x66: value = value * 16 + UInt32(b - 0x61 + 10)
      case 0x41...0x46: value = value * 16 + UInt32(b - 0x41 + 10)
      default: throw RendezvousBundleError.invalidBundle
      }
    }
    return value
  }

  private mutating func parseString() throws -> String {
    pos += 1
    var out: [UInt8] = []
    while pos < bytes.count {
      let b = bytes[pos]
      pos += 1
      if b == 0x22 {
        guard let s = String(bytes: out, encoding: .utf8), Array(s.utf8) == out else {
          throw RendezvousBundleError.invalidBundle
        }
        return s
      }
      if b < 0x20 { throw RendezvousBundleError.invalidBundle }
      if b != 0x5C {
        out.append(b)
        continue
      }
      guard pos < bytes.count else { throw RendezvousBundleError.invalidBundle }
      let esc = bytes[pos]
      pos += 1
      switch esc {
      case 0x22: out.append(0x22)
      case 0x5C: out.append(0x5C)
      case 0x2F: out.append(0x2F)
      case 0x62: out.append(0x08)
      case 0x66: out.append(0x0C)
      case 0x6E: out.append(0x0A)
      case 0x72: out.append(0x0D)
      case 0x74: out.append(0x09)
      case 0x75:
        let u1 = try parseHex4()
        let scalar: Unicode.Scalar
        if (0xD800...0xDBFF).contains(u1) {
          guard pos + 2 <= bytes.count, bytes[pos] == 0x5C, bytes[pos + 1] == 0x75 else {
            throw RendezvousBundleError.invalidBundle
          }
          pos += 2
          let u2 = try parseHex4()
          guard (0xDC00...0xDFFF).contains(u2) else { throw RendezvousBundleError.invalidBundle }
          let code = 0x10000 + ((u1 - 0xD800) << 10) + (u2 - 0xDC00)
          guard let sc = Unicode.Scalar(code) else { throw RendezvousBundleError.invalidBundle }
          scalar = sc
        } else if (0xDC00...0xDFFF).contains(u1) {
          throw RendezvousBundleError.invalidBundle
        } else {
          guard let sc = Unicode.Scalar(u1) else { throw RendezvousBundleError.invalidBundle }
          scalar = sc
        }
        out.append(contentsOf: Array(String(scalar).utf8))
      default:
        throw RendezvousBundleError.invalidBundle
      }
    }
    throw RendezvousBundleError.invalidBundle
  }

  private mutating func parseNumber() throws -> Int64 {
    var negative = false
    if bytes[pos] == 0x2D { negative = true; pos += 1 }
    guard pos < bytes.count else { throw RendezvousBundleError.invalidBundle }
    var magnitude: Int64 = 0
    if bytes[pos] == 0x30 {
      pos += 1
      if pos < bytes.count, (0x30...0x39).contains(bytes[pos]) { throw RendezvousBundleError.invalidBundle }
    } else if (0x31...0x39).contains(bytes[pos]) {
      while pos < bytes.count, (0x30...0x39).contains(bytes[pos]) {
        let digit = Int64(bytes[pos] - 0x30)
        if magnitude > (Self.maxSafeInteger - digit) / 10 { throw RendezvousBundleError.invalidBundle }
        magnitude = magnitude * 10 + digit
        pos += 1
      }
    } else {
      throw RendezvousBundleError.invalidBundle
    }
    guard magnitude <= Self.maxSafeInteger else { throw RendezvousBundleError.invalidBundle }
    if pos < bytes.count {
      let next = bytes[pos]
      guard next == 0x20 || next == 0x09 || next == 0x0A || next == 0x0D || next == 0x2C || next == 0x5D || next == 0x7D else {
        throw RendezvousBundleError.invalidBundle
      }
    }
    return negative ? -magnitude : magnitude
  }
}

public enum RendezvousBundleError: Error, Sendable, Equatable {
  case bodyTooLarge
  case invalidBundle
  case badSignature
  case hostIdentityMismatch
  case bundleExpired
  case invalidCapability
  case tooManyCandidates
  case invalidCandidate
  case equivocation
  case nonceReplayed
  case nonceCapacityExceeded
}

public struct RendezvousWireCandidate: Sendable, Equatable {
  public let candidateId: String
  public let candidateType: String
  public let addressFamily: String
  public let transport: String
  public let carrier: String
  public let tcpMode: String?
  public let tier: Int
  public let origin: String
  public let expiresAt: Int64?
  public let canonicalOrigin: String
  public let routeCandidate: RouteCandidate

  public var isDirectExecutable: Bool {
    transport == "tcp" && carrier == "websocket" && tcpMode == "passive"
      && candidateType != "server-reflexive"
  }

  public func effectiveExpiresAt(bundleExpiresAt: Int64) -> Int64 {
    min(expiresAt ?? bundleExpiresAt, bundleExpiresAt)
  }

  public func isDialEligible(nowMs: Int64, bundleExpiresAt: Int64) -> Bool {
    effectiveExpiresAt(bundleExpiresAt: bundleExpiresAt) > nowMs
  }
}

public struct VerifiedRendezvousBundle: Sendable, Equatable {
  public let hostIdentity: String
  public let hostPublicKey: String
  public let spkiDER: Data
  public let bootId: String
  public let generation: Int64
  public let issuedAt: Int64
  public let expiresAt: Int64
  public let nonce: String
  public let capabilities: [String]
  public let candidates: [RendezvousWireCandidate]
  public let unsignedJCS: Data
  public let immutableJCS: Data
  public let immutableHash: Data

  public var immutableHashHex: String {
    immutableHash.map { String(format: "%02x", $0) }.joined()
  }

  public var routeCandidates: [RouteCandidate] { candidates.map(\.routeCandidate) }

  public func bundleIsFresh(nowMs: Int64) -> Bool { expiresAt > nowMs }

  public func dialEligibleCandidates(
    nowMs: Int64,
    localCapabilities: Set<String> = [TransportCapabilityName.p2pV1],
    peerCapabilities: Set<String>? = nil
  ) -> [RendezvousWireCandidate] {
    guard expiresAt > nowMs else { return [] }
    var seenKeys = Set<String>()
    var result: [RendezvousWireCandidate] = []
    for candidate in candidates {
      guard candidate.isDialEligible(nowMs: nowMs, bundleExpiresAt: expiresAt) else { continue }
      guard candidate.isDirectExecutable else { continue }
      if candidate.candidateType != "relay" {
        guard localCapabilities.contains(TransportCapabilityName.p2pV1) else { continue }
        if let peer = peerCapabilities, !peer.isEmpty,
           !peer.contains(TransportCapabilityName.p2pV1) { continue }
      }
      if seenKeys.insert(candidate.dedupKey).inserted { result.append(candidate) }
    }
    return result
  }
}

private extension RendezvousWireCandidate {
  var dedupKey: String { [canonicalOrigin, transport, carrier, candidateType].joined(separator: "\u{1F}") }
}

public enum RendezvousBundleVerifier {
  public static let signingPrefix = "WhaleTransportBundleV1\n"
  public static let maxBundleBytes = 32 * 1024
  private static let maxSafeInteger: Int64 = 9_007_199_254_740_991

  public static func canonicalJCS(_ value: JSONValue) throws -> Data {
    try RendezvousJCS.data(for: value)
  }

  public static func isValidHostIdentity(_ text: String) -> Bool {
    guard text.count == 43, text.utf8.allSatisfy(isBase64URLByte), let data = Base64URL.decode(text),
          data.count == 32 else { return false }
    return Base64URL.encode(data) == text
  }

  public static func verify(
    data: Data,
    expectedHostIdentity: String,
    nowMs: Int64
  ) throws -> VerifiedRendezvousBundle {
    guard data.count <= maxBundleBytes else { throw RendezvousBundleError.bodyTooLarge }
    guard isValidHostIdentity(expectedHostIdentity) else { throw RendezvousBundleError.hostIdentityMismatch }
    let root: StrictJSONValue
    do {
      root = try StrictJSONParser.parseObject(data)
    } catch let error as RendezvousBundleError {
      throw error
    } catch {
      throw RendezvousBundleError.invalidBundle
    }

    guard root.get("version")?.intValue == 1 else { throw RendezvousBundleError.invalidBundle }
    guard let hostIdentity = root.get("hostIdentity")?.stringValue,
          isValidHostIdentity(hostIdentity) else { throw RendezvousBundleError.invalidBundle }
    guard hostIdentity == expectedHostIdentity else { throw RendezvousBundleError.hostIdentityMismatch }
    guard let spkiB64 = root.get("hostPublicKey")?.stringValue,
          let spkiDER = strictBase64URL(spkiB64),
          let publicKey = try? P256.Signing.PublicKey(derRepresentation: spkiDER) else {
      throw RendezvousBundleError.invalidBundle
    }
    let spkiDigest = Data(SHA256.hash(data: spkiDER))
    guard Base64URL.encode(spkiDigest) == hostIdentity else { throw RendezvousBundleError.hostIdentityMismatch }

    guard let sigB64 = root.get("sig")?.stringValue,
          let sigBytes = strictBase64URL(sigB64), sigBytes.count == 64,
          let signature = try? P256.Signing.ECDSASignature(rawRepresentation: sigBytes) else {
      throw RendezvousBundleError.badSignature
    }
    var unsignedEntries: [(key: String, keyBytes: [UInt8], value: StrictJSONValue)] = []
    for entry in root.objectEntries ?? [] where entry.keyBytes != Array("sig".utf8) {
      unsignedEntries.append(entry)
    }
    let unsignedObject = StrictJSONValue.object(unsignedEntries)
    let unsignedJCS: Data
    let immutableJCS: Data
    let immutableHash: Data
    do {
      unsignedJCS = try RendezvousJCS.data(for: unsignedObject)
      immutableJCS = try RendezvousJCS.data(for: immutableProjectionObject(unsignedEntries))
      immutableHash = Data(SHA256.hash(data: immutableJCS))
    } catch {
      throw RendezvousBundleError.invalidBundle
    }
    var signingInput = Data(signingPrefix.utf8)
    signingInput.append(unsignedJCS)
    guard publicKey.isValidSignature(signature, for: signingInput) else {
      throw RendezvousBundleError.badSignature
    }

    guard let bootID = root.get("bootId")?.stringValue,
          let bootBytes = strictBase64URL(bootID), bootBytes.count == 16,
          let nonce = root.get("nonce")?.stringValue,
          let nonceBytes = strictBase64URL(nonce), nonceBytes.count == 16 else {
      throw RendezvousBundleError.invalidBundle
    }
    guard let generation = root.get("generation")?.intValue,
          generation >= 1, generation <= Self.maxSafeInteger,
          let issuedAt = root.get("issuedAt")?.intValue,
          let expiresAt = root.get("expiresAt")?.intValue,
          issuedAt > 0, issuedAt <= expiresAt, expiresAt - issuedAt <= 120_000 else {
      throw RendezvousBundleError.invalidBundle
    }
    guard expiresAt > nowMs else { throw RendezvousBundleError.bundleExpired }
    guard issuedAt <= nowMs + 30_000 else { throw RendezvousBundleError.invalidBundle }

    guard let capsRaw = root.get("capabilities")?.arrayValue,
          (1...16).contains(capsRaw.count) else { throw RendezvousBundleError.invalidCapability }
    var capSet = Set<String>()
    var capabilities: [String] = []
    for item in capsRaw {
      guard let cap = item.stringValue, !cap.isEmpty, cap.utf8.count <= 64,
            capSet.insert(cap).inserted else { throw RendezvousBundleError.invalidCapability }
      capabilities.append(cap)
    }
    guard capSet.contains(TransportCapabilityName.p2pV1),
          !capSet.contains(TransportCapabilityName.quicV1),
          !capSet.contains(TransportCapabilityName.natHolePunchV1) else {
      throw RendezvousBundleError.invalidCapability
    }

    guard let candidatesRaw = root.get("candidates")?.arrayValue else { throw RendezvousBundleError.invalidBundle }
    guard candidatesRaw.count <= 32 else { throw RendezvousBundleError.tooManyCandidates }
    var candidates: [RendezvousWireCandidate] = []
    var seenIDs = Set<String>()
    var nonExpiryByTuple: [String: [String]] = [:]
    for raw in candidatesRaw {
      guard case .object = raw else { throw RendezvousBundleError.invalidCandidate }
      let parsed = try validateCandidate(raw, bundleExpiresAt: expiresAt, hostIdentity: hostIdentity)
      guard seenIDs.insert(parsed.candidateId).inserted else { throw RendezvousBundleError.invalidCandidate }
      let tupleKey = [parsed.canonicalOrigin, parsed.transport, parsed.carrier, parsed.candidateType].joined(separator: "\u{1F}")
      let nonExpiry = [parsed.candidateId, parsed.candidateType, parsed.addressFamily, parsed.transport,
                       parsed.carrier, parsed.tcpMode ?? "", String(parsed.tier), parsed.origin]
      if let previous = nonExpiryByTuple[tupleKey], previous != nonExpiry {
        throw RendezvousBundleError.invalidCandidate
      }
      nonExpiryByTuple[tupleKey] = nonExpiry
      candidates.append(parsed)
    }

    return VerifiedRendezvousBundle(
      hostIdentity: hostIdentity,
      hostPublicKey: spkiB64,
      spkiDER: spkiDER,
      bootId: bootID,
      generation: generation,
      issuedAt: issuedAt,
      expiresAt: expiresAt,
      nonce: nonce,
      capabilities: capabilities,
      candidates: candidates,
      unsignedJCS: unsignedJCS,
      immutableJCS: immutableJCS,
      immutableHash: immutableHash
    )
  }

  private static func immutableProjectionObject(_ unsigned: [(key: String, keyBytes: [UInt8], value: StrictJSONValue)]) -> StrictJSONValue {
    .object(unsigned.filter { entry in
      entry.keyBytes != Array("issuedAt".utf8) && entry.keyBytes != Array("expiresAt".utf8)
        && entry.keyBytes != Array("nonce".utf8)
    })
  }

  static func strictBase64URL(_ text: String) -> Data? {
    guard !text.isEmpty, text.utf8.allSatisfy(isBase64URLByte),
          let decoded = Base64URL.decode(text), Base64URL.encode(decoded) == text else { return nil }
    return decoded
  }

  private static func isBase64URLByte(_ b: UInt8) -> Bool {
    (b >= 0x41 && b <= 0x5A) || (b >= 0x61 && b <= 0x7A) || (b >= 0x30 && b <= 0x39) || b == 0x2D || b == 0x5F
  }

  private static func isASCIILetterDigit(_ c: Character) -> Bool {
    (c >= "a" && c <= "z") || (c >= "A" && c <= "Z") || (c >= "0" && c <= "9")
  }

  private static func isValidDNSName(_ host: String) -> Bool {
    guard !host.isEmpty, host.count <= 253, !host.hasSuffix(".") else { return false }
    for label in host.split(separator: ".", omittingEmptySubsequences: false) {
      guard !label.isEmpty, label.count <= 63,
            isASCIILetterDigit(label.first!), isASCIILetterDigit(label.last!) else { return false }
      for ch in label where !(isASCIILetterDigit(ch) || ch == "-") { return false }
    }
    return true
  }

  private static func validateCandidate(
    _ raw: StrictJSONValue,
    bundleExpiresAt: Int64,
    hostIdentity: String
  ) throws -> RendezvousWireCandidate {
    guard let id = raw.get("candidateId")?.stringValue,
          (1...64).contains(id.utf8.count),
          id.utf8.allSatisfy({ isBase64URLByte($0) }) else { throw RendezvousBundleError.invalidCandidate }
    guard let ctype = raw.get("candidateType")?.stringValue,
          ["host", "server-reflexive", "relay"].contains(ctype),
          let af = raw.get("addressFamily")?.stringValue,
          ["ipv4", "ipv6", "any"].contains(af),
          let transport = raw.get("transport")?.stringValue,
          ["tcp", "udp"].contains(transport),
          let carrier = raw.get("carrier")?.stringValue,
          ["websocket", "quic"].contains(carrier) else { throw RendezvousBundleError.invalidCandidate }

    var tcpMode: String? = nil
    if let rawMode = raw.get("tcpMode"), !rawMode.isNull {
      guard let m = rawMode.stringValue else { throw RendezvousBundleError.invalidCandidate }
      tcpMode = m
    }
    if transport == "tcp" {
      guard carrier == "websocket", tcpMode == "passive" || tcpMode == "simultaneous-open" else {
        throw RendezvousBundleError.invalidCandidate
      }
    } else {
      guard carrier == "quic", tcpMode == nil else { throw RendezvousBundleError.invalidCandidate }
    }
    guard let tierValue = raw.get("tier")?.intValue, (0...3).contains(tierValue),
          let tier = Int(exactly: tierValue) else { throw RendezvousBundleError.invalidCandidate }

    var candidateExpiresAt: Int64? = nil
    if let rawExp = raw.get("expiresAt"), !rawExp.isNull {
      guard let exp = rawExp.intValue, exp > 0, exp <= bundleExpiresAt else {
        throw RendezvousBundleError.invalidCandidate
      }
      candidateExpiresAt = exp
    }

    guard let origin = raw.get("origin")?.stringValue,
          !origin.isEmpty, origin.utf8.count <= 512,
          !origin.contains(where: { ch in ch.isWhitespace || ch == "@" || ch == "?" || ch == "#" || ch.asciiValue == 0 || (ch.unicodeScalars.first?.value ?? 32) < 32 }) else {
      throw RendezvousBundleError.invalidCandidate
    }

    let scheme: String
    let authority: Substring
    if origin.hasPrefix("ws://") { scheme = "ws"; authority = origin.dropFirst(5) }
    else if origin.hasPrefix("wss://") { scheme = "wss"; authority = origin.dropFirst(6) }
    else { throw RendezvousBundleError.invalidCandidate }
    guard !authority.isEmpty,
          !authority.contains(where: { $0 == "/" || $0 == "\\" || $0 == "?" || $0 == "#" || $0 == "@" }) else {
      throw RendezvousBundleError.invalidCandidate
    }

    let hostPart: Substring
    let portText: Substring
    if authority.hasPrefix("[") {
      guard let closeBracket = authority.firstIndex(of: "]") else { throw RendezvousBundleError.invalidCandidate }
      hostPart = authority[authority.startIndex...closeBracket]
      let afterBracket = authority.index(after: closeBracket)
      guard afterBracket < authority.endIndex, authority[afterBracket] == ":" else {
        throw RendezvousBundleError.invalidCandidate
      }
      portText = authority[authority.index(after: afterBracket)...]
    } else {
      guard let colon = authority.lastIndex(of: ":"),
            authority[authority.startIndex..<colon].contains(":") == false else {
        throw RendezvousBundleError.invalidCandidate
      }
      hostPart = authority[authority.startIndex..<colon]
      portText = authority[authority.index(after: colon)...]
    }
    guard !portText.isEmpty, portText.allSatisfy({ $0 >= "0" && $0 <= "9" }),
          !(portText.count > 1 && portText.first == "0"),
          let port = Int(portText), (1...65535).contains(port) else {
      throw RendezvousBundleError.invalidCandidate
    }

    var bareHost = String(hostPart)
    let bracketed = bareHost.hasPrefix("[") && bareHost.hasSuffix("]")
    if bracketed { bareHost = String(bareHost.dropFirst().dropLast()) }
    guard !bareHost.isEmpty, !bareHost.contains("%") else { throw RendezvousBundleError.invalidCandidate }

    let ip = IPAddressInfo.parseCanonicalLiteral(bareHost)
    switch af {
    case "ipv4":
      guard let ip, ip.isIPv4, ip.canonicalString == bareHost else { throw RendezvousBundleError.invalidCandidate }
    case "ipv6":
      guard let ip, ip.isIPv6, !ip.isIPv4MappedIPv6, ip.canonicalString == bareHost, bracketed else {
        throw RendezvousBundleError.invalidCandidate
      }
    case "any":
      guard ip == nil, !bracketed, isValidDNSName(bareHost) else { throw RendezvousBundleError.invalidCandidate }
    default:
      throw RendezvousBundleError.invalidCandidate
    }
    if let ip, ip.isUnspecified || ip.isLoopback || ip.isMulticast { throw RendezvousBundleError.invalidCandidate }

    let wantTier: Int
    if ctype == "relay" {
      guard transport == "tcp", carrier == "websocket", tcpMode == "passive", scheme == "wss",
            ip?.isLANRange != true else { throw RendezvousBundleError.invalidCandidate }
      wantTier = 3
    } else if transport == "tcp" && carrier == "websocket" && tcpMode == "passive" {
      guard ctype == "host" else { throw RendezvousBundleError.invalidCandidate }
      if ip?.isLANRange == true { wantTier = 0 }
      else if scheme == "wss" { wantTier = 1 }
      else { throw RendezvousBundleError.invalidCandidate }
    } else if transport == "udp" && carrier == "quic" {
      guard ip?.isLANRange != true else { throw RendezvousBundleError.invalidCandidate }
      wantTier = 2
    } else {
      throw RendezvousBundleError.invalidCandidate
    }
    guard wantTier == tier else { throw RendezvousBundleError.invalidCandidate }

    let canonicalHost = ip?.canonicalString.lowercased() ?? bareHost.lowercased()
    let formattedHost = canonicalHost.contains(":") ? "[\(canonicalHost)]" : canonicalHost
    let canonicalOrigin = "\(scheme)://\(formattedHost):\(port)"
    guard let originURL = URL(string: origin) else { throw RendezvousBundleError.invalidCandidate }
    return RendezvousWireCandidate(
      candidateId: id,
      candidateType: ctype,
      addressFamily: af,
      transport: transport,
      carrier: carrier,
      tcpMode: tcpMode,
      tier: tier,
      origin: origin,
      expiresAt: candidateExpiresAt,
      canonicalOrigin: canonicalOrigin,
      routeCandidate: RouteCandidate(
        candidateId: id,
        origin: originURL,
        tier: RouteTier(rawValue: tier) ?? .lan,
        role: tier == 3 ? .relay : .lan,
        expectedHostIdentity: hostIdentity
      )
    )
  }
}

public extension RouteCandidate {
  var canonicalOriginString: String {
    let scheme = (origin.scheme ?? "wss").lowercased()
    var host = (origin.host ?? "").lowercased()
    if host.hasPrefix("[") && host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
    let formattedHost = host.contains(":") ? "[\(host)]" : host
    let port = origin.port ?? (scheme == "wss" ? 443 : 80)
    return "\(scheme)://\(formattedHost):\(port)"
  }

  var protocolV1WebSocketURL: URL? {
    guard var components = URLComponents(url: origin, resolvingAgainstBaseURL: false) else { return nil }
    components.path = "/ios/v1"
    components.query = nil
    components.fragment = nil
    return components.url
  }
}

public enum RendezvousApplyOutcome: Sendable, Equatable {
  case initial(generation: Int64, catalogEpoch: UInt64)
  case newGeneration(generation: Int64, catalogEpoch: UInt64)
  case newBootInstance(generation: Int64, catalogEpoch: UInt64)
  case renewed(generation: Int64, catalogEpoch: UInt64)
  case idempotent(generation: Int64, catalogEpoch: UInt64)
  case ignoredRollback(generation: Int64, catalogEpoch: UInt64)

  public var advancesCatalogEpoch: Bool {
    switch self {
    case .initial, .newGeneration, .newBootInstance: return true
    case .renewed, .idempotent, .ignoredRollback: return false
    }
  }
}

public final class RendezvousBundleTracker: @unchecked Sendable {
  public let expectedHostIdentity: String
  private let lock = NSLock()
  private var stored: VerifiedRendezvousBundle?
  private var epoch: UInt64 = 0
  private var nonceExpiries: [String: Int64] = [:]

  public init(expectedHostIdentity: String) { self.expectedHostIdentity = expectedHostIdentity }

  public var current: VerifiedRendezvousBundle? { lock.withLock { stored } }
  public var catalogEpoch: UInt64 { lock.withLock { epoch } }

  @discardableResult
  public func apply(data: Data, nowMs: Int64) throws -> RendezvousApplyOutcome {
    let verified = try RendezvousBundleVerifier.verify(
      data: data, expectedHostIdentity: expectedHostIdentity, nowMs: nowMs
    )
    return try apply(verifiedBundle: verified, nowMs: nowMs)
  }

  @discardableResult
  public func apply(verifiedBundle bundle: VerifiedRendezvousBundle, nowMs: Int64) throws -> RendezvousApplyOutcome {
    guard bundle.hostIdentity == expectedHostIdentity else { throw RendezvousBundleError.hostIdentityMismatch }
    guard bundle.expiresAt > nowMs, bundle.issuedAt <= nowMs + 30_000 else {
      throw RendezvousBundleError.bundleExpired
    }
    return try lock.withLock {
      nonceExpiries = nonceExpiries.filter { $0.value > nowMs }
      guard let old = stored else {
        try checkAndReserveNonce(bundle.nonce, bundleExpiresAt: bundle.expiresAt, nowMs: nowMs)
        stored = bundle
        epoch &+= 1
        return .initial(generation: bundle.generation, catalogEpoch: epoch)
      }
      if bundle.bootId != old.bootId {
        try checkAndReserveNonce(bundle.nonce, bundleExpiresAt: bundle.expiresAt, nowMs: nowMs)
        stored = bundle
        epoch &+= 1
        return .newBootInstance(generation: bundle.generation, catalogEpoch: epoch)
      }
      if bundle.generation > old.generation {
        try checkAndReserveNonce(bundle.nonce, bundleExpiresAt: bundle.expiresAt, nowMs: nowMs)
        stored = bundle
        epoch &+= 1
        return .newGeneration(generation: bundle.generation, catalogEpoch: epoch)
      }
      if bundle.generation < old.generation {
        return .ignoredRollback(generation: bundle.generation, catalogEpoch: epoch)
      }
      if bundle.unsignedJCS == old.unsignedJCS {
        return .idempotent(generation: bundle.generation, catalogEpoch: epoch)
      }
      guard bundle.immutableHash == old.immutableHash, bundle.expiresAt > old.expiresAt else {
        throw RendezvousBundleError.equivocation
      }
      try checkAndReserveNonce(bundle.nonce, bundleExpiresAt: bundle.expiresAt, nowMs: nowMs)
      stored = bundle
      return .renewed(generation: bundle.generation, catalogEpoch: epoch)
    }
  }

  private func recordNonce(_ nonce: String, bundleExpiresAt: Int64) throws {
    if nonceExpiries[nonce] == nil, nonceExpiries.count >= 256 {
      throw RendezvousBundleError.nonceCapacityExceeded
    }
    nonceExpiries[nonce] = bundleExpiresAt + 30_000
  }

  private func checkAndReserveNonce(_ nonce: String, bundleExpiresAt: Int64, nowMs: Int64) throws {
    if let expiry = nonceExpiries[nonce], expiry > nowMs { throw RendezvousBundleError.nonceReplayed }
    try recordNonce(nonce, bundleExpiresAt: bundleExpiresAt)
  }
}

public struct RendezvousReadTokenGrant: Sendable, Equatable {
  public let version: Int
  public let hostIdentity: String
  public let readToken: String
  public let readTokenExpiresAt: Int64

  public init?(
    version: Int,
    hostIdentity: String,
    expectedHostIdentity: String,
    readToken: String,
    readTokenExpiresAt: Int64,
    nowMs: Int64
  ) {
    guard version == 1, hostIdentity == expectedHostIdentity,
          RendezvousBundleVerifier.isValidHostIdentity(hostIdentity),
          RendezvousClient.isValidReadToken(readToken),
          readTokenExpiresAt > nowMs,
          readTokenExpiresAt <= nowMs + 86_400_000 + 30_000 else { return nil }
    self.version = version
    self.hostIdentity = hostIdentity
    self.readToken = readToken
    self.readTokenExpiresAt = readTokenExpiresAt
  }

  public func isReusable(nowMs: Int64, minRemainingMs: Int64 = 60_000) -> Bool {
    readTokenExpiresAt - nowMs > minRemainingMs
  }
}

public enum RendezvousClientError: Error, Sendable, Equatable {
  case invalidBaseURL
  case invalidHostIdentity
  case invalidReadToken
  case redirectBlocked
  case bodyTooLarge
  case http(status: Int, code: String?, retryAfterMs: Int64?)
  case invalidResponse
  case bundle(RendezvousBundleError)
}

public final class RendezvousClient: @unchecked Sendable {
  public static let pathPrefix = "/rendezvous/v1/bundles"
  public static let maxResponseBytes = 32 * 1024

  public let baseURL: URL
  private let configuration: URLSessionConfiguration

  public init(
    baseURL: URL,
    configuration: URLSessionConfiguration? = nil,
    timeoutInterval: TimeInterval = 15
  ) throws {
    guard let normalized = Self.validatedBaseURL(baseURL) else { throw RendezvousClientError.invalidBaseURL }
    self.baseURL = normalized
    let config = configuration ?? URLSessionConfiguration.ephemeral
    config.urlCache = nil
    config.httpCookieStorage = nil
    config.httpShouldSetCookies = false
    if configuration == nil { config.timeoutIntervalForRequest = timeoutInterval }
    self.configuration = config
  }

  public static func isValidReadToken(_ token: String) -> Bool {
    guard (32...86).contains(token.utf8.count),
          token.utf8.allSatisfy({
            ($0 >= 0x41 && $0 <= 0x5A) || ($0 >= 0x61 && $0 <= 0x7A) || ($0 >= 0x30 && $0 <= 0x39) || $0 == 0x2D || $0 == 0x5F
          }),
          let decoded = strictBase64URLToken(token), decoded.count >= 16 else { return false }
    return true
  }

  private static func strictBase64URLToken(_ token: String) -> Data? {
    RendezvousBundleVerifier.strictBase64URL(token)
  }

  public static func validatedBaseURL(_ url: URL) -> URL? {
    guard url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
          let rawScheme = url.scheme, let rawHost = url.host, !rawHost.isEmpty else { return nil }
    let scheme = rawScheme.lowercased()
    var host = rawHost.lowercased()
    if host.hasPrefix("[") && host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
    guard !host.contains("%"), !host.contains(where: { $0.isWhitespace || $0 == "@" || $0 == "?" || $0 == "#" }),
          url.path.isEmpty || url.path == "/" else { return nil }
    if let port = url.port, !(1...65535).contains(port) { return nil }
    if scheme == "http" {
      guard isLoopbackHost(host) else { return nil }
    } else if scheme != "https" {
      return nil
    }
    let formattedHost = host.contains(":") ? "[\(host)]" : host
    let portPart = url.port.map { ":\($0)" } ?? ""
    guard let normalized = URL(string: "\(scheme)://\(formattedHost)\(portPart)"),
          normalized.user == nil, normalized.query == nil, normalized.fragment == nil else { return nil }
    return normalized
  }

  private static func isLoopbackHost(_ host: String) -> Bool {
    if host == "localhost" || host == "::1" { return true }
    if let ip = IPAddressInfo.parseIPv4Strict(host) { return ip.isLoopback }
    return false
  }

  public static func requestURL(baseURL: URL, hostIdentity: String) -> URL? {
    guard RendezvousBundleVerifier.isValidHostIdentity(hostIdentity),
          let base = validatedBaseURL(baseURL) else { return nil }
    return URL(string: base.absoluteString + pathPrefix + "/" + hostIdentity)
  }

  public func fetch(
    hostIdentity: String,
    readToken: String,
    readTokenExpiresAt: Int64? = nil,
    nowMs: Int64
  ) async throws -> VerifiedRendezvousBundle {
    guard RendezvousBundleVerifier.isValidHostIdentity(hostIdentity) else { throw RendezvousClientError.invalidHostIdentity }
    guard Self.isValidReadToken(readToken) else { throw RendezvousClientError.invalidReadToken }
    if let readTokenExpiresAt, readTokenExpiresAt <= nowMs { throw RendezvousClientError.invalidReadToken }
    guard let url = Self.requestURL(baseURL: baseURL, hostIdentity: hostIdentity) else {
      throw RendezvousClientError.invalidBaseURL
    }
    var request = URLRequest(url: url, timeoutInterval: 15)
    request.httpMethod = "GET"
    request.setValue("Bearer \(readToken)", forHTTPHeaderField: "Authorization")
    request.setValue("application/json", forHTTPHeaderField: "Accept")

    let delegate = URLSessionBytesDelegate(maxBytes: Self.maxResponseBytes)
    let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
    defer { session.finishTasksAndInvalidate() }

    let (data, response): (Data, URLResponse)
    do {
      (data, response) = try await delegate.data(for: request, in: session)
    } catch is CancellationError {
      throw CancellationError()
    } catch let error as URLSessionBytesError {
      switch error {
      case .bodyTooLarge: throw RendezvousClientError.bodyTooLarge
      case .transport(let underlying): throw underlying
      }
    }

    guard let http = response as? HTTPURLResponse else { throw RendezvousClientError.invalidResponse }
    if (300..<400).contains(http.statusCode) { throw RendezvousClientError.redirectBlocked }
    guard http.statusCode == 200 else {
      let parsed = try? StrictJSONParser.parseObject(data)
      let code = parsed?.get("error")?.stringValue
      let retry = parsed?.get("retryAfterMs")?.intValue
      throw RendezvousClientError.http(status: http.statusCode, code: code, retryAfterMs: retry)
    }

    let root: StrictJSONValue
    do { root = try StrictJSONParser.parseObject(data) } catch { throw RendezvousClientError.invalidResponse }
    guard let bundleValue = root.get("bundle"), bundleValue.objectEntries != nil,
          let bundleData = try? RendezvousJCS.data(for: bundleValue),
          bundleData.count <= RendezvousBundleVerifier.maxBundleBytes else {
      throw RendezvousClientError.invalidResponse
    }
    do {
      return try RendezvousBundleVerifier.verify(
        data: bundleData, expectedHostIdentity: hostIdentity, nowMs: nowMs
      )
    } catch let error as RendezvousBundleError {
      throw RendezvousClientError.bundle(error)
    }
  }
}

private enum URLSessionBytesError: Error {
  case bodyTooLarge
  case transport(Error)
}

private final class URLSessionBytesDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
  private let maxBytes: Int
  private let lock = NSLock()
  private var buffers: [Int: Data] = [:]
  private var continuations: [Int: CheckedContinuation<(Data, URLResponse), Error>] = [:]

  init(maxBytes: Int) { self.maxBytes = maxBytes }

  func data(for request: URLRequest, in session: URLSession) async throws -> (Data, URLResponse) {
    let task = session.dataTask(with: request)
    return try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        self.lock.withLock {
          self.buffers[task.taskIdentifier] = Data()
          self.continuations[task.taskIdentifier] = continuation
        }
        task.resume()
      }
    } onCancel: {
      task.cancel()
    }
  }

  func urlSession(
    _ session: URLSession,
    task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void
  ) {
    completionHandler(nil)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
    if let http = response as? HTTPURLResponse, (300..<400).contains(http.statusCode) {
      completionHandler(.cancel)
      let cont = lock.withLock { () -> CheckedContinuation<(Data, URLResponse), Error>? in
        buffers[dataTask.taskIdentifier] = nil
        return continuations.removeValue(forKey: dataTask.taskIdentifier)
      }
      cont?.resume(throwing: RendezvousClientError.redirectBlocked)
      return
    }
    if let http = response as? HTTPURLResponse, http.expectedContentLength > Int64(maxBytes), http.statusCode == 200 {
      completionHandler(.cancel)
      let cont = lock.withLock { () -> CheckedContinuation<(Data, URLResponse), Error>? in
        buffers[dataTask.taskIdentifier] = nil
        return continuations.removeValue(forKey: dataTask.taskIdentifier)
      }
      cont?.resume(throwing: URLSessionBytesError.bodyTooLarge)
      return
    }
    completionHandler(.allow)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    var overflow = false
    let shouldHandle = lock.withLock { () -> Bool in
      guard continuations[dataTask.taskIdentifier] != nil else { return false }
      var buffer = buffers[dataTask.taskIdentifier] ?? Data()
      if buffer.count + data.count > maxBytes { overflow = true; return false }
      buffer.append(data)
      buffers[dataTask.taskIdentifier] = buffer
      return true
    }
    if overflow {
      dataTask.cancel()
      let cont = lock.withLock { () -> CheckedContinuation<(Data, URLResponse), Error>? in
        buffers[dataTask.taskIdentifier] = nil
        return continuations.removeValue(forKey: dataTask.taskIdentifier)
      }
      cont?.resume(throwing: URLSessionBytesError.bodyTooLarge)
    } else if !shouldHandle {
      return
    }
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: (any Error)?) {
    let result = lock.withLock { () -> (CheckedContinuation<(Data, URLResponse), Error>?, Data, URLResponse?) in
      let cont = continuations.removeValue(forKey: task.taskIdentifier)
      let data = buffers.removeValue(forKey: task.taskIdentifier) ?? Data()
      return (cont, data, task.response)
    }
    guard let cont = result.0 else { return }
    if let error { cont.resume(throwing: URLSessionBytesError.transport(error)) }
    else if let response = result.2 { cont.resume(returning: (result.1, response)) }
    else { cont.resume(throwing: RendezvousClientError.invalidResponse) }
  }
}