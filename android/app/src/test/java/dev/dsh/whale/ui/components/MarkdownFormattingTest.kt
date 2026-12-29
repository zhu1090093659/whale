package dev.dsh.whale.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownFormattingTest {
    @Test fun documentParsesBomSetextHeadingsAndFencesAcrossReadWindows() {
        val first = "\uFEFFWhale\r\n===\r\n\r\n## Notes\n- [x] Ready\n```sh\necho one"
        val blocks = parseMarkdown(first + "\necho two\n```\n\n> tip")
        assertEquals(MarkdownBlock.Heading(1, "Whale"), blocks[0])
        assertEquals(MarkdownBlock.Heading(2, "Notes"), blocks[1])
        assertEquals(true, (blocks[2] as MarkdownBlock.ListRow).checked)
        assertEquals(MarkdownBlock.Code("sh", "echo one\necho two"), blocks[3])
        assertTrue(blocks.last() is MarkdownBlock.Quote)
        assertTrue(parseMarkdown(">".repeat(2000) + " text").isNotEmpty())
    }


    @Test fun tablesKeepAlignmentAndInlinePipesInsideCode() {
        val blocks = parseMarkdown("| Name | Value | Note |\n|:---|:---:|---:|\n| a | `x|y` | ok |")
        val table = blocks.single() as MarkdownBlock.Table
        assertEquals(listOf(TableAlign.START, TableAlign.CENTER, TableAlign.END), table.aligns)
        assertEquals(listOf("a", "`x|y`", "ok"), table.rows.single())
    }

    @Test fun fencedCodeKeepsBackticksAndTildesSeparate() {
        val source = listOf("before", "~~~~kotlin", "val tick = \"```\"", "~~~~", "````md", "```", "````", "after").joinToString("\n")
        val blocks = parseMarkdown(source)
        val code = blocks.filterIsInstance<MarkdownBlock.Code>()
        assertEquals(2, code.size)
        assertEquals("kotlin", code[0].language)
        assertEquals("val tick = \"```\"", code[0].text)
        assertEquals("md", code[1].language)
        assertEquals("```", code[1].text)
        assertEquals(MarkdownBlock.Paragraph("before"), blocks.first())
        assertEquals(MarkdownBlock.Paragraph("after"), blocks.last())
    }

    @Test fun quotesParseTheirOwnBlocksAndTasksCarryCheckedState() {
        val blocks = parseMarkdown("> **note**\n> - one\n\n- [x] done\n- [ ] open\n  continued")
        val quote = blocks.first() as MarkdownBlock.Quote
        assertTrue(quote.blocks.first() is MarkdownBlock.Paragraph)
        assertTrue(quote.blocks.any { it is MarkdownBlock.ListRow })
        val tasks = blocks.filterIsInstance<MarkdownBlock.ListRow>()
        assertEquals(listOf(true, false), tasks.map { it.checked })
        assertTrue(tasks.last().text.contains("continued"))
    }

    @Test fun highlightingIsLanguageAwareAndSharedWithTools() {
        val palette = CodePalette(Color.White, Color.LightGray, Color.Black, Color.Gray, Color.Cyan, Color.Blue, Color.Gray, Color.Green, Color.Magenta, Color.Blue, Color.Blue, Color(0xFF008080), Color.Green, Color.Black, Color.Red, Color.Black, Color.LightGray, Color.Gray)
        val colored = highlightCode("fun answer(x: Int) = if (x > 0) \"yes\" else \"no\" // note", "kotlin", palette)
        assertEquals("fun answer(x: Int) = if (x > 0) \"yes\" else \"no\" // note", colored.text)
        val keyword = colored.spanStyles.first { colored.text.substring(it.start, it.end) == "fun" }
        assertEquals(FontWeight.SemiBold, keyword.item.fontWeight)
        assertEquals(palette.keyword, keyword.item.color)
        val fn = colored.spanStyles.first { colored.text.substring(it.start, it.end) == "answer" }
        assertEquals(palette.functionName, fn.item.color)
        val comment = colored.spanStyles.first { colored.text.substring(it.start, it.end) == "// note" }
        assertEquals(palette.comment, comment.item.color)
        val python = highlightCode("# not a comment", "rust", palette)
        assertTrue(python.spanStyles.isEmpty())
    }
}
