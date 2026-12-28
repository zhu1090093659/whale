package dev.dsh.whale.host

import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.DeepLinkParser
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin host-aware deep links and push routing fields.
 * Canonical session links keep DeepLink.sessionUrl(sessionId, aid) and only append optional host routing query keys.
 */
object HostDeepLinks {
    private const val MAX_ID_CHARS = 200

    fun validIdentifier(raw: String?, allowsSlash: Boolean = false): Boolean {
        val value = raw?.trim() ?: return false
        if (value.isEmpty() || value != raw || value.length > MAX_ID_CHARS) return false
        return value.none { ch -> ch.isISOControl() || ch.isWhitespace() || (!allowsSlash && ch == '/') }
    }

    fun sessionUrl(
        sessionId: String,
        hostId: String? = null,
        approvalId: String? = null,
        questionKey: String? = null,
        hostTag: String? = null,
    ): String? {
        if (!validIdentifier(sessionId)) return null
        val cleanAid = approvalId?.trim()?.takeIf { validIdentifier(it) }
        val base = DeepLink.sessionUrl(sessionId, cleanAid)
        val extras = linkedMapOf<String, String>()
        hostId?.trim()?.takeIf { validIdentifier(it) }?.let { extras["hostId"] = it }
        hostTag?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 && it.none { ch -> ch.isISOControl() } }?.let { extras["hostTag"] = it }
        questionKey?.trim()?.takeIf { validIdentifier(it, allowsSlash = true) }?.let { extras["key"] = it }
        if (extras.isEmpty()) return base
        val separator = if (base.contains("?")) "&" else "?"
        return base + separator + extras.entries.joinToString("&") { (k, v) -> percentEncode(k) + "=" + percentEncode(v) }
    }

    fun sessionUrlOrDefault(sessionId: String, approvalId: String? = null, hostId: String? = null, hostTag: String? = null): String =
        sessionUrl(sessionId, hostId, approvalId, hostTag = hostTag) ?: DeepLink.sessionUrl(sessionId, approvalId)

    fun queryValue(url: String, name: String): String? {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return null
        val end = url.indexOf('#', queryStart).let { if (it < 0) url.length else it }
        val rawQuery = url.substring(queryStart + 1, end)
        val matches = rawQuery.split('&').mapNotNull { part ->
            if (part.isEmpty()) return@mapNotNull null
            val eq = part.indexOf('=')
            val k = runCatching { percentDecode(if (eq >= 0) part.substring(0, eq) else part) }.getOrNull() ?: return@mapNotNull null
            if (!k.equals(name, ignoreCase = true)) return@mapNotNull null
            val rawV = if (eq >= 0) part.substring(eq + 1) else ""
            runCatching { percentDecode(rawV) }.getOrNull()
        }
        if (matches.size != 1) return null
        return matches.first().trim().takeIf { it.isNotEmpty() }
    }

    fun hasQueryParameter(url: String, name: String): Boolean {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return false
        val end = url.indexOf('#', queryStart).let { if (it < 0) url.length else it }
        return url.substring(queryStart + 1, end).split('&').any { part ->
            if (part.isEmpty()) return@any false
            val eq = part.indexOf('=')
            val key = runCatching { percentDecode(if (eq >= 0) part.substring(0, eq) else part) }.getOrNull()
            key.equals(name, ignoreCase = true)
        }
    }

    fun hostIdFrom(url: String): String? = queryValue(url, "hostId")
    fun hostTagFrom(url: String): String? = queryValue(url, "hostTag")

    fun approvalIdFrom(url: String): String? {
        val aid = queryValue(url, "aid")
        val approvalId = queryValue(url, "approvalId")
        if (aid != null && approvalId != null && aid != approvalId) return null
        return aid ?: approvalId
    }

    /** Removes host routing parameters while keeping aid so the main SessionStore can focus the exact approval. */
    fun stripHostRouting(url: String): String {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return url
        val fragmentStart = url.indexOf('#', queryStart)
        val end = if (fragmentStart < 0) url.length else fragmentStart
        val kept = url.substring(queryStart + 1, end).split('&').filter { part ->
            if (part.isEmpty()) return@filter false
            val eq = part.indexOf('=')
            val key = runCatching { percentDecode(if (eq >= 0) part.substring(0, eq) else part).lowercase() }.getOrDefault("")
            key != "hostid" && key != "hosttag"
        }
        val suffix = if (fragmentStart >= 0) url.substring(fragmentStart) else ""
        return url.substring(0, queryStart) + (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + suffix
    }

    data class PushSessionTarget(
        val sessionId: String,
        val approvalId: String?,
        val hostId: String?,
        val hostTag: String?,
        val event: String?,
        val questionKey: String?,
        val approvalConflict: Boolean,
    ) {
        val isApprovalEvent: Boolean get() = !approvalConflict && (event.equals("approval", ignoreCase = true) || event.equals("approval_request", ignoreCase = true) || approvalId != null)
        val isQuestionEvent: Boolean get() = event.equals("question", ignoreCase = true) || questionKey != null
        fun deepLinkUrl(): String? = sessionUrl(sessionId, hostId = hostId, approvalId = approvalId, questionKey = questionKey, hostTag = hostTag)
    }

    /** Extracts push target fields from bridge FCM/APNs data-only maps without ever reading prompt bodies. */
    fun pushTarget(data: Map<String, String>): PushSessionTarget? {
        val url = data["url"]?.trim()?.takeIf { it.isNotEmpty() }
        val fromUrlSession = url?.let { u ->
            val parsed = DeepLinkParser.parseOrNull(u) as? DeepLink.Session
            parsed?.id
        }
        val questionKey = clean(data["questionKey"]) ?: clean(data["key"])
        val sessionId = clean(data["s"]) ?: clean(data["sessionId"]) ?: fromUrlSession
            ?: questionKey?.substringBefore('/')?.takeIf { it.isNotEmpty() }
            ?: return null
        if (!validIdentifier(sessionId)) return null
        val primaryAid = clean(data["aid"])
        val secondaryAid = clean(data["approvalId"])
        val conflict = primaryAid != null && secondaryAid != null && primaryAid != secondaryAid
        val urlAid = url?.let { approvalIdFrom(it) }
        val aid = if (conflict) null else (primaryAid ?: secondaryAid ?: urlAid)?.takeIf { validIdentifier(it) }
        return PushSessionTarget(
            sessionId = sessionId,
            approvalId = aid,
            hostId = clean(data["hostId"]) ?: clean(data["hostID"]),
            hostTag = clean(data["hostTag"]),
            event = clean(data["st"]) ?: clean(data["type"]),
            questionKey = questionKey,
            approvalConflict = conflict,
        )
    }

    fun percentEncode(raw: String): String {
        val out = StringBuilder()
        for (b in raw.toByteArray(StandardCharsets.UTF_8)) {
            val ch = (b.toInt() and 0xff).toChar()
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in "-_.~") out.append(ch)
            else out.append('%').append((b.toInt() and 0xff).toString(16).uppercase().padStart(2, '0'))
        }
        return out.toString()
    }

    fun percentDecode(raw: String): String {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%') {
                if (i + 2 >= raw.length) throw IllegalArgumentException("bad escape")
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi < 0 || lo < 0) throw IllegalArgumentException("bad escape")
                bytes.write((hi shl 4) or lo)
                i += 3
            } else {
                bytes.write(c.toString().toByteArray(StandardCharsets.UTF_8))
                i += 1
            }
        }
        return String(bytes.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun clean(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_ID_CHARS && it.none { ch -> ch.isISOControl() } }
}
