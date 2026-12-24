import RemoteKit
import SwiftUI
struct RenameSession: Identifiable {
  let id: String
  let current: String
}
struct RenameSessionSheet: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  let target: RenameSession
  @State private var title = ""
  @State private var saving = false
  @State private var report: DSFailure?
  @FocusState private var focused: Bool
  private var trimmed: String { title.trimmingCharacters(in: .whitespacesAndNewlines) }
  var body: some View {
    DSSheetScaffold(title: "Rename session") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          if let report { DSBanner(kind: .failure, failure: report) }
          VStack(alignment: .leading, spacing: DS.Space.s) {
            Text("Name").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
            TextField("Name this session", text: $title)
              .lineLimit(1...1).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).padding(.horizontal, DS.Space.m)
              .padding(.vertical, DS.Space.s).frame(minHeight: DS.Metric.tapTarget, alignment: .leading)
              .dsContentSurface(DS.Radius.chip).focused($focused).submitLabel(.done)
              .onSubmit { save() }.accessibilityLabel(String(localized: "Session name"))
              .accessibilityIdentifier("rename-session-field")
            Text("The host stores this name and stops generating one for this session.").font(DS.Typography.l4)
              .foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          }
          DSActionButton(title: "Save", role: .primary, icon: .floppyDisk, isLoading: saving, isTrackWide: true) { save() }
          .disabled(saving || trimmed.isEmpty).accessibilityIdentifier("rename-session-submit")
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
    }
    .presentationDetents([.medium])
    .task {
      if title.isEmpty { title = target.current }
      focused = true
    }
  }
  private func save() {
    guard !saving, !trimmed.isEmpty else { return }
    saving = true
    report = nil
    Task { @MainActor in
      let outcome = await model.store.renameSession(target.id, to: trimmed)
      saving = false
      if let text = outcome.report {
        report = DSFailure(text: text, raw: model.store.sessionAdminUnavailableDiagnostic)
        return
      }
      dismiss()
    }
  }
}
