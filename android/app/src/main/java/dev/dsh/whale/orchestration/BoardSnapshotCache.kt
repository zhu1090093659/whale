package dev.dsh.whale.orchestration

data class CachedBoardSnapshot(val snapshot: BoardSnapshot, val token: String?)

interface BoardSnapshotCache {
    fun load(): CachedBoardSnapshot?
    fun save(value: CachedBoardSnapshot)
}
