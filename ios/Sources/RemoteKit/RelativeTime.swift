import Foundation

public enum RelativeTime {
  public static let locale = Locale(identifier: "en_US")
  public static func english(
    _ date: Date,
    presentation: Date.RelativeFormatStyle.Presentation = .named
  ) -> String {
    Date.RelativeFormatStyle(presentation: presentation, unitsStyle: .wide)
      .locale(locale)
      .format(date)
  }
}
