import Foundation
import Testing
@testable import RemoteKit
private func probeIsOnMainThread() -> Bool { Thread.isMainThread }
private func largeBaseline(entryCount: Int = 1_280, textBytes: Int = 4_096) -> JSONValue {
  var entries: [JSONValue] = []
  entries.reserveCapacity(entryCount)
  for index in 0..<entryCount {
    let suffix = String(index)
    let body = String(repeating: "x", count: textBytes - suffix.utf8.count) + suffix
    let text = JSONValue.object(["content": .array([.object(["type": .string("text"), "text": .string(body)])])])
    let type: String
    let data: JSONValue
    switch index % 4 {
    case 0:
      type = "user/message"
      data = text
    case 1:
      type = "tool/result"
      data = .object(["isError": .bool(false), "name": .string("read"), "message": text])
    case 2:
      type = "assistant/message"
      data = text
    default:
      type = "system/message"
      data = text
    }
    entries.append(.object(["seq": .int(index + 1), "type": .string(type), "data": data]))
  }
  return .object(["lastSeq": .int(4_096), "turns": .array([.object(["entries": .array(entries)])])])
}
@Suite("Off-main projection") struct ProjectionTests { @MainActor
  @Test("work handed to the off-main hop runs off the main thread, even when asked for from the main actor") func theHopLeavesTheMainThread() async {
    #expect(probeIsOnMainThread())
    let ranOnMainThread = await SessionStore.offMainActor { probeIsOnMainThread() }
    #expect(ranOnMainThread == false)
  }
  @Test("a five-megabyte baseline renders into the right rows, in order") func rendersALargeBaseline() async {
    let entryCount = 1_280
    let textBytes = 4_096
    #expect(entryCount * textBytes == 5 * 1024 * 1024)
    let rendered = await SessionStore.renderOffMainActor(largeBaseline(entryCount: entryCount, textBytes: textBytes))
    #expect(rendered.lastSeq == 4_096)
    #expect(rendered.items.count == entryCount * 3 / 4)
    #expect(rendered.unknownTypes == ["system/message"])
    let expected: [TranscriptItem.Kind] = (0..<(entryCount * 3 / 4)).map { index in
      switch index % 3 {
      case 0: .user
      case 1: .toolResult
      default: .assistant
      }
    }
    #expect(rendered.items.map(\.kind) == expected)
    #expect(rendered.items[1].text.utf8.count == textBytes)
    #expect(rendered.items[1].header.isEmpty)
    #expect(rendered.items[1].isError == false)
    #expect(rendered.items.last?.text.utf8.count == textBytes)
    let renderedBytes = rendered.items.reduce(0) { $0 + $1.text.utf8.count }
    #expect(renderedBytes == (entryCount * 3 / 4) * textBytes)
    #expect(rendered.items.count == Set(rendered.items.map(\.text)).count)
  }
}
