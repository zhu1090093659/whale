import Foundation
import Testing
@testable import RemoteKit
@Suite("Retry loop", .serialized) struct RetryLoopTests {
  private actor LoopTape {
    private var dialled: [BridgeAddressRole] = []
    private var states: [LinkState] = []
    private var consumer: Task<Void, Never>?
    func record(_ signals: AsyncStream<BridgeSignal>) {
      consumer = Task {
        for await signal in signals {
          switch signal {
          case .dialling(_, let role): dialled.append(role)
          case .link(let state): states.append(state)
          default: break
          }
        }
      }
    }
    func roles() -> [BridgeAddressRole] { dialled }
    func dialCount() -> Int { dialled.count }
    func saw(_ match: @Sendable (LinkState) -> Bool) -> Bool { states.contains(where: match) }
    func stop() {
      consumer?.cancel()
      consumer = nil
    }
  }
  private func waitUntil(timeout: Duration = .seconds(10), _ condition: @Sendable () async -> Bool) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while ContinuousClock.now < deadline {
      if await condition() { return true }
      try? await Task.sleep(for: .milliseconds(5))
    }
    return await condition()
  }
  private func closedPort(_ port: Int) -> URL { URL(string: "ws://127.0.0.1:\(port)")! }
  @Test("both addresses failing tries direct LAN first and the relay last") func theLoopAlternatesAddresses() async {
    let client = BridgeClient(configuration: BridgeConfiguration(origin: closedPort(1), lanOrigin: closedPort(2), dialTimeout: .milliseconds(400)), log: EventLog(), policy: ReconnectPolicy(baseDelay: .milliseconds(1), maximumDelay: .milliseconds(1), jitterFraction: 0, maximumAttempts: 4))
    let tape = LoopTape()
    await tape.record(await client.signals())
    await client.start()
    defer { Task { await client.stop() } }
    let reachedFifthDial = await waitUntil { await tape.dialCount() >= 5 }
    #expect(reachedFifthDial)
    let roles = await tape.roles()
    #expect(Array(roles.prefix(5)) == [.lan, .relay, .lan, .relay, .lan])
    await tape.stop()
  }
  @Test("a retry after the loop gave up dials again") func retryAfterGiveUpDials() async {
    let client = BridgeClient(configuration: BridgeConfiguration(origin: closedPort(1), dialTimeout: .milliseconds(400)), log: EventLog(), policy: ReconnectPolicy(baseDelay: .milliseconds(1), maximumDelay: .milliseconds(1), jitterFraction: 0, maximumAttempts: 1))
    let tape = LoopTape()
    await tape.record(await client.signals())
    await client.start()
    defer { Task { await client.stop() } }
    let gaveUp = await waitUntil {
      await tape.saw { state in
        if case .failed = state { return true }
        return false
      }
    }
    #expect(gaveUp)
    let beforeRetry = await tape.dialCount()
    #expect(beforeRetry >= 2)
    await client.reconnectNow(reason: "user")
    let dialledAgain = await waitUntil { await tape.dialCount() > beforeRetry }
    #expect(dialledAgain)
    await tape.stop()
  }
}
