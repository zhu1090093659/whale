package dev.dsh.whale.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class PlainPreviewTest {
    @Test fun markdownMarksDisappearAndLinesFlow() {
        assertEquals("目标 统一图标 盘点 替换 见 说明", plainPreview("## 目标\n\n**统一图标**\n\n1. 盘点\n- [x] 替换\n\n> 见 [说明](https://example.com)"))
        assertEquals("val x = 1", plainPreview("```kotlin\nval x = 1\n```"))
    }

    @Test fun ordinaryPunctuationSurvives() {
        assertEquals("a - b, 2 * 3, snake_case, #12", plainPreview("a - b, 2 * 3, snake_case, #12"))
        assertEquals("", plainPreview("  \n---\n"))
        assertEquals(10, plainPreview("长".repeat(50), limit = 10).length)
    }
}
