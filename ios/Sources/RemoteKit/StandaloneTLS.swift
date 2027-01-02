import CryptoKit
import Foundation
import Security

public struct StandaloneTLSContext: Sendable, Equatable {
  public let publicOrigin: String
  public let ipHost: String
  public let port: Int
  public let pin: String
  public let ipBytes: [UInt8]

  public init?(binding: StandaloneRelayBinding) {
    guard let pin = binding.pin, binding.isIPOrigin,
          let host = binding.ipHost, let ip = StandaloneRelay.canonicalIP(host),
          ip.bytes.count == (ip.isIPv4 ? 4 : 16) else { return nil }
    self.publicOrigin = binding.publicOrigin
    self.ipHost = ip.canonicalString
    self.port = binding.effectivePort
    self.pin = pin
    self.ipBytes = ip.bytes
  }

  public init?(publicOrigin: String, pin: String) {
    guard let binding = StandaloneRelayBinding(
      provider: StandaloneRelay.provider, publicOrigin: publicOrigin,
      routeId: "AAAAAAAAAAAAAAAAAAAAAA", pin: pin) else { return nil }
    self.init(binding: binding)
  }
}

public enum StandaloneTLSVerifier {
  private static let p256AlgorithmDER: [UInt8] = [
    0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01,
    0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07,
  ]
  private static let subjectAltNameOID: [UInt8] = [0x55, 0x1D, 0x11] // 2.5.29.17

  struct Element {
    let tag: UInt8
    let value: [UInt8]
    let full: [UInt8]
  }

  struct ParsedCertificate {
    let spki: [UInt8]
    let notBefore: Date
    let notAfter: Date
    let ipSANs: [[UInt8]]
  }

  public static func spkiPin(forCertificateDER certDER: Data) -> String? {
    guard let parsed = parseCertificate(Array(certDER)) else { return nil }
    return Base64URL.encode(Data(SHA256.hash(data: Data(parsed.spki))))
  }

  public static func isValidCertificateDER(
    _ certDER: Data, expectedIPBytes: [UInt8], expectedPin: String, now: Date = Date()
  ) -> Bool {
    guard (expectedIPBytes.count == 4 || expectedIPBytes.count == 16),
          StandaloneRelay.isValidPin(expectedPin),
          let expectedPinData = Base64URL.decode(expectedPin),
          let parsed = parseCertificate(Array(certDER)) else { return false }
    let digest = Data(SHA256.hash(data: Data(parsed.spki)))
    guard digest == expectedPinData else { return false }
    guard now >= parsed.notBefore, now < parsed.notAfter else { return false }
    return parsed.ipSANs.contains(expectedIPBytes)
  }

  public static func evaluate(
    trust: SecTrust, context: StandaloneTLSContext, now: Date = Date()
  ) -> Bool {
    guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
          let leaf = chain.first else { return false }
    let der = SecCertificateCopyData(leaf) as Data
    guard isValidCertificateDER(
      der, expectedIPBytes: context.ipBytes, expectedPin: context.pin, now: now) else { return false }

    // Evaluate the certificate as a chain anchored only to this pinned leaf.
    var verifyTrust: SecTrust?
    let policy = SecPolicyCreateSSL(true, context.ipHost as CFString)
    guard SecTrustCreateWithCertificates(leaf, policy, &verifyTrust) == errSecSuccess,
          let anchored = verifyTrust else { return false }
    let anchorError = SecTrustSetAnchorCertificates(anchored, [leaf] as CFArray)
    guard anchorError == errSecSuccess,
          SecTrustSetAnchorCertificatesOnly(anchored, true) == errSecSuccess else { return false }
    SecTrustSetPolicies(anchored, policy)
    SecTrustSetVerifyDate(anchored, now as CFDate)
    return SecTrustEvaluateWithError(anchored, nil)
  }

  public static func matchesContext(
    taskURL: URL?, challengeHost: String, challengePort: Int, context: StandaloneTLSContext
  ) -> Bool {
    guard challengePort == context.port,
          let ip = StandaloneRelay.canonicalIP(challengeHost),
          ip.canonicalString == context.ipHost else { return false }
    guard let taskURL else { return true }
    guard taskURL.scheme?.lowercased() == "wss",
          (taskURL.port ?? 443) == context.port,
          let urlHost = taskURL.host(percentEncoded: false),
          StandaloneRelay.canonicalIP(urlHost)?.canonicalString == context.ipHost,
          StandaloneRelay.publicOrigin(of: taskURL) == context.publicOrigin else { return false }
    return true
  }

  private static func parseCertificate(_ bytes: [UInt8]) -> ParsedCertificate? {
    guard let top = readElement(bytes, at: 0), top.next == bytes.count, top.element.tag == 0x30,
          let certChildren = children(of: top.element), certChildren.count >= 3,
          certChildren[0].tag == 0x30,
          let tbs = children(of: certChildren[0]) else { return nil }
    var index = 0
    if tbs.first?.tag == 0xA0 { index += 1 }
    guard index + 5 < tbs.count,
          tbs[index].tag == 0x02, // serialNumber
          tbs[index + 1].tag == 0x30, // signature
          tbs[index + 2].tag == 0x30, // issuer
          tbs[index + 3].tag == 0x30, // validity
          tbs[index + 4].tag == 0x30, // subject
          tbs[index + 5].tag == 0x30 else { return nil } // subjectPublicKeyInfo

    let validity = tbs[index + 3]
    guard let validityItems = children(of: validity), validityItems.count == 2,
          let notBefore = parseTime(validityItems[0]),
          let notAfter = parseTime(validityItems[1]), notBefore <= notAfter else { return nil }

    let spkiElement = tbs[index + 5]
    guard let spkiChildren = children(of: spkiElement), spkiChildren.count == 2,
          spkiChildren[0].full == p256AlgorithmDER,
          spkiChildren[1].tag == 0x03, spkiChildren[1].value.count == 66,
          spkiChildren[1].value[0] == 0, spkiChildren[1].value[1] == 0x04 else { return nil }
    // Skip only the unused-bit count; X9.63 includes the uncompressed point marker 0x04.
    let point = Data(spkiChildren[1].value.dropFirst())
    guard (try? P256.Signing.PublicKey(x963Representation: point)) != nil else { return nil }

    var ipSANs: [[UInt8]] = []
    for field in tbs.dropFirst(index + 6) where field.tag == 0xA3 {
      guard let inner = readElement(field.value, at: 0), inner.next == field.value.count,
            inner.element.tag == 0x30,
            let extensions = children(of: inner.element) else { return nil }
      for ext in extensions {
        guard ext.tag == 0x30, let parts = children(of: ext), parts.count >= 2,
              parts[0].tag == 0x06 else { return nil }
        var partIndex = 1
        if parts[partIndex].tag == 0x01 {
          guard parts[partIndex].value.count == 1 else { return nil }
          partIndex += 1
        }
        guard partIndex < parts.count, parts[partIndex].tag == 0x04 else { return nil }
        if Array(parts[0].value) == subjectAltNameOID {
          let octets = parts[partIndex].value
          guard let namesRoot = readElement(octets, at: 0), namesRoot.next == octets.count,
                namesRoot.element.tag == 0x30,
                let names = children(of: namesRoot.element) else { return nil }
          for generalName in names where generalName.tag == 0x87 {
            guard generalName.value.count == 4 || generalName.value.count == 16 else { return nil }
            ipSANs.append(generalName.value)
          }
        }
      }
    }
    return ParsedCertificate(spki: spkiElement.full, notBefore: notBefore, notAfter: notAfter, ipSANs: ipSANs)
  }

  private static func readElement(_ bytes: [UInt8], at offset: Int) -> (element: Element, next: Int)? {
    guard offset >= 0, offset < bytes.count else { return nil }
    let tag = bytes[offset]
    if (tag & 0x1F) == 0x1F { return nil }
    guard offset + 1 < bytes.count else { return nil }
    let lenByte = bytes[offset + 1]
    var length = 0
    var headerLength = 2
    if (lenByte & 0x80) == 0 {
      length = Int(lenByte)
    } else {
      let count = Int(lenByte & 0x7F)
      guard count >= 1, count <= 4, offset + 2 + count <= bytes.count,
            bytes[offset + 2] != 0 else { return nil }
      for i in 0..<count {
        length = (length << 8) | Int(bytes[offset + 2 + i])
      }
      guard length >= 128 else { return nil }
      headerLength = 2 + count
    }
    let valueStart = offset + headerLength
    let end = valueStart + length
    guard end <= bytes.count else { return nil }
    let element = Element(
      tag: tag,
      value: Array(bytes[valueStart..<end]),
      full: Array(bytes[offset..<end]))
    return (element, end)
  }

  private static func children(of element: Element) -> [Element]? {
    var result: [Element] = []
    var offset = 0
    while offset < element.value.count {
      guard let read = readElement(element.value, at: offset) else { return nil }
      result.append(read.element)
      offset = read.next
    }
    return offset == element.value.count ? result : nil
  }

  private static func parseTime(_ element: Element) -> Date? {
    guard let text = String(bytes: element.value, encoding: .utf8), text.hasSuffix("Z") else { return nil }
    let body = String(text.dropLast())
    var year = 0, month = 0, day = 0, hour = 0, minute = 0, second = 0
    var fraction: TimeInterval = 0
    if element.tag == 0x17 {
      guard body.count == 12, isASCIIDigits(body) else { return nil }
      let yy = intSlice(body, 0, 2) ?? 0
      year = yy < 50 ? 2000 + yy : 1900 + yy
      month = intSlice(body, 2, 2) ?? 0
      day = intSlice(body, 4, 2) ?? 0
      hour = intSlice(body, 6, 2) ?? 0
      minute = intSlice(body, 8, 2) ?? 0
      second = intSlice(body, 10, 2) ?? 0
    } else if element.tag == 0x18 {
      let pieces = body.split(separator: ".", omittingEmptySubsequences: false)
      guard pieces.count <= 2, let digits = pieces.first else { return nil }
      let main = String(digits)
      guard main.count == 14, isASCIIDigits(main) else { return nil }
      if pieces.count == 2 {
        let frac = String(pieces[1])
        guard !frac.isEmpty, isASCIIDigits(frac), let parsed = Double("0." + frac) else { return nil }
        fraction = parsed
      }
      year = intSlice(main, 0, 4) ?? 0
      month = intSlice(main, 4, 2) ?? 0
      day = intSlice(main, 6, 2) ?? 0
      hour = intSlice(main, 8, 2) ?? 0
      minute = intSlice(main, 10, 2) ?? 0
      second = intSlice(main, 12, 2) ?? 0
    } else {
      return nil
    }
    guard (1...12).contains(month), (1...31).contains(day),
          (0...23).contains(hour), (0...59).contains(minute), (0...59).contains(second) else { return nil }
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = TimeZone(identifier: "GMT")!
    let base = DateComponents(
      calendar: calendar, timeZone: calendar.timeZone, year: year, month: month,
      day: day, hour: hour, minute: minute, second: second)
    guard let date = calendar.date(from: base) else { return nil }
    let check = calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
    guard check.year == year, check.month == month, check.day == day,
          check.hour == hour, check.minute == minute, check.second == second else { return nil }
    return date.addingTimeInterval(fraction)
  }

  private static func isASCIIDigits(_ text: String) -> Bool {
    !text.isEmpty && text.utf8.allSatisfy { $0 >= 48 && $0 <= 57 }
  }

  private static func intSlice(_ text: String, _ start: Int, _ length: Int) -> Int? {
    let chars = Array(text)
    guard start >= 0, start + length <= chars.count else { return nil }
    return Int(String(chars[start..<(start + length)]))
  }
}
