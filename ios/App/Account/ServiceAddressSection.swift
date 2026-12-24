import Iconoir
import RemoteKit
import SwiftUI
struct ServiceAddressSection: View {
  @Environment(AppModel.self) private var model
  @State private var draft = ServiceAddressDraft()
  @State private var isSaving = false
  @State private var refusing: ServiceProbeRefusal?
  var body: some View {
    Section {
      DSListFold(icon: .server, title: "Server", runtimeSubtitle: draft.summary, isOpen: $draft.isOpen)
        .accessibilityIdentifier("settings-service")
      if draft.isOpen {
        ServiceAddressField(
          icon: .server, title: "Account service", text: $draft.accountService,
          placeholder: "https://account.example.com", identifier: "settings-service-account")
        ServiceAddressField(
          icon: .group, title: "Team hub", text: $draft.teamHub,
          placeholder: "https://hub.example.com", identifier: "settings-service-hub")
        if let failure = draft.failure {
          DSBanner(kind: .failure, failure: DSFailure(text: failure)).listRowBackground(Color.clear).listRowSeparator(.hidden)
            .accessibilityIdentifier("settings-service-error")
        }
        DSListFooter("Saving signs you out: a session belongs to the server that issued it.")
          .padding(.leading, DS.Metric.listIconColumn + DS.Space.m).listRowSeparator(.hidden)
        DSActionButton(
          title: "Save addresses", role: .primary, isLoading: isSaving, isTrackWide: true
        ) { save() }
          .listRowBackground(Color.clear).listRowSeparator(.hidden).accessibilityIdentifier("settings-service-save")
      }
    }
    .dsSettingsRows()
    .onAppear {
      draft.reload(model.serviceAddresses.addresses)
      #if DEBUG
        if UserDefaults.standard.bool(forKey: "WhaleServerOpen") { draft.isOpen = true }
      #endif
    }
    .onChange(of: model.serviceAddresses.addresses) { _, next in draft.reload(next) }
    .serviceProbeRefusalAlert($refusing) { save(force: true) }
  }
  private func save(force: Bool = false) {
    saveServiceAddresses(model: model, draft: $draft, isSaving: $isSaving, refusing: $refusing, force: force)
  }
}
struct ServiceAddressField: View {
  let icon: Iconoir
  let title: LocalizedStringKey
  @Binding var text: String
  let placeholder: String
  let identifier: String
  var body: some View {
    HStack(spacing: DS.Space.m) {
      DSListIcon(icon: icon)
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(title).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
        TextField(placeholder, text: $text)
          .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).textInputAutocapitalization(.never)
          .autocorrectionDisabled().keyboardType(.URL).submitLabel(.done)
          .frame(minHeight: DS.Metric.tapTarget, alignment: .leading).accessibilityLabel(title)
          .accessibilityIdentifier(identifier)
      }
      .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
    }
  }
}
@MainActor
func saveServiceAddresses(
  model: AppModel,
  draft: Binding<ServiceAddressDraft>,
  isSaving: Binding<Bool>,
  refusing: Binding<ServiceProbeRefusal?>,
  force: Bool,
  onSaved: @escaping @MainActor () -> Void = {}
) {
  isSaving.wrappedValue = true
  Task { @MainActor in
    defer { isSaving.wrappedValue = false }
    do {
      try await model.saveServiceAddresses(
        accountService: draft.wrappedValue.accountService,
        teamHub: draft.wrappedValue.teamHub,
        force: force)
      refusing.wrappedValue = nil
      draft.wrappedValue.saved(model.serviceAddresses.addresses)
      onSaved()
    } catch let refusal as ServiceProbeRefusal {
      draft.wrappedValue.refused(refusal)
      refusing.wrappedValue = refusal.canForce ? refusal : nil
    } catch {
      refusing.wrappedValue = nil
      draft.wrappedValue.refused(error)
    }
  }
}
