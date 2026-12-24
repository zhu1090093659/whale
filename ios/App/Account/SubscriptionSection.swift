import Iconoir
import RemoteKit
import StoreKit
import SwiftUI
import UIKit
@MainActor
struct SubscriptionSection: View {
  @Environment(AppModel.self) private var model
  @State private var actionError: String?
  @State private var showsPlans = false
  private var store: BillingStore { model.billing }
  var body: some View {
    Section {
      planRow
      if showsPlans {
        choice(.plus)
        choice(.pro)
        if !store.isLoadingProducts, store.products.isEmpty {
          Button {
            Task { await store.loadProducts() }
          } label: {
            DSListRow(icon: .refresh, title: "Retry")
          }
          .accessibilityIdentifier("settings-subscription-retry-products")
        }
        restoreRow
        manageRow
        if let failure {
          DSBanner(kind: .failure, failure: banner(failure)).listRowBackground(Color.clear).listRowSeparator(.hidden)
            .accessibilityIdentifier("settings-subscription-failure")
        } else if let note = phaseNote {
          Text(note).font(DS.Typography.supporting).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
            .padding(.leading, DS.Metric.listIconColumn + DS.Space.m).listRowSeparator(.hidden)
            .accessibilityIdentifier("settings-subscription-state")
        }
        Text(legalNotice).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).tint(DSColor.accentText).dsMultiline()
          .padding(.leading, DS.Metric.listIconColumn + DS.Space.m).listRowSeparator(.hidden)
          .accessibilityIdentifier("settings-subscription-legal")
      }
    }
    .dsSettingsRows()
  }
  private var planRow: some View {
    DSListFold(icon: .crown, title: "Subscription", runtimeSubtitle: planTitle, isOpen: $showsPlans) {
      if store.entitlement == nil, store.entitlementError == nil {
        ProgressView().controlSize(.mini).accessibilityIdentifier("settings-subscription-tier-pending")
      }
    }
    .accessibilityIdentifier("settings-subscription-plans")
    .task {
      await store.loadProducts()
      await store.syncEntitlement()
      store.startTransactionObserver()
    }
    .onChange(of: showsPlans) { _, open in
      guard open, store.products.isEmpty, !store.isLoadingProducts else { return }
      Task { await store.loadProducts() }
    }
  }
  private var planTitle: String {
    PlanSummary.title(
      trialDaysRemaining: store.trialDaysRemaining,
      entitlement: store.entitlement,
      error: store.entitlementError)
  }
  private func choice(_ tier: Entitlement.Tier) -> some View {
    let product = store.product(for: tier)
    let isCurrent = store.tier == tier
    return DSListRow(
      icon: tier == .plus ? .star : .sparks,
      title: product?.displayName ?? "Whale \(tier.title)",
      subtitle: choiceNote(product, isCurrent: isCurrent)
    ) {
      if !isCurrent {
        DSActionButton(title: purchaseTitle(tier, product: product), role: .primary, isLoading: store.isPurchasing(tier)) {
          buy(tier)
        }
        .fixedSize().disabled(product == nil || store.isPurchasing(tier) || !model.account.isSignedIn)
        .accessibilityIdentifier("settings-subscription-buy-\(tier.rawValue)")
      } else if isCurrent { DSBadge(text: "Current", role: .accent) }
    }
  }
  private func choiceNote(_ product: BillingProduct?, isCurrent: Bool) -> String {
    guard let product else {
      return store.isLoadingProducts
        ? String(localized: "Loading…")
        : String(localized: "Not available in this region")
    }
    let price = product.displayPrice + "\u{2060}/\u{2060}" + String(localized: "mo")
    if !isCurrent, let trial = product.trialLine {
      return String(format: NSLocalizedString("%1$@, then %2$@", comment: ""), trial, price)
    }
    return price
  }
  private func purchaseTitle(_ tier: Entitlement.Tier, product: BillingProduct?) -> String {
    product?.trialDays != nil ? String(localized: "Try free") : String(localized: "Subscribe")
  }
  private var restoreRow: some View {
    Button {
      restore()
    } label: {
      DSListRow(icon: .refresh, title: "Restore purchases") {
        if store.isRestoring { ProgressView().controlSize(.small) }
      }
    }
    .disabled(store.isRestoring).accessibilityIdentifier("settings-subscription-restore")
  }
  private var manageRow: some View {
    Button {
      manage()
    } label: {
      DSListRow(icon: .creditCard, title: "Manage subscription") { DSListAccessory(kind: .external) }
    }
    .accessibilityIdentifier("settings-subscription-manage")
  }
  private func buy(_ tier: Entitlement.Tier) {
    actionError = nil
    Task {
      do {
        try await store.purchase(tier: tier)
      } catch { actionError = (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription }
    }
  }
  private func restore() {
    actionError = nil
    Task {
      do {
        try await store.restore()
      } catch { actionError = (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription }
    }
  }
  private func manage() {
    actionError = nil
    guard let scene = activeScene else {
      actionError = String(localized: "The App Store sheet needs an active window.")
      return
    }
    Task {
      do {
        try await AppStore.showManageSubscriptions(in: scene)
      } catch { actionError = error.localizedDescription }
    }
  }
  private var activeScene: UIWindowScene? {
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    return scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
  }
  private var failure: String? {
    if isFixtureArmed { return nil }
    if let actionError { return actionError }
    if case .failed(let message) = store.phase { return message }
    if store.verificationFailure != nil {
      return String(localized: "The App Store could not verify this purchase. Nothing was charged.")
    }
    return store.productsError ?? store.entitlementError
  }
  private func banner(_ text: String) -> DSFailure {
    let split = DSFailure(text: text)
    return DSFailure(title: translated(split.title), detail: split.detail.map(translated), raw: split.raw)
  }
  private func translated(_ layer: DSText) -> DSText {
    guard case let .verbatim(sentence) = layer else { return layer }
    return .verbatim(NSLocalizedString(sentence, comment: ""))
  }
  private var isFixtureArmed: Bool {
    #if DEBUG
      return BillingFixture.isEnabled
    #else
      return false
    #endif
  }
  private var phaseNote: LocalizedStringKey? {
    switch store.phase {
    case .idle, .failed: return nil
    case .purchasing(let tier): return "Completing the \(tier.title) purchase…"
    case .purchased(let tier):
      return "\(tier.title) purchase completed. Your plan updates once the account service confirms it."
    case .pending(let tier):
      return "\(tier.title) is waiting for approval. Nothing changes until the App Store confirms the payment."
    case .cancelled(let tier): return "\(tier.title) purchase cancelled. Your plan has not changed."
    }
  }
  private var legalNotice: AttributedString {
    var eula = AttributedString(String(localized: "Terms of Use (EULA)"))
    eula.link = AccountAPI.standardEULAURL
    var privacy = AttributedString(String(localized: "Privacy Policy"))
    privacy.link = AccountAPI.privacyPolicyURL.absoluteURL
    let lead = String(localized: "Plans renew automatically until cancelled.") + " "
    return AttributedString(lead) + eula + AttributedString(" · ") + privacy
  }
}
