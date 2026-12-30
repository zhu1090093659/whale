import RemoteKit
import SwiftUI
struct UISurfaceCardView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.widthClass) private var widthClass
  let callID: String
  let sessionID: String
  @State private var measuredHeight: CGFloat = 0
  private static let maxHeight: CGFloat = 520
  private static let minHeight: CGFloat = 120
  private var key: String { "\(sessionID)/\(callID)" }
  private var surface: UISurface? { UISurfaceRowSource.surface(store: model.store, sessionID: sessionID, callID: callID) }
  private var page: String? { surface?.html ?? UISurfaceDocuments.shared.document(key: key) }
  private var isLive: Bool { surface?.state == .open }
  private var mode: UISurfaceMode { isLive ? .live : .snapshot }
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      header
      if let page {
        UISurfaceWebView(
          key: key,
          html: page,
          mode: mode,
          onEvent: send,
          onHeight: { measuredHeight = $0 },
          onViolation: { model.log.write("UI", "\(key) \($0)") }
        )
        .frame(height: resolvedHeight).clipShape(RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous))
        .overlay {
          RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous)
            .strokeBorder(DSColor.separator, lineWidth: DS.Metric.hairline)
        }
        .accessibilityIdentifier("ui-surface-page")
      }
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card).accessibilityElement(children: .contain).accessibilityIdentifier("ui-surface-card")
    .onAppear(perform: remember)
    .onChange(of: surface?.html) { remember() }
  }
  private var header: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      DSGlyph(.appWindow, size: 15).foregroundStyle(DSColor.tertiaryLabel).dsOpticalMark(.l2).accessibilityHidden(true)
      Text(title).font(DS.Typography.l2).foregroundStyle(DSColor.supporting).lineLimit(1)
      Spacer(minLength: DS.Space.xs)
      Text(outcomeWord).font(DS.Typography.l4).foregroundStyle(isLive ? DSStatusRole.accent.color : DSColor.tertiaryLabel)
        .lineLimit(1).accessibilityIdentifier("ui-surface-outcome")
    }
    .contentShape(Rectangle()).accessibilityElement(children: .contain).accessibilityIdentifier("ui-surface-chrome")
  }
  private var title: String {
    if let title = surface?.title, !title.isEmpty { return title }
    return String(localized: "Interactive card")
  }
  private var outcomeWord: String { isLive ? String(localized: "Waiting on you") : String(localized: "Settled") }
  private var resolvedHeight: CGFloat {
    let suggested = surface?.height.map { CGFloat($0) } ?? 0
    let wanted = max(measuredHeight, suggested)
    return min(max(wanted, Self.minHeight), Self.maxHeight)
  }
  private func send(_ message: UISurfaceChannelMessage) {
    Task { await model.store.sendUIEvent(sessionId: sessionID, callId: callID, type: message.type, payload: message.payload) }
  }
  private func remember() {
    if let surface { UISurfaceDocuments.shared.remember(surface) }
  }
}
@MainActor
enum UISurfaceRowSource {
  static func surface(store: SessionStore, sessionID: String, callID: String) -> UISurface? {
    store.uiSurface(sessionId: sessionID, callId: callID)
  }
  struct TailCard: Hashable, Identifiable {
    let key: String
    let callId: String
    var id: String { key }
  }
  static func orphanSurfaces(store: SessionStore, sessionID: String, rows: [TranscriptItem]) -> [TailCard] {
    let live = liveSurfaces(store: store, sessionID: sessionID)
    let rememberedKeys = UISurfaceDocuments.shared.keys(sessionID: sessionID)
    guard !live.isEmpty || !rememberedKeys.isEmpty else { return [] }
    var candidates: [String: String] = [:]
    for surface in live { candidates[surface.key] = surface.callId }
    for key in rememberedKeys where candidates[key] == nil {
      if let callId = Self.rememberedCallId(of: key, in: sessionID) { candidates[key] = callId }
    }
    guard !candidates.isEmpty else { return [] }
    let neededCallIDs = Set(candidates.values)
    var drawn: Set<String> = []
    for row in rows where row.card?.name == "ui.present" {
      if neededCallIDs.contains(row.callID) {
        drawn.insert(row.callID)
        if drawn.count == neededCallIDs.count { break }
      }
    }
    var cards: [TailCard] = []
    cards.reserveCapacity(candidates.count)
    for (key, callId) in candidates where !drawn.contains(callId) { cards.append(TailCard(key: key, callId: callId)) }
    return cards.sorted { $0.key < $1.key }
  }
  private static func rememberedCallId(of key: String, in sessionID: String) -> String? {
    let prefix = sessionID + "/"
    guard key.hasPrefix(prefix) else { return nil }
    let callId = String(key.dropFirst(prefix.count))
    return callId.isEmpty ? nil : callId
  }
  private static func liveSurfaces(store: SessionStore, sessionID: String) -> [UISurface] {
    store.uiSurfaces.values.filter { $0.sessionId == sessionID && $0.state == .open }
  }
}
@MainActor
final class UISurfaceDocuments {
  static let shared = UISurfaceDocuments()
  private var documents: [String: String] = [:]
  private var order: [String] = []
  private let limit = 24
  func remember(_ surface: UISurface) { remember(html: surface.html, key: surface.key) }
  func remember(html: String, key: String) {
    guard !html.isEmpty else { return }
    documents[key] = html
    order.removeAll { $0 == key }
    order.append(key)
    while order.count > limit { documents.removeValue(forKey: order.removeFirst()) }
  }
  func document(key: String) -> String? { documents[key] }
  func keys(sessionID: String) -> [String] {
    let prefix = sessionID + "/"
    return order.filter { $0.hasPrefix(prefix) }
  }
}
struct ToolCallRowCard: View {
  @Environment(AppModel.self) private var model
  let card: ToolCard
  let callID: String
  let sessionID: String
  let active: Bool
  var body: some View {
    if card.name == "ui.present", hasPage {
      UISurfaceCardView(callID: callID, sessionID: sessionID)
    } else { ToolCardView(card: card, callID: callID, sessionID: sessionID, active: active) }
  }
  private var hasPage: Bool {
    UISurfaceRowSource.surface(store: model.store, sessionID: sessionID, callID: callID) != nil
      || UISurfaceDocuments.shared.document(key: "\(sessionID)/\(callID)") != nil
  }
}
