package com.example.data.remote.streaming

import android.util.JsonReader
import android.util.JsonToken
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.SourceHostRegistry
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.common.replacePrefix
import com.example.data.remote.common.safeNetworkCall
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/**
 * Bolbol Jan (https://uuploadi.ir) client — verified live 2026-12-01.
 *
 * No auth, no signature anywhere. Search works off a public 28 MB JSON index
 * (39k entries) that is downloaded once and cached on disk for 7 days, then
 * searched client-side. Episode links come from the post page HTML
 * (`/series/{post_id}/` or `/movies/{post_id}/`), which contains direct
 * unsigned .mp4 links. Used as the fallback source behind Filmjoo.
 *
 * 1.0.2: dub removed — only Persian-subtitled links are returned. A link
 * whose surrounding text / post flags evidence dub is dropped, never
 * relabelled as sub. The index's `has_dubbed` / `has_subtitle` flags are
 * still parsed because they are needed to tell a dub-only post from a
 * sub-only one.
 *
 * 1.0.4: cancellable network — [fetchText] and the index download now use
 * enqueue + call.cancel(), so a stuck request is actually interrupted when
 * the caller times out (the old blocking execute() had no suspension point,
 * so the 45 s resolve cap could never fire mid-request).
 *
 * 1.0.10 (#6): single-instance safety. MainShell constructs ONE client and
 * shares it between the repository and the resolver (see
 * `StreamingFallbackResolver.defaultProviders(bolbolJanClient = ...)`), so
 * two instances can no longer download the index at once — and the disk
 * write itself is atomic now (temp file + rename, see [ensureIndex]), so a
 * reader can never parse a half-written index even if a second process or
 * instance reads the same file mid-download.
 */
/**
 * 1.0.6: [searchTokens] / [normalizedSearchFields] are precomputed once
 * in [BolbolJanClient.parseIndex] — [TitleNormalizer.normalizeSearchText]
 * per entry, per field, per query used to run ~117k normalizations for
 * every search over this 39k-entry index. The search loop now only
 * compares the ready tokens / normalized fields (see
 * [BolbolJanClient.searchIndex]).
 *
 * 1.0.10: the index also keeps the display fields [BolbolPostDetails]
 * needs ([thumb], [year], [imdbRate], [genres]) — the index JSON carries
 * them, they were just never stored before.
 */
data class BolbolIndexEntry(
  val postId: Long,
  val type: String,
  val title: String,
  val faTitle: String,
  val normalizedTitle: String,
  val link: String,
  val hasDubbed: Boolean,
  val hasSubtitle: Boolean,
  /** Significant (>= 3 chars) tokens of the normalized titles, for the search gate. */
  val searchTokens: Set<String> = emptySet(),
  /** [TitleNormalizer.normalizeSearchText] of title / faTitle / normalizedTitle (same order as the non-blank raw fields; see [BolbolJanClient.parseIndex]). */
  val normalizedSearchFields: List<String> = emptyList(),
  val thumb: String? = null,
  val year: Int? = null,
  val imdbRate: Double? = null,
  val genres: List<String> = emptyList(),
  // fix228: the index JSON always carried these; they were just
  // never parsed. [countries] backs the country-filter fallback and
  // [postDate] ("yyyy-MM-dd HH:mm:ss", the post's own date — a larger
  // postId is NOT newer, probed 2026-12-13) backs freshness sorts.
  val countries: List<String> = emptyList(),
  val postDate: String? = null,
)

/** 1.0.10: one post's details page, for the repository's details dispatch. */
data class BolbolPostDetails(
  val title: String,
  val faTitle: String,
  val thumb: String?,
  val year: Int?,
  val imdbRate: Double?,
  val genres: List<String>,
  val episodes: List<BolbolEpisodeRef>,
)

/** 1.0.10: one episode of a Bolbol post, with every direct link found for it. */
data class BolbolEpisodeRef(
  val number: Int,
  val season: Int,
  val links: List<String>,
)

class BolbolJanClient(
  private val okHttpClient: OkHttpClient,
  private val cacheDir: File?,
) {

  private data class CachedPostLinks(
    val links: List<StreamLink>,
    val fetchedAtMs: Long,
  )

  @Volatile private var indexEntries: List<BolbolIndexEntry>? = null
  // fix212: when the in-memory index's DATA was fetched (disk
  // file mtime for a disk parse, now for a download). The memory
  // copy used to live for the whole process, so the 7-day disk
  // TTL never applied while the app stayed alive.
  @Volatile private var indexLoadedAtMs: Long = 0L
  // fix212: last stale-refresh attempt, so a dead network does
  // not retry the 28 MB download on every search.
  @Volatile private var indexRefreshAttemptAtMs: Long = 0L
  // fix263: the index download runs in its own scope so a
  // caller's timeout (the 30 s home-fallback cap) cancels only
  // the waiting, never the 28 MB download itself. Before, a
  // cold index on a slow network was cancelled at 30 s on
  // every load and the fallback never landed.
  private val indexScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var indexDeferred: Deferred<List<BolbolIndexEntry>>? =
    null

  /** fix263: start (or join) the background index load/refresh. */
  private fun startIndexLoad(): Deferred<List<BolbolIndexEntry>> {
    indexDeferred?.takeIf { it.isActive }?.let { return it }
    val deferred = indexScope.async { ensureIndex() }
    indexDeferred = deferred
    return deferred
  }

  /**
   * fix212: true when the index is already in memory and fresh
   * — callers that must not trigger the 28 MB download (the
   * details episode union) gate on this.
   */
  fun isIndexReady(): Boolean =
    indexEntries != null &&
      System.currentTimeMillis() - indexLoadedAtMs < INDEX_CACHE_TTL_MS

  /**
   * fix228: the whole parsed index, for the repository's home /
   * browse fallback rows (the index is the whole Bolbol catalog;
   * the caller slices the anime entries out of it). Same
   * [ensureIndex] as search — disk-cached 7 days, stale disk copy
   * served when a refresh dies. Never throws (except parent
   * cancellation, which propagates): no index and no network is an
   * empty list and the caller keeps its original source error.
   * The returned list is the shared cache — callers must copy
   * before sorting (sortedWith, never in-place sort).
   */
  suspend fun loadIndexEntries(): List<BolbolIndexEntry> =
    withContext(Dispatchers.IO) {
      // fix263: stale-first. A memory or disk copy of ANY age
      // answers at once while the refresh runs behind it; the
      // old path re-downloaded first and a caller timeout threw
      // the usable stale copy away with the download.
      indexEntries?.let { entries ->
        val now = System.currentTimeMillis()
        val fresh = now - indexLoadedAtMs < INDEX_CACHE_TTL_MS
        if (!fresh &&
          now - indexRefreshAttemptAtMs >= INDEX_REFRESH_RETRY_MS
        ) {
          indexRefreshAttemptAtMs = now
          startIndexLoad()
        }
        return@withContext entries
      }
      val diskFile = cacheDir?.let { File(it, INDEX_CACHE_FILE) }
      if (diskFile != null && diskFile.exists() && diskFile.length() > 0) {
        val parsed =
          runCatching {
            parseIndex(diskFile.inputStream().buffered())
          }.getOrNull()
        if (!parsed.isNullOrEmpty()) {
          indexEntries = parsed
          indexLoadedAtMs = diskFile.lastModified()
          if (System.currentTimeMillis() - indexLoadedAtMs >=
            INDEX_CACHE_TTL_MS
          ) {
            indexRefreshAttemptAtMs = System.currentTimeMillis()
            startIndexLoad()
          }
          return@withContext parsed
        }
      }
      // Cold: no copy anywhere. Wait for the background load;
      // a caller timeout cancels this await only — the download
      // keeps going and the next load finds it ready.
      try {
        startIndexLoad().await()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        emptyList()
      }
    }
  // 1.0.3: guards ensureIndex — without it, concurrent resolves each
  // downloaded the 28 MB index while the first download was still in flight.
  private val indexMutex = Mutex()
  private val postLinkCache = LinkedHashMap<String, CachedPostLinks>()

  suspend fun findEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int? = null,
  ): NetworkResult<List<StreamLink>> =
    withContext(Dispatchers.IO) {
      val candidates =
        titleCandidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
      if (candidates.isEmpty()) {
        return@withContext NetworkResult.Error(
          NetworkFailure.SourceUnavailable("عنوان معتبری برای جستجو وجود ندارد.")
        )
      }

      // 1.0.2: dub removed — the requested audio type is ignored; only
      // Persian-subtitled links are ever returned.
      val effectiveAudioType = StreamAudioType.PERSIAN_SUB

      safeNetworkCall {
        val index = ensureIndex()
        val ranked = rankIndexEntries(candidates, index)
        var lastError: String? = null
        for (entry in ranked) {
          val links = fetchPostLinks(entry, episodeNumber, effectiveAudioType, seasonNumber)
          if (links.isNotEmpty()) return@safeNetworkCall links
          lastError =
            "قسمت $episodeNumber در «${entry.faTitle.ifBlank { entry.title }}» پیدا نشد."
        }
        throw NoSuchElementException(lastError ?: "عنوانی یافت نشد.")
      }.let { result ->
        when (result) {
          is NetworkResult.Success -> result
          is NetworkResult.Error -> {
            val cause = result.failure.cause
            if (cause is NoSuchElementException) {
              NetworkResult.Error(NetworkFailure.SourceUnavailable(cause.message))
            } else {
              result
            }
          }
        }
      }
    }

  /**
   * 1.0.10: details of one post (`/series/{post_id}/` or `/movies/{post_id}/`).
   * The title/thumb/year/rating/genres come from the search index (the
   * post page itself carries no structured metadata), and the episode list
   * is parsed from the post page's direct .mp4 links — same parsing as
   * episode resolve ([parsePostMp4Links]), but grouped into every episode
   * instead of filtering to one. Season comes from the S-number in the
   * file names (1 when a link carries none); a movie post is a single
   * episode 1. Dub-evidenced links are dropped, like everywhere else.
   * A post id missing from the index is a `SourceUnavailable` error — its
   * page URL is only known from the index entry.
   */
  suspend fun fetchPostDetails(postId: Int): NetworkResult<BolbolPostDetails> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val index = ensureIndex()
        val entry = index.firstOrNull { it.postId == postId.toLong() }
          ?: throw NoSuchElementException("Bolbol post $postId not found in the search index.")
        val pageUrl = BOLBOL_BASE + entry.link
        // fix229: metadata comes from the index; a dead/slow post
        // page only means no episode links yet, never a dead
        // details page (the card title/poster are already known).
        val html =
          try {
            withTimeoutOrNull(15_000) { fetchText(pageUrl) }
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            null
          }
        val links =
          if (html == null) {
            emptyList()
          } else {
            parsePostMp4Links(
              html = html,
            entry = entry,
            audioType = StreamAudioType.PERSIAN_SUB,
            // Details wants every season, not one narrowed season.
              expectedSeason = null,
            )
          }
        val episodes =
          links
            .groupBy { it.season to it.episode }
            .map { (key, group) ->
              BolbolEpisodeRef(
                number = key.second,
                season = key.first,
                links = group.map { it.url }.distinct(),
              )
            }
            .sortedWith(compareBy({ it.season }, { it.number }))
        BolbolPostDetails(
          title = entry.title,
          faTitle = entry.faTitle,
          thumb = entry.thumb,
          year = entry.year,
          imdbRate = entry.imdbRate,
          genres = entry.genres,
          episodes = episodes,
        )
      }.let { result ->
        when (result) {
          is NetworkResult.Success -> result
          is NetworkResult.Error -> {
            val cause = result.failure.cause
            if (cause is NoSuchElementException) {
              NetworkResult.Error(NetworkFailure.SourceUnavailable(cause.message))
            } else {
              result
            }
          }
        }
      }
    }

  /**
   * 1.0.5 (group F) — client-side search over the downloaded index, for
   * the multi-source search. The same [ensureIndex] as episode resolve is
   * used, so the first call downloads the 28 MB index (disk-cached 7
   * days) and every later call — including offline, from the stale disk
   * copy — searches it without any network. Matching is
   * [TitleNormalizer]-based (kind prefixes and dub/sub qualifiers are
   * stripped, Arabic letter forms unified), with the same cheap token
   * gate as [rankIndexEntries] before any full score: 39k entries x a
   * full similarity would take far too long. Never throws: any failure
   * (no index yet and no network) returns an empty list and the caller
   * falls back to the other sources. Results are best-match first.
   */
  suspend fun searchIndex(
    query: String,
    maxResults: Int = DEFAULT_SEARCH_RESULTS,
  ): List<BolbolIndexEntry> =
    withContext(Dispatchers.IO) {
      val trimmed = query.trim()
      if (trimmed.isBlank()) return@withContext emptyList()
      val index = runCatching { ensureIndex() }.getOrNull() ?: return@withContext emptyList()
      val normalizedQuery = TitleNormalizer.normalizeSearchText(trimmed)
      val queryTokens =
        normalizedQuery
          .split(' ')
          .filter { it.length >= 3 }
          .toSet()
      if (queryTokens.isEmpty()) return@withContext emptyList()

      val scored = ArrayList<Pair<BolbolIndexEntry, Double>>()
      for (entry in index) {
        // 1.0.6: the token gate and the score both run on the forms
        // precomputed in parseIndex — no normalizeSearchText call per
        // entry/field any more.
        if (entry.searchTokens.intersect(queryTokens).isEmpty()) continue

        var best = 0.0
        for ((normalizedField, rawField) in entry.normalizedSearchFields.zip(
          listOf(entry.title, entry.faTitle, entry.normalizedTitle)
            .filter { it.isNotBlank() }
        )) {
          val score =
            TitleNormalizer.scoreNormalized(
              normalizedQuery = normalizedQuery,
              normalizedTitle = normalizedField,
              rawQuery = trimmed,
              rawTitle = rawField,
            )
          if (score > best) best = score
        }
        if (best >= SEARCH_MATCH_SCORE) scored.add(entry to best)
      }
      scored.sortedByDescending { it.second }.take(maxResults).map { it.first }
    }

  /**
   * Downloads the search index once (disk-cached 7 days when [cacheDir] is
   * available, memory-cached otherwise) and parses it with a streaming
   * [JsonReader] — the file is 28 MB, so it must never be loaded into a
   * JSONObject tree.
   *
   * 1.0.10 (#6): the disk write is atomic — the download goes to a temp
   * file in the same directory and is only published with `renameTo`
   * after the copy (and the cancellation check) succeed, so a reader can
   * never open a half-written index. A failed rename still returns the
   * parsed entries (only the disk cache misses that round) and the temp
   * file is deleted.
   */
  private suspend fun ensureIndex(): List<BolbolIndexEntry> {
    // 1.0.3: one download at a time. Concurrent resolves used to each
    // download the 28 MB index (3 callers = 3 downloads); now the first
    // caller downloads and the rest share the parsed result.
    return indexMutex.withLock {
      // fix212: the memory copy expires with the same TTL as
      // the disk copy; past it the refresh below runs (disk if
      // fresh, else download), throttled so a failed refresh
      // serves the stale memory copy for an hour instead of
      // re-downloading on every call.
      indexEntries?.let { entries ->
        val now = System.currentTimeMillis()
        if (now - indexLoadedAtMs < INDEX_CACHE_TTL_MS ||
          now - indexRefreshAttemptAtMs < INDEX_REFRESH_RETRY_MS
        ) {
          return@withLock entries
        }
        indexRefreshAttemptAtMs = now
      }

      val diskFile = cacheDir?.let { File(it, INDEX_CACHE_FILE) }
      if (diskFile != null && diskFile.exists() &&
        System.currentTimeMillis() - diskFile.lastModified() < INDEX_CACHE_TTL_MS
      ) {
        // 1.0.6: check cancellation before the (CPU-heavy) parse of the
        // fresh disk copy — a resolve that already timed out must abort
        // here instead of parsing 39k entries for nobody.
        currentCoroutineContext().ensureActive()
        parseIndex(diskFile.inputStream().buffered()).also {
          indexEntries = it
          indexLoadedAtMs = diskFile.lastModified()
        }
      } else {
        // 1.0.14: the index download rotates hosts and RESUMES a partial
        // tmp file with HTTP Range instead of restarting the 28 MB
        // download from zero when it dies mid-way. A fully downloaded
        // but unparseable file is corrupt, not partial, so only the
        // parse step deletes the tmp file — a failed download keeps it
        // for the next attempt.
        try {
          if (diskFile != null) {
            diskFile.parentFile?.mkdirs()
            val tmpFile = File(diskFile.parentFile, INDEX_CACHE_TMP_FILE)
            downloadIndexResumable(tmpFile)
            // 1.0.6: cancelled mid-copy (or right after) must not parse.
            currentCoroutineContext().ensureActive()
            try {
              val parsed =
                parseIndex(tmpFile.inputStream().buffered()).also {
                  indexEntries = it
                  indexLoadedAtMs = System.currentTimeMillis()
                }
              // Publish atomically; the temp file is gone either way.
              if (!tmpFile.renameTo(diskFile)) tmpFile.delete()
              parsed
            } catch (e: Exception) {
              runCatching { tmpFile.delete() }
              throw e
            }
          } else {
            // Memory-only (no cache dir): rotate hosts and parse
            // straight from the stream — nothing to resume onto.
            downloadIndexToParser()
          }
        } catch (e: CancellationException) {
          // 1.0.4: never swallow cancellation as a "failed refresh" — the
          // stale-disk fallback below is only for real network failures.
          throw e
        } catch (e: Exception) {
          // A failed refresh must not kill search when a stale disk copy exists.
          // fix212: a stale memory copy beats re-parsing the
          // same stale disk file.
          indexEntries?.let { return@withLock it }
          if (diskFile != null && diskFile.exists()) {
            // 1.0.6: same cancellation check as the fresh-disk branch —
            // the fallback parse is the same 39k-entry work.
            currentCoroutineContext().ensureActive()
            parseIndex(diskFile.inputStream().buffered()).also {
              indexEntries = it
              indexLoadedAtMs = diskFile.lastModified()
            }
          } else {
            throw e
          }
        }
      }
    }
  }

  /**
   * 1.0.14: downloads the 28 MB index into [tmpFile], rotating hosts on
   * retryable failures and resuming a partial file with HTTP Range. A
   * 200 answer to a Range request means the server ignored the range:
   * the partial file is stale for this download and it restarts from
   * zero. Cancellation propagates and the partial file is kept for the
   * next attempt. The index is the same file on every host, so resuming
   * across hosts is valid.
   */
  private suspend fun downloadIndexResumable(tmpFile: File) {
    SourceHostRegistry.bolbol.attemptBases { base ->
      val existing = if (tmpFile.exists()) tmpFile.length() else 0L
      val requestBuilder =
        Request.Builder()
          .url("$base/wp-content/uploads/search-data.json")
          .header("User-Agent", JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT)
          .header("Accept", "application/json, */*;q=0.8")
      if (existing > 0) requestBuilder.header("Range", "bytes=$existing-")
      okHttpClient.executeCancellable(requestBuilder.build()).use { response ->
        if (!response.isSuccessful) {
          // 1.0.10: a typed HTTP error (mapped to HttpError by
          // safeNetworkCall) instead of a plain IllegalStateException
          // that would surface as "unknown error".
          throw HttpStatusException(response.code)
        }
        val body = response.body ?: throw IllegalStateException("Empty response body")
        val append = response.code == 206 && existing > 0
        if (!append && existing > 0) tmpFile.delete()
        // 1.0.6: chunked copy with a cancellation check between chunks —
        // the old blocking copyTo of the 28 MB index had no suspension
        // point, so a timed-out resolve kept copying (and then parsing)
        // for nobody.
        body.byteStream().buffered().use { input ->
          FileOutputStream(tmpFile, append).use { out ->
            val buffer = ByteArray(INDEX_COPY_BUFFER_SIZE)
            while (true) {
              currentCoroutineContext().ensureActive()
              val read = input.read(buffer)
              if (read == -1) break
              out.write(buffer, 0, read)
            }
            out.flush()
          }
        }
      }
    }
  }

  /** 1.0.14: memory-only index download (no cache dir) — rotates hosts, no resume. */
  private suspend fun downloadIndexToParser(): List<BolbolIndexEntry> =
    SourceHostRegistry.bolbol.attemptBases { base ->
      val request =
        Request.Builder()
          .url("$base/wp-content/uploads/search-data.json")
          .header("User-Agent", JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT)
          .header("Accept", "application/json, */*;q=0.8")
          .build()
      okHttpClient.executeCancellable(request).use { response ->
        if (!response.isSuccessful) throw HttpStatusException(response.code)
        val body = response.body ?: throw IllegalStateException("Empty response body")
        currentCoroutineContext().ensureActive()
        parseIndex(body.byteStream().buffered()).also {
          indexEntries = it
          indexLoadedAtMs = System.currentTimeMillis()
        }
      }
    }

  /**
   * Streaming parse of the index array. Only the fields the app needs are
   * kept; everything else is skipped.
   */
  private fun parseIndex(stream: java.io.InputStream): List<BolbolIndexEntry> {
    val entries = ArrayList<BolbolIndexEntry>(40_000)
    JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
      reader.beginArray()
      while (reader.hasNext()) {
        var postId = 0L
        var type = ""
        var title = ""
        var faTitle = ""
        var normalizedTitle = ""
        var link = ""
        var hasDubbed = false
        var hasSubtitle = false
        var thumb: String? = null
        var year: Int? = null
        var imdbRate: Double? = null
        var genres: List<String> = emptyList()
        var countries: List<String> = emptyList()
        var postDate: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
          when (reader.nextName()) {
            // Any of these fields may be JSON null in some entries; a null
            // must be skipped, never crash the whole 39k-entry parse.
            "post_id" -> postId = reader.nextLongOrZero()
            "type" -> type = reader.nextStringOrEmpty()
            "title" -> title = reader.nextStringOrEmpty()
            "fa_title" -> faTitle = reader.nextStringOrEmpty()
            "normalized_title" -> normalizedTitle = reader.nextStringOrEmpty()
            "link" -> link = reader.nextStringOrEmpty()
            "has_dubbed" -> hasDubbed = reader.nextBooleanOrFalse()
            "has_subtitle" -> hasSubtitle = reader.nextBooleanOrFalse()
            "thumb" -> thumb = reader.nextStringOrEmpty().takeIf { it.isNotBlank() }
            "year" -> year = reader.nextIntOrZero().takeIf { it > 0 }
            "imdb_rate" -> imdbRate = reader.nextDoubleOrZero().takeIf { it > 0.0 }
            "genres" -> genres = reader.nextStringList()
            "countries" -> countries = reader.nextStringList()
            "post_date" ->
              postDate =
                reader.nextStringOrEmpty().trim()
                  .takeIf { it.isNotBlank() && !it.startsWith("0000") }
            else -> reader.skipValue()
          }
        }
        reader.endObject()
        if (postId != 0L && link.isNotBlank()) {
          // 1.0.6: precompute the search forms once, here — the search
          // loop must never normalize 39k entries per query again.
          // normalizedSearchFields keeps one entry per NON-BLANK raw field
          // (same order as the filtered raw fields searchIndex zips it
          // with); a blank normalizes to a 0.0 score, exactly as before.
          val rawFields =
            listOf(title, faTitle, normalizedTitle).filter { it.isNotBlank() }
          val normalizedFields = rawFields.map { TitleNormalizer.normalizeSearchText(it) }
          entries.add(
            BolbolIndexEntry(
              postId = postId,
              type = type,
              title = title,
              faTitle = faTitle,
              normalizedTitle = normalizedTitle,
              link = link,
              hasDubbed = hasDubbed,
              hasSubtitle = hasSubtitle,
              searchTokens =
                normalizedFields
                  .flatMap { it.split(' ') }
                  .filter { it.length >= 3 }
                  .toSet(),
              normalizedSearchFields = normalizedFields,
              thumb = thumb,
              year = year,
              imdbRate = imdbRate,
              genres = genres,
              countries = countries,
              postDate = postDate,
            )
          )
        }
      }
      reader.endArray()
    }
    return entries
  }

  /**
   * Ranks index entries against the title candidates. A cheap token gate
   * runs first (39k entries × full Levenshtein would take far too long);
   * only entries sharing a significant token with a candidate get a full
   * similarity score.
   *
   * 1.0.10 (#7, second half): this method never got the 1.0.6 treatment —
   * it still re-normalized every entry's fields (and every candidate, per
   * field) on every resolve, the ~117k normalizations per query that
   * [searchIndex] was already fixed for. It now scores on the forms
   * precomputed in [parseIndex] ([BolbolIndexEntry.searchTokens] for the
   * gate, [BolbolIndexEntry.normalizedSearchFields] for the similarity),
   * with the candidates normalized once up front.
   */
  private fun rankIndexEntries(
    candidates: List<String>,
    index: List<BolbolIndexEntry>,
  ): List<BolbolIndexEntry> {
    val normalizedCandidates = candidates.map { TitleMatcher.normalize(it) }
    val candidateSeasons = candidates.map { TitleMatcher.extractSeasonKey(it) }
    val candidateTokens =
      normalizedCandidates
        .flatMap { it.split(' ') }
        .filter { it.length >= 3 }
        .toSet()
    if (candidateTokens.isEmpty()) return emptyList()

    val scored = ArrayList<Pair<BolbolIndexEntry, Double>>()
    for (entry in index) {
      // Token gate on the precomputed tokens — no per-entry normalization.
      if (entry.searchTokens.intersect(candidateTokens).isEmpty()) continue

      var best: Double? = null
      for (field in entry.normalizedSearchFields) {
        if (field.isBlank()) continue
        val seasonB = TitleMatcher.extractSeasonKey(field)
        for ((candidateIndex, candidate) in candidates.withIndex()) {
          val seasonA = candidateSeasons[candidateIndex]
          if (seasonA != null && seasonB != null && seasonA != seasonB) continue
          // similarity() normalizes its inputs itself; passing the already
          // normalized field is idempotent, and the qualifier words the
          // search normalizer stripped ("دوبله", "فارسی"…) no longer drag
          // the score down.
          val score = TitleMatcher.similarity(candidate, field)
          if (score < MIN_MATCH_SCORE) continue
          if (
            TitleMatcher.tokenSimilarity(normalizedCandidates[candidateIndex], field) <
              MIN_TOKEN_SIMILARITY
          ) continue
          if (best == null || score > best) best = score
        }
      }
      if (best != null) scored.add(entry to best)
    }
    return scored.sortedByDescending { it.second }.take(MAX_ENTRIES_TO_TRY).map { it.first }
  }

  /**
   * One parsed .mp4 link from a post page, placed to a season/episode.
   * Dub-evidenced links never reach this list (see [parsePostMp4Links]).
   */
  private data class ParsedPostLink(
    val url: String,
    val season: Int,
    val episode: Int,
    val quality: String,
    val audioType: StreamAudioType,
  )

  /**
   * Scrapes one post page for direct .mp4 links. Shared by episode
   * resolve ([fetchPostLinks], which filters to one episode) and details
   * ([fetchPostDetails], which groups every episode).
   *
   * Season/episode placement: the S/E markers in the file name win; a
   * movie post's links (no markers) count as episode 1; other marker-less
   * links cannot be placed and are dropped. When [expectedSeason] is
   * given, links whose S-number disagrees with it are dropped (episode
   * resolve); when null, every season is kept (details).
   *
   * 1.0.2: only subtitled links are returned. A link whose context
   * evidences dub is dropped in [addCandidate]; a link with no audio
   * marker at all keeps the old rule (it is labelled with the requested
   * — now always sub — type), because such links come from posts that
   * carry both or neither marker and were already treated that way
   * before.
   */
  private fun parsePostMp4Links(
    html: String,
    entry: BolbolIndexEntry,
    audioType: StreamAudioType,
    expectedSeason: Int?,
  ): List<ParsedPostLink> {
    val doc = Jsoup.parse(html, BOLBOL_BASE)
    val results = mutableListOf<ParsedPostLink>()
    val seenUrls = mutableSetOf<String>()

    fun audioFromContext(context: String): StreamAudioType? {
      val hasDub = DUB_AUDIO_REGEX.containsMatchIn(context)
      val hasSub = SUB_AUDIO_REGEX.containsMatchIn(context)
      return when {
        hasDub && !hasSub -> StreamAudioType.PERSIAN_DUB
        hasSub && !hasDub -> StreamAudioType.PERSIAN_SUB
        else -> null
      }
    }

    fun addCandidate(url: String, context: String) {
      val clean = url.trim().replace("\\/", "/")
      if (!clean.startsWith("http") || !seenUrls.add(clean)) return
      val seasonEpisode = SEASON_EPISODE_REGEX.find(clean)
      val isMovie = entry.type.equals("movies", ignoreCase = true)
      val urlSeason = seasonEpisode?.groupValues?.getOrNull(1)?.toIntOrNull()
      val urlEpisode = seasonEpisode?.groupValues?.getOrNull(2)?.toIntOrNull()
      if (urlEpisode == null && !isMovie) return
      if (expectedSeason != null && urlSeason != null && urlSeason != expectedSeason) return
      val episode = urlEpisode ?: 1
      val season = urlSeason ?: expectedSeason ?: entryTitleSeason(entry) ?: 1
      val quality =
        when {
          clean.contains("2160", ignoreCase = true) || clean.contains("4k", ignoreCase = true) -> "4K"
          clean.contains("1080") -> "1080p"
          clean.contains("720") -> "720p"
          clean.contains("480") -> "480p"
          clean.contains("360") -> "360p"
          else -> "" // 1.0.16: unknown — never a guessed label
        }
      // Audio: context first, then the post's own flags, then — only when the
      // post is known to carry both — the requested type (same rule the
      // Jsoup scraper uses for marker-less embeds).
      val detected =
        audioFromContext(context)
          ?: when {
            entry.hasDubbed && !entry.hasSubtitle -> StreamAudioType.PERSIAN_DUB
            entry.hasSubtitle && !entry.hasDubbed -> StreamAudioType.PERSIAN_SUB
            else -> audioType
          }
      // 1.0.2: a link evidenced as dub is dropped, never relabelled as sub.
      if (detected == StreamAudioType.PERSIAN_DUB) return
      results.add(
        ParsedPostLink(
          url = clean,
          season = season,
          episode = episode,
          quality = quality,
          audioType = detected,
        )
      )
    }

    // 1. Anchor elements pointing at .mp4 files.
    doc.select("a[href*=.mp4]").forEach { el ->
      val url = el.absUrl("href")
      val context = "${el.text()} ${el.attr("title")} ${el.parent()?.text().orEmpty()} $url"
      addCandidate(url, context)
    }
    // 2. Regex sweep across the raw HTML for bare .mp4 URLs.
    MP4_URL_REGEX.findAll(html).forEach { match ->
      val url = match.value
      val start = (match.range.first - 150).coerceAtLeast(0)
      val end = (match.range.last + 150).coerceAtMost(html.length)
      addCandidate(url, html.substring(start, end))
    }

    return results
      .distinctBy { it.url }
      .sortedWith(compareByDescending<ParsedPostLink> { qualityRankOf(it.quality) })
  }

  /**
   * Scrapes one post page for direct .mp4 links of the requested episode.
   * Season filtering: [seasonNumber] (the AniList season position) wins; then
   * the season key in the title candidates; otherwise season 1. Movies have
   * no S/E markers and count as episode 1.
   */
  private suspend fun fetchPostLinks(
    entry: BolbolIndexEntry,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): List<StreamLink> {
    // 1.0.2: the cache key includes the season — S/E numbers repeat across
    // seasons, so a season-1 lookup must never serve a season-2 request.
    val cacheKey = "${entry.link}#ep$episodeNumber#s${seasonNumber ?: 0}"
    synchronized(postLinkCache) {
      val cached = postLinkCache[cacheKey]
      if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < POST_CACHE_TTL_MS) {
        return cached.links.filter { it.audioType == audioType || audioType == StreamAudioType.RAW }
      }
    }

    val pageUrl = BOLBOL_BASE + entry.link
    val html = fetchText(pageUrl)

    val expectedSeason =
      seasonNumber?.takeIf { it > 0 }
        ?: entryTitleSeason(entry)
        ?: 1

    val headers =
      mapOf(
        "Referer" to pageUrl,
        "User-Agent" to JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT,
      )
    val links =
      parsePostMp4Links(
        html = html,
        entry = entry,
        audioType = audioType,
        expectedSeason = expectedSeason,
      )
        .filter { it.episode == episodeNumber }
        .map { parsed ->
          StreamLink(
            url = parsed.url,
            qualityLabel = parsed.quality,
            isDirectHlsOrVideo = true,
            audioType = parsed.audioType,
            source = StreamingSource.BOLBOL_JAN,
            headers = headers,
            matchedTitle = entry.faTitle.ifBlank { entry.title },
            seasonNumber = parsed.season,
          )
        }
        .distinctBy { it.url }
        .sortedWith(
          compareByDescending<StreamLink> { it.isDirectHlsOrVideo }
            .thenByDescending { qualityRankOf(it.qualityLabel) }
        )
    synchronized(postLinkCache) {
      if (postLinkCache.size >= MAX_CACHE_ENTRIES) {
        postLinkCache.remove(postLinkCache.keys.firstOrNull())
      }
      postLinkCache[cacheKey] = CachedPostLinks(links, System.currentTimeMillis())
    }
    return links.filter { it.audioType == audioType || audioType == StreamAudioType.RAW }
  }

  private fun entryTitleSeason(entry: BolbolIndexEntry): Int? {
    val key =
      TitleMatcher.extractSeasonKey(entry.title)
        ?: TitleMatcher.extractSeasonKey(entry.faTitle)
        ?: TitleMatcher.extractSeasonKey(entry.normalizedTitle)
        ?: return null
    // extractSeasonKey yields "s<n>", "p<n>" or "c<n>".
    return key.drop(1).toIntOrNull()
  }

  /**
   * 1.0.14: post-page fetches go through host rotation — the URL's host
   * is swapped for the next candidate on a retryable failure. Call
   * sites keep passing full URLs built on [BOLBOL_BASE].
   */
  private suspend fun fetchText(url: String): String =
    SourceHostRegistry.bolbol.fetchText { base ->
      val request =
        Request.Builder()
          .url(url.replacePrefix(BOLBOL_BASE, base))
          .header("User-Agent", JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT)
          .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
          .header("Accept-Language", "fa-IR,fa;q=0.9,en-US;q=0.8,en;q=0.7")
          .build()
      okHttpClient.fetchTextCancellable(request)
    }

  companion object {
    const val BOLBOL_BASE = "https://uuploadi.ir"
    private const val INDEX_CACHE_FILE = "bolbol_search_index.json"
    // 1.0.10 (#6): the index download lands here first and is only
    // renamed onto INDEX_CACHE_FILE once complete (atomic publish).
    private const val INDEX_CACHE_TMP_FILE = "bolbol_search_index.json.tmp"
    private const val INDEX_CACHE_TTL_MS = 7 * 24 * 60 * 60 * 1000L
    // fix212: stale-index refresh retry throttle (see ensureIndex).
    private const val INDEX_REFRESH_RETRY_MS = 60 * 60 * 1000L
    // 1.0.6: chunk size for the cancellable index download copy.
    private const val INDEX_COPY_BUFFER_SIZE = 8192
    private const val POST_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 32
    private const val MAX_ENTRIES_TO_TRY = 3
    private const val MIN_MATCH_SCORE = 0.80
    private const val MIN_TOKEN_SIMILARITY = 0.5
    // 1.0.5 (group F): client-side index search — at most this many
    // entries per query, best-match first; same 0.80 threshold as the
    // streaming matchers.
    private const val DEFAULT_SEARCH_RESULTS = 10
    private const val SEARCH_MATCH_SCORE = 0.80

    private val SEASON_EPISODE_REGEX =
      Regex("""[sS](\d+)[eE](\d+)""")
    private val MP4_URL_REGEX =
      Regex("""https?:\\/\\/[^\s"'<>\\]+\.mp4[^\s"'<>\\]*|https?://[^\s"'<>]+\.mp4[^\s"'<>]*""", RegexOption.IGNORE_CASE)
    private val DUB_AUDIO_REGEX =
      Regex("""(?<![\p{L}\p{N}])(dubbed|دوبله)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val SUB_AUDIO_REGEX =
      Regex(
        """(?<![\p{L}\p{N}])(subtitle|زیرنویس|softsub|hardsub)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE,
      )
  }
}

private fun qualityRankOf(qualityLabel: String): Int =
  when {
    qualityLabel.contains("2160") || qualityLabel.contains("4k", ignoreCase = true) -> 2160
    qualityLabel.contains("1080") -> 1080
    qualityLabel.contains("720") -> 720
    qualityLabel.contains("480") -> 480
    qualityLabel.contains("360") -> 360
    else -> 0
  }

/** Null-tolerant JsonReader helpers for the 39k-entry Bolbol index. */
private fun JsonReader.nextLongOrZero(): Long =
  if (peek() == JsonToken.NULL) {
    skipValue()
    0L
  } else {
    nextLong()
  }

private fun JsonReader.nextStringOrEmpty(): String =
  if (peek() == JsonToken.NULL) {
    skipValue()
    ""
  } else {
    nextString()
  }

private fun JsonReader.nextBooleanOrFalse(): Boolean =
  if (peek() == JsonToken.NULL) {
    skipValue()
    false
  } else {
    nextBoolean()
  }

private fun JsonReader.nextIntOrZero(): Int =
  when (peek()) {
    JsonToken.NULL -> {
      skipValue()
      0
    }
    JsonToken.NUMBER -> nextInt()
    JsonToken.STRING -> nextString().toIntOrNull() ?: 0
    else -> {
      skipValue()
      0
    }
  }

private fun JsonReader.nextDoubleOrZero(): Double =
  when (peek()) {
    JsonToken.NULL -> {
      skipValue()
      0.0
    }
    JsonToken.NUMBER -> nextDouble()
    JsonToken.STRING -> nextString().toDoubleOrNull() ?: 0.0
    else -> {
      skipValue()
      0.0
    }
  }

private fun JsonReader.nextStringList(): List<String> {
  if (peek() == JsonToken.NULL) {
    skipValue()
    return emptyList()
  }
  if (peek() != JsonToken.BEGIN_ARRAY) {
    skipValue()
    return emptyList()
  }
  val out = ArrayList<String>()
  beginArray()
  while (hasNext()) {
    if (peek() == JsonToken.STRING) out.add(nextString()) else skipValue()
  }
  endArray()
  return out
}
