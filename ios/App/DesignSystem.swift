import Iconoir
import RemoteKit
import SwiftUI
import UIKit
enum DS {
  enum Space {
    static let xxs: CGFloat = 2
    static let xs: CGFloat = 4
    static let s: CGFloat = 8
    static let m: CGFloat = 12
    static let l: CGFloat = 16
    static let xl: CGFloat = 24
    static let xxl: CGFloat = 32
  }
  enum Radius {
    static let chip: CGFloat = 10
    static let card: CGFloat = 14
    static let panel: CGFloat = 20
    static let field: CGFloat = 12
    static let control: CGFloat = 8
  }
  enum Metric {
    static let contentInset: CGFloat = 16
    static let tapTarget: CGFloat = 44
    static let settingsRowInset: CGFloat = 6
    static let statusSlot: CGFloat = 18
    static let heatCell: CGFloat = 36
    static let composerSlot: CGFloat = 36
    static let iconGlyph: CGFloat = 17
    static let iconOnlyTarget: CGFloat = 48
    static let barGlyphSlot: CGFloat = 32
    static let iconOnlyGlyph: CGFloat = 19
    static let composerGlyph: CGFloat = 16
    static let rowMinHeight: CGFloat = 56
    static let hairline: CGFloat = 1
    static let listIconColumn: CGFloat = 28
    static let listGlyph: CGFloat = 22
    static let avatar: CGFloat = 48
    static let tabBarClearance: CGFloat = 62
    static let opticalNudge: CGFloat = 1
    static let turnColumn: CGFloat = 26
    static let lineNumberColumn: CGFloat = 34
    static let avatarLarge: CGFloat = 88
    static let fieldMaxWidth: CGFloat = 72
    static let sheetMaxWidth: CGFloat = 140
    static let rowMinHeightLarge: CGFloat = 84
    static let bubbleMaxWidth: CGFloat = 300
  }
  enum Typography {
    static let l1: Font = .body
    static let l1Title: Font = .headline
    static let l2: Font = .footnote.weight(.medium)
    static let l3: Font = .caption
    static let l4: Font = .caption2
    static let supporting: Font = .footnote
    static let sectionTitle: Font = .system(.title3, weight: .semibold)
    static let meta: Font = .system(size: 11)
    static let chip: Font = .system(size: 13, weight: .medium)
  }
  enum Motion {
    static func enter(reduceMotion: Bool) -> Animation {
      reduceMotion ? .easeOut(duration: 0.12) : .spring(response: 0.34, dampingFraction: 0.86)
    }
    static func stateChange(reduceMotion: Bool) -> Animation {
      reduceMotion ? .easeInOut(duration: 0.10) : .easeInOut(duration: 0.22)
    }
    static func softCross(reduceMotion: Bool) -> Animation {
      reduceMotion ? .easeInOut(duration: 0.12) : .easeInOut(duration: 0.20)
    }
  }
}
extension DS.Metric {
  static func readableMeasure(for widthClass: WidthClass) -> CGFloat { AdaptiveLayout.readableMeasure(for: widthClass) }
  static func contentColumn(for widthClass: WidthClass) -> CGFloat { AdaptiveLayout.contentColumn(for: widthClass) }
  static func controlTrack(for widthClass: WidthClass) -> CGFloat { AdaptiveLayout.controlTrack(for: widthClass) }
  static func bubbleMaxWidth(for widthClass: WidthClass) -> CGFloat { AdaptiveLayout.bubbleMaxWidth(for: widthClass) }
  static func commandPanelHeight(for widthClass: WidthClass) -> CGFloat { AdaptiveLayout.commandPanelHeight(for: widthClass) }
  static func liveThoughtHeight(for widthClass: WidthClass) -> CGFloat { AdaptiveLayout.liveThoughtHeight(for: widthClass) }
}
extension DS {
  enum TextLevel: Sendable { case l1, l1Title, l2, l3, l4 }
}
extension DS.TextLevel {
  var uiTextStyle: UIFont.TextStyle {
    switch self {
    case .l1: return .body
    case .l1Title: return .headline
    case .l2: return .footnote
    case .l3: return .caption1
    case .l4: return .caption2
    }
  }
  func xHeight(at typeSize: DynamicTypeSize) -> CGFloat {
    let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(typeSize))
    return UIFont.preferredFont(forTextStyle: uiTextStyle, compatibleWith: traits).xHeight
  }
}
extension UIContentSizeCategory {
  init(_ size: DynamicTypeSize) {
    switch size {
    case .xSmall: self = .extraSmall
    case .small: self = .small
    case .medium: self = .medium
    case .large: self = .large
    case .xLarge: self = .extraLarge
    case .xxLarge: self = .extraExtraLarge
    case .xxxLarge: self = .extraExtraExtraLarge
    case .accessibility1: self = .accessibilityMedium
    case .accessibility2: self = .accessibilityLarge
    case .accessibility3: self = .accessibilityExtraLarge
    case .accessibility4: self = .accessibilityExtraExtraLarge
    case .accessibility5: self = .accessibilityExtraExtraExtraLarge
    default: self = .large
    }
  }
}
private struct DSOpticalMark: ViewModifier {
  let level: DS.TextLevel
  @Environment(\.dynamicTypeSize) private var typeSize
  func body(content: Content) -> some View {
    let halfXHeight = level.xHeight(at: typeSize) / 2
    return content.alignmentGuide(.firstTextBaseline) { dimensions in
      dimensions.height / 2 + halfXHeight
    }
  }
}
extension View {
  func dsOpticalMark(_ level: DS.TextLevel = .l2) -> some View { modifier(DSOpticalMark(level: level)) }
}
enum DSColor {
  static let accent = dsAdaptive(light: 0x4176E6, dark: 0xA0BBF3)
  static let accentText = dsAdaptive(light: 0x3B6ACF, dark: 0xC6D6F8)
  static let accentSoft = accent.opacity(0.12)
  static let heat1 = dsAdaptive(light: 0xDCE6FA, dark: 0x24344F)
  static let heat2 = dsAdaptive(light: 0xB4C9F5, dark: 0x2E4C7A)
  static let heat3 = dsAdaptive(light: 0x7E9FEE, dark: 0x4272C4)
  static let heat4 = dsAdaptive(light: 0x4176E6, dark: 0xA0BBF3)
  static let accentFill = dsAdaptive(light: 0x4176E6, dark: 0x4176E6)
  static let onAccent = dsAdaptive(light: 0xFFFFFF, dark: 0xFFFFFF)
  static let supporting = dsAdaptive(light: 0x50536B, dark: 0xB1B2C4)
  static let canvas = dsAdaptive(light: 0xF9F9FE, dark: 0x181A26)
  static let surface1 = dsAdaptive(light: 0xFEFEFF, dark: 0x1F2230)
  static let surface2 = dsAdaptive(light: 0xF1F2FA, dark: 0x282B3C)
  static let separator = dsAdaptive(light: 0xDFE0EF, dark: 0x3E4156)
  static let onSurface = dsAdaptive(light: 0x26293C, dark: 0xEBECF6)
  static let secondaryLabel = dsAdaptive(light: 0x3F435C, dark: 0xC4C5D4)
  static let tertiaryLabel = dsAdaptive(light: 0x60637A, dark: 0xA3A5B8)
  static let ok = dsAdaptive(light: 0x2E8F66, dark: 0x4BC48C)
  static let warning = dsAdaptive(light: 0x9A6511, dark: 0xE9B85C)
  static let danger = dsAdaptive(light: 0xBC463A, dark: 0xFF9083)
  static let neutral = dsAdaptive(light: 0x818399, dark: 0x7C7F93)
  static let okText = dsAdaptive(light: 0x1C7653, dark: 0x55D096)
  static let neutralText = dsAdaptive(light: 0x686A81, dark: 0x9B9DAF)
  static let accentField = dsAdaptive(light: 0xF0F4FD, dark: 0x122140)
  static let glassStroke = dsAdaptive(light: 0xD2D3E4, dark: 0x494C63)
  static let tintBorder = accent.opacity(0.28)
  static func badgeFill(for role: DSStatusRole) -> Color { role.color.opacity(0.14) }
  static let disabled = dsAdaptive(light: 0x86889E, dark: 0x75778C)
  static let onAccentMuted = dsAdaptive(light: 0x1E3F56, dark: 0x1C3B54)
}
enum DSStatusRole: Sendable, CaseIterable {
  case ok
  case running
  case warning
  case danger
  case neutral
  case accent
  var color: Color {
    switch self {
    case .ok, .running: return DSColor.ok
    case .warning: return DSColor.warning
    case .danger: return DSColor.danger
    case .neutral: return DSColor.neutral
    case .accent: return DSColor.accent
    }
  }
  var textColor: Color {
    switch self {
    case .ok, .running: return DSColor.okText
    case .warning: return DSColor.warning
    case .danger: return DSColor.danger
    case .neutral: return DSColor.neutralText
    case .accent: return DSColor.accentText
    }
  }
  var symbol: Iconoir {
    switch self {
    case .ok: return .checkCircle
    case .running: return .refreshDouble
    case .warning: return .warningTriangle
    case .danger: return .xmarkCircle
    case .neutral: return .minusCircle
    case .accent: return .flash
    }
  }
}
enum DSGlassRole: Sendable {
  case control
  case composer
  var glass: Glass {
    switch self {
    case .control, .composer: return .regular
    }
  }
  var isInteractive: Bool {
    switch self {
    case .control, .composer: return true
    }
  }
  var defaultTint: Color? {
    switch self {
    case .composer: return DSColor.canvas.opacity(0.55)
    case .control: return nil
    }
  }
  var wearsHairline: Bool {
    switch self {
    case .control, .composer: return false
    }
  }
}
extension View {
  func dsGlass(_ role: DSGlassRole, cornerRadius: CGFloat, interactive: Bool = false, tint: Color? = nil) -> some View {
    modifier(DSGlassSurface(role: role, cornerRadius: cornerRadius, interactive: interactive, tint: tint))
  }
  func dsControlTrack() -> some View { padding(.horizontal, DS.Metric.contentInset) }
  func dsLeading() -> some View { frame(maxWidth: .infinity, alignment: .leading) }
  func dsMultiline() -> some View { fixedSize(horizontal: false, vertical: true) }
  func dsBannerChrome(reduceMotion: Bool) -> some View { dsControlTrack().padding(.top, DS.Space.s).dsBannerTransition(reduceMotion: reduceMotion) }
  func dsContentSurface(_ radius: CGFloat = DS.Radius.card) -> some View { modifier(DSContentSurface(radius: radius)) }
  func dsCanvas() -> some View { background(DSColor.canvas) }
  func dsBannerTransition(reduceMotion: Bool) -> some View {
    transition(reduceMotion ? AnyTransition.opacity : AnyTransition.move(edge: .top).combined(with: .opacity))
  }
  func dsRootBar(_ title: LocalizedStringKey, identifier: String) -> some View {
    navigationBarTitleDisplayMode(.inline)
      .navigationTitle("")
      .toolbar {
        ToolbarItem(placement: .topBarLeading) { DSRootTitle(text: title, identifier: identifier) }
        .sharedBackgroundVisibility(.hidden)
      }
  }
}
struct DSRootTitle: View {
  let text: LocalizedStringKey
  let identifier: String
  var body: some View {
    Text(text).font(DS.Typography.sectionTitle).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.tail)
      .fixedSize(horizontal: true, vertical: false).accessibilityAddTraits(.isHeader).accessibilityIdentifier(identifier)
  }
}
private struct DSGlassSurface: ViewModifier {
  let role: DSGlassRole
  let cornerRadius: CGFloat
  let interactive: Bool
  let tint: Color?
  func body(content: Content) -> some View {
    let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
    var glass = role.glass
    if let effective = tint ?? role.defaultTint { glass = glass.tint(effective) }
    if interactive || role.isInteractive { glass = glass.interactive(true) }
    return content
      .glassEffect(glass, in: shape)
      .overlay {
        if role.wearsHairline { shape.strokeBorder(DSColor.glassStroke, lineWidth: DS.Metric.hairline) }
      }
  }
}
private struct DSContentSurface: ViewModifier {
  let radius: CGFloat
  func body(content: Content) -> some View {
    let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
    return content
      .background(DSColor.surface1, in: shape)
      .overlay { shape.strokeBorder(DSColor.separator, lineWidth: DS.Metric.hairline) }
  }
}
struct DSStatusDot: View {
  enum Size: Sendable {
    case small
    case regular
    case bare
    func dot(labelled: Bool) -> CGFloat {
      switch self {
      case .small: return 7
      case .regular: return labelled ? 12 : 11
      case .bare: return 10
      }
    }
    var glyph: CGFloat {
      switch self {
      case .small: return 9
      case .regular: return 13
      case .bare: return 11
      }
    }
    var slotWidth: CGFloat {
      switch self {
      case .small: return 7
      case .regular: return DS.Metric.statusSlot
      case .bare: return 10
      }
    }
  }
  let role: DSStatusRole
  let label: String
  var showsLabel: Bool = true
  var isSyncing: Bool = false
  var isConnecting: Bool = false
  var size: Size = .regular
  var isHollow: Bool = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  var body: some View {
    HStack(spacing: 0) {
      mark
        .frame(width: size.slotWidth, alignment: .leading)
      if showsLabel {
        Text(label).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
          .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1).truncationMode(.middle)
          .fixedSize(horizontal: false, vertical: true)
      }
    }
    .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: role).accessibilityElement(children: .combine)
    .accessibilityLabel(accessibilityText)
  }
  private var accessibilityText: String {
    let base = showsLabel ? label : NSLocalizedString(role.accessibilityLabel, comment: "")
    return isSyncing
      ? String(format: NSLocalizedString("%@, re-syncing", comment: ""), base)
      : base
  }
  private var mark: some View {
    Group {
      if isSyncing || isConnecting {
        ProgressView().controlSize(.mini)
      } else if showsLabel {
        spot(diameter: size.dot(labelled: true))
      } else if role == .warning || role == .danger {
        DSGlyph(role.symbol, size: size.glyph).foregroundStyle(role.color)
      } else { spot(diameter: size.dot(labelled: false)) }
    }
    .contentTransition(reduceMotion ? .opacity : .interpolate).transition(.opacity)
  }
  private func spot(diameter: CGFloat) -> some View {
    Group {
      if isHollow {
        Circle().strokeBorder(role.color, lineWidth: 1.5).frame(width: diameter, height: diameter)
      } else { Circle().fill(role.color).frame(width: diameter, height: diameter) }
    }
  }
}
extension JobStatus {
  var statusRole: DSStatusRole {
    switch self {
    case .running, .stopping: return .running
    case .completed: return .ok
    case .failed: return .danger
    case .killed: return .warning
    case .other: return .neutral
    }
  }
}
struct DSBadge: View {
  private let text: DSText
  let role: DSStatusRole
  var icon: Iconoir?
  var count: Int? = nil
  var isFilled: Bool = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  init(text: LocalizedStringKey, role: DSStatusRole, icon: Iconoir? = nil, count: Int? = nil, isFilled: Bool = false) {
    self.init(text: .key(text), role: role, icon: icon, count: count, isFilled: isFilled)
  }
  @_disfavoredOverload
  init<S: StringProtocol>(text: S, role: DSStatusRole, icon: Iconoir? = nil, count: Int? = nil, isFilled: Bool = false) {
    self.init(text: .verbatim(String(text)), role: role, icon: icon, count: count, isFilled: isFilled)
  }
  private init(text: DSText, role: DSStatusRole, icon: Iconoir?, count: Int?, isFilled: Bool) {
    self.text = text
    self.role = role
    self.icon = icon
    self.count = count
    self.isFilled = isFilled
  }
  private var fill: Color { role == .accent ? DSColor.accentFill : role.color }
  var body: some View {
    HStack(spacing: DS.Space.xs) {
      DSGlyph(icon ?? role.symbol, size: 11).foregroundStyle(isFilled ? DSColor.onAccent : role.color)
      text.view
        .font(DS.Typography.l4.weight(.medium)).foregroundStyle(isFilled ? DSColor.onAccent : role.textColor)
      if let count {
        Text("\(count)").font(DS.Typography.l3.monospacedDigit())
          .foregroundStyle(isFilled ? DSColor.onAccentMuted : DSColor.tertiaryLabel)
      }
    }
    .padding(.horizontal, DS.Space.s).padding(.vertical, DS.Space.xxs)
    .background(isFilled ? fill : DSColor.badgeFill(for: role), in: Capsule())
    .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: role).accessibilityElement(children: .combine)
  }
}
struct DSFailure: Equatable {
  let title: DSText
  let detail: DSText?
  let raw: String?
  init(title: DSText, detail: DSText? = nil, raw: String? = nil) {
    self.title = title
    self.detail = detail
    self.raw = raw
  }
  init(title: LocalizedStringKey, detail: LocalizedStringKey? = nil, raw: String? = nil) {
    self.init(title: .key(title), detail: detail.map(DSText.key), raw: raw)
  }
  @_disfavoredOverload
  init<S: StringProtocol>(title: S, detail: String? = nil, raw: String? = nil) {
    self.init(title: .verbatim(String(title)), detail: detail.map { .verbatim($0) }, raw: raw)
  }
  init(text: String) { self.init(text: text, raw: nil) }
  init(text: String, raw: String?) {
    let split = Self.split(text)
    self.init(title: split.title, detail: split.detail, raw: raw ?? split.raw)
  }
  private static func split(_ text: String) -> DSFailure {
    let whole = text.trimmingCharacters(in: .whitespacesAndNewlines)
    if whole.hasPrefix("keychain") {
      return DSFailure(
        title: "This phone's pairing can't be read",
        detail: "Pair again from Connection & diagnostics.",
        raw: whole)
    }
    if whole.hasPrefix("not connected") {
      return DSFailure(
        title: "Not connected to the host",
        detail: "Check that the host is running on your Mac, then reconnect from Connection & diagnostics.",
        raw: whole)
    }
    guard let parsed = Self.parse(whole) else {
      let (first, rest) = Self.sentences(whole)
      return DSFailure(title: first, detail: rest, raw: nil)
    }
    let copy = Self.copy(method: parsed.method, code: parsed.code)
    let detail: DSText
    if parsed.code == nil, let message = parsed.message,
      let initial = message.first, initial.isUppercase
    {
      detail = .verbatim(message)
    } else { detail = .key(copy.detail) }
    return DSFailure(title: .key(copy.title), detail: detail, raw: whole)
  }
  private static func parse(_ text: String) -> (method: String, code: String?, message: String?)? {
    guard let colon = text.range(of: ": ") else { return nil }
    let head = String(text[text.startIndex..<colon.lowerBound])
    guard isMethod(head) else { return nil }
    let tail = String(text[colon.upperBound...])
    if let dash = tail.range(of: " — ") {
      let code = tail[tail.startIndex..<dash.lowerBound].trimmingCharacters(in: .whitespaces)
      let message = String(tail[dash.upperBound...])
      return (head, code.isEmpty ? nil : code, message)
    }
    return (head, nil, tail)
  }
  private static func isMethod(_ text: String) -> Bool {
    let word = text.split(separator: " ").first.map(String.init) ?? text
    guard word.contains("."), !word.contains(where: \.isUppercase) else { return false }
    return word.allSatisfy { $0.isLetter || $0 == "." || $0 == "_" }
  }
  private static func sentences(_ text: String) -> (String, String?) {
    var from = text.startIndex
    while let stop = text.range(of: ". ", range: from..<text.endIndex) {
      if let next = text[stop.upperBound...].first, next.isUppercase {
        let first = String(text[..<stop.lowerBound]).trimmingCharacters(in: .whitespaces)
        let rest = String(text[stop.upperBound...]).trimmingCharacters(in: .whitespaces)
        return (first, rest.isEmpty ? nil : rest)
      }
      from = stop.upperBound
    }
    return (text.hasSuffix(".") ? String(text.dropLast()) : text, nil)
  }
  private static func copy(method: String, code: String?) -> (title: LocalizedStringKey, detail: LocalizedStringKey) {
    let reconnect: LocalizedStringKey = "Reconnect from Connection & diagnostics, then try again."
    switch code {
    case "snapshot-too-large": return ("This session is too large to open here", "Open it on the Mac instead.")
    case "session-not-followable": return ("Subagent sessions can't be opened here", "Open the session that started it.")
    case "snapshot-unavailable":
      return ("This session's history isn't available", "Try again in a moment, or reconnect from Connection & diagnostics.")
    case "unknown-method": return ("The host doesn't support this yet", "Update the host on the Mac, then reconnect.")
    case "unknown-session": return ("That session is no longer on the host", "Pull down on the session list to refresh it.")
    case "unpaired", "signature-invalid", "token-invalid", "nonce-invalid":
      return ("This phone is no longer paired", "Pair again from Connection & diagnostics.")
    case "proto-unsupported":
      return ("The app and the host don't match", "Update the app and the host to their latest versions.")
    case "invalid-args": return ("The host couldn't read this request", reconnect)
    case "attachment-not-referenced": return ("That image is no longer in the session", "Add it again if you still need it.")
    case "session/model-unavailable": return ("The host doesn't offer that model", "Pick another model in the composer.")
    default: break
    }
    switch method.split(separator: " ").first.map(String.init) ?? method {
    case "session.list": return ("The session list didn't load", "Pull down to try again.")
    case "session.titles": return ("Session names didn't load", reconnect)
    case "session.snapshot": return ("This session didn't open", reconnect)
    case "session.history": return ("Older history didn't load", "Scroll up to try again.")
    case "session.prompt": return ("Your message didn't send", "Send it again; your draft is still there.")
    case "session.interrupt": return ("The turn didn't stop", "Tap Stop again.")
    case "session.attachment": return ("That attachment didn't upload", "Remove it and add it again.")
    case "session.models", "session.permissions", "session.setModel", "session.setPermission":
      return ("The setting didn't change", reconnect)
    case "approval.resolve":
      return ("Your approval didn't go through", "Reconnect from Connection & diagnostics to see where the host is now.")
    case "question.answer": return ("Your answer didn't reach the host", "Send it again; the question is still open.")
    case "pair.begin", "pair.finish":
      return ("Pairing didn't finish", "Pair again from Connection & diagnostics with a new code.")
    case "board.snapshot", "board.options": return ("The board didn't load", "Pull down to try again.")
    case "board.apply": return ("Your board change wasn't saved", "Pull down to refresh the board.")
    default: return ("The host turned down this request", reconnect)
    }
  }
}
struct DSBanner: View {
  enum Kind {
    case failure
    case action
    case notice
    var role: DSStatusRole {
      switch self {
      case .failure: return .danger
      case .action: return .warning
      case .notice: return .accent
      }
    }
    var symbol: Iconoir {
      switch self {
      case .failure: return .warningCircle
      case .action: return .warningTriangle
      case .notice: return .infoCircle
      }
    }
    var identifier: String {
      switch self {
      case .failure: return "banner-failure"
      case .action: return "banner-action"
      case .notice: return "banner-notice"
      }
    }
    var spokenTier: LocalizedStringKey {
      switch self {
      case .failure: return "Failure"
      case .action: return "Action needed"
      case .notice: return "Notice"
      }
    }
  }
  struct Action {
    fileprivate let title: DSText
    let perform: () -> Void
    var identifier: String = "banner-action-button"
    init(title: LocalizedStringKey, perform: @escaping () -> Void) {
      self.title = .key(title)
      self.perform = perform
    }
    init(title: LocalizedStringKey, identifier: String, perform: @escaping () -> Void) {
      self.title = .key(title)
      self.identifier = identifier
      self.perform = perform
    }
    @_disfavoredOverload
    init<S: StringProtocol>(title: S, perform: @escaping () -> Void) {
      self.title = .verbatim(String(title))
      self.perform = perform
    }
    @_disfavoredOverload
    init<S: StringProtocol>(title: S, identifier: String, perform: @escaping () -> Void) {
      self.title = .verbatim(String(title))
      self.identifier = identifier
      self.perform = perform
    }
  }
  struct Dismiss {
    let identifier: String
    fileprivate let accessibilityLabel: DSText
    let perform: () -> Void
    init(identifier: String, accessibilityLabel: LocalizedStringKey = "Dismiss", perform: @escaping () -> Void) {
      self.identifier = identifier
      self.accessibilityLabel = .key(accessibilityLabel)
      self.perform = perform
    }
    @_disfavoredOverload
    init<S: StringProtocol>(identifier: String, accessibilityLabel: S, perform: @escaping () -> Void) {
      self.identifier = identifier
      self.accessibilityLabel = .verbatim(String(accessibilityLabel))
      self.perform = perform
    }
  }
  let kind: Kind
  private let title: DSText
  private let detail: DSText?
  private let raw: String?
  let action: Action?
  let secondaryAction: Action?
  let dismiss: Dismiss?
  init(kind: Kind, text: LocalizedStringKey, action: Action? = nil, secondaryAction: Action? = nil, dismiss: Dismiss? = nil) {
    self.kind = kind
    self.title = .key(text)
    self.detail = nil
    self.raw = nil
    self.action = action
    self.secondaryAction = secondaryAction
    self.dismiss = dismiss
  }
  @_disfavoredOverload
  init<S: StringProtocol>(kind: Kind, text: S, action: Action? = nil, secondaryAction: Action? = nil, dismiss: Dismiss? = nil) {
    self.init(
      kind: kind,
      failure: DSFailure(text: String(text)),
      action: action,
      secondaryAction: secondaryAction,
      dismiss: dismiss)
  }
  init(kind: Kind, failure: DSFailure, action: Action? = nil, secondaryAction: Action? = nil, dismiss: Dismiss? = nil) {
    self.kind = kind
    self.title = failure.title
    self.detail = failure.detail
    self.raw = failure.raw
    self.action = action
    self.secondaryAction = secondaryAction
    self.dismiss = dismiss
  }
  @State private var showingDetails = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      DSGlyph(kind.symbol, size: DS.Metric.iconGlyph).foregroundStyle(kind.role.color).frame(width: DS.Metric.statusSlot)
        .dsOpticalMark(.l2).accessibilityHidden(true)
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        title.view
          .font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.onSurface).lineLimit(3)
          .fixedSize(horizontal: false, vertical: true)
        if let detail {
          detail.view
            .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).fixedSize(horizontal: false, vertical: true)
        }
        if action != nil || secondaryAction != nil {
          HStack(alignment: .firstTextBaseline, spacing: DS.Space.l) {
            if let action { actionButton(action) }
            if let secondaryAction { actionButton(secondaryAction) }
          }
        }
        if let raw, !raw.isEmpty { details(raw) }
      }
      .frame(maxWidth: .infinity, alignment: .leading)
      if let dismiss {
        DSIconButton(icon: .xmark, accessibilityLabel: dismiss.accessibilityLabel, action: dismiss.perform)
          .frame(width: DS.Metric.statusSlot, height: DS.Metric.iconGlyph).dsOpticalMark(.l2)
          .accessibilityIdentifier(dismiss.identifier)
      }
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.s)
    .background(DSColor.surface1, in: RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous))
    .overlay {
      RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous)
        .strokeBorder(DSColor.separator, lineWidth: DS.Metric.hairline)
    }
    .accessibilityElement(children: .contain).accessibilityLabel(accessibilityText).accessibilityValue(kind.spokenTier)
    .accessibilityIdentifier(kind.identifier)
  }
  private func actionButton(_ action: Action) -> some View {
    Button(action: action.perform) {
      action.title.view
        .font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.accentText)
        .frame(minHeight: DS.Metric.tapTarget, alignment: .leading).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityIdentifier(action.identifier)
  }
  private func details(_ raw: String) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      Button {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { showingDetails.toggle() }
      } label: {
        HStack(spacing: DS.Space.xxs) {
          Text(showingDetails ? String(localized: "Hide details") : String(localized: "Details")).font(DS.Typography.l4)
          DSGlyph(.navArrowRight, size: 11).rotationEffect(.degrees(showingDetails ? 90 : 0))
        }
        .foregroundStyle(DSColor.tertiaryLabel).frame(minHeight: DS.Space.xl, alignment: .leading).contentShape(Rectangle())
      }
      .buttonStyle(.plain).accessibilityHint(String(localized: "Shows the code and identifiers the host sent"))
      if showingDetails {
        Text(raw).font(.system(.caption2, design: .monospaced)).foregroundStyle(DSColor.tertiaryLabel).textSelection(.enabled)
          .fixedSize(horizontal: false, vertical: true)
      }
    }
  }
  private var accessibilityText: Text {
    var parts: [Text] = [title.view]
    if let detail { parts.append(detail.view) }
    if let raw, !raw.isEmpty, showingDetails { parts.append(Text(verbatim: raw)) }
    return parts.dropFirst().reduce(parts[0]) { $0 + Text(verbatim: ". ") + $1 }
  }
}
enum DSText: Equatable {
  case key(LocalizedStringKey)
  case verbatim(String)
  var view: Text {
    switch self {
    case let .key(key): return Text(key)
    case let .verbatim(text): return Text(verbatim: text)
    }
  }
}
struct DSDisclosure: View {
  private let summary: DSText
  private let detail: DSText
  private let title: LocalizedStringKey
  private let identifier: String
  init(
    summary: LocalizedStringKey,
    detail: LocalizedStringKey,
    title: LocalizedStringKey = "Details",
    identifier: String = "disclosure-Details"
  ) {
    self.summary = .key(summary)
    self.detail = .key(detail)
    self.title = title
    self.identifier = identifier
  }
  @_disfavoredOverload
  init<S1: StringProtocol, S2: StringProtocol>(
    summary: S1,
    detail: S2,
    title: LocalizedStringKey = "Details",
    identifier: String = "disclosure-Details"
  ) {
    self.summary = .verbatim(String(summary))
    self.detail = .verbatim(String(detail))
    self.title = title
    self.identifier = identifier
  }
  @State private var showing = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      summary.view
        .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).fixedSize(horizontal: false, vertical: true)
      Button {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { showing.toggle() }
      } label: {
        HStack(spacing: DS.Space.xxs) {
          Group {
            if showing {
              Text("Hide")
            } else { Text(title) }
          }
          .font(DS.Typography.l4.weight(.semibold))
          DSGlyph(.navArrowRight, size: 11).rotationEffect(.degrees(showing ? 90 : 0))
        }
        .foregroundStyle(DSStatusRole.accent.textColor).frame(minHeight: DS.Space.xl, alignment: .leading)
        .contentShape(Rectangle())
      }
      .buttonStyle(.plain).accessibilityIdentifier(identifier)
      .accessibilityValue(showing ? String(localized: "expanded") : String(localized: "collapsed"))
      .accessibilityHint(
        showing
          ? String(localized: "Hides the rest of this note")
          : String(localized: "Shows the rest of this note"))
      if showing {
        detail.view
          .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).fixedSize(horizontal: false, vertical: true)
      }
    }
  }
}
struct DSMetaLine<Content: View>: View {
  let content: Content
  init(@ViewBuilder content: () -> Content) { self.content = content() }
  var body: some View {
    HStack(spacing: DS.Space.s) { content }
  }
}
struct DSFoldChevron: View {
  enum Tone: Sendable {
    case accent
    case tertiaryLabel
    var color: Color {
      switch self {
      case .accent: return DSColor.accent
      case .tertiaryLabel: return DSColor.tertiaryLabel
      }
    }
  }
  let isOpen: Bool
  var tone: Tone = .accent
  var body: some View {
    DSGlyph(.navArrowRight, size: DS.Metric.iconGlyph).foregroundStyle(tone.color).rotationEffect(.degrees(isOpen ? 90 : 0))
      .accessibilityLabel(isOpen ? String(localized: "Collapse") : String(localized: "Expand"))
      .accessibilityValue(isOpen ? String(localized: "expanded") : String(localized: "collapsed"))
  }
}
struct DSIconButton: View {
  let icon: Iconoir
  private let accessibilityLabel: DSText
  let action: () -> Void
  var tint: Color = DSColor.accent
  var slot: CGFloat = DS.Metric.tapTarget
  var glyph: CGFloat = DS.Metric.iconGlyph
  @Environment(\.isEnabled) private var isEnabled
  init(
    icon: Iconoir,
    accessibilityLabel: LocalizedStringKey,
    tint: Color = DSColor.accent,
    slot: CGFloat = DS.Metric.tapTarget,
    glyph: CGFloat = DS.Metric.iconGlyph,
    action: @escaping () -> Void
  ) {
    self.icon = icon
    self.accessibilityLabel = .key(accessibilityLabel)
    self.tint = tint
    self.slot = slot
    self.glyph = glyph
    self.action = action
  }
  @_disfavoredOverload
  init<S: StringProtocol>(
    icon: Iconoir,
    accessibilityLabel: S,
    tint: Color = DSColor.accent,
    slot: CGFloat = DS.Metric.tapTarget,
    glyph: CGFloat = DS.Metric.iconGlyph,
    action: @escaping () -> Void
  ) {
    self.icon = icon
    self.accessibilityLabel = .verbatim(String(accessibilityLabel))
    self.tint = tint
    self.slot = slot
    self.glyph = glyph
    self.action = action
  }
  fileprivate init(
    icon: Iconoir,
    accessibilityLabel: DSText,
    tint: Color = DSColor.accent,
    slot: CGFloat = DS.Metric.tapTarget,
    glyph: CGFloat = DS.Metric.iconGlyph,
    action: @escaping () -> Void
  ) {
    self.icon = icon
    self.accessibilityLabel = accessibilityLabel
    self.tint = tint
    self.slot = slot
    self.glyph = glyph
    self.action = action
  }
  var body: some View {
    Button(action: action) {
      DSGlyph(icon, size: glyph).foregroundStyle(isEnabled ? tint : DSColor.disabled)
        .frame(width: slot, height: DS.Metric.tapTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityLabel(accessibilityLabel.view)
  }
}
struct DSEmptyState<Actions: View>: View {
  let icon: Iconoir
  private let title: DSText
  private let detail: DSText
  let actions: Actions
  init(icon: Iconoir, title: LocalizedStringKey, detail: LocalizedStringKey, @ViewBuilder actions: () -> Actions) {
    self.icon = icon
    self.title = .key(title)
    self.detail = .key(detail)
    self.actions = actions()
  }
  @_disfavoredOverload
  init<S1: StringProtocol, S2: StringProtocol>(icon: Iconoir, title: S1, detail: S2, @ViewBuilder actions: () -> Actions) {
    self.icon = icon
    self.title = .verbatim(String(title))
    self.detail = .verbatim(String(detail))
    self.actions = actions()
  }
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Label { title.view } icon: { DSGlyph(icon, size: 18) }
        .font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
      detail.view
        .font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).fixedSize(horizontal: false, vertical: true)
      actions
    }
    .frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, DS.Space.l)
  }
}
extension DSEmptyState where Actions == EmptyView {
  init(icon: Iconoir, title: LocalizedStringKey, detail: LocalizedStringKey) {
    self.init(icon: icon, title: title, detail: detail) { EmptyView() }
  }
  @_disfavoredOverload
  init<S1: StringProtocol, S2: StringProtocol>(icon: Iconoir, title: S1, detail: S2) {
    self.init(icon: icon, title: title, detail: detail) { EmptyView() }
  }
}
struct DSActionButton: View {
  enum Role {
    case primary
    case secondary
    case destructive
  }
  private let title: DSText
  let role: Role
  let icon: Iconoir?
  let isLoading: Bool
  let iconOnly: Bool
  let onGlass: Bool
  let isTrackWide: Bool
  private let accessibilityLabel: DSText?
  let glyph: CGFloat
  let slot: CGFloat
  let bare: Bool
  let titleFont: Font
  let trackRadius: CGFloat
  let faceAlignment: Alignment
  let iconSize: CGFloat
  let action: () -> Void
  @Environment(\.isEnabled) private var isEnabled
  init(
    title: LocalizedStringKey,
    role: Role,
    icon: Iconoir? = nil,
    isLoading: Bool = false,
    iconOnly: Bool = false,
    onGlass: Bool = false,
    isTrackWide: Bool = false,
    accessibilityLabel: LocalizedStringKey? = nil,
    glyph: CGFloat = DS.Metric.iconOnlyGlyph,
    slot: CGFloat = DS.Metric.iconOnlyTarget,
    bare: Bool = false,
    titleFont: Font = DS.Typography.l2,
    trackRadius: CGFloat = DS.Radius.card,
    faceAlignment: Alignment = .leading,
    iconSize: CGFloat = 13,
    action: @escaping () -> Void
  ) {
    self.title = .key(title)
    self.role = role
    self.icon = icon
    self.isLoading = isLoading
    self.iconOnly = iconOnly
    self.onGlass = onGlass
    self.isTrackWide = isTrackWide
    self.accessibilityLabel = accessibilityLabel.map(DSText.key)
    self.glyph = glyph
    self.slot = slot
    self.bare = bare
    self.titleFont = titleFont
    self.trackRadius = trackRadius
    self.faceAlignment = faceAlignment
    self.iconSize = iconSize
    self.action = action
  }
  @_disfavoredOverload
  init<S: StringProtocol>(
    title: S,
    role: Role,
    icon: Iconoir? = nil,
    isLoading: Bool = false,
    iconOnly: Bool = false,
    onGlass: Bool = false,
    isTrackWide: Bool = false,
    accessibilityLabel: String? = nil,
    glyph: CGFloat = DS.Metric.iconOnlyGlyph,
    slot: CGFloat = DS.Metric.iconOnlyTarget,
    bare: Bool = false,
    titleFont: Font = DS.Typography.l2,
    trackRadius: CGFloat = DS.Radius.card,
    faceAlignment: Alignment = .leading,
    iconSize: CGFloat = 13,
    action: @escaping () -> Void
  ) {
    self.title = .verbatim(String(title))
    self.role = role
    self.icon = icon
    self.isLoading = isLoading
    self.iconOnly = iconOnly
    self.onGlass = onGlass
    self.isTrackWide = isTrackWide
    self.accessibilityLabel = accessibilityLabel.map { .verbatim($0) }
    self.glyph = glyph
    self.slot = slot
    self.bare = bare
    self.titleFont = titleFont
    self.trackRadius = trackRadius
    self.faceAlignment = faceAlignment
    self.iconSize = iconSize
    self.action = action
  }
  var body: some View {
    content
      .accessibilityLabel(accessibilityLabel?.view ?? title.view)
  }
  @ViewBuilder private var content: some View {
    switch role {
    case .primary:
      if bare {
        Button(action: action) { face }
          .buttonStyle(.plain).disabled(isLoading)
      } else {
        Button(action: action) { face }
          .buttonStyle(.plain).background(isInactive ? DSColor.surface2 : DSColor.accentFill, in: fillShape).disabled(isLoading)
      }
    case .secondary:
      if isTrackWide {
        Button(action: action) { face }
          .buttonStyle(.plain)
          .overlay { trackStroke }.disabled(isLoading)
      } else if onGlass {
        Button(action: action) { face }.buttonStyle(.plain).disabled(isLoading)
      } else {
        Button(action: action) { face }.buttonStyle(.glass).disabled(isLoading)
      }
    case .destructive:
      if isTrackWide {
        Button(action: action) { face }
          .buttonStyle(.plain)
          .overlay { trackStroke }.disabled(isLoading)
      } else if onGlass {
        Button(action: action) { face }.buttonStyle(.plain).disabled(isLoading)
      } else {
        Button(action: action) { face }
          .buttonStyle(.glass).tint(DSColor.danger).disabled(isLoading)
      }
    }
  }
  private var trackShape: RoundedRectangle { RoundedRectangle(cornerRadius: trackRadius, style: .continuous) }
  private var fillShape: AnyShape { isTrackWide ? AnyShape(trackShape) : AnyShape(Capsule()) }
  @ViewBuilder private var trackStroke: some View { trackShape.strokeBorder(DSColor.separator, lineWidth: DS.Metric.hairline) }
  private var isInactive: Bool { !isEnabled || isLoading }
  private var face: some View {
    HStack(spacing: DS.Space.s) {
      if isLoading {
        ProgressView().controlSize(.small)
      } else if let icon { DSGlyph(icon, size: iconOnly ? glyph : iconSize) }
      if !iconOnly { title.view }
    }
    .font(titleFont).foregroundStyle(faceColor).padding(.horizontal, iconOnly ? DS.Space.s : DS.Space.l)
    .frame(
      minWidth: iconOnly ? slot : DS.Metric.tapTarget,
      maxWidth: isTrackWide ? .infinity : nil,
      minHeight: iconOnly ? DS.Metric.iconOnlyTarget : DS.Metric.tapTarget,
      alignment: iconOnly ? .center : faceAlignment
    )
    .contentShape(Rectangle())
  }
  private var faceColor: Color {
    if isInactive { return DSColor.disabled }
    switch role {
    case .primary: return bare ? DSColor.accent : DSColor.onAccent
    case .secondary: return DSColor.onSurface
    case .destructive: return DSColor.danger
    }
  }
}
struct DSSheetScaffold<Content: View>: View {
  private let title: DSText
  let content: Content
  @Environment(\.dismiss) private var dismiss
  init(title: LocalizedStringKey, @ViewBuilder content: () -> Content) {
    self.title = .key(title)
    self.content = content()
  }
  @_disfavoredOverload
  init<S: StringProtocol>(title: S, @ViewBuilder content: () -> Content) {
    self.title = .verbatim(String(title))
    self.content = content()
  }
  var body: some View {
    NavigationStack {
      content
        .navigationTitle(title.view)
        .toolbar {
          ToolbarItem(placement: .cancellationAction) {
            DSIconButton(icon: .xmark, accessibilityLabel: "Close") { dismiss() }
          }
        }
    }
  }
}
struct DSTargetList<Rows: View>: View {
  enum Layout: Sendable {
    case single
    case sections
  }
  private let title: DSText
  let layout: Layout
  private let footer: DSText?
  let loads: (@Sendable () async -> Void)?
  let rows: Rows
  init(
    title: LocalizedStringKey,
    layout: Layout = .single,
    footer: LocalizedStringKey? = nil,
    loads: (@Sendable () async -> Void)? = nil,
    @ViewBuilder rows: () -> Rows
  ) {
    self.title = .key(title)
    self.layout = layout
    self.footer = footer.map(DSText.key)
    self.loads = loads
    self.rows = rows()
  }
  @_disfavoredOverload
  init<S: StringProtocol>(
    title: S,
    layout: Layout = .single,
    footer: String? = nil,
    loads: (@Sendable () async -> Void)? = nil,
    @ViewBuilder rows: () -> Rows
  ) {
    self.title = .verbatim(String(title))
    self.layout = layout
    self.footer = footer.map { .verbatim($0) }
    self.loads = loads
    self.rows = rows()
  }
  var body: some View {
    List {
      switch layout {
      case .single:
        Section {
          rows
        } footer: { footerText }
      case .sections:
        rows
        if footer != nil {
          Section {
            EmptyView()
          } footer: { footerText }
        }
      }
    }
    .scrollContentBackground(.hidden).dsCanvas().navigationTitle(title.view)
    .task { await loads?() }
  }
  @ViewBuilder private var footerText: some View {
    if let footer { footer.view }
  }
}
struct DSListRow<Trailing: View>: View {
  let icon: Iconoir?
  private let title: DSText
  private let subtitle: DSText?
  private let tone: DSListTone
  let trailing: Trailing
  @Environment(\.isEnabled) private var isEnabled
  init(
    icon: Iconoir?,
    title: LocalizedStringKey,
    subtitle: LocalizedStringKey? = nil,
    tone: DSListTone = .standard,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.icon = icon
    self.title = .key(title)
    self.subtitle = subtitle.map(DSText.key)
    self.tone = tone
    self.trailing = trailing()
  }
  @_disfavoredOverload
  init<S: StringProtocol>(
    icon: Iconoir?,
    title: S,
    subtitle: String? = nil,
    tone: DSListTone = .standard,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.icon = icon
    self.title = .verbatim(String(title))
    self.subtitle = subtitle.map { .verbatim($0) }
    self.tone = tone
    self.trailing = trailing()
  }
  fileprivate init(
    icon: Iconoir?,
    title: DSText,
    subtitle: DSText?,
    tone: DSListTone = .standard,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.icon = icon
    self.title = title
    self.subtitle = subtitle
    self.tone = tone
    self.trailing = trailing()
  }
  var body: some View {
    HStack(spacing: DS.Space.m) {
      if let icon { DSListIcon(icon: icon, tone: tone) }
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        title.view
          .font(DS.Typography.l1).foregroundStyle(titleColor).fixedSize(horizontal: false, vertical: true)
        if let subtitle {
          subtitle.view
            .font(DS.Typography.supporting).foregroundStyle(DSColor.tertiaryLabel).fixedSize(horizontal: false, vertical: true)
        }
      }
      .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
      Spacer(minLength: DS.Space.s)
      trailing
    }
    .contentShape(Rectangle())
  }
  private var titleColor: Color {
    guard isEnabled else { return DSColor.disabled }
    return tone == .destructive ? DSColor.danger : DSColor.onSurface
  }
}
extension DSListRow where Trailing == EmptyView {
  init(icon: Iconoir?, title: LocalizedStringKey, subtitle: LocalizedStringKey? = nil, tone: DSListTone = .standard) {
    self.init(icon: icon, title: title, subtitle: subtitle, tone: tone) { EmptyView() }
  }
  @_disfavoredOverload
  init<S: StringProtocol>(icon: Iconoir?, title: S, subtitle: String? = nil, tone: DSListTone = .standard) {
    self.init(icon: icon, title: title, subtitle: subtitle, tone: tone) { EmptyView() }
  }
}
enum DSListTone: Sendable {
  case standard
  case warning
  case destructive
}
struct DSListIcon: View {
  let icon: Iconoir
  var tone: DSListTone = .standard
  @Environment(\.isEnabled) private var isEnabled
  var body: some View {
    DSGlyph(icon, size: DS.Metric.listGlyph).foregroundStyle(glyphColor).frame(width: DS.Metric.listIconColumn)
      .accessibilityHidden(true)
  }
  private var glyphColor: Color {
    guard isEnabled else { return DSColor.disabled }
    switch tone {
    case .standard: return DSColor.secondaryLabel
    case .warning: return DSColor.warning
    case .destructive: return DSColor.danger
    }
  }
}
struct DSListAccessory: View {
  enum Kind: Sendable {
    case disclosure
    case external
  }
  let kind: Kind
  var body: some View {
    DSGlyph(kind == .disclosure ? .navArrowRight : .openNewWindow, size: DS.Metric.iconGlyph)
      .foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
  }
}
struct DSListFold<Trailing: View>: View {
  let icon: Iconoir?
  private let title: DSText
  private let subtitle: DSText?
  @Binding var isOpen: Bool
  let trailing: Trailing
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  init(
    icon: Iconoir?,
    title: LocalizedStringKey,
    subtitle: LocalizedStringKey? = nil,
    isOpen: Binding<Bool>,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.icon = icon
    self.title = .key(title)
    self.subtitle = subtitle.map(DSText.key)
    self._isOpen = isOpen
    self.trailing = trailing()
  }
  @_disfavoredOverload
  init<S: StringProtocol>(
    icon: Iconoir?,
    title: S,
    subtitle: String? = nil,
    isOpen: Binding<Bool>,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.icon = icon
    self.title = .verbatim(String(title))
    self.subtitle = subtitle.map { .verbatim($0) }
    self._isOpen = isOpen
    self.trailing = trailing()
  }
  init(
    icon: Iconoir?,
    title: LocalizedStringKey,
    subtitleText: String,
    isOpen: Binding<Bool>,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.icon = icon
    self.title = .key(title)
    self.subtitle = .verbatim(subtitleText)
    self._isOpen = isOpen
    self.trailing = trailing()
  }
  init(
    icon: Iconoir?,
    title: LocalizedStringKey,
    runtimeSubtitle: String,
    isOpen: Binding<Bool>,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.init(
      icon: icon,
      title: title,
      subtitleText: NSLocalizedString(runtimeSubtitle, comment: ""),
      isOpen: isOpen,
      trailing: trailing)
  }
  var body: some View {
    Button {
      withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { isOpen.toggle() }
    } label: {
      DSListRow(icon: icon, title: title, subtitle: subtitle) {
        HStack(spacing: DS.Space.s) {
          trailing
          DSFoldChevron(isOpen: isOpen, tone: .tertiaryLabel)
        }
      }
    }
    .accessibilityValue(isOpen ? String(localized: "expanded") : String(localized: "collapsed"))
  }
}
extension DSListFold where Trailing == EmptyView {
  init(icon: Iconoir?, title: LocalizedStringKey, subtitle: LocalizedStringKey? = nil, isOpen: Binding<Bool>) {
    self.init(icon: icon, title: title, subtitle: subtitle, isOpen: isOpen) { EmptyView() }
  }
  @_disfavoredOverload
  init<S: StringProtocol>(icon: Iconoir?, title: S, subtitle: String? = nil, isOpen: Binding<Bool>) {
    self.init(icon: icon, title: title, subtitle: subtitle, isOpen: isOpen) { EmptyView() }
  }
  init(icon: Iconoir?, title: LocalizedStringKey, runtimeSubtitle: String, isOpen: Binding<Bool>) {
    self.init(icon: icon, title: title, runtimeSubtitle: runtimeSubtitle, isOpen: isOpen) { EmptyView() }
  }
}
struct DSListHeader: View {
  private let text: DSText
  init(_ text: LocalizedStringKey) { self.text = .key(text) }
  @_disfavoredOverload
  init<S: StringProtocol>(_ text: S) { self.text = .verbatim(String(text)) }
  var body: some View {
    text.view
      .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).textCase(nil).accessibilityAddTraits(.isHeader)
  }
}
struct DSListFooter: View {
  private let text: DSText
  init(_ text: LocalizedStringKey) { self.text = .key(text) }
  @_disfavoredOverload
  init<S: StringProtocol>(_ text: S) { self.text = .verbatim(String(text)) }
  var body: some View {
    text.view
      .font(DS.Typography.supporting).foregroundStyle(DSColor.tertiaryLabel).fixedSize(horizontal: false, vertical: true)
  }
}
extension View {
  func dsListRows() -> some View { listRowBackground(DSColor.surface1) }
  func dsSettingsRows() -> some View {
    listRowBackground(DSColor.surface1)
      .listRowInsets(
        EdgeInsets(
          top: DS.Metric.settingsRowInset,
          leading: DS.Metric.contentInset,
          bottom: DS.Metric.settingsRowInset,
          trailing: DS.Metric.contentInset))
  }
}
private extension DSStatusRole {
  var accessibilityLabel: String {
    switch self {
    case .ok: return "connected"
    case .running: return "working"
    case .warning: return "attention"
    case .danger: return "failed"
    case .neutral: return "idle"
    case .accent: return "connecting"
    }
  }
}
private func dsAdaptive(light: UInt32, dark: UInt32) -> Color {
  Color(uiColor: UIColor { traits in
    UIColor(dsHex: traits.userInterfaceStyle == .dark ? dark : light)
  })
}
private extension UIColor {
  convenience init(dsHex hex: UInt32) {
    self.init(
      red: CGFloat((hex >> 16) & 0xFF) / 255,
      green: CGFloat((hex >> 8) & 0xFF) / 255,
      blue: CGFloat(hex & 0xFF) / 255,
      alpha: 1)
  }
}
enum DSRelativeTime {
  static let locale = Locale(identifier: Bundle.main.preferredLocalizations.first ?? "en")
  static func string(_ date: Date, presentation: Date.RelativeFormatStyle.Presentation = .named) -> String {
    Date.RelativeFormatStyle(presentation: presentation, unitsStyle: .wide)
      .locale(locale).format(date)
  }
  static func stamp(_ date: Date) -> String {
    Date.FormatStyle(date: .abbreviated, time: .shortened)
      .locale(locale).format(date)
  }
}
