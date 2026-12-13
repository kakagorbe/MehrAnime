package com.example.domain.model

/**
 * fix220: one downloaded (or downloading) comic chapter.
 *
 * Comics keep their own download table and queue, mirroring the
 * video download machinery (same [DownloadStatus] values, one
 * active download at a time, tap order) without ever mixing into
 * the video `downloads` rows: a comic chapter is a folder of page
 * images, not one media file, and its id space is the comic
 * String id, not an Anime Int id.
 *
 * Progress is page-based: [downloadedPages] of [totalPages] page
 * files are on disk (total is 0 until the worker resolved the
 * chapter once). [downloadedBytes] is the real size of the page
 * files already stored. [progressPercent] follows the pages,
 * because the byte total of a chapter is not known up front.
 */
data class ComicDownloadItem(
  /** Deterministic row id, see comicDownloadIdOf in the data layer. */
  val id: String,
  val comicId: String,
  val chapterId: String,
  val comicTitle: String,
  val chapterTitle: String,
  val chapterNumber: Double,
  val coverUrl: String? = null,
  /** Private folder holding the page files + manifest, if started. */
  val localDirPath: String? = null,
  val downloadedPages: Int = 0,
  val totalPages: Int = 0,
  val downloadedBytes: Long = 0L,
  val progressPercent: Int = 0,
  val status: DownloadStatus = DownloadStatus.QUEUED,
  val errorMessage: String? = null,
  val createdAtEpochMs: Long = System.currentTimeMillis(),
  val updatedAtEpochMs: Long = System.currentTimeMillis(),
  /**
   * fix230: stored cover file (file URI) when present — the
   * download card tries it before [coverUrl].
   */
  val localCoverUrl: String? = null,
  /** fix230: next-source covers, tried after [coverUrl]. */
  val coverFallbackUrls: List<String> = emptyList(),
) {
  val isComplete: Boolean
    get() = status == DownloadStatus.COMPLETED

  /** True while this row holds or waits for its queue turn. */
  val isActiveOrQueued: Boolean
    get() =
      status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED
}
