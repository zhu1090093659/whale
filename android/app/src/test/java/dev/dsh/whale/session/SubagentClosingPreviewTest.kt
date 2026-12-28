package dev.dsh.whale.session

import dev.dsh.whale.session.model.SubagentClosingPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentClosingPreviewTest {
    private val uuid = "1aeb3698-095c-4287-aa08-c7ab54107570"

    @Test fun realHostTemplatePreviewShowsClosingBodyNotTemplateOrUuid() {
        val raw = "Background subagent $uuid finished and will do no further work unless you send it more.\n" +
            "Its closing message:\n" +
            "probe-pkrwopta"
        val preview = SubagentClosingPreview.of(raw)
        assertEquals("probe-pkrwopta", preview)
        assertFalse(preview.contains("Background subagent"))
        assertFalse(preview.contains(uuid))
    }

    @Test fun markdownClosingBodyIsRenderedAsPlainPreviewWithoutHeader() {
        val raw = "Background subagent $uuid finished and will do no further work unless you send it more.\n" +
            "Subagent closing message:\n" +
            "## Done **cleanly**\n" +
            "- fixed [the parser](https://example.com/parser)\n" +
            "- verified `unit tests` pass"
        val preview = SubagentClosingPreview.of(raw)
        assertEquals("Done cleanly fixed the parser verified unit tests pass", preview)
        assertFalse(preview.contains("closing message", ignoreCase = true))
    }

    @Test fun plainClosingWithoutTemplateFallsBackToWholeTrimmedText() {
        assertEquals("plain closing note", SubagentClosingPreview.of("  plain closing note \n"))
        // Case-insensitive marker and surrounding whitespace also work.
        assertEquals("all green", SubagentClosingPreview.of("Background subagent x finished.\nITS CLOSING MESSAGE:\n\nall green"))
    }

    @Test fun previewTruncatesToLimitAndLeavesExpandedSourceIntact() {
        val body = "word ".repeat(60).trim()
        val raw = "Background subagent $uuid finished.\nIts closing message:\n$body"
        val preview = SubagentClosingPreview.of(raw, maxChars = 40)
        assertTrue(preview.endsWith("…"))
        assertTrue(preview.length <= 40)
        assertFalse(preview.contains("Background subagent"))
        // Expanded card renders original fullText; raw text is untouched.
        assertTrue(raw.endsWith(body))
    }
}