import Foundation

enum UTF8JSONParser {
  private static let maxDepth = 512
  @inline(__always)
  static func parse(_ data: Data) -> JSONValue? {
    data.withUnsafeBytes { raw in
      let buf = raw.bindMemory(to: UInt8.self)
      return parse(buf)
    }
  }
  @inline(__always)
  static func parse(_ text: String) -> JSONValue? {
    if let result = text.utf8.withContiguousStorageIfAvailable({ buf in
      parse(buf)
    }) {
      return result
    }
    var copy = text
    copy.makeContiguousUTF8()
    return copy.utf8.withContiguousStorageIfAvailable { buf in
      parse(buf)
    } ?? nil
  }
  static func parse(_ buffer: UnsafeBufferPointer<UInt8>) -> JSONValue? {
    guard let base = buffer.baseAddress, buffer.count > 0 else { return nil }
    var cursor = Cursor(base: base, count: buffer.count)
    if cursor.remaining >= 3,
       cursor.ptr[0] == 0xEF, cursor.ptr[1] == 0xBB, cursor.ptr[2] == 0xBF {
      cursor.ptr = cursor.ptr.advanced(by: 3)
    }
    cursor.skipWhitespace()
    guard let value = cursor.parseValue(depth: 0) else { return nil }
    cursor.skipWhitespace()
    guard cursor.ptr == cursor.end else { return nil }
    return value
  }
  private struct Cursor {
    var ptr: UnsafePointer<UInt8>
    let end: UnsafePointer<UInt8>
    init(base: UnsafePointer<UInt8>, count: Int) {
      self.ptr = base
      self.end = base.advanced(by: count)
    }
    @inline(__always)
    var remaining: Int { ptr.distance(to: end) }
    @inline(__always)
    mutating func skipWhitespace() {
      var p = ptr
      let e = end
      while p < e {
        let b = p.pointee
        if b == 0x20 || b == 0x0A || b == 0x0D || b == 0x09 {
          p = p.advanced(by: 1)
        } else {
          break
        }
      }
      ptr = p
    }
    mutating func parseValue(depth: Int) -> JSONValue? {
      guard ptr < end, depth <= maxDepth else { return nil }
      switch ptr.pointee {
      case 0x7B:
        return parseObject(depth: depth + 1)
      case 0x5B:
        return parseArray(depth: depth + 1)
      case 0x22:
        guard let s = parseString() else { return nil }
        return .string(s)
      case 0x74:
        guard remaining >= 4,
              ptr[1] == 0x72, ptr[2] == 0x75, ptr[3] == 0x65 else { return nil }
        ptr = ptr.advanced(by: 4)
        return .bool(true)
      case 0x66:
        guard remaining >= 5,
              ptr[1] == 0x61, ptr[2] == 0x6C, ptr[3] == 0x73, ptr[4] == 0x65 else { return nil }
        ptr = ptr.advanced(by: 5)
        return .bool(false)
      case 0x6E:
        guard remaining >= 4,
              ptr[1] == 0x75, ptr[2] == 0x6C, ptr[3] == 0x6C else { return nil }
        ptr = ptr.advanced(by: 4)
        return .null
      case 0x2D, 0x30...0x39:
        return parseNumber()
      default:
        return nil
      }
    }
    private mutating func parseObject(depth: Int) -> JSONValue? {
      ptr = ptr.advanced(by: 1)
      skipWhitespace()
      guard ptr < end else { return nil }
      if ptr.pointee == 0x7D {
        ptr = ptr.advanced(by: 1)
        return .object([:])
      }
      var dict: [String: JSONValue] = [:]
      dict.reserveCapacity(4)
      while true {
        guard ptr < end, ptr.pointee == 0x22 else { return nil }
        guard let key = parseString() else { return nil }
        skipWhitespace()
        guard ptr < end, ptr.pointee == 0x3A else { return nil }
        ptr = ptr.advanced(by: 1)
        skipWhitespace()
        guard let value = parseValue(depth: depth) else { return nil }
        if dict[key] == nil { dict[key] = value }
        skipWhitespace()
        guard ptr < end else { return nil }
        let sep = ptr.pointee
        if sep == 0x2C {
          ptr = ptr.advanced(by: 1)
          skipWhitespace()
          continue
        }
        if sep == 0x7D {
          ptr = ptr.advanced(by: 1)
          return .object(dict)
        }
        return nil
      }
    }
    private mutating func parseArray(depth: Int) -> JSONValue? {
      ptr = ptr.advanced(by: 1)
      skipWhitespace()
      guard ptr < end else { return nil }
      if ptr.pointee == 0x5D {
        ptr = ptr.advanced(by: 1)
        return .array([])
      }
      var items: [JSONValue] = []
      items.reserveCapacity(4)
      while true {
        guard let value = parseValue(depth: depth) else { return nil }
        items.append(value)
        skipWhitespace()
        guard ptr < end else { return nil }
        let sep = ptr.pointee
        if sep == 0x2C {
          ptr = ptr.advanced(by: 1)
          skipWhitespace()
          continue
        }
        if sep == 0x5D {
          ptr = ptr.advanced(by: 1)
          return .array(items)
        }
        return nil
      }
    }
    private mutating func parseString() -> String? {
      let start = ptr.advanced(by: 1)
      var p = start
      let e = end
      var nonASCII: UInt8 = 0
      while p < e {
        let b = p.pointee
        if b == 0x22 {
          let count = start.distance(to: p)
          ptr = p.advanced(by: 1)
          if count == 0 { return "" }
          let slice = UnsafeBufferPointer(start: start, count: count)
          if nonASCII == 0 {
            return String(decoding: slice, as: UTF8.self)
          }
          guard isValidUTF8(slice) else { return nil }
          return String(decoding: slice, as: UTF8.self)
        }
        if b == 0x5C {
          return parseEscapedString(start: start, firstEscape: p)
        }
        if b < 0x20 { return nil }
        nonASCII |= (b & 0x80)
        p = p.advanced(by: 1)
      }
      return nil
    }
    private mutating func parseEscapedString(
      start: UnsafePointer<UInt8>,
      firstEscape: UnsafePointer<UInt8>
    ) -> String? {
      var out: [UInt8] = []
      let prefixLen = start.distance(to: firstEscape)
      out.reserveCapacity(prefixLen + 32)
      if prefixLen > 0 {
        out.append(contentsOf: UnsafeBufferPointer(start: start, count: prefixLen))
      }
      var p = firstEscape
      let e = end
      while p < e {
        let b = p.pointee
        if b == 0x22 {
          ptr = p.advanced(by: 1)
          return out.withUnsafeBufferPointer { buf in
            guard isValidUTF8(buf) else { return nil }
            return String(decoding: buf, as: UTF8.self)
          }
        }
        if b == 0x5C {
          p = p.advanced(by: 1)
          guard p < e else { return nil }
          let esc = p.pointee
          p = p.advanced(by: 1)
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
            guard p.distance(to: e) >= 4, let u1 = parseHex4(p) else { return nil }
            p = p.advanced(by: 4)
            let scalar: Unicode.Scalar
            if (0xD800...0xDBFF).contains(u1) {
              guard p.distance(to: e) >= 6,
                    p[0] == 0x5C, p[1] == 0x75,
                    let u2 = parseHex4(p.advanced(by: 2)),
                    (0xDC00...0xDFFF).contains(u2)
              else { return nil }
              p = p.advanced(by: 6)
              let codePoint = 0x10000 + ((UInt32(u1) - 0xD800) << 10) + (UInt32(u2) - 0xDC00)
              guard let s = Unicode.Scalar(codePoint) else { return nil }
              scalar = s
            } else if (0xDC00...0xDFFF).contains(u1) {
              return nil
            } else {
              guard let s = Unicode.Scalar(u1) else { return nil }
              scalar = s
            }
            for unit in scalar.utf8 { out.append(unit) }
          default:
            return nil
          }
          continue
        }
        if b < 0x20 { return nil }
        let segStart = p
        while p < e {
          let c = p.pointee
          if c == 0x22 || c == 0x5C || c < 0x20 { break }
          p = p.advanced(by: 1)
        }
        out.append(contentsOf: UnsafeBufferPointer(start: segStart, count: segStart.distance(to: p)))
      }
      return nil
    }
    @inline(__always)
    private func parseHex4(_ p: UnsafePointer<UInt8>) -> UInt16? {
      guard let d0 = hexValue(p[0]),
            let d1 = hexValue(p[1]),
            let d2 = hexValue(p[2]),
            let d3 = hexValue(p[3])
      else { return nil }
      return (UInt16(d0) << 12) | (UInt16(d1) << 8) | (UInt16(d2) << 4) | UInt16(d3)
    }
    @inline(__always)
    private func hexValue(_ b: UInt8) -> UInt8? {
      switch b {
      case 0x30...0x39: return b - 0x30
      case 0x41...0x46: return b - 0x41 + 10
      case 0x61...0x66: return b - 0x61 + 10
      default: return nil
      }
    }
    private mutating func parseNumber() -> JSONValue? {
      let start = ptr
      var p = ptr
      let e = end
      var negative = false
      if p.pointee == 0x2D {
        negative = true
        p = p.advanced(by: 1)
        guard p < e else { return nil }
      }
      var intMag: UInt64 = 0
      var intOverflow = false
      let limit: UInt64 = negative ? 0x8000_0000_0000_0000 : 0x7FFF_FFFF_FFFF_FFFF
      let firstDigit = p.pointee
      if firstDigit == 0x30 {
        p = p.advanced(by: 1)
        if p < e, p.pointee >= 0x30, p.pointee <= 0x39 { return nil }
      } else if firstDigit >= 0x31 && firstDigit <= 0x39 {
        while p < e {
          let d = p.pointee
          guard d >= 0x30 && d <= 0x39 else { break }
          if !intOverflow {
            let digit = UInt64(d - 0x30)
            let (mul, o1) = intMag.multipliedReportingOverflow(by: 10)
            let (sum, o2) = mul.addingReportingOverflow(digit)
            if o1 || o2 || sum > limit {
              intOverflow = true
            } else {
              intMag = sum
            }
          }
          p = p.advanced(by: 1)
        }
      } else {
        return nil
      }
      var hasDot = false
      var hasNonZeroFrac = false
      if p < e, p.pointee == 0x2E {
        hasDot = true
        p = p.advanced(by: 1)
        guard p < e, p.pointee >= 0x30, p.pointee <= 0x39 else { return nil }
        while p < e {
          let d = p.pointee
          guard d >= 0x30 && d <= 0x39 else { break }
          if d != 0x30 { hasNonZeroFrac = true }
          p = p.advanced(by: 1)
        }
      }
      var hasExp = false
      if p < e, p.pointee == 0x65 || p.pointee == 0x45 {
        hasExp = true
        p = p.advanced(by: 1)
        if p < e, p.pointee == 0x2B || p.pointee == 0x2D {
          p = p.advanced(by: 1)
        }
        guard p < e, p.pointee >= 0x30, p.pointee <= 0x39 else { return nil }
        while p < e, p.pointee >= 0x30, p.pointee <= 0x39 {
          p = p.advanced(by: 1)
        }
      }
      ptr = p
      if !hasDot && !hasExp && !intOverflow {
        if negative {
          if intMag == 0x8000_0000_0000_0000 { return .int(Int(Int64.min)) }
          return .int(Int(-Int64(intMag)))
        }
        return .int(Int(Int64(intMag)))
      }
      let len = start.distance(to: p)
      let doubleVal: Double
      if len < 64 {
        var stackBuf = [CChar](repeating: 0, count: 64)
        for i in 0..<len { stackBuf[i] = CChar(bitPattern: start[i]) }
        doubleVal = strtod(&stackBuf, nil)
      } else {
        var heapBuf = [CChar](repeating: 0, count: len + 1)
        for i in 0..<len { heapBuf[i] = CChar(bitPattern: start[i]) }
        doubleVal = strtod(&heapBuf, nil)
      }
      guard doubleVal.isFinite else { return nil }
      if !hasDot && !hasExp {
        return .double(doubleVal)
      }
      if hasDot && !hasExp && hasNonZeroFrac {
        return .double(doubleVal)
      }
      if hasDot && !hasExp && !hasNonZeroFrac && !intOverflow {
        if Int(exactly: doubleVal) != nil {
          if negative {
            if intMag == 0x8000_0000_0000_0000 { return .int(Int(Int64.min)) }
            return .int(Int(-Int64(intMag)))
          }
          return .int(Int(Int64(intMag)))
        }
        return .double(doubleVal)
      }
      if let exact = Int(exactly: doubleVal) {
        return .int(exact)
      }
      return .double(doubleVal)
    }
    private func isValidUTF8(_ buf: UnsafeBufferPointer<UInt8>) -> Bool {
      let count = buf.count
      var i = 0
      while i < count {
        let b0 = buf[i]
        if b0 < 0x80 {
          i += 1
        } else if b0 >= 0xC2 && b0 <= 0xDF {
          guard i + 1 < count, (buf[i + 1] & 0xC0) == 0x80 else { return false }
          i += 2
        } else if b0 >= 0xE0 && b0 <= 0xEF {
          guard i + 2 < count else { return false }
          let b1 = buf[i + 1]
          let b2 = buf[i + 2]
          guard (b1 & 0xC0) == 0x80, (b2 & 0xC0) == 0x80 else { return false }
          if b0 == 0xE0 && b1 < 0xA0 { return false }
          if b0 == 0xED && b1 >= 0xA0 { return false }
          i += 3
        } else if b0 >= 0xF0 && b0 <= 0xF4 {
          guard i + 3 < count else { return false }
          let b1 = buf[i + 1]
          let b2 = buf[i + 2]
          let b3 = buf[i + 3]
          guard (b1 & 0xC0) == 0x80, (b2 & 0xC0) == 0x80, (b3 & 0xC0) == 0x80 else { return false }
          if b0 == 0xF0 && b1 < 0x90 { return false }
          if b0 == 0xF4 && b1 > 0x8F { return false }
          i += 4
        } else {
          return false
        }
      }
      return true
    }
  }
}

enum UTF8JSONSerializer {
  static func encode(_ value: JSONValue, sortedKeys: Bool = false) throws -> Data {
    var bytes: [UInt8] = []
    bytes.reserveCapacity(256)
    try write(value, sortedKeys: sortedKeys, into: &bytes)
    return Data(bytes)
  }
  static func write(_ value: JSONValue, sortedKeys: Bool, into out: inout [UInt8]) throws {
    switch value {
    case .null:
      out.append(0x6E); out.append(0x75); out.append(0x6C); out.append(0x6C)
    case .bool(true):
      out.append(0x74); out.append(0x72); out.append(0x75); out.append(0x65)
    case .bool(false):
      out.append(0x66); out.append(0x61); out.append(0x6C); out.append(0x73); out.append(0x65)
    case .int(let n):
      writeInt64(Int64(n), into: &out)
    case .double(let d):
      guard d.isFinite else {
        throw EncodingError.invalidValue(d, .init(codingPath: [], debugDescription: "non-finite Double"))
      }
      if d == 0 {
        if d.sign == .minus { out.append(0x2D) }
        out.append(0x30)
      } else if let exact = Int64(exactly: d), abs(d) < 1e16 {
        writeInt64(exact, into: &out)
      } else {
        out.append(contentsOf: String(d).utf8)
      }
    case .string(let s):
      writeString(s, into: &out)
    case .array(let arr):
      out.append(0x5B)
      for i in 0..<arr.count {
        if i > 0 { out.append(0x2C) }
        try write(arr[i], sortedKeys: sortedKeys, into: &out)
      }
      out.append(0x5D)
    case .object(let dict):
      out.append(0x7B)
      if sortedKeys {
        let keys = dict.keys.sorted()
        for i in 0..<keys.count {
          if i > 0 { out.append(0x2C) }
          let k = keys[i]
          writeString(k, into: &out)
          out.append(0x3A)
          try write(dict[k]!, sortedKeys: sortedKeys, into: &out)
        }
      } else {
        var first = true
        for (k, v) in dict {
          if !first { out.append(0x2C) }
          first = false
          writeString(k, into: &out)
          out.append(0x3A)
          try write(v, sortedKeys: sortedKeys, into: &out)
        }
      }
      out.append(0x7D)
    }
  }
  @inline(__always)
  static func writeInt64(_ n: Int64, into out: inout [UInt8]) {
    if n == 0 {
      out.append(0x30)
      return
    }
    var mag: UInt64
    if n < 0 {
      out.append(0x2D)
      mag = n == Int64.min ? 0x8000_0000_0000_0000 : UInt64(-n)
    } else {
      mag = UInt64(n)
    }
    var digits: (UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8,
                 UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8) =
      (0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)
    var count = 0
    withUnsafeMutableBytes(of: &digits) { raw in
      let buf = raw.bindMemory(to: UInt8.self)
      while mag > 0 {
        buf[count] = UInt8(0x30 + (mag % 10))
        mag /= 10
        count += 1
      }
      var i = count - 1
      while i >= 0 {
        out.append(buf[i])
        i -= 1
      }
    }
  }
  @inline(__always)
  static func writeString(_ s: String, into out: inout [UInt8]) {
    out.append(0x22)
    let hex: StaticString = "0123456789abcdef"
    let utf8 = s.utf8
    let written = utf8.withContiguousStorageIfAvailable { buf -> Bool in
      guard let base = buf.baseAddress else { return true }
      let count = buf.count
      var segStart = 0
      var i = 0
      while i < count {
        let b = base[i]
        if b < 0x20 || b == 0x22 || b == 0x5C {
          if i > segStart {
            out.append(contentsOf: UnsafeBufferPointer(start: base.advanced(by: segStart), count: i - segStart))
          }
          switch b {
          case 0x22: out.append(0x5C); out.append(0x22)
          case 0x5C: out.append(0x5C); out.append(0x5C)
          case 0x08: out.append(0x5C); out.append(0x62)
          case 0x0C: out.append(0x5C); out.append(0x66)
          case 0x0A: out.append(0x5C); out.append(0x6E)
          case 0x0D: out.append(0x5C); out.append(0x72)
          case 0x09: out.append(0x5C); out.append(0x74)
          default:
            out.append(0x5C); out.append(0x75); out.append(0x30); out.append(0x30)
            hex.withUTF8Buffer { h in
              out.append(h[Int(b >> 4)])
              out.append(h[Int(b & 0x0F)])
            }
          }
          segStart = i + 1
        }
        i += 1
      }
      if segStart < count {
        out.append(contentsOf: UnsafeBufferPointer(start: base.advanced(by: segStart), count: count - segStart))
      }
      return true
    }
    if written == nil {
      for b in utf8 {
        if b < 0x20 || b == 0x22 || b == 0x5C {
          switch b {
          case 0x22: out.append(0x5C); out.append(0x22)
          case 0x5C: out.append(0x5C); out.append(0x5C)
          case 0x08: out.append(0x5C); out.append(0x62)
          case 0x0C: out.append(0x5C); out.append(0x66)
          case 0x0A: out.append(0x5C); out.append(0x6E)
          case 0x0D: out.append(0x5C); out.append(0x72)
          case 0x09: out.append(0x5C); out.append(0x74)
          default:
            out.append(0x5C); out.append(0x75); out.append(0x30); out.append(0x30)
            hex.withUTF8Buffer { h in
              out.append(h[Int(b >> 4)])
              out.append(h[Int(b & 0x0F)])
            }
          }
        } else {
          out.append(b)
        }
      }
    }
    out.append(0x22)
  }
}
