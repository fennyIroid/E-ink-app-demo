package com.example.einkdemo.data.local.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "notebooks")
data class NotebookEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val modifiedAt: Long,
    val lastOpenedAt: Long,
)

/** Page metadata only. Stroke data lives in versioned files (see StrokeFileStore). */
@Entity(
    tableName = "pages",
    foreignKeys = [
        ForeignKey(
            entity = NotebookEntity::class,
            parentColumns = ["id"],
            childColumns = ["notebookId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("notebookId")],
)
data class PageEntity(
    @PrimaryKey val id: String,
    val notebookId: String,
    val pageIndex: Int,
    val background: String,
    val strokeCount: Int,
    val strokeFormatVersion: Int,
    val modifiedAt: Long,
)

data class NotebookSummaryRow(
    val id: String,
    val title: String,
    val modifiedAt: Long,
    @ColumnInfo(name = "strokeCount") val strokeCount: Int,
)
