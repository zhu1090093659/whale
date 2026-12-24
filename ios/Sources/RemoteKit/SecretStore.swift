import Foundation
import Security

public struct SecretStoreError: Error, Sendable, LocalizedError {
  public let operation: String
  public let status: OSStatus
  public var errorDescription: String? {
    let detail = SecCopyErrorMessageString(status, nil) as String? ?? "unknown"
    return "\(operation) failed: OSStatus \(status) (\(detail))"
  }
}

public struct SecretStore: Sendable {
  public let service: String
  public init(service: String) { self.service = service }
  public static var tokenAccessibility: CFString { kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly }
  public static var keyAccessibility: CFString { kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly }
  private func baseQuery(account: String, synchronizable: Bool = false) -> [String: Any] {
    var query: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
      kSecAttrAccount as String: account, kSecUseDataProtectionKeychain as String: true,
    ]
    if synchronizable { query[kSecAttrSynchronizable as String] = kSecAttrSynchronizableAny }
    return query
  }
  public func save(_ data: Data, account: String, accessible: CFString = SecretStore.tokenAccessibility) throws {
    try save(data, account: account, accessible: accessible, synchronizable: false)
  }
  func save(_ data: Data, account: String, accessible: CFString, synchronizable: Bool) throws {
    guard !data.isEmpty else { try delete(account: account, synchronizable: synchronizable); return }
    try delete(account: account, synchronizable: synchronizable)
    var query = baseQuery(account: account)
    query[kSecValueData as String] = data
    query[kSecAttrAccessible as String] = accessible
    if synchronizable { query[kSecAttrSynchronizable as String] = true }
    let status = SecItemAdd(query as CFDictionary, nil)
    guard status == errSecSuccess else { throw SecretStoreError(operation: "SecItemAdd(\(account))", status: status) }
  }
  public func save(_ value: String, account: String, accessible: CFString = SecretStore.tokenAccessibility) throws {
    try save(Data(value.utf8), account: account, accessible: accessible)
  }
  public func load(account: String) throws -> Data? {
    try load(account: account, synchronizable: false, dropEmpty: true)
  }
  func load(account: String, synchronizable: Bool, dropEmpty: Bool = true) throws -> Data? {
    var query = baseQuery(account: account, synchronizable: synchronizable)
    query[kSecReturnData as String] = true
    query[kSecMatchLimit as String] = kSecMatchLimitOne
    var item: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &item)
    if status == errSecItemNotFound { return nil }
    guard status == errSecSuccess else { throw SecretStoreError(operation: "SecItemCopyMatching(\(account))", status: status) }
    guard let data = item as? Data, (!dropEmpty || !data.isEmpty) else { return nil }
    return data
  }
  public func loadString(account: String) throws -> String? {
    guard let data = try load(account: account) else { return nil }
    let value = String(decoding: data, as: UTF8.self)
    return value.isEmpty ? nil : value
  }
  public func delete(account: String) throws { try delete(account: account, synchronizable: false) }
  func delete(account: String, synchronizable: Bool) throws {
    let status = SecItemDelete(baseQuery(account: account, synchronizable: synchronizable) as CFDictionary)
    guard status == errSecSuccess || status == errSecItemNotFound else {
      throw SecretStoreError(operation: "SecItemDelete(\(account))", status: status)
    }
  }
}

extension SecretStore {
  public static let deviceTokenAccount = "device-token"
  public static let deviceIDAccount = "device-id"
  public static let appService = "dev.dsh.Whale"
}
