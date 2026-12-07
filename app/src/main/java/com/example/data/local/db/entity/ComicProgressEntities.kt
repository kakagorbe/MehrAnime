package com.example.data.local.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 1.0.71: comics reading progress — two NEW tables (MIGRATION_7_8),
 * mirroring the proven continue-watching / episode-progress split:
 *
 * - [ComicContinueReadingEntity]: one row per comic — the Library
 *   «ادامه خواندن» history (last read first). Deleting a history
 *   entry removes only this row.
 * - [ComicChapterProgressEntity]: one row per (comic, chapter) —
 *   the details chapter ticks. It survives history deletion, the
 *   same rule as episode progress.
 *
 * The comic id is a String ("source:sourceKey"), so it can never
 * collide with the negative Anime id ranges — comics stay out of
 * continue-watching by construction, not by filtering.
 */
@Entity(tableName = "comic_continue_reading")
data class ComicContinueReadingEntity(
  @PrimaryKey val comicId: String,
  val title: String,
  val coverUrl: String?,
  val chapterId: String,
  val chapterTitle: String,
  val pageIndex: Int,
  val pageCount: Int,
  val updatedAtEpochMs: Long = System.currentTimeMillis(),
)

@Entity(
  tableName = "comic_chapter_progress",
  primaryKeys = ["comicId", "chapterId"],
  indices = [
    Index(value = ["comicId"]),
    Index(value = ["comicId", "updatedAtEpochMs"]),
  ],
)
data class ComicChapterProgressEntity(
  val comicId: String,
  val chapterId: String,
  val pageIndex: Int,
  val pageCount: Int,
  val updatedAtEpochMs: Long = System.currentTimeMillis(),
)
