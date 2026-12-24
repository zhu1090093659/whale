import Iconoir
import RemoteKit
import SwiftUI
struct LogView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  @State private var tail = ""
  @State private var loaded = false
  var body: some View {
    DSSheetScaffold(title: "Protocol log") {
      List {
        VStack(alignment: .leading, spacing: DS.Space.xl) {
          fileGroup
          tailGroup
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
        .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .center).listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
        .listRowSeparator(.hidden)
      }
      .listStyle(.plain).scrollContentBackground(.hidden).dsCanvas()
      .task { await refresh() }
      .refreshable { await refresh() }
      .toolbar {
        ToolbarItem(placement: .topBarTrailing) {
          ShareLink(item: model.log.fileURL) {
            DSGlyph(.shareIos, size: 17).foregroundStyle(DSColor.onSurface)
              .frame(width: DS.Metric.tapTarget, height: DS.Metric.tapTarget).contentShape(Rectangle())
          }
          .accessibilityLabel(String(localized: "Share log file"))
        }
      }
    }
  }
  private var fileGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionLabel("file")
      VStack(spacing: 0) {
        field("path", model.log.fileURL.path, kind: .identifier)
        divider
        field("lines", "\(model.log.lineCount)", kind: .identifier)
        divider
        field("traffic", model.log.trafficSummary, kind: .identifier)
      }
      .textSelection(.enabled).dsContentSurface(DS.Radius.card)
    }
  }
  private var tailGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionLabel("last lines")
      Group {
        if !tail.isEmpty {
          Text(tail).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).textSelection(.enabled).dsLeading()
            .padding(DS.Space.m).dsContentSurface(DS.Radius.card)
        } else if loaded {
          DSEmptyState(
            icon: .page,
            title: "Nothing logged yet",
            detail: "The log file has no lines to show. Pull to refresh; the file itself is still shareable from the toolbar."
          )
        }
      }
      .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: tail.isEmpty)
    }
  }
  private func refresh() async {
    model.log.writeTrafficSummary()
    tail = model.log.lastLines(count: 60)
    loaded = true
  }
  private func sectionLabel(_ text: LocalizedStringKey) -> some View {
    Text(text).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
  }
  private enum FieldValue {
    case identifier
    case prose
  }
  private func field(_ key: LocalizedStringKey, _ value: String, kind: FieldValue) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.m) {
      Text(key).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.controlTrack(for: widthClass), alignment: .leading)
      valueText(value, kind: kind)
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m)
  }
  @ViewBuilder private func valueText(_ value: String, kind: FieldValue) -> some View {
    switch kind {
    case .identifier:
      Text(value).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.middle)
        .dsLeading()
    case .prose: Text(value).font(DS.Typography.l3).foregroundStyle(DSColor.onSurface).lineLimit(2).dsMultiline().dsLeading()
    }
  }
  private var divider: some View {
    Rectangle()
      .fill(DSColor.separator).frame(height: DS.Metric.hairline).padding(.leading, DS.Space.m)
  }
}
