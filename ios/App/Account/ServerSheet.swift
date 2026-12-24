import Iconoir
import RemoteKit
import SwiftUI
struct ServerSheet: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @State private var draft = ServiceAddressDraft()
  @State private var isSaving = false
  @State private var refusing: ServiceProbeRefusal?
  var body: some View {
    DSSheetScaffold(title: "Server") {
      List {
        Section {
          ServiceAddressField(
            icon: .server, title: "Account service", text: $draft.accountService,
            placeholder: "https://account.example.com", identifier: "signin-server-field-account")
          ServiceAddressField(
            icon: .group, title: "Team hub", text: $draft.teamHub,
            placeholder: "https://hub.example.com", identifier: "signin-server-field-hub")
        }
        if let failure = draft.failure {
          Section {
            DSBanner(kind: .failure, failure: DSFailure(text: failure)).listRowBackground(Color.clear).listRowSeparator(.hidden)
              .accessibilityIdentifier("signin-server-error")
          }
        }
        Section {
          DSActionButton(
            title: "Save addresses", role: .primary, isLoading: isSaving, isTrackWide: true
          ) { save() }
            .listRowBackground(Color.clear).listRowSeparator(.hidden).accessibilityIdentifier("signin-server-save")
          DSActionButton(
            title: "Restore the default addresses", role: .secondary, isTrackWide: true
          ) { restore() }
            .listRowBackground(Color.clear).listRowSeparator(.hidden).accessibilityIdentifier("signin-server-defaults")
        }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden).dsCanvas().accessibilityIdentifier("signin-server-sheet")
    }
    .onAppear { draft.reload(model.serviceAddresses.addresses) }
    .serviceProbeRefusalAlert($refusing) { save(force: true) }
  }
  private func restore() {
    let addresses = ServiceAddresses.deployment
    draft.accountService = addresses.accountService.absoluteString
    draft.teamHub = addresses.teamHub.absoluteString
    save()
  }
  private func save(force: Bool = false) {
    saveServiceAddresses(model: model, draft: $draft, isSaving: $isSaving, refusing: $refusing, force: force) {
      model.account.clearFailure()
      dismiss()
    }
  }
}
private struct ServiceProbeRefusalAlert: ViewModifier {
  @Binding var refusal: ServiceProbeRefusal?
  let force: () -> Void
  func body(content: Content) -> some View {
    content.alert(
      "Use this address anyway?",
      isPresented: Binding(
        get: { refusal != nil },
        set: { asked in if !asked { refusal = nil } }),
      presenting: refusal
    ) { _ in
      Button("Use it anyway", role: .destructive) {
        refusal = nil
        force()
      }
      Button("Cancel", role: .cancel) { refusal = nil }
    } message: { refusal in
      Text("Every request will go to \(refusal.host), which didn't answer as an account service.")
    }
  }
}
extension View {
  func serviceProbeRefusalAlert(_ refusal: Binding<ServiceProbeRefusal?>, force: @escaping () -> Void) -> some View {
    modifier(ServiceProbeRefusalAlert(refusal: refusal, force: force))
  }
}
