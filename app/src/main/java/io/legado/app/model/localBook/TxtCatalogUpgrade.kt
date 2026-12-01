package io.legado.app.model.localBook

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isLocalTxt
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.model.ReadableSnapshotStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class TxtCatalogUpgrade(
    val book: Book,
    val jump: Pair<Int, Int>?,
    val changed: Boolean,
    val jumpTitleLength: Int? = null,
)

// Fixed size, with no retained book URLs. Only legacy catalogs need the lock.
private val migrationLocks = Array(32) { Mutex() }

internal data class LegacyTxtCatalog(val first: BookChapter, val requested: BookChapter?)

// Serialize this short reader snapshot with the catalog swap. Parsing uses a separate lock.
private val snapshotLocks = Array(32) { Any() }
private fun lockIndex(url: String) = (url.hashCode() and Int.MAX_VALUE) % migrationLocks.size

internal fun txtCatalogAtOpen(selected: Book?, jumpIndex: Int, jumpPos: Int): Pair<Book?, LegacyTxtCatalog?> {
    if (selected == null || !selected.isLocalTxt) return selected to null
    return synchronized(snapshotLocks[lockIndex(selected.bookUrl)]) {
        val book = appDb.bookDao.getBook(selected.bookUrl) ?: selected
        book to legacyTxtCatalog(book, jumpIndex, jumpPos)
    }
}

private fun legacyTxtCatalog(book: Book, jumpIndex: Int, jumpPos: Int): LegacyTxtCatalog? {
    val dao = appDb.bookChapterDao
    val first = dao.getChapter(book.bookUrl, 0) ?: return null
    if (TextFile.hasCatalogMarker(first)) return null
    val sourceIndex = if (book.getReverseToc()) book.totalChapterNum - 1 else 0
    if (TextFile.hasCurrentCatalog(book.originName, sourceIndex, first)) return null
    val requested = if (jumpIndex >= 0 && jumpPos >= 0) dao.getChapter(book.bookUrl, jumpIndex) else null
    return LegacyTxtCatalog(first, requested)
}

internal suspend fun upgradeTxtCatalog(book: Book, catalog: LegacyTxtCatalog, jumpPos: Int,
                                      jumpTitleLength: Int?, jumpText: String?): TxtCatalogUpgrade? {
    val url = book.bookUrl
    val dao = appDb.bookChapterDao
    val (first, requested) = catalog
    val reversed = book.getReverseToc()
    return migrationLocks[lockIndex(url)].withLock {
        val current = appDb.bookDao.getBook(url) ?: return@withLock null
        fun currentResult(): TxtCatalogUpgrade? {
            val latest = appDb.bookDao.getBook(url) ?: return null
            val changed = dao.getChapter(url, 0)?.url != first.url
            if (!changed) return TxtCatalogUpgrade(latest, requested?.let { it.index to jumpPos }, false)
            val chapters = dao.getChapterList(url)
            val positions = catalogPositions(latest, chapters)
            val mapped = requested?.let { positions.locate(it, jumpPos, jumpTitleLength, selection = jumpText) }
            return TxtCatalogUpgrade(latest, mapped, true, mapped?.let { (index, _) ->
                if (chapters[index].title == requested?.title) jumpTitleLength else positions.titleLength(chapters[index])
            })
        }
        if (current.latestChapterTime != book.latestChapterTime || dao.getChapter(url, 0)?.url != first.url) {
            return@withLock currentResult()
        }
        val parsed = current.copy()
        val chapters = LocalBook.withoutRemoteRestore { LocalBook.getChapterList(parsed) }
        if (reversed) chapters.reverse()
        chapters.forEachIndexed { index, chapter -> chapter.index = index }
        val positions = catalogPositions(parsed, chapters)
        val oldChapters = dao.getChapterList(url)
        val oldByUrl = oldChapters.associateBy { it.url }
        val snapshot = ReadableSnapshotStore.load(url)
        val highlightDao = appDb.bookHighlightDao
        val bookmarkDao = appDb.bookmarkDao
        val highlights = highlightDao.getByBook(url)
        val singleEdition = appDb.bookDao.countEditions(current.name, current.author) == 1
        val bookmarks = if (singleEdition) bookmarkDao.getByBook(current.name, current.author) else emptyList()
        val old = oldChapters.getOrNull(current.durChapterIndex) ?: return@withLock currentResult()
        val saved = snapshot?.takeIf {
            it.chapterUrl == old.url && it.chapterIndex == old.index && it.layoutPosition == current.durChapterPos
        }
        val progress = positions.locate(old, current.durChapterPos, saved?.let { it.layoutPosition - it.bodyPosition },
            prefix = saved?.content) ?: return@withLock currentResult()
        val jump = requested?.let { positions.locate(it, jumpPos, jumpTitleLength, selection = jumpText) }
        val mappedTitleLength = jump?.let { (index, _) ->
            if (chapters[index].title == requested?.title) jumpTitleLength else positions.titleLength(chapters[index])
        }
        val newHighlights = highlights.mapNotNull { mark ->
            val chapter = if (mark.chapterUrl.isEmpty()) oldChapters.getOrNull(mark.chapterIndex)
                else oldByUrl[mark.chapterUrl]
            chapter ?: return@mapNotNull null
            val titleLength = mark.layoutTitleLength.takeIf { it >= 0 }
            val span = (mark.chapterPosEnd - mark.chapterPos).coerceAtLeast(0)
            val mapped = if (mark.chapterPos < 0) null else positions.locate(chapter, mark.chapterPos, titleLength,
                selection = mark.bookText, requireAnchor = true, span = span)
            // A split can bisect a selection. Keep its quote and note accessible at chapter level.
            val index = mapped?.first ?: positions.locate(chapter, 0)?.first ?: return@mapNotNull null
            val pos = mapped?.second
            mark.copy(chapterUrl = chapters[index].url, chapterIndex = index, chapterName = chapters[index].title,
                chapterPos = pos ?: -1, chapterPosEnd = pos?.plus(span) ?: -1,
                layoutTitleLength = if (chapter.title == chapters[index].title) mark.layoutTitleLength
                    else positions.titleLength(chapters[index]))
        }
        val newBookmarks = bookmarks.mapNotNull { mark ->
            val chapter = oldChapters.getOrNull(mark.chapterIndex) ?: return@mapNotNull null
            val (index, pos) = positions.locate(chapter, mark.chapterPos) ?: return@mapNotNull null
            mark.copy(chapterIndex = index, chapterName = chapters[index].title, chapterPos = pos)
        }

        currentCoroutineContext().ensureActive()
        val upgraded = synchronized(snapshotLocks[lockIndex(url)]) {
            appDb.runInTransaction<Book?> {
                val fresh = appDb.bookDao.getBook(url) ?: return@runInTransaction null
                if (dao.getChapter(url, 0)?.url != first.url || fresh.latestChapterTime != current.latestChapterTime ||
                    fresh.tocUrl != current.tocUrl || fresh.charset != current.charset ||
                    fresh.getSplitLongChapter() != current.getSplitLongChapter() || fresh.getReverseToc() != reversed ||
                    fresh.durChapterIndex != current.durChapterIndex || fresh.durChapterPos != current.durChapterPos ||
                    highlightDao.getByBook(url) != highlights || (singleEdition &&
                        (appDb.bookDao.countEditions(current.name, current.author) != 1 ||
                         bookmarkDao.getByBook(current.name, current.author) != bookmarks))
                ) return@runInTransaction null
                fresh.charset = parsed.charset
                fresh.tocUrl = parsed.tocUrl
                fresh.totalChapterNum = chapters.size
                fresh.wordCount = parsed.wordCount
                fresh.latestChapterTime = maxOf(parsed.latestChapterTime, current.latestChapterTime + 1)
                fresh.latestChapterTitle = chapters.last().title
                fresh.durChapterIndex = progress.first
                fresh.durChapterPos = progress.second
                fresh.durChapterTitle = chapters[progress.first].title
                LocalBook.saveChapterList(fresh, chapters)
                newHighlights.forEach(highlightDao::update)
                newBookmarks.forEach(bookmarkDao::update)
                fresh
            }
        }
        if (upgraded != null) TxtCatalogUpgrade(upgraded, jump, true, mappedTitleLength) else currentResult()
    }
}

/** Byte ranges identify candidate chapters. Positions within a chapter are rendered characters. */
private fun catalogPositions(book: Book, chapters: List<BookChapter>): TxtCatalogPositions {
    val reader = TextFile(book)
    val processor = ContentProcessor.get(book)
    val bodyCache = android.util.LruCache<String, String>(4)

    fun titleLength(chapter: BookChapter): Int {
        if (ReadBookConfig.titleMode == 2) return 0
        val title = chapter.getDisplayTitle(processor.getTitleReplaceRules(), book.getUseReplaceRule(),
            replaceBook = book.toReplaceBook())
        return title.lineSequence().filter { it.isNotBlank() }.sumOf { it.length + 1 }
    }

    fun body(chapter: BookChapter): String = bodyCache.get(chapter.url) ?: LocalBook.withoutRemoteRestore {
        val text = processor.getContent(book, chapter, reader.getContent(chapter), includeTitle = false).toString()
        bodyCache.put(chapter.url, text)
        text
    }

    return TxtCatalogPositions(chapters, ::titleLength, ::body)
}

internal class TxtCatalogPositions(
    chapters: List<BookChapter>,
    val titleLength: (BookChapter) -> Int,
    private val body: (BookChapter) -> String,
) {
    private val ordered = chapters.sortedBy { it.start }
    private val byTitle = chapters.groupBy { it.title }

    fun locate(old: BookChapter, position: Int, titleLength: Int? = null, prefix: String? = null,
               selection: String? = null, requireAnchor: Boolean = false, span: Int = 0): Pair<Int, Int>? {
        if (ordered.isEmpty()) return null
        val start = old.start ?: 0L
        val end = old.end ?: start
        var first = ordered.binarySearchBy(start) { it.start ?: 0L }
        if (first < 0) first = (-first - 2).coerceAtLeast(0)
        while (first > 0 && (ordered[first - 1].end ?: 0) >= start) first--
        val overlaps = ordered.subList(first, ordered.size).asSequence().takeWhile { (it.start ?: 0) <= end }
            .filter { (it.end ?: 0) >= start }.toList()
        val named = byTitle[old.title]?.singleOrNull()
        val candidates = (overlaps + listOfNotNull(named)).distinctBy { it.url }
        val exact = candidates.firstOrNull { it.start == old.start && it.end == old.end && it.title == old.title }
        if (exact != null) return exact.index to position
        val target = named ?: overlaps.firstOrNull { start >= (it.start ?: 0) && start < (it.end ?: 0) }
            ?: overlaps.firstOrNull() ?: ordered[first]
        val fallback = if (requireAnchor) null else target.index to 0
        if (old.isVolume || position == 0 && !requireAnchor && selection.isNullOrBlank()) return target.index to 0
        if (target.start == start && (target.end ?: 0) >= end && target.title == old.title) {
            return target.index to position
        }
        val oldTitleLength = titleLength ?: this.titleLength(old)
        val bodyPos = (position - oldTitleLength).coerceAtLeast(0)
        val oldBody by lazy { body(old) }
        val readable = candidates.filter { !it.isVolume && it.start != it.end }
        fun match(needle: String, offset: Int): Pair<Int, Int>? {
            if (needle.isBlank()) return null
            var found: Pair<Int, Int>? = null
            for (chapter in readable) {
                val text = body(chapter)
                val at = text.indexOf(needle)
                if (at < 0) continue
                if (found != null || text.indexOf(needle, at + 1) >= 0) return null
                val pos = at + offset
                if (pos < 0 || pos > text.length - span) return null
                if (requireAnchor && selection?.length == span && !text.startsWith(selection, pos)) return null
                val title = if (chapter.title == old.title) oldTitleLength else this.titleLength(chapter)
                found = chapter.index to (pos + title)
            }
            return found
        }
        selection?.let { match(it, 0) }?.let { return it }
        prefix?.takeLast(48)?.let { match(it, it.length) }?.let { return it }
        if (bodyPos > oldBody.length) return fallback
        val left = oldBody.substring((bodyPos - 40).coerceAtLeast(0), bodyPos)
        val right = oldBody.substring(bodyPos, (bodyPos + 40).coerceAtMost(oldBody.length))
        match(left + right, left.length)?.let { return it }
        // A repaired chapter may start or end inside the old two-sided sample.
        match(right, 0)?.let { return it }
        match(left, left.length)?.let { return it }
        // For repetitive prose a whole repaired subchapter can still have an unambiguous alignment.
        var aligned: Pair<Int, Int>? = null
        for (chapter in readable) {
            val text = body(chapter)
            if (text.isEmpty() || text.length > oldBody.length) continue
            val startInOld = oldBody.indexOf(text)
            if (startInOld < 0 || oldBody.indexOf(text, startInOld + 1) >= 0) continue
            val pos = bodyPos - startInOld
            if (pos !in 0 until text.length || span > text.length - pos) continue
            if (requireAnchor && selection?.length == span && !text.startsWith(selection, pos)) continue
            if (aligned != null) return fallback
            val title = if (chapter.title == old.title) oldTitleLength else this.titleLength(chapter)
            aligned = chapter.index to (pos + title)
        }
        return aligned ?: fallback
    }
}
