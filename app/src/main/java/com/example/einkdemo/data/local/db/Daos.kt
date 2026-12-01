package com.example.einkdemo.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface NotebookDao {
    @Insert
    suspend fun insert(notebook: NotebookEntity)

    @Query("SELECT * FROM notebooks WHERE id = :id")
    suspend fun getById(id: String): NotebookEntity?

    @Query("SELECT * FROM notebooks ORDER BY lastOpenedAt DESC LIMIT 1")
    suspend fun mostRecentlyOpened(): NotebookEntity?

    @Query(
        """
        SELECT n.id AS id, n.title AS title, n.modifiedAt AS modifiedAt,
               COALESCE(SUM(p.strokeCount), 0) AS strokeCount
        FROM notebooks n LEFT JOIN pages p ON p.notebookId = n.id
        GROUP BY n.id
        ORDER BY n.lastOpenedAt DESC
        """
    )
    suspend fun summaries(): List<NotebookSummaryRow>

    @Query("UPDATE notebooks SET lastOpenedAt = :time WHERE id = :id")
    suspend fun markOpened(id: String, time: Long)

    @Query("UPDATE notebooks SET modifiedAt = :time WHERE id = :id")
    suspend fun markModified(id: String, time: Long)

    @Query("UPDATE notebooks SET title = :title, modifiedAt = :time WHERE id = :id")
    suspend fun rename(id: String, title: String, time: Long)
}

@Dao
interface PageDao {
    @Insert
    suspend fun insert(page: PageEntity)

    @Query("SELECT * FROM pages WHERE notebookId = :notebookId ORDER BY pageIndex LIMIT 1")
    suspend fun firstPage(notebookId: String): PageEntity?

    @Query(
        "UPDATE pages SET strokeCount = :count, strokeFormatVersion = :version, modifiedAt = :time WHERE id = :id"
    )
    suspend fun updateStats(id: String, count: Int, version: Int, time: Long)
}
