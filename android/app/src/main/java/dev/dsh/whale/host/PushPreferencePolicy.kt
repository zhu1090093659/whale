package dev.dsh.whale.host

import dev.dsh.whale.account.KeyValuePrefs
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

enum class PushPreferenceTier(val wire: String) {
    ALL("all"), DECISIONS("decisions");
    companion object { fun fromWire(raw: String?): PushPreferenceTier? = entries.firstOrNull { it.wire == raw } }
}

data class PushQuietHours(
    val enabled: Boolean = false,
    val startMinute: Int = 22 * 60,
    val endMinute: Int = 7 * 60,
) {
    val isValid: Boolean get() = startMinute in 0..1439 && endMinute in 0..1439
}

data class HostPushPreferences(
    val tier: PushPreferenceTier = PushPreferenceTier.ALL,
    val mutedSessionIds: Set<String> = emptySet(),
    val quietHours: PushQuietHours = PushQuietHours(),
)

/** Device-level push preferences and wire codec matching bridge push.prefs.v1 (push-prefs.ts). */
object PushPreferencesWire {
    const val METHOD = "push.prefs"
    const val CAPABILITY = "push.prefs.v1"
    const val MAX_MUTED_SESSIONS = 512
    const val MAX_SESSION_ID_CHARS = 200

    fun cleanMutedSessions(ids: Set<String>): List<String> = ids.mapNotNull { raw ->
        val value = raw.trim()
        if (value.isEmpty() || value.length > MAX_SESSION_ID_CHARS || value.any { it.isISOControl() }) null else value
    }.distinct().sorted().take(MAX_MUTED_SESSIONS)

    fun cleanTimeZone(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 && it.none { ch -> ch.isISOControl() } } ?: return null
        return if (value == "UTC" || value == "GMT" || ZoneId.getAvailableZoneIds().contains(value)) value else null
    }

    fun payload(preferences: HostPushPreferences, timeZone: String? = ZoneId.systemDefault().id): JsonObject = buildJsonObject {
        put("tier", preferences.tier.wire)
        put("mutedSessions", JsonArray(cleanMutedSessions(preferences.mutedSessionIds).map { JsonPrimitive(it) }))
        put("quietHours", buildJsonObject {
            put("enabled", preferences.quietHours.enabled)
            put("startMinute", preferences.quietHours.startMinute.coerceIn(0, 1439))
            put("endMinute", preferences.quietHours.endMinute.coerceIn(0, 1439))
        })
        cleanTimeZone(timeZone)?.let { put("timeZone", it) }
    }

    fun parsePreferences(body: JsonObject): HostPushPreferences? {
        val source = (body["preferences"] as? JsonObject) ?: body
        val tier = PushPreferenceTier.fromWire((source["tier"] as? JsonPrimitive)?.contentOrNull) ?: return null
        val muted = (source["mutedSessions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.let { cleanMutedSessions(it.toSet()).toSet() } ?: emptySet()
        val quiet = source["quietHours"] as? JsonObject
        val enabled = (quiet?.get("enabled") as? JsonPrimitive)?.booleanOrNull
            ?: (quiet?.get("isEnabled") as? JsonPrimitive)?.booleanOrNull ?: false
        val start = (quiet?.get("startMinute") as? JsonPrimitive)?.intOrNull ?: 22 * 60
        val end = (quiet?.get("endMinute") as? JsonPrimitive)?.intOrNull ?: 7 * 60
        val hours = PushQuietHours(enabled, start.coerceIn(0, 1439), end.coerceIn(0, 1439))
        return HostPushPreferences(tier, muted, hours)
    }

    fun signature(preferences: HostPushPreferences, timeZone: String? = ZoneId.systemDefault().id): String =
        payload(preferences, timeZone).toString()

    /** Local mirror of bridge policy: muted sessions silence all; quiet hours/tier gate only non-decision events. */
    fun shouldDeliverLocally(
        preferences: HostPushPreferences,
        event: String,
        sessionId: String,
        atMillis: Long = System.currentTimeMillis(),
        timeZone: String? = null,
    ): Boolean {
        if (sessionId in preferences.mutedSessionIds) return false
        if (event == "question" || event == "approval") return true
        if (quietHoursActive(preferences.quietHours, atMillis, timeZone)) return false
        return preferences.tier != PushPreferenceTier.DECISIONS
    }

    fun quietHoursActive(quiet: PushQuietHours, atMillis: Long, timeZone: String? = null): Boolean {
        if (!quiet.enabled || quiet.startMinute == quiet.endMinute) return false
        val zone = runCatching { ZoneId.of(timeZone ?: ZoneId.systemDefault().id) }.getOrDefault(ZoneId.systemDefault())
        val minute = Instant.ofEpochMilli(atMillis).atZone(zone).hour * 60 + Instant.ofEpochMilli(atMillis).atZone(zone).minute
        return if (quiet.startMinute < quiet.endMinute) minute in quiet.startMinute until quiet.endMinute
        else minute >= quiet.startMinute || minute < quiet.endMinute
    }
}

class PushPreferencesStore(private val prefs: KeyValuePrefs) {
    fun load(): HostPushPreferences {
        val raw = prefs.getString(KEY) ?: return HostPushPreferences()
        val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return HostPushPreferences()
        return PushPreferencesWire.parsePreferences(obj) ?: HostPushPreferences()
    }

    fun save(value: HostPushPreferences) {
        prefs.putString(KEY, PushPreferencesWire.payload(value).toString())
    }

    companion object { const val KEY = "whale.push.prefs.v1" }
}
