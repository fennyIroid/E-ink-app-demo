package com.example.einkdemo.domain.model

data class Notebook(
    val id: String,
    val title: String,
    val createdAt: Long,
    val modifiedAt: Long,
    val lastOpenedAt: Long,
)

data class Page(
    val id: String,
    val notebookId: String,
    val index: Int,
    val background: PageBackground,
)

/** A page as loaded from storage. [loadWarning] is set when stored data could not be read. */
data class PageContent(
    val notebook: Notebook,
    val page: Page,
    val strokes: List<Stroke>,
    val loadWarning: String? = null,
    val textBoxes: List<TextBox> = emptyList(),
)

data class NotebookSummary(
    val id: String,
    val title: String,
    val modifiedAt: Long,
    val strokeCount: Int,
)

/** Immutable copy of a page handed to the background saver. */
data class PageSnapshot(
    val notebookId: String,
    val pageId: String,
    val version: Long,
    val strokes: List<Stroke>,
    val textBoxes: List<TextBox> = emptyList(),
)

data class SaveResult(val bytes: Long, val durationMs: Long, val strokeCount: Int)
