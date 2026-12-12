package dev.wimmboo.omni

import androidx.compose.ui.graphics.Color
import dev.wimmboo.omni.data.backup.BackupManager
import dev.wimmboo.omni.data.backup.ChatImportResult
import dev.wimmboo.omni.data.network.WorkerStreamParser
import dev.wimmboo.omni.domain.BoundedLruCache
import dev.wimmboo.omni.domain.MetricsCalculator
import dev.wimmboo.omni.domain.ThinkSplitter
import dev.wimmboo.omni.ui.markdown.CodeHighlighter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceOptimizationsTest {

    @Test
    fun boundedLruCacheEvictsLeastRecentlyUsedByWeight() {
        val cache = BoundedLruCache<String, String>(
            maxSize = 10,
            sizeOf = { _, v -> v.length },
        )
        cache.put("a", "12345") // size 5
        cache.put("b", "12345") // size 10
        assertEquals("12345", cache.get("a")) // refresh "a" so "b" is LRU
        cache.put("c", "1234") // total 14 -> evicts "b", remaining 9
        assertNotNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertEquals("1234", cache.get("c"))
        assertEquals(9, cache.size())
    }

    @Test
    fun codeHighlighterHighlightsJsonKeysDistinctFromStringValuesAndCaches() {
        val jsonSnippet = """{"name": "omni", "count": 42}"""
        val first = CodeHighlighter.highlightCached(jsonSnippet, "JSON")
        val second = CodeHighlighter.getCached(jsonSnippet, " json ")
        assertNotNull(second)
        assertSame(first, second)

        // Key `"name"` should get tag color (0xFFE2777A), value `"omni"` should get string color (0xFF7EC699)
        val keySpan = first.spanStyles.firstOrNull {
            first.text.substring(it.start, it.end) == "\"name\""
        }
        val valSpan = first.spanStyles.firstOrNull {
            first.text.substring(it.start, it.end) == "\"omni\""
        }
        assertEquals(Color(0xFFE2777A), keySpan?.item?.color)
        assertEquals(Color(0xFF7EC699), valSpan?.item?.color)
    }

    @Test
    fun codeHighlighterDiffPreservesLineStyles() {
        val diff = "@@ -1,2 +1,2 @@\n-old\n+new\n+++ b/file\n--- a/file\n context"
        val res = CodeHighlighter.highlight(diff, "diff")
        assertEquals(diff, res.text)
        assertTrue(res.spanStyles.any { it.item.color == Color(0xFF7AAD8A) })
        assertTrue(res.spanStyles.any { it.item.color == Color(0xFFD47878) })
        assertTrue(res.spanStyles.any { it.item.color == Color(0xFF67CDCC) })
    }

    @Test
    fun workerStreamParserSkipsSseCommentsAndFastPathsSingleKeyChunks() {
        assertNull(WorkerStreamParser.parseLine(": keep-alive"))
        assertNull(WorkerStreamParser.parseLine("event: ping"))
        assertNull(WorkerStreamParser.parseLine("id: 123"))

        assertEquals("hi", WorkerStreamParser.parseLine("""{"delta":"hi"}""")?.delta)
        assertEquals("hmm", WorkerStreamParser.parseLine("""{"thinking_delta":"hmm"}""")?.thinkingDelta)
        assertEquals("ok", WorkerStreamParser.parseLine("""{"content":"ok"}""")?.delta)
        assertEquals("tok", WorkerStreamParser.parseLine("""{"token":"tok"}""")?.delta)
        assertEquals("txt", WorkerStreamParser.parseLine("""{"text":"txt"}""")?.delta)
    }

    @Test
    fun thinkSplitterFastPathHandlesPlainAndWhitespaceUppercaseTags() {
        val st = ThinkSplitter()
        val p1 = st.feed("Plain token without brackets ")
        assertEquals("Plain token without brackets ", p1.text)
        assertEquals("", p1.think)

        val p2 = st.feed("< THINK >step 1</ THINK >answer")
        assertEquals("step 1", p2.think)
        assertEquals("answer", p2.text)
        assertTrue(p2.closed)
    }

    @Test
    fun backupManagerDeduplicatesDuplicatesWithinSameImportPayload() {
        val raw = """
            {
              "version": 1,
              "exportedAt": 1730000000000,
              "chats": [
                { "id": "dup_1", "title": "First", "messages": [], "createdAt": 1 },
                { "id": "dup_1", "title": "Second", "messages": [], "createdAt": 2 },
                { "id": "existing_1", "title": "Existing", "messages": [], "createdAt": 3 }
              ]
            }
        """.trimIndent()
        val result = BackupManager.importChatsJson(raw, existingChatIds = setOf("existing_1"))
        assertTrue(result is ChatImportResult.Success)
        val ok = result as ChatImportResult.Success
        assertEquals(1, ok.newChats.size)
        assertEquals("dup_1", ok.newChats[0].id)
        assertEquals(2, ok.skippedCount)
    }

    @Test
    fun metricsFmtIntMatchesLocaleUsFormatting() {
        assertEquals("0", MetricsCalculator.fmtInt(0L))
        assertEquals("1,024", MetricsCalculator.fmtInt(1024L))
        assertEquals("1,048,576", MetricsCalculator.fmtInt(1048576L))
    }
}
