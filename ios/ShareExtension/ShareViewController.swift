import RemoteKit
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// The share extension's entry point: what was shared becomes a draft in the app group,
final class ShareViewController: UIViewController {
  private let model = ShareSheetModel()
  private let store = ShareDraftStore()
  private var payload: Payload?

  /// What the sheet handed over, resolved into the two shapes a draft can carry.
  private struct Payload {
    let url: String?
    let text: String?
    let images: [ShareDraft.Image]
  }

  override func viewDidLoad() {
    super.viewDidLoad()
    view.backgroundColor = .systemBackground
    embedSheet()
    Task { await load() }
  }

  // MARK: - The sheet

  private func embedSheet() {
    let sheet = ShareRootView(model: model) { [weak self] sessionID in
      self?.handOver(sessionID: sessionID)
    }
    let hosting = UIHostingController(rootView: sheet)
    addChild(hosting)
    hosting.view.translatesAutoresizingMaskIntoConstraints = false
    view.addSubview(hosting.view)
    NSLayoutConstraint.activate([
      hosting.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      hosting.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      hosting.view.topAnchor.constraint(equalTo: view.topAnchor),
      hosting.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
    ])
    hosting.didMove(toParent: self)
  }

  // MARK: - Reading

  private func load() async {
    store.prune()
    guard store.directoryURL != nil else {
      model.phase = .noContainer
      return
    }
    guard let payload = await resolvePayload() else {
      model.phase = .nothingShared
      return
    }
    self.payload = payload
    do {
      guard let snapshot = try SharedSnapshotStore().read() else {
        model.phase = .notWrittenYet
        return
      }
      model.phase = snapshot.sessions.isEmpty ? .noSessions : .ready(snapshot)
    } catch {
      if case SharedSnapshotStore.Failure.containerUnavailable = error {
        model.phase = .noContainer
      } else {
        model.phase = .unreadable(Self.sentence(for: error))
      }
    }
  }

  private func resolvePayload() async -> Payload? {
    let providers = (extensionContext?.inputItems as? [NSExtensionItem])?
      .flatMap { $0.attachments ?? [] } ?? []
    var url: String?
    var text: String?
    for provider in providers {
      if url == nil, provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
        url = await string(from: provider, type: UTType.url.identifier)
      } else if text == nil,
        provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier)
      {
        text = await string(from: provider, type: UTType.plainText.identifier)
      }
    }
    let imageProviders = providers.filter {
      $0.hasItemConformingToTypeIdentifier(UTType.image.identifier)
    }
    var images: [ShareDraft.Image] = []
    for provider in imageProviders.prefix(ShareDraftStore.maximumImages) {
      if let image = await stageImage(from: provider, type: UTType.image.identifier) {
        images.append(image)
      }
    }
    model.omittedImages = max(0, imageProviders.count - ShareDraftStore.maximumImages)
    guard url != nil || text != nil || !images.isEmpty else { return nil }
    return Payload(url: url, text: text, images: images)
  }

  private func string(from provider: NSItemProvider, type: String) async -> String? {
    await withCheckedContinuation { continuation in
      provider.loadItem(forTypeIdentifier: type, options: nil) { item, _ in
        let value: String?
        switch item {
        case let url as URL: value = url.absoluteString
        case let url as NSURL: value = url.absoluteString
        case let string as String: value = string
        case let attributed as NSAttributedString: value = attributed.string
        case let data as Data: value = String(data: data, encoding: .utf8)
        default: value = nil
        }
        let trimmed = value?.trimmingCharacters(in: .whitespacesAndNewlines)
        continuation.resume(returning: (trimmed?.isEmpty ?? true) ? nil : trimmed)
      }
    }
  }

  private func stageImage(from provider: NSItemProvider, type: String) async -> ShareDraft.Image? {
    let store = self.store
    return await withCheckedContinuation { continuation in
      provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
        guard let url else {
          continuation.resume(returning: nil)
          return
        }
        continuation.resume(returning: try? store.stageImage(at: url, uti: type))
      }
    }
  }

  // MARK: - Handing over

  private func handOver(sessionID: String) {
    guard let payload, !model.busy else { return }
    model.busy = true
    model.notice = nil
    let draftID: String
    do {
      draftID = try store.write(
        sessionID: sessionID,
        url: payload.url,
        text: payload.text,
        images: payload.images)
    } catch {
      model.busy = false
      model.notice = Self.sentence(for: error)
      return
    }
    guard let link = Self.link(draftID: draftID), let context = extensionContext else {
      model.busy = false
      model.notice = String(localized: "The hand-over could not be built.")
      return
    }
    context.open(link) { _ in
      context.completeRequest(returningItems: nil)
    }
  }

  private static func link(draftID: String) -> URL? {
    var components = URLComponents()
    components.scheme = DeepLink.scheme
    components.host = "send"
    components.queryItems = [URLQueryItem(name: "draft", value: draftID)]
    return components.url
  }

  // MARK: - Words

  private static func sentence(for error: Error) -> String {
    switch error {
    case ShareDraftStore.Failure.containerUnavailable:
      return String(
        localized: "Whale's app group is not reachable from here, so this share has nowhere to go.")
    case ShareDraftStore.Failure.stageFailed(let reason):
      return String(localized: "The shared file could not be copied into Whale's storage: \(reason)")
    case ShareDraftStore.Failure.writeFailed(let reason):
      return String(localized: "This share could not be written for Whale: \(reason)")
    case SharedSnapshotStore.Failure.containerUnavailable:
      return String(localized: "Whale's app group is not reachable from here.")
    case SharedSnapshotStore.Failure.readFailed(let reason):
      return String(localized: "The file Whale wrote could not be opened: \(reason)")
    case SharedSnapshotStore.Failure.decodeFailed:
      return String(localized: "The file Whale wrote is not in a shape this build understands.")
    case SharedSnapshotStore.Failure.unsupportedVersion(let found, let expected):
      return String(
        localized:
          "Whale writes version \(found) and this build reads version \(expected). Update the app, open it once, then share again."
      )
    case SharedSnapshotStore.Failure.writeFailed(let reason):
      return String(localized: "Writing the snapshot failed: \(reason)")
    default:
      return String(describing: error)
    }
  }
}
