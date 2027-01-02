import Foundation
import Testing
@testable import RemoteKit
private let placeholder = """
<path>/Users/zcl/code/work/team-site/.taste-skill/inspect/desktop-page-01.jpg</path>
<type>image</type>
<content>
image/jpeg image, 1600x1000 px, 93031 bytes
</content>
"""
@Suite("offloaded images") struct OffloadedImageTests {
  @Test("an offloaded image becomes a card, never markup") func imageBecomesCard() {
    let segments = OffloadedImages.segments(of: placeholder)
    #expect(segments.count == 1)
    guard case .image(let image) = segments[0] else {
      Issue.record("expected one image segment")
      return
    }
    #expect(image.fileName == "desktop-page-01.jpg")
    #expect(image.mediaType == "image/jpeg")
    #expect(image.width == 1600)
    #expect(image.height == 1000)
    #expect(image.byteCount == 93031)
    #expect(image.detailText == "1600 x 1000 · 93 KB")
    #expect(image.directory == "/Users/zcl/code/work/team-site/.taste-skill/inspect")
  }
  @Test("prose around an offloaded image keeps its own segment") func proseSurvives() {
    let body = "Before.\n\n\(placeholder)\n\nAfter."
    let segments = OffloadedImages.segments(of: body)
    #expect(segments.count == 3)
    #expect(segments[0] == .text("Before."))
    if case .image = segments[1] {} else { Issue.record("middle segment is not the image") }
    #expect(segments[2] == .text("After."))
  }
  @Test("a file placeholder is left alone because its content is the payload") func fileStaysText() {
    let body = """
    <path>/tmp/index.html</path>
    <type>file</type>
    <content>
    1: <!DOCTYPE html>
    2: <html lang="zh-CN">
    </content>
    """
    #expect(OffloadedImages.segments(of: body) == [.text(body)])
  }
  @Test("ordinary prose is untouched") func proseOnly() { #expect(OffloadedImages.segments(of: "ship it") == [.text("ship it")]) }
  @Test("marker detection agrees with a plain search") func markerAgrees() {
    let samples = [
      "", "ship it", "<type>image</type>", "a<type>image</type>b", "<type>image",
      "<type>file</type>", String(repeating: "x", count: 64) + "<type>image</type>",
      String(repeating: "思", count: 32) + "<type>image</type>",
    ]
    for sample in samples {
      #expect(OffloadedImages.mentionsImage(sample) == sample.contains("<type>image</type>"))
    }
  }
  @Test("a placeholder missing its facts still names the file") func emptyFacts() {
    let body = """
    <path>/tmp/shot.png</path>
    <type>image</type>
    <content>
    </content>
    """
    let segments = OffloadedImages.segments(of: body)
    guard case .image(let image) = segments.first else {
      Issue.record("expected an image segment")
      return
    }
    #expect(image.fileName == "shot.png")
    #expect(image.detailText.isEmpty)
  }
  @Test("sizes cross into the unit a person reads") func sizeUnits() {
    #expect(OffloadedImage(path: "/a.jpg", mediaType: nil, width: nil, height: nil, byteCount: 512).sizeText == "512 B")
    #expect(OffloadedImage(path: "/a.jpg", mediaType: nil, width: nil, height: nil, byteCount: 93031).sizeText == "93 KB")
    #expect(OffloadedImage(path: "/a.jpg", mediaType: nil, width: nil, height: nil, byteCount: 2_400_000).sizeText == "2.4 MB")
  }
}
