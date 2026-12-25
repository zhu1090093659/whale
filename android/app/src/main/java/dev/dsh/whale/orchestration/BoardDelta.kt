package dev.dsh.whale.orchestration

import kotlinx.serialization.json.JsonObject

data class DeltaFrame(
    val mode: Mode,
    val token: String,
    val revision: Long? = null,
) {
    enum class Mode(val wire: String) {
        RESET("reset"),
        DELTA("delta"),
    }

    companion object {
        fun parse(payload: JsonObject): DeltaFrame = DeltaFrame(
            mode = if (payload.wireString("mode") == Mode.DELTA.wire) Mode.DELTA else Mode.RESET,
            token = payload.wireString("token") ?: "",
            revision = payload.wireLong("revision"),
        )
    }
}

data class BoardDelta(
    val revision: Long?,
    val changed: List<BoardTask>,
    val removed: List<String>,
)

data class BoardAnswer(
    val frame: DeltaFrame,
    val body: Body,
) {
    sealed interface Body {
        data class Reset(val snapshot: BoardSnapshot) : Body
        data class Delta(val delta: BoardDelta) : Body
    }

    companion object {
        fun parse(payload: JsonObject): BoardAnswer? {
            val frame = DeltaFrame.parse(payload)
            return when (frame.mode) {
                DeltaFrame.Mode.RESET -> {
                    val snapshot = resetSnapshot(payload) ?: return null
                    BoardAnswer(frame, Body.Reset(snapshot))
                }
                DeltaFrame.Mode.DELTA -> BoardAnswer(
                    frame,
                    Body.Delta(
                        BoardDelta(
                            revision = frame.revision,
                            changed = payload.wireList("changed").mapNotNull(BoardTask::parse),
                            removed = payload.wireList("removed").mapNotNull { it.strictString },
                        ),
                    ),
                )
            }
        }

        fun resetSnapshot(payload: JsonObject): BoardSnapshot? {
            BoardSnapshot.parseResponse(payload)?.let { return it }
            val revision = payload.wireLong("revision") ?: return null
            return BoardSnapshot(
                revision = revision,
                tasks = payload.wireList("tasks").mapNotNull(BoardTask::parse),
            )
        }
    }
}

data class RowMergeResult<Row>(
    val rows: List<Row>,
    val changed: Set<String>,
    val added: Set<String>,
    val dropped: Set<String>,
) {
    val isUnchanged: Boolean get() = changed.isEmpty() && added.isEmpty() && dropped.isEmpty()
}

object RowMerge {
    data class DeltaResult<Row>(
        val rows: List<Row>,
        val changed: Set<String> = emptySet(),
        val added: Set<String> = emptySet(),
        val removed: Set<String> = emptySet(),
        val unknown: List<String> = emptyList(),
    )

    fun merge(cached: List<BoardTask>, incoming: List<BoardTask>): RowMergeResult<BoardTask> =
        merge(cached, incoming) { it.id }

    fun <Row> merge(
        cached: List<Row>,
        incoming: List<Row>,
        idOf: (Row) -> String,
    ): RowMergeResult<Row> {
        val previous = LinkedHashMap<String, Row>()
        for (row in cached) {
            val id = idOf(row)
            if (!previous.containsKey(id)) previous[id] = row
        }
        val rows = ArrayList<Row>(incoming.size)
        val changed = LinkedHashSet<String>()
        val added = LinkedHashSet<String>()
        val seen = HashSet<String>()
        for (row in incoming) {
            val id = idOf(row)
            seen.add(id)
            val old = previous[id]
            if (old == null) {
                rows.add(row)
                added.add(id)
            } else if (old == row) {
                rows.add(old)
            } else {
                rows.add(row)
                changed.add(id)
            }
        }
        val dropped = previous.keys.filter { it !in seen }.toSet()
        return RowMergeResult(rows, changed, added, dropped)
    }

    fun applyDelta(
        cached: List<BoardTask>,
        changed: List<BoardTask>,
        removed: List<String>,
    ): DeltaResult<BoardTask> = applyDelta(cached, changed, removed) { it.id }

    fun <Row> applyDelta(
        cached: List<Row>,
        changed: List<Row>,
        removed: List<String>,
        idOf: (Row) -> String,
    ): DeltaResult<Row> {
        val index = HashMap<String, Int>()
        cached.forEachIndexed { offset, row ->
            val id = idOf(row)
            if (!index.containsKey(id)) index[id] = offset
        }
        val removedSet = removed.toSet()
        val replacements = LinkedHashMap<String, Row>()
        val arrivals = ArrayList<Row>()
        val seenArrivals = HashSet<String>()
        val unknown = ArrayList<String>()
        val seenUnknown = HashSet<String>()

        for (row in changed) {
            val id = idOf(row)
            // removed wins over changed intersection removed (CE-17 / RK-11).
            if (id in removedSet) {
                if (!index.containsKey(id) && seenUnknown.add(id)) unknown.add(id)
                continue
            }
            if (!index.containsKey(id)) {
                if (seenArrivals.add(id)) arrivals.add(row)
                if (seenUnknown.add(id)) unknown.add(id)
                continue
            }
            if (!replacements.containsKey(id)) replacements[id] = row
        }
        for (id in removed) {
            if (!index.containsKey(id) && seenUnknown.add(id)) unknown.add(id)
        }

        val rows = ArrayList<Row>(cached.size + arrivals.size)
        val moved = LinkedHashSet<String>()
        val gone = LinkedHashSet<String>()
        val seen = HashSet<String>()
        for (row in cached) {
            val id = idOf(row)
            if (!seen.add(id)) continue
            if (id in removedSet) {
                gone.add(id)
                continue
            }
            val replacement = replacements[id]
            if (replacement == null) {
                rows.add(row)
            } else if (replacement == row) {
                rows.add(row)
            } else {
                rows.add(replacement)
                moved.add(id)
            }
        }
        for (row in arrivals) {
            rows.add(row)
            moved.add(idOf(row))
        }
        return DeltaResult(
            rows = rows,
            changed = moved,
            added = arrivals.map { idOf(it) }.toSet(),
            removed = gone,
            unknown = unknown,
        )
    }
}
