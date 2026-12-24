import RemoteKit
import SwiftUI
extension SubagentThread.State {
  var markRole: DSStatusRole {
    switch self {
    case .settled: return .ok
    case .running: return .running
    case .failed, .restored: return .neutral
    }
  }
  var markSpins: Bool { self == .running }
  var markIsHollow: Bool { self == .restored }
}
struct RunStateDot: View {
  let state: SubagentThread.State
  var size: DSStatusDot.Size = .bare
  var isKnownRunning: Bool = false
  var body: some View {
    DSStatusDot(
      role: state.markRole,
      label: state.rawValue,
      showsLabel: false,
      isSyncing: state.markSpins || isKnownRunning,
      size: size,
      isHollow: state.markIsHollow
    )
    .accessibilityHidden(true)
  }
}
