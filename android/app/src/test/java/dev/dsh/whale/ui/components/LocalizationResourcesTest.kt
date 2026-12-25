package dev.dsh.whale.ui.components

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalizationResourcesTest {
    private fun strings(dir: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val files = File("src/main/res/$dir").listFiles { f -> f.name.endsWith(".xml") }.orEmpty()
        for (file in files) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as org.w3c.dom.Element
                out[el.getAttribute("name")] = el.textContent
            }
        }
        return out
    }

    @Test fun everyStringHasASimplifiedChineseCounterpart() {
        val en = strings("values")
        val zh = strings("values-zh-rCN")
        assertTrue(en.size > 1300)
        assertEquals(emptySet<String>(), en.keys - zh.keys)
        assertEquals(emptySet<String>(), zh.keys - en.keys)
        // Product names, example URLs and protocol tokens may legitimately stay untranslated.
        val allowedSame = setOf("app_name", "account_ui_plus_pro", "account_ui_whale_tier_format", "orch_schedule_kind_cron", "orch_schedule_cron")
        for ((key, value) in en) {
            val translated = zh.getValue(key)
            assertFalse("blank translation for $key", translated.isBlank())
            if (value.isNotBlank() && key !in allowedSame && !key.contains("placeholder") && !key.contains("origin")) {
                assertTrue("missing Chinese wording for $key", value.trim() != translated.trim())
            }
        }
    }

    @Test fun archiveMenuAndBoardChromeUseChineseCopy() {
        val zh = strings("values-zh-rCN")
        assertEquals("归档…（会停止此运行）", zh["session_archive_running_action"])
        assertEquals("复制会话 ID", zh["session_copy_session_id"])
        assertEquals("待规划", zh["orch_column_backlog"])
        assertEquals("待办", zh["orch_column_todo"])
        assertEquals("只读", zh["orch_permission_read_only"])
        assertEquals("每%1\$s %2\$s", zh["orch_schedule_every_weekday_at"])
    }
}
