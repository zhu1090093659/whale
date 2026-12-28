package dev.dsh.whale.session.cache

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.doubleOrNull
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.TranscriptItem
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class CachedTranscript(
    val sessionID: String,
    val lastSeq: Long,
    val marker: String? = null,
    val hostUpdatedAt: Double,
    val savedAt: Double,
    val items: List<TranscriptItem>,
)

data class CachedPendingQuestion(
    val key: String,
    val payload: JsonObject,
    val sortAt: Double = 0.0,
)

data class CachedPendingApproval(
    val id: String,
    val sessionID: String,
    val summary: String,
    val toolName: String,
    val arrivedAt: Double,
    val callId: String? = null,
    val reason: String? = null,
    val createdAt: Long? = null,
) {
    fun toPrompt(): ApprovalPrompt = ApprovalPrompt(id, sessionID, summary, toolName, ApprovalPrompt.OPEN_STATE, callId, reason, createdAt)

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("sessionId", sessionID)
        put("summary", summary)
        put("toolName", toolName)
        put("arrivedAt", arrivedAt)
        callId?.let { put("callId", it) }
        reason?.let { put("reason", it) }
        createdAt?.let { put("createdAt", it) }
    }

    companion object {
        fun fromJson(obj: JsonObject): CachedPendingApproval? {
            val id = obj.string("id") ?: return null
            val session = obj.string("sessionId") ?: return null
            val arrived = obj["arrivedAt"].doubleOrNull ?: return null
            return CachedPendingApproval(
                id, session, obj.string("summary") ?: "", obj.string("toolName") ?: "", arrived,
                obj.string("callId")?.takeIf { it.isNotEmpty() },
                obj.string("reason")?.takeIf { it.isNotEmpty() },
                obj["createdAt"].doubleOrNull?.toLong(),
            )
        }
    }
}

data class CachedDraft(val text: String, val updatedAt: Double)

internal fun draftCacheKey(hostKey: String, sessionId: String): String = "${hostKey.length}:$hostKey$sessionId"

data class CachedUISurface(
    val key: String,
    val payload: JsonObject,
    val sortAt: Double = 0.0,
)

data class CachedRoster(
    val payload: JsonObject, // {"sessions":[...]} wire body
    val token: String,
    val savedAt: Double,
    val bytes: Int,
)

interface SessionCacheStore {
    suspend fun loadTranscript(sessionId: String): CachedTranscript?
    suspend fun saveTranscript(cached: CachedTranscript)
    suspend fun removeTranscript(sessionId: String)
    suspend fun pruneTranscripts(maxSessions: Int, maxBytes: Long)

    suspend fun loadPendingQuestions(): List<CachedPendingQuestion>
    suspend fun savePendingQuestion(card: CachedPendingQuestion)
    suspend fun removePendingQuestion(key: String)

    suspend fun loadPendingApprovals(): List<CachedPendingApproval>
    suspend fun savePendingApproval(card: CachedPendingApproval)
    suspend fun removePendingApproval(id: String)

    suspend fun loadPendingOutbox(): List<OutboxEntry>
    suspend fun savePendingOutbox(entry: OutboxEntry)
    suspend fun removePendingOutbox(id: String)

    suspend fun loadUISurfaces(): List<CachedUISurface>
    suspend fun saveUISurface(card: CachedUISurface)
    suspend fun removeUISurface(key: String)

    suspend fun removeAllPendingCards()
    suspend fun clearPendingOutbox()

    suspend fun loadRosterCache(): CachedRoster?
    suspend fun saveRosterCache(cached: CachedRoster)
    suspend fun clearRosterCache()

    suspend fun loadDraft(hostKey: String, sessionId: String): CachedDraft? = null
    suspend fun saveDraft(hostKey: String, sessionId: String, draft: CachedDraft) {}
    suspend fun removeDraft(hostKey: String, sessionId: String) {}
}

class InMemorySessionCache(
    private val maxSessions: Int = 24,
    private val maxBytes: Long = 256L * 1024 * 1024,
) : SessionCacheStore {
    private val lock = Any()
    private val transcripts = LinkedHashMap<String, CachedTranscript>()
    private val questions = LinkedHashMap<String, CachedPendingQuestion>()
    private val approvals = LinkedHashMap<String, CachedPendingApproval>()
    private val outbox = LinkedHashMap<String, OutboxEntry>()
    private val uiSurfaces = LinkedHashMap<String, CachedUISurface>()
    private val drafts = LinkedHashMap<String, CachedDraft>()
    private var roster: CachedRoster? = null

    override suspend fun loadTranscript(sessionId: String): CachedTranscript? = synchronized(lock) { transcripts[sessionId] }
    override suspend fun saveTranscript(cached: CachedTranscript) {
        synchronized(lock) { transcripts[cached.sessionID] = cached }
        pruneTranscripts(maxSessions, maxBytes)
    }
    override suspend fun removeTranscript(sessionId: String) { synchronized(lock) { transcripts.remove(sessionId) } }

    override suspend fun pruneTranscripts(maxSessions: Int, maxBytes: Long) = synchronized(lock) {
        if (maxSessions > 0 && transcripts.size > maxSessions) {
            val keep = transcripts.values.sortedByDescending { it.savedAt }.take(maxSessions).map { it.sessionID }.toSet()
            val doomed = transcripts.keys.filter { it !in keep }
            for (id in doomed) transcripts.remove(id)
        }
        if (maxBytes <= 0) return@synchronized
        val ordered = transcripts.values.sortedBy { it.savedAt }
        val sizes = ordered.associate { it.sessionID to estimateBytes(it) }
        var total = ordered.sumOf { sizes[it.sessionID] ?: 0L }
        val doomed = ArrayList<String>()
        for (entry in ordered) {
            if (total <= maxBytes) break
            doomed.add(entry.sessionID)
            total -= (sizes[entry.sessionID] ?: 0L)
        }
        for (id in doomed) transcripts.remove(id)
    }

    private fun estimateBytes(t: CachedTranscript): Long =
        JsonArray(t.items.map { it.toJson() }).toString().toByteArray(StandardCharsets.UTF_8).size.toLong()

    override suspend fun loadPendingQuestions(): List<CachedPendingQuestion> = synchronized(lock) { questions.values.toList() }
    override suspend fun savePendingQuestion(card: CachedPendingQuestion) {
        synchronized(lock) { questions[card.key] = card }
    }
    override suspend fun removePendingQuestion(key: String) { synchronized(lock) { questions.remove(key) } }

    override suspend fun loadPendingApprovals(): List<CachedPendingApproval> = synchronized(lock) { approvals.values.toList() }
    override suspend fun savePendingApproval(card: CachedPendingApproval) {
        synchronized(lock) { approvals[card.id] = card }
    }
    override suspend fun removePendingApproval(id: String) { synchronized(lock) { approvals.remove(id) } }

    override suspend fun loadPendingOutbox(): List<OutboxEntry> =
        synchronized(lock) { outbox.values.sortedBy { it.queuedAt } }
    override suspend fun savePendingOutbox(entry: OutboxEntry) {
        synchronized(lock) { outbox[entry.id] = entry }
    }
    override suspend fun removePendingOutbox(id: String) { synchronized(lock) { outbox.remove(id) } }

    override suspend fun loadUISurfaces(): List<CachedUISurface> = synchronized(lock) { uiSurfaces.values.toList() }
    override suspend fun saveUISurface(card: CachedUISurface) {
        synchronized(lock) { uiSurfaces[card.key] = card }
    }
    override suspend fun removeUISurface(key: String) { synchronized(lock) { uiSurfaces.remove(key) } }

    override suspend fun removeAllPendingCards() {
        synchronized(lock) {
            questions.clear()
            approvals.clear()
            uiSurfaces.clear()
        }
    }

    override suspend fun clearPendingOutbox() {
        synchronized(lock) {
            outbox.clear()
        }
    }

    override suspend fun loadRosterCache(): CachedRoster? = synchronized(lock) { roster }
    override suspend fun saveRosterCache(cached: CachedRoster) { synchronized(lock) { roster = cached } }
    override suspend fun clearRosterCache() { synchronized(lock) { roster = null } }

    override suspend fun loadDraft(hostKey: String, sessionId: String): CachedDraft? = synchronized(lock) {
        drafts[draftCacheKey(hostKey, sessionId)]
    }
    override suspend fun saveDraft(hostKey: String, sessionId: String, draft: CachedDraft): Unit = synchronized(lock) {
        val key = draftCacheKey(hostKey, sessionId)
        if (draft.text.isEmpty()) drafts.remove(key) else drafts[key] = draft
        Unit
    }
    override suspend fun removeDraft(hostKey: String, sessionId: String): Unit = synchronized(lock) {
        drafts.remove(draftCacheKey(hostKey, sessionId))
        Unit
    }
}

interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)

    fun getDouble(key: String): Double? = getString(key)?.toDoubleOrNull()
    fun putDouble(key: String, value: Double) = putString(key, value.toString())
}

class InMemoryKeyValueStore : KeyValueStore {
    private val values = HashMap<String, String>()
    @Synchronized override fun getString(key: String): String? = values[key]
    @Synchronized override fun putString(key: String, value: String) { values[key] = value }
    @Synchronized override fun remove(key: String) { values.remove(key) }
}

class SharedPreferencesKeyValueStore(
    context: Context,
    name: String = "whale.session.kv",
) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

// ---------- Room-backed implementation (production) ----------

@Entity(tableName = "session_transcript")
data class TranscriptEntity(
    @PrimaryKey val sessionId: String,
    val lastSeq: Long,
    val marker: String?,
    val hostUpdatedAt: Double,
    val savedAt: Double,
    val bytes: Long,
    val itemsJson: String,
)

@Entity(tableName = "session_pending_record", primaryKeys = ["kind", "recordKey"])
data class PendingRecordEntity(
    val kind: String,
    val recordKey: String,
    val sortAt: Double,
    val payloadJson: String,
)

@Entity(tableName = "session_cache_kv")
data class CacheKvEntity(
    @PrimaryKey val cacheKey: String,
    val valueJson: String,
    val savedAt: Double,
)

@Dao
interface SessionCacheDao {
    @Query("SELECT * FROM session_transcript WHERE sessionId = :sessionId LIMIT 1")
    suspend fun loadTranscript(sessionId: String): TranscriptEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveTranscript(entity: TranscriptEntity)

    @Query("DELETE FROM session_transcript WHERE sessionId = :sessionId")
    suspend fun deleteTranscript(sessionId: String)

    @Query("DELETE FROM session_transcript WHERE sessionId NOT IN (SELECT sessionId FROM session_transcript ORDER BY savedAt DESC, sessionId ASC LIMIT :maxSessions)")
    suspend fun pruneToMaxSessions(maxSessions: Int)

    @Query("SELECT COALESCE(SUM(bytes), 0) FROM session_transcript")
    suspend fun totalTranscriptBytes(): Long

    @Query("SELECT sessionId FROM session_transcript ORDER BY savedAt ASC, sessionId ASC")
    suspend fun allTranscriptIdsOldestFirst(): List<String>

    @Query("SELECT bytes FROM session_transcript WHERE sessionId = :sessionId")
    suspend fun transcriptBytes(sessionId: String): Long?

    @Query("DELETE FROM session_transcript WHERE sessionId IN (:sessionIds)")
    suspend fun deleteTranscripts(sessionIds: List<String>)

    @Query("SELECT * FROM session_pending_record WHERE kind = :kind ORDER BY sortAt ASC, recordKey ASC")
    suspend fun pendingRecords(kind: String): List<PendingRecordEntity>

    @Query("SELECT * FROM session_pending_record WHERE kind = :kind AND recordKey = :recordKey LIMIT 1")
    suspend fun pendingRecord(kind: String, recordKey: String): PendingRecordEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putPendingRecord(entity: PendingRecordEntity)

    @Query("DELETE FROM session_pending_record WHERE kind = :kind AND recordKey = :recordKey")
    suspend fun deletePendingRecord(kind: String, recordKey: String)

    @Query("DELETE FROM session_pending_record WHERE kind IN (:kinds)")
    suspend fun deletePendingRecordsByKinds(kinds: List<String>)

    @Query("SELECT * FROM session_cache_kv WHERE cacheKey = :key LIMIT 1")
    suspend fun kv(key: String): CacheKvEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putKv(entity: CacheKvEntity)

    @Query("DELETE FROM session_cache_kv WHERE cacheKey = :key")
    suspend fun deleteKv(key: String)
}

@Database(
    entities = [TranscriptEntity::class, PendingRecordEntity::class, CacheKvEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class SessionCacheDatabase : RoomDatabase() {
    abstract fun sessionCacheDao(): SessionCacheDao

    companion object {
        const val DATABASE_NAME = "whale-session-cache.db"

        fun create(context: Context, namespace: String? = null): SessionCacheDatabase {
            val name = namespace?.let { "whale-session-cache-$it.db" } ?: DATABASE_NAME
            return Room.databaseBuilder(context.applicationContext, SessionCacheDatabase::class.java, name)
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}

class RoomSessionCache(
    private val database: SessionCacheDatabase,
    private val maxSessions: Int = 24,
    private val maxBytes: Long = 256L * 1024 * 1024,
) : SessionCacheStore {
    private val dao: SessionCacheDao get() = database.sessionCacheDao()

    override suspend fun loadTranscript(sessionId: String): CachedTranscript? {
        val entity = dao.loadTranscript(sessionId) ?: return null
        val array = runCatching { WireJson.parseToJsonElement(entity.itemsJson) as? JsonArray }.getOrNull() ?: return null
        val items = array.mapNotNull { (it as? JsonObject)?.let(TranscriptItem::fromJson) }
        if (items.size != array.size) return null
        return CachedTranscript(entity.sessionId, entity.lastSeq, entity.marker, entity.hostUpdatedAt, entity.savedAt, items)
    }

    override suspend fun saveTranscript(cached: CachedTranscript) {
        val itemsJson = JsonArray(cached.items.map { it.toJson() }).toString()
        dao.saveTranscript(
            TranscriptEntity(
                sessionId = cached.sessionID,
                lastSeq = cached.lastSeq,
                marker = cached.marker,
                hostUpdatedAt = cached.hostUpdatedAt,
                savedAt = cached.savedAt,
                bytes = itemsJson.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                itemsJson = itemsJson,
            ),
        )
        pruneTranscripts(maxSessions, maxBytes)
    }

    override suspend fun removeTranscript(sessionId: String) = dao.deleteTranscript(sessionId)

    override suspend fun pruneTranscripts(maxSessions: Int, maxBytes: Long) {
        if (maxSessions > 0) dao.pruneToMaxSessions(maxSessions)
        if (maxBytes <= 0) return
        var total = dao.totalTranscriptBytes()
        if (total <= maxBytes) return
        val doomed = ArrayList<String>()
        for (id in dao.allTranscriptIdsOldestFirst()) {
            if (total <= maxBytes) break
            doomed.add(id)
            total -= (dao.transcriptBytes(id) ?: 0L)
        }
        if (doomed.isNotEmpty()) dao.deleteTranscripts(doomed)
    }

    override suspend fun loadPendingQuestions(): List<CachedPendingQuestion> =
        dao.pendingRecords(KIND_QUESTION).mapNotNull { entity ->
            val payload = runCatching { WireJson.parseToJsonElement(entity.payloadJson) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            CachedPendingQuestion(entity.recordKey, payload, entity.sortAt)
        }

    override suspend fun savePendingQuestion(card: CachedPendingQuestion) {
        dao.putPendingRecord(PendingRecordEntity(KIND_QUESTION, card.key, card.sortAt, card.payload.toString()))
    }

    override suspend fun removePendingQuestion(key: String) = dao.deletePendingRecord(KIND_QUESTION, key)

    override suspend fun loadPendingApprovals(): List<CachedPendingApproval> =
        dao.pendingRecords(KIND_APPROVAL).mapNotNull { entity ->
            val obj = runCatching { WireJson.parseToJsonElement(entity.payloadJson) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            CachedPendingApproval.fromJson(obj)
        }

    override suspend fun savePendingApproval(card: CachedPendingApproval) {
        dao.putPendingRecord(PendingRecordEntity(KIND_APPROVAL, card.id, card.arrivedAt, card.toJson().toString()))
    }

    override suspend fun removePendingApproval(id: String) = dao.deletePendingRecord(KIND_APPROVAL, id)

    override suspend fun loadPendingOutbox(): List<OutboxEntry> =
        dao.pendingRecords(KIND_OUTBOX).mapNotNull { entity ->
            val obj = runCatching { WireJson.parseToJsonElement(entity.payloadJson) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            OutboxEntry.fromJson(obj)
        }

    override suspend fun savePendingOutbox(entry: OutboxEntry) {
        dao.putPendingRecord(PendingRecordEntity(KIND_OUTBOX, entry.id, entry.queuedAt, entry.toJson().toString()))
    }

    override suspend fun removePendingOutbox(id: String) = dao.deletePendingRecord(KIND_OUTBOX, id)

    override suspend fun loadUISurfaces(): List<CachedUISurface> =
        dao.pendingRecords(KIND_UI).mapNotNull { entity ->
            val payload = runCatching { WireJson.parseToJsonElement(entity.payloadJson) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            CachedUISurface(entity.recordKey, payload, entity.sortAt)
        }

    override suspend fun saveUISurface(card: CachedUISurface) {
        dao.putPendingRecord(PendingRecordEntity(KIND_UI, card.key, card.sortAt, card.payload.toString()))
    }

    override suspend fun removeUISurface(key: String) = dao.deletePendingRecord(KIND_UI, key)

    override suspend fun removeAllPendingCards() =
        dao.deletePendingRecordsByKinds(listOf(KIND_QUESTION, KIND_APPROVAL, KIND_UI))

    override suspend fun clearPendingOutbox() =
        dao.deletePendingRecordsByKinds(listOf(KIND_OUTBOX))

    override suspend fun loadRosterCache(): CachedRoster? {
        val entity = dao.kv(KEY_ROSTER) ?: return null
        val root = runCatching { WireJson.parseToJsonElement(entity.valueJson) as? JsonObject }.getOrNull() ?: return null
        val payload = root.obj("payload") ?: return null
        val token = root.string("token") ?: ""
        return CachedRoster(payload, token, entity.savedAt, payload.toString().toByteArray(StandardCharsets.UTF_8).size)
    }

    override suspend fun saveRosterCache(cached: CachedRoster) {
        val json = buildJsonObject {
            put("payload", cached.payload)
            put("token", cached.token)
        }
        dao.putKv(CacheKvEntity(KEY_ROSTER, json.toString(), cached.savedAt))
    }

    override suspend fun clearRosterCache() = dao.deleteKv(KEY_ROSTER)

    override suspend fun loadDraft(hostKey: String, sessionId: String): CachedDraft? {
        val key = draftCacheKey(hostKey, sessionId)
        val entity = dao.pendingRecord(KIND_DRAFT, key) ?: return null
        val obj = runCatching { WireJson.parseToJsonElement(entity.payloadJson) as? JsonObject }.getOrNull() ?: return null
        return CachedDraft(obj.string("text") ?: "", entity.sortAt)
    }

    override suspend fun saveDraft(hostKey: String, sessionId: String, draft: CachedDraft) {
        val key = draftCacheKey(hostKey, sessionId)
        if (draft.text.isEmpty()) {
            dao.deletePendingRecord(KIND_DRAFT, key)
        } else {
            dao.putPendingRecord(PendingRecordEntity(KIND_DRAFT, key, draft.updatedAt, buildJsonObject { put("text", draft.text) }.toString()))
        }
    }

    override suspend fun removeDraft(hostKey: String, sessionId: String) {
        dao.deletePendingRecord(KIND_DRAFT, draftCacheKey(hostKey, sessionId))
    }

    private companion object {
        const val KIND_QUESTION = "question"
        const val KIND_APPROVAL = "approval"
        const val KIND_OUTBOX = "outbox"
        const val KIND_UI = "ui"
        const val KIND_DRAFT = "draft"
        const val KEY_ROSTER = "roster"
    }
}
