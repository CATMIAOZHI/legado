package io.legado.app.model

import android.util.AtomicFile
import io.legado.app.utils.GSON
import splitties.init.appCtx
import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

internal data class PersistedReadableSnapshot(
    val bookUrl: String,
    val chapterIndex: Int,
    val layoutPosition: Int,
    val bodyPosition: Int,
    val content: String,
    val capturedAt: Long,
    val chapterUrl: String? = null,
)

internal fun createReadableSnapshot(
    bookUrl: String,
    chapterIndex: Int,
    layoutPosition: Int,
    layoutTitleLength: Int,
    bodyContent: String,
    capturedAt: Long = System.currentTimeMillis(),
    chapterUrl: String? = null,
): PersistedReadableSnapshot? {
    if (layoutTitleLength < 0) return null
    val bodyPosition = (layoutPosition - layoutTitleLength).coerceIn(0, bodyContent.length)
    return PersistedReadableSnapshot(
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        layoutPosition = layoutPosition,
        bodyPosition = bodyPosition,
        content = bodyContent.take(bodyPosition),
        capturedAt = capturedAt,
        chapterUrl = chapterUrl,
    )
}

/** A shared byte survives Android killing the process even if the progress writer is still queued. */
internal class SnapshotRewinds(private val path: (String) -> File) {
    data class Marker(val bookUrl: String, val buffer: MappedByteBuffer)
    @Volatile private var active: Marker? = null

    private fun map(bookUrl: String): MappedByteBuffer = RandomAccessFile(path(bookUrl), "rw").use {
        it.channel.map(FileChannel.MapMode.READ_WRITE, 0, 1)
    }

    /** Open and fault in the active book's page during normal reader initialization on IO. */
    fun prepare(bookUrl: String): Marker = active?.takeIf { it.bookUrl == bookUrl }
        ?: Marker(bookUrl, map(bookUrl).load()).also { active = it }

    fun mark(marker: Marker) {
        synchronized(this) { marker.buffer.put(0, 1) }
    }

    fun isMarked(bookUrl: String): Boolean {
        val marker = active?.takeIf { it.bookUrl == bookUrl }
        if (marker != null) return synchronized(this) { marker.buffer.get(0).toInt() != 0 }
        val file = path(bookUrl)
        return file.exists() && file.inputStream().use { it.read() != 0 }
    }

    fun clearIf(bookUrl: String, stillCurrent: () -> Boolean) {
        val buffer = active?.takeIf { it.bookUrl == bookUrl }?.buffer ?: map(bookUrl)
        synchronized(this) {
            if (stillCurrent() && buffer.get(0).toInt() != 0) buffer.put(0, 0)
        }
    }
}

internal object ReadableSnapshotStore {
    private val directory by lazy {
        File(appCtx.noBackupFilesDir, "reading_companion").apply { mkdirs() }
    }

    val rewinds = SnapshotRewinds { bookUrl -> File(directory, fileFor(bookUrl).nameWithoutExtension + ".rewind") }

    fun save(snapshot: PersistedReadableSnapshot) {
        val atomicFile = AtomicFile(fileFor(snapshot.bookUrl))
        val stream = atomicFile.startWrite()
        try {
            stream.write(GSON.toJson(snapshot).toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(stream)
        } catch (error: Throwable) {
            atomicFile.failWrite(stream)
            throw error
        }
    }

    fun load(bookUrl: String): PersistedReadableSnapshot? {
        val file = fileFor(bookUrl)
        if (!file.isFile || rewinds.isMarked(bookUrl)) return null
        return runCatching {
            GSON.fromJson(file.readText(), PersistedReadableSnapshot::class.java)
        }.getOrNull()?.takeIf { snapshot ->
            snapshot.bookUrl == bookUrl &&
                snapshot.chapterIndex >= 0 &&
                snapshot.layoutPosition >= 0 &&
                snapshot.bodyPosition >= 0 &&
                snapshot.bodyPosition == snapshot.content.length
        }
    }

    fun invalidate(bookUrl: String) {
        AtomicFile(fileFor(bookUrl)).delete()
    }

    private fun fileFor(bookUrl: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(bookUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        return File(directory, "$digest.json")
    }
}
