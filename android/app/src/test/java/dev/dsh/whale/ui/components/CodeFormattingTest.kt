package dev.dsh.whale.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeFormattingTest {
    @Test fun unifiedEditKeepsContextAndNumbersBothSides() {
        val rows = unifiedDiff("one\ntwo\nthree", "one\nTWO\nthree")
        assertEquals(listOf(DiffLineKind.CONTEXT, DiffLineKind.REMOVED, DiffLineKind.ADDED, DiffLineKind.CONTEXT), rows.map { it.kind })
        assertEquals(listOf("one", "two", "TWO", "three"), rows.map { it.text })
        assertEquals(listOf(1, 2, null, 3), rows.map { it.oldNumber })
        assertEquals(listOf(1, null, 2, 3), rows.map { it.newNumber })
    }

    @Test fun pureInsertionAndDeletionDoNotInventOtherSideNumbers() {
        val added = unifiedDiff("a\nc", "a\nb\nc")
        assertEquals(DiffLineKind.ADDED, added[1].kind)
        assertNull(added[1].oldNumber)
        assertEquals(2, added[1].newNumber)
        val removed = unifiedDiff("a\nb\nc", "a\nc")
        assertEquals(DiffLineKind.REMOVED, removed[1].kind)
        assertNull(removed[1].newNumber)
        assertEquals(2, removed[1].oldNumber)
        assertTrue(unifiedDiff(null, null).isEmpty())
        assertEquals(DiffLineKind.ADDED, unifiedDiff(null, "new").single().kind)
        assertEquals(DiffLineKind.REMOVED, unifiedDiff("old", null).single().kind)
    }

    @Test fun unifiedDiffTextBecomesNumberedRowsWithoutRunningAPatch() {
        val rows = parseUnifiedDiff("diff --git a/f.kt b/f.kt\n--- a/f.kt\n+++ b/f.kt\n@@ -10,3 +10,3 @@ fun f()\n keep\n-old\n+new\n end")
        assertEquals(DiffLineKind.HUNK, rows.first { it.kind == DiffLineKind.HUNK }.kind)
        val removed = rows.single { it.kind == DiffLineKind.REMOVED }
        val added = rows.single { it.kind == DiffLineKind.ADDED }
        assertEquals(11, removed.oldNumber)
        assertEquals("old", removed.text)
        assertNull(added.oldNumber)
        assertEquals(11, added.newNumber)
        assertEquals("new", added.text)
        assertEquals(12, rows.last().oldNumber)
        assertEquals(DiffLineKind.META, rows.first().kind)
    }

    private val palette = AnsiPalette(Color.White, Color.Black, listOf(Color.Black, Color.Red, Color.Green))

    @Test fun terminalColorsSurviveAndControlSequencesDisappear() {
        val colored = ansiText("\u001b[31merror\u001b[0m ok\n", palette)
        assertEquals("error ok\n", colored.text)
        val red = colored.spanStyles.single { it.start == 0 }
        assertEquals(Color.Red, red.item.color)
        assertTrue(colored.spanStyles.none { it.start == 6 && it.item.color == Color.Red })
        val styled = ansiText("\u001b[1;32mgreen\u001b[0m\u001b]0;title\u0007 plain", palette)
        assertEquals("green plain", styled.text)
        assertEquals(FontWeight.SemiBold, styled.spanStyles.first().item.fontWeight)
        assertEquals(Color.Green, styled.spanStyles.first().item.color)
    }

    @Test fun ansi256AndTrueColorAreRenderedNotPrinted() {
        val indexed = ansiText("\u001b[38;5;2mx", palette)
        assertEquals("x", indexed.text)
        assertEquals(Color.Green, indexed.spanStyles.single().item.color)
        val rgb = ansiText("\u001b[38;2;12;34;56my", palette)
        assertEquals(Color(12, 34, 56), rgb.spanStyles.single().item.color)
        assertEquals("y", rgb.text)
    }
}
