package dev.dsh.whale.ui.session

import dev.dsh.whale.session.model.NumberedLine
import dev.dsh.whale.ui.components.wellPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutputSectionsTest {
    @Test fun aProgramsFileListingBecomesTitledNumberedCode() {
        val sections = outputSections(
            "[OBS | tool=code_run | target=Read helpers | status=ok]\n=== account-quota.ts ===\n1: /**\n2:  * Quota\n3:\n4: export const a = 1\n\n=== notes.txt\nplain words",
        )
        assertEquals(listOf("account-quota.ts", "notes.txt"), sections.map { it.title })
        assertEquals("typescript", sections[0].language)
        assertEquals(NumberedLine(2, " * Quota"), sections[0].numbered?.get(1))
        assertEquals("/**\n * Quota\n\nexport const a = 1", sections[0].text)
        assertEquals("plain words", sections[1].text)
        assertNull(sections[1].numbered)
    }

    @Test fun textAfterAListingIsKeptAsItsOwnPart() {
        val sections = outputSections("7: a\n9: b\n12: c\n[output truncated]")
        assertEquals(listOf(7, 9, 12), sections[0].numbered?.map { it.number })
        assertEquals("[output truncated]", sections[1].text)
    }

    @Test fun ordinaryOutputIsLeftAlone() {
        val log = "12:30 started\n12:31 done\n===== 1 failed in 0.1s =====\n1: only one"
        assertEquals(listOf(OutputSection(text = log)), outputSections(log))
        val envelope = "[OBS | tool=code_run | status=ok]"
        assertEquals(listOf(OutputSection(text = envelope)), outputSections(envelope))
        assertEquals(emptyList<OutputSection>(), outputSections("\n\n"))
    }

    @Test fun previewCutsLongTextButNotTheLastFewLines() {
        fun rows(count: Int) = (1..count).joinToString("\n")
        assertNull(wellPreview(rows(17), 14, 700))
        assertEquals(rows(14), wellPreview(rows(18), 14, 700))
        assertEquals(700, wellPreview("x".repeat(5_000), 14, 700)?.length)
        assertNull(wellPreview("", 14, 700))
    }
}
