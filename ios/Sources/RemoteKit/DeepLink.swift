import Foundation

public enum DeepLink: Equatable, Sendable {
  case root
  case session(id: String)
  case new(workspace: String?, preset: String?)
  case answer(sessionID: String, key: String)
  case send(draft: String)
  case running(focus: String?)
  public static let scheme = "whale"
  public static let maximumIdentifierLength = 200
}

public enum DeepLinkError: Error, Equatable, Sendable {
  case notWhale
  case malformedURL(String)
  case unknownRoute(String)
  case missingParameter(String)
  case invalidParameter(field: String, value: String)
  case duplicateParameter(String)
  case unsupportedForm(String)
  case mismatchedKey(session: String, key: String)
}

extension DeepLink {
  public static func parse(_ url: URL) throws -> DeepLink {
    guard url.scheme?.lowercased() == scheme else { throw DeepLinkError.notWhale }
    guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
      throw DeepLinkError.unknownRoute(url.absoluteString)
    }
    let segments = components.path
      .split(separator: "/", omittingEmptySubsequences: true)
      .map(String.init)
    let parameters = DeepLinkParameters(components.queryItems ?? [])
    let host = components.host ?? ""
    guard !host.isEmpty else {
      guard segments.isEmpty else { throw DeepLinkError.unknownRoute(url.absoluteString) }
      return .root
    }
    switch host.lowercased() {
    case "session":
      guard segments.count <= 1 else { throw DeepLinkError.unsupportedForm(components.path) }
      guard let raw = segments.first else { throw DeepLinkError.missingParameter("id") }
      return .session(id: try identifier(raw, field: "id", allowsSlash: false))
    case "new":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      return .new(
        workspace: try parameters.optionalIdentifier("workspace"),
        preset: try parameters.optionalIdentifier("preset"))
    case "answer":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      let session = try identifier(try parameters.required("session"),
                                   field: "session", allowsSlash: false)
      let key = try identifier(try parameters.required("key"), field: "key", allowsSlash: true)
      guard let separator = key.firstIndex(of: "/"), String(key[key.startIndex..<separator]) == session else {
        throw DeepLinkError.mismatchedKey(session: session, key: key)
      }
      return .answer(sessionID: session, key: key)
    case "send":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      return .send(draft: try identifier(
        try parameters.required("draft"), field: "draft", allowsSlash: false))
    case "running":
      guard segments.isEmpty else { throw DeepLinkError.unsupportedForm(components.path) }
      return .running(focus: try parameters.optionalIdentifier("focus"))
    default: throw DeepLinkError.unknownRoute(host)
    }
  }
  public static func parse(_ text: String) throws -> DeepLink {
    guard let url = URL(string: text) else { throw DeepLinkError.malformedURL(text) }
    return try parse(url)
  }
  static func identifier(_ raw: String, field: String, allowsSlash: Bool) throws -> String {
    guard !raw.isEmpty else { throw DeepLinkError.missingParameter(field) }
    let rejected = raw.count > maximumIdentifierLength
      || raw.unicodeScalars.contains { scalar in
        CharacterSet.controlCharacters.contains(scalar)
          || CharacterSet.whitespacesAndNewlines.contains(scalar)
          || (scalar == "/" && !allowsSlash)
      }
    guard !rejected else { throw DeepLinkError.invalidParameter(field: field, value: raw) }
    return raw
  }
}

private struct DeepLinkParameters {
  private let values: [String: [String]]
  init(_ items: [URLQueryItem]) {
    var collected: [String: [String]] = [:]
    for item in items { collected[item.name.lowercased(), default: []].append(item.value ?? "") }
    values = collected
  }
  func required(_ name: String) throws -> String {
    guard let value = try optional(name) else { throw DeepLinkError.missingParameter(name) }
    return value
  }
  func optionalIdentifier(_ name: String) throws -> String? {
    guard let value = try optional(name) else { return nil }
    if value.isEmpty { return nil }
    return try DeepLink.identifier(value, field: name, allowsSlash: false)
  }
  private func optional(_ name: String) throws -> String? {
    guard let all = values[name] else { return nil }
    guard all.count == 1 else { throw DeepLinkError.duplicateParameter(name) }
    return all[0]
  }
}
