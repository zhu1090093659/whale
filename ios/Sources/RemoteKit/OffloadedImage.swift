import Foundation

public struct OffloadedImage: Equatable, Sendable {
  public let path: String
  public let mediaType: String?
  public let width: Int?
  public let height: Int?
  public let byteCount: Int?
  public init(path: String, mediaType: String?, width: Int?, height: Int?, byteCount: Int?) {
    self.path = path; self.mediaType = mediaType; self.width = width; self.height = height; self.byteCount = byteCount
  }
  public var fileName: String { (path as NSString).lastPathComponent }
  public var directory: String { (path as NSString).deletingLastPathComponent }
  public var dimensionText: String? {
    guard let width, let height else { return nil }
    return "\(width) x \(height)"
  }
  public var sizeText: String? {
    guard let byteCount else { return nil }
    if byteCount < 1000 { return "\(byteCount) B" }
    if byteCount < 1_000_000 { return "\(Int((Double(byteCount) / 1000).rounded())) KB" }
    return String(format: "%.1f MB", Double(byteCount) / 1_000_000)
  }
  public var detailText: String { [dimensionText, sizeText].compactMap { $0 }.joined(separator: " · ") }
}

public enum MessageSegment: Equatable, Sendable {
  case text(String)
  case image(OffloadedImage)
}

public enum OffloadedImages {
  private static let pattern = try! NSRegularExpression(
    pattern: "<path>(?<path>[^<]*)</path>\\s*<type>image</type>\\s*<content>\\s*(?<body>[^<]*?)\\s*</content>",
    options: []
  )
  public static func segments(of body: String) -> [MessageSegment] {
    guard body.contains("<type>image</type>") else { return [.text(body)] }
    let full = NSRange(body.startIndex..<body.endIndex, in: body)
    var segments: [MessageSegment] = []
    var cursor = body.startIndex
    for match in pattern.matches(in: body, options: [], range: full) {
      guard let whole = Range(match.range, in: body) else { continue }
      if cursor < whole.lowerBound { appendText(String(body[cursor..<whole.lowerBound]), into: &segments) }
      guard
        let pathRange = Range(match.range(withName: "path"), in: body),
        let bodyRange = Range(match.range(withName: "body"), in: body)
      else { continue }
      segments.append(.image(image(path: String(body[pathRange]), detail: String(body[bodyRange]))))
      cursor = whole.upperBound
    }
    if cursor < body.endIndex { appendText(String(body[cursor...]), into: &segments) }
    return segments.isEmpty ? [.text(body)] : segments
  }
  private static func appendText(_ text: String, into segments: inout [MessageSegment]) {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }
    segments.append(.text(trimmed))
  }
  private static func image(path: String, detail: String) -> OffloadedImage {
    let parts = detail.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }
    var mediaType: String?
    var width: Int?
    var height: Int?
    var byteCount: Int?
    for part in parts {
      if part.hasPrefix("image/") {
        mediaType = part.split(separator: " ").first.map(String.init)
      } else if part.hasSuffix("px"), let size = dimensions(of: part) {
        width = size.0; height = size.1
      } else if part.hasSuffix("bytes") { byteCount = Int(part.split(separator: " ").first ?? "") }
    }
    return OffloadedImage(path: path, mediaType: mediaType, width: width, height: height, byteCount: byteCount)
  }
  private static func dimensions(of part: String) -> (Int, Int)? {
    let head = part.split(separator: " ").first.map(String.init) ?? ""
    let sides = head.split(separator: "x")
    guard sides.count == 2, let width = Int(sides[0]), let height = Int(sides[1]) else { return nil }
    return (width, height)
  }
}
