import Foundation
import Observation
import RemoteKit
import SwiftUI

/// What the share sheet is doing, or why it cannot do it.
@MainActor
@Observable
final class ShareSheetModel {
  enum Phase: Equatable {
    case working
    case noContainer
    case notWrittenYet
    case unreadable(String)
    case noSessions
    case nothingShared
    case ready(SharedSnapshot)
  }

  var phase: Phase = .working
  var omittedImages = 0
  var notice: String?
  var busy = false
}

/// The share sheet: one session, picked by name, and the payload goes over as an id.
struct ShareRootView: View {
  let model: ShareSheetModel
  let onPick: (String) -> Void

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      header
      content
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    .background(Color(.systemBackground))
  }

  // MARK: - Title

  private var header: some View {
    VStack(alignment: .leading, spacing: 4) {
      Text("Send to Whale")
        .font(.headline)
      if case .ready(let snapshot) = model.phase {
        Text(verbatim: "\(asOf(snapshot.writtenAt)) · \(connectionWord(snapshot.connection.state))")
          .font(.footnote)
          .foregroundStyle(.secondary)
          .accessibilityIdentifier("share-as-of")
      }
      if model.omittedImages > 0 {
        Text(
          "Only the first \(ShareDraftStore.maximumImages) images were taken; \(model.omittedImages) more were left out."
        )
          .font(.footnote)
          .foregroundStyle(.secondary)
          .fixedSize(horizontal: false, vertical: true)
          .accessibilityIdentifier("share-omitted-images")
      }
      if let notice = model.notice {
        Text(verbatim: notice)
          .font(.footnote)
          .foregroundStyle(.red)
          .fixedSize(horizontal: false, vertical: true)
          .accessibilityIdentifier("share-notice")
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
    .padding(.horizontal, 20)
    .padding(.top, 16)
    .padding(.bottom, 8)
  }

  // MARK: - One state at a time

  @ViewBuilder private var content: some View {
    switch model.phase {
    case .working:
      ProgressView("Preparing the share")
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityIdentifier("share-state-working")
    case .noContainer:
      state(
        title: "Whale cannot reach its shared storage.",
        detail: "The app group is missing from this build, so a share has nowhere to go. This is a signing or entitlement problem, not an empty roster.",
        identifier: "share-state-no-container")
    case .notWrittenYet:
      state(
        title: "Open Whale once, then share again.",
        detail: "The session list comes from the app. Until it has run on this phone and read the host, there is nothing here to pick.",
        identifier: "share-state-not-written")
    case .unreadable(let reason):
      state(
        title: "Whale's last session list cannot be read here.",
        verbatim: reason,
        identifier: "share-state-unreadable")
    case .noSessions:
      state(
        title: "No sessions to send to.",
        detail: "The app's last read of the host found none. Start a session on the Mac, open Whale once, then share again.",
        identifier: "share-state-no-sessions")
    case .nothingShared:
      state(
        title: "This share handed over nothing.",
        detail: "No link, text or image arrived from the app you shared from, so there is nothing to send.",
        identifier: "share-state-nothing-shared")
    case .ready(let snapshot):
      roster(snapshot)
    }
  }

  private func state(
    title: LocalizedStringKey, detail: LocalizedStringKey, identifier: String
  ) -> some View {
    stateView(Text(title), Text(detail), identifier: identifier)
  }

  private func state(
    title: LocalizedStringKey, verbatim detail: String, identifier: String
  ) -> some View {
    stateView(Text(title), Text(verbatim: detail), identifier: identifier)
  }

  private func stateView(_ title: Text, _ detail: Text, identifier: String) -> some View {
    VStack(alignment: .leading, spacing: 8) {
      title
        .font(.headline)
        .fixedSize(horizontal: false, vertical: true)
      detail
        .font(.subheadline)
        .foregroundStyle(.secondary)
        .fixedSize(horizontal: false, vertical: true)
    }
    .frame(maxWidth: .infinity, alignment: .leading)
    .padding(.horizontal, 20)
    .padding(.top, 8)
    .accessibilityIdentifier(identifier)
  }

  // MARK: - The roster

  /// One section per workspace, host order inside each, host order between them.
  private struct WorkspaceGroup: Identifiable {
    let id: String
    let rows: [SharedSnapshot.Session]
  }

  private func groups(of snapshot: SharedSnapshot) -> [WorkspaceGroup] {
    var order: [String] = []
    var rows: [String: [SharedSnapshot.Session]] = [:]
    for session in snapshot.sessions {
      let name = session.workspaceShort.flatMap { $0.isEmpty ? nil : $0 }
        ?? String(localized: "No workspace")
      if rows[name] == nil { order.append(name) }
      rows[name, default: []].append(session)
    }
    return order.map { WorkspaceGroup(id: $0, rows: rows[$0] ?? []) }
  }

  private func roster(_ snapshot: SharedSnapshot) -> some View {
    List {
      ForEach(groups(of: snapshot)) { group in
        Section {
          ForEach(group.rows) { session in
            Button {
              onPick(session.id)
            } label: {
              row(session, workspace: group.id)
            }
            .buttonStyle(.plain)
            .disabled(model.busy)
            .accessibilityIdentifier("share-row-" + session.id)
          }
        } header: {
          Text(group.id)
        }
      }
    }
    .listStyle(.insetGrouped)
    .scrollContentBackground(.hidden)
  }

  private func row(_ session: SharedSnapshot.Session, workspace: String) -> some View {
    HStack(spacing: 8) {
      VStack(alignment: .leading, spacing: 2) {
        Text(session.name)
          .font(.body)
          .foregroundStyle(.primary)
          .lineLimit(1)
        Text(verbatim: "\(workspace) · \(statusWord(session.agentRunning))")
          .font(.footnote)
          .foregroundStyle(.secondary)
          .lineLimit(1)
      }
      Spacer(minLength: 8)
      Image(systemName: "chevron.right")
        .font(.footnote)
        .foregroundStyle(.tertiary)
    }
    .frame(minHeight: 44)
    .contentShape(Rectangle())
  }

  // MARK: - Words

  private func asOf(_ milliseconds: Double) -> String {
    let date = Date(timeIntervalSince1970: milliseconds / 1000)
    let time = Calendar.current.isDateInToday(date)
      ? date.formatted(Date.FormatStyle(date: .omitted, time: .shortened, locale: Self.locale))
      : date.formatted(Date.FormatStyle(date: .abbreviated, time: .shortened, locale: Self.locale))
    return String(localized: "As of") + " " + time
  }

  private static let locale = Locale(identifier: Bundle.main.preferredLocalizations.first ?? "en")

  private func statusWord(_ agentRunning: Bool) -> String {
    agentRunning ? String(localized: "running") : String(localized: "idle")
  }

  private func connectionWord(_ state: SharedSnapshot.Connection.State) -> String {
    switch state {
    case .idle: return String(localized: "idle")
    case .connecting: return String(localized: "connecting")
    case .live: return String(localized: "live")
    case .liveUnpaired: return String(localized: "live, not paired")
    case .retrying: return String(localized: "reconnecting")
    case .failed: return String(localized: "failed")
    case .closed: return String(localized: "closed")
    }
  }
}
