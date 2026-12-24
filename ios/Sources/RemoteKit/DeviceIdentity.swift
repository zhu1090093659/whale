import CryptoKit
import Foundation
import Security

public enum Base64URL {
  public static func encode(_ data: Data) -> String {
    data.base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
  }
  public static func decode(_ text: String) -> Data? {
    guard !text.isEmpty else { return nil }
    var padded = text
      .replacingOccurrences(of: "-", with: "+")
      .replacingOccurrences(of: "_", with: "/")
    while padded.count % 4 != 0 { padded += "=" }
    guard let data = Data(base64Encoded: padded) else { return nil }
    return encode(data) == text ? data : nil
  }
}

public enum DeviceSignerKind: String, Sendable, Equatable {
  case secureEnclave = "secure-enclave"
  case software
  public var displayName: String {
    switch self {
    case .secureEnclave: return "Secure Enclave P-256"
    case .software: return "software P-256 (no Secure Enclave here)"
    }
  }
}

public protocol DeviceSigner: Sendable {
  var kind: DeviceSignerKind { get }
  func publicKeySPKI() throws -> Data
  func sign(_ message: Data) throws -> Data
}

public enum DeviceIdentityError: Error, Sendable, LocalizedError {
  case secureEnclaveUnavailable
  case keyCreationFailed(String)
  case keyLoadFailed(String)
  public var errorDescription: String? {
    switch self {
    case .secureEnclaveUnavailable: "this device has no Secure Enclave"
    case .keyCreationFailed(let detail): "could not create the device key: \(detail)"
    case .keyLoadFailed(let detail): "could not load the device key: \(detail)"
    }
  }
}

public struct SoftwareSigner: DeviceSigner {
  private let key: P256.Signing.PrivateKey
  public init(key: P256.Signing.PrivateKey) { self.key = key }
  public init() { self.key = P256.Signing.PrivateKey() }
  public init(rawRepresentation: Data) throws {
    do {
      self.key = try P256.Signing.PrivateKey(rawRepresentation: rawRepresentation)
    } catch { throw DeviceIdentityError.keyLoadFailed(error.localizedDescription) }
  }
  public var kind: DeviceSignerKind { .software }
  public var rawRepresentation: Data { key.rawRepresentation }
  public func publicKeySPKI() throws -> Data { key.publicKey.derRepresentation }
  public func sign(_ message: Data) throws -> Data { try key.signature(for: message).rawRepresentation }
}

#if canImport(Security) && !os(macOS)
public struct SecureEnclaveSigner: DeviceSigner {
  private let key: SecureEnclave.P256.Signing.PrivateKey
  public static var isAvailable: Bool { SecureEnclave.isAvailable }
  public init(key: SecureEnclave.P256.Signing.PrivateKey) { self.key = key }
  public init(requireUserPresence: Bool = true) throws {
    guard SecureEnclave.isAvailable else { throw DeviceIdentityError.secureEnclaveUnavailable }
    var flags: SecAccessControlCreateFlags = [.privateKeyUsage]
    if requireUserPresence { flags.insert(.userPresence) }
    var error: Unmanaged<CFError>?
    guard let access = SecAccessControlCreateWithFlags(
      nil,
      kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
      flags,
      &error
    ) else {
      throw DeviceIdentityError.keyCreationFailed(
        error?.takeRetainedValue().localizedDescription ?? "SecAccessControlCreateWithFlags failed"
      )
    }
    do {
      self.key = try SecureEnclave.P256.Signing.PrivateKey(accessControl: access)
    } catch { throw DeviceIdentityError.keyCreationFailed(error.localizedDescription) }
  }
  public init(dataRepresentation: Data) throws {
    do {
      self.key = try SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: dataRepresentation)
    } catch { throw DeviceIdentityError.keyLoadFailed(error.localizedDescription) }
  }
  public var kind: DeviceSignerKind { .secureEnclave }
  public var keyBlob: Data { key.dataRepresentation }
  public func publicKeySPKI() throws -> Data { key.publicKey.derRepresentation }
  public func sign(_ message: Data) throws -> Data { try key.signature(for: message).rawRepresentation }
}
#endif

public enum DeviceIdentity {
  public static let keyAccount = "device-signing-key"
  public static func loadOrCreate(store: SecretStore, log: EventLog) throws -> any DeviceSigner {
    if let blob = try store.load(account: keyAccount),
       let record = try? JSONDecoder().decode(StoredKey.self, from: blob) {
      guard let material = Base64URL.decode(record.material) else {
        log.write("PAIR", "stored key record is not decodable base64url; will re-create")
        return try create(store: store, log: log)
      }
      switch record.kind {
      case DeviceSignerKind.secureEnclave.rawValue:
        #if canImport(Security) && !os(macOS)
        if let signer = try? SecureEnclaveSigner(dataRepresentation: material) {
          log.write("PAIR", "device key loaded (secure-enclave)")
          return signer
        }
        #endif
        log.write("PAIR", "stored enclave key is unusable on this device; will re-create")
      case DeviceSignerKind.software.rawValue:
        if let signer = try? SoftwareSigner(rawRepresentation: material) {
          log.write("PAIR", "device key loaded (software)")
          return signer
        }
        log.write("PAIR", "stored software key is unusable; will re-create")
      default: log.write("PAIR", "stored key record has an unknown kind; will re-create")
      }
    }
    return try create(store: store, log: log)
  }
  private static func create(store: SecretStore, log: EventLog) throws -> any DeviceSigner {
    #if canImport(Security) && !os(macOS)
    if SecureEnclaveSigner.isAvailable {
      do {
        let signer = try SecureEnclaveSigner()
        let record = StoredKey(kind: signer.kind.rawValue, material: Base64URL.encode(signer.keyBlob))
        try store.save(try encode(record), account: keyAccount, accessible: SecretStore.keyAccessibility)
        log.write("PAIR", "device key created (secure-enclave, user presence required)")
        return signer
      } catch {
        log.write("PAIR", "secure enclave key unavailable (\(error.localizedDescription)); falling back to software")
      }
    } else { log.write("PAIR", "no secure enclave on this device; using a software P-256 key") }
    #else
    log.write("PAIR", "secure enclave is not available on this platform; using a software P-256 key")
    #endif
    let signer = SoftwareSigner()
    let record = StoredKey(kind: signer.kind.rawValue, material: Base64URL.encode(signer.rawRepresentation))
    try store.save(try encode(record), account: keyAccount, accessible: SecretStore.keyAccessibility)
    log.write("PAIR", "device key created (software)")
    return signer
  }
  private struct StoredKey: Codable {
    let kind: String
    let material: String
  }
  private static func encode(_ record: StoredKey) throws -> Data { try JSONEncoder().encode(record) }
}
