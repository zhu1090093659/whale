package dev.dsh.whale.host

import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.ops.HostReadiness
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.OpsCode
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.ops.OpsTransport

data class HostReadinessReport(
    val canProceed: Boolean,
    val checked: Boolean,
    val blockers: List<String>,
    val warnings: List<String>,
    val hostTag: String? = null,
) {
    val summary: String
        get() = when {
            blockers.isNotEmpty() -> blockers.joinToString(" · ")
            warnings.isNotEmpty() -> warnings.joinToString(" · ")
            checked -> "Host readiness check passed."
            else -> "Link is live; readiness endpoint not supported on this host."
        }
}

/** Long-run readiness preflight: single host.readiness call, never retried blindly, degrades on old hosts. */
object HostReadinessGate {
    fun evaluate(
        readiness: HostReadiness?,
        availability: OpsAvailability = OpsAvailability.Unknown,
        linkIsLive: Boolean,
        requiredDomains: Set<String> = setOf("session"),
        requirePush: Boolean = false,
    ): HostReadinessReport {
        if (!linkIsLive) return HostReadinessReport(false, false, listOf("Host connection is not live."), emptyList())
        if (availability.isUnavailable) {
            return HostReadinessReport(true, false, emptyList(), listOf("This host does not expose host.readiness; proceeded on a live link."))
        }
        if (readiness == null) {
            return HostReadinessReport(true, false, emptyList(), listOf("Readiness data was not returned; proceeded on a live link."))
        }
        val blockers = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val domains = readiness.domains.associateBy { it.name }
        for (key in requiredDomains.sorted()) {
            val domain = domains[key]
            if (domain == null) warnings += "Readiness domain '$key' was not reported."
            else if (!domain.available) blockers += "Host domain '$key' is unavailable."
        }
        if (!readiness.ready && "session" in requiredDomains && domains["session"]?.available != true &&
            blockers.none { it.contains("session") }
        ) {
            blockers += "Host session domain is not ready."
        }
        val push = domains["push"]
        if (push != null && !push.available) {
            val message = "Push is disabled on this host; completion notifications may not arrive."
            if (requirePush) blockers += message else warnings += message
        }
        return HostReadinessReport(blockers.isEmpty(), true, blockers, warnings, readiness.hostTag)
    }

    suspend fun check(
        transport: OpsTransport,
        linkIsLive: Boolean = transport.link.value.let { it is LinkState.Live && it.paired },
        requiredDomains: Set<String> = setOf("session"),
        requirePush: Boolean = false,
    ): HostReadinessReport {
        if (!linkIsLive) return evaluate(null, linkIsLive = false, requiredDomains = requiredDomains, requirePush = requirePush)
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && OpsCapability.HOST_OPS !in caps) {
            return evaluate(null, OpsAvailability.Unavailable(OpsCapability.HOST_OPS), true, requiredDomains, requirePush)
        }
        return try {
            val body = transport.request(OpsMethod.HOST_READINESS, kotlinx.serialization.json.JsonObject(emptyMap()))
            val parsed = HostReadiness.parse(body)
            evaluate(parsed, OpsAvailability.Available, true, requiredDomains, requirePush)
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            val info = OpsErrorInfo.from(error)
            if (info.isCapabilityGap(OpsCode.HOST_OPS_UNAVAILABLE)) {
                return evaluate(
                    null, OpsAvailability.Unavailable(info.code ?: OpsCode.HOST_OPS_UNAVAILABLE),
                    true, requiredDomains, requirePush,
                )
            }
            HostReadinessReport(
                canProceed = true, checked = false, blockers = emptyList(),
                warnings = listOf("Readiness check could not be read (${info.code ?: info.message.take(60)}); link is live."),
            )
        }
    }
}
