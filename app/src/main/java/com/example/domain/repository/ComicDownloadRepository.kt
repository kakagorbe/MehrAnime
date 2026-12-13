package com.example.domain.repository

import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicDownloadItem
import kotlinx.coroutines.flow.Flow

/**
 * fix220: comic chapter downloads — the comic twin of
 * [DownloadRepository]. Same queue contract as video downloads:
 * strictly one active download at a time, in tap order; pause
 * keeps the page files already stored, resume continues from the
 * first missing page, delete removes the row and its folder.
 *
 * Privacy contract matches the rest of comics: rows live in their
 * own table and page files in private storage
 * (filesDir/comic-downloads, never the public Downloads folder
 * and never the video downloads folder; the explicit
 * clear-all action removes both kinds on purpose).
 */
interface ComicDownloadRepository {

  /** Every comic download row, newest activity first. */
  fun observeAll(): Flow<List<ComicDownloadItem>>

  /** Rows of one comic (details chapter buttons), by chapter id. */
  fun observeForComic(comicId: String): Flow<List<ComicDownloadItem>>

  /**
   * Queues one chapter of [details]. Tapping again on a queued,
   * downloading or completed-with-files chapter is a no-op; a
   * paused/failed chapter rejoins the queue tail. Never throws.
   * Returns the deterministic download row id.
   */
  suspend fun enqueueChapter(details: ComicDetails, chapter: ComicChapter): String

  /**
   * Queues every chapter of [details] that is not already queued,
   * downloading or completed, in chapter order (oldest first).
   * Returns how many chapters were newly queued or re-queued.
   */
  suspend fun enqueueAllChapters(details: ComicDetails): Int

  suspend fun pauseDownload(downloadId: String)

  suspend fun resumeDownload(downloadId: String)

  /** Removes the row and its page folder. */
  suspend fun deleteDownload(downloadId: String)

  /** Pause-all: active + waiting rows become PAUSED, files kept. */
  suspend fun pauseAllDownloads()

  /** Resume-all: paused rows return to the queue in their order. */
  suspend fun resumeAllDownloads()

  /** Delete-completed: only COMPLETED rows (and folders) go. */
  suspend fun deleteCompletedDownloads()

  /**
   * fix228: clear-all — every row and folder goes, workers
   * cancelled first. Backs the "all downloads" actions, which
   * used to clear only video downloads.
   */
  suspend fun clearAllDownloads()

  /**
   * Reorder: move every selected QUEUED row one place up or down
   * together, and PAUSED rows inside the paused list — the same
   * rule as video downloads. The active head never moves.
   */
  suspend fun moveSelectedDownloads(ids: Set<String>, moveUp: Boolean)

  /** Real bytes of comic page files referenced by download rows. */
  suspend fun getTotalDownloadedBytes(): Long
}
