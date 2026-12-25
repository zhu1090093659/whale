package dev.dsh.whale.ui.orchestration

import dev.dsh.whale.orchestration.BoardColumn
import org.junit.Assert.assertEquals
import org.junit.Test

class LandingColumnTest {
    @Test fun workInFlightWinsThenWorkToPickUp() {
        assertEquals(BoardColumn.RUNNING, landingColumn(mapOf(BoardColumn.BACKLOG to 9, BoardColumn.TODO to 3, BoardColumn.RUNNING to 1)))
        assertEquals(BoardColumn.TODO, landingColumn(mapOf(BoardColumn.BACKLOG to 9, BoardColumn.TODO to 3, BoardColumn.RUNNING to 0)))
        assertEquals(BoardColumn.FAILED, landingColumn(mapOf(BoardColumn.FAILED to 1, BoardColumn.DONE to 20)))
        assertEquals(BoardColumn.DONE, landingColumn(mapOf(BoardColumn.DONE to 20)))
        assertEquals(BoardColumn.TODO, landingColumn(emptyMap()))
    }
}
