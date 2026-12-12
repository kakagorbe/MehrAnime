package com.example.data.local.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * fix220: one comic chapter download (MIGRATION_8_9, new table).
 * Mirrors [DownloadItemEntity] for the queue fields (status,
 * createdAtEpochMs as the queue-order key, progress, error) and
 * adds the comic identity + page counters. [localDirPath] is the
 * private folder with the page files and manifest.json; null
 * until the worker first starts the row.
 */
@Entity(
  tableName = "comic_downloads",
  indices = [
    Index(value = ["comicId"]),
    Index(value = ["status"]),
    Index(value = ["comicId", "chapterId"], unique = true),
  ],
)
data class ComicDownloadEntity(
  @PrimaryKey val id: String,
  val comicId: String,
  val chapterId: String,
  val comicTitle: String,
  val chapterTitle: String,
  val chapterNumber: Double,
  val coverUrl: String?,
  // Summary facts captured at enqueue time, so the details page
  // can render honestly offline (enum names, never shown raw).
  val comicType: String,
  val comicCountry: String,
  val comicStatus: String,
  val localDirPath: String?,
  val downloadedPages: Int,
  val totalPages: Int,
  val downloadedBytes: Long,
  val progressPercent: Int,
  val status: String,
  val errorMessage: String?,
  val createdAtEpochMs: Long,
  val updatedAtEpochMs: Long,
)
