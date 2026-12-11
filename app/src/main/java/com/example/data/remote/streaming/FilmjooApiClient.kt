package com.example.data.remote.streaming

import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.SourceHostRegistry
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.common.replacePrefix
import com.example.data.remote.common.safeNetworkCall
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Filmjoo (https://filmjo.my) JSON API client — verified live 2026-12-01.
 *
 * The site exposes an open JSON API: no auth, no API key, no client-side
 * signing. Search -> media page (parse `const mediaId = N;`) -> episodes API.
 * The signed stream/download URLs are issued by the API itself (server-side
 * HMAC, ~6 h validity), so the client just uses them and never caches them
 * beyond a single session: episode lists are re-fetched per resolve (with a
 * short 5-minute in-memory cache so a repeated probe of the same episode
 * does not repeat the search).
 *
 * 1.0.2: dub removed — entries the API flags `is_dubbed` are dropped while
 * parsing, so only Persian-subtitled entries ever reach the caller. The
 * `is_dubbed` / `sub_dub_badge` fields are no longer kept on the models.
 *
 * 1.0.4: cancellable network — [fetchText] now uses enqueue + call.cancel(),
 * so a stuck request is actually interrupted when the caller times out
 * (the old blocking execute() had no suspension point, so the 45 s resolve
 * cap could never fire mid-request).
 */
data class FilmjooSearchResult(
  val titleFa: String,
  val titleEn: String,
  val slug: String,
  val posterUrl: String?,
  val quality: String?,
  val seasonCode: String?,
  val ratingMal: Double?,
  val synopsis: String?,
  val url: String,
)

/**
 * 1.0.11: the titles of a Filmjoo media page, parsed from its HTML
 * (see [FilmjooApiClient.fetchMediaTitle]). Either side may be null
 * when the page does not carry it — the caller requires at least the
 * Persian title and treats the English one as nice-to-have.
 */
data class FilmjooMediaTitle(
  val persianTitle: String?,
  val englishTitle: String?,
)

data class FilmjooEpisodeEntry(
  val id: Long,
  val seasonNumber: Int,
  val episodeNumber: Int,
  val displayName: String,
  val quality: String,
  val fileSize: String?,
  val badgeLabel: String?,
  val directDownloadUrl: String?,
  val streamVideoUrl: String?,
  val subtitleUrl: String?,
  val showDirect: Boolean,
  val showStream: Boolean,
  val subType: String?,
)

/** Episode entries for one episode, together with the matched media title. */
data class FilmjooEpisodeMatch(
  val entries: List<FilmjooEpisodeEntry>,
  val matchedTitle: String,
)

class FilmjooApiClient(
  private val okHttpClient: OkHttpClient,
) {

  private data class CachedEpisodeEntries(
    val match: FilmjooEpisodeMatch,
    val fetchedAtMs: Long,
  )

  private val episodeCache = LinkedHashMap<String, CachedEpisodeEntries>()

  /**
   * Finds the stream entries for one episode. Tries search results in match
   * order: a title can match several media (e.g. the Mugen Train movie with 1
   * episode vs the Mugen Train Arc series with 7), so a media that does not
   * contain the requested episode is skipped in favour of the next match.
   * Returns subtitled entries for the episode across all qualities.
   */
  suspend fun findEpisodeEntries(
    titleCandidates: List<String>,
    episodeNumber: Int,
    seasonNumber: Int? = null,
  ): NetworkResult<FilmjooEpisodeMatch> =
    withContext(Dispatchers.IO) {
      val candidates =
        titleCandidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
      if (candidates.isEmpty()) {
        return@withContext NetworkResult.Error(
          com.example.data.remote.common.NetworkFailure.SourceUnavailable(
            "عنوان معتبری برای جستجو وجود ندارد."
          )
        )
      }

      // 1.0.2: the cache key includes the season — episode numbers repeat
      // across seasons, so a season-1 lookup must never serve a season-2
      // request (or vice versa).
      val cacheKey =
        candidates.sorted().joinToString("|") + "#ep$episodeNumber#s${seasonNumber ?: 0}"
      synchronized(episodeCache) {
        val cached = episodeCache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < EPISODE_CACHE_TTL_MS) {
          return@withContext NetworkResult.Success(cached.match)
        }
      }

      safeNetworkCall {
        val rankedResults = rankSearchResults(candidates)
        var lastError: String? = null
        for (result in rankedResults) {
          val mediaId = fetchMediaId(result.slug) ?: continue
          val entries = fetchEpisodeAcrossSeasons(mediaId, episodeNumber, seasonNumber)
          // 1.0.10: a season was asked for, so only entries of that season
          // count — without this, an episode number that exists in season 1
          // could be returned for a season-2 request when the API clamped
          // an out-of-range season probe back to season 1 (see
          // fetchEpisodeAcrossSeasons).
          val matching =
            entries.filter {
              it.episodeNumber == episodeNumber &&
                (seasonNumber == null || it.seasonNumber == seasonNumber)
            }
          if (matching.isNotEmpty()) {
            val match =
              FilmjooEpisodeMatch(
                entries = matching,
                matchedTitle = result.titleFa.ifBlank { result.titleEn },
              )
            synchronized(episodeCache) {
              if (episodeCache.size >= MAX_CACHE_ENTRIES) {
                episodeCache.remove(episodeCache.keys.firstOrNull())
              }
              episodeCache[cacheKey] =
                CachedEpisodeEntries(match, System.currentTimeMillis())
            }
            return@safeNetworkCall match
          }
          lastError = "قسمت $episodeNumber در «${result.titleFa.ifBlank { result.titleEn }}» پیدا نشد."
        }
        throw NoSuchElementException(
          lastError ?: "عنوانی یافت نشد."
        )
      }.let { result ->
        when (result) {
          is NetworkResult.Success -> result
          is NetworkResult.Error -> {
            val cause = result.failure.cause
            if (cause is NoSuchElementException) {
              NetworkResult.Error(
                com.example.data.remote.common.NetworkFailure.SourceUnavailable(
                  cause.message
                )
              )
            } else {
              result
            }
          }
        }
      }
    }

  /**
   * Ranks Filmjoo search results by title similarity against the AniList
   * candidates, using the same strict rules as [TitleMatcher] (season
   * agreement, similarity threshold, shared-token gate). Returns at most the
   * top [MAX_RESULTS_TO_TRY] results, best first.
   */
  private suspend fun rankSearchResults(
    candidates: List<String>,
  ): List<FilmjooSearchResult> {
    // Search with every candidate and merge: the first candidate is often a
    // custom Persian title, but the English/Romaji title may match a
    // different (correct) media, so no candidate is skipped.
    val seen = LinkedHashSet<FilmjooSearchResult>()
    for (candidate in candidates) {
      val results = search(candidate)
      for (result in results) {
        seen.add(result)
      }
    }
    if (seen.isEmpty()) return emptyList()

    val scored =
      seen.mapNotNull { result ->
        val score = scoreResult(candidates, result) ?: return@mapNotNull null
        result to score
      }
    return scored.sortedByDescending { it.second }.take(MAX_RESULTS_TO_TRY).map { it.first }
  }

  private fun scoreResult(
    candidates: List<String>,
    result: FilmjooSearchResult,
  ): Double? {
    var best: Double? = null
    val scrapedTitles = listOf(result.titleEn, result.titleFa).filter { it.isNotBlank() }
    for (scraped in scrapedTitles) {
      for (candidate in candidates) {
        val seasonA = TitleMatcher.extractSeasonKey(candidate)
        val seasonB = TitleMatcher.extractSeasonKey(scraped)
        if (seasonA != null && seasonB != null && seasonA != seasonB) continue
        val score = TitleMatcher.similarity(candidate, scraped)
        if (score < MIN_MATCH_SCORE) continue
        val normA = TitleMatcher.normalize(candidate)
        val normB = TitleMatcher.normalize(scraped)
        if (TitleMatcher.tokenSimilarity(normA, normB) < MIN_TOKEN_SIMILARITY) continue
        if (best == null || score > best) best = score
      }
    }
    return best
  }

  suspend fun search(query: String): List<FilmjooSearchResult> =
    withContext(Dispatchers.IO) {
      val encoded = URLEncoder.encode(query.trim(), "UTF-8")
      val body = fetchText("$FILMJOO_BASE/api/search/advanced?q=$encoded")
      val root = JSONObject(body)
      val results = root.optJSONArray("results") ?: JSONArray()
      buildList {
        for (i in 0 until results.length()) {
          val obj = results.optJSONObject(i) ?: continue
          val slug = obj.optString("slug").trim()
          if (slug.isBlank()) continue
          add(
            FilmjooSearchResult(
              titleFa = obj.optString("title_fa"),
              titleEn = obj.optString("title_en"),
              slug = slug,
              posterUrl = obj.optString("poster_url").takeIf { it.isNotBlank() },
              quality = obj.optString("quality").takeIf { it.isNotBlank() },
              seasonCode = obj.optString("season_code").takeIf { it.isNotBlank() },
              // 1.0.6: optDouble returns 0.0 when the key is absent, which
              // used to turn "no rating" into averageScore = 0 — check
              // presence first so a missing rating stays null (unknown).
              ratingMal = if (obj.has("rating_mal")) obj.optDouble("rating_mal").takeIf { !it.isNaN() } else null,
              synopsis = obj.optString("synopsis").takeIf { it.isNotBlank() },
              url = obj.optString("url").takeIf { it.isNotBlank() }
                ?: "$FILMJOO_BASE/media/$slug",
            )
          )
        }
      }
    }

  /**
   * 1.0.10: resolves a search-result slug to its numeric media id by
   * parsing `const mediaId = N;` from the media page. Never throws:
   * any failure (network, non-2xx, empty body, no match) returns null —
   * the repository drops hits without a media id, since details cannot
   * open without one. Cancellation still propagates.
   */
  suspend fun fetchMediaId(slug: String): Int? =
    withContext(Dispatchers.IO) {
      try {
        val html = fetchText("$FILMJOO_BASE/media/$slug")
        MEDIA_ID_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    }

  /**
   * 1.0.11: the media page's titles for [slug], used by the details
   * slug fallback (see AnimeRepositoryImpl.filmjooDetailsFromSlug) when
   * there is no cached search hit and no saved title. The page carries
   * the Persian title in `h1.ag-main-fa-title` and the English title
   * inside `<title>` — the wrapper is stripped best-effort (see
   * MEDIA_TITLE_PREFIXES / MEDIA_TITLE_SUFFIXES). Never throws: null
   * on any failure, so the caller falls back to NotFound.
   */
  suspend fun fetchMediaTitle(slug: String): FilmjooMediaTitle? =
    withContext(Dispatchers.IO) {
      try {
        val html = fetchText("$FILMJOO_BASE/media/$slug")
        val doc = Jsoup.parse(html)
        val persianTitle =
          doc.selectFirst("h1.ag-main-fa-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val englishTitle =
          doc.title().trim().let { raw ->
            var title = raw
            for (prefix in MEDIA_TITLE_PREFIXES) {
              if (title.startsWith(prefix)) {
                title = title.removePrefix(prefix)
                break
              }
            }
            for (suffix in MEDIA_TITLE_SUFFIXES) {
              if (title.endsWith(suffix)) {
                title = title.removeSuffix(suffix)
                break
              }
            }
            title.trim().takeIf { it.isNotBlank() }
          }
        FilmjooMediaTitle(persianTitle = persianTitle, englishTitle = englishTitle)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    }

  /**
   * 1.0.10: ALL episode entries of ONE season of one media
   * (`GET /api/media/{mediaId}/episodes?season=&page=&per_page=20`),
   * every page, best first by quality order as returned. The repository
   * drives the season loop (seasons 1..N until a season returns zero
   * entries, cap 10) and maps the entries to domain episodes — this
   * method only ever returns a single season.
   *
   * Out-of-range-season guard: the API clamps an out-of-range season to
   * season 1, so a probe of a missing season must come back empty rather
   * than re-returning season 1. Two guards enforce that: the response's
   * top-level `season` field (when present) must equal the requested
   * season, and entries whose own `season_number` differs are dropped.
   * Never throws for a missing/empty season — that is an empty success,
   * not an error. Network failures are [NetworkResult.Error].
   */
  suspend fun fetchEpisodes(
    mediaId: Int,
    season: Int,
    // fix213: existence mode for episode LISTS (details page +
    // cross-source union): dubbed / link-less entries are kept
    // because they prove the episode exists; playback resolve
    // never uses this mode, so a dubbed entry still can never be
    // played or mistaken for sub.
    includeUnplayable: Boolean = false,
  ): NetworkResult<List<FilmjooEpisodeEntry>> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val all = LinkedHashMap<Triple<Int, Int, String>, FilmjooEpisodeEntry>()
        var page = 1
        // total_pages is read from the first response; the loop also stops
        // on an empty page, so a missing total_pages cannot loop forever.
        var totalPages = 1
        while (page <= totalPages && page <= MAX_EPISODE_PAGES) {
          val body =
            fetchText(
              "$FILMJOO_BASE/api/media/$mediaId/episodes" +
                "?season=$season&page=$page&per_page=$EPISODES_PER_PAGE"
            )
          val root = JSONObject(body)
          if (page == 1) {
            totalPages =
              root.optInt("total_pages", 1).takeIf { it > 0 } ?: 1
          }
          // Clamp guard (see KDoc): a clamped response is season 1's list
          // under a season-2 request — treat it as "no such season".
          val responseSeason =
            if (root.has("season")) root.optInt("season", -1) else -1
          if (responseSeason != -1 && responseSeason != season) break
          val episodes = root.optJSONArray("episodes") ?: JSONArray()
          if (episodes.length() == 0) break
          val entries =
            parseEpisodeEntries(episodes, season, includeUnplayable)
          val thisSeason = entries.filter { it.seasonNumber == season }
          if (thisSeason.isEmpty()) break
          thisSeason.forEach { entry ->
            all[Triple(entry.seasonNumber, entry.episodeNumber, entry.quality)] = entry
          }
          if (episodes.length() < EPISODES_PER_PAGE) break
          page++
        }
        all.values.toList()
      }
    }

  /**
   * Fetches the episode list for [mediaId]. Season 1 (or [preferredSeason])
   * is fetched fully first; further seasons are probed one page at a time and
   * only fetched fully when the probe actually returns entries of that
   * season — the API clamps an out-of-range season to season 1, so probing
   * blindly would re-download season 1 over and over.
   */
  private suspend fun fetchEpisodeAcrossSeasons(
    mediaId: Int,
    episodeNumber: Int,
    preferredSeason: Int?,
  ): List<FilmjooEpisodeEntry> {
    val all = LinkedHashMap<Triple<Int, Int, String>, FilmjooEpisodeEntry>()
    val seasonOrder =
      buildList {
        if (preferredSeason != null && preferredSeason > 0) add(preferredSeason)
        addAll(1..MAX_SEASONS_TO_PROBE)
      }.distinct()

    for (season in seasonOrder) {
      val firstPage = fetchEpisodesPage(mediaId, season, page = 1)
      if (firstPage.isEmpty()) continue
      val hasThisSeason = firstPage.any { it.seasonNumber == season }
      if (!hasThisSeason) {
        // The API clamped to another season: these entries are already known
        // (or belong to a different season); do not probe further seasons
        // from this media — later seasons would clamp the same way.
        // 1.0.10: only keep them when no season was asked for — when the
        // caller asked for a specific season, clamped entries of another
        // season must never satisfy the request (findEpisodeEntries
        // filters by season too, but the wrong-season entries do not
        // belong in the pool at all).
        if (preferredSeason == null) {
          firstPage.forEach { entry ->
            all[Triple(entry.seasonNumber, entry.episodeNumber, entry.quality)] = entry
          }
        }
        break
      }
      firstPage.forEach { entry ->
        all[Triple(entry.seasonNumber, entry.episodeNumber, entry.quality)] = entry
      }
      if (all.values.any { it.episodeNumber == episodeNumber && it.seasonNumber == season }) {
        break
      }
      // Season exists but the episode is not in it: fetch the remaining pages
      // of this season, then move on to the next season.
      var page = 2
      while (true) {
        val entries = fetchEpisodesPage(mediaId, season, page = page)
        if (entries.isEmpty()) break
        entries.forEach { entry ->
          all[Triple(entry.seasonNumber, entry.episodeNumber, entry.quality)] = entry
        }
        if (entries.any { it.episodeNumber == episodeNumber }) break
        page++
        if (page > MAX_EPISODE_PAGES) break
      }
      if (all.values.any { it.episodeNumber == episodeNumber }) break
    }
    return all.values.toList()
  }

  private suspend fun fetchEpisodesPage(
    mediaId: Int,
    season: Int,
    page: Int,
  ): List<FilmjooEpisodeEntry> {
    val body =
      fetchText(
        "$FILMJOO_BASE/api/media/$mediaId/episodes" +
          "?season=$season&page=$page&per_page=$EPISODES_PER_PAGE"
      )
    val root = JSONObject(body)
    val episodes = root.optJSONArray("episodes") ?: JSONArray()
    return parseEpisodeEntries(episodes, season)
  }

  /**
   * Parses one `episodes` array into entries. Dubbed entries are dropped
   * here, at parse time, so they can never be returned as (or mistaken
   * for) sub (1.0.2); entries with neither a stream nor a direct URL are
   * dropped too. `subtitle_url` is kept on the entry — the mapper turns
   * it into [StreamLink.subtitleUrl] for the external player.
   */
  private fun parseEpisodeEntries(
    episodes: JSONArray,
    season: Int,
    includeUnplayable: Boolean = false,
  ): List<FilmjooEpisodeEntry> {
    return buildList {
      for (i in 0 until episodes.length()) {
        val obj = episodes.optJSONObject(i) ?: continue
        // 1.0.2: dub removed — dubbed entries are dropped here, at parse
        // time, so they can never be returned as (or mistaken for) sub.
        if (!includeUnplayable && obj.optBoolean("is_dubbed", false)) continue
        val streamUrl = obj.optString("stream_video_url").takeIf { it.isNotBlank() }
        val directUrl = obj.optString("direct_download_url").takeIf { it.isNotBlank() }
        if (!includeUnplayable && streamUrl == null && directUrl == null) {
          continue
        }
        add(
          FilmjooEpisodeEntry(
            id = obj.optLong("id"),
            seasonNumber = obj.optInt("season_number", season),
            episodeNumber = obj.optInt("episode_number", -1),
            displayName = obj.optString("display_name"),
            quality = normalizeQualityLabel(obj.optString("quality")),
            fileSize = obj.optString("file_size").takeIf { it.isNotBlank() },
            badgeLabel = obj.optString("badge_label").takeIf { it.isNotBlank() },
            directDownloadUrl = directUrl,
            streamVideoUrl = streamUrl,
            subtitleUrl = obj.optString("subtitle_url").takeIf { it.isNotBlank() },
            showDirect = obj.optBoolean("show_direct", true),
            showStream = obj.optBoolean("show_stream", true),
            subType = obj.optString("sub_type").takeIf { it.isNotBlank() },
          )
        )
      }
    }
  }

  /**
   * 1.0.14: every request goes through host rotation — the URL's host is
   * swapped for the next candidate when the current one fails with a
   * retryable error (network / HTTP 5xx). Call sites keep passing full
   * URLs built on [FILMJOO_BASE]; the prefix is rewritten per attempt
   * and the Referer follows the host that actually answers.
   */
  private suspend fun fetchText(url: String): String =
    SourceHostRegistry.filmjoo.fetchText { base ->
      val request =
        Request.Builder()
          .url(url.replacePrefix(FILMJOO_BASE, base))
          .header("User-Agent", JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT)
          .header("Accept", "application/json, text/html, */*;q=0.8")
          .header("Accept-Language", "fa-IR,fa;q=0.9,en-US;q=0.8,en;q=0.7")
          .header("Referer", "$base/")
          .build()
      okHttpClient.fetchTextCancellable(request)
    }

  companion object {
    const val FILMJOO_BASE = "https://filmjo.my"
    private const val EPISODES_PER_PAGE = 20
    private const val MAX_EPISODE_PAGES = 30
    private const val MAX_RESULTS_TO_TRY = 3
    private const val MIN_MATCH_SCORE = 0.80
    private const val MIN_TOKEN_SIMILARITY = 0.5
    private const val EPISODE_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 32
    // 1.0.10: resolve probing now covers seasons 1..10 (was 1..5) — the
    // same cap the repository uses when probing seasons for details.
    private const val MAX_SEASONS_TO_PROBE = 10

    private val MEDIA_ID_REGEX = Regex("""const\s+mediaId\s*=\s*(\d+)""")

    // 1.0.11: the <title> wrapper around the English title on a media
    // page ("دانلود انیمه سینمایی <English> با هاردساب فارسی اختصاصی").
    // Stripped best-effort in fetchMediaTitle; an unmatched wrapper
    // leaves the English title null rather than guessed.
    private val MEDIA_TITLE_PREFIXES =
      listOf("دانلود انیمه سینمایی ", "دانلود انیمه ", "دانلود سریال ")
    private val MEDIA_TITLE_SUFFIXES =
      listOf(" با هاردساب فارسی اختصاصی", " با هاردساب فارسی", " با زیرنویس فارسی")
  }
}

/**
 * Maps Filmjoo episode entries to [StreamLink]s. 1.0.2: dub was removed, so
 * every link is Persian-subtitled — dubbed entries were already dropped
 * while parsing ([FilmjooApiClient.fetchEpisodesPage]) and there is nothing
 * left to filter by audio type here.
 */
fun List<FilmjooEpisodeEntry>.toStreamLinks(
  source: StreamingSource,
  matchedTitle: String,
): List<StreamLink> {
  val headers =
    mapOf(
      // 1.0.14: the stream URLs were issued by the host that answered
      // the episodes call — the rotator's active host.
      "Referer" to "${SourceHostRegistry.filmjoo.activeHost()}/",
      "User-Agent" to JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT,
    )
  return this
    .mapNotNull { entry ->
      // Prefer the stream URL for playback; the direct URL is kept for downloads.
      val playUrl = entry.streamVideoUrl?.takeIf { entry.showStream } ?: entry.directDownloadUrl
      if (playUrl.isNullOrBlank()) return@mapNotNull null
      StreamLink(
        url = playUrl,
        qualityLabel = entry.quality,
        isDirectHlsOrVideo = true,
        audioType = StreamAudioType.PERSIAN_SUB,
        source = source,
        headers = headers,
        matchedTitle = matchedTitle,
        downloadUrl = entry.directDownloadUrl,
        displayName = entry.displayName.takeIf { it.isNotBlank() },
        seasonNumber = entry.seasonNumber,
        // 1.0.10: the API's per-episode subtitle file, for the external
        // player (see StreamLink.subtitleUrl).
        subtitleUrl = entry.subtitleUrl,
      )
    }
    .sortedWith(
      compareByDescending<StreamLink> { it.isDirectHlsOrVideo }
        .thenByDescending { qualityRankOf(it.qualityLabel) }
    )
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
