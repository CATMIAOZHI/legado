package io.legado.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadableSnapshotStoreTest {

    @Test
    fun rewindIsVisibleToANewReaderBeforeTheWriterRuns() {
        val dir = java.nio.file.Files.createTempDirectory("legado-rewind").toFile()
        try {
            fun newReader() = SnapshotRewinds { book -> java.io.File(dir, book) }
            val writer = newReader()
            val a = writer.prepare("A")
            writer.prepare("B")
            writer.mark(a)
            writer.clearIf("A") { false }
            org.junit.Assert.assertTrue(newReader().isMarked("A"))
            org.junit.Assert.assertFalse(newReader().isMarked("B"))
            writer.clearIf("A") { true }
            org.junit.Assert.assertFalse(newReader().isMarked("A"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot persists only the safe body prefix`() {
        val snapshot = createReadableSnapshot(
            bookUrl = "book",
            chapterIndex = 4,
            layoutPosition = 13,
            layoutTitleLength = 5,
            bodyContent = "0123456789abcdef",
            capturedAt = 7,
        )

        requireNotNull(snapshot)
        assertEquals(8, snapshot.bodyPosition)
        assertEquals("01234567", snapshot.content)
        assertEquals(13, snapshot.layoutPosition)
    }

    @Test
    fun `unknown layout title length does not create a snapshot`() {
        assertNull(
            createReadableSnapshot(
                bookUrl = "book",
                chapterIndex = 4,
                layoutPosition = 13,
                layoutTitleLength = -1,
                bodyContent = "body",
            )
        )
    }
}
