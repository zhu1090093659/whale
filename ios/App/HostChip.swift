import Iconoir
import RemoteKit
import SwiftUI
struct HostChip: View {
  let model: AppModel
  let action: () -> Void
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  var body: some View {
    Button(action: action) {
      HStack(spacing: DS.Space.xs) {
        DSStatusDot(
          role: link.role,
          label: link.word,
          showsLabel: false,
          isSyncing: model.store.aligning,
          isConnecting: model.store.link == .connecting)
        face
        let attention = model.hostOverview.waitingCount + model.hostOverview.failureCount
        if attention > 0 {
          Text("\(attention)").font(DS.Typography.l4.monospacedDigit())
            .foregroundStyle(DSColor.warning).accessibilityHidden(true)
            .accessibilityIdentifier("host-chip-attention")
        }
      }
      .frame(minWidth: DS.Metric.tapTarget, minHeight: DS.Metric.tapTarget, alignment: .leading).contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .accessibilityLabel(chipAccessibilityLabel)
    .accessibilityHint(String(localized: "Shows the devices this phone is paired with")).accessibilityIdentifier("host-chip")
  }
  private var alias: String { model.activeHost.map { model.hostDisplayName($0) } ?? String(localized: "Devices") }
  private var chipAccessibilityLabel: String {
    let base = "\(alias), \(NSLocalizedString(link.label, comment: ""))"
    let overview = model.hostOverview
    guard overview.hostCount > 1 || overview.waitingCount > 0 else { return base }
    return base + ", \(overview.hostCount) devices, \(overview.waitingCount) waiting, \(overview.runningCount) running"
  }
  private var link: LinkPresentation { LinkPresentation(model.store) }
  @ViewBuilder private var face: some View {
    if dynamicTypeSize.isAccessibilitySize {
      chevron
    } else {
      HStack(spacing: DS.Space.xs) {
        Text(alias).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.middle)
        chevron
      }
    }
  }
  private var chevron: some View {
    DSGlyph(.navArrowDown, size: 11).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
  }
}
struct HostPick: Identifiable, Equatable {
  let id: String
  let alias: String
}
enum HostSwitchPhase: Equatable {
  case switching(HostPick)
  case unreachable(HostPick)
  case switched(from: String?, to: String)
}
struct HostSwitchBanner: View {
  let phase: HostSwitchPhase
  var retry: (() -> Void)?
  var dismiss: (() -> Void)?
  var body: some View {
    switch phase {
    case .switching(let target):
      DSBanner(kind: .notice, text: "Switching to \(target.alias)…").accessibilityIdentifier("host-switch-progress")
    case .unreachable(let target):
      DSBanner(
        kind: .failure,
        text: "\(target.alias) couldn't be reached",
        action: DSBanner.Action(title: "Retry", identifier: "host-switch-retry") { retry?() },
        dismiss: DSBanner.Dismiss(
          identifier: "host-switch-dismiss",
          accessibilityLabel: "Dismiss this switch report"
        ) { dismiss?() }
      )
      .accessibilityIdentifier("host-switch-failure")
    case .switched(let from, let to):
      DSBanner(kind: .notice, text: from.map { "Switched from \($0)" } ?? "Switched to \(to)")
        .accessibilityIdentifier("host-switch-done")
    }
  }
}
