package com.example.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.data.local.db.entity.ComicChapterProgressEntity
import com.example.data.local.db.entity.ComicContinueReadingEntity
import kotlinx.coroutines.flow.Flow

/**
 * 1.0.71: comics progress DAOs — the Library history row and the
 * per-chapter ticks. Same shape as ContinueWatchingDao /
 * EpisodeProgressDao: Flow observes, REPLACE upserts, plain deletes.
 */
@Dao
interface ComicContinueReadingDao {

  @Query(
    "SELECT * FROM comic_continue_reading " +
      "ORDER BY updatedAtEpochMs DESC LIMIT :limit"
  )
  fun observeRecent(limit: Int = 200): Flow<List<ComicContinueReadingEntity>>

  @Query("SELECT * FROM comic_continue_reading WHERE comicId = :comicId LIMIT 1")
  suspend fun getForComic(comicId: String): ComicContinueReadingEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(item: ComicContinueReadingEntity)

  @Query("DELETE FROM comic_continue_reading WHERE comicId = :comicId")
  suspend fun deleteByComicId(comicId: String)
}

@Dao
interface ComicChapterProgressDao {

  @Query(
    "SELECT * FROM comic_chapter_progress WHERE comicId = :comicId " +
      "ORDER BY updatedAtEpochMs DESC"
  )
  fun observeForComic(comicId: String): Flow<List<ComicChapterProgressEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(item: ComicChapterProgressEntity)
}
