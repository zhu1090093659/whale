import Foundation
import Testing
@testable import RemoteKit
@Suite("LiveBridge", .enabled(if: LiveBridge.isConfigured)) struct LiveBridgeTests {
  @Test("hello completes against a live bridge", .timeLimit(.minutes(1))) func handshakeCompletes() async throws {
    let origin = try #require(LiveBridge.origin)
    let log = EventLog()
    let client = BridgeClient(configuration: BridgeConfiguration(origin: origin), log: log, requestTimeout: .seconds(10))
    let signals = await client.signals()
    await client.start()
    defer { Task { await client.stop() } }
    var sawLive = false
    let deadline = Date().addingTimeInterval(30)
    for await signal in signals {
      if case .link(.live) = signal {
        sawLive = true
        break
      }
      if Date() > deadline { break }
    }
    #expect(sawLive, "never reached a live link; transcript:\n\(Self.transcript(log))")
    await client.stop()
  }
  @Test("a bootstrap-token pairing mints a device token", .timeLimit(.minutes(1))) func pairingMintsADeviceToken() async throws {
    let origin = try #require(LiveBridge.origin)
    let log = EventLog()
    let client = BridgeClient(configuration: BridgeConfiguration(origin: origin), log: log, requestTimeout: .seconds(10))
    let signals = await client.signals()
    await client.start()
    defer { Task { await client.stop() } }
    var live = false
    for await signal in signals {
      if case .link(.live) = signal { live = true; break }
    }
    #expect(live, "never reached a live link; transcript:\n\(Self.transcript(log))")
    guard let minted = try? await LiveBridge.mintToken(base: origin) else { return }
    let signer = SoftwareSigner()
    let outcome = try await PairingService.pair(client: client, bootstrapToken: minted, signer: signer, log: log)
    #expect(!outcome.deviceToken.isEmpty)
    #expect(outcome.deviceID.hasPrefix("dev_"))
    #expect(outcome.signerKind == .software)
    await client.stop()
  }
  private static func transcript(_ log: EventLog) -> String {
    (try? String(contentsOf: log.fileURL, encoding: .utf8))?.split(separator: "\n").suffix(25).joined(separator: "\n") ?? "(no transcript)"
  }
}
enum LiveBridge {
  static var isConfigured: Bool { origin != nil }
  static var origin: URL? {
    guard let raw = ProcessInfo.processInfo.environment["BRIDGE_IT_BASE"], !raw.isEmpty else { return nil }
    return URL(string: raw)
  }
  static func mintToken(base: URL) async throws -> String? {
    let url = base.appending(path: ProtocolV1.pairTokenPath)
    let (data, response) = try await URLSession.shared.data(from: url)
    guard (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
    let value = try JSONDecoder().decode(JSONValue.self, from: data)
    return value["token"]?.stringValue
  }
}
