import Foundation

public struct WaitingCardPreferences: Codable, Equatable, Sendable {
  public enum Opening: String, Codable, CaseIterable, Sendable {
    case onArrival, onDemand
    public var word: String {
      switch self {
      case .onArrival: return "On arrival"
      case .onDemand: return "Only the strip"
      }
    }
    public var sentence: String {
      switch self {
      case .onArrival: return "Opens once as each card arrives"
      case .onDemand: return "A strip on the page; tap it to open"
      }
    }
  }
  public var opening: Opening
  public static let standard = WaitingCardPreferences(opening: .onArrival)
  public init(opening: Opening = .onArrival) { self.opening = opening }
  private enum CodingKeys: String, CodingKey {
    case opening
  }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    opening = try box.decodeIfPresent(Opening.self, forKey: .opening) ?? Self.standard.opening
  }
  public func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(opening, forKey: .opening)
  }
}

public struct WaitingCardPreferencesStore: Sendable {
  public static let defaultsKey = "WhaleWaitingCardPreferences"
  public static let shared = WaitingCardPreferencesStore()
  private let suiteName: String?
  public init(suiteName: String? = SharedSnapshot.appGroupID) { self.suiteName = suiteName }
  private var defaults: UserDefaults {
    guard let suiteName, let suite = UserDefaults(suiteName: suiteName) else { return .standard }
    return suite
  }
  public func read() -> WaitingCardPreferences {
    guard let data = defaults.data(forKey: Self.defaultsKey),
          let decoded = try? JSONDecoder().decode(WaitingCardPreferences.self, from: data)
    else { return .standard }
    return decoded
  }
  public func write(_ preferences: WaitingCardPreferences) {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    guard let data = try? encoder.encode(preferences) else { return }
    defaults.set(data, forKey: Self.defaultsKey)
  }
  @discardableResult
  public func update(_ body: (inout WaitingCardPreferences) -> Void) -> WaitingCardPreferences {
    var preferences = read()
    body(&preferences)
    write(preferences)
    return preferences
  }
}

public struct WaitingCardOpener: Equatable, Sendable {
  public enum Kind: String, Sendable, CaseIterable {
    case approval, question
  }
  public struct Card: Hashable, Sendable {
    public let kind: Kind
    public let name: String
    public init(_ kind: Kind, _ name: String) { self.kind = kind; self.name = name }
    public var id: String { kind.rawValue + ":" + name }
  }
  public private(set) var opened: Set<Card>
  public init(opened: Set<Card> = []) { self.opened = opened }
  public mutating func arrival(
    approval: String?,
    questions: [String],
    opening: WaitingCardPreferences.Opening
  ) -> Card? {
    guard opening == .onArrival else { return nil }
    if let approval {
      let card = Card(.approval, approval)
      if opened.insert(card).inserted { return card }
    }
    for key in questions {
      let card = Card(.question, key)
      if opened.insert(card).inserted { return card }
    }
    return nil
  }
  public mutating func note(_ card: Card) { opened.insert(card) }
  public mutating func dismiss(_ card: Card) { opened.insert(card) }
  public func hasOpened(_ card: Card) -> Bool { opened.contains(card) }
}
