import Iconoir
import PhotosUI
import RemoteKit
import SwiftUI
import UIKit
import UniformTypeIdentifiers
struct ComposerControlBar<Leading: View, Trailing: View>: View {
  let permission: PermissionChipData?
  let model: ModelChipData?
  let permissionEnabled: Bool
  let modelEnabled: Bool
  let leading: Leading
  let trailing: Trailing
  let onAdd: () -> Void
  let onPermission: () -> Void
  let onModel: () -> Void
  init(
    permission: PermissionChipData?,
    model: ModelChipData?,
    permissionEnabled: Bool,
    modelEnabled: Bool,
    onAdd: @escaping () -> Void,
    onPermission: @escaping () -> Void,
    onModel: @escaping () -> Void,
    @ViewBuilder leading: () -> Leading,
    @ViewBuilder trailing: () -> Trailing
  ) {
    self.permission = permission
    self.model = model
    self.permissionEnabled = permissionEnabled
    self.modelEnabled = modelEnabled
    self.onAdd = onAdd
    self.onPermission = onPermission
    self.onModel = onModel
    self.leading = leading()
    self.trailing = trailing()
  }
  var body: some View {
    HStack(spacing: DS.Space.xxs) {
      leading
      if let permission { PermissionChip(data: permission, isEnabled: permissionEnabled, action: onPermission) }
      Spacer(minLength: 0)
      if let model { ModelChip(data: model, isEnabled: modelEnabled, action: onModel) }
      trailing
    }
    .frame(minHeight: DS.Metric.tapTarget)
  }
}
struct PermissionChipData: Equatable {
  let name: String
  let isCustom: Bool
}
struct ModelChipData: Equatable {
  let shortName: String
  let effortName: String?
}
private struct PermissionChip: View {
  let data: PermissionChipData
  let isEnabled: Bool
  let action: () -> Void
  var body: some View {
    ChipButton(accessibilityLabel: "Permission mode", accessibilityValue: valueText, isEnabled: isEnabled, action: action) {
      glyph
    }
  }
  private var glyph: some View {
    DSGlyph(data.isCustom ? .settings : .shieldCheck, size: DS.Metric.composerGlyph)
      .foregroundStyle(isEnabled ? DSColor.supporting : DSColor.disabled)
  }
  private var valueText: String {
    data.isCustom
      ? String(format: NSLocalizedString("%@, custom", comment: ""), data.name)
      : data.name
  }
}
private struct ModelChip: View {
  let data: ModelChipData
  let isEnabled: Bool
  let action: () -> Void
  var body: some View {
    ChipButton(
      accessibilityLabel: String(localized: "Model and thinking effort"),
      accessibilityValue: valueText,
      isEnabled: isEnabled,
      action: action
    ) { glyph }
  }
  private var glyph: some View {
    DSGlyph(.cpu, size: DS.Metric.composerGlyph).foregroundStyle(isEnabled ? DSColor.supporting : DSColor.disabled)
  }
  private var valueText: String {
    [data.shortName, data.effortName].compactMap { $0 }.joined(separator: ", ")
  }
}
private struct ChipButton<Label: View>: View {
  let accessibilityLabel: String
  let accessibilityValue: String
  let isEnabled: Bool
  let action: () -> Void
  @ViewBuilder let label: Label
  var body: some View {
    Button(action: action) {
      label
        .foregroundStyle(isEnabled ? DSColor.onSurface : DSColor.disabled)
        .frame(minWidth: DS.Metric.composerSlot, minHeight: DS.Metric.iconOnlyTarget).contentShape(Rectangle())
    }
    .buttonStyle(.plain).disabled(!isEnabled).accessibilityLabel(accessibilityLabel).accessibilityValue(accessibilityValue)
  }
}
struct UsageLine: View {
  let totals: UsageTotals
  let onOpen: () -> Void
  var body: some View {
    Button(action: onOpen) { readings }
      .buttonStyle(.plain).frame(maxWidth: .infinity).contentShape(Rectangle().inset(by: -DS.Space.m)).contentShape(Rectangle())
      .accessibilityLabel(accessibilityText).accessibilityHint(String(localized: "Opens the session's token usage and balance"))
      .accessibilityIdentifier("usage-line")
  }
  private var readings: some View {
    Group {
      if hasAnyReading {
        ViewThatFits(in: .horizontal) {
          line(showsWork: true, showsSteps: true, showsCache: true)
          line(showsWork: true, showsSteps: false, showsCache: true)
          line(showsWork: true, showsSteps: false, showsCache: false)
          line(showsWork: false, showsSteps: false, showsCache: false)
          contextOnly
        }
      } else { Text("—").lineLimit(1) }
    }
    .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).frame(maxWidth: .infinity, alignment: .center)
  }
  private var hasAnyReading: Bool {
    totals.cumulativeTokens != nil || totals.contextTokens != nil || workText(showsSteps: true) != nil
  }
  private func line(showsWork: Bool, showsSteps: Bool, showsCache: Bool) -> some View {
    HStack(spacing: DS.Space.m) {
      if showsWork, let workText = workText(showsSteps: showsSteps) { group(.dashboard, workText) }
      if let total = totals.cumulativeTokens { group(.database, spendText(total, showsCache: showsCache)) }
      if let context = totals.contextTokens { group(.percentageCircle, String(localized: "ctx \(WireSize.tokens(context))")) }
    }
    .lineLimit(1)
  }
  private func group(_ glyph: Iconoir, _ text: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.xs) {
      DSGlyph(glyph, size: 11).dsOpticalMark(.l4)
      Text(text)
    }
  }
  private var contextOnly: some View {
    Text(totals.contextTokens.map { String(localized: "ctx \(WireSize.tokens($0))") } ?? "—")
      .lineLimit(1)
  }
  private func workText(showsSteps: Bool) -> String? {
    var parts: [String] = []
    if totals.turnCount > 0 { parts.append(String(format: NSLocalizedString("%lld turns", comment: ""), totals.turnCount)) }
    if showsSteps, totals.stepCount > 0 {
      parts.append(String(format: NSLocalizedString("%lld steps", comment: ""), totals.stepCount))
    }
    if parts.isEmpty {
      if let turn = totals.turn { parts.append(String(format: NSLocalizedString("turn %lld", comment: ""), turn)) }
      if let step = totals.step { parts.append(String(format: NSLocalizedString("step %lld", comment: ""), step)) }
    }
    if let speed = totals.tokensPerSecond {
      parts.append(String(format: NSLocalizedString("%lld tok/s", comment: ""), Int(speed.rounded())))
    }
    return parts.isEmpty ? nil : parts.joined(separator: " · ")
  }
  private func spendText(_ total: Int, showsCache: Bool) -> String {
    let spend = String(format: NSLocalizedString("%@ tok", comment: ""), WireSize.tokens(total))
    guard showsCache, let share = totals.cacheShare else { return spend }
    return String(format: NSLocalizedString("%1$@ · %2$lld%% cached", comment: ""), spend, percent(share))
  }
  private func percent(_ share: Double) -> Int { Int((share * 100).rounded()) }
  private var accessibilityText: String {
    var parts: [String] = []
    if let spoken = workText(showsSteps: true) { parts.append(spoken) }
    if let total = totals.cumulativeTokens {
      parts.append(String(format: NSLocalizedString("%lld tokens so far", comment: ""), total))
    }
    if let share = totals.cacheShare {
      parts.append(String(format: NSLocalizedString("%lld percent cached", comment: ""), percent(share)))
    }
    if let speed = totals.tokensPerSecond {
      parts.append(String(format: NSLocalizedString("%lld tokens per second", comment: ""), Int(speed.rounded())))
    }
    if let context = totals.contextTokens {
      parts.append(String(format: NSLocalizedString("%lld tokens in context", comment: ""), context))
    }
    return parts.isEmpty ? String(localized: "no token readings yet") : parts.joined(separator: ", ")
  }
}
@MainActor
@Observable
final class ComposerDraftFocus {
  fileprivate weak var view: ComposerDraftTextView?
  fileprivate(set) var isEditing = false
  func resign() { view?.resignFirstResponder() }
  func focus() { view?.becomeFirstResponder() }
}
struct ComposerDraftField: UIViewRepresentable {
  @Binding var text: String
  let placeholder: String
  let isEditable: Bool
  let focus: ComposerDraftFocus
  var cursorUTF16: Int? = nil
  var onCursorChange: (Int) -> Void = { _ in }
  var onPasteImages: ([UIImage]) -> Void = { _ in }
  @Environment(\.dynamicTypeSize) private var typeSize
  private var lineCap: Int { typeSize.isAccessibilitySize ? 3 : 5 }
  private static func uiFont() -> UIFont { UIFont.preferredFont(forTextStyle: .body) }
  static func lineBox(for font: UIFont) -> CGFloat {
    let storage = NSTextStorage(string: "Ag", attributes: [.font: font])
    let manager = NSLayoutManager()
    let container = NSTextContainer(size: CGSize(width: 320, height: CGFloat.greatestFiniteMagnitude))
    container.lineFragmentPadding = 0
    manager.addTextContainer(container)
    storage.addLayoutManager(manager)
    manager.ensureLayout(for: container)
    return max(manager.lineFragmentRect(forGlyphAt: 0, effectiveRange: nil).height, font.lineHeight)
  }
  private static func verticalInset(lineBox: CGFloat) -> CGFloat { max(DS.Space.s, (DS.Metric.tapTarget - lineBox) / 2) }
  static var textInset: CGFloat { verticalInset(lineBox: lineBox(for: uiFont())) }
  func makeUIView(context: Context) -> ComposerDraftTextView {
    let view = ComposerDraftTextView()
    view.delegate = context.coordinator
    // TextKit 1 on purpose: the height this field reports is measured with the same
    _ = view.layoutManager
    view.isScrollEnabled = true
    view.backgroundColor = .clear
    view.textContainer.lineFragmentPadding = 0
    view.contentInsetAdjustmentBehavior = .never
    view.adjustsFontForContentSizeCategory = true
    view.accessibilityIdentifier = "ComposerDraft"
    view.accessibilityLabel = placeholder
    let coordinator = context.coordinator
    view.onPasteImages = { [weak coordinator] images in
      coordinator?.parent.onPasteImages(images)
    }
    view.onCursorChange = { [weak coordinator] offset in
      coordinator?.parent.onCursorChange(offset)
    }
    focus.view = view
    configure(view)
    return view
  }
  func updateUIView(_ view: ComposerDraftTextView, context: Context) {
    context.coordinator.parent = self
    if focus.view !== view { focus.view = view }
    configure(view)
    if view.text != text {
      view.text = text
      if let cursorUTF16 {
        let location = max(0, min(cursorUTF16, text.utf16.count))
        view.selectedRange = NSRange(location: location, length: 0)
      }
      view.revealCaret()
    }
    view.settleScrollPosition()
  }
  private func configure(_ view: ComposerDraftTextView) {
    let font = Self.uiFont()
    if view.font != font { view.font = font }
    let vertical = Self.verticalInset(lineBox: Self.lineBox(for: font))
    let insets = UIEdgeInsets(top: vertical, left: DS.Space.m, bottom: vertical, right: DS.Space.m)
    if view.textContainerInset != insets {
      view.textContainerInset = insets
      view.invalidateLayoutCache()
    }
    if view.isEditable != isEditable { view.isEditable = isEditable }
    if view.isSelectable != isEditable { view.isSelectable = isEditable }
  }
  func sizeThatFits(_ proposal: ProposedViewSize, uiView: ComposerDraftTextView, context: Context) -> CGSize? {
    let width = proposal.width ?? uiView.bounds.width
    guard width > 0, width.isFinite else { return nil }
    let font = uiView.font ?? Self.uiFont()
    let vertical = Self.verticalInset(lineBox: Self.lineBox(for: font))
    let layout = uiView.layout(forWidth: width)
    let needed = layout.content + 2 * vertical
    let minimum = layout.lineBox + 2 * vertical
    let cap = CGFloat(lineCap) * layout.lineBox + 2 * vertical
    return CGSize(width: width, height: min(max(needed, minimum), cap))
  }
  func makeCoordinator() -> Coordinator { Coordinator(self) }
  final class Coordinator: NSObject, UITextViewDelegate {
    var parent: ComposerDraftField
    init(_ parent: ComposerDraftField) { self.parent = parent }
    func textViewDidBeginEditing(_ textView: UITextView) { parent.focus.isEditing = true }
    func textViewDidEndEditing(_ textView: UITextView) { parent.focus.isEditing = false }
    func textViewDidChange(_ textView: UITextView) {
      guard let field = textView as? ComposerDraftTextView else { return }
      if parent.text != field.text { parent.text = field.text }
      parent.onCursorChange(textView.selectedRange.location)
      field.revealCaret()
    }
    func textViewDidChangeSelection(_ textView: UITextView) {
      guard let field = textView as? ComposerDraftTextView else { return }
      parent.onCursorChange(textView.selectedRange.location)
      field.revealCaret()
    }
    func textView(_ textView: UITextView, editMenuForTextIn range: NSRange, suggestedActions: [UIMenuElement]) -> UIMenu? {
      editMenu(textView, adding: suggestedActions)
    }
    func textView(
      _ textView: UITextView,
      editMenuForTextInRanges ranges: [NSValue],
      suggestedActions: [UIMenuElement]
    ) -> UIMenu? { editMenu(textView, adding: suggestedActions) }
    private func editMenu(_ textView: UITextView, adding suggestedActions: [UIMenuElement]) -> UIMenu? {
      guard UIPasteboard.general.hasImages else { return nil }
      let pasteImage = UIAction(title: String(localized: "Paste Image")) { [weak textView] _ in
        guard let field = textView as? ComposerDraftTextView,
              let images = UIPasteboard.general.images, !images.isEmpty else { return }
        field.onPasteImages?(images)
      }
      return UIMenu(children: suggestedActions + [pasteImage])
    }
  }
}
final class ComposerDraftTextView: UITextView {
  @MainActor var onPasteImages: (([UIImage]) -> Void)?
  @MainActor var onCursorChange: ((Int) -> Void)?
  private var settling = false
  private var cached: (text: String, width: CGFloat, font: UIFont, layout: DraftLayout)?
  struct DraftLayout {
    var content: CGFloat
    var lineBox: CGFloat
    var lineEnds: [CGFloat]
  }
  func layout(forWidth width: CGFloat) -> DraftLayout {
    let font = font ?? UIFont.preferredFont(forTextStyle: .body)
    if let cached, cached.text == text, cached.width == width, cached.font == font { return cached.layout }
    let textWidth = max(1, width - textContainerInset.left - textContainerInset.right)
    let storage = NSTextStorage(string: text, attributes: [.font: font])
    let manager = NSLayoutManager()
    let container = NSTextContainer(size: CGSize(width: textWidth, height: CGFloat.greatestFiniteMagnitude))
    container.lineFragmentPadding = 0
    container.widthTracksTextView = false
    manager.addTextContainer(container)
    storage.addLayoutManager(manager)
    manager.ensureLayout(for: container)
    var ends: [CGFloat] = []
    var glyph = 0
    while glyph < manager.numberOfGlyphs {
      var glyphRange = NSRange()
      let fragment = manager.lineFragmentRect(forGlyphAt: glyph, effectiveRange: &glyphRange)
      ends.append(fragment.maxY)
      let next = NSMaxRange(glyphRange)
      if next <= glyph { break }
      glyph = next
    }
    if manager.extraLineFragmentTextContainer != nil { ends.append(manager.extraLineFragmentRect.maxY) }
    let lineBox = max(ends.first ?? 0, ComposerDraftField.lineBox(for: font))
    if ends.isEmpty { ends = [lineBox] }
    let laid = DraftLayout(content: max(ends[ends.count - 1], lineBox), lineBox: lineBox, lineEnds: ends)
    cached = (text, width, font, laid)
    return laid
  }
  func invalidateLayoutCache() { cached = nil }
  override func paste(_ sender: Any?) {
    super.paste(sender)
    guard UIPasteboard.general.hasImages else { return }
    let images = UIPasteboard.general.images ?? []
    guard !images.isEmpty else { return }
    onPasteImages?(images)
  }
  func measuredHeight(forWidth width: CGFloat) -> CGFloat {
    layout(forWidth: width).content + textContainerInset.top + textContainerInset.bottom
  }
  func settleScrollPosition() {
    guard !settling else { return }
    settling = true
    defer { settling = false }
    let content = measuredHeight(forWidth: bounds.width)
    let maximum = max(0, content - bounds.height)
    if maximum <= 0.5 {
      if contentOffset != .zero { setContentOffset(.zero, animated: false) }
    } else if contentOffset.y > maximum + 0.5 {
      setContentOffset(CGPoint(x: 0, y: maximum), animated: false)
    } else if contentOffset.y < -0.5 { setContentOffset(.zero, animated: false) }
  }
  func revealCaret() {
    guard isFirstResponder, let range = selectedTextRange else { return }
    let content = measuredHeight(forWidth: bounds.width)
    let maximum = max(0, content - bounds.height)
    guard maximum > 0.5 else {
      if contentOffset != .zero { setContentOffset(.zero, animated: false) }
      return
    }
    let caret = caretRect(for: range.end)
    guard caret.height > 0 else { return }
    if caret.maxY + textContainerInset.bottom > contentOffset.y + bounds.height + 0.5 {
      setContentOffset(CGPoint(x: 0, y: min(maximum, caret.maxY + textContainerInset.bottom - bounds.height)), animated: false)
    } else if caret.minY < contentOffset.y - 0.5 {
      setContentOffset(CGPoint(x: 0, y: max(0, caret.minY - textContainerInset.top)), animated: false)
    }
  }
  override func layoutSubviews() {
    super.layoutSubviews()
    settleScrollPosition()
  }
}
struct DraftAttachmentStrip: View {
  let attachments: [DraftAttachment]
  let isEnabled: Bool
  let onRemove: (UUID) -> Void
  var body: some View {
    ScrollView(.horizontal, showsIndicators: false) {
      HStack(spacing: DS.Space.s) {
        ForEach(attachments) { attachment in
          HStack(spacing: DS.Space.s) {
            thumbnail(attachment)
            VStack(alignment: .leading, spacing: DS.Space.xxs) {
              Text(attachment.name ?? String(localized: "image")).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
                .lineLimit(1).truncationMode(.middle)
              Text(WireSize.text(attachment.byteSize)).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
            }
            .frame(maxWidth: DS.Metric.sheetMaxWidth, alignment: .leading)
            DSIconButton(
              icon: .xmarkCircle,
              accessibilityLabel: "Remove \(attachment.name ?? "attachment")",
              tint: DSColor.supporting
            ) { onRemove(attachment.id) }
            .disabled(!isEnabled)
          }
          .padding(.leading, DS.Space.s).padding(.trailing, DS.Space.xs).padding(.vertical, DS.Space.xs)
          .dsContentSurface(DS.Radius.chip)
        }
      }
    }
    .frame(minHeight: DS.Metric.tapTarget + DS.Space.s)
  }
  @ViewBuilder private func thumbnail(_ attachment: DraftAttachment) -> some View {
    if let data = attachment.thumbnail, let image = UIImage(data: data) {
      Image(uiImage: image).resizable().scaledToFill().frame(width: 32, height: 32)
        .clipShape(RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous)).accessibilityHidden(true)
    } else {
      DSGlyph(AttachmentMedia.symbol(for: attachment.mediaType), size: DS.Metric.iconGlyph).foregroundStyle(DSColor.supporting)
        .frame(width: 32, height: 32).accessibilityHidden(true)
    }
  }
}
struct DraftFileStrip: View {
  let files: [PendingFileAttachment]
  let isEnabled: Bool
  let onRemove: (UUID) -> Void
  var body: some View {
    ScrollView(.horizontal, showsIndicators: false) {
      HStack(spacing: DS.Space.s) {
        ForEach(files) { file in
          HStack(spacing: DS.Space.s) {
            DSGlyph(.page, size: DS.Metric.iconGlyph).foregroundStyle(DSColor.supporting)
              .frame(width: 32, height: 32).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: DS.Space.xxs) {
              Text(file.name).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
                .lineLimit(1).truncationMode(.middle)
              Text(WireSize.text(file.byteSize)).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
            }
            .frame(maxWidth: DS.Metric.sheetMaxWidth, alignment: .leading)
            DSIconButton(
              icon: .xmarkCircle,
              accessibilityLabel: "Remove " + file.name,
              tint: DSColor.supporting
            ) { onRemove(file.id) }
            .disabled(!isEnabled).accessibilityIdentifier("remove-file-attachment")
          }
          .padding(.leading, DS.Space.s).padding(.trailing, DS.Space.xs).padding(.vertical, DS.Space.xs)
          .dsContentSurface(DS.Radius.chip)
        }
      }
    }
    .frame(minHeight: DS.Metric.tapTarget + DS.Space.s)
  }
}
struct ProseQuoteStrip: View {
  let quotes: [ProseQuote]
  let goesToNewThread: Bool
  let onRemove: (UUID) -> Void
  let onToggleTarget: () -> Void
  @State private var expanded: Set<UUID> = []
  var body: some View {
    ScrollView(.horizontal, showsIndicators: false) {
      HStack(alignment: .top, spacing: DS.Space.s) {
        if goesToNewThread {
          Button(action: onToggleTarget) {
            Text("New thread").font(DS.Typography.l2).foregroundStyle(DSColor.accentText).padding(.horizontal, DS.Space.s)
              .padding(.vertical, DS.Space.xs).dsContentSurface(DS.Radius.chip)
          }
          .buttonStyle(.plain).accessibilityLabel("Sending in a new thread. Tap to send in this conversation instead")
        }
        ForEach(quotes) { quote in
          capsule(quote)
        }
      }
    }
    .frame(minHeight: DS.Metric.tapTarget + DS.Space.s)
  }
  private func capsule(_ quote: ProseQuote) -> some View {
    HStack(alignment: .top, spacing: DS.Space.s) {
      Button {
        if expanded.contains(quote.id) { expanded.remove(quote.id) } else { expanded.insert(quote.id) }
      } label: {
        Text(quote.text).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).multilineTextAlignment(.leading)
          .lineLimit(expanded.contains(quote.id) ? nil : 2).frame(maxWidth: 220, alignment: .leading)
      }
      .buttonStyle(.plain)
      .accessibilityLabel(expanded.contains(quote.id) ? "Collapse the quoted passage" : "Read the whole quoted passage")
      DSIconButton(icon: .xmarkCircle, accessibilityLabel: "Remove the quoted passage", tint: DSColor.supporting) {
        onRemove(quote.id)
      }
    }
    .padding(.leading, DS.Space.s).padding(.trailing, DS.Space.xs).padding(.vertical, DS.Space.xs)
    .dsContentSurface(DS.Radius.chip)
  }
}
enum AttachmentMedia {
  static func symbol(for mediaType: String) -> Iconoir {
    let lower = mediaType.lowercased()
    guard lower.hasPrefix("image/") else { return .page }
    return lower == "image/gif" ? .mediaImageList : .mediaImage
  }
  static func mediaType(for url: URL) -> String? {
    guard let type = UTType(filenameExtension: url.pathExtension.lowercased()),
          let mime = type.preferredMIMEType,
          AttachmentLimits.isSupported(mediaType: mime) else { return nil }
    return mime
  }
  static func fileExtension(for mediaType: String) -> String {
    switch mediaType.lowercased() {
    case "image/jpeg": return "jpg"
    case "image/webp": return "webp"
    case "image/gif": return "gif"
    default: return "png"
    }
  }
}
enum AttachmentLoader {
  static let thumbnailEdge: CGFloat = 128
  static func draft(fromImage data: Data, mediaTypeHint: String?, name: String?) -> DraftAttachment? {
    let image = UIImage(data: data)
    let fallbackName = { (mediaType: String) in
      "photo.\(AttachmentMedia.fileExtension(for: mediaType))"
    }
    if let hint = mediaTypeHint, AttachmentLimits.isSupported(mediaType: hint), !data.isEmpty {
      return DraftAttachment(
        mediaType: hint,
        data: data,
        name: (name?.isEmpty == false) ? name : fallbackName(hint),
        thumbnail: image.flatMap { thumbnailData(from: $0) }
      )
    }
    guard let image, let jpeg = image.jpegData(compressionQuality: 0.9) else { return nil }
    return DraftAttachment(
      mediaType: "image/jpeg",
      data: jpeg,
      name: (name?.isEmpty == false) ? (name! as NSString).deletingPathExtension + ".jpg" : fallbackName("image/jpeg"),
      thumbnail: thumbnailData(from: image)
    )
  }
  static func draft(fromFile url: URL) -> DraftAttachment? {
    guard let data = try? Data(contentsOf: url) else { return nil }
    let mediaType = AttachmentMedia.mediaType(for: url)
    return draft(fromImage: data, mediaTypeHint: mediaType, name: url.lastPathComponent)
  }
  static func thumbnailData(from image: UIImage, edge: CGFloat = thumbnailEdge) -> Data? {
    let size = image.size
    guard size.width > 0, size.height > 0 else { return nil }
    let scale = min(1, edge / max(size.width, size.height))
    let target = CGSize(width: size.width * scale, height: size.height * scale)
    let renderer = UIGraphicsImageRenderer(size: target)
    let scaled = renderer.image { _ in
      image.draw(in: CGRect(origin: .zero, size: target))
    }
    return scaled.jpegData(compressionQuality: 0.7)
  }
}
enum AttachmentSizeGate {
  static func refusal(_ attachment: DraftAttachment) -> String? { AttachmentLimits.perAttachmentRefusal(attachment).map(line) }
  static func line(_ rejection: AttachmentRejection) -> String {
    String(
      format: NSLocalizedString("%1$@ is over the %2$@ per-attachment limit (%3$@ of base64); it was not added.", comment: ""),
      rejection.name,
      WireSize.text(AttachmentLimits.maxBase64Bytes),
      WireSize.text(rejection.base64Bytes))
  }
}
enum PasteboardImport {
  struct Result {
    var drafts: [DraftAttachment] = []
    var refusal: String?
  }
  static func drafts(from images: [UIImage]) -> Result {
    var result = Result()
    for (offset, image) in images.enumerated() {
      let name = images.count == 1 ? "pasted.jpg" : "pasted-\(offset + 1).jpg"
      guard let jpeg = image.jpegData(compressionQuality: 0.9),
            let draft = AttachmentLoader.draft(fromImage: jpeg, mediaTypeHint: "image/jpeg", name: name) else {
        result.refusal = String(localized: "the pasted picture could not be encoded")
        continue
      }
      if let refusal = AttachmentSizeGate.refusal(draft) {
        result.refusal = refusal
        continue
      }
      result.drafts.append(draft)
    }
    return result
  }
}
struct MessageAttachmentRow: View {
  @Environment(AppModel.self) private var model
  let attachments: [MessageAttachment]
  var body: some View {
    ScrollView(.horizontal, showsIndicators: false) {
      HStack(spacing: DS.Space.s) {
        ForEach(attachments) { attachment in
          MessageAttachmentTile(attachment: attachment)
        }
      }
    }
    .dsLeading()
  }
}
private struct MessageAttachmentTile: View {
  @Environment(AppModel.self) private var model
  let attachment: MessageAttachment
  @State private var image: UIImage?
  @State private var failed = false
  var body: some View {
    Group {
      if let image {
        Image(uiImage: image).resizable().scaledToFill().frame(width: DS.Metric.avatarLarge, height: DS.Metric.avatarLarge)
          .clipShape(RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous))
      } else {
        VStack(spacing: DS.Space.xxs) {
          DSGlyph(failed ? .mediaImageXmark : AttachmentMedia.symbol(for: attachment.mediaType), size: DS.Metric.iconGlyph)
            .foregroundStyle(failed ? DSStatusRole.warning.color : DSColor.supporting)
          Text(attachment.name ?? (failed ? String(localized: "unavailable") : String(localized: "image")))
            .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.middle)
        }
        .frame(width: DS.Metric.avatarLarge, height: DS.Metric.avatarLarge)
        .background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.card, style: .continuous))
      }
    }
    .accessibilityLabel(attachment.name ?? (isImage ? String(localized: "attached image") : String(localized: "attachment")))
    .task(id: model.store.link.isLive ? model.store.toolImages.generation : nil) { await load() }
    .onChange(of: model.store.remoteAttachments[attachment.attachmentID]) { _, data in
      guard let data, image == nil else { return }
      image = UIImage(data: data)
    }
  }
  private var isImage: Bool { AttachmentLimits.isSupported(mediaType: attachment.mediaType) }
  private func load() async {
    guard attachment.isFetchable, isImage else { return }
    failed = false
    if let bytes = model.store.attachmentBytes(attachment.attachmentID) {
      image = UIImage(data: bytes)
      return
    }
    guard model.store.link.isLive else { return }
    await model.store.loadAttachment(attachment)
    guard !Task.isCancelled else { return }
    if let bytes = model.store.attachmentBytes(attachment.attachmentID) {
      image = UIImage(data: bytes)
    } else if model.store.attachmentFailures.contains(attachment.attachmentID) { failed = true }
  }
}
enum ComposerSheet: String, Identifiable {
  case permissions
  case models
  case attachments
  var id: String { rawValue }
  var title: String {
    switch self {
    case .permissions: return String(localized: "Permission mode")
    case .models: return String(localized: "Model")
    case .attachments: return String(localized: "Attach an image")
    }
  }
}
private struct ChoiceRow: View {
  let name: String
  let detail: String?
  let selected: Bool
  init(name: String, detail: String? = nil, selected: Bool) {
    self.name = name
    self.detail = detail
    self.selected = selected
  }
  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(name).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
        if let detail, !detail.isEmpty {
          Text(detail).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        }
      }
      Spacer(minLength: DS.Space.s)
      if selected {
        DSGlyph(.check, size: 13).foregroundStyle(DSStatusRole.accent.textColor)
          .accessibilityLabel(String(localized: "Selected")).dsOpticalMark(.l1)
      }
    }
    .contentShape(Rectangle())
  }
}
struct PermissionSheet: View {
  let state: SessionPermissions
  let isEnabled: Bool
  let isRunning: Bool
  let onPick: (String) -> Void
  let onClose: () -> Void
  var body: some View {
    DSSheetScaffold(title: "Permission mode") {
      List {
        Section {
          ForEach(state.options) { option in
            Button {
              onPick(option.id)
              onClose()
            } label: { ChoiceRow(name: option.name, detail: option.description, selected: option.id == state.current.id) }
            .disabled(!isEnabled)
          }
        } header: {
          Text("Presets")
        } footer: {
          Text(isRunning
            ? String(localized: "A turn is running. A new mode applies to the next turn; a tool already waiting on an answer is decided on the approval card.")
            : String(localized: "The change applies to the next turn. Live tools already waiting on an answer are decided on the approval card."))
        }
        Section {
          if state.custom {
            ChoiceRow(
              name: state.current.displayName,
              detail: String(localized: "The live state matches no preset. Pick one above to make it a preset again."),
              selected: true
            )
          }
          knobs
        } header: { Text("In force now") }
      }
    }
  }
  @ViewBuilder private var knobs: some View {
    if let sandbox = state.current.sandbox { knob("Sandbox", sandbox) }
    if let approval = state.current.approval { knob("Approval", approval) }
  }
  private func knob(_ title: LocalizedStringKey, _ value: String) -> some View {
    HStack {
      Text(title).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
      Spacer(minLength: DS.Space.s)
      Text(value).font(DS.Typography.l2.monospaced()).foregroundStyle(DSColor.onSurface)
    }
  }
}
struct ModelSheet: View {
  let catalog: ModelCatalog
  let isEnabled: Bool
  let isRunning: Bool
  var effortSupport: SessionStore.ComposerSupport = .unknown
  var composerError: String? = nil
  let onPick: (String, String, String?) -> Void
  let onSetEffort: (String, String, String) -> Void
  let onClearError: () -> Void
  @State private var preview: EffortPreview?
  @State private var dragOrigin: DragOrigin?
  var body: some View {
    DSSheetScaffold(title: "Model") {
      List {
        if let failure = composerError, !failure.isEmpty {
          Section { errorRow(failure) }
        }
        if let choice = catalog.currentChoice,
           let efforts = choice.reasoning?.efforts, !efforts.isEmpty {
          Section {
            gearBlock(choice: choice, efforts: efforts)
          } footer: { Text(gearNote) }
        }
        ForEach(catalog.groups) { group in
          Section(group.name) {
            ForEach(group.models) { choice in
              Button {
                onPick(group.id, choice.id, nil)
              } label: {
                ChoiceRow(
                  name: choice.name,
                  detail: rowDetail(choice: choice),
                  selected: isSelected(group: group, choice: choice)
                )
              }
              .disabled(!isEnabled)
            }
          }
        }
        if !catalog.failures.isEmpty {
          Section("Unavailable") {
            ForEach(catalog.failures) { failure in
              VStack(alignment: .leading, spacing: DS.Space.xxs) {
                Text(failure.name).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
                Text(failure.message.isEmpty ? String(localized: "the host could not list this provider") : failure.message)
                  .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
              }
            }
          }
        }
        Section {
          EmptyView()
        } footer: {
          Text(isRunning
            ? String(localized: "A turn is running. The choice lands on the next turn; this turn keeps the model it started with.")
            : String(localized: "The choice lands on the next turn, not on the one already under way."))
        }
      }
      .onChange(of: catalog.current) { _, _ in
        guard dragOrigin == nil else { return }
        preview = nil
      }
      .onChange(of: effortSupport.isRefused) { _, refused in
        if refused { preview = nil }
      }
    }
  }
  private func errorRow(_ failure: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      DSGlyph(.warningCircle, size: DS.Metric.iconGlyph).foregroundStyle(DSStatusRole.danger.color)
        .frame(width: DS.Metric.statusSlot).dsOpticalMark(.l2).accessibilityHidden(true)
      Text(failure).font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.onSurface).dsMultiline().dsLeading()
      DSIconButton(icon: .xmark, accessibilityLabel: "Dismiss this error") { onClearError() }
        .frame(width: DS.Metric.statusSlot, height: DS.Metric.iconGlyph).dsOpticalMark(.l2)
        .accessibilityIdentifier("model-error-dismiss")
    }
  }
  private func gearBlock(choice: ModelChoice, efforts: [ReasoningEffort]) -> some View {
    let state = sliderState(choice: choice, efforts: efforts)
    return VStack(alignment: .leading, spacing: DS.Space.s) {
      Slider(
        value: Binding(
          get: { Double(state.index) },
          set: { value in
            preview = EffortPreview(
              provider: catalog.current.provider,
              model: catalog.current.model,
              index: clamp(Int(value.rounded()), to: efforts.count)
            )
          }
        ),
        in: 0...Double(max(1, efforts.count - 1)),
        step: 1,
        onEditingChanged: { began in
          if began {
            dragOrigin = DragOrigin(
              provider: catalog.current.provider,
              model: catalog.current.model,
              index: sliderState(choice: choice, efforts: efforts).index
            )
            return
          }
          let end = sliderState(choice: choice, efforts: efforts).index
          let origin = dragOrigin
          dragOrigin = nil
          guard let origin,
                origin.provider == catalog.current.provider,
                origin.model == catalog.current.model,
                origin.index != end else {
            preview = nil
            return
          }
          write(efforts: efforts, index: end)
        }
      )
      .tint(DSColor.accent).disabled(!isEnabled || effortSupport.isRefused || efforts.count < 2)
      .accessibilityLabel(String(localized: "Thinking effort")).accessibilityValue(state.gear?.name ?? "")
      .accessibilityAdjustableAction { direction in
        let next = clamp(direction == .increment ? state.index + 1 : state.index - 1, to: efforts.count)
        guard next != state.index else { return }
        preview = EffortPreview(provider: catalog.current.provider, model: catalog.current.model, index: next)
        write(efforts: efforts, index: next)
      }
      if let gear = state.gear {
        Text(gear.name).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
        if let description = gear.description, !description.isEmpty {
          Text(description).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        }
      }
    }
    .onDisappear {
      dragOrigin = nil
      preview = nil
    }
  }
  private func sliderState(choice: ModelChoice, efforts: [ReasoningEffort]) -> (index: Int, gear: ReasoningEffort?) {
    if let preview,
       preview.provider == catalog.current.provider,
       preview.model == catalog.current.model {
      let index = clamp(preview.index, to: efforts.count)
      return (index: index, gear: efforts[index])
    }
    for id in [catalog.current.reasoningEffort, choice.preferredEffort,
               choice.reasoning?.defaultEffort] {
      guard let id, !id.isEmpty,
            let index = efforts.firstIndex(where: { $0.id == id }) else { continue }
      return (index: index, gear: efforts[index])
    }
    return (index: 0, gear: nil)
  }
  private func write(efforts: [ReasoningEffort], index: Int) {
    guard isEnabled, !effortSupport.isRefused else { return }
    let effort = efforts[clamp(index, to: efforts.count)]
    guard effort.id != catalog.current.reasoningEffort else { return }
    onSetEffort(catalog.current.provider, catalog.current.model, effort.id)
  }
  private func clamp(_ index: Int, to count: Int) -> Int { min(max(index, 0), max(count - 1, 0)) }
  private var gearNote: String {
    if effortSupport.isRefused { return String(localized: "This host keeps no per-model effort setting yet.") }
    return String(localized: "The gear lands on the next turn, and writing one does not change the model this session runs.")
  }
  private func isSelected(group: ModelProviderGroup, choice: ModelChoice) -> Bool {
    choice.id == catalog.current.model && (group.id == catalog.current.provider || group.id.isEmpty)
  }
  private func rowDetail(choice: ModelChoice) -> String? {
    guard choice.reasoning?.efforts.isEmpty ?? true else { return nil }
    return effortDetail(choice: choice)
  }
  private func effortDetail(choice: ModelChoice) -> String? {
    guard let defaultEffort = choice.reasoning?.defaultEffort,
          let name = choice.reasoning?.name(of: defaultEffort) else { return nil }
    return String(format: NSLocalizedString("effort %@", comment: ""), name)
  }
}
private struct EffortPreview: Equatable {
  let provider: String
  let model: String
  let index: Int
}
private struct DragOrigin {
  let provider: String
  let model: String
  let index: Int
}
enum AttachmentSource: String, Identifiable, Sendable {
  case photos
  case paste
  case files
  case camera
  var id: String { rawValue }
}
struct AttachmentSourceSheet: View {
  let cameraAvailable: Bool
  let pasteAvailable: Bool
  let isEnabled: Bool
  var filesEnabled: Bool? = nil
  var allowsNonImageFiles: Bool = false
  let onPick: (AttachmentSource) -> Void
  var body: some View {
    DSSheetScaffold(title: allowsNonImageFiles ? "Attach a file or image" : "Attach an image") {
      List {
        Section {
          Button { onPick(.photos) } label: {
            Label { Text("Photo library") } icon: { DSGlyph(.mediaImage, size: 15) }
              .font(DS.Typography.l1)
          }
          .disabled(!isEnabled)
          Button { onPick(.paste) } label: {
            Label { Text("Paste") } icon: { DSGlyph(.copy, size: 15) }
              .font(DS.Typography.l1)
          }
          .disabled(!isEnabled || !pasteAvailable)
          Button { onPick(.camera) } label: {
            Label { Text("Camera") } icon: { DSGlyph(.camera, size: 15) }
              .font(DS.Typography.l1)
          }
          .disabled(!isEnabled || !cameraAvailable)
          Button { onPick(.files) } label: {
            Label { Text(allowsNonImageFiles ? "Files" : "Image files") } icon: { DSGlyph(.folder, size: 15) }
              .font(DS.Typography.l1)
          }
          .disabled(!(filesEnabled ?? isEnabled))
        } footer: {
          VStack(alignment: .leading, spacing: DS.Space.s) {
            if !cameraAvailable { Text("No camera on this device, so that source is unavailable here.") }
            if !pasteAvailable { Text("The clipboard holds no picture, so Paste is unavailable here.") }
            if allowsNonImageFiles {
              Text("Other files are staged with the host and sent as file receipts.")
            }
            DSDisclosure(
              summary: "PNG, JPEG, WebP and GIF up to 6 MB of base64 each.",
              detail: "A photo in another format is converted to JPEG before it is sent.",
              title: "Formats",
              identifier: "disclosure-Formats")
          }
        }
      }
    }
  }
}
struct CameraPicker: UIViewControllerRepresentable {
  let onImage: (UIImage) -> Void
  @Environment(\.dismiss) private var dismiss
  static var isAvailable: Bool { UIImagePickerController.isSourceTypeAvailable(.camera) }
  func makeUIViewController(context: Context) -> UIImagePickerController {
    let picker = UIImagePickerController()
    picker.sourceType = .camera
    picker.delegate = context.coordinator
    return picker
  }
  func updateUIViewController(_ controller: UIImagePickerController, context: Context) {}
  func makeCoordinator() -> Coordinator { Coordinator(self) }
  final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
    private let parent: CameraPicker
    init(_ parent: CameraPicker) { self.parent = parent }
    func imagePickerController(
      _ picker: UIImagePickerController,
      didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]
    ) {
      if let image = info[.originalImage] as? UIImage { parent.onImage(image) }
      parent.dismiss()
    }
    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { parent.dismiss() }
  }
}
