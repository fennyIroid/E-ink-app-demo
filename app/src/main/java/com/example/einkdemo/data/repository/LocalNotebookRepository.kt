package com.example.einkdemo.data.repository

import android.os.SystemClock
import com.example.einkdemo.data.local.db.AppDatabase
import com.example.einkdemo.data.local.db.NotebookEntity
import com.example.einkdemo.data.local.db.PageEntity
import com.example.einkdemo.data.local.file.PageFileHeader
import com.example.einkdemo.data.local.file.StrokeCodec
import com.example.einkdemo.data.local.file.StrokeFileStore
import com.example.einkdemo.domain.model.Notebook
import com.example.einkdemo.domain.model.NotebookSummary
import com.example.einkdemo.domain.model.Page
import com.example.einkdemo.domain.model.PageBackground
import com.example.einkdemo.domain.model.PageContent
import com.example.einkdemo.domain.model.PageSnapshot
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.SaveResult
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.TextBox
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class LocalNotebookRepository(
    private val db: AppDatabase,
    private val files: StrokeFileStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : NotebookRepository {

    private val notebooks = db.notebookDao()
    private val pages = db.pageDao()

    override suspend fun openLastOrCreate(): PageContent = withContext(io) {
        val last = notebooks.mostRecentlyOpened()
        if (last != null) load(last) else create(null)
    }

    override suspend fun openNotebook(notebookId: String): PageContent = withContext(io) {
        val entity = notebooks.getById(notebookId) ?: throw IOException("Notebook $notebookId not found")
        load(entity)
    }

    override suspend fun createNotebook(title: String?): PageContent = withContext(io) { create(title) }

    override suspend fun listNotebooks(): List<NotebookSummary> = withContext(io) {
        notebooks.summaries().map { NotebookSummary(it.id, it.title, it.modifiedAt, it.strokeCount) }
    }

    override suspend fun renameNotebook(notebookId: String, title: String) = withContext(io) {
        notebooks.rename(notebookId, title.trim().ifEmpty { "Untitled" }, System.currentTimeMillis())
    }

    override suspend fun savePage(snapshot: PageSnapshot): SaveResult = withContext(io) {
        val start = SystemClock.elapsedRealtime()
        val bytes = files.write(
            PageFileHeader(snapshot.notebookId, snapshot.pageId, PageSpec.WIDTH, PageSpec.HEIGHT),
            snapshot.strokes,
            snapshot.textBoxes,
        )
        val now = System.currentTimeMillis()
        pages.updateStats(snapshot.pageId, snapshot.strokes.size, StrokeCodec.FORMAT_VERSION, now)
        notebooks.markModified(snapshot.notebookId, now)
        SaveResult(bytes, SystemClock.elapsedRealtime() - start, snapshot.strokes.size)
    }

    private suspend fun load(entity: NotebookEntity): PageContent {
        val now = System.currentTimeMillis()
        notebooks.markOpened(entity.id, now)
        val page = pages.firstPage(entity.id) ?: newPage(entity.id, now).also { pages.insert(it) }
        var warning: String? = null
        var textBoxes: List<TextBox> = emptyList()
        val strokes: List<Stroke> = try {
            val file = files.read(entity.id, page.id)
            textBoxes = file?.textBoxes ?: emptyList()
            file?.strokes ?: emptyList()
        } catch (e: IOException) {
            val kept = files.quarantine(entity.id, page.id)
            warning = "Saved handwriting could not be read (${e.message}). " +
                (kept?.let { "Original kept as ${it.name}." } ?: "")
            emptyList()
        }
        return PageContent(entity.copy(lastOpenedAt = now).toDomain(), page.toDomain(), strokes, warning, textBoxes)
    }

    private suspend fun create(title: String?): PageContent {
        val now = System.currentTimeMillis()
        val nb = NotebookEntity(
            id = UUID.randomUUID().toString(),
            title = title?.trim()?.takeIf { it.isNotEmpty() } ?: defaultTitle(now),
            createdAt = now,
            modifiedAt = now,
            lastOpenedAt = now,
        )
        notebooks.insert(nb)
        val page = newPage(nb.id, now)
        pages.insert(page)
        return PageContent(nb.toDomain(), page.toDomain(), emptyList())
    }

    private fun newPage(notebookId: String, now: Long) = PageEntity(
        id = UUID.randomUUID().toString(),
        notebookId = notebookId,
        pageIndex = 0,
        background = PageBackground.BLANK.storageKey,
        strokeCount = 0,
        strokeFormatVersion = StrokeCodec.FORMAT_VERSION,
        modifiedAt = now,
    )

    private fun defaultTitle(now: Long) =
        "Note " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(now))

    private fun NotebookEntity.toDomain() = Notebook(id, title, createdAt, modifiedAt, lastOpenedAt)
    private fun PageEntity.toDomain() = Page(id, notebookId, pageIndex, PageBackground.fromKey(background))
}
