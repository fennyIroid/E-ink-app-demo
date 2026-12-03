package com.example.einkdemo.data.local.file

import android.util.AtomicFile
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.TextBox
import java.io.File
import java.io.FileNotFoundException

/**
 * Stores each page's strokes in its own file: `<root>/<notebookId>/<pageId>.ink`.
 *
 * Writes go through [AtomicFile] (write to a new file, fsync, rename) so a crash or power loss
 * mid-save leaves the previous good version intact. Must be called off the main thread.
 */
class StrokeFileStore(private val rootDir: File) {

    fun pageFile(notebookId: String, pageId: String): File =
        File(File(rootDir, notebookId), "$pageId.ink")

    /** @return size in bytes of the written file. */
    fun write(header: PageFileHeader, strokes: List<Stroke>, textBoxes: List<TextBox> = emptyList()): Long {
        val file = pageFile(header.notebookId, header.pageId)
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            StrokeCodec.encode(out, header, strokes, textBoxes)
            atomic.finishWrite(out)
        } catch (t: Throwable) {
            atomic.failWrite(out)
            throw t
        }
        return file.length()
    }

    /** @return null when the page has never been saved. Throws [StrokeFormatException] on corruption. */
    fun read(notebookId: String, pageId: String): PageFile? {
        val atomic = AtomicFile(pageFile(notebookId, pageId))
        val input = try {
            atomic.openRead()
        } catch (_: FileNotFoundException) {
            return null
        }
        return input.use { StrokeCodec.decode(it) }
    }

    /** Keeps an unreadable file for diagnosis instead of overwriting it with an empty page. */
    fun quarantine(notebookId: String, pageId: String): File? {
        val file = pageFile(notebookId, pageId)
        if (!file.exists()) return null
        val target = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
        return if (file.renameTo(target)) target else null
    }

    fun deleteNotebook(notebookId: String) {
        File(rootDir, notebookId).deleteRecursively()
    }
}
