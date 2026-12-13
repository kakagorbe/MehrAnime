package com.example.data.download

import com.example.data.local.db.entity.ComicDownloadEntity
import com.example.data.remote.comic.parseComicId
import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicCountry
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicPageImage
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicType
import com.example.domain.model.DownloadStatus
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * fix220: on-disk layout of downloaded comic chapters.
 *
 * Everything lives in private storage under
 * filesDir/comic-downloads (deliberately NOT filesDir/downloads,
 * which the video clear-all wipes recursively, and never the
 * public Downloads folder — comic pages are adult content and
 * stay inside the app like every other adult image):
 *
 *   comic-downloads/<comicHash>/cover.<ext>
 *   comic-downloads/<comicHash>/<chapterHash>/manifest.json
 *   comic-downloads/<comicHash>/<chapterHash>/0001.jpg …
 *
 * Folder names are SHA-256 prefixes of the comic/chapter ids, so
 * no source key or title ever becomes a path segment. The
 * manifest records the page list (index, file name, source URL,
 * dimensions) the worker resolved, which is what makes resume
 * and offline reading possible without the network: a page file
 * that already exists and is non-empty is never fetched again.
 */
object ComicDownloadStore {

  const val ROOT_DIR_NAME = "comic-downloads"
  private const val MANIFEST_NAME = "manifest.json"
  // fix230: the comic's cover candidates (own cover first,
  // then the same item's covers on the next sources), one URL
  // per line beside the cover file. No Room column: the list
  // is a download-folder fact, like the manifest.
  private const val COVER_CANDIDATES_NAME = "cover-candidates.txt"

  /** Deterministic row id for one (comic, chapter) pair. */
  fun downloadIdOf(comicId: String, chapterId: String): String =
    "comic_" + sha256Hex(comicId + "|" + chapterId).take(32)

  fun rootDir(filesDir: File): File = File(filesDir, ROOT_DIR_NAME)

  fun comicDir(filesDir: File, comicId: String): File =
    File(rootDir(filesDir), sha256Hex(comicId).take(24))

  fun chapterDir(filesDir: File, comicId: String, chapterId: String): File =
    File(comicDir(filesDir, comicId), sha256Hex(chapterId).take(24))

  /** "0001.jpg" — 1-based, zero-padded so folder order is page order. */
  fun pageFileName(index: Int, extension: String): String =
    String.format(Locale.US, "%04d.%s", index + 1, extension)

  /** The stored file for [index], whatever its extension, if present. */
  fun existingPageFile(dir: File, index: Int): File? {
    val prefix = String.format(Locale.US, "%04d.", index + 1)
    return dir.listFiles()?.firstOrNull { file ->
      // fix225: a leftover .part from a killed/paused run also
      // starts with the page prefix; counting it as stored made
      // chapters "complete" with missing pages.
      file.isFile && file.name.startsWith(prefix) &&
        !file.name.endsWith(".part") && file.length() > 0L
    }
  }

  /** The stored cover file of a comic folder, if downloaded. */
  fun existingCoverFile(comicDir: File): File? =
    comicDir.listFiles()?.firstOrNull { file ->
      file.isFile && file.name.startsWith("cover.") &&
        !file.name.endsWith(".part") && file.length() > 0L
    }

  /** fix230: stored cover file as a file URI, if downloaded. */
  fun localCoverUri(filesDir: File, comicId: String): String? =
    existingCoverFile(comicDir(filesDir, comicId))
      ?.toURI()?.toString()

  /**
   * fix230: remember the cover candidates for [comicId]
   * (own cover first, next-source covers after), merged with
   * any already stored so a later enqueue never loses an
   * earlier source's cover. Best effort, never throws.
   */
  fun writeCoverCandidates(
    filesDir: File,
    comicId: String,
    urls: List<String?>,
  ) {
    runCatching {
      val merged =
        (urls + readCoverCandidates(filesDir, comicId))
          .mapNotNull { it?.takeIf { url -> url.isNotBlank() } }
          .distinct()
      if (merged.isEmpty()) return@runCatching
      val dir = comicDir(filesDir, comicId)
      dir.mkdirs()
      File(dir, COVER_CANDIDATES_NAME)
        .writeText(merged.joinToString("\n"))
    }
  }

  /** fix230: stored cover candidates, own cover first. */
  fun readCoverCandidates(
    filesDir: File,
    comicId: String,
  ): List<String> =
    runCatching {
      val file = File(
        comicDir(filesDir, comicId),
        COVER_CANDIDATES_NAME,
      )
      if (!file.isFile) {
        emptyList()
      } else {
        file.readLines()
          .map { it.trim() }
          .filter { it.isNotBlank() }
          .distinct()
      }
    }.getOrDefault(emptyList())

  /** How many of [totalPages] page files are stored, and their bytes. */
  fun storedPages(dir: File, totalPages: Int): Pair<Int, Long> {
    var count = 0
    var bytes = 0L
    for (index in 0 until totalPages) {
      val file = existingPageFile(dir, index)
      if (file != null) {
        count++
        bytes += file.length()
      }
    }
    return count to bytes
  }

  /** Deletes a chapter folder; removes the comic folder if emptied. */
  fun deleteChapterDir(dir: File) {
    runCatching { dir.deleteRecursively() }
    val parent = dir.parentFile
    if (parent != null && parent.listFiles().isNullOrEmpty()) {
      runCatching { parent.delete() }
    }
  }

  data class ManifestPage(
    val index: Int,
    val fileName: String,
    val imageUrl: String,
    val width: Int? = null,
    val height: Int? = null,
    // fix230: same page's thumbnail — the download tries it
    // only after the full image failed every attempt.
    val thumbnailUrl: String? = null,
  )

  data class Manifest(
    val comicId: String,
    val chapterId: String,
    val pages: List<ManifestPage>,
  )

  fun writeManifest(dir: File, manifest: Manifest) {
    dir.mkdirs()
    val pages = JSONArray()
    manifest.pages.forEach { page ->
      pages.put(
        JSONObject()
          .put("index", page.index)
          .put("file", page.fileName)
          .put("url", page.imageUrl)
          .put("width", page.width ?: JSONObject.NULL)
          .put("height", page.height ?: JSONObject.NULL)
          .put("thumb", page.thumbnailUrl ?: JSONObject.NULL)
      )
    }
    val root =
      JSONObject()
        .put("comicId", manifest.comicId)
        .put("chapterId", manifest.chapterId)
        .put("pages", pages)
    // Write-then-rename so a killed worker never leaves half a
    // manifest behind for the next run to trip over.
    val tmp = File(dir, MANIFEST_NAME + ".tmp")
    tmp.writeText(root.toString())
    if (!tmp.renameTo(File(dir, MANIFEST_NAME))) {
      File(dir, MANIFEST_NAME).writeText(root.toString())
      tmp.delete()
    }
  }

  fun readManifest(dir: File): Manifest? =
    runCatching {
      val file = File(dir, MANIFEST_NAME)
      if (!file.exists()) return@runCatching null
      val root = JSONObject(file.readText())
      val array = root.optJSONArray("pages") ?: return@runCatching null
      val pages = ArrayList<ManifestPage>(array.length())
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        pages.add(
          ManifestPage(
            index = obj.optInt("index", i),
            fileName = obj.optString("file"),
            imageUrl = obj.optString("url"),
            width = obj.optInt("width", -1).takeIf { it > 0 },
            height = obj.optInt("height", -1).takeIf { it > 0 },
            thumbnailUrl =
              obj.optString("thumb").takeIf { it.isNotBlank() },
          )
        )
      }
      if (pages.isEmpty()) return@runCatching null
      Manifest(
        comicId = root.optString("comicId"),
        chapterId = root.optString("chapterId"),
        pages = pages.sortedBy { it.index },
      )
    }.getOrNull()

  /**
   * fix225: true only when the manifest exists AND every page
   * file is really on disk. A COMPLETED row failing this (pages
   * deleted, .part leftovers counted by older builds) must be
   * re-downloadable instead of a permanent no-op.
   */
  fun isChapterComplete(dir: File): Boolean {
    val manifest = readManifest(dir) ?: return false
    return manifest.pages.all { page ->
      val file = File(dir, page.fileName)
      file.exists() && file.length() > 0L
    }
  }

  /**
   * The offline reader payload for a COMPLETED chapter: every
   * manifest page must really be on disk, otherwise null and the
   * caller falls back to the network (a half-downloaded chapter
   * must never render with placeholder holes while online).
   * [siblings] are the comic's download rows, oldest chapter
   * first, used for the previous/next chapter ids — only
   * completed siblings are offered, so the end card never leads
   * to a chapter that cannot open offline.
   */
  fun localChapterContent(
    filesDir: File,
    row: ComicDownloadEntity,
    siblings: List<ComicDownloadEntity>,
  ): ComicChapterContent? {
    if (row.status != DownloadStatus.COMPLETED.raw) return null
    val dir = row.localDirPath?.let(::File)
      ?: chapterDir(filesDir, row.comicId, row.chapterId)
    val manifest = readManifest(dir) ?: return null
    if (manifest.comicId != row.comicId || manifest.chapterId != row.chapterId) {
      return null
    }
    val pages = ArrayList<ComicPageImage>(manifest.pages.size)
    for (page in manifest.pages) {
      val file = File(dir, page.fileName)
      if (!file.exists() || file.length() == 0L) return null
      pages.add(
        ComicPageImage(
          index = page.index,
          // Coil loads file URIs exactly like remote ones, so the
          // reader needs no offline branch of its own.
          imageUrl = file.toURI().toString(),
          thumbnailUrl = file.toURI().toString(),
          width = page.width,
          height = page.height,
        )
      )
    }
    val completed =
      siblings.filter { it.status == DownloadStatus.COMPLETED.raw }
    val position = completed.indexOfFirst { it.chapterId == row.chapterId }
    return ComicChapterContent(
      comicId = row.comicId,
      chapter =
        ComicChapter(
          id = row.chapterId,
          number = row.chapterNumber,
          title = row.chapterTitle,
          pageCount = pages.size,
        ),
      pages = pages,
      previousChapterId =
        if (position > 0) completed[position - 1].chapterId else null,
      nextChapterId =
        if (position >= 0 && position < completed.size - 1) {
          completed[position + 1].chapterId
        } else {
          null
        },
    )
  }

  /**
   * Offline details built from the download rows of one comic:
   * the chapter list is exactly the chapters the user downloaded
   * (or is downloading), the cover is the stored cover file when
   * present. Null when the comic has no download rows at all.
   */
  fun localDetails(
    filesDir: File,
    rows: List<ComicDownloadEntity>,
  ): ComicDetails? {
    val first = rows.firstOrNull() ?: return null
    val (kind, sourceKey) = parseComicId(first.comicId) ?: return null
    val coverFile = existingCoverFile(comicDir(filesDir, first.comicId))
    val chapters =
      rows
        .sortedWith(compareBy({ it.chapterNumber }, { it.createdAtEpochMs }))
        .map { row ->
          ComicChapter(
            id = row.chapterId,
            number = row.chapterNumber,
            title = row.chapterTitle,
            pageCount = row.totalPages.takeIf { it > 0 },
          )
        }
    return ComicDetails(
      summary =
        ComicSummary(
          id = first.comicId,
          source = kind,
          sourceKey = sourceKey,
          title = first.comicTitle,
          coverUrl = coverFile?.toURI()?.toString() ?: first.coverUrl,
          // fix230: after the stored file / row URL, the
          // next-source covers remembered at enqueue time.
          coverFallbackUrls =
            (
              readCoverCandidates(filesDir, first.comicId) +
                listOfNotNull(first.coverUrl)
              ).distinct()
              .filter {
                it != (coverFile?.toURI()?.toString() ?: first.coverUrl)
              },
          type =
            runCatching { ComicType.valueOf(first.comicType) }
              .getOrDefault(ComicType.MANGA),
          country =
            runCatching { ComicCountry.valueOf(first.comicCountry) }
              .getOrDefault(ComicCountry.JAPAN),
          status =
            runCatching { ComicStatus.valueOf(first.comicStatus) }
              .getOrDefault(ComicStatus.UNKNOWN),
          chapterCount = chapters.size,
        ),
      chapters = chapters,
    )
  }

  private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte ->
      String.format(Locale.US, "%02x", byte.toInt() and 0xff)
    }
  }
}
