package dev.dsh.whale.ops

import dev.dsh.whale.core.boolOrNull
import dev.dsh.whale.core.int
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ReadinessDomain(
    val name: String,
    val available: Boolean,
    val flags: Map<String, Boolean> = emptyMap(),
    val mode: String? = null,
)

data class HostReadiness(
    val ready: Boolean,
    val proto: Int,
    val minor: Int,
    val hostTag: String?,
    val domains: List<ReadinessDomain>,
) {
    fun domainAvailable(name: String): Boolean? = domains.firstOrNull { it.name == name }?.available

    companion object {
        fun parse(json: JsonObject): HostReadiness {
            val rawDomains = json.obj("domains")
            val list = rawDomains?.entries?.map { (key, value) ->
                val obj = value as? JsonObject
                ReadinessDomain(
                    name = key,
                    available = obj?.bool("available") == true,
                    flags = obj?.entries?.mapNotNull { (k, v) -> v.boolOrNull?.let { b -> k to b } }?.toMap() ?: emptyMap(),
                    mode = obj?.string("mode"),
                )
            }?.sortedBy { it.name } ?: emptyList()
            return HostReadiness(
                ready = json.bool("ready") == true,
                proto = json.int("proto") ?: 1,
                minor = json.int("minor") ?: 0,
                hostTag = json.string("hostTag"),
                domains = list,
            )
        }
    }
}

data class DeviceSummary(
    val deviceId: String,
    val fingerprint: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val isCurrent: Boolean,
    val pushPlatform: String?,
    val pushEnvironment: String?,
    val pushLiveActivityCount: Int,
    val pushHasRelayToken: Boolean,
    val relayReceivedAt: Long?,
) {
    val shortFingerprint: String get() = fingerprint.take(16)

    companion object {
        fun parse(json: JsonObject): DeviceSummary? {
            val id = json.string("deviceId")?.takeIf { it.isNotEmpty() } ?: return null
            val push = json.obj("push")
            return DeviceSummary(
                deviceId = id,
                fingerprint = json.string("fingerprint") ?: "",
                createdAt = json.long("createdAt") ?: 0L,
                lastSeenAt = json.long("lastSeenAt") ?: 0L,
                isCurrent = json.bool("current") == true,
                pushPlatform = push?.string("platform"),
                pushEnvironment = push?.string("environment"),
                pushLiveActivityCount = push?.int("liveActivityCount") ?: 0,
                pushHasRelayToken = push?.bool("hasRelayToken") == true,
                relayReceivedAt = json.obj("relay")?.long("receivedAt"),
            )
        }
    }
}

data class LinkDiagnostics(
    val server: String,
    val proto: Int,
    val minor: Int,
    val hostTag: String?,
    val paired: Boolean,
    val deviceId: String?,
    val connectedAt: Long?,
    val uptimeMs: Long?,
    val pushEnabled: Boolean,
    val pushMode: String,
    val gatewayOk: Boolean,
    val gatewayLatencyMs: Long,
    val gatewayErrorCode: String?,
    val endpoints: Map<String, Boolean>,
) {
    companion object {
        fun parse(json: JsonObject): LinkDiagnostics? {
            val gateway = json.obj("gateway")
            val push = json.obj("push")
            val endpoints = json.obj("endpoints")?.entries?.mapNotNull { (k, v) -> v.boolOrNull?.let { b -> k to b } }?.toMap() ?: emptyMap()
            return LinkDiagnostics(
                server = json.string("server") ?: "dsh-remote-bridge",
                proto = json.int("proto") ?: 1,
                minor = json.int("minor") ?: 0,
                hostTag = json.string("hostTag"),
                paired = json.bool("paired") == true,
                deviceId = json.string("deviceId"),
                connectedAt = json.long("connectedAt"),
                uptimeMs = json.long("uptimeMs"),
                pushEnabled = push?.bool("enabled") == true,
                pushMode = push?.string("mode") ?: "off",
                gatewayOk = gateway?.bool("ok") == true,
                gatewayLatencyMs = gateway?.long("latencyMs") ?: -1L,
                gatewayErrorCode = gateway?.string("errorCode"),
                endpoints = endpoints,
            )
        }
    }
}

data class PluginEntryInfo(
    val entryId: String,
    val moduleName: String,
    val title: String?,
    val enabled: Boolean,
    val fiberPhase: String?,
    val diagnostic: String?,
) {
    companion object {
        fun localizedText(element: JsonElement?): String? {
            when (element) {
                null -> return null
                is JsonPrimitive -> return element.stringOrNull
                is JsonObject -> return element.values.firstNotNullOfOrNull { v -> (v as? JsonPrimitive)?.stringOrNull }
                else -> return null
            }
        }

        fun parse(json: JsonObject): PluginEntryInfo? {
            val module = json.string("moduleName")?.takeIf { it.isNotEmpty() } ?: return null
            val meta = json.obj("meta")
            val id = json.string("entryId")?.takeIf { it.isNotEmpty() } ?: module
            return PluginEntryInfo(
                entryId = id, moduleName = module,
                title = localizedText(meta?.get("title")) ?: localizedText(meta?.get("name")),
                enabled = json.bool("enabled") == true,
                fiberPhase = if (json["fiberPhase"] is kotlinx.serialization.json.JsonNull) null else json.string("fiberPhase"),
                diagnostic = json.string("diagnostic"),
            )
        }
    }
}

data class PluginPresetRow(
    val moduleName: String,
    val enabledLabel: String,
    val fiberPhase: String?,
)

data class PluginPresetGroup(
    val id: String,
    val name: String,
    val isDefault: Boolean,
    val broken: String?,
    val rows: List<PluginPresetRow>,
)

data class PluginInventory(
    val managementAvailable: Boolean?,
    val entries: List<PluginEntryInfo>,
    val presets: List<PluginPresetGroup>,
) {
    val activeCount: Int get() = entries.count { it.enabled && it.fiberPhase == "active" }

    companion object {
        fun parse(json: JsonObject): PluginInventory? {
            val rawEntries = json.array("entries") ?: return null
            val entries = rawEntries.mapNotNull { (it as? JsonObject)?.let(PluginEntryInfo::parse) }
            val presets = json.array("agentPresets")?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = obj.string("id") ?: return@mapNotNull null
                val rows = obj.array("rows")?.mapNotNull { r ->
                    val ro = r as? JsonObject ?: return@mapNotNull null
                    val mod = ro.string("moduleName") ?: return@mapNotNull null
                    val enabledLabel = when (val v = ro["enabled"]) {
                        is JsonPrimitive -> v.content
                        else -> "unknown"
                    }
                    PluginPresetRow(mod, enabledLabel, ro.string("fiberPhase"))
                } ?: emptyList()
                PluginPresetGroup(
                    id = id, name = obj.string("name")?.takeIf { it.isNotEmpty() } ?: id,
                    isDefault = obj.bool("isDefault") == true, broken = obj.string("broken"), rows = rows,
                )
            } ?: emptyList()
            return PluginInventory(
                managementAvailable = json.bool("managementAvailable"),
                entries = entries, presets = presets,
            )
        }
    }
}

data class DiagnosticsOpsState(
    val readiness: HostReadiness? = null,
    val readinessAvailability: OpsAvailability = OpsAvailability.Unknown,
    val readinessLoading: Boolean = false,
    val readinessError: String? = null,
    val devices: List<DeviceSummary> = emptyList(),
    val devicesAvailability: OpsAvailability = OpsAvailability.Unknown,
    val devicesLoading: Boolean = false,
    val devicesError: String? = null,
    val link: LinkDiagnostics? = null,
    val linkAvailability: OpsAvailability = OpsAvailability.Unknown,
    val linkLoading: Boolean = false,
    val linkError: String? = null,
    val plugins: PluginInventory? = null,
    val pluginsAvailability: OpsAvailability = OpsAvailability.Unknown,
    val pluginsLoading: Boolean = false,
    val pluginsError: String? = null,
    val revokingId: String? = null,
    val revokeNotice: String? = null,
    val revokeError: String? = null,
    val selfRevoked: Boolean = false,
)

class DiagnosticsOpsStore(private val transport: OpsTransport) {
    private val _state = MutableStateFlow(DiagnosticsOpsState())
    val state: StateFlow<DiagnosticsOpsState> = _state.asStateFlow()

    private fun capOk(cap: String): Boolean = transport.capabilitySupported(cap)

    suspend fun refreshAll() {
        if (capOk(OpsCapability.HOST_OPS)) {
            loadReadiness()
            loadDevices()
        } else {
            _state.update { it.copy(
                readinessAvailability = OpsAvailability.Unavailable(OpsCapability.HOST_OPS),
                devicesAvailability = OpsAvailability.Unavailable(OpsCapability.HOST_OPS),
            ) }
        }
        if (capOk(OpsCapability.DIAGNOSTICS)) {
            loadLink()
            loadPlugins()
        } else {
            _state.update { it.copy(
                linkAvailability = OpsAvailability.Unavailable(OpsCapability.DIAGNOSTICS),
                pluginsAvailability = OpsAvailability.Unavailable(OpsCapability.DIAGNOSTICS),
            ) }
        }
    }

    suspend fun loadReadiness() {
        if (!capOk(OpsCapability.HOST_OPS)) {
            _state.update { it.copy(readinessAvailability = OpsAvailability.Unavailable(OpsCapability.HOST_OPS)) }
            return
        }
        _state.update { it.copy(readinessLoading = true, readinessError = null) }
        try {
            val body = transport.request(OpsMethod.HOST_READINESS, JsonObject(emptyMap()))
            _state.update { it.copy(readiness = HostReadiness.parse(body), readinessLoading = false, readinessAvailability = OpsAvailability.Available, readinessError = null) }
        } catch (e: CancellationException) {
            _state.update { it.copy(readinessLoading = false) }; throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            if (info.isCapabilityGap(OpsCode.HOST_OPS_UNAVAILABLE)) {
                _state.update { it.copy(readinessLoading = false, readinessAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.HOST_OPS_UNAVAILABLE), readinessError = null) }
            } else {
                _state.update { it.copy(readinessLoading = false, readinessError = "${info.code?.let { c -> "$c: " } ?: ""}${info.message}") }
            }
        }
    }

    suspend fun loadDevices() {
        if (!capOk(OpsCapability.HOST_OPS)) {
            _state.update { it.copy(devicesAvailability = OpsAvailability.Unavailable(OpsCapability.HOST_OPS)) }
            return
        }
        _state.update { it.copy(devicesLoading = true, devicesError = null) }
        try {
            val body = transport.request(OpsMethod.DEVICES_LIST, JsonObject(emptyMap()))
            val list = body.array("devices")?.mapNotNull { (it as? JsonObject)?.let(DeviceSummary::parse) }
            if (list == null) {
                _state.update { it.copy(devicesLoading = false, devicesError = "devices.list: unreadable reply") }
            } else {
                _state.update { it.copy(devices = list, devicesLoading = false, devicesAvailability = OpsAvailability.Available, devicesError = null) }
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(devicesLoading = false) }; throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            if (info.isCapabilityGap(OpsCode.HOST_OPS_UNAVAILABLE)) {
                _state.update { it.copy(devicesLoading = false, devicesAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.HOST_OPS_UNAVAILABLE), devicesError = null) }
            } else {
                _state.update { it.copy(devicesLoading = false, devicesError = "${info.code?.let { c -> "$c: " } ?: ""}${info.message}") }
            }
        }
    }

    suspend fun loadLink() {
        if (!capOk(OpsCapability.DIAGNOSTICS)) {
            _state.update { it.copy(linkAvailability = OpsAvailability.Unavailable(OpsCapability.DIAGNOSTICS)) }
            return
        }
        _state.update { it.copy(linkLoading = true, linkError = null) }
        try {
            val body = transport.request(OpsMethod.DIAGNOSTICS_LINK, JsonObject(emptyMap()))
            val link = LinkDiagnostics.parse(body)
            _state.update { it.copy(link = link, linkLoading = false, linkAvailability = OpsAvailability.Available, linkError = if (link == null) "diagnostics.link: unreadable reply" else null) }
        } catch (e: CancellationException) {
            _state.update { it.copy(linkLoading = false) }; throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            if (info.isCapabilityGap(OpsCode.DIAGNOSTICS_UNAVAILABLE)) {
                _state.update { it.copy(linkLoading = false, linkAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.DIAGNOSTICS_UNAVAILABLE), linkError = null) }
            } else {
                _state.update { it.copy(linkLoading = false, linkError = "${info.code?.let { c -> "$c: " } ?: ""}${info.message}") }
            }
        }
    }

    suspend fun loadPlugins() {
        if (!capOk(OpsCapability.DIAGNOSTICS)) {
            _state.update { it.copy(pluginsAvailability = OpsAvailability.Unavailable(OpsCapability.DIAGNOSTICS)) }
            return
        }
        _state.update { it.copy(pluginsLoading = true, pluginsError = null) }
        try {
            val body = transport.request(OpsMethod.PLUGINS_LIST, JsonObject(emptyMap()))
            val plugins = PluginInventory.parse(body)
            _state.update {
                if (plugins == null) it.copy(pluginsLoading = false, pluginsError = "plugins.list: unreadable reply")
                else it.copy(plugins = plugins, pluginsLoading = false, pluginsAvailability = OpsAvailability.Available, pluginsError = null)
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(pluginsLoading = false) }; throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            if (info.isCapabilityGap(OpsCode.PLUGINS_UNAVAILABLE, OpsCode.DIAGNOSTICS_UNAVAILABLE)) {
                _state.update { it.copy(pluginsLoading = false, pluginsAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.PLUGINS_UNAVAILABLE), pluginsError = null) }
            } else {
                _state.update { it.copy(pluginsLoading = false, pluginsError = "${info.code?.let { c -> "$c: " } ?: ""}${info.message}") }
            }
        }
    }

    /** Revokes one paired device on the host roster. Single attempt; self-revoke also closes our socket after reply. */
    suspend fun revokeDevice(deviceId: String): Boolean {
        if (_state.value.revokingId != null) return false
        if (!capOk(OpsCapability.HOST_OPS)) {
            _state.update { it.copy(revokeError = "This host does not serve device revocation (host.ops.v1 missing).") }
            return false
        }
        _state.update { it.copy(revokingId = deviceId, revokeNotice = null, revokeError = null) }
        return try {
            val body = transport.request(OpsMethod.DEVICES_REVOKE, buildJsonObject { put("deviceId", deviceId) })
            val revoked = body.bool("revoked") == true
            val targetWasCurrent = _state.value.devices.firstOrNull { it.deviceId == deviceId }?.isCurrent == true
            _state.update { s ->
                s.copy(
                    revokingId = null,
                    devices = if (revoked) s.devices.filterNot { it.deviceId == deviceId } else s.devices,
                    selfRevoked = s.selfRevoked || (revoked && targetWasCurrent),
                    revokeNotice = when {
                        !revoked -> "Device was not in the host roster (already revoked or unknown)."
                        targetWasCurrent -> "This phone was revoked. The host will close this connection; pair again to reconnect."
                        else -> "Device access revoked on host and its live sockets closed."
                    },
                    revokeError = null,
                )
            }
            revoked
        } catch (e: CancellationException) {
            _state.update { it.copy(revokingId = null) }; throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            // If revoking self closed the socket right around the response, still surface a non-retried explanation.
            _state.update { it.copy(
                revokingId = null,
                revokeError = "${info.code?.let { c -> "$c: " } ?: ""}${info.message} (not retried automatically)",
            ) }
            false
        }
    }

    fun clearFeedback() {
        _state.update { it.copy(revokeNotice = null, revokeError = null, readinessError = null, devicesError = null, linkError = null, pluginsError = null) }
    }
}