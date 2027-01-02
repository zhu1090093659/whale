import RemoteKit
import SwiftUI

extension DSFailure {
  static func relayDetail(_ title: LocalizedStringKey, _ detail: String, raw: String? = nil) -> DSFailure {
    DSFailure(title: .key(title), detail: .verbatim(detail), raw: raw)
  }
}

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
  @State private var pairingTask: Task<Void, Never>?
  @State private var lastAttemptWasStandalone = false
  @State private var pendingConfirmation: StandalonePairConfirmation?
  @State private var scannedConfirmation: StandalonePairConfirmation?
  private struct StandalonePairConfirmation: Identifiable {
    let id = UUID()
    let binding: StandaloneRelayBinding
    let bootstrapToken: String
  }
  var body: some View {
    DSSheetScaffold(title: "Pair") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.xl) {
          deviceKeyGroup
          tokenGroup
          pairGroup
          if let outcome {
            DSBanner(kind: outcome.kind, failure: outcome.failure)
              .dsBannerTransition(reduceMotion: reduceMotion)
            if outcome.kind == .failure { failureRecoveryActions }
          }
          if model.store.paired { unpairGroup }
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
        .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: outcome)
      }
      .dsCanvas()
      .hostSwitchRefusalAlert(model)
      .onChange(of: model.store.link.isLive) { _, live in
        if live, !model.store.paired, !isStandaloneInput { outcome = nil }
      }
      .onDisappear {
        if working { pairingTask?.cancel() }
      }
      .sheet(isPresented: $scanning, onDismiss: {
        if let next = scannedConfirmation {
          scannedConfirmation = nil
          pendingConfirmation = next
        }
      }) {
        ScannerView { scanned in
          token = scanned
          if case .standalone(let parsed) = BootstrapToken.classifyPairingInput(scanned),
             let binding = parsed.standaloneBinding {
            scannedConfirmation = StandalonePairConfirmation(binding: binding, bootstrapToken: parsed.token)
          } else {
            scannedConfirmation = nil
          }
          scanning = false
        }
      }
      .sheet(item: $pendingConfirmation) { confirmation in
        StandaloneConfirmSheet(
          binding: confirmation.binding,
          onConfirm: { confirmPairing(confirmation) },
          onCancel: { pendingConfirmation = nil })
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
  private var isStandaloneInput: Bool {
    if case .standalone = BootstrapToken.classifyPairingInput(token) { return true }
    return false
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
      if isStandaloneInput {
        DSBanner(
          kind: .notice,
          failure: DSFailure(
            title: "Personal relay code detected",
            detail: "Confirm its relay address, route, and trust mode on the next step. Pairing runs on a separate connection and never switches to an official relay."))
      } else {
        DSDisclosure(
          summary: "The token lives 30 seconds and is spent by the first attempt.",
          detail: "Mint it on the Mac immediately before pairing.")
      }
    }
  }
  private var pairGroup: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      DSActionButton(title: "Pair", role: .primary, isLoading: working) { pair() }
      .disabled(working || token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty).accessibilityIdentifier("pair-submit")
      if working {
        DSActionButton(title: "Cancel pairing", role: .secondary, isTrackWide: true) {
          pairingTask?.cancel()
        }
        .accessibilityIdentifier("pair-cancel")
        Text("Cancelling stops only this handshake. Your current host, connection, and credentials stay unchanged.")
          .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
      }
      if isStandaloneInput {
        DSDisclosure(
          summary: "How personal relay pairing protects your current host",
          detail: "Whale first pairs over the personal relay address in this code using a separate socket and memory-only vault. Only after the host returns a verified device credential is the new host saved and activated. Failure or cancel leaves your current host and credentials untouched.")
      } else if model.store.link.isLive, model.store.paired {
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
  private var failureRecoveryActions: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      HStack(spacing: DS.Space.s) {
        if ScannerView.isSupported {
          DSActionButton(title: "Scan again", role: .secondary, icon: .scanQrCode) {
            outcome = nil
            scanning = true
          }
          .accessibilityIdentifier("pair-scan-again")
        } else {
          DSActionButton(title: "Clear code", role: .secondary, icon: .editPencil) {
            outcome = nil
            token = ""
            typingToken = true
          }
        }
        DSActionButton(title: "Return to original host", role: .secondary) {
          pairingTask?.cancel()
          dismiss()
        }
        .accessibilityIdentifier("pair-return-original")
      }
      Text("This attempt did not change your previous host, its connection, or its saved credentials.")
        .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
    }
  }
  private func pair() {
    guard !working else { return }
    typingToken = false
    switch BootstrapToken.classifyPairingInput(token) {
    case .invalidStandalone(let error):
      lastAttemptWasStandalone = true
      outcome = AppNotice(
        kind: .failure,
        failure: .relayDetail(
          "Personal relay pairing failed",
          error.errorDescription ?? String(localized: "This personal relay code is invalid.")))
    case .standalone(let parsed):
      guard let binding = parsed.standaloneBinding else {
        lastAttemptWasStandalone = true
        outcome = AppNotice(
          kind: .failure,
          failure: .relayDetail(
            "Personal relay pairing failed",
            StandaloneRelayError.incompleteBinding.errorDescription ?? ""))
        return
      }
      lastAttemptWasStandalone = true
      pendingConfirmation = StandalonePairConfirmation(binding: binding, bootstrapToken: parsed.token)
    case .other:
      let input = token
      startPairing(standalone: false) { try await model.pairHost(withCode: input) }
    }
  }
  private func confirmPairing(_ confirmation: StandalonePairConfirmation) {
    pendingConfirmation = nil
    lastAttemptWasStandalone = true
    startPairing(standalone: true) {
      try await model.pairStandalone(
        binding: confirmation.binding,
        bootstrapToken: confirmation.bootstrapToken)
    }
  }
  private func startPairing(standalone: Bool, _ work: @escaping @MainActor () async throws -> Void) {
    guard !working else { return }
    lastAttemptWasStandalone = standalone
    working = true
    outcome = nil
    planReason = nil
    pairingTask = Task { @MainActor in
      defer {
        working = false
        pairingTask = nil
      }
      do {
        try await work()
        dismiss()
      } catch is CancellationError {
        outcome = AppNotice(
          kind: .notice,
          failure: DSFailure(
            title: "Pairing cancelled",
            detail: "Your previous host, connection, and credentials are unchanged."))
      } catch let refusal as HostQuotaError {
        planReason = refusal.errorDescription
        showingPlan = true
      } catch {
        if standalone {
          let message = (error as? LocalizedError)?.errorDescription
            ?? String(localized: "Pairing didn't finish. Get a new code on the host, then try again.")
          outcome = AppNotice(
            kind: .failure,
            failure: .relayDetail("Personal relay pairing failed", message))
        } else {
          outcome = AppNotice(kind: .failure, failure: refusalSentence(error))
        }
      }
    }
  }
  private func refusalSentence(_ error: any Error) -> DSFailure {
    guard let sentence = (error as? LocalizedError)?.errorDescription else {
      return DSFailure(text: String(localized: "Pairing didn't finish. Get a new code on the host, then try again."))
    }
    // Show the clean, localized reason only: never raw handshake payloads or token-bearing links.
    return DSFailure(text: sentence, raw: nil)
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
    guard let reason = model.store.link.retryReason, !isStandaloneInput else { return "" }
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
        let forgot = await model.forgetHost(id)
        unpairing = false
        guard forgot else { return }
      } else {
        await model.store.unpair()
        unpairing = false
      }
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
      Text(value).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.middle).dsLeading()
    case .prose: Text(value).font(DS.Typography.l3).foregroundStyle(DSColor.onSurface).lineLimit(2).dsMultiline().dsLeading()
    }
  }
}

private struct StandaloneConfirmSheet: View {
  let binding: StandaloneRelayBinding
  let onConfirm: () -> Void
  let onCancel: () -> Void
  @Environment(\.widthClass) private var widthClass

  init(
    binding: StandaloneRelayBinding,
    onConfirm: @escaping () -> Void,
    onCancel: @escaping () -> Void
  ) {
    self.binding = binding
    self.onConfirm = onConfirm
    self.onCancel = onCancel
  }
  var body: some View {
    DSSheetScaffold(title: "Confirm personal relay") {
      ScrollView {
        VStack(alignment: .leading, spacing: DS.Space.l) {
          DSBanner(
            kind: .notice,
            text: String(localized: "Confirm this is the host you want to pair with. The one-time token is sent only to this relay address over an encrypted handshake."))
          VStack(spacing: 0) {
            row("Relay provider", String(localized: "Personal relay"))
            divider
            row("Relay address", binding.publicOrigin)
            divider
            row("Route ID", binding.routeId)
            divider
            row("Trust mode", binding.pin == nil
              ? String(localized: "System certificate trust")
              : String(localized: "Pinned IP certificate key"))
            if let pin = binding.pin {
              divider
              row("Key fingerprint", pin)
            }
            if let lan = binding.lanURL {
              divider
              row("LAN hint", lan.absoluteString)
            }
          }
          .dsContentSurface(DS.Radius.card)
          if binding.lanURL != nil {
            Text("The LAN hint is only an optional direct candidate after pairing. The pairing handshake itself always uses the personal relay address above.")
              .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          }
          VStack(spacing: DS.Space.s) {
            DSActionButton(title: "Confirm and pair", role: .primary, icon: .check, isTrackWide: true) {
              onConfirm()
            }
            .accessibilityIdentifier("standalone-confirm-pair")
            DSActionButton(title: "Cancel", role: .secondary, isTrackWide: true) {
              onCancel()
            }
            .accessibilityIdentifier("standalone-cancel-pair")
          }
          Text("Your current host, connection, and credentials are not changed until pairing succeeds. Cancelling leaves them untouched.")
            .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
        }
        .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l).dsLeading()
      }
      .dsCanvas()
    }
  }
  private func row(_ label: LocalizedStringKey, _ value: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.m) {
      Text(label).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.controlTrack(for: widthClass), alignment: .leading)
      Text(value).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface)
        .textSelection(.enabled).dsMultiline().dsLeading()
    }
    .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.m)
    .accessibilityElement(children: .combine)
  }
  private var divider: some View {
    Rectangle().fill(DSColor.separator).frame(height: DS.Metric.hairline).padding(.leading, DS.Space.m)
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