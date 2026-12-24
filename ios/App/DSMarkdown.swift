import MarkdownUI
import SwiftUI
import UIKit
struct DSMarkdown: View {
  enum Level {
    case l1
    case l2
    case l3
    case l4
    fileprivate var textStyle: UIFont.TextStyle {
      switch self {
      case .l1: return .body
      case .l2: return .footnote
      case .l3: return .caption1
      case .l4: return .caption2
      }
    }
    fileprivate var weight: Font.Weight {
      switch self {
      case .l2: return .medium
      case .l1, .l3, .l4: return .regular
      }
    }
  }
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  private let text: String
  private let level: Level
  init(_ text: String, level: Level = .l1) {
    self.text = text
    self.level = level
  }
  var body: some View {
    Markdown(text)
      .markdownTextStyle {
        FontSize(baseSize)
        FontWeight(level.weight)
      }
      .markdownTheme(.ds).tint(DSColor.accentText).textSelection(.enabled).dsLeading()
  }
  private var baseSize: CGFloat {
    let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(dynamicTypeSize))
    return UIFont.preferredFont(forTextStyle: level.textStyle, compatibleWith: traits).pointSize
  }
}
extension Theme {
  @MainActor static let ds = Theme()
    .text { FontSize(.em(1)) }
    .code {
      FontFamilyVariant(.monospaced)
      FontSize(.em(0.94))
      BackgroundColor(DSColor.surface2)
    }
    .emphasis { FontStyle(.italic) }
    .strong { FontWeight(.semibold) }
    .link { ForegroundColor(DSColor.accentText) }
    .heading1 { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.l, bottom: DS.Space.xs)
        .markdownTextStyle {
          FontWeight(.semibold)
          FontSize(.em(1.5))
        }
    }
    .heading2 { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.l, bottom: DS.Space.xs)
        .markdownTextStyle {
          FontWeight(.semibold)
          FontSize(.em(1.3))
        }
    }
    .heading3 { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.m, bottom: DS.Space.xs)
        .markdownTextStyle {
          FontWeight(.semibold)
          FontSize(.em(1.15))
        }
    }
    .heading4 { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.m, bottom: DS.Space.xs)
        .markdownTextStyle {
          FontWeight(.semibold)
          FontSize(.em(1))
        }
    }
    .heading5 { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.m, bottom: DS.Space.xs)
        .markdownTextStyle {
          FontWeight(.semibold)
          FontSize(.em(0.94))
        }
    }
    .heading6 { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.m, bottom: DS.Space.xs)
        .markdownTextStyle {
          FontWeight(.semibold)
          FontSize(.em(0.88))
        }
    }
    .paragraph { configuration in
      configuration.label
        .dsMultiline().relativeLineSpacing(.em(0.15)).markdownMargin(top: 0, bottom: DS.Space.m)
    }
    .blockquote { configuration in
      HStack(alignment: .top, spacing: DS.Space.s) {
        Rectangle()
          .fill(DSColor.tertiaryLabel).frame(width: DS.Space.xxs)
        configuration.label
      }
      .dsMultiline().markdownMargin(top: 0, bottom: DS.Space.m)
    }
    .codeBlock { configuration in
      configuration.label
        .dsMultiline().relativeLineSpacing(.em(0.15))
        .markdownTextStyle {
          FontFamilyVariant(.monospaced)
          FontSize(.em(0.94))
        }
        .padding(DS.Space.s).dsLeading()
        .background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous))
        .markdownMargin(top: 0, bottom: DS.Space.m)
    }
    .listItem { configuration in
      configuration.label
        .markdownMargin(top: DS.Space.xxs)
    }
    .bulletedListMarker(.discCircleSquare).numberedListMarker(.decimal).taskListMarker(.checkmarkSquare)
    .table { configuration in
      configuration.label
        .dsMultiline().markdownTableBorderStyle(.init(color: DSColor.separator, width: DS.Metric.hairline))
        .markdownMargin(top: 0, bottom: DS.Space.m)
    }
    .tableCell { configuration in
      configuration.label
        .markdownTextStyle {
          if configuration.row == 0 { FontWeight(.semibold) }
        }
        .dsMultiline().relativeLineSpacing(.em(0.15)).padding(DS.Space.xs)
    }
    .thematicBreak {
      Rectangle()
        .fill(DSColor.separator).frame(height: DS.Metric.hairline).markdownMargin(top: DS.Space.m, bottom: DS.Space.m)
    }
}
