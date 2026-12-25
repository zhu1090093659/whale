package dev.dsh.whale.ui.session

import dev.dsh.whale.core.LinkState
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.store.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationChromeTest {
    private fun row(id: String, kind: TranscriptItem.Kind) =
        TimelineItem.Row(TranscriptItem(kind, "text", id = id, fromPerson = kind == TranscriptItem.Kind.USER))

    @Test fun onlyTheLastReplyOfEachTurnKeepsItsActions() {
        val entries = listOf(
            row("ask", TranscriptItem.Kind.USER), row("draft", TranscriptItem.Kind.ASSISTANT), row("call", TranscriptItem.Kind.TOOL_CALL), row("answer", TranscriptItem.Kind.ASSISTANT),
            row("again", TranscriptItem.Kind.USER), row("reply", TranscriptItem.Kind.ASSISTANT), row("tail", TranscriptItem.Kind.TOOL_CALL),
        )
        assertEquals(setOf("row/answer", "row/reply"), replyEnds(entries))
    }

    @Test fun aLinkThatHealsItselfRaisesNoBanner() {
        fun needs(link: LinkState, paired: Boolean = true) = linkNeedsAttention(SessionState(link = link, paired = paired))
        assertFalse(needs(LinkState.Connecting))
        assertFalse(needs(LinkState.Live(true)))
        assertFalse(needs(LinkState.Retrying(2, 1_000, "reset")))
        assertTrue(needs(LinkState.Retrying(3, 4_000, "reset")))
        assertTrue(needs(LinkState.Failed("refused")))
        assertTrue(needs(LinkState.Closed))
        assertTrue(needs(LinkState.Live(false), paired = false))
    }
}
