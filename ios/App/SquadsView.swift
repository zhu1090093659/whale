import Iconoir
import RemoteKit
import SwiftUI
struct SquadRoute: Hashable {
  let id: String
}
struct SquadsSections: View {
  @Binding var path: NavigationPath
  @Environment(AppModel.self) private var model
  private var store: SquadsStore { model.squads }
  private var canReach: Bool { model.store.link.isLive && model.store.paired }
  private var announcesSquads: Bool { model.store.hostCapabilities.contains(ProtocolV1.squadsCapability) }
  var body: some View {
    if let error = store.errorMessage, !store.squads.isEmpty {
      Section {
        DSBanner(kind: .failure, failure: DSFailure(text: error))
          .listRowInsets(
            EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset, bottom: DS.Space.xs, trailing: DS.Metric.contentInset)
          )
          .listRowBackground(Color.clear).listRowSeparator(.hidden)
      }
    }
    Section {
      if !store.squads.isEmpty {
        ForEach(store.squads) { squad in
          Button {
            path.append(SquadRoute(id: squad.id))
          } label: { SquadRow(squad: squad) }
          .buttonStyle(.plain).accessibilityHint(String(localized: "Opens this squad's members and run history"))
          .listRowInsets(
            EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset, bottom: DS.Space.xs, trailing: DS.Metric.contentInset)
          )
          .listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
      } else {
        emptyState
          .listRowInsets(EdgeInsets(top: 0, leading: DS.Metric.contentInset, bottom: 0, trailing: DS.Metric.contentInset))
          .listRowBackground(Color.clear).listRowSeparator(.hidden)
      }
    } header: { squadCountHeader }
  }
  static func read(_ model: AppModel) async {
    guard model.store.link.isLive && model.store.paired else { return }
    await model.squads.refresh()
  }
  private var squadCountHeader: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      Text("Squads").font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
      if !store.squads.isEmpty {
        Text(store.squads.count == 1 ? String(localized: "1 squad") : String(localized: "\(store.squads.count) squads"))
          .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
      }
      Spacer(minLength: 0)
    }
    .textCase(nil).accessibilityElement(children: .combine).accessibilityAddTraits(.isHeader)
    .accessibilityIdentifier("squads-count")
  }
  @ViewBuilder private var emptyState: some View {
    if !canReach {
      DSEmptyState(
        icon: model.store.link.isLive ? .key : .flash,
        title: model.store.link.isLive ? "Not paired yet" : "Not connected",
        detail: model.store.link.isLive
          ? "This phone is on the host and not paired to it, so the host will not answer for its squads yet. Pair it from the status mark in the bar; the list comes back on its own once the pairing lands."
          : "The link is \(NSLocalizedString(model.store.link.word, comment: "")). Squads are read over the same connection as the session roster, so they come back with the link."
      )
      .accessibilityIdentifier("squads-not-reachable")
    } else if !announcesSquads {
      DSEmptyState(
        icon: .minusSquare,
        title: "This host has no squad channel",
        detail: "The bridge on this Mac announced no \(ProtocolV1.squadsCapability) in its hello, so there is no squad surface to read and no frame was sent. Squads are defined in the dsh-agents plugin and served by the bridge; this phone never derives them from the task board."
      )
      .accessibilityIdentifier("squads-no-capability")
    } else if case .unavailable(let code) = store.availability, code != ProtocolV1.squadsCapability {
      DSEmptyState(
        icon: .server,
        title: "This host cannot reach its squads",
        detail: "The bridge announced \(ProtocolV1.squadsCapability) and answered \(code): it has no reachable squad domain on this Mac. The list is not empty — there is nothing on the host to read."
      )
      .accessibilityIdentifier("squads-unavailable")
    } else if store.loading && store.squads.isEmpty {
      DSEmptyState(
        icon: .refresh,
        title: "Reading the squads",
        detail: "The host is connected and has not answered \(ProtocolV1.Method.squadsState) yet."
      )
      .accessibilityIdentifier("squads-reading")
    } else if let error = store.errorMessage, store.squads.isEmpty {
      DSEmptyState(icon: .warningTriangle, title: String(localized: "The squads could not be read"), detail: error)
      .accessibilityIdentifier("squads-read-failed")
    } else {
      DSEmptyState(
        icon: .group,
        title: "No squads on this host",
        detail: "Squads defined in the dsh-agents plugin on the Mac appear here, with their members and run history."
      )
      .accessibilityIdentifier("squads-empty")
    }
  }
}
private struct SquadRow: View {
  let squad: Squad
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    HStack(spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        Text(squad.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2)
          .multilineTextAlignment(.leading).dsLeading()
        HStack(spacing: DS.Space.s) {
          DSBadge(text: memberText, role: .neutral, icon: .group).fixedSize()
          Spacer(minLength: 0)
        }
        if let summary = squad.summary {
          Text(summary).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(2)
            .multilineTextAlignment(.leading).dsLeading()
        }
      }
      .dsLeading()
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true)
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .frame(minHeight: DS.Metric.rowMinHeight, alignment: .leading).dsContentSurface(DS.Radius.card)
    .frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .combine)
    .accessibilityLabel(accessibilityText).accessibilityIdentifier("squads-row-\(squad.id)")
  }
  private var memberText: String {
    squad.memberCount == 1
      ? String(localized: "1 member")
      : String(format: NSLocalizedString("%lld members", comment: ""), squad.memberCount)
  }
  private var accessibilityText: String {
    var parts = [squad.title, memberText]
    if let summary = squad.summary { parts.append(summary) }
    return parts.joined(separator: ", ")
  }
}
