package io.legado.app.api

import io.legado.app.data.entities.BookChapter
import io.legado.app.model.localBook.TxtCatalogPositions
import io.legado.app.model.localBook.txtChapterBoundary
import io.legado.app.model.localBook.TxtChapterRange
import io.legado.app.model.localBook.remapTxtPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class TxtChapterBoundaryTest {
    @Test fun `catalog changes preserve matching ranges and reset changed ranges safely`() {
        val chapters = listOf(TxtChapterRange(1, 10, 100), TxtChapterRange(2, 110, 200))
        assertEquals(2 to 45, remapTxtPosition(110, 200, 45, chapters))
        assertEquals(2 to 0, remapTxtPosition(140, 160, 45, chapters))
        assertEquals(1 to 0, remapTxtPosition(0, 0, 45, chapters))
        assertEquals(2 to 0, remapTxtPosition(210, 300, 45, chapters))
    }
    @Test fun `upgrade keeps the middle of a repaired split with the same prefix`() {
        val first = BookChapter(url = "a", title = "上节", index = 0, start = 0, end = 102400)
        val second = BookChapter(url = "b", title = "长章(2)", index = 1, start = 102420, end = 135100)
        val old = second.copy(url = "old", start = 102300, end = 134900)
        val text = "前文".repeat(450) + "此处有一段读到一半的独特正文" + "后文".repeat(400)
        val removed = "旧目录多算进来的上一节文字"
        val bodies = mapOf("old" to removed + text, "b" to text, "a" to "上节")
        val positions = TxtCatalogPositions(listOf(second, first), { 7 }, { bodies.getValue(it.url) })
        val position = 7 + removed.length + 906
        assertEquals(1 to 913, positions.locate(old, position))
        assertEquals(1 to 913, positions.locate(old, position, 7, prefix = (removed + text).take(position - 7)))
        assertEquals(1 to 907, positions.locate(old, 0, 7, selection = "此处有一段", requireAnchor = true))
        assertEquals(null, positions.locate(old, position, selection = "前文", requireAnchor = true, span = 2))
        val nearStart = 7 + removed.length + 8
        assertEquals(1 to 15, positions.locate(old, nearStart))
        assertEquals(1 to 15, positions.locate(old, nearStart, 7, prefix = (removed + text).take(nearStart - 7)))
        assertEquals(null, positions.locate(old, position, 7, requireAnchor = true, span = text.length))
        assertEquals(1 to 930, positions.locate(old.copy(start = second.start), 930))
    }

    @Test fun `catalog version recognizes persisted v2 as well as marked regenerated chapters`() {
        val chapter = io.legado.app.data.entities.BookChapter(title = "长章(2)", start = 102420, end = 135100)
        val parser = io.legado.app.model.localBook.TextFile
        chapter.url = io.legado.app.utils.MD5Utils.md5Encode16("测试.txt2长章(2)")
        org.junit.Assert.assertFalse(parser.hasCurrentCatalog("测试.txt", 2, chapter))
        chapter.url = parser.chapterId("测试.txt", 2, chapter)
        assertTrue(parser.hasCurrentCatalog("测试.txt", 2, chapter))
        chapter.variableMap["legado.txtCatalogVersion"] = "txt-v2"
        chapter.title = "自定义标题"
        assertTrue(parser.hasCurrentCatalog("测试.txt", 2, chapter))
    }

    @Test fun `split excludes next title and retains previous tail`() {
        for (charset in listOf(Charsets.UTF_8, Charset.forName("GB18030"))) {
            val firstTitle = "第一章\n"
            val body = "正文\n".repeat(40000)
            val nextTitle = "第二章\n"
            val raw = (firstTitle + body + nextTitle + "结尾\n").toByteArray(charset)
            val start = firstTitle.toByteArray(charset).size.toLong()
            val boundary = txtChapterBoundary(0, start, body.toByteArray(charset).size.toLong(),
                nextTitle.toByteArray(charset).size.toLong())
            assertTrue(boundary.titleStart - start > 102400)
            assertEquals(body, String(raw.copyOfRange(start.toInt(), boundary.titleStart.toInt()), charset))
            assertEquals("结尾\n", String(raw.copyOfRange(boundary.bodyStart.toInt(), raw.size), charset))
        }
    }

    @Test fun `cross block boundary and BOM keep absolute offsets`() {
        assertEquals(512003L + 700, txtChapterBoundary(512003, 0, 700, 12).titleStart)
        assertEquals(512003L + 700 + 12, txtChapterBoundary(512003, 0, 700, 12).bodyStart)
        assertEquals(3L + 12 + 102500, txtChapterBoundary(3, 12, 102500, 9).titleStart)
    }
}
