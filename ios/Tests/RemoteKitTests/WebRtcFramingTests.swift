import Foundation
import Testing
@testable import RemoteKit

@Suite("WebRTC W1 framing") struct WebRtcFramingTests {
  @Test func roundTripsShortUtf8AndLargeMessages() {
    for text in ["W1.small.1.x", "W1.中文.1." + String(repeating: "汉字", count: 25_000),
                 "W1.large.1." + String(repeating: "a", count: 180_123)] {
      let frames = WebRtcWire.encode(text)
      #expect(!frames.isEmpty)
      var receiver = WebRtcFrameAssembler()
      var result: String?
      for frame in frames { result = receiver.accept(frame) ?? result }
      #expect(result == text)
      #expect(!receiver.broken)
    }
  }

  @Test func rejectsMalformedFramesUntilReset() {
    var receiver = WebRtcFrameAssembler()
    var result = receiver.accept(Data([2, 65]))
    #expect(result == nil)
    result = receiver.accept(Data([1, 65]))
    #expect(result == nil)
    result = receiver.accept(Data([0, 66]))
    #expect(result == nil)
    #expect(receiver.broken)
    receiver.reset()
    #expect(receiver.accept(Data([0, 66])) == "B")
  }

  @Test func boundsUnfinishedAndRejectsInvalidUtf8() {
    var receiver = WebRtcFrameAssembler()
    var partial = Data([1])
    partial.append(Data(repeating: 65, count: WebRtcWire.chunkBytes))
    for _ in 0..<180 { _ = receiver.accept(partial) }
    #expect(receiver.broken)
    receiver.reset()
    let result = receiver.accept(Data([0, 0xc3, 0x28]))
    #expect(result == nil)
    #expect(receiver.broken)
  }

  @Test func defaultPublicStunPoolIsDistinctAndIncludesExpandedProviders() {
    let servers = AutoDirectConfig.defaultStunServers
    #expect(servers.count == 12)
    #expect(Set(servers.map { "\($0.host):\($0.port)" }).count == servers.count)
    #expect(servers.contains { $0.host == "stun.nextcloud.com" && $0.port == 443 })
    #expect(servers.contains { $0.host == "stun.douyucdn.cn" && $0.port == 18000 })
    #expect(servers.contains { $0.host == "stun.chat.bilibili.com" && $0.port == 3478 })
  }
}
