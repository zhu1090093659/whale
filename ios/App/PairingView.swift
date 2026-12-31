import RemoteKit
import SwiftUI
struct PairingView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  @State private var token = ""
  @State private var scanning = false
  @State private var working = false
  @State private var outcome: AppNotice?
  @State private var showingPlan = false
  @State private var planReason: String?
  @FocusState private var typingToken: Bool
  @State private var confirmingUnpair = false
  @State private var unpairing = false
  var body: some View {
    DSSheetScaffold(title: "Pair") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.xl) {
          deviceKeyGroup
          tokenGroup
          pairGroup
          if let outcome {
            DSBanner(kind: model.store.paired ? outcome.kind : .failure, failure: outcome.failure)
              .dsBannerTransition(reduceMotion: reduceMotion)
          }
          if model.store.paired { unpairGroup }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
        .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: outcome)
      }
      .dsCanvas()
      .onChange(of: model.store.link.isLive) { _, live in
        if live, !model.store.paired { outcome = nil }
      }
      .sheet(isPresented: $scanning) {
        ScannerView { scanned in
          token = scanned
          scanning = false
        }
      }
      .sheet(isPresented: $showingPlan) { HostPlanSheet(reason: planReason) }
      .alert("Unpair this phone?", isPresented: $confirmingUnpair) {
        Button("Unpair", role: .destructive) { unpair() }
        Button("Cancel", role: .cancel) {}
      } message: {
        Text(model.activeHost == nil
          ? "This removes the token from this phone."
          : "Its credential is removed from this phone, and its record is removed from your account.")
      }
      #if DEBUG
        .onAppear {
          guard UserDefaults.standard.bool(forKey: "WhaleOpenScanner") else { return }
          Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(900))
            scanning = true
          }
        }
      #endif
    }
  }
  private var deviceKeyGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionLabel("Device key")
      field("backing", model.store.signerKind?.displayName ?? String(localized: "created on first pairing"), kind: .prose)
      .dsContentSurface(DS.Radius.card)
      DSDisclosure(
        summary: "A Secure Enclave key never leaves the chip.",
        detail: "Restoring a backup or changing biometric enrollment can make it unusable, which is why re-scanning a code has to be quick rather than exceptional.",
        title: "Why this matters",
        identifier: "disclosure-Why this matters")
    }
  }
  private var tokenGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      sectionLabel("Bootstrap token")
      TextField("token, pairing URL, or the token endpoint's JSON", text: $token, axis: .vertical)
        .lineLimit(1...4).textInputAutocapitalization(.never).autocorrectionDisabled().font(DS.Typography.l2.monospaced())
        .foregroundStyle(DSColor.onSurface).padding(.horizontal, DS.Space.m)
        .frame(minHeight: DS.Metric.tapTarget, alignment: .topLeading).dsContentSurface(DS.Radius.chip).focused($typingToken)
        .accessibilityIdentifier("pair-token-field")
      HStack(spacing: DS.Space.s) {
        DSActionButton(title: "Paste", role: .secondary, icon: .copy) {
          if let pasted = UIPasteboard.general.string { token = pasted }
        }
        if ScannerView.isSupported {
          DSActionButton(title: "Scan code", role: .secondary, icon: .scanQrCode) { scanning = true }
        }
      }
      DSDisclosure(
        summary: "The token lives 30 seconds and is spent by the first attempt.",
        detail: "Mint it on the Mac immediately before pairing.")
    }
  }
  private var pairGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      DSActionButton(title: "Pair", role: .primary, isLoading: working) { pair() }
      .disabled(working || token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty).accessibilityIdentifier("pair-submit")
      if model.store.link.isLive, model.store.paired {
        DSDisclosure(
          summary: pairedSentence,
          detail: String(localized: "Pairing again is only needed after the host forgets this device."))
      } else if model.pairingFallbackOrigin == nil {
        DSDisclosure(summary: notConnectedSentence, detail: String(localized: "Use a full pairing link or QR code that includes the host address."))
      } else if !model.store.link.isLive {
        DSDisclosure(
          summary: notConnectedSentence,
          detail: causeSentence + String(
              localized:
                "A code minted with this host's public address switches this phone to it automatically; a bare code needs \(model.activeOrigin.absoluteString) to be reachable first."
            ) + linkReport)
      }
    }
  }
  private func pair() {
    guard !working else { return }
    typingToken = false
    working = true
    outcome = nil
    planReason = nil
    Task { @MainActor in
      defer { working = false }
      do {
        try await model.pairHost(withCode: token)
        dismiss()
      } catch let refusal as HostQuotaError {
        planReason = refusal.errorDescription
        showingPlan = true
      } catch { outcome = AppNotice(kind: .failure, failure: refusalSentence(error)) }
    }
  }
  private func refusalSentence(_ error: any Error) -> DSFailure {
    guard let sentence = (error as? LocalizedError)?.errorDescription else { return failedAttempt }
    return DSFailure(text: sentence)
  }
  private var failedAttempt: DSFailure {
    let attempt = model.store.errorMessage
    if model.store.diallingRole == .relay, let line = pairSentence {
      let parts = [
        attempt,
        model.pair.diagnostic(role: model.store.diallingRole, failure: model.store.linkFailure, live: model.store.link.isLive),
      ]
      return DSFailure(text: line, raw: parts.compactMap { $0 }.joined(separator: "\n"))
    }
    if let attempt {
      let retry = model.store.link.retryReason.map { "\n" + "link: \($0)" } ?? ""
      let parsed = DSFailure(text: attempt)
      return DSFailure(title: parsed.title, detail: parsed.detail, raw: (parsed.raw ?? attempt) + retry)
    }
    return DSFailure(title: "Pairing didn't finish", detail: "Get a new code on the Mac, then tap Pair again.")
  }
  private var causeSentence: String {
    pairSentence.map { "\($0) " } ?? ""
  }
  private var pairSentence: String? {
    model.pair.sentence(role: model.store.diallingRole, failure: model.store.linkFailure, live: model.store.link.isLive)
  }
  private var pairedSentence: String {
    guard let device = model.store.deviceID, !device.isEmpty else {
      return String(localized: "This phone is already paired, and the link is live.")
    }
    return String(format: NSLocalizedString("This phone is already paired as %@, and the link is live.", comment: ""), device)
  }
  private var notConnectedSentence: String {
    switch model.store.link {
    case .retrying(let attempt, _, _):
      return String(format: NSLocalizedString("Not connected yet. Reconnecting — attempt %lld.", comment: ""), attempt)
    case .connecting: return String(localized: "Not connected yet. Dialling the host.")
    case .failed: return String(localized: "Not connected yet. The last attempt failed.")
    case .idle, .closed: return String(localized: "Not connected yet. The link is idle.")
    case .live: return String(localized: "Not connected yet.")
    }
  }
  private var linkReport: String {
    guard let reason = model.store.link.retryReason else { return "" }
    return " " + String(format: NSLocalizedString("The link's own report: %@.", comment: ""), reason)
  }
  private var unpairGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      DSActionButton(title: "Unpair this phone", role: .destructive, isLoading: unpairing) { confirmingUnpair = true }
      .accessibilityIdentifier("pair-unpair")
      DSDisclosure(
        summary: "This removes the token from this phone.",
        detail: "Access is revoked on the host by removing the device's row from its roster and restarting it.")
    }
  }
  private func unpair() {
    unpairing = true
    Task { @MainActor in
      if let id = model.activeHost?.id {
        await model.forgetHost(id)
      } else { await model.store.unpair() }
      unpairing = false
      dismiss()
    }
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
}
struct HostPlanSheet: View {
  var reason: String?
  static let sentence = String(localized: "Plus and Pro both unlock more than one device.")
  var body: some View {
    DSSheetScaffold(title: "More devices") {
      List {
        SubscriptionSection()
        Section {
          EmptyView()
        } footer: {
          VStack(alignment: .leading, spacing: DS.Space.s) {
            if let reason { DSBanner(kind: .action, text: reason).accessibilityIdentifier("host-plan-reason") }
            DSListFooter(Self.sentence).accessibilityIdentifier("host-plan-sentence")
          }
        }
      }
      .listStyle(.insetGrouped).listRowSeparatorTint(DSColor.separator).scrollContentBackground(.hidden).tint(DSColor.accent)
      .dsCanvas().accessibilityIdentifier("host-plan-sheet")
    }
    .presentationDetents([.medium, .large])
  }
}
