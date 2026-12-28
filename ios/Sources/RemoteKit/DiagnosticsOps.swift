import Foundation
import Observation

public enum HostOpsMethod {
  public static let hostOpsCapability = ProtocolV1.hostOpsCapability
  public static let diagnosticsCapability = ProtocolV1.diagnosticsCapability
  public static let hostReadiness = ProtocolV1.Method.hostReadiness
  public static let devicesList = ProtocolV1.Method.devicesList
  public static let devicesRevoke = ProtocolV1.Method.devicesRevoke
  public static let diagnosticsLink = ProtocolV1.Method.diagnosticsLink
  public static let pluginsList = ProtocolV1.Method.pluginsList
  public static let hostOpsUnavailable = ProtocolV1.Code.hostOpsUnavailable
  public static let pluginsUnavailable = ProtocolV1.Code.pluginsUnavailable
}

public struct HostReadinessDomain: Sendable, Equatable, Identifiable {
  public let key: String
  public let available: Bool
  public let flags: [String: Bool]
  public let textValues: [String: String]
  public var id: String { key }
  public var summary: String {
    var parts = [available ? String(localized: "Available") : String(localized: "Unavailable")]
    for key in flags.keys.sorted() {
      parts.append("\(key): \(flags[key] == true ? "yes" : "no")")
    }
    for key in textValues.keys.sorted() {
      if let value = textValues[key] { parts.append("\(key): \(value)") }
    }
    return parts.joined(separator: " · ")
  }
}

public struct HostReadiness: Sendable, Equatable {
  public let ready: Bool
  public let proto: Int
  public let minor: Int
  public let hostTag: String?
  public let domains: [HostReadinessDomain]

  private static let domainOrder = ["session", "jobs", "schedule", "queue", "search", "files", "fileReferences", "fileUpload", "plugins", "push"]

  public static func parse(_ json: JSONValue) -> HostReadiness? {
    guard let rawDomains = json.object("domains") else { return nil }
    let keys = domainOrder.filter { rawDomains[$0] != nil } + rawDomains.keys.filter { !domainOrder.contains($0) }.sorted()
    let domains = keys.compactMap { key -> HostReadinessDomain? in
      guard let body = rawDomains[key]?.objectValue else { return nil }
      var flags: [String: Bool] = [:]
      var strings: [String: String] = [:]
      for (k, v) in body where k != "available" {
        if let b = v.boolValue { flags[k] = b }
        else if let s = v.stringValue { strings[k] = s }
      }
      return HostReadinessDomain(key: key, available: body["available"]?.boolValue ?? false, flags: flags, textValues: strings)
    }
    return HostReadiness(
      ready: json.bool("ready") == true, proto: json.intFromNumber("proto") ?? 1,
      minor: json.intFromNumber("minor") ?? 0, hostTag: json.string("hostTag"), domains: domains)
  }
}

public struct DiagnosticEndpoint: Sendable, Equatable, Identifiable {
  public let name: String
  public let available: Bool
  public var id: String { name }
}

private func opsIntValue(_ value: JSONValue?) -> Int? {
  switch value {
  case .int(let n): return n
  case .double(let d) where d.isFinite: return Int(d)
  default: return nil
  }
}
public struct LinkDiagnostics: Sendable, Equatable {
  public let server: String
  public let proto: Int
  public let minor: Int
  public let hostTag: String?
  public let paired: Bool
  public let deviceID: String?
  public let connectedAt: Double?
  public let uptimeMs: Double?
  public let pushEnabled: Bool
  public let pushMode: String
  public let gatewayOK: Bool
  public let gatewayLatencyMs: Int
  public let gatewayErrorCode: String?
  public let endpoints: [DiagnosticEndpoint]

  public static func parse(_ json: JSONValue) -> LinkDiagnostics? {
    guard let server = json.nonEmpty("server"), let gateway = json.object("gateway") else { return nil }
    let endpointDict = json.object("endpoints") ?? [:]
    let endpoints = endpointDict.keys.sorted().map { key in
      DiagnosticEndpoint(name: key, available: endpointDict[key]?.boolValue ?? false)
    }
    let push = json.object("push")
    return LinkDiagnostics(
      server: server, proto: json.intFromNumber("proto") ?? 1, minor: json.intFromNumber("minor") ?? 0,
      hostTag: json.string("hostTag"), paired: json.bool("paired") == true, deviceID: json.string("deviceId"),
      connectedAt: json["connectedAt"]?.doubleValue, uptimeMs: json["uptimeMs"]?.doubleValue,
      pushEnabled: push?["enabled"]?.boolValue ?? false, pushMode: push?["mode"]?.stringValue ?? "unknown",
      gatewayOK: gateway["ok"]?.boolValue ?? false, gatewayLatencyMs: opsIntValue(gateway["latencyMs"]) ?? 0,
      gatewayErrorCode: gateway["errorCode"]?.stringValue, endpoints: endpoints)
  }
}

public struct PluginEntryModel: Sendable, Equatable, Identifiable {
  public let entryID: String
  public let moduleName: String
  public let title: String
  public let detail: String?
  public let enabled: Bool
  public let fiberPhase: String
  public let diagnostic: String?
  public var id: String { entryID }
  public init?(json: JSONValue) {
    guard let module = json.nonEmpty("moduleName") else { return nil }
    let rawID = json.string("entryId") ?? ""
    entryID = rawID.isEmpty ? module : rawID
    moduleName = module
    let meta = json.object("meta")
    let metaTitle = localizedMetaText(meta?["title"] ?? .null)
    title = metaTitle ?? module
    detail = localizedMetaText(meta?["description"] ?? .null)
    enabled = json.bool("enabled") == true
    fiberPhase = json.string("fiberPhase") ?? "none"
    diagnostic = json.string("diagnostic")
  }
}

public func localizedMetaText(_ json: JSONValue) -> String? {
  if let s = json.stringValue, !s.isEmpty { return s }
  guard let object = json.objectValue, !object.isEmpty else { return nil }
  if let en = object["en"]?.stringValue, !en.isEmpty { return en }
  for key in object.keys.sorted() {
    if let value = object[key]?.stringValue, !value.isEmpty { return value }
  }
  return nil
}

public struct PluginPresetRow: Sendable, Equatable, Identifiable {
  public let rowID: String
  public let moduleName: String
  public let enabledLabel: String
  public let fiberPhase: String
  public let condition: String?
  public var id: String { rowID }
  public init?(json: JSONValue, index: Int) {
    guard let module = json.nonEmpty("moduleName") else { return nil }
    moduleName = module
    rowID = (json.string("entryId") ?? "") + "#\(index)"
    if let flag = json.bool("enabled") { enabledLabel = flag ? "on" : "off" }
    else if let raw = json.string("enabled") { enabledLabel = raw }
    else { enabledLabel = "unknown" }
    fiberPhase = json.string("fiberPhase") ?? "none"
    condition = json.string("condition")
  }
}

public struct PluginPresetGroup: Sendable, Equatable, Identifiable {
  public let groupID: String
  public let name: String
  public let isDefault: Bool
  public let broken: String?
  public let rows: [PluginPresetRow]
  public var id: String { groupID }
  public init?(json: JSONValue) {
    guard let id = json.nonEmpty("id") else { return nil }
    groupID = id
    name = json.nonEmpty("name") ?? id
    isDefault = json.bool("isDefault") == true
    broken = json.string("broken")
    rows = json.array("rows").enumerated().compactMap { PluginPresetRow(json: $0.element, index: $0.offset) }
  }
}

public struct PluginInventoryModel: Sendable, Equatable {
  public let managementAvailable: Bool
  public let entries: [PluginEntryModel]
  public let agentPresets: [PluginPresetGroup]
  public static func parse(_ json: JSONValue) -> PluginInventoryModel? {
    guard json["entries"]?.arrayValue != nil else { return nil }
    return PluginInventoryModel(
      managementAvailable: json.bool("managementAvailable") == true,
      entries: json.array("entries").compactMap(PluginEntryModel.init),
      agentPresets: json.array("agentPresets").compactMap(PluginPresetGroup.init))
  }
}

@MainActor
@Observable
public final class DiagnosticsOpsStore {
  public private(set) var readinessAvailability: OpsAvailability = .unknown
  public private(set) var readiness: HostReadiness?
  public private(set) var readinessLoading = false
  public private(set) var readinessError: String?
  public private(set) var linkAvailability: OpsAvailability = .unknown
  public private(set) var linkDiagnostics: LinkDiagnostics?
  public private(set) var linkLoading = false
  public private(set) var linkError: String?
  public private(set) var pluginsAvailability: OpsAvailability = .unknown
  public private(set) var pluginInventory: PluginInventoryModel?
  public private(set) var pluginsLoading = false
  public private(set) var pluginsError: String?
  public var pluginQuery = ""
  public private(set) var lastLinkLive = false

  private let transport: any OpsTransport
  private var signalTask: Task<Void, Never>?

  public init(transport: any OpsTransport) { self.transport = transport }

  public var filteredPluginEntries: [PluginEntryModel] {
    guard let all = pluginInventory?.entries else { return [] }
    let q = pluginQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    guard !q.isEmpty else { return all }
    return all.filter { $0.title.lowercased().contains(q) || $0.moduleName.lowercased().contains(q) || $0.entryID.lowercased().contains(q) }
  }

  public func loadAll() async {
    await loadReadiness()
    await loadLink()
    await loadPlugins()
  }

  public func loadReadiness() async {
    if let block = await capabilityBlock(HostOpsMethod.hostOpsCapability) { readinessAvailability = block }
    guard !readinessAvailability.isUnavailable, !readinessLoading else { return }
    readinessLoading = true
    defer { readinessLoading = false }
    do {
      let body = try await transport.opsRequest(HostOpsMethod.hostReadiness, payload: .object([:]))
      guard let parsed = HostReadiness.parse(body) else { readinessError = "host.readiness: unreadable reply"; return }
      readiness = parsed; readinessAvailability = .available; readinessError = nil
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([HostOpsMethod.hostOpsUnavailable]) {
        readinessAvailability = .unavailable(info.code ?? HostOpsMethod.hostOpsUnavailable); readinessError = nil
      } else { readinessError = "\(info.code.map { "\($0): " } ?? "")\(info.message)" }
    }
  }

  public func loadLink() async {
    if let block = await capabilityBlock(HostOpsMethod.diagnosticsCapability) { linkAvailability = block }
    guard !linkAvailability.isUnavailable, !linkLoading else { return }
    linkLoading = true
    defer { linkLoading = false }
    do {
      let body = try await transport.opsRequest(HostOpsMethod.diagnosticsLink, payload: .object([:]))
      guard let parsed = LinkDiagnostics.parse(body) else { linkError = "diagnostics.link: unreadable reply"; return }
      linkDiagnostics = parsed; linkAvailability = .available; linkError = nil
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap(["diagnostics-unavailable"]) {
        linkAvailability = .unavailable(info.code ?? "diagnostics-unavailable"); linkError = nil
      } else { linkError = "\(info.code.map { "\($0): " } ?? "")\(info.message)" }
    }
  }

  public func loadPlugins() async {
    if let block = await capabilityBlock(HostOpsMethod.diagnosticsCapability) { pluginsAvailability = block }
    guard !pluginsAvailability.isUnavailable, !pluginsLoading else { return }
    pluginsLoading = true
    defer { pluginsLoading = false }
    do {
      let body = try await transport.opsRequest(HostOpsMethod.pluginsList, payload: .object([:]))
      guard let parsed = PluginInventoryModel.parse(body) else { pluginsError = "plugins.list: unreadable reply"; return }
      pluginInventory = parsed; pluginsAvailability = .available; pluginsError = nil
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([HostOpsMethod.pluginsUnavailable, "diagnostics-unavailable"]) {
        pluginsAvailability = .unavailable(info.code ?? HostOpsMethod.pluginsUnavailable); pluginsError = nil
      } else { pluginsError = "\(info.code.map { "\($0): " } ?? "")\(info.message)" }
    }
  }

  public func startObserving() {
    guard signalTask == nil else { return }
    signalTask = Task { [weak self] in
      guard let self else { return }
      let stream = await self.transport.opsEventStream()
      for await signal in stream {
        if Task.isCancelled { break }
        if case .link(let state) = signal {
          let live = state.isLive
          if live && !self.lastLinkLive { await self.loadAll() }
          self.lastLinkLive = live
        }
      }
    }
  }

  public func stop() { signalTask?.cancel(); signalTask = nil }

  private func capabilityBlock(_ capability: String) async -> OpsAvailability? {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(capability) { return .unavailable(capability) }
    return nil
  }
}

/// Sole confirmation gate for `devices.revoke` across every iOS revoke entry point.
/// Only `body.bool("revoked") == true` confirms; legacy `ok`, missing `revoked`,
/// non-boolean values and `revoked:false` never confirm a revoke.
public enum DeviceRevokeConfirmation {
  public static func isConfirmed(_ body: JSONValue) -> Bool {
    body.bool("revoked") == true
  }
}

public struct PairedDevice: Sendable, Equatable, Identifiable {
  public let deviceID: String
  public let fingerprint: String
  public let createdAt: Double?
  public let lastSeenAt: Double?
  public let isCurrent: Bool
  public let pushPlatform: String?
  public let pushEnvironment: String?
  public let pushBundle: String?
  public let liveActivityCount: Int
  public let hasRelayToken: Bool
  public let relayReceivedAt: Double?

  public var id: String { deviceID }
  public var shortFingerprint: String { String(fingerprint.prefix(12)) }
  public init(json: JSONValue) {
    deviceID = json.nonEmpty("deviceId") ?? ""
    fingerprint = json.string("fingerprint") ?? ""
    createdAt = json["createdAt"]?.doubleValue
    lastSeenAt = json["lastSeenAt"]?.doubleValue
    isCurrent = json.bool("current") == true
    let push = json.object("push")
    pushPlatform = push?["platform"]?.stringValue
    pushEnvironment = push?["environment"]?.stringValue
    pushBundle = push?["bundle"]?.stringValue
    liveActivityCount = opsIntValue(push?["liveActivityCount"]) ?? 0
    hasRelayToken = push?["hasRelayToken"]?.boolValue ?? false
    relayReceivedAt = json.object("relay")?["receivedAt"]?.doubleValue
  }
  public static func parseList(_ json: JSONValue) -> [PairedDevice] {
    json.array("devices").compactMap { $0.nonEmpty("deviceId") != nil ? PairedDevice(json: $0) : nil }
  }
}

@MainActor
@Observable
public final class DevicesStore {
  public private(set) var availability: OpsAvailability = .unknown
  public private(set) var devices: [PairedDevice] = []
  public private(set) var loading = false
  public private(set) var errorMessage: String?
  public private(set) var noticeMessage: String?
  public private(set) var revokingDeviceID: String?
  public private(set) var selfRevoked = false

  private let transport: any OpsTransport

  public init(transport: any OpsTransport) { self.transport = transport }

  public func load() async {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(HostOpsMethod.hostOpsCapability) {
      availability = .unavailable(HostOpsMethod.hostOpsCapability); return
    }
    guard !availability.isUnavailable, !loading else { return }
    loading = true
    defer { loading = false }
    do {
      let body = try await transport.opsRequest(HostOpsMethod.devicesList, payload: .object([:]))
      devices = PairedDevice.parseList(body)
      availability = .available; errorMessage = nil
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([HostOpsMethod.hostOpsUnavailable]) {
        availability = .unavailable(info.code ?? HostOpsMethod.hostOpsUnavailable); errorMessage = nil
      } else {
        errorMessage = "\(info.code.map { "\($0): " } ?? "")\(info.message)"
      }
    }
  }

  /// Single attempt only: devices.revoke is never retried blindly on timeout or disconnect.
  @discardableResult
  public func revoke(deviceID: String) async -> Bool {
    guard !availability.isUnavailable, revokingDeviceID == nil else { return false }
    let target = devices.first(where: { $0.deviceID == deviceID })
    revokingDeviceID = deviceID
    defer { revokingDeviceID = nil }
    do {
      let body = try await transport.opsRequest(HostOpsMethod.devicesRevoke, payload: .object(["deviceId": .string(deviceID)]))
      guard DeviceRevokeConfirmation.isConfirmed(body) else {
        errorMessage = nil
        noticeMessage = String(localized: "That device was not found on the host; nothing was revoked. Refresh the device list to confirm.")
        return false
      }
      devices.removeAll { $0.deviceID == deviceID }
      errorMessage = nil
      if target?.isCurrent == true {
        selfRevoked = true
        noticeMessage = String(localized: "This phone was unpaired from the host. This connection will close and pairing is needed again.")
      } else {
        noticeMessage = String(localized: "Device revoked and its active connections closed.")
      }
      return true
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([HostOpsMethod.hostOpsUnavailable]) {
        availability = .unavailable(info.code ?? HostOpsMethod.hostOpsUnavailable); errorMessage = nil
      } else if info.code == "timeout" || info.code == "disconnected" {
        errorMessage = nil
        if target?.isCurrent == true {
          noticeMessage = String(localized: "Outcome unknown: this phone's revoke timed out or disconnected before confirmation. Refresh the device list to confirm; self-revoke is not yet confirmed.")
        } else {
          noticeMessage = String(localized: "Outcome unknown: the revoke timed out or disconnected before confirmation. Refresh the device list to confirm; it was not retried automatically.")
        }
      } else {
        errorMessage = "\(info.message) (not retried automatically — refresh the device list to confirm)"
      }
      return false
    }
  }
}
