package dev.dsh.whale.session.model

import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.int
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class JobScope(val wire: String) {
    SESSION("session"), UNOWNED("unowned");

    companion object {
        fun fromRaw(raw: String?): JobScope? = entries.firstOrNull { it.wire == raw }
    }
}

sealed interface JobStatus {
    val word: String
    val isActive: Boolean

    data object Running : JobStatus {
        override val word: String get() = "running"
        override val isActive: Boolean get() = true
    }
    data object Stopping : JobStatus {
        override val word: String get() = "stopping"
        override val isActive: Boolean get() = true
    }
    data object Completed : JobStatus {
        override val word: String get() = "completed"
        override val isActive: Boolean get() = false
    }
    data object Killed : JobStatus {
        override val word: String get() = "killed"
        override val isActive: Boolean get() = false
    }
    data object Failed : JobStatus {
        override val word: String get() = "failed"
        override val isActive: Boolean get() = false
    }
    data class Other(val raw: String) : JobStatus {
        override val word: String get() = raw.ifEmpty { "unknown" }
        override val isActive: Boolean get() = false
    }

    companion object {
        fun fromRaw(raw: String): JobStatus = when (raw) {
            "running" -> Running
            "stopping" -> Stopping
            "completed" -> Completed
            "killed" -> Killed
            "failed" -> Failed
            else -> Other(raw)
        }
    }
}

data class JobView(
    val id: String,
    val kind: String,
    val label: String,
    val status: JobStatus,
    val ownerSessionID: String? = null,
    val startedAt: Double? = null,
    val finishedAt: Double? = null,
) {
    val title: String
        get() {
            val named = label.trim()
            if (named.isNotEmpty()) return named
            val tail = id.takeLast(8)
            return if (kind.isEmpty()) tail else "$kind $tail"
        }

    val isActive: Boolean get() = status.isActive

    fun elapsedMillis(nowMillis: Long): Long? {
        val started = startedAt ?: return null
        if (started <= 0) return null
        val end = if (finishedAt != null && finishedAt > 0) finishedAt else nowMillis.toDouble()
        return maxOf(0L, (end - started).toLong())
    }

    companion object {
        fun parse(json: JsonObject): JobView? {
            val id = json.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val kind = json.string("kind") ?: ""
            return JobView(
                id = id,
                kind = kind,
                label = json.string("label") ?: "",
                status = JobStatus.fromRaw(json.string("status") ?: ""),
                ownerSessionID = json.string("ownerSessionId")?.takeIf { it.isNotEmpty() },
                startedAt = json["startedAt"].doubleOrNull,
                finishedAt = json["finishedAt"].doubleOrNull,
            )
        }
    }
}

object JobsRequest {
    fun payload(scope: JobScope, sessionId: String?): JsonObject =
        if (scope == JobScope.SESSION && !sessionId.isNullOrEmpty()) {
            buildJsonObject { put("sessionId", sessionId) }
        } else buildJsonObject {}
}

data class JobsBox(
    val sessionID: String?,
    val scope: JobScope,
    val jobs: List<JobView>,
) {
    val key: String get() = key(scope, sessionID)

    companion object {
        fun key(scope: JobScope, sessionID: String?): String =
            if (scope != JobScope.SESSION) JobScope.UNOWNED.wire else "${JobScope.SESSION.wire}:${sessionID ?: ""}"

        fun parse(json: JsonObject): JobsBox? {
            val scope = JobScope.fromRaw(json.string("scope")) ?: return null
            val sessionID = json.string("sessionId")?.takeIf { it.isNotEmpty() }
            val jobs = (json["jobs"] as? JsonArray)?.mapNotNull { j -> (j as? JsonObject)?.let(JobView::parse) }.orEmpty()
            return JobsBox(sessionID, scope, jobs)
        }
    }
}

sealed interface JobsAvailability {
    val isUnavailable: Boolean get() = this is Unavailable

    data object Unknown : JobsAvailability
    data object Available : JobsAvailability
    data class Unavailable(val code: String) : JobsAvailability
}

data class JobsState(
    val availability: JobsAvailability = JobsAvailability.Unknown,
    val scope: JobScope = JobScope.SESSION,
    val sessionId: String? = null,
    val jobs: List<JobView> = emptyList(),
    val loading: Boolean = false,
    val errorMessage: String? = null,
    val requested: Set<String> = emptySet(),
    val wanted: String? = null,
) {
    val activeCount: Int get() = jobs.count { it.isActive }
}

data class JobsTransition(val state: JobsState, val accepted: Boolean, val note: String? = null)

object JobsReducer {
    fun beginLoad(state: JobsState, scope: JobScope, sessionId: String?): JobsState {
        val targetSession = if (scope == JobScope.SESSION) sessionId else null
        val key = JobsBox.key(scope, targetSession)
        return state.copy(
            scope = scope, sessionId = targetSession, wanted = key,
            jobs = if (key == state.wanted) state.jobs else emptyList(),
            errorMessage = null,
            requested = state.requested + key, loading = true,
        )
    }

    fun applyAnswer(state: JobsState, key: String, box: JobsBox): JobsTransition {
        if (state.wanted != key) {
            return JobsTransition(state, accepted = false, note = "jobs.list $key answered after the sheet moved on; dropped")
        }
        val base = state.copy(loading = false, availability = JobsAvailability.Available, errorMessage = null)
        if (box.scope != state.scope) {
            return JobsTransition(base, accepted = false, note = "jobs.list $key answered with scope ${box.scope.wire}; dropped")
        }
        if (box.sessionID != null && state.scope == JobScope.SESSION && box.sessionID != state.sessionId) {
            return JobsTransition(base, accepted = false, note = "jobs.list $key answered for session ${box.sessionID}; dropped")
        }
        return JobsTransition(base.copy(jobs = box.jobs), accepted = true)
    }

    fun applyEvent(state: JobsState, box: JobsBox): JobsTransition {
        val key = box.key
        if (key !in state.requested) {
            return JobsTransition(state, accepted = false, note = "jobs.changed $key ignored: no such scope was requested")
        }
        val base = state.copy(availability = JobsAvailability.Available, errorMessage = null)
        if (key != state.wanted) {
            return JobsTransition(base, accepted = false, note = "jobs.changed $key noted; sheet shows another scope")
        }
        return JobsTransition(base.copy(jobs = box.jobs), accepted = true)
    }

    fun applyFailure(state: JobsState, key: String, code: String?, detail: String): JobsTransition {
        if (state.wanted != key) return JobsTransition(state, accepted = false)
        if (code == "unknown-method" || code == "jobs-unavailable") {
            return JobsTransition(
                state.copy(
                    loading = false, availability = JobsAvailability.Unavailable(code),
                    jobs = emptyList(), requested = state.requested - key, errorMessage = null,
                ),
                accepted = false,
                note = "jobs.list $key: $code; the host exposes no jobs",
            )
        }
        val reason = if (code != null) "jobs.list: $code — $detail" else "jobs.list: $detail"
        return JobsTransition(state.copy(loading = false, errorMessage = reason), accepted = false)
    }

    fun forget(state: JobsState): JobsState = JobsState(availability = state.availability)
}

data class UsageComposition(
    val system: Int,
    val tools: Int,
    val messages: Int,
    val estimated: Boolean = true,
) {
    val total: Int get() = system + tools + messages

    companion object {
        fun parse(p: JsonObject): UsageComposition? {
            val s = p.int("system") ?: return null
            val t = p.int("tools") ?: return null
            val m = p.int("messages") ?: return null
            if (s < 0 || t < 0 || m < 0 || p.bool("estimated") != true) return null
            return UsageComposition(s, t, m, true)
        }
    }
}

data class UsageContext(
    val contextWindow: Int? = null,
    val modelContextWindow: Int? = null,
    val composition: UsageComposition? = null,
) {
    val isEmpty: Boolean get() = contextWindow == null && modelContextWindow == null && composition == null

    companion object {
        fun parse(p: JsonObject): UsageContext = UsageContext(
            contextWindow = p.int("contextWindow")?.takeIf { it > 0 },
            modelContextWindow = p.int("modelContextWindow")?.takeIf { it > 0 },
            composition = p.obj("composition")?.let { UsageComposition.parse(it) },
        )
    }
}

object UsageBalanceRefusalCode {
    const val NO_CREDENTIAL = "no-credential"
    const val NOT_DEEPSEEK_ROUTE = "not-deepseek-route"
    const val PROBE_FAILED = "probe-failed"
}

/** Official DeepSeek routes are the only routes whose balance may be requested. */
object OfficialBalanceRoutes {
    private val providers = setOf("deepseek", "deepseek-official", "deepseek-account")

    fun supports(provider: String): Boolean = provider in providers
}

data class UsageBalanceRefusal(val provider: String, val code: String, val reason: String? = null) {
    val isKnownCode: Boolean
        get() = code == UsageBalanceRefusalCode.NO_CREDENTIAL ||
            code == UsageBalanceRefusalCode.NOT_DEEPSEEK_ROUTE ||
            code == UsageBalanceRefusalCode.PROBE_FAILED
}

data class UsageBalanceAmounts(
    val provider: String,
    val currency: String,
    val total: Double,
    val toppedUp: Double,
    val granted: Double,
) {
    companion object {
        fun parse(p: JsonObject): UsageBalanceAmounts? {
            val provider = p.string("provider")?.takeIf { it.isNotEmpty() } ?: return null
            val currency = p.string("currency")?.takeIf { it.isNotEmpty() } ?: return null
            val total = p["total"].doubleOrNull ?: return null
            val toppedUp = p["toppedUp"].doubleOrNull ?: return null
            val granted = p["granted"].doubleOrNull ?: return null
            return UsageBalanceAmounts(provider, currency, total, toppedUp, granted)
        }
    }
}

sealed interface UsageBalance {
    data class Amounts(val value: UsageBalanceAmounts) : UsageBalance
    data class Unsupported(val refusal: UsageBalanceRefusal) : UsageBalance

    companion object {
        fun parse(p: JsonObject): UsageBalance? {
            val code = p.string("unsupported")
            if (code != null) {
                return Unsupported(UsageBalanceRefusal(p.string("provider") ?: "", code, p.string("reason")))
            }
            return UsageBalanceAmounts.parse(p)?.let { Amounts(it) }
        }
    }
}

object UsageStatsRefusalCode {
    const val NO_PLUGIN = "no-usage-plugin"
    const val PROBE_FAILED = "probe-failed"
}

data class UsageStatsRefusal(val code: String, val reason: String? = null) {
    val isKnownCode: Boolean get() = code == UsageStatsRefusalCode.NO_PLUGIN || code == UsageStatsRefusalCode.PROBE_FAILED
}

data class UsageStats(
    val updatedAt: Int? = null,
    val today: Buckets,
    val month: Buckets,
    val days: List<Day>,
    val observedSpend: ObservedSpend? = null,
) {
    data class Buckets(
        val input: Int,
        val output: Int,
        val cacheRead: Int,
        val cacheWrite: Int,
        val reasoning: Int,
    ) {
        val total: Int get() = input + output + cacheRead + cacheWrite + reasoning

        companion object {
            fun parse(p: JsonObject): Buckets? {
                val i = p.int("input") ?: return null
                val o = p.int("output") ?: return null
                val cr = p.int("cacheRead") ?: return null
                val cw = p.int("cacheWrite") ?: return null
                val r = p.int("reasoning") ?: return null
                if (i < 0 || o < 0 || cr < 0 || cw < 0 || r < 0) return null
                return Buckets(i, o, cr, cw, r)
            }
        }
    }

    data class Day(val day: String, val buckets: Buckets) {
        companion object {
            fun parse(p: JsonObject): Day? {
                val day = p.string("day")?.takeIf { it.isNotEmpty() } ?: return null
                val buckets = Buckets.parse(p) ?: return null
                return Day(day, buckets)
            }
        }
    }

    data class ObservedSpend(val cny: Double, val sinceEpochMs: Double) {
        companion object {
            fun parse(p: JsonObject): ObservedSpend? {
                val cny = p["cny"].doubleOrNull ?: return null
                if (cny < 0) return null
                val since = p["since"].doubleOrNull ?: return null
                val ms = if (since > 1e12) since else since * 1000.0
                return ObservedSpend(cny, ms)
            }
        }
    }

    companion object {
        fun parse(p: JsonObject): UsageStats? {
            val today = p.obj("today")?.let { Buckets.parse(it) } ?: return null
            val month = p.obj("month")?.let { Buckets.parse(it) } ?: return null
            val rows = p.array("days") ?: return null
            val days = rows.mapNotNull { row -> (row as? JsonObject)?.let { Day.parse(it) } }
            if (days.size != rows.size) return null
            return UsageStats(p.int("updatedAt"), today, month, days, p.obj("observedSpend")?.let { ObservedSpend.parse(it) })
        }
    }
}

sealed interface UsageStatsAnswer {
    data class Stats(val value: UsageStats) : UsageStatsAnswer
    data class Unsupported(val refusal: UsageStatsRefusal) : UsageStatsAnswer

    companion object {
        fun parse(p: JsonObject): UsageStatsAnswer? {
            val code = p.string("unsupported")
            if (code != null) return Unsupported(UsageStatsRefusal(code, p.string("reason")))
            return UsageStats.parse(p)?.let { Stats(it) }
        }
    }
}

data class UsageCard(
    val context: Context?,
    val conversation: Conversation?,
    val balance: Balance?,
    val trend: Trend?,
) {
    data class Context(
        val usedTokens: Int,
        val window: Int? = null,
        val modelWindow: Int? = null,
        val composition: UsageComposition? = null,
    ) {
        val headline: String get() = SessionStrings.usageHeadline(usedTokens.toLong())
        val denominator: Int? get() = window ?: modelWindow
        val windowIsDeclared: Boolean get() = window == null && modelWindow != null
        val fraction: Double?
            get() {
                val d = denominator ?: return null
                if (d <= 0) return null
                return (usedTokens.toDouble() / d.toDouble()).coerceIn(0.0, 1.0)
            }
        val percentText: String?
            get() {
                val f = fraction ?: return null
                val d = denominator ?: return null
                return SessionStrings.usagePercent(Math.round(f * 100.0).toInt(), d.toLong(), windowIsDeclared)
            }
        val compositionText: String?
            get() = composition?.let { SessionStrings.usageComposition(it.system.toLong(), it.tools.toLong(), it.messages.toLong(), it.estimated) }
    }

    data class Conversation(
        val input: Int? = null,
        val output: Int? = null,
        val cacheHit: Double? = null,
        val turns: Int = 0,
    ) {
        val isEmpty: Boolean get() = input == null && output == null && cacheHit == null
        val inputText: String? get() = input?.toLong()?.let(SessionStrings::tokens)
        val outputText: String? get() = output?.toLong()?.let(SessionStrings::tokens)
        val cacheHitText: String? get() = cacheHit?.let { "${Math.round(it * 100.0).toInt()}%" }
        val footnote: String? get() = SessionStrings.usageFootnote(turns, input != null)
    }

    data class Balance(
        val currency: String,
        val total: Double,
        val toppedUp: Double,
        val granted: Double,
        val threshold: Double,
    ) {
        val isLow: Boolean get() = total < threshold
        val totalText: String get() = amount(total, currency)
        val toppedUpText: String get() = amount(toppedUp, currency)
        val grantedText: String get() = amount(granted, currency)
    }

    data class Trend(
        val today: UsageStats.Buckets,
        val month: UsageStats.Buckets,
        val days: List<UsageStats.Day>,
        val observedSpend: UsageStats.ObservedSpend? = null,
    ) {
        val todayText: String get() = line(today)
        val monthText: String get() = line(month)
        val caption: String? get() = SessionStrings.usageLastDays(days.size)
        val spendText: String?
            get() = observedSpend?.let {
                SessionStrings.usageObservedSpend(amount(it.cny, "CNY"), dayStamp(it.sinceEpochMs))
            }

        companion object {
            fun line(b: UsageStats.Buckets): String = SessionStrings.usageTrendLine(
                b.input.toLong(), b.output.toLong(), b.cacheRead.toLong(), b.cacheWrite.toLong(), b.reasoning.toLong(),
            )
        }
    }

    val isEmpty: Boolean get() = context == null && conversation == null && balance == null && trend == null

    companion object {
        fun amount(value: Double, currency: String): String {
            val symbol = when (currency) {
                "CNY" -> "¥"
                "USD" -> "$"
                else -> "$currency "
            }
            return symbol + String.format(Locale.US, "%.2f", value)
        }

        fun dayStamp(epochMs: Double): String =
            Instant.ofEpochMilli(epochMs.toLong()).atZone(ZoneId.systemDefault()).toLocalDate().toString()

        fun build(
            totals: UsageTotals,
            context: UsageContext?,
            balance: UsageBalance?,
            threshold: Double,
            stats: UsageStats? = null,
        ): UsageCard {
            val ctx = totals.contextTokens?.let {
                Context(it, context?.contextWindow, context?.modelContextWindow, context?.composition)
            }
            val conv = Conversation(totals.promptTokens, totals.outputTokens, totals.cacheShare, totals.turnCount)
            val bal = (balance as? UsageBalance.Amounts)?.value?.let {
                Balance(it.currency, it.total, it.toppedUp, it.granted, threshold)
            }
            val trend = stats?.let { Trend(it.today, it.month, it.days, it.observedSpend) }
            return UsageCard(ctx, if (conv.isEmpty) null else conv, bal, trend)
        }
    }
}

object UsageReminderThreshold {
    const val FALLBACK: Double = 5.0
    val CHOICES = listOf(1.0, 5.0, 10.0, 50.0)
    const val KEY = "WhaleUsageLowBalanceThreshold"

    fun load(stored: Double?): Double = if (stored != null && stored >= 0) stored else FALLBACK
    fun save(value: Double): Double = maxOf(0.0, value)
    fun label(value: Double): String = "¥${Math.round(value)}"
}
