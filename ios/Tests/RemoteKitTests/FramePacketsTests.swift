import Foundation
import Testing
@testable import RemoteKit

@Suite("Frame packets") struct FramePacketsTests {
  private func quoted(_ value: String) throws -> String {
    let data = try JSONSerialization.data(withJSONObject: [value])
    let array = String(decoding: data, as: UTF8.self)
    return String(array.dropFirst().dropLast())
  }

  private func wrapper(encoding: String, id: String = "abcdefgh", index: Int, total: Int, data: String) throws -> String {
    "{\"t\":\"pkt\",\"v\":1,\"e\":\"\(encoding)\",\"id\":\"\(id)\",\"i\":\(index),\"n\":\(total),\"d\":\(try quoted(data))}"
  }

  @Test("a large compressed JSON frame is reassembled before ordinary decoding")
  func compressedFrameRoundTrip() throws {
    let text = #"{"t":"res","id":1,"ok":true,"r":{"text":""# + String(repeating: "same-shape ", count: 20_000) + #""}}"#
    let compressed = try (Data(text.utf8) as NSData).compressed(using: .zlib) as Data
    let packet = try wrapper(encoding: "deflate", index: 0, total: 1, data: Base64URL.encode(compressed))
    #expect(try FramePacketAssembler().accept(packet) == text)
  }

  @Test("ordered raw packets keep exact content and an incomplete or out-of-order sequence is rejected")
  func rawPacketsAndBounds() throws {
    let text = #"{"t":"res","id":2,"ok":true,"r":""# + String(repeating: "字𠀀", count: 70_000) + #""}"#
    let scalars = Array(text.unicodeScalars)
    let middle = scalars.count / 2
    let first = String(String.UnicodeScalarView(scalars[..<middle]))
    let second = String(String.UnicodeScalarView(scalars[middle...]))
    let a = try wrapper(encoding: "raw", index: 0, total: 2, data: first)
    let b = try wrapper(encoding: "raw", index: 1, total: 2, data: second)
    let receiver = FramePacketAssembler()
    #expect(try receiver.accept(a) == nil)
    receiver.reset()
    #expect(throws: FramePacketError.self) { _ = try receiver.accept(b) }
    receiver.reset()
    #expect(try receiver.accept(a) == nil)
    #expect(try receiver.accept(b) == text)
    #expect(try receiver.accept(#"{"t":"res","id":3,"ok":true,"r":{}}"#) == #"{"t":"res","id":3,"ok":true,"r":{}}"#)
  }

  @Test("a compressed packet emitted by the Node host decodes in the iOS assembler")
  func hostPacketVector() throws {
    let original = #"{"t":"res","id":9,"ok":true,"r":{"text":""# + String(repeating: "跨端压缩验证 ", count: 200) + #""}}"#
    let packet = #"{"t":"pkt","v":1,"e":"deflate","id":"jnFFFY4OS5M","i":0,"n":1,"d":"7cq7CYAwFAXQVeTWWcA3jynEQohPEEIKa8U5_BQpbVxHErcQxxBuezgeCoGzHQzqClIatA1EXW8NHMRD7fCVfK7piPcypWt79jnHsSCRSCQSiUQikUgkEuk3hBBe"}"#
    #expect(try FramePacketAssembler().accept(packet) == original)
  }

  @Test("user runtime hello advertises packet framing when offered")
  func helloDeclaresPackets() throws {
    #expect(FramePacketAssembler.capability == "frame.packet.v1")
    #expect(ProtocolV1.framePacketCapability == "frame.packet.v1")
    let hello = try Envelope.request(id: 1, method: ProtocolV1.Method.hello,
      payload: ProtocolV1.helloPayload(capabilities: ProtocolV1.clientCapabilities + [ProtocolV1.framePacketCapability]))
    #expect(hello.contains("\"frame.packet.v1\""))
  }
}
