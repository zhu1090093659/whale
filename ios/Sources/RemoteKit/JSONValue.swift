import Foundation

public enum JSONValue: Sendable, Hashable {
  case null
  case bool(Bool)
  case int(Int)
  case double(Double)
  case string(String)
  case array([JSONValue])
  case object([String: JSONValue])
}

extension JSONValue: Codable {
  public init(from decoder: any Decoder) throws {
    let container = try decoder.singleValueContainer()
    if container.decodeNil() {
      self = .null
      return
    }
    if let value = try? container.decode(Bool.self) {
      self = .bool(value)
      return
    }
    if let value = try? container.decode(Int.self) {
      self = .int(value)
      return
    }
    if let value = try? container.decode(Double.self) {
      self = .double(value)
      return
    }
    if let value = try? container.decode(String.self) {
      self = .string(value)
      return
    }
    if let value = try? container.decode([JSONValue].self) {
      self = .array(value)
      return
    }
    if let value = try? container.decode([String: JSONValue].self) {
      self = .object(value)
      return
    }
    throw DecodingError.dataCorruptedError(in: container, debugDescription: "unsupported JSON value")
  }
  public func encode(to encoder: any Encoder) throws {
    var container = encoder.singleValueContainer()
    switch self {
    case .null: try container.encodeNil()
    case .bool(let value): try container.encode(value)
    case .int(let value): try container.encode(value)
    case .double(let value): try container.encode(value)
    case .string(let value): try container.encode(value)
    case .array(let value): try container.encode(value)
    case .object(let value): try container.encode(value)
    }
  }
}

extension JSONValue {
  public static func parse(_ data: Data) -> JSONValue? { UTF8JSONParser.parse(data) }
  public static func parse(_ text: String) -> JSONValue? { UTF8JSONParser.parse(text) }
  public func encodeUTF8(sortedKeys: Bool = false) throws -> Data {
    try UTF8JSONSerializer.encode(self, sortedKeys: sortedKeys)
  }
  static func fromSerialized(_ value: Any) -> JSONValue? {
    switch value {
    case is NSNull: return .null
    case let number as NSNumber:
      if CFGetTypeID(number) == CFBooleanGetTypeID() { return .bool(number.boolValue) }
      let double = number.doubleValue
      guard double.isFinite else { return nil }
      // RK-02: never collapse >2^53 integers through Double, and never clamp 2^63 to Int64.max.
      if number.compare(NSNumber(value: Int64.max)) == .orderedDescending
          || number.compare(NSNumber(value: Int64.min)) == .orderedAscending { return .double(double) }
      if !CFNumberIsFloatType(number) { return .int(Int(number.int64Value)) }
      if let exact = Int(exactly: double) { return .int(exact) }
      return .double(double)
    case let text as String: return .string(text)
    case let array as [Any]:
      var values: [JSONValue] = []
      values.reserveCapacity(array.count)
      for element in array {
        guard let value = fromSerialized(element) else { return nil }
        values.append(value)
      }
      return .array(values)
    case let object as [String: Any]:
      var values: [String: JSONValue] = [:]
      values.reserveCapacity(object.count)
      for (key, element) in object {
        guard let value = fromSerialized(element) else { return nil }
        values[key] = value
      }
      return .object(values)
    default: return nil
    }
  }
}

extension JSONValue {
  public var stringValue: String? {
    guard case .string(let value) = self else { return nil }
    return value
  }
  public var intValue: Int? {
    guard case .int(let value) = self else { return nil }
    return value
  }
  public var doubleValue: Double? {
    switch self {
    case .int(let value): return Double(value)
    case .double(let value): return value
    default: return nil
    }
  }
  public var boolValue: Bool? {
    guard case .bool(let value) = self else { return nil }
    return value
  }
  public var objectValue: [String: JSONValue]? {
    guard case .object(let value) = self else { return nil }
    return value
  }
  public var arrayValue: [JSONValue]? {
    guard case .array(let value) = self else { return nil }
    return value
  }
  public subscript(key: String) -> JSONValue? { objectValue?[key] }
  public subscript(index: Int) -> JSONValue? {
    guard let values = arrayValue, values.indices.contains(index) else { return nil }
    return values[index]
  }
  public func string(_ key: String) -> String? { self[key]?.stringValue }
  public func int(_ key: String) -> Int? { self[key]?.intValue }
  public func bool(_ key: String) -> Bool? { self[key]?.boolValue }
  public func double(_ key: String) -> Double? { self[key]?.doubleValue }
  public func array(_ key: String) -> [JSONValue] { self[key]?.arrayValue ?? [] }
  public func object(_ key: String) -> [String: JSONValue]? { self[key]?.objectValue }
  public func nonEmpty(_ key: String) -> String? {
    guard let s = string(key), !s.isEmpty else { return nil }
    return s
  }
  public func trimmed(_ key: String) -> String? {
    guard let s = string(key)?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty else { return nil }
    return s
  }
  func intFromNumber(_ key: String) -> Int? {
    switch self[key] {
    case .int(let n): return n
    case .double(let d) where d.isFinite && d >= Double(Int.min) && d <= Double(Int.max): return Int(d)
    default: return nil
    }
  }
}

extension JSONValue: ExpressibleByStringLiteral {
  public init(stringLiteral value: String) { self = .string(value) }
}

extension JSONValue: ExpressibleByIntegerLiteral {
  public init(integerLiteral value: Int) { self = .int(value) }
}

extension JSONValue: ExpressibleByBooleanLiteral {
  public init(booleanLiteral value: Bool) { self = .bool(value) }
}

extension JSONValue: ExpressibleByArrayLiteral {
  public init(arrayLiteral elements: JSONValue...) { self = .array(elements) }
}

extension JSONValue: ExpressibleByDictionaryLiteral {
  public init(dictionaryLiteral elements: (String, JSONValue)...) {
    self = .object(Dictionary(uniqueKeysWithValues: elements))
  }
}
