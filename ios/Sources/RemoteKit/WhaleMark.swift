import CoreGraphics
import SwiftUI

public enum WhaleMarkGeometry {
  public struct CubicCurve: Sendable, Equatable {
    public let start: CGPoint
    public let control1: CGPoint
    public let control2: CGPoint
    public let end: CGPoint
    public init(start: CGPoint, control1: CGPoint, control2: CGPoint, end: CGPoint) {
      self.start = start; self.control1 = control1; self.control2 = control2; self.end = end
    }
  }
  public struct Dot: Sendable, Equatable {
    public let centre: CGPoint
    public let radius: CGFloat
    public init(centre: CGPoint, radius: CGFloat) { self.centre = centre; self.radius = radius }
  }
  public static let side: CGFloat = 1
  public static let inkHeight: CGFloat = 0.4122
  public static let body: [CubicCurve] = [
    CubicCurve(
      start: CGPoint(x: 0.0001, y: 0.5071),
      control1: CGPoint(x: -0.0021, y: 0.4087),
      control2: CGPoint(x: 0.0384, y: 0.3268),
      end: CGPoint(x: 0.1203, y: 0.2995)),
    CubicCurve(
      start: CGPoint(x: 0.1203, y: 0.2995),
      control1: CGPoint(x: 0.3062, y: 0.2885),
      control2: CGPoint(x: 0.5686, y: 0.3596),
      end: CGPoint(x: 0.7599, y: 0.4197)),
    CubicCurve(
      start: CGPoint(x: 0.7599, y: 0.4197),
      control1: CGPoint(x: 0.7784, y: 0.4547),
      control2: CGPoint(x: 0.7784, y: 0.4962),
      end: CGPoint(x: 0.7599, y: 0.5345)),
    CubicCurve(
      start: CGPoint(x: 0.7599, y: 0.5345),
      control1: CGPoint(x: 0.5686, y: 0.6275),
      control2: CGPoint(x: 0.3062, y: 0.7018),
      end: CGPoint(x: 0.1203, y: 0.7061)),
    CubicCurve(
      start: CGPoint(x: 0.1203, y: 0.7061),
      control1: CGPoint(x: 0.0384, y: 0.6875),
      control2: CGPoint(x: 0.0001, y: 0.6001),
      end: CGPoint(x: 0.0001, y: 0.5071)),
  ]
  public static let fluke: [CubicCurve] = [
    CubicCurve(
      start: CGPoint(x: 0.7085, y: 0.3956),
      control1: CGPoint(x: 0.8199, y: 0.3279),
      control2: CGPoint(x: 0.9184, y: 0.2864),
      end: CGPoint(x: 0.9785, y: 0.2951)),
    CubicCurve(
      start: CGPoint(x: 0.9785, y: 0.2951),
      control1: CGPoint(x: 1.008, y: 0.3104),
      control2: CGPoint(x: 1.008, y: 0.3782),
      end: CGPoint(x: 0.973, y: 0.4022)),
    CubicCurve(
      start: CGPoint(x: 0.973, y: 0.4022),
      control1: CGPoint(x: 0.9518, y: 0.4345),
      control2: CGPoint(x: 0.9215, y: 0.4675),
      end: CGPoint(x: 0.8943, y: 0.494)),
    CubicCurve(
      start: CGPoint(x: 0.8943, y: 0.494),
      control1: CGPoint(x: 0.9215, y: 0.5206),
      control2: CGPoint(x: 0.9518, y: 0.5536),
      end: CGPoint(x: 0.973, y: 0.5858)),
    CubicCurve(
      start: CGPoint(x: 0.973, y: 0.5858),
      control1: CGPoint(x: 1.008, y: 0.6099),
      control2: CGPoint(x: 1.008, y: 0.6777),
      end: CGPoint(x: 0.9785, y: 0.693)),
    CubicCurve(
      start: CGPoint(x: 0.9785, y: 0.693),
      control1: CGPoint(x: 0.9184, y: 0.7018),
      control2: CGPoint(x: 0.8199, y: 0.6602),
      end: CGPoint(x: 0.7085, y: 0.494)),
  ]
  public static let eye = Dot(centre: CGPoint(x: 0.098, y: 0.465), radius: 0.0355)
  public static let eyeMinimumPoints: CGFloat = 16
  public static func showsEye(atPoints points: CGFloat) -> Bool { points >= eyeMinimumPoints }
  public static func eyeOutline(steps: Int = 24) -> [CGPoint] {
    (0..<max(steps, 3)).map { step in
      let angle = -2 * CGFloat.pi * CGFloat(step) / CGFloat(max(steps, 3))
      return CGPoint(
        x: eye.centre.x + eye.radius * cos(angle),
        y: eye.centre.y + eye.radius * sin(angle))
    }
  }
}

public struct WhaleMarkShape: Shape {
  public init() {}
  public func path(in rect: CGRect) -> Path {
    let side = min(rect.width, rect.height)
    guard side > 0 else { return Path() }
    let origin = CGPoint(x: rect.midX - side / 2, y: rect.midY - side / 2)
    var path = Path()
    for loop in [WhaleMarkGeometry.body, WhaleMarkGeometry.fluke] {
      guard let first = loop.first else { continue }
      path.move(to: place(first.start, side: side, origin: origin))
      for curve in loop {
        path.addCurve(
          to: place(curve.end, side: side, origin: origin),
          control1: place(curve.control1, side: side, origin: origin),
          control2: place(curve.control2, side: side, origin: origin))
      }
      path.closeSubpath()
    }
    if WhaleMarkGeometry.showsEye(atPoints: side) {
      for (index, point) in WhaleMarkGeometry.eyeOutline().enumerated() {
        if index == 0 {
          path.move(to: place(point, side: side, origin: origin))
        } else { path.addLine(to: place(point, side: side, origin: origin)) }
      }
      path.closeSubpath()
    }
    return path
  }
  private func place(_ point: CGPoint, side: CGFloat, origin: CGPoint) -> CGPoint {
    CGPoint(x: origin.x + point.x * side, y: origin.y + point.y * side)
  }
}

public struct WhaleMark: View {
  public let points: CGFloat
  public init(points: CGFloat) { self.points = points }
  public var body: some View {
    WhaleMarkShape()
      .fill(.foreground)
      .frame(width: points, height: points)
      .accessibilityHidden(true)
  }
}
