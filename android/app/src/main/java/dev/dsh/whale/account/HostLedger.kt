package dev.dsh.whale.account

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.RelaySuffixes
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.security.CredentialStore
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.security.DeviceIdentity
import java.net.URI
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class PairedHost(
    val id: String,
    val alias: String,
    val origin: String,
    val relayOrigin: String? = null,
    val deviceId: String,
    val pairedAtEpochSeconds: Long,
    val lastUsedAtEpochSeconds: Long,
    val lastSessionId: String? = null,
    val vaultHostId: String = "",
    val relayProvider: String? = null,
    val publicOrigin: String? = null,
    val routeId: String? = null,
    val relayPin: String? = null,
) {
    /** A chosen alias wins; prefer a host-reported name to an automatically generated relay address. */
    fun displayName(hostTag: String?): String {
        val automatic = defaultAlias(origin)
        return alias.takeIf { it.isNotBlank() && it != automatic }
            ?: hostTag?.trim()?.takeIf { it.isNotEmpty() } ?: automatic
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("alias", alias)
        put("origin", origin)
        relayOrigin?.let { put("relayOrigin", it) }
        put("deviceId", deviceId)
        put("pairedAt", pairedAtEpochSeconds)
        put("lastUsedAt", lastUsedAtEpochSeconds)
        lastSessionId?.let { put("lastSessionId", it) }
        put("vaultHostId", vaultHostId)
        relayProvider?.let { put("relayProvider", it) }
        publicOrigin?.let { put("publicOrigin", it) }
        routeId?.let { put("routeId", it) }
        relayPin?.let { put("relayPin", it) }
    }

    fun standaloneInspection(): dev.dsh.whale.core.StandaloneGroupInspection =
        dev.dsh.whale.core.inspectStandaloneGroup(
            relayProvider, publicOrigin, routeId, relayPin, origin = origin, relayOrigin = relayOrigin,
        )

    fun standaloneSessionState(): dev.dsh.whale.core.StandaloneSessionState = when (val state = standaloneInspection()) {
        is dev.dsh.whale.core.StandaloneGroupInspection.Absent -> dev.dsh.whale.core.StandaloneSessionState.Disabled
        is dev.dsh.whale.core.StandaloneGroupInspection.Valid ->
            dev.dsh.whale.core.StandaloneSessionState.Active(state.binding, state.lanOrigin)
        is dev.dsh.whale.core.StandaloneGroupInspection.Invalid -> dev.dsh.whale.core.StandaloneSessionState.Blocked(state.failure)
    }

    fun standaloneBindingOrNull(): dev.dsh.whale.core.StandaloneRelayBinding? =
        (standaloneInspection() as? dev.dsh.whale.core.StandaloneGroupInspection.Valid)?.binding

    fun standaloneLanOrigin(): String? =
        (standaloneInspection() as? dev.dsh.whale.core.StandaloneGroupInspection.Valid)?.lanOrigin

    /** Canonical configured relay entry for standalone hosts. */
    fun configuredOrigin(): String = standaloneBindingOrNull()?.publicOrigin ?: origin

    companion object {
        fun mintId(): String = String.format(Locale.US, "h-%08x", Random.nextInt())
        fun mintVaultHostId(): String = String.format(Locale.US, "vh-%08x", Random.nextInt())

        fun defaultAlias(origin: String): String {
            val trimmed = origin.trim()
            val host = runCatching { URI(trimmed).host }.getOrNull()
            return when {
                !host.isNullOrEmpty() -> host
                trimmed.isEmpty() -> "Host"
                else -> trimmed
            }
        }

        fun fromJson(obj: JsonObject): PairedHost = PairedHost(
            id = obj.string("id") ?: "",
            alias = obj.string("alias") ?: "",
            origin = obj.string("origin") ?: "",
            relayOrigin = obj.string("relayOrigin"),
            deviceId = obj.string("deviceId") ?: "",
            pairedAtEpochSeconds = obj.long("pairedAt") ?: 0L,
            lastUsedAtEpochSeconds = obj.long("lastUsedAt") ?: 0L,
            lastSessionId = obj.string("lastSessionId"),
            vaultHostId = obj.string("vaultHostId") ?: "",
            relayProvider = obj.string("relayProvider"),
            publicOrigin = obj.string("publicOrigin"),
            routeId = obj.string("routeId"),
            relayPin = obj.string("relayPin"),
        )
    }
}

object HostQuota {
    const val OFFICIAL_LIMIT = 2

    fun usesOfficial(origin: String?, relay: String?): Boolean =
        RelaySuffixes.isOfficialOrigin(origin) || RelaySuffixes.isOfficialOrigin(relay)

    fun usesOfficial(host: PairedHost): Boolean =
        usesOfficial(host.origin, host.relayOrigin) || RelaySuffixes.isOfficialOrigin(host.publicOrigin)

    fun check(rows: List<PairedHost>, replacingId: String?, origin: String?, relay: String?) {
        if (!usesOfficial(origin, relay)) return
        val official = rows.filter(::usesOfficial)
        if (official.size >= OFFICIAL_LIMIT && official.none { it.id == replacingId }) throw HostQuotaException()
    }
}

class HostQuotaException : Exception(AccountStrings.ERROR_HOST_QUOTA)


sealed class HostLedgerException(val userMessage: String) : Exception(userMessage) {
    data object EmptyToken : HostLedgerException("This pairing came back without a token.")
    data object EmptyId : HostLedgerException("This host has no local id to keep its credential under.")
    data class UnknownHost(val hostId: String) : HostLedgerException("That host is no longer saved on this phone.")
}

/**
 * Local multi-host metadata ledger. Bearer tokens and device credentials live ONLY in [secrets]
 * (Keystore-encrypted), never inside the SharedPreferences metadata JSON.
 */
class HostLedger(
    private val prefs: KeyValuePrefs,
    private val secrets: HostSecretVault,
    private val origins: PairingOriginStore,
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private val _revision = MutableStateFlow(0L)
    /** Emits on every ledger write so Compose readers never hold a stale ledger snapshot. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    val hosts: List<PairedHost> get() = synchronized(this) { ordered(stored()) }

    val activeId: String?
        get() = synchronized(this) {
            val id = prefs.getString(ACTIVE_ID_KEY)?.takeIf { it.isNotEmpty() } ?: return null
            if (stored().any { it.id == id }) id else null
        }

    val active: PairedHost? get() = activeId?.let { id -> host(id) }

    fun host(id: String): PairedHost? = synchronized(this) { stored().firstOrNull { it.id == id } }

    fun token(id: String): String? = secrets.loadString(tokenAccount(id))

    /** Adds or updates a host and makes it active. Recheck before touching any credentials, including during restore. */
    @Synchronized
    fun add(host: PairedHost, token: String) {
        val bearer = token.trim()
        if (bearer.isEmpty()) throw HostLedgerException.EmptyToken
        val id = host.id.trim()
        if (id.isEmpty()) throw HostLedgerException.EmptyId
        val group = host.standaloneInspection()
        if (group is dev.dsh.whale.core.StandaloneGroupInspection.Invalid) {
            throw dev.dsh.whale.core.StandaloneBindingException(group.failure)
        }
        val rows = stored()
        HostQuota.check(rows, id, host.origin, host.relayOrigin)
        val wanted = host.alias.trim().ifEmpty { PairedHost.defaultAlias(host.origin) }
        val record = host.copy(id = id, alias = uniqueAlias(wanted, rows, excluding = id))
        secrets.storeString(bearer, tokenAccount(id))
        if (record.deviceId.isNotEmpty()) {
            secrets.storeString(record.deviceId, deviceIdAccount(id))
        } else {
            secrets.removeString(deviceIdAccount(id))
        }
        val next = rows.toMutableList()
        val index = next.indexOfFirst { it.id == id }
        if (index >= 0) next[index] = record else next.add(record)
        persist(next)
        makeActive(id, record.origin)
        bumpRevision()
    }

    @Synchronized
    fun checkPairing(origin: String, relay: String?) {
        val rows = stored()
        val held = rows.firstOrNull { HostMatch.sameHost(it, origin, relay, null) }
        HostQuota.check(rows, held?.id, origin, relay)
    }

    /** Keep old records, but never dial more than two official hosts. Insertion order survives selection. */
    @Synchronized
    fun officialRouteAllowed(id: String?): Boolean {
        val rows = stored()
        val target = rows.firstOrNull { it.id == id }
        if (target != null && target.standaloneSessionState() is dev.dsh.whale.core.StandaloneSessionState.Blocked) return false
        val reserved = rows.filter(HostQuota::usesOfficial).take(HostQuota.OFFICIAL_LIMIT)
        return reserved.size < HostQuota.OFFICIAL_LIMIT || reserved.any { it.id == id }
    }

    /** Quota gate covering every origin a candidate set could actually dial. */
    fun checkPairingOrigins(origin: String?, relay: String?, candidateOrigins: List<String> = emptyList()) {
        val official = (listOfNotNull(origin, relay) + candidateOrigins).firstOrNull { RelaySuffixes.isOfficialOrigin(it) }
            ?: return
        val rows = stored()
        val held = rows.firstOrNull { row ->
            HostQuota.usesOfficial(row) && (
                HostMatch.sameHost(row, origin, relay, null) ||
                    candidateOrigins.any { candidate -> HostMatch.sameHost(row, candidate, null, null) }
                )
        }
        HostQuota.check(rows, held?.id, official, origin)
    }

    @Synchronized
    fun setActive(id: String) {
        val rows = stored()
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) throw HostLedgerException.UnknownHost(id)
        val updated = rows[index].copy(lastUsedAtEpochSeconds = nowEpochSeconds())
        val next = rows.toMutableList()
        next[index] = updated
        persist(next)
        makeActive(id, updated.origin)
        bumpRevision()
    }

    @Synchronized
    fun rename(id: String, alias: String) {
        val wanted = alias.trim()
        if (wanted.isEmpty()) return
        val rows = stored()
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return
        val next = rows.toMutableList()
        next[index] = next[index].copy(alias = uniqueAlias(wanted, rows, excluding = id))
        persist(next)
        bumpRevision()
    }

    @Synchronized
    fun forget(id: String) {
        val rows = stored()
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return
        secrets.removeString(tokenAccount(id))
        secrets.removeString(deviceIdAccount(id))
        val wasActive = activeId == id
        val remaining = rows.filterIndexed { i, _ -> i != index }
        removeHostTag(id)
        persist(remaining)
        if (wasActive) {
            val next = ordered(remaining).firstOrNull()
            if (next != null) makeActive(next.id, next.origin) else prefs.remove(ACTIVE_ID_KEY)
        }
        bumpRevision()
    }

    /** Exact rollback for a failed pairing attempt, including in-place token updates of an existing route. */
    @Synchronized
    fun restoreSnapshot(rows: List<PairedHost>, activeId: String?, tokens: Map<String, String>) {
        val previous = stored()
        val keepIds = rows.map { it.id }.toSet()
        for (old in previous) {
            if (old.id !in keepIds) {
                secrets.removeString(tokenAccount(old.id))
                secrets.removeString(deviceIdAccount(old.id))
                removeHostTag(old.id)
            }
        }
        for (row in rows) {
            tokens[row.id]?.takeIf { it.isNotBlank() }?.let { secrets.storeString(it, tokenAccount(row.id)) }
            if (row.deviceId.isNotEmpty()) secrets.storeString(row.deviceId, deviceIdAccount(row.id))
        }
        persist(rows)
        val targetActive = activeId?.takeIf { it in keepIds }
        if (targetActive != null) {
            prefs.putString(ACTIVE_ID_KEY, targetActive)
            rows.firstOrNull { it.id == targetActive }?.let { origins.storeOrigin(it.origin) }
        } else {
            prefs.remove(ACTIVE_ID_KEY)
        }
        bumpRevision()
    }

    @Synchronized
    fun recordLanding(sessionId: String?, hostId: String) {
        val rows = stored()
        val index = rows.indexOfFirst { it.id == hostId }
        if (index < 0) return
        val landing = sessionId?.takeIf { it.isNotEmpty() }
        if (rows[index].lastSessionId == landing) return
        val next = rows.toMutableList()
        next[index] = next[index].copy(lastSessionId = landing)
        persist(next)
        bumpRevision()
    }

    /** Maps a bridge-reported hostTag (from host.readiness / diagnostics.link / push) back to a local host. */
    fun hostTag(id: String): String? = synchronized(this) {
        tagMap()[id]
    }

    /** Only resolves tags that uniquely identify one saved host; ambiguous or unknown tags return null. */
    fun hostIdForTag(tag: String?): String? {
        val clean = tag?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 } ?: return null
        return synchronized(this) {
            val ids = stored().map { it.id }.toSet()
            val matches = tagMap().filter { (id, value) -> id in ids && value == clean }.keys.toList()
            if (matches.size == 1) matches.first() else null
        }
    }

    fun noteHostTag(id: String, tag: String?) {
        val clean = tag?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 && it.none { ch -> ch.isISOControl() } } ?: return
        synchronized(this) {
            if (stored().none { it.id == id }) return
            if (tagMap()[id] == clean) return
            val next = tagMap().toMutableMap().apply { put(id, clean) }
            prefs.putString(HOST_TAGS_KEY, tagsJson(next))
            bumpRevision()
        }
    }

    private fun removeHostTag(id: String) {
        val map = tagMap()
        if (id !in map) return
        val next = map.toMutableMap().apply { remove(id) }
        prefs.putString(HOST_TAGS_KEY, tagsJson(next))
    }

    private fun tagMap(): Map<String, String> = try {
        val obj = prefs.getString(HOST_TAGS_KEY)?.let { WireJson.parseToJsonElement(it) as? JsonObject }
        obj?.mapValues { (_, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty() }
            ?.filterValues { it.isNotEmpty() } ?: emptyMap()
    } catch (_: Exception) {
        emptyMap()
    }

    private fun tagsJson(map: Map<String, String>): String =
        JsonObject(map.mapValues { (_, value) -> JsonPrimitive(value) }).toString()

    private fun bumpRevision() {
        _revision.value = _revision.value + 1L
    }

    /**
     * Cloud vault adoption rule (§6): match by vaultHostId, never overwrite existing local hosts,
     * keep current active host unchanged unless local ledger was completely empty.
     */
    @Synchronized
    fun adoptMissing(entries: List<PairingEntry>, onLimit: () -> Unit = {}): Int {
        val before = stored()
        val wasEmpty = before.isEmpty()
        val previousActiveId = activeId
        val previousActiveOrigin = active?.origin
        val missing = VaultAdoption.missing(entries, before)
        var firstAddedId: String? = null
        var added = 0
        for (entry in missing) {
            val local = PairedHost(
                id = PairedHost.mintId(),
                alias = entry.alias?.trim()?.takeIf { it.isNotEmpty() } ?: PairedHost.defaultAlias(entry.origin),
                origin = entry.origin,
                relayOrigin = entry.relayOrigin,
                deviceId = entry.deviceId,
                pairedAtEpochSeconds = entry.savedAtEpochSeconds,
                lastUsedAtEpochSeconds = entry.savedAtEpochSeconds,
                vaultHostId = entry.hostId,
                relayProvider = entry.relayProvider,
                publicOrigin = entry.publicOrigin,
                routeId = entry.routeId,
                relayPin = entry.relayPin,
            )
            val trimmedToken = entry.token.trim()
            if (trimmedToken.isEmpty()) continue
            try {
                add(local, trimmedToken)
            } catch (_: HostQuotaException) {
                onLimit()
                continue // Later entries may be self-hosted. Never delete or replace the cloud copy.
            } catch (_: dev.dsh.whale.core.StandaloneBindingException) {
                continue // Never downgrade a malformed standalone group to legacy.
            }
            val addedId = hosts.firstOrNull { it.vaultHostId == entry.hostId }?.id
            if (firstAddedId == null) firstAddedId = addedId
            added += 1
        }
        if (!wasEmpty && previousActiveId != null) {
            val prev = stored().firstOrNull { it.id == previousActiveId }
            if (prev != null) makeActive(prev.id, previousActiveOrigin ?: prev.origin)
        } else if (wasEmpty) {
            firstAddedId?.let { firstId ->
                val first = stored().firstOrNull { it.id == firstId }
                if (first != null) makeActive(first.id, first.origin)
            }
        }
        return added
    }

    private fun stored(): List<PairedHost> {
        val raw = prefs.getString(HOSTS_KEY) ?: return emptyList()
        return try {
            val arr = WireJson.parseToJsonElement(raw).arrayOrNull ?: return emptyList()
            arr.mapNotNull { (it as? JsonObject)?.let(PairedHost::fromJson)?.takeIf { h -> h.id.isNotEmpty() } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun persist(rows: List<PairedHost>) {
        prefs.putString(HOSTS_KEY, JsonArray(rows.map { it.toJson() }).toString())
    }

    private fun makeActive(id: String, origin: String) {
        prefs.putString(ACTIVE_ID_KEY, id)
        origins.storeOrigin(origin)
    }

    private fun tokenAccount(id: String): String = "device-token." + id
    private fun deviceIdAccount(id: String): String = "device-id." + id

    companion object {
        const val HOSTS_KEY = "WhalePairedHosts"
        const val ACTIVE_ID_KEY = "WhaleActiveHostID"
        const val HOST_TAGS_KEY = "WhaleHostTags"

        fun ordered(rows: List<PairedHost>): List<PairedHost> = rows.sortedWith(
            compareByDescending<PairedHost> { it.lastUsedAtEpochSeconds }.thenBy { it.id },
        )

        fun uniqueAlias(wanted: String, rows: List<PairedHost>, excluding: String): String {
            val taken = rows.filter { it.id != excluding }.map { it.alias }.toSet()
            if (wanted !in taken) return wanted
            var index = 2
            while ((wanted + " " + index) in taken) index += 1
            return wanted + " " + index
        }
    }
}

/**
 * Mirrors the active ledger host into security/CredentialStore used by CoreContainer's BridgeClient.
 * Production callers should inject their shared DeviceIdentity's kind, e.g. { identity.kind.wireName }.
 * The default provider queries real DeviceIdentity.kind (never a hardcoded guess) and is kept for
 * test/standalone compatibility.
 */
class BridgeCredentialBinder(
    private val credentials: CredentialStore,
    private val signerKindProvider: () -> String = { DeviceIdentity().kind.wireName },
) {
    /** Returns the normalized active origin to assign to CoreContainer.origin, or null when nothing is active. */
    fun apply(ledger: HostLedger): String? {
        val active = ledger.active
        val token = active?.let { ledger.token(it.id) }
        if (active == null || token.isNullOrEmpty()) {
            credentials.clear()
            return null
        }
        if (active.standaloneSessionState() is dev.dsh.whale.core.StandaloneSessionState.Blocked) {
            credentials.clear()
            return runCatching { BridgeClient.normalizeOrigin(active.configuredOrigin()) }.getOrDefault(active.origin)
        }
        val normalizedOrigin = BridgeClient.normalizeOrigin(
            active.standaloneBindingOrNull()?.publicOrigin ?: active.origin,
        )
        val signer = signerKindProvider().ifBlank { DeviceIdentity().kind.wireName }
        credentials.save(
            DeviceCredential(
                deviceToken = token,
                deviceId = active.deviceId.ifEmpty { "unknown" },
                signerKind = signer,
                origin = normalizedOrigin,
                relayProvider = active.relayProvider,
                publicOrigin = active.publicOrigin,
                routeId = active.routeId,
                relayPin = active.relayPin,
            ),
        )
        return normalizedOrigin
    }
}

object HostMatch {
    fun dialable(text: String?): String? {
        val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { BridgeClient.normalizeOrigin(trimmed) }.getOrNull()
    }

    fun namesSameHost(one: String, other: String): Boolean {
        val a = dialable(one) ?: return false
        val b = dialable(other) ?: return false
        if (a == b) return true
        return RelayAnnouncement.namesSameHost(a, b) &&
            RelayAnnouncement.hostIdIn(a) != null &&
            RelayAnnouncement.hostIdIn(a) == RelayAnnouncement.hostIdIn(b)
    }

    fun hasValidDeviceId(deviceId: String?): Boolean = !deviceId.isNullOrBlank() && deviceId != "unknown"

    /**
     * §5.2 identity guard for standalone pairing before writing ledger/credentials:
     * - pair.finish deviceId must be present and not "unknown";
     * - if an existing row on the exact triple already has a valid deviceId, the new deviceId must equal it
     *   (never overwrite token/session/notifications merely because provider+origin+route matched);
     * - all known host identity pins (result, stored pins, live verified hello identity) must agree.
     */
    fun standaloneIdentityConflictForPairing(
        existing: PairedHost?,
        newDeviceId: String?,
        resultHostIdentity: String? = null,
        storedPinHostIdentities: List<String?> = emptyList(),
        liveHostIdentity: String? = null,
    ): dev.dsh.whale.core.StandaloneFailureInfo? {
        val conflict = dev.dsh.whale.core.StandaloneFailureInfo(
            dev.dsh.whale.core.StandaloneErrorCode.IDENTITY_CONFLICT,
        )
        if (!hasValidDeviceId(newDeviceId)) return conflict
        if (existing != null && hasValidDeviceId(existing.deviceId) && existing.deviceId != newDeviceId) return conflict
        val identities = (listOf(resultHostIdentity, liveHostIdentity) + storedPinHostIdentities)
            .filter { !it.isNullOrBlank() }
            .toSet()
        if (identities.size > 1) return conflict
        return null
    }

    /** Same vault slot or same route triple whose saved device identity disagrees with the incoming entry. */
    fun standaloneVaultIdentityConflict(host: PairedHost, entry: PairingEntry): Boolean {
        val entryGroup = entry.standaloneInspection()
        val hostHasStandaloneFields = host.relayProvider != null || host.publicOrigin != null ||
            host.routeId != null || host.relayPin != null
        if (entryGroup is dev.dsh.whale.core.StandaloneGroupInspection.Absent && !hostHasStandaloneFields) return false
        val entryValid = entryGroup as? dev.dsh.whale.core.StandaloneGroupInspection.Valid
        val hostBinding = host.standaloneBindingOrNull()
        val sameTriple = entryValid != null && hostBinding != null && hostBinding.matchesDestination(entryValid.binding)
        val sameVaultSlot = entry.hostId.isNotEmpty() && host.vaultHostId == entry.hostId
        if (!sameTriple && !sameVaultSlot) return false
        if (!hasValidDeviceId(entry.deviceId)) return true
        return hasValidDeviceId(host.deviceId) && host.deviceId != entry.deviceId
    }

    fun vaultIdentityConflicts(entries: List<PairingEntry>, local: List<PairedHost>): List<PairingEntry> =
        entries.filter { entry -> local.any { host -> standaloneVaultIdentityConflict(host, entry) } }

    fun sameStandaloneBinding(host: PairedHost, binding: dev.dsh.whale.core.StandaloneRelayBinding): Boolean {
        val local = host.standaloneBindingOrNull() ?: return false
        return local.matchesDestination(binding)
    }

    fun matchesVaultEntry(host: PairedHost, entry: PairingEntry): Boolean {
        val entryGroup = entry.standaloneInspection()
        val hostHasStandaloneFields = host.relayProvider != null || host.publicOrigin != null ||
            host.routeId != null || host.relayPin != null
        if (entryGroup !is dev.dsh.whale.core.StandaloneGroupInspection.Absent || hostHasStandaloneFields) {
            val entryValid = entryGroup as? dev.dsh.whale.core.StandaloneGroupInspection.Valid
            val hostBinding = host.standaloneBindingOrNull()
            return entryValid != null && hostBinding != null && hostBinding.matchesDestination(entryValid.binding) &&
                !standaloneVaultIdentityConflict(host, entry)
        }
        if (entry.hostId.isNotEmpty() && host.vaultHostId == entry.hostId) return true
        return host.origin == entry.origin
    }

    fun sameHost(
        host: PairedHost,
        address: String?,
        relay: String?,
        deviceId: String?,
        standalone: dev.dsh.whale.core.StandaloneRelayBinding? = null,
    ): Boolean {
        if (standalone != null) return sameStandaloneBinding(host, standalone)
        if (!deviceId.isNullOrEmpty() && deviceId != "unknown" && deviceId == host.deviceId) return true
        // Standalone hosts (including incomplete groups) never merge by bare origin/domain equality.
        if (host.relayProvider != null || host.publicOrigin != null || host.routeId != null || host.relayPin != null) {
            return false
        }
        val heldRelay = dialable(host.relayOrigin)
        val candidateRelay = dialable(relay)
        val stored = dialable(host.origin) ?: return false
        if (candidateRelay != null) {
            if (heldRelay != null) return namesSameHost(heldRelay, candidateRelay)
            // A host paired through a relay stores that relay in origin rather than relayOrigin.
            if (namesSameHost(stored, candidateRelay)) return true
        }
        val candidate = dialable(address) ?: return false
        return namesSameHost(stored, candidate)
    }
}

enum class BridgeAddressRole { RELAY, LAN }

data class RelayAnnouncement(val origin: String) {
    val secondary: String? get() = alternate(origin)

    companion object {
        val SUFFIXES = RelaySuffixes.suffixes

        fun hostIdIn(origin: String): String? {
            val trimmed = origin.trim()
            val uri = runCatching {
                URI(if ("://" in trimmed) trimmed else "wss://" + trimmed)
            }.getOrNull() ?: return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            val suffix = SUFFIXES.firstOrNull { host.endsWith(it) } ?: return null
            val id = host.dropLast(suffix.length)
            return if (isHostId(id)) id else null
        }

        fun isHostId(text: String): Boolean =
            text.length == 16 && text.all { it in 'a'..'z' || it in '0'..'9' }

        fun namesSameHost(one: String, other: String): Boolean {
            val left = hostIdIn(one)
            val right = hostIdIn(other)
            if (left == null || right == null) return true
            return left == right
        }

        fun alternate(origin: String): String? {
            val trimmed = origin.trim()
            val uri = runCatching { URI(if ("://" in trimmed) trimmed else "wss://" + trimmed) }.getOrNull() ?: return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            val index = SUFFIXES.indexOfFirst { host.endsWith(it) }
            if (index < 0) return null
            val id = hostIdIn(trimmed) ?: return null
            val scheme = uri.scheme?.lowercase() ?: "wss"
            val port = uri.port
            return buildString {
                append(scheme).append("://").append(id).append(SUFFIXES[(index + 1) % SUFFIXES.size])
                if (port != -1) append(':').append(port)
            }
        }

        fun permits(signedIn: Boolean, tier: AccountTier?): Boolean =
            signedIn && tier != null && tier >= AccountTier.PLUS

        fun fromHelloPayload(hello: JsonObject): RelayAnnouncement? {
            val raw = hello.obj("relay")?.string("origin")?.trim()
            return if (!raw.isNullOrEmpty()) RelayAnnouncement(raw) else null
        }
    }
}

class OriginFailover(
    relay: String,
    secondaryRelay: String? = null,
    lan: String? = null,
) {
    val relay: String = relay
    val secondaryRelay: String? = secondaryRelay?.takeIf { it != relay }
    val lan: String? = lan?.takeIf { it != relay && it != this.secondaryRelay }

    val hasLAN: Boolean get() = lan != null
    val relayCandidates: List<String> get() = listOf(relay) + listOfNotNull(secondaryRelay)

    fun originFor(role: BridgeAddressRole): String? = when (role) {
        BridgeAddressRole.RELAY -> relay
        BridgeAddressRole.LAN -> lan
    }

    fun following(announcement: RelayAnnouncement): OriginFailover {
        val baseId = RelayAnnouncement.hostIdIn(relay)
        val announcedId = RelayAnnouncement.hostIdIn(announcement.origin)
        if (baseId == null || announcedId == null || baseId != announcedId) return this
        return OriginFailover(announcement.origin, announcement.secondary, lan)
    }

    override fun equals(other: Any?): Boolean = other is OriginFailover &&
        relay == other.relay && secondaryRelay == other.secondaryRelay && lan == other.lan

    override fun hashCode(): Int = ((relay.hashCode() * 31) + (secondaryRelay?.hashCode() ?: 0)) * 31 + (lan?.hashCode() ?: 0)

    override fun toString(): String = "OriginFailover(relay=" + relay + ", secondary=" + secondaryRelay + ", lan=" + lan + ")"

    companion object {
        fun standard(stored: String, relay: String?, launched: String? = null): OriginFailover {
            if (launched != null) return OriginFailover(launched)
            if (relay == null) return OriginFailover(stored)
            if (stored == relay) return OriginFailover(relay)
            if (!RelayAnnouncement.namesSameHost(stored, relay)) return OriginFailover(stored)
            return OriginFailover(relay = relay, lan = stored)
        }
    }
}

enum class LinkFailureKind(val isAddressFault: Boolean) {
    DNS(true),
    UNREACHABLE(true),
    ROUTE_MISSING(true),
    UPGRADE_REJECTED(true),
    TLS(true),
    UNAUTHORIZED(false),
    REFUSED(false),
    UNKNOWN(false),
}

class FailoverWalk(val failover: OriginFailover) {
    enum class Step {
        SWITCHED, NEW_EPOCH, HELD
    }

    data class StepResult(val step: Step, val role: BridgeAddressRole, val origin: String?)

    var role: BridgeAddressRole = BridgeAddressRole.RELAY
        private set
    private var relayIndex: Int = 0

    val isAtEpochStart: Boolean get() = role == BridgeAddressRole.RELAY && relayIndex == 0

    val origin: String?
        get() = when (role) {
            BridgeAddressRole.RELAY -> {
                val candidates = failover.relayCandidates
                candidates[relayIndex.coerceIn(0, candidates.lastIndex)]
            }
            BridgeAddressRole.LAN -> failover.lan
        }

    fun fail(failure: LinkFailureKind): Boolean {
        if (!failure.isAddressFault || role != BridgeAddressRole.RELAY) return false
        if (relayIndex + 1 < failover.relayCandidates.size) {
            relayIndex += 1
            return true
        }
        if (failover.lan == null) return false
        role = BridgeAddressRole.LAN
        return true
    }

    fun beginEpoch() {
        role = BridgeAddressRole.RELAY
        relayIndex = 0
    }

    fun step(after: LinkFailureKind): StepResult {
        val cur = origin
        if (fail(after)) return StepResult(Step.SWITCHED, role, origin)
        if (!after.isAddressFault) return StepResult(Step.HELD, role, cur)
        beginEpoch()
        return StepResult(Step.NEW_EPOCH, role, origin)
    }
}

object OriginLedger {
    const val RELAY_KEY = "WhaleRelayOrigin"
    const val EFFECTIVE_KEY = "WhaleEffectiveOrigin"
    const val ANNOUNCEMENT_KEY = "WhaleRelayAnnouncement"

    fun relay(prefs: KeyValuePrefs): String? = prefs.getString(RELAY_KEY)
    fun setRelay(url: String?, prefs: KeyValuePrefs) {
        if (url != null) prefs.putString(RELAY_KEY, url) else prefs.remove(RELAY_KEY)
    }

    fun announcement(prefs: KeyValuePrefs): RelayAnnouncement? =
        prefs.getString(ANNOUNCEMENT_KEY)?.takeIf { it.isNotBlank() }?.let(::RelayAnnouncement)

    fun setAnnouncement(announcement: RelayAnnouncement?, prefs: KeyValuePrefs) {
        if (announcement != null) prefs.putString(ANNOUNCEMENT_KEY, announcement.origin)
        else prefs.remove(ANNOUNCEMENT_KEY)
    }

    fun effective(prefs: KeyValuePrefs): String? = prefs.getString(EFFECTIVE_KEY)
    fun noteLive(origin: String, prefs: KeyValuePrefs) = prefs.putString(EFFECTIVE_KEY, origin)
}

data class RelayRelaunchSwitch(
    val reason: Reason,
) {
    enum class Verdict { SWITCH_NOW, WAIT, NEVER }

    enum class Reason(val wire: String) {
        COLD_WINDOW("cold-window"),
        LAUNCHED_ORIGIN("launched-origin"),
        ALREADY_SWITCHED("already-switched"),
        TIER("tier"),
        NO_ANNOUNCEMENT("no-announcement"),
        ALREADY_ON_IT("already-on-it"),
        PROMPT_SENT("prompt-sent"),
        NOT_LIVE_YET("not-live-yet"),
        WINDOW_CLOSED("window-closed"),
    }

    val verdict: Verdict
        get() = when (reason) {
            Reason.NOT_LIVE_YET -> Verdict.WAIT
            Reason.COLD_WINDOW -> Verdict.SWITCH_NOW
            else -> Verdict.NEVER
        }

    companion object {
        const val COLD_WINDOW_MS = 8_000L

        fun evaluate(
            signedIn: Boolean,
            tier: AccountTier?,
            announcementOrigin: String?,
            dialledOrigin: String,
            launchedOrigin: String?,
            liveAtEpochMs: Long?,
            wrotePrompt: Boolean,
            alreadySwitched: Boolean,
            nowEpochMs: Long,
        ): RelayRelaunchSwitch {
            val reason = when {
                launchedOrigin != null -> Reason.LAUNCHED_ORIGIN
                alreadySwitched -> Reason.ALREADY_SWITCHED
                !RelayAnnouncement.permits(signedIn, tier) -> Reason.TIER
                announcementOrigin == null -> Reason.NO_ANNOUNCEMENT
                announcementOrigin == dialledOrigin -> Reason.ALREADY_ON_IT
                wrotePrompt -> Reason.PROMPT_SENT
                liveAtEpochMs != null -> {
                    val age = nowEpochMs - liveAtEpochMs
                    if (age in 0..COLD_WINDOW_MS) Reason.COLD_WINDOW else Reason.WINDOW_CLOSED
                }
                else -> Reason.NOT_LIVE_YET
            }
            return RelayRelaunchSwitch(reason)
        }
    }
}
