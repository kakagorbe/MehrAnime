package com.example.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.data.local.db.entity.ComicDownloadEntity
import kotlinx.coroutines.flow.Flow

/**
 * fix220: comic download rows — the comic twin of [DownloadDao],
 * with the same queue semantics: createdAtEpochMs is the
 * queue-order key (oldest first), progress writes from a worker
 * only land while the row is still DOWNLOADING, and requeueing
 * moves a row to the tail.
 */
@Dao
interface ComicDownloadDao {

  @Query("SELECT * FROM comic_downloads ORDER BY updatedAtEpochMs DESC")
  fun observeAll(): Flow<List<ComicDownloadEntity>>

  @Query(
    "SELECT * FROM comic_downloads WHERE comicId = :comicId " +
      "ORDER BY chapterNumber ASC"
  )
  fun observeForComic(comicId: String): Flow<List<ComicDownloadEntity>>

  @Query("SELECT * FROM comic_downloads WHERE id = :id LIMIT 1")
  suspend fun getById(id: String): ComicDownloadEntity?

  @Query(
    "SELECT * FROM comic_downloads WHERE comicId = :comicId " +
      "AND chapterId = :chapterId LIMIT 1"
  )
  suspend fun getByComicChapter(
    comicId: String,
    chapterId: String,
  ): ComicDownloadEntity?

  @Query(
    "SELECT * FROM comic_downloads WHERE comicId = :comicId " +
      "ORDER BY chapterNumber ASC"
  )
  suspend fun getForComicOnce(comicId: String): List<ComicDownloadEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(item: ComicDownloadEntity)

  /**
   * Worker progress tick; only writes while the row is still
   * DOWNLOADING, so a cancelled worker (pause, delete, queue
   * demotion) can never resurrect a PAUSED/QUEUED row.
   */
  @Query(
    "UPDATE comic_downloads SET downloadedPages = :downloadedPages, " +
      "totalPages = :totalPages, downloadedBytes = :downloadedBytes, " +
      "progressPercent = :progressPercent, status = :status, " +
      "localDirPath = :localDirPath, errorMessage = NULL, " +
      "updatedAtEpochMs = :updatedAt " +
      "WHERE id = :id AND status = 'DOWNLOADING'"
  )
  suspend fun updateProgressIfDownloading(
    id: String,
    downloadedPages: Int,
    totalPages: Int,
    downloadedBytes: Long,
    progressPercent: Int,
    status: String,
    localDirPath: String?,
    updatedAt: Long = System.currentTimeMillis(),
  )

  @Query(
    "UPDATE comic_downloads SET status = :status, " +
      "localDirPath = :localDirPath, errorMessage = :errorMessage, " +
      "updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun updateStatus(
    id: String,
    status: String,
    localDirPath: String? = null,
    errorMessage: String? = null,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /** (Re)joins the queue at the tail; progress and files kept. */
  @Query(
    "UPDATE comic_downloads SET status = :status, " +
      "createdAtEpochMs = :queuedAt, localDirPath = :localDirPath, " +
      "downloadedPages = :downloadedPages, totalPages = :totalPages, " +
      "downloadedBytes = :downloadedBytes, " +
      "progressPercent = :progressPercent, errorMessage = NULL, " +
      "updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun requeueDownload(
    id: String,
    status: String,
    queuedAt: Long,
    localDirPath: String?,
    downloadedPages: Int,
    totalPages: Int,
    downloadedBytes: Long,
    progressPercent: Int,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /** Pause-all: active + waiting rows become PAUSED in one write. */
  @Query(
    "UPDATE comic_downloads SET status = 'PAUSED', " +
      "updatedAtEpochMs = :updatedAt " +
      "WHERE status IN ('DOWNLOADING', 'QUEUED')"
  )
  suspend fun pauseAllDownloads(updatedAt: Long = System.currentTimeMillis())

  /** Reorder: move the queue-order key of one row. */
  @Query(
    "UPDATE comic_downloads SET createdAtEpochMs = :createdAt, " +
      "updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun updateCreatedAt(
    id: String,
    createdAt: Long,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /**
   * fix225: worker heartbeat. Touches updatedAtEpochMs only while
   * DOWNLOADING, so the stale-row reconciliation never pauses a
   * live download whose resolve/page fetch takes over a minute,
   * and never resurrects a paused row.
   */
  @Query(
    "UPDATE comic_downloads SET updatedAtEpochMs = :updatedAt " +
      "WHERE id = :id AND status = 'DOWNLOADING'"
  )
  suspend fun touchIfDownloading(
    id: String,
    updatedAt: Long = System.currentTimeMillis(),
  )

  @Query("DELETE FROM comic_downloads WHERE id = :id")
  suspend fun deleteById(id: String)

  @Query("SELECT * FROM comic_downloads ORDER BY updatedAtEpochMs DESC")
  suspend fun getAllOnce(): List<ComicDownloadEntity>

  /** All rows in one status, oldest first (tap order). */
  @Query(
    "SELECT * FROM comic_downloads WHERE status = :status " +
      "ORDER BY createdAtEpochMs ASC"
  )
  suspend fun getByStatus(status: String): List<ComicDownloadEntity>

  /** The next download in line (oldest QUEUED row). */
  @Query(
    "SELECT * FROM comic_downloads WHERE status = :status " +
      "ORDER BY createdAtEpochMs ASC, id ASC LIMIT 1"
  )
  suspend fun getOldestByStatus(status: String): ComicDownloadEntity?
}
