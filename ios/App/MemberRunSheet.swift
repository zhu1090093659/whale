import Iconoir
import RemoteKit
import SwiftUI
struct MemberRunSheet: View {
  let squadID: String
  let member: SquadMember
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @State private var firstMessage = ""
  @State private var report: String?
  private var store: SquadsStore { model.squads }
  private var isRunning: Bool { store.runningMemberID == member.id }
  var body: some View {
    DSSheetScaffold(title: member.title) {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          memberFacts
          VStack(alignment: .leading, spacing: DS.Space.xs) {
            Text("First message (optional)").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
            TextField("What this session is asked first", text: $firstMessage, axis: .vertical)
              .lineLimit(2...8).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).padding(.horizontal, DS.Space.m)
              .padding(.vertical, DS.Space.m).frame(minHeight: DS.Metric.rowMinHeightLarge, alignment: .topLeading)
              .dsContentSurface(DS.Radius.chip).accessibilityIdentifier("member-run-message")
            Text("This is the first user input queued for the session. Leaving it empty opens the session and says nothing to it.")
              .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          }
          if let report {
            DSBanner(kind: .failure, failure: DSFailure(text: report)).accessibilityIdentifier("member-run-failure")
          }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
      .safeAreaInset(edge: .bottom) { foot }
    }
    .presentationDetents([.medium, .large])
  }
  private var memberFacts: some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      if let preset = member.preset { fact("Preset", preset) }
      if let permission = member.permission { fact("Permission", permission) }
      if let model = member.model { fact("Model", model) }
      if let effort = member.reasoningEffort { fact("Thinking", effort) }
      if member.preset == nil, member.permission == nil, member.model == nil,
         member.reasoningEffort == nil
      {
        Text("This member states no preset, permission, model or effort, so it runs under the host's own defaults.")
          .font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
    }
    .accessibilityIdentifier("member-run-facts")
  }
  private func fact(_ name: LocalizedStringKey, _ value: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      Text(name).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.fieldMaxWidth, alignment: .leading)
      Text(value).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
        .truncationMode(.middle).dsLeading()
    }
  }
  private var foot: some View {
    DSActionButton(title: "Run \(member.title)", role: .primary, icon: .play, isLoading: isRunning, isTrackWide: true) { run() }
    .disabled(store.hasRunInFlight).accessibilityIdentifier("member-run-submit").padding(.horizontal, DS.Metric.contentInset)
    .padding(.top, DS.Space.s).padding(.bottom, DS.Space.l).background(DSColor.canvas)
  }
  private func run() {
    guard !isRunning else { return }
    report = nil
    Task { @MainActor in
      let outcome = await store.runMember(squadID: squadID, memberID: member.id, firstMessage: firstMessage)
      guard let failure = outcome.failure else {
        dismiss()
        return
      }
      report = failure
    }
  }
}
