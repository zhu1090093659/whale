import CoreGraphics
import Foundation
import SwiftUI
import Testing
@testable import RemoteKit
@Suite("whale mark & badge") struct WhaleMarkTests {
  private func sample(_ curves: [WhaleMarkGeometry.CubicCurve], steps: Int = 32) -> [CGPoint] {
    curves.flatMap { curve in
      (0...steps).map { step -> CGPoint in
        let t = CGFloat(step) / CGFloat(steps), u = 1 - t
        let a = u * u * u, b = 3 * u * u * t, c = 3 * u * t * t, d = t * t * t
        return CGPoint(x: a * curve.start.x + b * curve.control1.x + c * curve.control2.x + d * curve.end.x, y: a * curve.start.y + b * curve.control1.y + c * curve.control2.y + d * curve.end.y)
      }
    }
  }
  private func signedArea(_ pts: [CGPoint]) -> CGFloat {
    pts.indices.reduce(0) { acc, i in let a = pts[i], b = pts[(i + 1) % pts.count]; return acc + a.x * b.y - b.x * a.y } / 2
  }
  private func contains(_ p: CGPoint, in poly: [CGPoint]) -> Bool {
    var inside = false, prev = poly[poly.count - 1]
    for cur in poly {
      if (cur.y > p.y) != (prev.y > p.y), p.x < cur.x + (prev.x - cur.x) * (p.y - cur.y) / (prev.y - cur.y) { inside.toggle() }
      prev = cur
    }
    return inside
  }
  private func moveCount(_ path: Path) -> Int { var n = 0; path.forEach { if case .move = $0 { n += 1 } }; return n }
  @Test func geometryBoundsWindingEyeAndSizing() {
    let body = sample(WhaleMarkGeometry.body), fluke = sample(WhaleMarkGeometry.fluke), eyePts = WhaleMarkGeometry.eyeOutline(steps: 64)
    for p in body + fluke { #expect(p.x >= -0.0001 && p.x <= 1.0001 && p.y >= -0.0001 && p.y <= 1.0001) }
    for p in eyePts { #expect(p.x >= 0 && p.x <= 1 && p.y >= 0 && p.y <= 1 && contains(p, in: body)) }
    let xs = (body + fluke).map(\.x), ys = (body + fluke).map(\.y), top = ys.min() ?? 0, bot = ys.max() ?? 0
    #expect(((xs.min() ?? 0) <= 0.001, (xs.max() ?? 0) >= 0.999, abs(top - (1 - bot)) < 0.002, abs((bot - top) - WhaleMarkGeometry.inkHeight) < 0.002, WhaleMarkGeometry.inkHeight > 0.35 && WhaleMarkGeometry.inkHeight < 0.5) == (true, true, true, true, true))
    for loop in [WhaleMarkGeometry.body, WhaleMarkGeometry.fluke] {
      #expect(loop.count >= 3)
      for (i, c) in loop.enumerated() where i > 0 { #expect(c.start == loop[i - 1].end) }
      if let f = loop.first, let l = loop.last { #expect(hypot(f.start.x - l.end.x, f.start.y - l.end.y) < 0.12) }
    }
    #expect((signedArea(body) > 0, signedArea(fluke) > 0, signedArea(eyePts) < 0) == (true, true, true))
    let eye = WhaleMarkGeometry.eye
    #expect((eye.centre.x < 0.2, (body.map { hypot($0.x - eye.centre.x, $0.y - eye.centre.y) }.min() ?? 0) > eye.radius) == (true, true))
    #expect((WhaleMarkGeometry.showsEye(atPoints: 13), WhaleMarkGeometry.showsEye(atPoints: 14), WhaleMarkGeometry.showsEye(atPoints: 15.99), WhaleMarkGeometry.showsEye(atPoints: 16), WhaleMarkGeometry.showsEye(atPoints: 17)) == (false, false, false, true, true))
    #expect((moveCount(WhaleMarkShape().path(in: CGRect(x: 0, y: 0, width: 13, height: 13))), moveCount(WhaleMarkShape().path(in: CGRect(x: 0, y: 0, width: 17, height: 17)))) == (2, 3))
    for pt in [CGFloat(13), 14, 16, 17] {
      let path = WhaleMarkShape().path(in: CGRect(x: 0, y: 0, width: pt, height: pt)), b = path.boundingRect
      #expect((!path.isEmpty, b.width >= pt * 0.95 && b.width <= pt * 1.05, b.height >= pt * 0.3 && b.height <= pt * 0.5) == (true, true, true))
    }
    #expect((WhaleMarkShape().path(in: .zero).isEmpty, WhaleMarkShape().path(in: CGRect(x: 0, y: 0, width: 0, height: 17)).isEmpty) == (true, true))
  }
  @Test func badgeCropAndCommittedAssetScales() throws {
    let crop = WhaleBadge.faceCropInSource
    #expect((abs(crop.width - crop.height) < 0.0001, crop.minX >= 0 && crop.minY >= 0 && crop.maxX <= 1 && crop.maxY <= 1, crop.width >= 0.3 && crop.width <= 0.8) == (true, true, true))
    let set = URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().appending(path: "Widgets/Assets.xcassets/\(WhaleBadge.assetName).imageset")
    var isDir: ObjCBool = false
    try #require(FileManager.default.fileExists(atPath: set.path, isDirectory: &isDir) && isDir.boolValue)
    let json = try #require(try JSONSerialization.jsonObject(with: try Data(contentsOf: set.appending(path: "Contents.json"))) as? [String: Any])
    let images = try #require(json["images"] as? [[String: Any]])
    let expected = ["1x": 17, "2x": 34, "3x": 51]; var scales: [String: Int] = [:]
    for img in images {
      let scale = try #require(img["scale"] as? String), file = try #require(img["filename"] as? String), want = try #require(expected[scale])
      let data = try Data(contentsOf: set.appending(path: file))
      try #require(data.count > 33 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47)
      let be: (Int) -> Int = { (Int(data[$0]) << 24) | (Int(data[$0 + 1]) << 16) | (Int(data[$0 + 2]) << 8) | Int(data[$0 + 3]) }
      #expect((be(16), be(20), data[25]) == (want, want, 2)); scales[scale] = want
    }
    #expect(scales.count == expected.count)
  }
}
