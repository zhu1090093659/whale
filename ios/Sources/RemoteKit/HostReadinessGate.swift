import Foundation

public struct LongRunReadinessReport: Equatable, Sendable {
  public let canProceed: Bool
  public let checked: Bool
  public let blockers: [String]
  public let warnings: [String]
  public let hostTag: String?
  public init(
    canProceed: Bool, checked: Bool, blockers: [String], warnings: [String], hostTag: String? = nil
  ) {
    self.canProceed = canProceed; self.checked = checked; self.blockers = blockers
    self.warnings = warnings; self.hostTag = hostTag
  }
  public var summary: String {
    if !blockers.isEmpty { return blockers.joined(separator: " · ") }
    if !warnings.isEmpty { return warnings.joined(separator: " · ") }
    return checked ? "Host readiness check passed." : "Link is live; readiness endpoint not supported on this host."
  }
}

public enum LongRunReadinessGate {
  public static func evaluate(
    readiness: HostReadiness?,
    availability: OpsAvailability = .unknown,
    linkIsLive: Bool,
    requiredDomains: Set<String> = ["session"],
    requirePush: Bool = false
  ) -> LongRunReadinessReport {
    guard linkIsLive else {
      return LongRunReadinessReport(
        canProceed: false, checked: false, blockers: ["Host connection is not live."], warnings: [])
    }
    if availability.isUnavailable {
      return LongRunReadinessReport(
        canProceed: true, checked: false, blockers: [],
        warnings: ["This host does not expose host.readiness; proceeded on a live link."])
    }
    guard let readiness else {
      return LongRunReadinessReport(
        canProceed: true, checked: false, blockers: [],
        warnings: ["Readiness data was not returned; proceeded on a live link."])
    }
    var blockers: [String] = []
    var warnings: [String] = []
    let domains = Dictionary(uniqueKeysWithValues: readiness.domains.map { ($0.key, $0) })
    for key in requiredDomains.sorted() {
      guard let domain = domains[key] else {
        warnings.append("Readiness domain '\(key)' was not reported.")
        continue
      }
      if !domain.available { blockers.append("Host domain '\(key)' is unavailable.") }
    }
    if !readiness.ready, requiredDomains.contains("session"),
       domains["session"]?.available != true,
       !blockers.contains(where: { $0.contains("session") }) {
      blockers.append("Host session domain is not ready.")
    }
    if let push = domains["push"], !push.available {
      let message = "Push is disabled on this host; completion notifications may not arrive."
      if requirePush { blockers.append(message) } else { warnings.append(message) }
    }
    return LongRunReadinessReport(
      canProceed: blockers.isEmpty, checked: true, blockers: blockers, warnings: warnings, hostTag: readiness.hostTag)
  }

  /// Single host.readiness call, never retried blindly. Old bridges degrade to live-link preflight.
  public static func check(
    transport: any OpsTransport,
    linkIsLive: Bool,
    requiredDomains: Set<String> = ["session"],
    requirePush: Bool = false
  ) async -> LongRunReadinessReport {
    guard linkIsLive else {
      return evaluate(readiness: nil, linkIsLive: false, requiredDomains: requiredDomains, requirePush: requirePush)
    }
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(ProtocolV1.hostOpsCapability) {
      return evaluate(
        readiness: nil, availability: .unavailable(ProtocolV1.hostOpsCapability), linkIsLive: true,
        requiredDomains: requiredDomains, requirePush: requirePush)
    }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.hostReadiness, payload: .object([:]))
      let parsed = HostReadiness.parse(body)
      return evaluate(
        readiness: parsed, availability: parsed == nil ? .unavailable("unreadable-readiness") : .available,
        linkIsLive: true, requiredDomains: requiredDomains, requirePush: requirePush)
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([ProtocolV1.Code.hostOpsUnavailable]) {
        return evaluate(
          readiness: nil, availability: .unavailable(info.code ?? ProtocolV1.Code.hostOpsUnavailable), linkIsLive: true,
          requiredDomains: requiredDomains, requirePush: requirePush)
      }
      return LongRunReadinessReport(
        canProceed: true, checked: false, blockers: [],
        warnings: ["Readiness check could not be read (\(info.code ?? info.message)); link is live."])
    }
  }
}