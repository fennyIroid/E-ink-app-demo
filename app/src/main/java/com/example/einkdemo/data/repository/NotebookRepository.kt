package com.example.einkdemo.data.repository

import com.example.einkdemo.domain.model.NotebookSummary
import com.example.einkdemo.domain.model.PageContent
import com.example.einkdemo.domain.model.PageSnapshot
import com.example.einkdemo.domain.model.SaveResult

/**
 * Local-first notebook storage. A later Synchronisation Adapter can mirror these files to the
 * client's backend without changing the stroke storage format.
 */
interface NotebookRepository {
    /** Reopens the most recently used notebook, creating a first one on a fresh install. */
    suspend fun openLastOrCreate(): PageContent
    suspend fun openNotebook(notebookId: String): PageContent
    suspend fun createNotebook(title: String? = null): PageContent
    suspend fun listNotebooks(): List<NotebookSummary>
    suspend fun renameNotebook(notebookId: String, title: String)
    suspend fun savePage(snapshot: PageSnapshot): SaveResult
}
